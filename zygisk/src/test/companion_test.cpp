#define VECTOR_HOST_TEST 1  // Termux clang defines __ANDROID__; keep the log hook a no-op on host
#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include <cassert>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <atomic>
#include <mutex>
#include <stdexcept>
#include <thread>

// single-TU host test (run.sh compiles one file)
#include "main/cpp/hyos/protocol.cpp"
#include "main/cpp/hyos/zn_entry.cpp"
#include "main/cpp/hyos/companion.cpp"

using namespace vector::hyos;

// ---------- helpers ----------

static std::string g_root;  // per-run temp root

static std::string NewStateDir() {
    static int n = 0;
    std::string d = g_root + "/s" + std::to_string(++n);
    assert(mkdir(d.c_str(), 0700) == 0);
    return d;
}

static int FdCount() {
    DIR* d = opendir("/proc/self/fd");
    assert(d);
    int n = 0;
    while (readdir(d)) ++n;
    closedir(d);
    return n;
}

static bool Exists(const std::string& p) {
    struct stat st;
    return lstat(p.c_str(), &st) == 0;
}

static std::string ReadFile(const std::string& p) {
    int fd = open(p.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return "<missing>";
    std::string s;
    char b[256];
    ssize_t r;
    while ((r = read(fd, b, sizeof(b))) > 0) s.append(b, static_cast<size_t>(r));
    close(fd);
    return s;
}

static void WriteFileT(const std::string& p, const std::string& content) {
    int fd = open(p.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    assert(fd >= 0);
    assert(write(fd, content.data(), content.size()) == static_cast<ssize_t>(content.size()));
    close(fd);
}

static void MkdirP(const std::string& p) {
    std::string cur;
    size_t i = 0;
    while (i <= p.size()) {
        size_t j = p.find('/', i);
        if (j == std::string::npos) j = p.size();
        cur = p.substr(0, j);
        if (!cur.empty()) mkdir(cur.c_str(), 0700);
        i = j + 1;
    }
}

// Blocking (5 s guarded) exact read.
static bool ReadExactT(int fd, uint8_t* buf, size_t n, std::vector<int>* fds) {
    size_t got = 0;
    while (got < n) {
        pollfd p{fd, POLLIN, 0};
        if (poll(&p, 1, 5000) <= 0) return false;
        iovec iov{buf + got, n - got};
        alignas(cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * 32)];
        msghdr m{};
        m.msg_iov = &iov;
        m.msg_iovlen = 1;
        m.msg_control = cbuf;
        m.msg_controllen = sizeof(cbuf);
        ssize_t r = recvmsg(fd, &m, MSG_CMSG_CLOEXEC);
        if (r <= 0) return false;
        for (cmsghdr* c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c)) {
            if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
                size_t k = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
                int* p2 = reinterpret_cast<int*>(CMSG_DATA(c));
                for (size_t i = 0; i < k; ++i) {
                    if (fds) fds->push_back(p2[i]);
                    else close(p2[i]);
                }
            }
        }
        got += static_cast<size_t>(r);
    }
    return true;
}

static uint32_t U32At(const uint8_t* p) {
    return p[0] | p[1] << 8 | p[2] << 16 | static_cast<uint32_t>(p[3]) << 24;
}

static bool ReadFrameT(int fd, std::vector<uint8_t>* out, std::vector<int>* fds) {
    out->assign(12, 0);
    if (!ReadExactT(fd, out->data(), 12, fds)) return false;
    uint32_t plen = U32At(out->data() + 8);
    if (plen > kMaxMsg) return false;
    out->resize(12 + plen);
    return plen == 0 || ReadExactT(fd, out->data() + 12, plen, fds);
}

static void SendAllT(int fd, const std::vector<uint8_t>& b) {
    size_t off = 0;
    while (off < b.size()) {
        ssize_t r = send(fd, b.data() + off, b.size() - off, MSG_NOSIGNAL);
        if (r <= 0) return;
        off += static_cast<size_t>(r);
    }
}

// The loader's "Reply received, module loading begins" frame.
static void SendAck(int fd) { SendAllT(fd, EncodeAck()); }

static std::string ReadAllFd(int fd) {
    std::string s;
    char b[256];
    ssize_t r;
    while ((r = read(fd, b, sizeof(b))) > 0) s.append(b, static_cast<size_t>(r));
    return s;
}

// Reads exactly n bytes (for pipes whose writer is still open).
static std::string ReadN(int fd, size_t n) {
    std::string s(n, '\0');
    size_t got = 0;
    while (got < n) {
        ssize_t r = read(fd, &s[got], n - got);
        if (r <= 0) return "<short>";
        got += static_cast<size_t>(r);
    }
    return s;
}

// ---------- fake daemon ----------

struct FakeDaemon {
    enum Mode { kReply, kEof, kHang } mode = kReply;
    std::vector<ModuleEntry> mods;
    std::vector<std::string> contents;  // one pipe read-end fd sent per entry
    bool keep_write_ends = false;
    std::vector<int> write_ends;
    int connects = 0;
    bool got_request = false;
    Request req;
    std::vector<std::thread> threads;

    std::function<int()> Hook() {
        return [this]() {
            ++connects;
            int sv[2];
            assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
            threads.emplace_back([this, fd = sv[1]] { Serve(fd); });
            return sv[0];
        };
    }

    void Serve(int fd) {
        std::vector<uint8_t> f;
        if (ReadFrameT(fd, &f, nullptr)) got_request = DecodeRequest(f.data(), f.size(), &req);
        if (mode == kEof) {
            close(fd);
            return;
        }
        if (mode == kHang) {
            uint8_t b;
            pollfd p{fd, POLLIN, 0};
            poll(&p, 1, 5000);  // returns when the companion gives up and closes
            (void)recv(fd, &b, 1, 0);
            close(fd);
            return;
        }
        std::vector<int> rds;
        for (const auto& c : contents) {
            int p[2];
            assert(pipe2(p, O_CLOEXEC) == 0);
            assert(write(p[1], c.data(), c.size()) == static_cast<ssize_t>(c.size()));
            if (keep_write_ends) write_ends.push_back(p[1]);
            else close(p[1]);
            rds.push_back(p[0]);
        }
        auto bytes = EncodeReply(mods);
        assert(!bytes.empty());
        iovec iov{bytes.data(), bytes.size()};
        alignas(cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * 32)];
        msghdr m{};
        m.msg_iov = &iov;
        m.msg_iovlen = 1;
        if (!rds.empty()) {
            m.msg_control = cbuf;
            m.msg_controllen = CMSG_SPACE(sizeof(int) * rds.size());
            cmsghdr* c = CMSG_FIRSTHDR(&m);
            c->cmsg_level = SOL_SOCKET;
            c->cmsg_type = SCM_RIGHTS;
            c->cmsg_len = CMSG_LEN(sizeof(int) * rds.size());
            memcpy(CMSG_DATA(c), rds.data(), sizeof(int) * rds.size());
        }
        assert(sendmsg(fd, &m, MSG_NOSIGNAL) == static_cast<ssize_t>(bytes.size()));
        for (int r : rds) close(r);
        close(fd);
    }

    void Join() {
        for (auto& t : threads) t.join();
        threads.clear();
    }
    void CloseWriteEnds() {
        for (int w : write_ends) close(w);
        write_ends.clear();
    }
};

// True if every reader of the pipe has been closed.
static bool ReadersClosed(int wfd) {
    char c = 'x';
    ssize_t r = write(wfd, &c, 1);
    return r == -1 && errno == EPIPE;
}

// ---------- app side ----------

struct AppResult {
    bool got = false;
    bool decoded = false;
    std::vector<ModuleEntry> mods;
    std::vector<int> fds;
};

static CompanionEnv TestEnv(const std::string& state_dir) {
    CompanionEnv e;
    e.state_dir = state_dir;
    e.now_ms = [] { return int64_t{1000000}; };
    e.pid_alive = [](pid_t) { return false; };
    e.sleep_ms = [](int) {};
    e.spawn_watcher = [](std::function<void()> job) { job(); };  // overridden where it matters
    e.app_read_timeout_ms = 2000;
    e.daemon_timeout_ms = 2000;
    e.done_wait_ms = 3000;
    return e;
}

static Request AppReq() { return Request{getuid(), "com.a", "com.a:remote"}; }

static AppResult RunApp(const CompanionEnv& env, const std::vector<uint8_t>& req,
                        const std::function<void(int, AppResult&)>& after = {}) {
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    std::thread comp([&env, fd = sv[1]] {
        HandleConnection(fd, env);
        close(fd);
    });
    AppResult res;
    SendAllT(sv[0], req);
    std::vector<uint8_t> f;
    res.got = ReadFrameT(sv[0], &f, &res.fds);
    if (res.got) res.decoded = DecodeReply(f.data(), f.size(), &res.mods);
    if (after) after(sv[0], res);
    close(sv[0]);
    comp.join();
    return res;
}

static void CloseAll(std::vector<int>& fds) {
    for (int f : fds) close(f);
    fds.clear();
}

static void ExpectEmpty(AppResult& r) {
    assert(r.got);
    assert(r.decoded);
    assert(r.mods.size() == 0);
    assert(r.fds.size() == 0);
}

static std::vector<ModuleEntry> TwoMods() {
    return {{"m1", "libm1.so", "cfg1"}, {"m2", "libm2.so", "cfg2"}};
}

// ---------- tests ----------

static void Bridge_DaemonDown_EmptyReply() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    env.connect_daemon = [] { return -1; };
    auto r = RunApp(env, EncodeRequest(AppReq()));
    ExpectEmpty(r);
    assert(FdCount() == before);
}

static void Bridge_DaemonEOF_EmptyReply() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mode = FakeDaemon::kEof;
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()));
    d.Join();
    ExpectEmpty(r);
    assert(d.connects == 1);
    assert(d.got_request);
    assert(FdCount() == before);
}

static void Bridge_DaemonTimeout_EmptyReply() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    env.daemon_timeout_ms = 200;
    FakeDaemon d;
    d.mode = FakeDaemon::kHang;
    env.connect_daemon = d.Hook();
    auto t0 = std::chrono::steady_clock::now();
    auto r = RunApp(env, EncodeRequest(AppReq()));
    auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                  std::chrono::steady_clock::now() - t0).count();
    d.Join();
    ExpectEmpty(r);
    assert(ms >= 150);
    assert(ms < 1500);
    assert(FdCount() == before);
}

static void Bridge_ForgedBodyUid_UsesPeerCred() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mode = FakeDaemon::kEof;
    env.connect_daemon = d.Hook();
    Request forged{0, "com.a", "com.a:remote"};  // claims root
    auto r = RunApp(env, EncodeRequest(forged));
    d.Join();
    ExpectEmpty(r);
    assert(d.got_request);
    assert(d.req.uid == static_cast<uint32_t>(getuid()));
    assert(d.req.uid != 0u);
    assert(d.req.package == "com.a");
    assert(d.req.process == "com.a:remote");
    assert(FdCount() == before);
}

static void Bridge_FdCountMismatch_EmptyReply() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"only-one"};
    d.keep_write_ends = true;
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()));
    d.Join();
    ExpectEmpty(r);
    assert(d.write_ends.size() == 1);
    assert(ReadersClosed(d.write_ends[0]));
    d.CloseWriteEnds();
    assert(!Exists(env.state_dir + "/sentinel/com.a/m1"));
    assert(FdCount() == before);
}

static void Bridge_NonTargetUid_EmptyReply() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    env.connect_daemon = d.Hook();
    env.peer_cred_override = [](int, uid_t* u, pid_t* p) {
        *u = 1000;
        *p = getpid();
        return true;
    };
    auto r = RunApp(env, EncodeRequest(Request{10123, "com.a", "com.a"}));
    d.Join();
    ExpectEmpty(r);
    assert(d.connects == 0);
    assert(FdCount() == before);
}

static void Bridge_PeerCredFails_EmptyReply() {
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    env.connect_daemon = d.Hook();
    env.peer_cred_override = [](int, uid_t*, pid_t*) { return false; };
    auto r = RunApp(env, EncodeRequest(AppReq()));
    d.Join();
    ExpectEmpty(r);
    assert(d.connects == 0);
}

static void Bridge_MalformedRequest_EmptyReply() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    env.connect_daemon = d.Hook();
    auto bytes = EncodeRequest(AppReq());
    bytes[0] = 'X';  // bad magic
    auto r = RunApp(env, bytes);
    // Oversized declared length
    auto bytes2 = EncodeRequest(AppReq());
    bytes2[8] = 0xFF; bytes2[9] = 0xFF; bytes2[10] = 0xFF; bytes2[11] = 0x7F;
    auto r2 = RunApp(env, bytes2);
    // Wrong type (a Done frame)
    auto r3 = RunApp(env, EncodeDone("m1"));
    d.Join();
    ExpectEmpty(r);
    ExpectEmpty(r2);
    ExpectEmpty(r3);
    assert(d.connects == 0);
    assert(FdCount() == before);
}

static void Bridge_PathTraversalPackage_EmptyReply() {
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(Request{getuid(), "..", "x"}));
    d.Join();
    ExpectEmpty(r);
    assert(d.connects == 0);
}

static void Bridge_HappyPath_RelaysReplyAndFds() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"content-of-m1", "content-of-m2"};
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()));
    d.Join();
    assert(r.got && r.decoded);
    assert(r.mods.size() == 2);
    assert(r.mods[0].id == "m1" && r.mods[0].lib_name == "libm1.so" && r.mods[0].config == "cfg1");
    assert(r.mods[1].id == "m2" && r.mods[1].lib_name == "libm2.so" && r.mods[1].config == "cfg2");
    assert(r.fds.size() == 2);
    assert(ReadAllFd(r.fds[0]) == "content-of-m1");
    assert(ReadAllFd(r.fds[1]) == "content-of-m2");
    CloseAll(r.fds);
    assert(FdCount() == before);
}

static void Sentinel_WrittenBeforeSend() {
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    env.connect_daemon = d.Hook();
    std::string s1 = env.state_dir + "/sentinel/com.a/m1";
    std::string s2 = env.state_dir + "/sentinel/com.a/m2";
    // "<pid> <written_ms> <index in reply order>"
    std::string expect1 = std::to_string(getpid()) + " 1000000 0\n";
    std::string expect2 = std::to_string(getpid()) + " 1000000 1\n";
    std::string seen1, seen2;
    auto r = RunApp(env, EncodeRequest(AppReq()), [&](int, AppResult&) {
        seen1 = ReadFile(s1);
        seen2 = ReadFile(s2);
    });
    d.Join();
    assert(r.mods.size() == 2);
    assert(seen1 == expect1);
    assert(seen2 == expect2);
    struct stat st;
    assert(stat((env.state_dir + "/sentinel/com.a").c_str(), &st) == 0);
    assert((st.st_mode & 0777) == 0700);
    CloseAll(r.fds);
}

static void Done_ClearsSentinel() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    env.connect_daemon = d.Hook();
    std::string s1 = env.state_dir + "/sentinel/com.a/m1";
    std::string s2 = env.state_dir + "/sentinel/com.a/m2";
    auto t0 = std::chrono::steady_clock::now();
    auto r = RunApp(env, EncodeRequest(AppReq()), [&](int fd, AppResult&) {
        SendAck(fd);
        SendAllT(fd, EncodeDone("m1"));
        SendAllT(fd, EncodeDone("unknown"));  // not sent in this connection: ignored
    });
    auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                  std::chrono::steady_clock::now() - t0).count();
    d.Join();
    assert(r.mods.size() == 2);
    assert(!Exists(s1));
    assert(Exists(s2));
    assert(ms < 2500);  // returned on app EOF, not after done_wait_ms
    CloseAll(r.fds);
    assert(FdCount() == before);
}

static void Done_AllCleared_ReturnsWithoutEOF() {
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    env.connect_daemon = d.Hook();
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    bool returned = false;
    std::thread comp([&] {
        HandleConnection(sv[1], env);
        returned = true;
    });
    SendAllT(sv[0], EncodeRequest(AppReq()));
    std::vector<uint8_t> f;
    std::vector<int> fds;
    assert(ReadFrameT(sv[0], &f, &fds));
    SendAck(sv[0]);
    SendAllT(sv[0], EncodeDone("m2"));
    SendAllT(sv[0], EncodeDone("m1"));
    comp.join();  // must return without the app closing
    assert(returned);
    d.Join();
    assert(!Exists(env.state_dir + "/sentinel/com.a/m1"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/m2"));
    close(sv[0]);
    close(sv[1]);
    CloseAll(fds);
}

static void Done_WaitBounded() {
    auto env = TestEnv(NewStateDir());
    env.done_wait_ms = 300;
    FakeDaemon d;
    d.mods = {{"m1", "l", ""}};
    d.contents = {"A"};
    env.connect_daemon = d.Hook();
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    auto t0 = std::chrono::steady_clock::now();
    std::thread comp([&] { HandleConnection(sv[1], env); });
    SendAllT(sv[0], EncodeRequest(AppReq()));
    std::vector<uint8_t> f;
    std::vector<int> fds;
    assert(ReadFrameT(sv[0], &f, &fds));
    SendAck(sv[0]);
    comp.join();  // app never closes, never sends Done
    auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                  std::chrono::steady_clock::now() - t0).count();
    d.Join();
    assert(ms >= 250);
    assert(ms < 1500);
    assert(ReadFile(env.state_dir + "/sentinel/com.a/m1") ==
           std::to_string(getpid()) + " 1000000 0\n");
    close(sv[0]);
    close(sv[1]);
    CloseAll(fds);
}

static void Sentinel_Leftover_DisablesModuleAndSkipsIt() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    MkdirP(env.state_dir + "/sentinel/com.a");
    WriteFileT(env.state_dir + "/sentinel/com.a/m1", "424242 5\n");  // owner dead (pid_alive=false)
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    d.keep_write_ends = true;
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) { SendAck(fd); });
    d.Join();
    assert(r.mods.size() == 1);
    assert(r.mods[0].id == "m2");
    assert(r.fds.size() == 1);
    assert(ReadN(r.fds[0], 1) == "B");
    assert(Exists(env.state_dir + "/disabled/com.a/m1"));
    assert(!Exists(env.state_dir + "/disabled/com.a/m2"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/m1"));
    assert(Exists(env.state_dir + "/sentinel/com.a/m2"));
    assert(ReadersClosed(d.write_ends[0]));
    CloseAll(r.fds);
    d.CloseWriteEnds();
    assert(FdCount() == before);
}

static void Sentinel_LiveOwnerRecent_NotLeftover() {
    auto env = TestEnv(NewStateDir());
    MkdirP(env.state_dir + "/sentinel/com.a");
    // Another live process of the same package is loading m1 right now (written 1 s ago).
    WriteFileT(env.state_dir + "/sentinel/com.a/m1", "777 999000\n");
    env.pid_alive = [](pid_t p) { return p == 777; };
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()));
    d.Join();
    assert(r.mods.size() == 2);
    assert(!Exists(env.state_dir + "/disabled/com.a/m1"));
    CloseAll(r.fds);
}

static void Sentinel_LiveOwnerStale_IsLeftover() {
    auto env = TestEnv(NewStateDir());
    MkdirP(env.state_dir + "/sentinel/com.a");
    // Live owner but 60 s old: module hung in init.
    WriteFileT(env.state_dir + "/sentinel/com.a/m1", "777 940000\n");
    env.pid_alive = [](pid_t p) { return p == 777; };
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()));
    d.Join();
    assert(r.mods.size() == 1);
    assert(r.mods[0].id == "m2");
    assert(Exists(env.state_dir + "/disabled/com.a/m1"));
    CloseAll(r.fds);
}

static void Disabled_Module_NotSent() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    MkdirP(env.state_dir + "/disabled/com.a");
    WriteFileT(env.state_dir + "/disabled/com.a/m1", "");
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    d.keep_write_ends = true;
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()));
    d.Join();
    assert(r.mods.size() == 1);
    assert(r.mods[0].id == "m2");
    assert(r.fds.size() == 1);
    assert(ReadN(r.fds[0], 1) == "B");
    assert(ReadersClosed(d.write_ends[0]));
    assert(!Exists(env.state_dir + "/sentinel/com.a/m1"));
    CloseAll(r.fds);
    d.CloseWriteEnds();
    assert(FdCount() == before);
}

static void PathTraversalId_Skipped() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mods = {{"../evil", "l1", ""}, {"a/b", "l2", ""}, {"", "l3", ""}, {"ok", "l4", ""}};
    d.contents = {"1", "2", "3", "4"};
    d.keep_write_ends = true;
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()));
    d.Join();
    assert(r.mods.size() == 1);
    assert(r.mods[0].id == "ok");
    assert(r.fds.size() == 1);
    assert(ReadN(r.fds[0], 1) == "4");
    assert(!Exists(env.state_dir + "/sentinel/evil"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/a"));
    assert(ReadersClosed(d.write_ends[0]));
    assert(ReadersClosed(d.write_ends[1]));
    assert(ReadersClosed(d.write_ends[2]));
    CloseAll(r.fds);
    d.CloseWriteEnds();
    assert(FdCount() == before);
}

static void SafeComponent_Cases() {
    assert(SafeComponent("com.a"));
    assert(SafeComponent("m1"));
    assert(!SafeComponent(""));
    assert(!SafeComponent("."));
    assert(!SafeComponent(".."));
    assert(!SafeComponent("a/b"));
    assert(!SafeComponent("..x"));
    assert(!SafeComponent(std::string("a\0b", 3)));
    // Native module ids are "<modulePkg>:<lib>".
    assert(SafeComponent("com.a.b:libfoo.so"));
    assert(SafeComponent("com.a.b:libandroidx.graphics.path.so"));
    assert(!SafeComponent("com.a.b:../x.so"));
}

static void NativeIds_ColonAccepted_SlashRejected() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mods = {{"com.a.b:libfoo.so", "libfoo.so", ""}, {"a/b", "l2", ""}, {"a:../x", "l3", ""}};
    d.contents = {"1", "2", "3"};
    d.keep_write_ends = true;
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) { SendAck(fd); });
    d.Join();
    assert(r.mods.size() == 1);
    assert(r.mods[0].id == "com.a.b:libfoo.so");
    assert(r.fds.size() == 1);
    assert(Exists(env.state_dir + "/sentinel/com.a/com.a.b:libfoo.so"));
    CloseAll(r.fds);
    d.CloseWriteEnds();
    assert(FdCount() == before);
}

struct FakeClock {
    int64_t t = 1000;
    int sleeps = 0;
};

static CompanionEnv WatchEnv(const std::string& dir, FakeClock* c, bool alive) {
    auto env = TestEnv(dir);
    env.now_ms = [c] { return c->t; };
    env.mono_ms = [c] { return c->t; };  // the watch window runs on the monotonic clock
    env.sleep_ms = [c](int ms) {
        c->t += ms;
        ++c->sleeps;
    };
    env.pid_alive = [alive](pid_t) { return alive; };
    return env;
}

// Three early deaths while modules were unfinished: strikes count; the third blames only the first.
static void Strikes_ThreeEarlyDeaths_FirstUnfinishedDisabled() {
    std::string dir = NewStateDir();
    std::string strikes = dir + "/strikes/com.a";
    std::vector<std::string> ids{"m1", "m2"};
    MkdirP(dir + "/sentinel/com.a");
    WriteFileT(dir + "/sentinel/com.a/m1", "4242 1000 0\n");
    WriteFileT(dir + "/sentinel/com.a/m2", "4242 1000 1\n");
    FakeClock c;
    auto env = WatchEnv(dir, &c, false);
    WatchProcess(env, 4242, "com.a", ids, c.t);
    assert(c.sleeps == 1);
    assert(ReadFile(strikes) == "1\n");
    assert(!Exists(dir + "/disabled/com.a/m1"));
    WatchProcess(env, 4242, "com.a", ids, c.t);
    assert(ReadFile(strikes) == "2\n");
    assert(!Exists(dir + "/disabled/com.a/m1"));
    WatchProcess(env, 4242, "com.a", ids, c.t);
    assert(Exists(dir + "/disabled/com.a/m1"));
    assert(!Exists(dir + "/disabled/com.a/m2"));
    assert(!Exists(strikes));
}

// With a wait_exit hook the watcher waits ONCE for the whole window (no per-step polling), and an
// early exit still counts as a strike.
static void Watch_WaitExit_SingleWaitForWindow() {
    std::string dir = NewStateDir();
    MkdirP(dir + "/sentinel/com.a");
    WriteFileT(dir + "/sentinel/com.a/m1", "4242 1000 0\n");
    FakeClock c;
    auto env = WatchEnv(dir, &c, false);  // pid is dead when checked
    int waits = 0;
    int asked = 0;
    env.wait_exit = [&](pid_t, int ms) {
        ++waits;
        asked = ms;
        c.t += 2000;  // the process died 2 s into the window
    };
    WatchProcess(env, 4242, "com.a", {"m1"}, c.t);
    assert(waits == 1 && c.sleeps == 0);
    assert(asked == env.watch_window_ms);
    assert(ReadFile(dir + "/strikes/com.a") == "1\n");

    // A process that outlives the window: one wait, the strike counter is cleared.
    FakeClock c2;
    auto env2 = WatchEnv(dir, &c2, true);
    int waits2 = 0;
    env2.wait_exit = [&](pid_t, int ms) {
        ++waits2;
        c2.t += ms;
    };
    WatchProcess(env2, 4242, "com.a", {"m1"}, c2.t);
    assert(waits2 == 1 && c2.sleeps == 0);
    assert(!Exists(dir + "/strikes/com.a"));
}

// Every module finished init (no sentinel of the pid left), then the app died early three times:
// nobody can be blamed => no strike is counted, nothing is ever disabled (never "disable all").
static void Strikes_AllFinished_NoStrikeNoDisable() {
    std::string dir = NewStateDir();
    MkdirP(dir + "/strikes");
    WriteFileT(dir + "/strikes/com.a", "2\n");
    FakeClock c;
    auto env = WatchEnv(dir, &c, false);
    for (int i = 0; i < 3; ++i) WatchProcess(env, 4242, "com.a", {"m1", "m2"}, c.t);
    assert(!Exists(dir + "/strikes/com.a"));  // reset
    assert(!Exists(dir + "/disabled"));
    // Same when a concurrent process of the package overwrote the sentinels (other owner pid).
    MkdirP(dir + "/sentinel/com.a");
    WriteFileT(dir + "/sentinel/com.a/m1", "9999 1000 0\n");
    WriteFileT(dir + "/strikes/com.a", "2\n");
    WatchProcess(env, 4242, "com.a", {"m1", "m2"}, c.t);
    assert(!Exists(dir + "/strikes/com.a"));
    assert(!Exists(dir + "/disabled"));
    assert(ReadFile(dir + "/sentinel/com.a/m1") == "9999 1000 0\n");  // not ours: untouched
}

static void Strikes_Survive10s_ClearsStrikes() {
    std::string dir = NewStateDir();
    MkdirP(dir + "/strikes");
    WriteFileT(dir + "/strikes/com.a", "2\n");
    FakeClock c;
    auto env = WatchEnv(dir, &c, true);
    WatchProcess(env, 4242, "com.a", {"m1"}, c.t);
    assert(c.sleeps == 10);
    assert(!Exists(dir + "/strikes/com.a"));
    assert(!Exists(dir + "/disabled/com.a/m1"));
}

static void Strikes_DeathAfterWindow_NotAStrike() {
    std::string dir = NewStateDir();
    FakeClock c;
    auto env = WatchEnv(dir, &c, true);
    int64_t sent = c.t;
    c.t += 9500;  // reply sent long ago; first poll lands past the window
    env.pid_alive = [](pid_t) { return false; };
    WatchProcess(env, 4242, "com.a", {"m1"}, sent);
    assert(!Exists(dir + "/strikes/com.a"));
}

static void Watcher_Bounded_WhenClockStuck() {
    std::string dir = NewStateDir();
    FakeClock c;
    auto env = WatchEnv(dir, &c, true);
    env.sleep_ms = [&c](int) { ++c.sleeps; };  // clock never advances
    WatchProcess(env, 4242, "com.a", {"m1"}, c.t);
    assert(c.sleeps == 10);
}

static void Watcher_ScheduledWithSentIds() {
    auto env = TestEnv(NewStateDir());
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    env.connect_daemon = d.Hook();
    std::vector<std::function<void()>> jobs;
    env.spawn_watcher = [&jobs](std::function<void()> j) { jobs.push_back(std::move(j)); };
    MkdirP(env.state_dir + "/strikes");
    WriteFileT(env.state_dir + "/strikes/com.a", "2\n");
    auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) { SendAck(fd); });
    d.Join();
    assert(r.mods.size() == 2);
    assert(jobs.size() == 1);
    // pid_alive=false => third strike. Neither module sent kDone: only the first unfinished one
    // (m1, reply order) is blamed; m2 never started, its sentinel is just removed.
    jobs[0]();
    assert(Exists(env.state_dir + "/disabled/com.a/m1"));
    assert(!Exists(env.state_dir + "/disabled/com.a/m2"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/m1"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/m2"));
    assert(!Exists(env.state_dir + "/strikes/com.a"));
    CloseAll(r.fds);
}

static void Watcher_NotScheduled_WhenNothingSent() {
    auto env = TestEnv(NewStateDir());
    env.connect_daemon = [] { return -1; };
    int jobs = 0;
    env.spawn_watcher = [&jobs](std::function<void()>) { ++jobs; };
    auto r = RunApp(env, EncodeRequest(AppReq()));
    ExpectEmpty(r);
    assert(jobs == 0);
}

static void Watchers_CappedAt16() {
    auto env = TestEnv(NewStateDir());
    std::vector<std::function<void()>> jobs;
    env.spawn_watcher = [&jobs](std::function<void()> j) { jobs.push_back(std::move(j)); };
    env.pid_alive = [](pid_t) { return true; };  // survive => no disabling side effects
    for (int i = 0; i < kMaxWatchers + 1; ++i) {
        FakeDaemon d;
        d.mods = {{"m1", "l", ""}};
        d.contents = {"A"};
        env.connect_daemon = d.Hook();
        auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) {
            SendAck(fd);
            SendAllT(fd, EncodeDone("m1"));
        });
        d.Join();
        assert(r.mods.size() == 1);
        CloseAll(r.fds);
    }
    assert(jobs.size() == static_cast<size_t>(kMaxWatchers));
    for (auto& j : jobs) j();  // release the slots
    jobs.clear();
    FakeDaemon d;
    d.mods = {{"m1", "l", ""}};
    d.contents = {"A"};
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) {
        SendAck(fd);
        SendAllT(fd, EncodeDone("m1"));
    });
    d.Join();
    CloseAll(r.fds);
    assert(jobs.size() == 1);
    jobs[0]();
}

static void ConnectUnix_Missing_ReturnsMinus1() {
    int before = FdCount();
    std::string p = g_root + "/nope.sock";
    assert(ConnectUnix(p.c_str(), 200) == -1);
    assert(FdCount() == before);
}

static void ConnectUnix_Listening_Connects() {
    std::string p = g_root + "/l.sock";
    int l = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    sockaddr_un a{};
    a.sun_family = AF_UNIX;
    assert(p.size() < sizeof(a.sun_path));
    memcpy(a.sun_path, p.c_str(), p.size() + 1);
    assert(bind(l, reinterpret_cast<sockaddr*>(&a), sizeof(a)) == 0);
    assert(listen(l, 4) == 0);
    int c = ConnectUnix(p.c_str(), 500);
    assert(c >= 0);
    int fl = fcntl(c, F_GETFL);
    assert((fl & O_NONBLOCK) == 0);
    assert((fcntl(c, F_GETFD) & FD_CLOEXEC) == FD_CLOEXEC);
    close(c);
    close(l);
    unlink(p.c_str());
}

static void CompanionModule_Exported() {
    assert(zn_companion_module.target_api_version == ZYGISK_NEXT_API_VERSION);
    assert(zn_companion_module.onModuleConnected != nullptr);
}

// The provider closes the fd it passes to onModuleConnected as soon as the callback returns; the
// handler must keep working on its own copy (device: the thread's read failed with EBADF).
static void OnModuleConnected_ProviderClosesFdAfterReturn_HandlerStillServes() {
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    zn_companion_module.onModuleConnected(sv[1]);
    close(sv[1]);  // what the provider does right after the callback returns
    std::vector<uint8_t> req = EncodeRequest(Request{getuid(), "com.example.app", "com.example.app"});
    assert(write(sv[0], req.data(), req.size()) == static_cast<ssize_t>(req.size()));
    std::vector<uint8_t> f;
    std::vector<ModuleEntry> mods;
    assert(ReadFrameT(sv[0], &f, nullptr));  // a reply arrives (empty: no daemon on the host)
    assert(DecodeReply(f.data(), f.size(), &mods) && mods.empty());
    // The detached handler releases its in-flight slot only after sending the reply; wait (bounded)
    // so later tests that count slots do not see it.
    for (int i = 0; i < 500 && InflightForTest() != 0; ++i)
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    assert(InflightForTest() == 0);
    close(sv[0]);
}

// ---------- fix round 1 ----------

static void Leftover_ForgedPackage_VictimSentinelsUntouched() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    MkdirP(env.state_dir + "/sentinel/com.victim");
    WriteFileT(env.state_dir + "/sentinel/com.victim/m1", "424242 5\n");  // owner dead
    FakeDaemon d;  // daemon rejects the forged package: empty reply
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(Request{getuid(), "com.victim", "com.victim"}));
    d.Join();
    ExpectEmpty(r);
    assert(d.connects == 1);
    assert(ReadFile(env.state_dir + "/sentinel/com.victim/m1") == "424242 5\n");
    assert(!Exists(env.state_dir + "/disabled/com.victim/m1"));
    assert(!Exists(env.state_dir + "/disabled"));
    assert(FdCount() == before);
}

// Waits (bounded) until the counter reaches `want`.
static bool WaitCount(const std::function<int()>& f, int want) {
    for (int i = 0; i < 500; ++i) {
        if (f() == want) return true;
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    return false;
}

// Starts `n` handlers whose apps never send a request (each holds an in-flight slot).
struct Holders {
    std::vector<int> app_ends;
    std::vector<std::thread> threads;
    void Start(const CompanionEnv& env, int n) {
        for (int i = 0; i < n; ++i) {
            int sv[2];
            assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
            app_ends.push_back(sv[0]);
            threads.emplace_back([&env, fd = sv[1]] {
                HandleConnection(fd, env);
                close(fd);
            });
        }
    }
    void Release() {
        for (int f : app_ends) close(f);  // EOF => handlers return
        for (auto& t : threads) t.join();
        app_ends.clear();
        threads.clear();
    }
};

static void Limit_PerUidCap_EmptyReplyAndCounterReleased() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    env.app_read_timeout_ms = 5000;
    env.max_inflight = 32;
    env.max_inflight_per_uid = 4;
    FakeDaemon d;
    d.mods = {{"m1", "l", ""}};
    d.contents = {"A"};
    env.connect_daemon = d.Hook();
    uid_t me = getuid();
    Holders h;
    h.Start(env, 4);
    assert(WaitCount([me] { return InflightForUidForTest(me); }, 4));
    assert(InflightForTest() == 4);
    auto r = RunApp(env, EncodeRequest(AppReq()));  // 5th from the same uid
    ExpectEmpty(r);
    assert(d.connects == 0);
    assert(InflightForUidForTest(me) == 4);  // rejected one released its (non-)slot
    h.Release();
    assert(InflightForUidForTest(me) == 0);
    assert(InflightForTest() == 0);
    // Slots are usable again.
    auto r2 = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) {
        SendAck(fd);
        SendAllT(fd, EncodeDone("m1"));
    });
    d.Join();
    assert(r2.mods.size() == 1);
    assert(d.connects == 1);
    CloseAll(r2.fds);
    assert(InflightForTest() == 0);
    assert(FdCount() == before);
}

static void Limit_GlobalCap_EmptyReply() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    env.app_read_timeout_ms = 5000;
    env.max_inflight = 2;
    env.max_inflight_per_uid = 4;
    // Each socket gets a distinct uid so only the global cap can trigger.
    std::atomic<int> next_uid{10100};
    env.peer_cred_override = [&next_uid](int, uid_t* u, pid_t* p) {
        *u = static_cast<uid_t>(next_uid.fetch_add(1));
        *p = getpid();
        return true;
    };
    FakeDaemon d;
    env.connect_daemon = d.Hook();
    Holders h;
    h.Start(env, 2);
    assert(WaitCount([] { return InflightForTest(); }, 2));
    auto r = RunApp(env, EncodeRequest(AppReq()));
    ExpectEmpty(r);
    assert(d.connects == 0);
    assert(InflightForTest() == 2);
    h.Release();
    assert(InflightForTest() == 0);
    assert(InflightForUidForTest(10100) == 0);
    assert(InflightForUidForTest(10101) == 0);
    assert(InflightForUidForTest(10102) == 0);
    assert(FdCount() == before);
}

static void Limit_CountersZero_AfterNormalAndErrorExits() {
    uid_t me = getuid();
    {   // normal (modules sent, Done received)
        auto env = TestEnv(NewStateDir());
        FakeDaemon d;
        d.mods = TwoMods();
        d.contents = {"A", "B"};
        env.connect_daemon = d.Hook();
        auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) {
            SendAck(fd);
            SendAllT(fd, EncodeDone("m1"));
            SendAllT(fd, EncodeDone("m2"));
        });
        d.Join();
        assert(r.mods.size() == 2);
        CloseAll(r.fds);
        assert(InflightForTest() == 0);
        assert(InflightForUidForTest(me) == 0);
    }
    {   // daemon down
        auto env = TestEnv(NewStateDir());
        env.connect_daemon = [] { return -1; };
        auto r = RunApp(env, EncodeRequest(AppReq()));
        ExpectEmpty(r);
        assert(InflightForTest() == 0);
        assert(InflightForUidForTest(me) == 0);
    }
    {   // malformed request
        auto env = TestEnv(NewStateDir());
        env.connect_daemon = [] { return -1; };
        auto r = RunApp(env, EncodeDone("x"));
        ExpectEmpty(r);
        assert(InflightForTest() == 0);
    }
    {   // non-target uid
        auto env = TestEnv(NewStateDir());
        env.connect_daemon = [] { return -1; };
        env.peer_cred_override = [](int, uid_t* u, pid_t* p) {
            *u = 1000;
            *p = getpid();
            return true;
        };
        auto r = RunApp(env, EncodeRequest(AppReq()));
        ExpectEmpty(r);
        assert(InflightForTest() == 0);
        assert(InflightForUidForTest(1000) == 0);
    }
}

// Intended behaviour (controller ruling I3): init slower than done_wait_ms is treated as a hang.
// Here the process cannot be verified (TestEnv has no pid_uid_fn/kill_fn), so no kill: the sentinel
// stays and the next start disables the module (the kill path is covered by the Hang_* tests).
static void Sentinel_DoneTimeout_LeavesSentinelAndNextStartDisables() {
    auto env = TestEnv(NewStateDir());
    env.done_wait_ms = 200;
    env.sentinel_in_progress_ms = 500;
    std::atomic<int64_t> now{1000000};
    env.now_ms = [&now] { return now.load(); };
    std::atomic<pid_t> peer{5001};
    env.peer_cred_override = [&peer](int, uid_t* u, pid_t* p) {
        *u = getuid();
        *p = peer.load();
        return true;
    };
    env.pid_alive = [](pid_t p) { return p == 5001; };  // first process is still alive (slow init)
    std::string s1 = env.state_dir + "/sentinel/com.a/m1";
    {
        FakeDaemon d;
        d.mods = {{"m1", "l", ""}};
        d.contents = {"A"};
        env.connect_daemon = d.Hook();
        auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) {
            SendAck(fd);
            std::this_thread::sleep_for(std::chrono::milliseconds(400));  // init > done window
            SendAllT(fd, EncodeDone("m1"));                                // too late: not read
        });
        d.Join();
        assert(r.mods.size() == 1);
        CloseAll(r.fds);
    }
    assert(ReadFile(s1) == "5001 1000000 0\n");
    assert(!Exists(env.state_dir + "/disabled/com.a/m1"));
    // Next process of the package starts after the stale threshold.
    now = 1000000 + 501;
    peer = 5002;
    FakeDaemon d;
    d.mods = {{"m1", "l", ""}};
    d.contents = {"A"};
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()));
    d.Join();
    ExpectEmpty(r);
    assert(Exists(env.state_dir + "/disabled/com.a/m1"));
    assert(!Exists(s1));
}

// ---------- final fix wave: C1 (hung init => disable pending + SIGKILL) ----------

struct KillRec {
    std::mutex mu;
    std::vector<std::pair<pid_t, int>> calls;
};

// Env for the hang tests: peer pid 5001 with our uid, /proc uid lookup and kill() faked.
static CompanionEnv HangEnv(KillRec* k, int64_t proc_uid) {
    auto env = TestEnv(NewStateDir());
    env.done_wait_ms = 200;
    env.peer_cred_override = [](int, uid_t* u, pid_t* p) {
        *u = getuid();
        *p = 5001;
        return true;
    };
    env.pid_alive = [](pid_t p) { return p == 5001; };
    env.pid_uid_fn = [proc_uid](pid_t p) -> int64_t { return p == 5001 ? proc_uid : -1; };
    env.kill_fn = [k](pid_t p, int sig) {
        std::lock_guard<std::mutex> lk(k->mu);
        k->calls.emplace_back(p, sig);
        return 0;
    };
    return env;
}

// App side that receives the reply, sends Done for `done_ids`, then (if keep_open) stays connected
// until the handler returns.
static void RunHang(const CompanionEnv& env, FakeDaemon& d, const std::vector<std::string>& done_ids,
                    bool keep_open) {
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    std::thread comp([&env, fd = sv[1]] {
        HandleConnection(fd, env);
        close(fd);
    });
    SendAllT(sv[0], EncodeRequest(AppReq()));
    std::vector<uint8_t> f;
    std::vector<int> fds;
    assert(ReadFrameT(sv[0], &f, &fds));
    SendAck(sv[0]);
    for (const auto& id : done_ids) SendAllT(sv[0], EncodeDone(id));
    if (!keep_open) close(sv[0]);
    comp.join();
    if (keep_open) close(sv[0]);
    d.Join();
    CloseAll(fds);
}

static void Hang_DoneTimeout_DisablesPendingAndKills() {
    KillRec k;
    auto env = HangEnv(&k, getuid());
    FakeDaemon d;
    d.mods = {{"m1", "l", ""}};
    d.contents = {"A"};
    env.connect_daemon = d.Hook();
    RunHang(env, d, {}, true);
    assert(k.calls.size() == 1);
    assert(k.calls[0].first == 5001);
    assert(k.calls[0].second == SIGKILL);
    assert(Exists(env.state_dir + "/disabled/com.a/m1"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/m1"));
}

static void Hang_AlreadyDone_NotKilled() {
    KillRec k;
    auto env = HangEnv(&k, getuid());
    FakeDaemon d;
    d.mods = {{"m1", "l", ""}};
    d.contents = {"A"};
    env.connect_daemon = d.Hook();
    RunHang(env, d, {"m1"}, true);
    assert(k.calls.empty());
    assert(!Exists(env.state_dir + "/disabled/com.a/m1"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/m1"));
}

static void Hang_PeerClosed_NotKilled() {
    KillRec k;
    auto env = HangEnv(&k, getuid());
    FakeDaemon d;
    d.mods = {{"m1", "l", ""}};
    d.contents = {"A"};
    env.connect_daemon = d.Hook();
    RunHang(env, d, {}, false);  // app end closed without Done (it crashed): next start decides
    assert(k.calls.empty());
    assert(!Exists(env.state_dir + "/disabled/com.a/m1"));
    assert(Exists(env.state_dir + "/sentinel/com.a/m1"));
    // The open-check itself: a closed peer is never "still open".
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    assert(PeerOpen(sv[1]));
    SendAllT(sv[0], EncodeDone("late"));  // unread data does not count as closed
    assert(PeerOpen(sv[1]));
    close(sv[0]);
    assert(!PeerOpen(sv[1]));
    close(sv[1]);
}

static void Hang_PidUidMismatch_NotKilled() {
    for (int64_t proc_uid : {static_cast<int64_t>(getuid()) + 1, int64_t{-1}}) {  // other uid / gone
        KillRec k;
        auto env = HangEnv(&k, proc_uid);
        FakeDaemon d;
        d.mods = {{"m1", "l", ""}};
        d.contents = {"A"};
        env.connect_daemon = d.Hook();
        RunHang(env, d, {}, true);
        assert(k.calls.empty());
        assert(!Exists(env.state_dir + "/disabled/com.a/m1"));
        assert(Exists(env.state_dir + "/sentinel/com.a/m1"));  // next start still decides
    }
}

static void Hang_OnlyPendingModulesDisabled() {
    KillRec k;
    auto env = HangEnv(&k, getuid());
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    env.connect_daemon = d.Hook();
    RunHang(env, d, {"m1"}, true);
    assert(k.calls.size() == 1 && k.calls[0].first == 5001);
    assert(!Exists(env.state_dir + "/disabled/com.a/m1"));
    assert(Exists(env.state_dir + "/disabled/com.a/m2"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/m1"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/m2"));
}

static void Hang_DefaultPidUid_ReadsProcStatus() {
    assert(DefaultPidUid(getpid()) == static_cast<int64_t>(getuid()));
    assert(DefaultPidUid(0x7ffffff0) == -1);
    auto e = DefaultEnv();
    assert(e.kill_fn && e.pid_uid_fn);
    // An env without the hooks never kills.
    CompanionEnv bare;
    assert(!bare.kill_fn && !bare.pid_uid_fn);
}

// ---------- final fix wave: I1 (async dispatch) ----------

struct Spawned {
    std::vector<std::thread> threads;
    int calls = 0;
    void JoinAll() {
        for (auto& t : threads) t.join();
        threads.clear();
    }
};

static void OnModuleConnected_ReturnsImmediately_WhileHandlerBlocks() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    env.app_read_timeout_ms = 5000;  // the handler would block this long on a silent peer
    env.connect_daemon = [] { return -1; };
    Spawned sp;
    env.spawn = [&sp](std::function<void()> job) {
        ++sp.calls;
        sp.threads.emplace_back(std::move(job));
        return true;
    };
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    auto t0 = std::chrono::steady_clock::now();
    assert(HandleConnectionAsync(sv[1], env));
    auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                  std::chrono::steady_clock::now() - t0).count();
    assert(ms < 200);
    assert(sp.calls == 1);
    assert(InflightForTest() == 1);  // the slot is held by the running handler
    close(sv[0]);                    // handler sees EOF and finishes
    sp.JoinAll();
    assert(InflightForTest() == 0);
    assert(FdCount() == before);  // the handler closed sv[1]
}

static void OnModuleConnected_OverCap_NoThreadSpawned() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    env.max_inflight = 0;
    Spawned sp;
    env.spawn = [&sp](std::function<void()>) {
        ++sp.calls;
        return true;
    };
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    assert(!HandleConnectionAsync(sv[1], env));
    assert(sp.calls == 0);
    std::vector<uint8_t> f;
    std::vector<ModuleEntry> mods;
    assert(ReadFrameT(sv[0], &f, nullptr));
    assert(DecodeReply(f.data(), f.size(), &mods) && mods.empty());
    assert(!ReadFrameT(sv[0], &f, nullptr));  // companion end closed
    close(sv[0]);
    assert(InflightForTest() == 0);
    assert(FdCount() == before);
}

static void OnModuleConnected_SpawnFails_EmptyReplyAndFdClosed() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    env.spawn = [](std::function<void()>) { return false; };
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    assert(!HandleConnectionAsync(sv[1], env));
    std::vector<uint8_t> f;
    std::vector<ModuleEntry> mods;
    assert(ReadFrameT(sv[0], &f, nullptr));
    assert(DecodeReply(f.data(), f.size(), &mods) && mods.empty());
    assert(!ReadFrameT(sv[0], &f, nullptr));
    close(sv[0]);
    assert(InflightForTest() == 0);
    // Throwing spawn is a failure too.
    env.spawn = [](std::function<void()>) -> bool { throw std::runtime_error("no threads"); };
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    assert(!HandleConnectionAsync(sv[1], env));
    assert(ReadFrameT(sv[0], &f, nullptr));
    assert(!ReadFrameT(sv[0], &f, nullptr));
    close(sv[0]);
    assert(InflightForTest() == 0);
    assert(FdCount() == before);
}

static void SlotReleasedWhenAsyncHandlerFinishes() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    env.connect_daemon = [] { return -1; };
    std::vector<std::function<void()>> jobs;
    env.spawn = [&jobs](std::function<void()> j) {
        jobs.push_back(std::move(j));
        return true;
    };
    uid_t me = getuid();
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    assert(HandleConnectionAsync(sv[1], env));
    assert(jobs.size() == 1);
    assert(InflightForTest() == 1 && InflightForUidForTest(me) == 1);
    SendAllT(sv[0], EncodeRequest(AppReq()));
    jobs[0]();  // runs the handler synchronously; the job object stays alive afterwards
    assert(InflightForTest() == 0 && InflightForUidForTest(me) == 0);
    std::vector<uint8_t> f;
    std::vector<ModuleEntry> mods;
    assert(ReadFrameT(sv[0], &f, nullptr));
    assert(DecodeReply(f.data(), f.size(), &mods) && mods.empty());
    assert(!ReadFrameT(sv[0], &f, nullptr));  // fd closed by the job
    close(sv[0]);
    jobs.clear();
    assert(InflightForTest() == 0);
    assert(FdCount() == before);
}

// ---------- final fix wave: I2 (one shared daemon deadline) ----------

static void DaemonBudget_SharedByConnectAndExchange() {
    auto env = TestEnv(NewStateDir());
    env.daemon_timeout_ms = 600;
    FakeDaemon d;
    d.mode = FakeDaemon::kHang;
    auto hook = d.Hook();
    env.connect_daemon = [hook] {
        std::this_thread::sleep_for(std::chrono::milliseconds(400));  // slow connect
        return hook();
    };
    auto t0 = std::chrono::steady_clock::now();
    auto r = RunApp(env, EncodeRequest(AppReq()));
    auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                  std::chrono::steady_clock::now() - t0).count();
    d.Join();
    ExpectEmpty(r);
    assert(ms >= 550);
    assert(ms < 900);  // separate budgets would take >= 1000
    assert(CompanionEnv{}.daemon_timeout_ms == kCompanionDaemonBudgetMs);
    assert(kCompanionDaemonBudgetMs == 1200);
    assert(CompanionEnv{}.app_read_timeout_ms == 1500 && CompanionEnv{}.app_send_timeout_ms == 1500);
}

// ---------- kAck + first-unfinished blame ----------

// Waits (bounded) until the companion closes its end of `fd`.
static void WaitCompanionClosed(int fd) {
    pollfd p{fd, POLLIN, 0};
    for (int i = 0; i < 50; ++i) {
        if (poll(&p, 1, 100) > 0) {
            char c;
            if (recv(fd, &c, 1, MSG_DONTWAIT) == 0) return;
        }
    }
}

// (1) No ack: delivery failed, not a module fault. Sentinels removed; no marker, strike, watcher, kill.
static void Ack_Missing_ClearsSentinels_NoMarkerNoStrikeNoWatcher() {
    assert(CompanionEnv{}.ack_wait_ms == 3000);
    enum { kTimeout, kEof, kBadFrame };
    for (int mode : {kTimeout, kEof, kBadFrame}) {
        int before = FdCount();
        KillRec k;
        auto env = HangEnv(&k, getuid());
        env.ack_wait_ms = 200;
        int jobs = 0;
        env.spawn_watcher = [&jobs](std::function<void()>) { ++jobs; };
        MkdirP(env.state_dir + "/strikes");
        WriteFileT(env.state_dir + "/strikes/com.a", "2\n");
        FakeDaemon d;
        d.mods = TwoMods();
        d.contents = {"A", "B"};
        env.connect_daemon = d.Hook();
        auto t0 = std::chrono::steady_clock::now();
        auto r = RunApp(env, EncodeRequest(AppReq()), [mode](int fd, AppResult&) {
            if (mode == kBadFrame) SendAllT(fd, EncodeDone("m1"));  // a Done is not an ack
            if (mode == kTimeout) WaitCompanionClosed(fd);           // stays connected, silent
        });
        auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                      std::chrono::steady_clock::now() - t0).count();
        d.Join();
        assert(r.mods.size() == 2);
        if (mode == kTimeout) assert(ms >= 150 && ms < 1500);
        assert(!Exists(env.state_dir + "/sentinel/com.a/m1"));
        assert(!Exists(env.state_dir + "/sentinel/com.a/m2"));
        assert(!Exists(env.state_dir + "/disabled"));
        assert(ReadFile(env.state_dir + "/strikes/com.a") == "2\n");
        assert(jobs == 0);
        assert(k.calls.empty());
        CloseAll(r.fds);
        assert(FdCount() == before);
    }
}

// (2) Ack, then no kDone for A, B, C (A first): only A is disabled; B and C never started.
static void Hang_ThreeModules_OnlyFirstUnfinishedDisabled() {
    KillRec k;
    auto env = HangEnv(&k, getuid());
    FakeDaemon d;
    d.mods = {{"A", "l", ""}, {"B", "l", ""}, {"C", "l", ""}};
    d.contents = {"1", "2", "3"};
    env.connect_daemon = d.Hook();
    RunHang(env, d, {}, true);
    assert(k.calls.size() == 1 && k.calls[0].first == 5001 && k.calls[0].second == SIGKILL);
    assert(Exists(env.state_dir + "/disabled/com.a/A"));
    assert(!Exists(env.state_dir + "/disabled/com.a/B"));
    assert(!Exists(env.state_dir + "/disabled/com.a/C"));
    for (const char* id : {"A", "B", "C"}) assert(!Exists(env.state_dir + "/sentinel/com.a/" + id));
}

// Blame follows reply order, not id order: here the first module is "zb".
static void Hang_FirstInReplyOrderBlamed_NotSmallestId() {
    KillRec k;
    auto env = HangEnv(&k, getuid());
    FakeDaemon d;
    d.mods = {{"done", "l", ""}, {"zb", "l", ""}, {"aa", "l", ""}};
    d.contents = {"1", "2", "3"};
    env.connect_daemon = d.Hook();
    RunHang(env, d, {"done"}, true);
    assert(k.calls.size() == 1);
    assert(Exists(env.state_dir + "/disabled/com.a/zb"));
    assert(!Exists(env.state_dir + "/disabled/com.a/aa"));
    assert(!Exists(env.state_dir + "/disabled/com.a/done"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/aa"));
}

// (3) Leftovers [A, B] from a previous run, A first by recorded order: only A disabled.
static void Leftover_OnlyFirstInReplyOrderDisabled() {
    int before = FdCount();
    auto env = TestEnv(NewStateDir());
    MkdirP(env.state_dir + "/sentinel/com.a");
    // Index order differs from id order on purpose: "zb" was sent first.
    WriteFileT(env.state_dir + "/sentinel/com.a/zb", "424242 5 0\n");
    WriteFileT(env.state_dir + "/sentinel/com.a/aa", "424242 5 1\n");
    FakeDaemon d;
    d.mods = {{"other", "l", ""}};
    d.contents = {"X"};
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) {
        SendAck(fd);
        SendAllT(fd, EncodeDone("other"));
    });
    d.Join();
    assert(r.mods.size() == 1);
    assert(Exists(env.state_dir + "/disabled/com.a/zb"));
    assert(!Exists(env.state_dir + "/disabled/com.a/aa"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/zb"));
    assert(!Exists(env.state_dir + "/sentinel/com.a/aa"));
    CloseAll(r.fds);
    assert(FdCount() == before);
}

// Old-format sentinels (no index) / unparsable order: fall back to the smallest id.
static void Leftover_NoOrder_FallsBackToSmallestId() {
    auto env = TestEnv(NewStateDir());
    MkdirP(env.state_dir + "/sentinel/com.a");
    // One run (pid 424242, written 5): old-format files without an index mixed with an indexed
    // one => the order is incomplete, the smallest id is blamed.
    WriteFileT(env.state_dir + "/sentinel/com.a/mb", "424242 5\n");
    WriteFileT(env.state_dir + "/sentinel/com.a/ma", "424242 5\n");
    WriteFileT(env.state_dir + "/sentinel/com.a/mc", "424242 5 0\n");
    FakeDaemon d;
    d.mods = {{"other", "l", ""}};
    d.contents = {"X"};
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) {
        SendAck(fd);
        SendAllT(fd, EncodeDone("other"));
    });
    d.Join();
    assert(Exists(env.state_dir + "/disabled/com.a/ma"));
    assert(!Exists(env.state_dir + "/disabled/com.a/mb"));
    assert(!Exists(env.state_dir + "/disabled/com.a/mc"));
    for (const char* id : {"ma", "mb", "mc"}) assert(!Exists(env.state_dir + "/sentinel/com.a/" + id));
    CloseAll(r.fds);
}

// Leftovers of two different dead writers are two separate runs: each run's first one is blamed.
static void Leftover_TwoWriters_EachRunsFirstBlamed() {
    auto env = TestEnv(NewStateDir());
    MkdirP(env.state_dir + "/sentinel/com.a");
    WriteFileT(env.state_dir + "/sentinel/com.a/p1a", "111 5 0\n");
    WriteFileT(env.state_dir + "/sentinel/com.a/p1b", "111 5 1\n");
    WriteFileT(env.state_dir + "/sentinel/com.a/p2b", "222 6 1\n");
    WriteFileT(env.state_dir + "/sentinel/com.a/p2c", "222 6 2\n");
    FakeDaemon d;
    d.mods = {{"other", "l", ""}};
    d.contents = {"X"};
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) {
        SendAck(fd);
        SendAllT(fd, EncodeDone("other"));
    });
    d.Join();
    assert(Exists(env.state_dir + "/disabled/com.a/p1a"));
    assert(!Exists(env.state_dir + "/disabled/com.a/p1b"));
    assert(Exists(env.state_dir + "/disabled/com.a/p2b"));
    assert(!Exists(env.state_dir + "/disabled/com.a/p2c"));
    CloseAll(r.fds);
}

// Strike limit with modules still unfinished (sentinels of this pid): only the first is disabled.
static void Strikes_Limit_OnlyFirstUnfinishedDisabled() {
    std::string dir = NewStateDir();
    MkdirP(dir + "/sentinel/com.a");
    MkdirP(dir + "/strikes");
    WriteFileT(dir + "/strikes/com.a", "2\n");
    // A (index 0) finished its init: its sentinel is already gone.
    WriteFileT(dir + "/sentinel/com.a/B", "4242 1000 1\n");
    WriteFileT(dir + "/sentinel/com.a/C", "4242 1000 2\n");
    FakeClock c;
    auto env = WatchEnv(dir, &c, false);
    WatchProcess(env, 4242, "com.a", {"A", "B", "C"}, c.t);
    assert(!Exists(dir + "/disabled/com.a/A"));
    assert(Exists(dir + "/disabled/com.a/B"));
    assert(!Exists(dir + "/disabled/com.a/C"));
    assert(!Exists(dir + "/sentinel/com.a/B"));
    assert(!Exists(dir + "/sentinel/com.a/C"));
    assert(!Exists(dir + "/strikes/com.a"));
}

// ---------- review fixes ----------

static void ParseSentinel_Strict() {
    pid_t p = 0;
    int64_t ms = 0;
    int idx = 7;
    assert(ParseSentinel("12 34\n", &p, &ms, &idx) && p == 12 && ms == 34 && idx == -1);
    assert(ParseSentinel("12 34 5\n", &p, &ms, &idx) && idx == 5);
    assert(ParseSentinel("12 34 5", &p, &ms, &idx) && idx == 5);
    for (const char* bad : {" 12 34\n", "+12 34\n", "12 +34\n", "12  34\n", "12 34 \n", "12 34 x\n",
                            "12 34 +5\n", "12 -34\n", "12\t34\n", "12 34 5 6\n", "12 34\n\n", "0 34\n",
                            "12", "", "a 34\n", "12 34 5x\n", "99999999999 1\n"})
        assert(!ParseSentinel(bad, &p, &ms, &idx));
}

// (a) The app restarts before the dead process's watcher runs: the new connection's leftover pass
// already blamed the first module and removed the sentinels. The old watcher then finds nothing
// unfinished => no marker, strikes reset; never "disable every module", even on the third strike.
static void Restart_BeforeWatcher_NoDisableAll() {
    auto env = TestEnv(NewStateDir());
    std::vector<std::function<void()>> jobs;
    env.spawn_watcher = [&jobs](std::function<void()> j) { jobs.push_back(std::move(j)); };
    MkdirP(env.state_dir + "/strikes");
    WriteFileT(env.state_dir + "/strikes/com.a", "2\n");
    {
        FakeDaemon d;
        d.mods = TwoMods();
        d.contents = {"A", "B"};
        env.connect_daemon = d.Hook();
        auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) { SendAck(fd); });
        d.Join();  // crashed in m1's init: no kDone at all
        assert(r.mods.size() == 2);
        CloseAll(r.fds);
    }
    assert(jobs.size() == 1);  // watcher of the dead process, not run yet
    {
        FakeDaemon d;
        d.mods = TwoMods();
        d.contents = {"A", "B"};
        env.connect_daemon = d.Hook();
        auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) {
            SendAck(fd);
            SendAllT(fd, EncodeDone("m2"));
        });
        d.Join();
        assert(r.mods.size() == 1 && r.mods[0].id == "m2");
        CloseAll(r.fds);
    }
    assert(Exists(env.state_dir + "/disabled/com.a/m1"));
    jobs[0]();  // the first process's watcher finally sees the death (3rd strike)
    assert(!Exists(env.state_dir + "/disabled/com.a/m2"));
    assert(!Exists(env.state_dir + "/strikes/com.a"));
    for (size_t i = 1; i < jobs.size(); ++i) jobs[i]();
    assert(!Exists(env.state_dir + "/disabled/com.a/m2"));
}

// (c) The hung-init recovery SIGKILLs the app inside the watch window: that death is not a strike.
static void Hang_KillInsideWindow_NoStrike() {
    KillRec k;
    auto env = HangEnv(&k, getuid());
    auto dead = std::make_shared<std::atomic<bool>>(false);
    env.pid_alive = [dead](pid_t p) { return p == 5001 && !dead->load(); };
    env.kill_fn = [&k, dead](pid_t p, int sig) {
        std::lock_guard<std::mutex> lk(k.mu);
        k.calls.emplace_back(p, sig);
        dead->store(true);
        return 0;
    };
    std::vector<std::function<void()>> jobs;
    env.spawn_watcher = [&jobs](std::function<void()> j) { jobs.push_back(std::move(j)); };
    MkdirP(env.state_dir + "/strikes");
    WriteFileT(env.state_dir + "/strikes/com.a", "1\n");
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    env.connect_daemon = d.Hook();
    RunHang(env, d, {}, true);
    assert(k.calls.size() == 1);
    assert(Exists(env.state_dir + "/disabled/com.a/m1"));
    assert(jobs.size() == 1);
    jobs[0]();  // sees the killed pid dead well inside the 10 s window
    assert(ReadFile(env.state_dir + "/strikes/com.a") == "1\n");  // untouched: no strike
    assert(!Exists(env.state_dir + "/disabled/com.a/m2"));
}

// (d) Pid reuse: two dead runs with the same pid but different written_ms are separate runs.
static void Leftover_SamePidDifferentRuns_EachBlamed() {
    auto env = TestEnv(NewStateDir());
    MkdirP(env.state_dir + "/sentinel/com.a");
    WriteFileT(env.state_dir + "/sentinel/com.a/r1a", "111 5 0\n");
    WriteFileT(env.state_dir + "/sentinel/com.a/r1b", "111 5 1\n");
    WriteFileT(env.state_dir + "/sentinel/com.a/r2b", "111 9 1\n");
    WriteFileT(env.state_dir + "/sentinel/com.a/r2c", "111 9 2\n");
    FakeDaemon d;
    d.mods = {{"other", "l", ""}};
    d.contents = {"X"};
    env.connect_daemon = d.Hook();
    auto r = RunApp(env, EncodeRequest(AppReq()), [](int fd, AppResult&) {
        SendAck(fd);
        SendAllT(fd, EncodeDone("other"));
    });
    d.Join();
    assert(Exists(env.state_dir + "/disabled/com.a/r1a"));
    assert(!Exists(env.state_dir + "/disabled/com.a/r1b"));
    assert(Exists(env.state_dir + "/disabled/com.a/r2b"));
    assert(!Exists(env.state_dir + "/disabled/com.a/r2c"));
    CloseAll(r.fds);
}

// One connection's sentinels share one written_ms even when the wall clock ticks while writing.
static void Sentinel_OneTimestampPerConnection() {
    auto env = TestEnv(NewStateDir());
    auto t = std::make_shared<std::atomic<int64_t>>(1000000);
    env.now_ms = [t] { return t->fetch_add(7); };
    FakeDaemon d;
    d.mods = TwoMods();
    d.contents = {"A", "B"};
    env.connect_daemon = d.Hook();
    std::string a, b;
    auto r = RunApp(env, EncodeRequest(AppReq()), [&](int, AppResult&) {
        a = ReadFile(env.state_dir + "/sentinel/com.a/m1");
        b = ReadFile(env.state_dir + "/sentinel/com.a/m2");
    });
    d.Join();
    assert(a.substr(0, a.rfind(' ')) == b.substr(0, b.rfind(' ')));
    CloseAll(r.fds);
}

#define RUN(t) (fprintf(stderr, "  %s\n", #t), t())

int main() {
    signal(SIGPIPE, SIG_IGN);
    const char* tmp = getenv("TMPDIR");
    std::string tmpl = std::string(tmp ? tmp : "/tmp") + "/vxh-comp.XXXXXX";
    std::vector<char> buf(tmpl.begin(), tmpl.end());
    buf.push_back('\0');
    assert(mkdtemp(buf.data()));
    g_root = buf.data();

    RUN(Bridge_DaemonDown_EmptyReply);
    RUN(Bridge_DaemonEOF_EmptyReply);
    RUN(Bridge_DaemonTimeout_EmptyReply);
    RUN(Bridge_ForgedBodyUid_UsesPeerCred);
    RUN(Bridge_FdCountMismatch_EmptyReply);
    RUN(Bridge_NonTargetUid_EmptyReply);
    RUN(Bridge_PeerCredFails_EmptyReply);
    RUN(Bridge_MalformedRequest_EmptyReply);
    RUN(Bridge_PathTraversalPackage_EmptyReply);
    RUN(Bridge_HappyPath_RelaysReplyAndFds);
    RUN(Sentinel_WrittenBeforeSend);
    RUN(Done_ClearsSentinel);
    RUN(Done_AllCleared_ReturnsWithoutEOF);
    RUN(Done_WaitBounded);
    RUN(Sentinel_Leftover_DisablesModuleAndSkipsIt);
    RUN(Sentinel_LiveOwnerRecent_NotLeftover);
    RUN(Sentinel_LiveOwnerStale_IsLeftover);
    RUN(Disabled_Module_NotSent);
    RUN(PathTraversalId_Skipped);
    RUN(NativeIds_ColonAccepted_SlashRejected);
    RUN(SafeComponent_Cases);
    RUN(Strikes_ThreeEarlyDeaths_FirstUnfinishedDisabled);
    RUN(Strikes_AllFinished_NoStrikeNoDisable);
    RUN(Watch_WaitExit_SingleWaitForWindow);
    RUN(Strikes_Survive10s_ClearsStrikes);
    RUN(Strikes_DeathAfterWindow_NotAStrike);
    RUN(Watcher_Bounded_WhenClockStuck);
    RUN(Watcher_ScheduledWithSentIds);
    RUN(Watcher_NotScheduled_WhenNothingSent);
    RUN(Watchers_CappedAt16);
    RUN(ConnectUnix_Missing_ReturnsMinus1);
    RUN(ConnectUnix_Listening_Connects);
    RUN(CompanionModule_Exported);
    RUN(Leftover_ForgedPackage_VictimSentinelsUntouched);
    RUN(Limit_PerUidCap_EmptyReplyAndCounterReleased);
    RUN(Limit_GlobalCap_EmptyReply);
    RUN(Limit_CountersZero_AfterNormalAndErrorExits);
    RUN(Sentinel_DoneTimeout_LeavesSentinelAndNextStartDisables);
    RUN(Hang_DoneTimeout_DisablesPendingAndKills);
    RUN(Hang_AlreadyDone_NotKilled);
    RUN(Hang_PeerClosed_NotKilled);
    RUN(Hang_PidUidMismatch_NotKilled);
    RUN(Hang_OnlyPendingModulesDisabled);
    RUN(Hang_DefaultPidUid_ReadsProcStatus);
    RUN(OnModuleConnected_ReturnsImmediately_WhileHandlerBlocks);
    RUN(OnModuleConnected_OverCap_NoThreadSpawned);
    RUN(OnModuleConnected_SpawnFails_EmptyReplyAndFdClosed);
    RUN(OnModuleConnected_ProviderClosesFdAfterReturn_HandlerStillServes);
    RUN(SlotReleasedWhenAsyncHandlerFinishes);
    RUN(DaemonBudget_SharedByConnectAndExchange);
    RUN(Ack_Missing_ClearsSentinels_NoMarkerNoStrikeNoWatcher);
    RUN(Hang_ThreeModules_OnlyFirstUnfinishedDisabled);
    RUN(Hang_FirstInReplyOrderBlamed_NotSmallestId);
    RUN(Leftover_OnlyFirstInReplyOrderDisabled);
    RUN(Leftover_NoOrder_FallsBackToSmallestId);
    RUN(Leftover_TwoWriters_EachRunsFirstBlamed);
    RUN(Strikes_Limit_OnlyFirstUnfinishedDisabled);
    RUN(ParseSentinel_Strict);
    RUN(Restart_BeforeWatcher_NoDisableAll);
    RUN(Hang_KillInsideWindow_NoStrike);
    RUN(Leftover_SamePidDifferentRuns_EachBlamed);
    RUN(Sentinel_OneTimestampPerConnection);

    std::string cmd = "rm -rf '" + g_root + "'";
    (void)system(cmd.c_str());
    printf("companion_test: all passed\n");
    return 0;
}
