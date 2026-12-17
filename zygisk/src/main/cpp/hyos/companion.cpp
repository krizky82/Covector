// Root companion bridge for the HyperOS runtime.
//
// Threading: the provider calls onModuleConnected synchronously inside its single poll loop, so
// OnModuleConnected -> HandleConnectionAsync only does steps 1 and the slot check, then runs the
// rest on a detached thread (which closes the fd). HandleConnection is the synchronous equivalent.
//
// Flow per app connection (HandleConnection):
//   1. Identity comes ONLY from SO_PEERCRED on the app socket (uid, pid). The uid in the app's
//      Request body is ignored.
//      Right after that, an in-flight slot is taken: at most max_inflight (32) connections in total
//      and max_inflight_per_uid (4) per peer uid; over a cap => empty reply. The daemon refuses more
//      than 8 clients, so this keeps one looping app from starving everyone else.
//   2. Read one Request frame (bounded size, bounded time). Reject non-app uids and unsafe package
//      names with an empty reply.
//   3. Forward a NEW Request {peer uid, package, process} to the daemon; receive the Reply plus one
//      lib fd per module (SCM_RIGHTS), all within ONE daemon_timeout_ms (1200 ms) deadline that
//      also covers connect(). Any problem (connect failure, EOF, timeout, decode failure,
//      fd count != module count) => empty reply to the app (fail open: app starts unmodified).
//   4. Only if the daemon returned at least one module (it verified the package belongs to the
//      peer uid) are leftover sentinels of the package turned into `disabled` markers. A forged
//      package name therefore never reaches the state dir.
//   5. Drop disabled modules and modules with unsafe ids; write a sentinel for each module that is
//      about to be sent, then send reply bytes + fds in one sendmsg.
//   6. Start a bounded early-death watcher, then wait (bounded) for kDone frames that clear sentinels.
//   7. Hung init: if done_wait_ms passes with modules still pending, the app's end of the connection
//      is still open, and /proc/<pid> still exists with the peer uid, the pending modules get
//      disabled markers (their sentinels are removed) and the app is SIGKILLed, so a hung module
//      never leaves an app (e.g. the launcher) stuck. Otherwise the sentinels stay for the next start.
//
// Crash safety (heuristics, both write markers under <state_dir>; re-enabling: toggle the module
// off and on in the manager — the daemon then deletes disabled/*/<moduleId>):
//   * Sentinel: sentinel/<package>/<moduleId> holds "<pid> <written_ms>". It is written before the
//     lib is sent and removed when the app reports kDone for that module (module init returned).
//     A sentinel still present when the next connection for the package arrives means that module
//     crashed or hung during load/init, so the module is disabled for that package. Exception: a
//     sentinel whose writer pid is still alive (and is not the connecting process) and that is
//     younger than sentinel_in_progress_ms (30 s) belongs to a concurrent process of the same
//     package that is still loading; it is left alone. Pid + timestamp also defends against pid
//     reuse across reboots.
//     Intended behaviour: kDone is only read for done_wait_ms (10 s) after the reply. A module whose
//     init takes longer is treated as hung: step 7 disables it and kills the app right away; if the
//     process could not be verified (gone, uid mismatch, connection closed) the sentinel stays, and
//     the next start of the package once the sentinel is older than 30 s (or once its writer is
//     dead) disables the module, even if the init would eventually have finished.
//   * Early-death strikes: a non-child process's exit signal is not observable, so instead a watcher
//     polls the app pid every watch_step_ms for up to watch_window_ms after the reply was sent. Death
//     inside the window adds a strike in strikes/<package>; surviving the window deletes the strikes
//     file. On kStrikeLimit consecutive early deaths, every module sent in that connection is disabled
//     and the strikes are reset. False positives are possible (an app process legitimately killed or
//     finishing within 10 s three times in a row, e.g. short-lived :service processes; pid reuse
//     within the window), and false negatives too (crash after 10 s). This is deliberately coarse.
//     Watchers never touch app memory, run at most kMaxWatchers at once (extra ones are skipped) and
//     loop at most watch_window_ms / watch_step_ms times.
#include "companion.h"

#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstdarg>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <csignal>
#include <cstring>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <thread>
#include <utility>

#include "../include/zygisk_next_api.h"
#include "match.h"
#include "protocol.h"
#include "zn_entry.h"

namespace vector::hyos {
namespace {

constexpr int kLogInfo = 4;
constexpr int kLogError = 6;
constexpr int kLogWarn = 5;

void Logf(int prio, const char* fmt, ...) __attribute__((format(printf, 2, 3)));
void Logf(int prio, const char* fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    Log(prio, buf);
}

// ---------- fd ownership ----------

class UniqueFd {
public:
    explicit UniqueFd(int fd = -1) : fd_(fd) {}
    ~UniqueFd() { Reset(); }
    UniqueFd(const UniqueFd&) = delete;
    UniqueFd& operator=(const UniqueFd&) = delete;
    int Get() const { return fd_; }
    int Release() {
        int f = fd_;
        fd_ = -1;
        return f;
    }
    void Reset(int fd = -1) {
        if (fd_ >= 0) close(fd_);
        fd_ = fd;
    }

private:
    int fd_;
};

// Owns a list of fds; every fd still owned is closed on destruction.
class FdList {
public:
    FdList() = default;
    ~FdList() { CloseAll(); }
    FdList(const FdList&) = delete;
    FdList& operator=(const FdList&) = delete;
    void Push(int fd) { fds_.push_back(fd); }
    void Reserve(size_t n) { fds_.reserve(n); }
    size_t Size() const { return fds_.size(); }
    int At(size_t i) const { return fds_[i]; }
    // Transfers fd i out of this list (slot becomes -1).
    int Take(size_t i) {
        int f = fds_[i];
        fds_[i] = -1;
        return f;
    }
    const std::vector<int>& Raw() const { return fds_; }
    void CloseAll() {
        for (int f : fds_)
            if (f >= 0) close(f);
        fds_.clear();
    }

private:
    std::vector<int> fds_;
};

// ---------- bounded socket I/O ----------

int64_t MonoMs() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

// Waits until fd is ready for `ev` (or hung up / errored). False on timeout or poll failure.
bool WaitFd(int fd, short ev, int64_t deadline) {
    for (;;) {
        int64_t left = deadline - MonoMs();
        if (left <= 0) return false;
        pollfd p{fd, ev, 0};
        int r = poll(&p, 1, static_cast<int>(left));
        if (r > 0) return true;
        if (r == 0) return false;
        if (errno != EINTR) return false;
    }
}

enum class Io { kOk, kEof, kFail };

// Reads exactly n bytes before `deadline`. SCM_RIGHTS fds received on the way are appended to
// `fds` (or closed if fds is null). More than kMaxModules fds, or truncated control data, is a failure
// (fds already received stay in `fds`, so the owner closes them).
Io RecvExact(int fd, uint8_t* buf, size_t n, int64_t deadline, FdList* fds) {
    size_t got = 0;
    while (got < n) {
        if (!WaitFd(fd, POLLIN, deadline)) return Io::kFail;
        iovec iov{buf + got, n - got};
        alignas(cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * kMaxModules)];
        msghdr m{};
        m.msg_iov = &iov;
        m.msg_iovlen = 1;
        m.msg_control = cbuf;
        m.msg_controllen = sizeof(cbuf);
        ssize_t r = recvmsg(fd, &m, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
        if (r < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) continue;
            return Io::kFail;
        }
        bool overflow = false;
        for (cmsghdr* c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c)) {
            if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
            size_t k = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            const unsigned char* data = CMSG_DATA(c);
            for (size_t i = 0; i < k; ++i) {
                int f;
                memcpy(&f, data + i * sizeof(int), sizeof(int));
                if (fds && fds->Size() < kMaxModules) {
                    fds->Push(f);
                } else {
                    close(f);
                    if (fds) overflow = true;
                }
            }
        }
        if (overflow || (m.msg_flags & MSG_CTRUNC)) return Io::kFail;
        if (r == 0) return got == 0 ? Io::kEof : Io::kFail;
        got += static_cast<size_t>(r);
    }
    return Io::kOk;
}

uint32_t LoadU32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | static_cast<uint32_t>(p[1]) << 8 |
           static_cast<uint32_t>(p[2]) << 16 | static_cast<uint32_t>(p[3]) << 24;
}

// Reads one whole frame (header + payload, <= kMaxMsg). Validation of magic/type is left to Decode*.
Io RecvFrame(int fd, int64_t deadline, std::vector<uint8_t>* out, FdList* fds) {
    out->assign(12, 0);
    Io r = RecvExact(fd, out->data(), 12, deadline, fds);
    if (r != Io::kOk) return r;
    uint32_t plen = LoadU32(out->data() + 8);
    if (plen > kMaxMsg - 12) return Io::kFail;
    out->resize(12 + static_cast<size_t>(plen));
    if (plen == 0) return Io::kOk;
    r = RecvExact(fd, out->data() + 12, plen, deadline, fds);
    return r == Io::kOk ? Io::kOk : Io::kFail;
}

// Sends all bytes before `deadline`; `fds` ride on the first chunk that is actually sent.
bool SendAll(int fd, const std::vector<uint8_t>& bytes, const std::vector<int>& fds,
             int64_t deadline) {
    if (fds.size() > kMaxModules) return false;
    size_t off = 0;
    bool fds_sent = fds.empty();
    while (off < bytes.size()) {
        iovec iov{const_cast<uint8_t*>(bytes.data()) + off, bytes.size() - off};
        alignas(cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * kMaxModules)];
        msghdr m{};
        m.msg_iov = &iov;
        m.msg_iovlen = 1;
        if (!fds_sent) {
            memset(cbuf, 0, sizeof(cbuf));
            m.msg_control = cbuf;
            m.msg_controllen = CMSG_SPACE(sizeof(int) * fds.size());
            cmsghdr* c = CMSG_FIRSTHDR(&m);
            c->cmsg_level = SOL_SOCKET;
            c->cmsg_type = SCM_RIGHTS;
            c->cmsg_len = CMSG_LEN(sizeof(int) * fds.size());
            memcpy(CMSG_DATA(c), fds.data(), sizeof(int) * fds.size());
        }
        ssize_t r = sendmsg(fd, &m, MSG_DONTWAIT | MSG_NOSIGNAL);
        if (r < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                if (!WaitFd(fd, POLLOUT, deadline)) return false;
                continue;
            }
            return false;
        }
        if (r > 0) fds_sent = true;
        off += static_cast<size_t>(r);
    }
    return true;
}

void SendEmpty(int app_fd, const CompanionEnv& env) {
    auto empty = EncodeReply({});
    if (empty.empty()) return;  // cannot happen for zero modules; checked per the encode contract
    SendAll(app_fd, empty, {}, MonoMs() + env.app_send_timeout_ms);
}

// ---------- state files ----------

bool EnsureDir(const std::string& p) {
    if (mkdir(p.c_str(), 0700) == 0) return true;
    if (errno != EEXIST) return false;
    struct stat st;
    return lstat(p.c_str(), &st) == 0 && S_ISDIR(st.st_mode);  // refuse symlinks
}

// mkdir -p (0700) for state_dir/a/b...
bool EnsureDirs(const std::string& state_dir, std::initializer_list<std::string> comps) {
    std::string cur;
    size_t i = 0;
    while (i <= state_dir.size()) {
        size_t j = state_dir.find('/', i);
        if (j == std::string::npos) j = state_dir.size();
        cur = state_dir.substr(0, j);
        if (!cur.empty() && !EnsureDir(cur)) return false;
        i = j + 1;
    }
    cur = state_dir;
    for (const auto& c : comps) {
        cur += "/" + c;
        if (!EnsureDir(cur)) return false;
    }
    return true;
}

bool WriteSmallFile(const std::string& p, const std::string& content) {
    UniqueFd fd(open(p.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0600));
    if (fd.Get() < 0) return false;
    size_t off = 0;
    while (off < content.size()) {
        ssize_t r = write(fd.Get(), content.data() + off, content.size() - off);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return false;
        off += static_cast<size_t>(r);
    }
    return true;
}

bool ReadSmallFile(const std::string& p, std::string* out) {
    UniqueFd fd(open(p.c_str(), O_RDONLY | O_NOFOLLOW | O_CLOEXEC));
    if (fd.Get() < 0) return false;
    char buf[64];
    ssize_t r;
    do {
        r = read(fd.Get(), buf, sizeof(buf));
    } while (r < 0 && errno == EINTR);
    if (r < 0) return false;
    out->assign(buf, static_cast<size_t>(r));
    return true;
}

bool PathExists(const std::string& p) {
    struct stat st;
    return lstat(p.c_str(), &st) == 0;
}

std::string SentinelPath(const CompanionEnv& e, const std::string& pkg, const std::string& id) {
    return e.state_dir + "/sentinel/" + pkg + "/" + id;
}
std::string DisabledPath(const CompanionEnv& e, const std::string& pkg, const std::string& id) {
    return e.state_dir + "/disabled/" + pkg + "/" + id;
}
std::string StrikesPath(const CompanionEnv& e, const std::string& pkg) {
    return e.state_dir + "/strikes/" + pkg;
}

bool MarkDisabled(const CompanionEnv& e, const std::string& pkg, const std::string& id) {
    if (!SafeComponent(pkg) || !SafeComponent(id)) return false;
    if (!EnsureDirs(e.state_dir, {"disabled", pkg})) return false;
    bool ok = WriteSmallFile(DisabledPath(e, pkg, id), "");
    Logf(kLogWarn, "disabled module %s for %s", id.c_str(), pkg.c_str());
    return ok;
}

// Parses "<pid> <ms>".
bool ParseSentinel(const std::string& s, pid_t* pid, int64_t* ms) {
    const char* p = s.c_str();
    char* end = nullptr;
    errno = 0;
    long long a = strtoll(p, &end, 10);
    if (errno || end == p || *end != ' ' || a <= 0 || a > 0x7fffffff) return false;
    p = end + 1;
    errno = 0;
    long long b = strtoll(p, &end, 10);
    if (errno || end == p || (*end != '\n' && *end != '\0')) return false;
    *pid = static_cast<pid_t>(a);
    *ms = b;
    return true;
}

bool WriteSentinel(const CompanionEnv& e, const std::string& pkg, const std::string& id, pid_t pid) {
    if (!EnsureDirs(e.state_dir, {"sentinel", pkg})) return false;
    return WriteSmallFile(SentinelPath(e, pkg, id),
                          std::to_string(pid) + " " + std::to_string(e.now_ms()) + "\n");
}

// Removes the sentinel only if it was written for `pid` (another process of the package may have
// overwritten it since).
void ClearSentinel(const CompanionEnv& e, const std::string& pkg, const std::string& id, pid_t pid) {
    std::string path = SentinelPath(e, pkg, id);
    std::string s;
    pid_t owner;
    int64_t ms;
    if (ReadSmallFile(path, &s) && ParseSentinel(s, &owner, &ms) && owner == pid) unlink(path.c_str());
}

// Turns leftover sentinels of `pkg` into disabled markers.
void ProcessLeftoverSentinels(const CompanionEnv& e, const std::string& pkg, pid_t peer_pid) {
    std::string dir = e.state_dir + "/sentinel/" + pkg;
    std::vector<std::string> names;
    {
        DIR* d = opendir(dir.c_str());
        if (!d) return;
        while (dirent* ent = readdir(d)) {
            std::string n = ent->d_name;
            if (n == "." || n == "..") continue;
            if (names.size() >= 256) break;  // bounded
            names.push_back(std::move(n));
        }
        closedir(d);
    }
    int64_t now = e.now_ms();
    for (const auto& id : names) {
        std::string path = dir + "/" + id;
        if (!SafeComponent(id)) {
            unlink(path.c_str());
            continue;
        }
        std::string s;
        pid_t owner = 0;
        int64_t ms = 0;
        bool parsed = ReadSmallFile(path, &s) && ParseSentinel(s, &owner, &ms);
        int64_t age = now - ms;
        bool in_progress = parsed && owner != peer_pid && age >= 0 &&
                           age < e.sentinel_in_progress_ms && e.pid_alive(owner);
        if (in_progress) continue;
        Logf(kLogWarn, "leftover sentinel %s/%s", pkg.c_str(), id.c_str());
        MarkDisabled(e, pkg, id);
        unlink(path.c_str());
    }
}

// ---------- connection limits ----------

std::mutex g_inflight_mu;
int g_inflight = 0;
std::map<uid_t, int> g_inflight_by_uid;

// Holds one in-flight slot (global + per uid) for its lifetime; released on every exit path.
class InflightSlot {
public:
    InflightSlot(uid_t uid, const CompanionEnv& env) : uid_(uid) {
        std::lock_guard<std::mutex> lk(g_inflight_mu);
        auto it = g_inflight_by_uid.find(uid);
        int per_uid = it == g_inflight_by_uid.end() ? 0 : it->second;
        if (g_inflight >= env.max_inflight || per_uid >= env.max_inflight_per_uid) return;
        ++g_inflight_by_uid[uid];  // may throw before anything is counted
        ++g_inflight;
        held_ = true;
    }
    ~InflightSlot() { Release(); }
    // Gives the slot back now (idempotent).
    void Release() {
        std::lock_guard<std::mutex> lk(g_inflight_mu);
        if (!held_) return;
        held_ = false;
        --g_inflight;
        auto it = g_inflight_by_uid.find(uid_);
        if (it != g_inflight_by_uid.end() && --it->second <= 0) g_inflight_by_uid.erase(it);
    }
    InflightSlot(const InflightSlot&) = delete;
    InflightSlot& operator=(const InflightSlot&) = delete;
    bool Held() const { return held_; }

private:
    uid_t uid_;
    bool held_ = false;
};

// ---------- strikes / watcher ----------

std::mutex g_strikes_mu;
std::atomic<int> g_watchers{0};

int ReadStrikes(const CompanionEnv& e, const std::string& pkg) {
    std::string s;
    if (!ReadSmallFile(StrikesPath(e, pkg), &s)) return 0;
    char* end = nullptr;
    long v = strtol(s.c_str(), &end, 10);
    if (end == s.c_str() || v < 0 || v > 1000) return 0;
    return static_cast<int>(v);
}

void AddStrike(const CompanionEnv& e, const std::string& pkg, const std::vector<std::string>& ids) {
    std::lock_guard<std::mutex> lk(g_strikes_mu);
    int n = ReadStrikes(e, pkg) + 1;
    Logf(kLogWarn, "early death of %s (strike %d)", pkg.c_str(), n);
    if (n >= kStrikeLimit) {
        for (const auto& id : ids) MarkDisabled(e, pkg, id);
        unlink(StrikesPath(e, pkg).c_str());
        return;
    }
    if (EnsureDirs(e.state_dir, {"strikes"})) WriteSmallFile(StrikesPath(e, pkg), std::to_string(n) + "\n");
}

void ClearStrikes(const CompanionEnv& e, const std::string& pkg) {
    std::lock_guard<std::mutex> lk(g_strikes_mu);
    unlink(StrikesPath(e, pkg).c_str());
}

void StartWatcher(const CompanionEnv& env, pid_t pid, const std::string& pkg,
                  const std::vector<std::string>& ids, int64_t sent_ms) {
    int cur = g_watchers.load();
    do {
        if (cur >= kMaxWatchers) {
            Log(kLogWarn, "watcher cap reached, not watching");
            return;
        }
    } while (!g_watchers.compare_exchange_weak(cur, cur + 1));
    try {
        auto job = [env, pid, pkg, ids, sent_ms] {
            try {
                WatchProcess(env, pid, pkg, ids, sent_ms);
            } catch (...) {
            }
            g_watchers.fetch_sub(1);
        };
        if (env.spawn_watcher) {
            env.spawn_watcher(std::move(job));
        } else {
            std::thread(std::move(job)).detach();
        }
    } catch (...) {
        g_watchers.fetch_sub(1);  // job never started
    }
}

// ---------- daemon exchange ----------

bool QueryDaemon(const CompanionEnv& env, const std::vector<uint8_t>& req,
                 std::vector<ModuleEntry>* mods, FdList* fds) {
    // ONE deadline for connect + send + reply (the connect time is charged to it).
    int64_t deadline = MonoMs() + env.daemon_timeout_ms;
    UniqueFd d(env.connect_daemon ? env.connect_daemon() : -1);
    if (d.Get() < 0) {
        Log(kLogWarn, "daemon unreachable");
        return false;
    }
    if (!SendAll(d.Get(), req, {}, deadline)) return false;
    std::vector<uint8_t> frame;
    if (RecvFrame(d.Get(), deadline, &frame, fds) != Io::kOk) return false;  // EOF == empty
    if (!DecodeReply(frame.data(), frame.size(), mods)) return false;
    if (fds->Size() != mods->size()) {
        Logf(kLogWarn, "daemon fd count %zu != modules %zu", fds->Size(), mods->size());
        return false;
    }
    return true;
}

// True while the peer has not closed its end (unread data does not count as closed).
bool PeerOpen(int fd) {
    pollfd p{fd, POLLIN, 0};
    int r;
    do {
        r = poll(&p, 1, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return false;
    if (r == 0) return true;
    if (p.revents & (POLLHUP | POLLERR | POLLNVAL)) return false;
    char c;
    ssize_t n = recv(fd, &c, 1, MSG_PEEK | MSG_DONTWAIT);
    if (n == 0) return false;
    return n > 0 || errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR;
}

// Hung init (done wait timed out): disable the still-pending modules for this package, drop their
// sentinels, then SIGKILL the app - but only while its connection is open and /proc/<pid> still is
// the peer (same uid), so a recycled pid or an unrelated process is never killed.
void RecoverHungApp(int app_fd, const CompanionEnv& env, const std::string& pkg, uid_t uid,
                    pid_t pid, const std::set<std::string>& pending) {
    if (!env.pid_uid_fn || !env.kill_fn || pid <= 1) return;
    if (!PeerOpen(app_fd)) return;
    int64_t proc_uid = env.pid_uid_fn(pid);
    if (proc_uid < 0 || proc_uid != static_cast<int64_t>(uid)) {
        Logf(kLogWarn, "%s (pid %d) hung in module init but could not be verified; not killed",
             pkg.c_str(), static_cast<int>(pid));
        return;
    }
    for (const auto& id : pending) {
        MarkDisabled(env, pkg, id);
        ClearSentinel(env, pkg, id, pid);
    }
    Logf(kLogWarn, "%s (pid %d) hung in module init; %zu module(s) disabled, killing", pkg.c_str(),
         static_cast<int>(pid), pending.size());
    env.kill_fn(pid, SIGKILL);
}

void WaitForDone(int app_fd, const CompanionEnv& env, const std::string& pkg, uid_t uid, pid_t pid,
                 const std::vector<std::string>& ids) {
    std::set<std::string> pending(ids.begin(), ids.end());
    int64_t deadline = MonoMs() + env.done_wait_ms;
    std::vector<uint8_t> f;
    while (!pending.empty()) {
        Io r = RecvFrame(app_fd, deadline, &f, nullptr);
        if (r != Io::kOk) {
            // EOF / junk: the next start decides via the sentinels. Timeout: hung init.
            if (r == Io::kFail && MonoMs() >= deadline) RecoverHungApp(app_fd, env, pkg, uid, pid, pending);
            return;
        }
        std::string id;
        if (!DecodeDone(f.data(), f.size(), &id)) return;
        if (pending.erase(id) == 1) ClearSentinel(env, pkg, id, pid);
    }
}

bool PeerCred(int fd, const CompanionEnv& env, uid_t* uid, pid_t* pid) {
    if (env.peer_cred_override) return env.peer_cred_override(fd, uid, pid);
    ucred cr{};
    socklen_t len = sizeof(cr);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cr, &len) != 0 || len != sizeof(cr)) return false;
    *uid = cr.uid;
    *pid = cr.pid;
    return cr.pid > 0;
}

bool DefaultPidAlive(pid_t pid) {
    char path[32];
    snprintf(path, sizeof(path), "/proc/%d/stat", static_cast<int>(pid));
    std::string s;
    {
        UniqueFd fd(open(path, O_RDONLY | O_CLOEXEC));
        if (fd.Get() < 0) return false;
        char buf[512];
        ssize_t r = read(fd.Get(), buf, sizeof(buf));
        if (r <= 0) return false;
        s.assign(buf, static_cast<size_t>(r));
    }
    size_t rp = s.rfind(')');
    if (rp == std::string::npos || rp + 2 >= s.size()) return false;
    char state = s[rp + 2];
    return state != 'Z' && state != 'X' && state != 'x';
}

// Real uid of `pid` from /proc/<pid>/status ("Uid:\t<real> <eff> ..."), or -1.
int64_t DefaultPidUid(pid_t pid) {
    if (pid <= 0) return -1;
    char path[40];
    snprintf(path, sizeof(path), "/proc/%d/status", static_cast<int>(pid));
    UniqueFd fd(open(path, O_RDONLY | O_CLOEXEC));
    if (fd.Get() < 0) return -1;
    std::string s;
    char buf[1024];
    while (s.size() < 8192) {
        ssize_t r = read(fd.Get(), buf, sizeof(buf));
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) break;
        s.append(buf, static_cast<size_t>(r));
    }
    size_t at = s.find("\nUid:");
    if (at == std::string::npos) return -1;
    const char* p = s.c_str() + at + 5;
    char* end = nullptr;
    errno = 0;
    long long v = strtoll(p, &end, 10);
    if (errno || end == p || v < 0 || v > 0xffffffffLL) return -1;
    return v;
}

}  // namespace

// Steps 2.. of HandleConnection, after the peer identity and the in-flight slot are settled.
void ServeConnection(int app_fd, const CompanionEnv& env, uid_t uid, pid_t pid);

int InflightForTest() {
    std::lock_guard<std::mutex> lk(g_inflight_mu);
    return g_inflight;
}

int InflightForUidForTest(uid_t uid) {
    std::lock_guard<std::mutex> lk(g_inflight_mu);
    auto it = g_inflight_by_uid.find(uid);
    return it == g_inflight_by_uid.end() ? 0 : it->second;
}

bool SafeComponent(const std::string& s) {
    if (s.empty() || s == ".") return false;
    if (s.find('/') != std::string::npos) return false;
    if (s.find("..") != std::string::npos) return false;
    if (s.find('\0') != std::string::npos) return false;
    return true;
}

int ConnectUnix(const char* path, int timeout_ms) {
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    size_t n = strlen(path);
    if (n == 0 || n >= sizeof(addr.sun_path)) return -1;
    memcpy(addr.sun_path, path, n + 1);
    UniqueFd fd(socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0));
    if (fd.Get() < 0) return -1;
    int r;
    do {
        r = connect(fd.Get(), reinterpret_cast<sockaddr*>(&addr), sizeof(addr));
    } while (r != 0 && errno == EINTR);
    if (r != 0) {
        if (errno != EINPROGRESS) return -1;  // incl. EAGAIN: backlog full
        if (!WaitFd(fd.Get(), POLLOUT, MonoMs() + timeout_ms)) return -1;
        int err = 0;
        socklen_t len = sizeof(err);
        if (getsockopt(fd.Get(), SOL_SOCKET, SO_ERROR, &err, &len) != 0 || err != 0) return -1;
    }
    int fl = fcntl(fd.Get(), F_GETFL);
    if (fl < 0 || fcntl(fd.Get(), F_SETFL, fl & ~O_NONBLOCK) != 0) return -1;
    return fd.Release();
}

CompanionEnv DefaultEnv() {
    CompanionEnv e;
    e.connect_daemon = [] { return ConnectUnix(kDaemonSocketPath, kCompanionDaemonBudgetMs); };
    e.state_dir = kDefaultStateDir;
    e.now_ms = [] {
        return static_cast<int64_t>(std::chrono::duration_cast<std::chrono::milliseconds>(
                                        std::chrono::system_clock::now().time_since_epoch())
                                        .count());
    };
    e.pid_alive = &DefaultPidAlive;
    e.pid_uid_fn = &DefaultPidUid;
    e.kill_fn = [](pid_t pid, int sig) { return ::kill(pid, sig); };
    e.sleep_ms = [](int ms) { std::this_thread::sleep_for(std::chrono::milliseconds(ms)); };
    return e;
}

void WatchProcess(const CompanionEnv& env, pid_t pid, const std::string& package,
                  const std::vector<std::string>& sent_ids, int64_t reply_sent_ms) {
    int step = env.watch_step_ms > 0 ? env.watch_step_ms : 1000;
    int steps = env.watch_window_ms / step;
    if (steps < 1) steps = 1;
    if (steps > 600) steps = 600;
    for (int i = 0; i < steps; ++i) {
        env.sleep_ms(step);
        int64_t elapsed = env.now_ms() - reply_sent_ms;
        bool alive = env.pid_alive(pid);
        if (!alive) {
            if (elapsed < env.watch_window_ms) {
                AddStrike(env, package, sent_ids);
            } else {
                ClearStrikes(env, package);
            }
            return;
        }
        if (elapsed >= env.watch_window_ms) break;
    }
    ClearStrikes(env, package);  // survived the window (or the bounded loop ran out)
}

void HandleConnection(int app_fd, const CompanionEnv& env) {
    uid_t uid = 0;
    pid_t pid = 0;
    if (!PeerCred(app_fd, env, &uid, &pid)) {
        Log(kLogWarn, "SO_PEERCRED failed");
        SendEmpty(app_fd, env);
        return;
    }
    InflightSlot slot(uid, env);  // before any other work
    if (!slot.Held()) {
        Logf(kLogWarn, "too many connections (uid %u), empty reply", static_cast<unsigned>(uid));
        SendEmpty(app_fd, env);
        return;
    }
    ServeConnection(app_fd, env, uid, pid);
}

bool HandleConnectionAsync(int app_fd, const CompanionEnv& env) {
    uid_t uid = 0;
    pid_t pid = 0;
    if (!PeerCred(app_fd, env, &uid, &pid)) {
        Log(kLogWarn, "SO_PEERCRED failed");
        SendEmpty(app_fd, env);
        close(app_fd);
        return false;
    }
    std::shared_ptr<InflightSlot> slot;
    try {
        slot = std::make_shared<InflightSlot>(uid, env);
    } catch (...) {
    }
    if (!slot || !slot->Held()) {
        Logf(kLogWarn, "too many connections (uid %u), empty reply", static_cast<unsigned>(uid));
        slot.reset();
        SendEmpty(app_fd, env);
        close(app_fd);
        return false;
    }
    bool started = false;
    try {
        auto job = [env, app_fd, uid, pid, slot] {
            try {
                ServeConnection(app_fd, env, uid, pid);
            } catch (...) {
                Log(kLogError, "companion: exception while handling connection");
            }
            slot->Release();  // the job object may outlive the run (e.g. a test keeps it)
            close(app_fd);
        };
        if (env.spawn) {
            started = env.spawn(std::move(job));
        } else {
            std::thread(std::move(job)).detach();
            started = true;
        }
    } catch (...) {
        started = false;
    }
    if (!started) {
        Log(kLogError, "companion: cannot start a connection handler, empty reply");
        slot->Release();
        SendEmpty(app_fd, env);
        close(app_fd);
    }
    return started;
}

void ServeConnection(int app_fd, const CompanionEnv& env, uid_t uid, pid_t pid) {
    std::vector<uint8_t> frame;
    Request body;
    if (RecvFrame(app_fd, MonoMs() + env.app_read_timeout_ms, &frame, nullptr) != Io::kOk ||
        !DecodeRequest(frame.data(), frame.size(), &body)) {
        Log(kLogWarn, "bad app request");
        SendEmpty(app_fd, env);
        return;
    }
    if (!IsTargetUid(uid) || !SafeComponent(body.package)) {
        SendEmpty(app_fd, env);
        return;
    }
    const std::string& pkg = body.package;

    // Identity from the kernel, never from the body.
    auto fwd = EncodeRequest(Request{static_cast<uint32_t>(uid), pkg, body.process});
    if (fwd.empty()) {
        SendEmpty(app_fd, env);
        return;
    }

    std::vector<ModuleEntry> mods;
    FdList lib_fds;
    if (!QueryDaemon(env, fwd, &mods, &lib_fds)) {
        lib_fds.CloseAll();
        SendEmpty(app_fd, env);
        return;
    }
    if (mods.empty()) {
        SendEmpty(app_fd, env);
        return;
    }
    // Only a package the daemon confirmed (owned by the peer uid, with modules) touches state files.
    ProcessLeftoverSentinels(env, pkg, pid);

    std::vector<ModuleEntry> kept;
    FdList kept_fds;
    std::vector<std::string> kept_ids;
    kept_fds.Reserve(mods.size());  // Push below cannot throw after Take()
    for (size_t i = 0; i < mods.size(); ++i) {
        const std::string& id = mods[i].id;
        int f = lib_fds.Take(i);
        if (!SafeComponent(id) || PathExists(DisabledPath(env, pkg, id)) ||
            !WriteSentinel(env, pkg, id, pid)) {
            close(f);
            continue;
        }
        kept_fds.Push(f);
        kept_ids.push_back(id);
        kept.push_back(std::move(mods[i]));
    }

    auto reply = EncodeReply(kept);  // kept is a subset of a decoded reply: within limits
    bool sent = !reply.empty() &&
                SendAll(app_fd, reply, kept_fds.Raw(), MonoMs() + env.app_send_timeout_ms);
    kept_fds.CloseAll();  // the app has its own copies now
    if (!sent) {
        for (const auto& id : kept_ids) ClearSentinel(env, pkg, id, pid);
        if (reply.empty()) SendEmpty(app_fd, env);
        return;
    }
    if (kept_ids.empty()) return;

    StartWatcher(env, pid, pkg, kept_ids, env.now_ms());
    WaitForDone(app_fd, env, pkg, uid, pid, kept_ids);
}

}  // namespace vector::hyos

namespace {

void OnCompanionLoaded() { vector::hyos::Log(vector::hyos::kLogInfo, "hyos companion loaded"); }

// Called synchronously from the provider's single poll loop: must return quickly. The handler runs
// on a detached thread and closes fd; every other path closes it inside HandleConnectionAsync.
void OnModuleConnected(int fd) {
    try {
        vector::hyos::HandleConnectionAsync(fd, vector::hyos::DefaultEnv());
    } catch (...) {
        // DefaultEnv() threw (allocation): nothing took ownership yet.
        vector::hyos::Log(vector::hyos::kLogError, "companion: exception while dispatching connection");
        close(fd);
    }
}

}  // namespace

extern "C" __attribute__((visibility("default"), used)) ZygiskNextCompanionModule zn_companion_module =
    {ZYGISK_NEXT_API_VERSION, &OnCompanionLoaded, &OnModuleConnected};
