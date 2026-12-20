// In-app loader for HyperOS native modules. See loader.h for the flow and the kDone contract, and
// companion.cpp for the other end of the connection (sentinels cleared by kDone).
//
// Runs post-fork on the app's main thread: no threads, bounded waits only (recv_timeout_ms for the
// Request/Reply exchange, done_timeout_ms per kDone frame, plus module init time), never throws.
#include "loader.h"

#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <utility>
#include <vector>

#include "match.h"
#include "protocol.h"
#include "native_abi.h"
#include "native_host.h"
#include "zn_entry.h"

#if defined(__ANDROID__) && !defined(VECTOR_HOST_TEST)
#include <android/dlext.h>
#include <dlfcn.h>
#endif

namespace vector::hyos {
namespace {

constexpr int kLogInfo = 4;
constexpr int kLogWarn = 5;
constexpr int kLogError = 6;

void Logf(int prio, const char* fmt, ...) __attribute__((format(printf, 2, 3)));
void Logf(int prio, const char* fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    Log(prio, buf);
}

#if defined(__ANDROID__) && !defined(VECTOR_HOST_TEST)
void* DefaultDlopenFd(const char* name, int fd, uint64_t offset) {
    android_dlextinfo info{};
    info.flags = ANDROID_DLEXT_USE_LIBRARY_FD;
    info.library_fd = fd;
    if (offset > 0) {
        info.flags |= ANDROID_DLEXT_USE_LIBRARY_FD_OFFSET;
        info.library_fd_offset = static_cast<off64_t>(offset);
    }
    void* h = android_dlopen_ext(name, RTLD_NOW, &info);
    if (!h) {
        const char* e = dlerror();
        Logf(kLogError, "android_dlopen_ext(%s): %s", name, e ? e : "?");
    }
    return h;
}
void* DefaultDlsym(void* h, const char* sym) { return dlsym(h, sym); }
#else
void* (*const DefaultDlopenFd)(const char*, int, uint64_t) = nullptr;
void* (*const DefaultDlsym)(void*, const char*) = nullptr;
#endif

// memfd_create via syscall: no dependency on the libc API level.
int DefaultMemfdCreate(const char* name, unsigned flags) {
    return static_cast<int>(syscall(__NR_memfd_create, name, flags));
}
ssize_t DefaultRead(int fd, void* buf, size_t n) { return read(fd, buf, n); }
ssize_t DefaultWrite(int fd, const void* buf, size_t n) { return write(fd, buf, n); }
constexpr unsigned kMfdCloexec = 1u;  // MFD_CLOEXEC

const LoaderEnv* g_env_override = nullptr;

int64_t MonoMs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

bool WaitFd(int fd, short ev, int64_t deadline) {
    for (;;) {
        int64_t left = deadline - MonoMs();
        if (left <= 0) return false;
        pollfd p{fd, ev, 0};
        int r = poll(&p, 1, static_cast<int>(left));
        if (r > 0) return true;
        if (r == 0 || errno != EINTR) return false;
    }
}

// Owns up to kMaxModules received fds; closes whatever was not taken.
struct FdSet {
    int fds[kMaxModules];
    size_t n = 0;
    FdSet() = default;
    FdSet(const FdSet&) = delete;
    FdSet& operator=(const FdSet&) = delete;
    ~FdSet() {
        for (size_t i = 0; i < n; ++i)
            if (fds[i] >= 0) close(fds[i]);
    }
    int Take(size_t i) { return std::exchange(fds[i], -1); }
};

struct Conn {
    int fd;
    ~Conn() {
        if (fd >= 0) close(fd);
    }
};

bool SendAll(int fd, const std::vector<uint8_t>& b, int64_t deadline, const LoaderEnv& env) {
    auto snd = env.send_fn ? env.send_fn : &::send;
    size_t off = 0;
    while (off < b.size()) {
        ssize_t r = snd(fd, b.data() + off, b.size() - off, MSG_DONTWAIT | MSG_NOSIGNAL);
        if (r < 0) {
            if (errno == EINTR) continue;
            if ((errno == EAGAIN || errno == EWOULDBLOCK) && WaitFd(fd, POLLOUT, deadline)) continue;
            return false;
        }
        off += static_cast<size_t>(r);
    }
    return true;
}

// Reads exactly n bytes before `deadline`, collecting SCM_RIGHTS fds into `fds`. Truncated control
// data or more than kMaxModules fds in total is a failure (received fds stay owned by `fds`).
const char* g_recv_why = "";
int g_recv_errno = 0;

bool RecvExact(int fd, uint8_t* buf, size_t n, int64_t deadline, FdSet* fds) {
    size_t got = 0;
    while (got < n) {
        if (!WaitFd(fd, POLLIN, deadline)) {
            g_recv_why = "timeout/poll";
            g_recv_errno = errno;
            return false;
        }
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
            g_recv_why = "recvmsg";
            g_recv_errno = errno;
            return false;
        }
        bool overflow = false;
        for (cmsghdr* c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c)) {
            if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
            // A malformed cmsg must not underflow into a huge fd count (and an OOB read).
            if (c->cmsg_len < CMSG_LEN(0)) {
                g_recv_why = "bad cmsg_len";
                g_recv_errno = 0;
                return false;
            }
            size_t k = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            for (size_t i = 0; i < k; ++i) {
                int f;
                memcpy(&f, CMSG_DATA(c) + i * sizeof(int), sizeof(int));
                if (fds->n < kMaxModules) {
                    fds->fds[fds->n++] = f;
                } else {
                    close(f);
                    overflow = true;
                }
            }
        }
        if (overflow || (m.msg_flags & MSG_CTRUNC)) {
            g_recv_why = overflow ? "fd overflow" : "ctrunc";
            g_recv_errno = static_cast<int>(m.msg_controllen);  // control bytes the kernel returned
            return false;
        }
        if (r == 0) {  // EOF (e.g. companion sent nothing)
            g_recv_why = "eof";
            g_recv_errno = 0;
            return false;
        }
        got += static_cast<size_t>(r);
    }
    return true;
}

uint32_t LoadU32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | static_cast<uint32_t>(p[1]) << 8 |
           static_cast<uint32_t>(p[2]) << 16 | static_cast<uint32_t>(p[3]) << 24;
}

bool RecvReply(int fd, int64_t deadline, std::vector<ModuleEntry>* mods, FdSet* fds) {
    g_recv_why = "";
    g_recv_errno = 0;
    std::vector<uint8_t> f(12);
    if (!RecvExact(fd, f.data(), 12, deadline, fds)) return false;
    uint32_t plen = LoadU32(f.data() + 8);
    if (plen > kMaxMsg - 12) {
        g_recv_why = "oversize";
        return false;
    }
    f.resize(12 + static_cast<size_t>(plen));
    if (plen > 0 && !RecvExact(fd, f.data() + 12, plen, deadline, fds)) return false;
    if (!DecodeReply(f.data(), f.size(), mods)) {
        g_recv_why = "decode";
        return false;
    }
    return true;
}

// Copies the whole regular file behind `src` (from offset 0, at most env.max_copy_bytes) into a new
// app-side memfd. Returns the memfd or -1 (nothing left open).
int CopyToAppMemfd(int src, const ModuleEntry& m, const LoaderEnv& env) {
    struct stat st{};
    if (fstat(src, &st) != 0 || !S_ISREG(st.st_mode)) {
        Logf(kLogWarn, "module %s: lib fd is not a regular file; no copy", m.id.c_str());
        return -1;
    }
    // An APK-backed entry copies just its library bytes; a memfd entry copies the whole file.
    const bool ranged = m.lib_offset > 0;
    const uint64_t start = ranged ? m.lib_offset : 0;
    const uint64_t want = ranged ? m.lib_size : static_cast<uint64_t>(st.st_size);
    // Subtraction-form range check: start + want can wrap a uint64 and bypass `>`.
    if (st.st_size < 0 || want > env.max_copy_bytes ||
        (ranged && (start > static_cast<uint64_t>(st.st_size) ||
                    want > static_cast<uint64_t>(st.st_size) - start))) {
        Logf(kLogWarn, "module %s: lib too large to copy or out of range (%llu bytes)", m.id.c_str(),
             static_cast<unsigned long long>(want));
        return -1;
    }
    if (lseek(src, static_cast<off_t>(start), SEEK_SET) != static_cast<off_t>(start)) return -1;
    auto mfd = env.memfd_create_fn ? env.memfd_create_fn : &DefaultMemfdCreate;
    auto rd = env.read_fn ? env.read_fn : &DefaultRead;
    auto wr = env.write_fn ? env.write_fn : &DefaultWrite;
    int dst = mfd(InstallToken(), kMfdCloexec);
    if (dst < 0) {
        Logf(kLogWarn, "module %s: memfd_create failed (errno %d)", m.id.c_str(), errno);
        return -1;
    }
    std::vector<char> buf(256 * 1024);
    size_t total = 0;
    for (;;) {
        size_t ask = buf.size();
        if (ranged) {
            if (total >= want) return dst;  // the whole entry was copied
            if (want - total < ask) ask = static_cast<size_t>(want - total);
        }
        ssize_t r = rd(src, buf.data(), ask);
        if (r < 0 && errno == EINTR) continue;
        if (r < 0) break;
        if (r == 0) {
            if (ranged) break;  // the APK ended inside the entry
            return dst;  // EOF: complete copy
        }
        total += static_cast<size_t>(r);
        if (total > env.max_copy_bytes) {
            Logf(kLogWarn, "module %s: lib grew past the copy cap", m.id.c_str());
            break;
        }
        size_t off = 0;
        bool ok = true;
        while (off < static_cast<size_t>(r)) {
            ssize_t w = wr(dst, buf.data() + off, static_cast<size_t>(r) - off);
            if (w < 0 && errno == EINTR) continue;
            if (w <= 0) {
                ok = false;
                break;
            }
            off += static_cast<size_t>(w);
        }
        if (!ok) break;
    }
    Logf(kLogWarn, "module %s: copying the lib failed", m.id.c_str());
    close(dst);
    return -1;
}

// Loads one module lib and runs its native_init. Never sends kDone (the caller always does).
void LoadOne(const ModuleEntry& m, int fd, const LoaderEnv& env) {
    std::string pkg = ModulePkgFromId(m.id);
    const std::string& ln = m.lib_name;
    bool bad_lib = ln.empty() || ln.find('/') != std::string::npos ||
                   ln.find('\\') != std::string::npos || ln.find("..") != std::string::npos ||
                   ln.size() < 3 || ln.compare(ln.size() - 3, 3, ".so") != 0;
    // The package part of the id becomes a linker namespace path component; validate it too, never
    // rely on the producer having filtered it.
    bool bad_pkg = pkg.empty() || pkg.find('/') != std::string::npos ||
                   pkg.find('\\') != std::string::npos || pkg.find("..") != std::string::npos ||
                   pkg.find('\0') != std::string::npos;
    if (bad_pkg || bad_lib) {
        Logf(kLogError, "dlopen failed for module %s: malformed id or lib name", m.id.c_str());
        close(fd);
        return;
    }
    std::string name = LinkerNameFor(m.id, m.lib_name);
    auto dlopen_fd = env.dlopen_fd ? env.dlopen_fd : DefaultDlopenFd;
    auto dlsym_fn = env.dlsym ? env.dlsym : DefaultDlsym;
    void* h = dlopen_fd ? dlopen_fd(name.c_str(), fd, m.lib_offset) : nullptr;
    if (h) {
        Logf(kLogInfo, "module %s: dlopen from the daemon fd", m.id.c_str());
    } else if (dlopen_fd) {
        // The daemon's memfd may not be mappable executable from the app domain: retry once with
        // an app-side copy.
        int copy = CopyToAppMemfd(fd, m, env);
        if (copy >= 0) {
            h = dlopen_fd(name.c_str(), copy, 0);
            close(copy);
            if (h) Logf(kLogInfo, "module %s: dlopen from an app-side memfd copy", m.id.c_str());
        }
    }
    close(fd);
    if (!h) {
        Logf(kLogError, "dlopen failed for module %s", m.id.c_str());
        return;
    }
    void* sym = dlsym_fn ? dlsym_fn(h, "native_init") : nullptr;
    if (!sym) {
        Logf(kLogError, "module %s does not export native_init", m.id.c_str());
        return;
    }
    NativeOnModuleLoaded cb = nullptr;
    try {
        cb = reinterpret_cast<NativeInit>(sym)(HostEntries());
    } catch (...) {
        Logf(kLogError, "module %s native_init threw", m.id.c_str());
        return;
    }
    if (!cb) {
        Logf(kLogInfo, "module %s: native_init returned no callback", m.id.c_str());
        return;
    }
    // The module's own lib is delivered first (its memfd name cannot be replayed by path), then the
    // libs loaded so far, including earlier modules' libs, are replayed.
    HostAddCallback(cb, name.c_str(), h);
    Logf(kLogInfo, "module %s loaded", m.id.c_str());
}

void SendDone(int conn, const std::string& id, int timeout_ms, const LoaderEnv& env) {
    std::vector<uint8_t> b = EncodeDone(id);
    if (b.empty()) {
        Logf(kLogWarn, "cannot encode done for module '%s'", id.c_str());
        return;
    }
    if (!SendAll(conn, b, MonoMs() + timeout_ms, env))
        Logf(kLogWarn, "sending done for module %s failed", id.c_str());
}

void RunLoaderImpl(const ZnHyosAppSpecializeArgs* args, const ZygiskNextAPI* api,
                   void* self_handle, const LoaderEnv& env) {
    if (!args) return;
    uid_t uid = env.get_uid ? env.get_uid() : getuid();
    if (!IsTargetUid(uid)) return;
    if (!api || !api->connectCompanion) {
        Log(kLogError, "no companion API");
        return;
    }
    Conn conn{api->connectCompanion(self_handle)};
    if (conn.fd < 0) {
        Log(kLogWarn, "connectCompanion failed; starting without modules");
        return;
    }
    const char* package = args->package_name ? args->package_name : "";
    Request req{static_cast<uint32_t>(uid), package, args->process_name ? args->process_name : ""};
    std::vector<uint8_t> bytes = EncodeRequest(req);
    if (bytes.empty()) {
        Log(kLogError, "request too large; starting without modules");
        return;
    }
    int64_t deadline = MonoMs() + env.recv_timeout_ms;
    if (!SendAll(conn.fd, bytes, deadline, env)) {
        Logf(kLogWarn, "sending request failed (errno=%d fd=%d uid=%u)", errno, conn.fd,
             static_cast<unsigned>(uid));
        return;
    }
    FdSet fds;
    std::vector<ModuleEntry> mods;
    if (!RecvReply(conn.fd, deadline, &mods, &fds)) {
        Logf(kLogWarn, "no reply from companion (%s, errno=%d); starting without modules",
             g_recv_why, g_recv_errno);
        return;
    }
    if (fds.n != mods.size()) {
        Logf(kLogError, "reply has %zu modules but %zu fds; loading none", mods.size(), fds.n);
        // Still acknowledge every id so the companion does not treat them as crashed.
        for (const auto& m : mods) SendDone(conn.fd, m.id, env.done_timeout_ms, env);
        return;
    }
    if (mods.empty()) return;
    // kAck: the Reply arrived intact (fds included); loading begins. Without it the companion treats
    // the reply as undelivered and stops watching this app, so nothing is loaded if it cannot be sent.
    if (!SendAll(conn.fd, EncodeAck(), MonoMs() + env.done_timeout_ms, env)) {
        Logf(kLogWarn, "sending ack failed (errno=%d); starting without modules", errno);
        return;
    }
    HostEnv host = env.host_env ? *env.host_env : HostEnv{};
    host.api = api;
    HostSetEnv(host);
    HostInstallLoaderHooks();
    for (size_t i = 0; i < mods.size(); ++i) {
        LoadOne(mods[i], fds.Take(i), env);
        SendDone(conn.fd, mods[i].id, env.done_timeout_ms, env);
    }
}

}  // namespace

std::string ModulePkgFromId(const std::string& id) {
    size_t p = id.rfind(':');
    return p == std::string::npos ? std::string() : id.substr(0, p);
}

std::string LinkerNameFor(const std::string& id, const std::string& lib_name) {
    return "/" + std::string(InstallToken()) + "/" + ModulePkgFromId(id) + "/" + lib_name;
}

void RunLoader(const ZnHyosAppSpecializeArgs* args, const ZygiskNextAPI* api, void* self_handle,
               const LoaderEnv& env) {
    try {
        RunLoaderImpl(args, api, self_handle, env);
    } catch (...) {
        Log(kLogError, "loader: internal error; remaining modules skipped");
    }
}

void SetLoaderEnvForTest(const LoaderEnv* env) { g_env_override = env; }

void ResetLoaderForTest() {
    g_env_override = nullptr;
}

// Strong definition: overrides the weak default in zn_entry.cpp.
void OnAppSpecialized(const ZnHyosAppSpecializeArgs* args) {
    LoaderEnv env = g_env_override ? *g_env_override : LoaderEnv{};
    RunLoader(args, Api(), SelfHandle(), env);
}

}  // namespace vector::hyos
