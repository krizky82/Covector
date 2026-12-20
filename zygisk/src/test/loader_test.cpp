// Multi-TU host test: see loader_test.srcs (loader.cpp, native_host.cpp, zn_entry.cpp and protocol.cpp
// are compiled as separate translation units, so the strong OnAppSpecialized in loader.cpp must win
// over the weak default in zn_entry.cpp at link time).
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cassert>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <set>
#include <string>
#include <sys/syscall.h>
#include <vector>

#include "main/cpp/hyos/loader.h"
#include "main/cpp/hyos/native_abi.h"
#include "main/cpp/hyos/native_host.h"
#include "main/cpp/hyos/protocol.h"
#include "main/cpp/hyos/zn_entry.h"

using namespace vector::hyos;

// ---------- fakes ----------

static std::vector<std::string> g_logs;
static void CaptureLog(int, const char* msg) { g_logs.emplace_back(msg); }
static bool LogContains(const std::string& needle) {
    for (const auto& l : g_logs)
        if (l.find(needle) != std::string::npos) return true;
    return false;
}

static uid_t g_uid = 10123;
static uid_t FakeUid() { return g_uid; }

static int g_companion_fd = -1;  // returned by connectCompanion (loader side)
static int g_connect_calls = 0;
static void* g_connect_handle = nullptr;
static int FakeConnect(void* handle) {
    ++g_connect_calls;
    g_connect_handle = handle;
    return g_companion_fd;
}

struct DlopenCall {
    std::string name;
    ino_t ino;
    std::string bytes;  // first 4 KiB of a regular file (pread at `offset`), "" otherwise
    uint64_t offset = 0;
};
static std::vector<DlopenCall> g_dlopen_calls;
static std::vector<bool> g_dlopen_fail;  // per call index
static std::vector<bool> g_dlopen_ok;    // per call index: did it succeed
static std::set<ino_t> g_fail_inos;      // dlopen of these inodes fails
static bool g_fail_copies = false;       // dlopen of app-side memfd copies fails
static std::set<ino_t> g_copy_inos;      // inodes created by FakeMemfd
static std::vector<int> g_copy_fds;
static int g_handles[kMaxModules];
static int g_peer = -1;  // companion side
// Bytes the loader had written to the companion socket when the first dlopen happened (-1: none).
static ssize_t g_peer_bytes_at_first_dlopen = -1;
static void* FakeDlopen(const char* name, int fd, uint64_t offset) {
    if (g_dlopen_calls.empty() && g_peer >= 0) {
        static uint8_t peek[4096];
        g_peer_bytes_at_first_dlopen = recv(g_peer, peek, sizeof(peek), MSG_PEEK | MSG_DONTWAIT);
    }
    struct stat st{};
    assert(fstat(fd, &st) == 0);
    size_t i = g_dlopen_calls.size();
    std::string bytes;
    if (S_ISREG(st.st_mode)) {
        char b[4096];
        ssize_t r = pread(fd, b, sizeof(b), static_cast<off_t>(offset));
        if (r > 0) bytes.assign(b, static_cast<size_t>(r));
    }
    g_dlopen_calls.push_back({name, st.st_ino, bytes, offset});
    bool fail = (i < g_dlopen_fail.size() && g_dlopen_fail[i]) || g_fail_inos.count(st.st_ino) ||
                (g_fail_copies && g_copy_inos.count(st.st_ino));
    g_dlopen_ok.push_back(!fail);
    return fail ? nullptr : &g_handles[i];
}
static int RealMemfd(const char* name, unsigned flags) {
    return static_cast<int>(syscall(__NR_memfd_create, name, flags));
}
static int g_memfd_calls = 0;
static unsigned g_memfd_flags = 0;
static int FakeMemfd(const char* name, unsigned flags) {
    ++g_memfd_calls;
    g_memfd_flags = flags;
    int fd = RealMemfd(name, flags);
    assert(fd >= 0);
    struct stat st{};
    assert(fstat(fd, &st) == 0);
    g_copy_inos.insert(st.st_ino);
    g_copy_fds.push_back(fd);
    return fd;
}

// native_init fakes. Handle index I selects the behaviour of the lib loaded as the I-th dlopen.
struct InitCall {
    int handle_index;
    uint32_t version;
    bool hook_set, unhook_set;
};
struct CbCall {
    int cb;  // which recording callback
    std::string name;
    void* handle;
};
static std::vector<InitCall> g_init_calls;
static std::vector<CbCall> g_cb_calls;
enum class Ni { kCallback, kNull, kMissing };
static std::vector<Ni> g_ni_mode;  // per handle index; default kCallback
template <int I>
static void FakeCb(const char* name, void* handle) { g_cb_calls.push_back({I, name, handle}); }
template <int I>
static NativeOnModuleLoaded FakeInit(const NativeAPIEntries* e) {
    g_init_calls.push_back({I, e->version, e->hookFunc != nullptr, e->unhookFunc != nullptr});
    return I < static_cast<int>(g_ni_mode.size()) && g_ni_mode[I] == Ni::kNull ? nullptr : &FakeCb<I>;
}
using InitFn = NativeOnModuleLoaded (*)(const NativeAPIEntries*);
static InitFn kInits[] = {&FakeInit<0>, &FakeInit<1>, &FakeInit<2>, &FakeInit<3>};
static std::vector<std::string> g_dlsym_names;
static void* FakeDlsym(void* h, const char* sym) {
    g_dlsym_names.emplace_back(sym);
    int i = static_cast<int*>(h) - g_handles;
    assert(i >= 0 && i < 4);
    if (std::string(sym) != "native_init") return nullptr;
    if (i < static_cast<int>(g_ni_mode.size()) && g_ni_mode[i] == Ni::kMissing) return nullptr;
    return reinterpret_cast<void*>(kInits[i]);
}

// Host fakes: the "loaded libraries" are the successful dlopens; noload resolves them to handles.
static std::vector<LoadedLib> FakeList() {
    std::vector<LoadedLib> v;
    for (size_t i = 0; i < g_dlopen_calls.size(); ++i)
        if (g_dlopen_ok[i]) v.push_back({g_dlopen_calls[i].name, 0x1000 + i});
    return v;
}
static void* FakeNoload(const char* name) {
    for (size_t i = 0; i < g_dlopen_calls.size(); ++i)
        if (g_dlopen_ok[i] && g_dlopen_calls[i].name == name) return &g_handles[i];
    return nullptr;
}

static ZygiskNextAPI MakeApi() {
    ZygiskNextAPI api{};
    api.connectCompanion = &FakeConnect;
    return api;
}

static LoaderEnv MakeEnv() {
    LoaderEnv e;
    e.get_uid = &FakeUid;
    e.dlopen_fd = &FakeDlopen;
    e.dlsym = &FakeDlsym;
    e.memfd_create_fn = &FakeMemfd;
    static HostEnv h;
    h.list_libs = &FakeList;
    h.noload_fn = &FakeNoload;
    e.host_env = &h;
    return e;
}

static void Reset() {
    g_peer_bytes_at_first_dlopen = -1;
    g_logs.clear();
    SetLogHook(&CaptureLog);
    g_uid = 10123;
    g_connect_calls = 0;
    g_connect_handle = nullptr;
    g_dlopen_calls.clear();
    g_dlopen_fail.clear();
    g_dlopen_ok.clear();
    g_cb_calls.clear();
    g_ni_mode.clear();
    HostResetForTest();
    g_fail_inos.clear();
    g_fail_copies = false;
    g_copy_inos.clear();
    g_copy_fds.clear();
    g_memfd_calls = 0;
    g_memfd_flags = 0;
    g_init_calls.clear();
    g_dlsym_names.clear();
    if (g_peer >= 0) close(g_peer);
    g_peer = -1;
    int sv[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, sv) == 0);
    g_companion_fd = sv[0];
    g_peer = sv[1];
    ResetLoaderForTest();
}

static bool IsClosedFd(int fd) { return fcntl(fd, F_GETFD) == -1 && errno == EBADF; }

// A pipe whose write end is sent as a module "lib" fd. After the loader closes its copy and the
// test closes its own write end, the read end sees EOF only if nobody leaked a copy.
struct PipeLib {
    int r = -1, w = -1;
    ino_t ino = 0;
    PipeLib() {
        int p[2];
        assert(pipe2(p, O_CLOEXEC | O_NONBLOCK) == 0);
        r = p[0];
        w = p[1];
        struct stat st{};
        assert(fstat(w, &st) == 0);
        ino = st.st_ino;
    }
    // True if every write end is closed (test's own is closed here).
    bool AllWritersClosed() {
        if (w >= 0) close(w);
        w = -1;
        char c;
        ssize_t n = read(r, &c, 1);
        return n == 0;
    }
    ~PipeLib() {
        if (r >= 0) close(r);
        if (w >= 0) close(w);
    }
};

// A memfd "lib" (regular file, like the daemon's) with known content.
struct MemLib {
    int fd = -1;
    ino_t ino = 0;
    explicit MemLib(const std::string& content) {
        fd = RealMemfd("testlib", 1u /* MFD_CLOEXEC */);
        assert(fd >= 0);
        assert(write(fd, content.data(), content.size()) == static_cast<ssize_t>(content.size()));
        struct stat st{};
        assert(fstat(fd, &st) == 0);
        ino = st.st_ino;
    }
    ~MemLib() { close(fd); }
};

static void SendFrameWithFds(int fd, const std::vector<uint8_t>& bytes, const std::vector<int>& fds) {
    iovec iov{const_cast<uint8_t*>(bytes.data()), bytes.size()};
    alignas(cmsghdr) char cbuf[CMSG_SPACE(sizeof(int) * kMaxModules)] = {};
    msghdr m{};
    m.msg_iov = &iov;
    m.msg_iovlen = 1;
    if (!fds.empty()) {
        m.msg_control = cbuf;
        m.msg_controllen = CMSG_SPACE(sizeof(int) * fds.size());
        cmsghdr* c = CMSG_FIRSTHDR(&m);
        c->cmsg_level = SOL_SOCKET;
        c->cmsg_type = SCM_RIGHTS;
        c->cmsg_len = CMSG_LEN(sizeof(int) * fds.size());
        memcpy(CMSG_DATA(c), fds.data(), sizeof(int) * fds.size());
    }
    assert(sendmsg(fd, &m, MSG_NOSIGNAL) == static_cast<ssize_t>(bytes.size()));
}

// Sends more fds than the receiver's fixed control buffer allows (hostile-frame test).
static void SendFrameWithManyFds(int fd, const std::vector<uint8_t>& bytes, const std::vector<int>& fds) {
    iovec iov{const_cast<uint8_t*>(bytes.data()), bytes.size()};
    std::vector<char> cbuf(CMSG_SPACE(sizeof(int) * fds.size()));
    msghdr m{};
    m.msg_iov = &iov;
    m.msg_iovlen = 1;
    m.msg_control = cbuf.data();
    m.msg_controllen = cbuf.size();
    cmsghdr* c = CMSG_FIRSTHDR(&m);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = static_cast<size_t>(CMSG_LEN(sizeof(int) * fds.size()));
    memcpy(CMSG_DATA(c), fds.data(), sizeof(int) * fds.size());
    assert(sendmsg(fd, &m, MSG_NOSIGNAL) == static_cast<ssize_t>(bytes.size()));
}

// Reads exactly n bytes from the companion side (blocking with a short poll bound).
static bool ReadN(int fd, uint8_t* buf, size_t n) {
    size_t got = 0;
    while (got < n) {
        pollfd p{fd, POLLIN, 0};
        if (poll(&p, 1, 500) <= 0) return false;
        ssize_t r = read(fd, buf + got, n - got);
        if (r <= 0) return false;
        got += static_cast<size_t>(r);
    }
    return true;
}
static uint32_t U32(const uint8_t* p) {
    return p[0] | p[1] << 8 | p[2] << 16 | static_cast<uint32_t>(p[3]) << 24;
}
static void PutU32ForTest(std::vector<uint8_t>& v, size_t off, uint32_t x) {
    for (int i = 0; i < 4; ++i) v[off + i] = static_cast<uint8_t>(x >> (8 * i));
}
static bool ReadFrame(int fd, std::vector<uint8_t>* out) {
    out->assign(12, 0);
    if (!ReadN(fd, out->data(), 12)) return false;
    uint32_t plen = U32(out->data() + 8);
    out->resize(12 + plen);
    return plen == 0 || ReadN(fd, out->data() + 12, plen);
}
static void ExpectRequest(uint32_t uid, const char* pkg, const char* proc) {
    std::vector<uint8_t> f;
    assert(ReadFrame(g_peer, &f));
    Request r;
    assert(DecodeRequest(f.data(), f.size(), &r));
    assert(r.uid == uid);
    assert(r.package == pkg);
    assert(r.process == proc);
}
static void ExpectAck() {
    std::vector<uint8_t> f;
    assert(ReadFrame(g_peer, &f));
    assert(DecodeAck(f.data(), f.size()));
}
static std::vector<std::string> ReadDones() {
    std::vector<std::string> ids;
    std::vector<uint8_t> f;
    while (ReadFrame(g_peer, &f)) {
        std::string id;
        assert(DecodeDone(f.data(), f.size(), &id));
        ids.push_back(id);
    }
    return ids;
}
static bool PeerSeesEof() {
    pollfd p{g_peer, POLLIN, 0};
    if (poll(&p, 1, 500) <= 0) return false;
    char c;
    return read(g_peer, &c, 1) == 0;
}

static ZnHyosAppSpecializeArgs kArgs = {"com.miui.weather2:remote", "com.miui.weather2", "default"};
static int g_self;

static void Run(const ZygiskNextAPI& api, const LoaderEnv& env) {
    RunLoader(&kArgs, &api, &g_self, env);
}

// ---------- tests ----------

static void NonTargetUid_NoCompanionCall() {
    Reset();
    g_uid = 1000;
    ZygiskNextAPI api = MakeApi();
    Run(api, MakeEnv());
    assert(g_connect_calls == 0);
    assert(g_dlopen_calls.empty());
    g_uid = 99001;  // isolated
    Run(api, MakeEnv());
    assert(g_connect_calls == 0);
}

static void CompanionFdNegative_NoLoad() {
    Reset();
    close(g_companion_fd);
    g_companion_fd = -1;
    ZygiskNextAPI api = MakeApi();
    Run(api, MakeEnv());
    assert(g_connect_calls == 1);
    assert(g_connect_handle == &g_self);
    assert(g_dlopen_calls.empty());
    assert(g_init_calls.empty());
}

static void ReplyEmpty_NoLoad() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    SendFrameWithFds(g_peer, EncodeReply({}), {});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    assert(g_dlopen_calls.empty());
    assert(PeerSeesEof());
    assert(IsClosedFd(g_companion_fd));

    // EOF instead of a reply.
    Reset();
    shutdown(g_peer, SHUT_WR);
    Run(api, MakeEnv());
    assert(g_dlopen_calls.empty());
    assert(IsClosedFd(g_companion_fd));
}

static void FdCountMismatch_NoLoadAndFdsClosed() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    PipeLib lib;
    SendFrameWithFds(g_peer,
                     EncodeReply({{"a:l.so", "l.so", ""}, {"b:l.so", "l.so", ""}}),
                     {lib.w});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    assert(g_dlopen_calls.empty());
    assert(g_init_calls.empty());
    assert(lib.AllWritersClosed());
    assert((ReadDones() == std::vector<std::string>{"a:l.so", "b:l.so"}));
    assert(IsClosedFd(g_companion_fd));
}

// Bad lib names and ids without ':' are load failures: fd closed, nothing dlopened, kDone sent.
static void MalformedEntries_NotLoaded_DoneStillSent() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    PipeLib a, b, c, d, e;
    SendFrameWithFds(g_peer,
                     EncodeReply({{"nocolon", "l.so", ""}, {"p:../x.so", "../x.so", ""},
                                  {"p:a/b.so", "a/b.so", ""}, {"p:lib.txt", "lib.txt", ""},
                                  {"p:ok.so", "ok.so", ""}}),
                     {a.w, b.w, c.w, d.w, e.w});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_dlopen_calls.size() == 1 && g_dlopen_calls[0].name == "/5291374ceda0aef7c5d86cd2a4f6a3ac/p/ok.so");
    assert(a.AllWritersClosed() && b.AllWritersClosed() && c.AllWritersClosed());
    assert(d.AllWritersClosed() && e.AllWritersClosed());
    assert((ReadDones() == std::vector<std::string>{"nocolon", "p:../x.so", "p:a/b.so",
                                                    "p:lib.txt", "p:ok.so"}));
}

// (a) native_init is called once per module with version-2 entries; a returned callback is
// registered and replayed (the module's own lib is loaded, so it sees itself); one kDone per id.
static void NativeInit_CallbackRegisteredAndReplayed() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    PipeLib a, b;
    SendFrameWithFds(g_peer,
                     EncodeReply({{"com.a.b:libfoo.so", "libfoo.so", ""},
                                  {"com.c.d:libbar.so", "libbar.so", ""}}),
                     {a.w, b.w});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_dlopen_calls.size() == 2);
    assert(g_dlopen_calls[0].name == "/5291374ceda0aef7c5d86cd2a4f6a3ac/com.a.b/libfoo.so");
    assert(g_dlopen_calls[0].ino == a.ino);
    assert(g_dlopen_calls[1].name == "/5291374ceda0aef7c5d86cd2a4f6a3ac/com.c.d/libbar.so");
    assert(g_dlopen_calls[1].ino == b.ino);
    assert((g_dlsym_names == std::vector<std::string>{"native_init", "native_init"}));
    assert(g_init_calls.size() == 2);
    assert(g_init_calls[0].handle_index == 0 && g_init_calls[1].handle_index == 1);
    for (const auto& c : g_init_calls) assert(c.version == 2 && c.hook_set && c.unhook_set);
    // Replay: callback 0 registered while lib 0 was loaded -> sees lib 0 (not yet lib 1 ...).
    int cb0_self = 0, cb1_self = 0, cb1_sees_lib0 = 0;
    for (const auto& c : g_cb_calls) {
        if (c.cb == 1 && c.name == "/5291374ceda0aef7c5d86cd2a4f6a3ac/com.a.b/libfoo.so" && c.handle == &g_handles[0]) ++cb1_sees_lib0;
        if (c.cb == 0 && c.name == "/5291374ceda0aef7c5d86cd2a4f6a3ac/com.a.b/libfoo.so" && c.handle == &g_handles[0]) ++cb0_self;
        if (c.cb == 1 && c.name == "/5291374ceda0aef7c5d86cd2a4f6a3ac/com.c.d/libbar.so" && c.handle == &g_handles[1]) ++cb1_self;
    }
    assert(cb0_self == 1 && cb1_self == 1);
    assert(cb1_sees_lib0 == 1);  // a later module's callback is told about the earlier module's lib
    assert(a.AllWritersClosed());
    assert(b.AllWritersClosed());
    assert((ReadDones() == std::vector<std::string>{"com.a.b:libfoo.so", "com.c.d:libbar.so"}));
}

// (b) no native_init symbol: logged, no callback, kDone still sent, next module still loads.
static void NativeInitMissing_DoneStillSent_NoCallback() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    g_ni_mode = {Ni::kMissing, Ni::kCallback};
    PipeLib a, b;
    SendFrameWithFds(g_peer, EncodeReply({{"p:l.so", "l.so", ""}, {"q:l.so", "l.so", ""}}),
                     {a.w, b.w});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_init_calls.size() == 1 && g_init_calls[0].handle_index == 1);
    assert(LogContains("module p:l.so does not export native_init"));
    for (const auto& c : g_cb_calls) assert(c.cb == 1);
    assert((ReadDones() == std::vector<std::string>{"p:l.so", "q:l.so"}));
}

// (c) native_init returns nullptr: no callback registered, kDone sent.
static void NativeInitReturnsNull_DoneStillSent_NoCallback() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    g_ni_mode = {Ni::kNull, Ni::kCallback};
    PipeLib a, b;
    SendFrameWithFds(g_peer, EncodeReply({{"p:l.so", "l.so", ""}, {"q:l.so", "l.so", ""}}),
                     {a.w, b.w});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_init_calls.size() == 2);
    assert(!g_cb_calls.empty());
    for (const auto& c : g_cb_calls) assert(c.cb == 1);
    assert((ReadDones() == std::vector<std::string>{"p:l.so", "q:l.so"}));
}

// (d) same lib basename from two modules: distinct linker names, both loaded.
static void SameLibNameTwoModules_DistinctLinkerNames() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    PipeLib a, b;
    SendFrameWithFds(g_peer,
                     EncodeReply({{"a:libX.so", "libX.so", ""}, {"b:libX.so", "libX.so", ""}}),
                     {a.w, b.w});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_dlopen_calls.size() == 2);
    assert(g_dlopen_calls[0].name == "/5291374ceda0aef7c5d86cd2a4f6a3ac/a/libX.so");
    assert(g_dlopen_calls[1].name == "/5291374ceda0aef7c5d86cd2a4f6a3ac/b/libX.so");
    assert(g_init_calls.size() == 2);
    assert((ReadDones() == std::vector<std::string>{"a:libX.so", "b:libX.so"}));
}

// modulePkg is the id up to the LAST ':'.
static void ModulePkgIsUpToLastColon() {
    assert(ModulePkgFromId("a:b:libX.so") == "a:b");
    assert(ModulePkgFromId("com.a:libX.so") == "com.a");
    assert(ModulePkgFromId("nocolon").empty());
    assert(LinkerNameFor("p:q", "libX.so") == "/5291374ceda0aef7c5d86cd2a4f6a3ac/p/libX.so");
}

// (e) dlopen failure for one entry: others still processed, kDone for both.
static void DlopenFails_DoneStillSent_NextModuleStillLoads() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    g_dlopen_fail = {true, false};
    PipeLib a, b;
    SendFrameWithFds(g_peer, EncodeReply({{"a:l.so", "l.so", ""}, {"b:l.so", "l.so", ""}}),
                     {a.w, b.w});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    // a: first try + app-side copy retry (pipe is not a regular file: no copy), then b.
    assert(g_dlopen_calls.size() == 2);
    assert(g_init_calls.size() == 1);
    assert(g_init_calls[0].handle_index == 1);
    assert(LogContains("dlopen failed for module a:l.so"));
    assert(a.AllWritersClosed());
    assert(b.AllWritersClosed());
    assert((ReadDones() == std::vector<std::string>{"a:l.so", "b:l.so"}));
}

static void DoneFramesSentExactlyOnePerModule() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    PipeLib l0, l1, l2;
    SendFrameWithFds(g_peer,
                     EncodeReply({{"m0:l.so", "l.so", ""}, {"m1:l.so", "l.so", ""}, {"m2:l.so", "l.so", ""}}),
                     {l0.w, l1.w, l2.w});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    std::vector<std::string> ids;
    std::vector<uint8_t> f;
    for (int i = 0; i < 3; ++i) {
        assert(ReadFrame(g_peer, &f));
        std::string id;
        assert(DecodeDone(f.data(), f.size(), &id));
        ids.push_back(id);
    }
    assert((ids == std::vector<std::string>{"m0:l.so", "m1:l.so", "m2:l.so"}));
    assert(!ReadFrame(g_peer, &f));  // nothing more: EOF
}

static void ConnectionClosedAfterLastDone() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    PipeLib a;
    SendFrameWithFds(g_peer, EncodeReply({{"a:l.so", "l.so", ""}}), {a.w});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    std::vector<uint8_t> f;
    assert(ReadFrame(g_peer, &f));
    std::string id;
    assert(DecodeDone(f.data(), f.size(), &id) && id == "a:l.so");
    assert(PeerSeesEof());
    assert(IsClosedFd(g_companion_fd));
}

static void EncodeRequestEmpty_NoSend() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    std::string big(kMaxStr + 1, 'p');
    ZnHyosAppSpecializeArgs args{"proc", big.c_str(), "default"};
    RunLoader(&args, &api, &g_self, MakeEnv());
    assert(g_connect_calls == 1);
    assert(PeerSeesEof());  // first thing seen is EOF: no bytes were sent
    assert(g_dlopen_calls.empty());
    assert(IsClosedFd(g_companion_fd));
}

static void ReceiveTimeout_NoLoad() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    LoaderEnv env = MakeEnv();
    env.recv_timeout_ms = 50;
    Run(api, env);  // peer stays silent
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    assert(g_dlopen_calls.empty());
    assert(IsClosedFd(g_companion_fd));
}

// ---- zn_entry wiring: strong OnAppSpecialized (loader.cpp) overrides the weak default ----
static void (*g_registered_cb)(const ZnHyosAppSpecializeArgs*) = nullptr;
static int FakeRegister(const void* m) {
    g_registered_cb = static_cast<const ZygiskNextHyosModule*>(m)->onAppSpecialized;
    return ZN_SUCCESS;
}
static ZygiskNextRuntime g_rt = {ZN_RUNTIME_HYOS, ZYGISK_NEXT_HYOS_API_VERSION, &FakeRegister};
static const ZygiskNextRuntime* FakeGetRuntime() { return &g_rt; }

static void StrongOnAppSpecializedOverridesWeak() {
    Reset();
    ResetForTest();
    ZygiskNextAPI api = MakeApi();
    api.getRuntime = &FakeGetRuntime;
    int handle;
    zn_module.onModuleLoaded(&handle, &api);
    assert(Api() == &api);
    assert(g_registered_cb == &OnAppSpecialized);
    LoaderEnv env = MakeEnv();
    SetLoaderEnvForTest(&env);
    PipeLib a;
    SendFrameWithFds(g_peer, EncodeReply({{"a:l.so", "l.so", ""}}), {a.w});
    g_registered_cb(&kArgs);
    SetLoaderEnvForTest(nullptr);
    assert(!LogContains("default no-op"));
    assert(g_connect_calls == 1);
    assert(g_connect_handle == &handle);
    assert(g_init_calls.size() == 1 && g_init_calls[0].handle_index == 0);
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert((ReadDones() == std::vector<std::string>{"a:l.so"}));
    ResetForTest();
    assert(Api() == nullptr);
}

// ---------- final fix wave ----------

// I2: the loader waits longer than the companion's whole daemon budget (+ margin for reading the
// request and sending the reply), so a slow-but-successful answer is not dropped.
static_assert(kLoaderRecvTimeoutMs == 2000, "loader recv timeout");
// The Rust companion's shared daemon deadline (env.rs DAEMON_BUDGET_MS).
constexpr int kCompanionDaemonBudgetMs = 1200;
static_assert(kLoaderRecvTimeoutMs >= kCompanionDaemonBudgetMs + 500,
              "loader must outwait the companion's daemon budget");
static void Timeouts_Ordered() {
    assert(LoaderEnv{}.recv_timeout_ms == kLoaderRecvTimeoutMs);
    assert(LoaderEnv{}.recv_timeout_ms > kCompanionDaemonBudgetMs + 500);
}

static void DlopenFailsFirst_CopyAndRetrySucceeds() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    std::string content = "\x7f" "ELF-fake-library-bytes";
    content += std::string(3000, 'z');
    MemLib a(content);
    g_fail_inos = {a.ino};
    lseek(a.fd, 17, SEEK_SET);  // the loader must rewind before copying
    SendFrameWithFds(g_peer, EncodeReply({{"a:libmodule.so", "libmodule.so", ""}}), {a.fd});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_dlopen_calls.size() == 2);
    assert(g_dlopen_calls[0].ino == a.ino);
    assert(g_dlopen_calls[1].ino != a.ino);
    assert(g_copy_inos.count(g_dlopen_calls[1].ino));
    assert(g_dlopen_calls[1].name == g_dlopen_calls[0].name);
    assert(g_dlopen_calls[1].bytes == content);  // the copy's bytes equal the original's
    assert(g_memfd_calls == 1);
    assert(g_memfd_flags & 1u);  // MFD_CLOEXEC
    assert(g_init_calls.size() == 1 && g_init_calls[0].handle_index == 1);
    assert(LogContains("app-side memfd copy"));
    assert(g_copy_fds.size() == 1 && IsClosedFd(g_copy_fds[0]));
    assert((ReadDones() == std::vector<std::string>{"a:libmodule.so"}));
}

// APK-backed entry (lib_offset > 0): the fd is the APK, dlopen gets the offset and nothing is copied.
static void ApkBackedEntry_DlopenWithOffset_NoCopy() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    std::string apk = std::string(8192, 'H') + "LIBBYTES" + std::string(100, 't');
    MemLib a(apk);
    ModuleEntry e{"a:libmodule.so", "libmodule.so", ""};
    e.lib_offset = 8192;
    e.lib_size = 8;
    SendFrameWithFds(g_peer, EncodeReply({e}), {a.fd});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_dlopen_calls.size() == 1);
    assert(g_dlopen_calls[0].offset == 8192);
    assert(g_dlopen_calls[0].bytes.compare(0, 8, "LIBBYTES") == 0);
    assert(g_memfd_calls == 0);
    assert(g_init_calls.size() == 1);
    assert((ReadDones() == std::vector<std::string>{"a:libmodule.so"}));
}

// If mapping from the APK fails, only the entry's bytes (not the whole APK) are copied and the retry
// uses offset 0.
static void ApkBackedEntry_DlopenFails_CopiesOnlyTheRange() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    std::string apk = std::string(8192, 'H') + "LIBBYTES" + std::string(100, 't');
    MemLib a(apk);
    g_fail_inos = {a.ino};
    ModuleEntry e{"a:libmodule.so", "libmodule.so", ""};
    e.lib_offset = 8192;
    e.lib_size = 8;
    SendFrameWithFds(g_peer, EncodeReply({e}), {a.fd});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_dlopen_calls.size() == 2);
    assert(g_dlopen_calls[0].offset == 8192);
    assert(g_dlopen_calls[1].offset == 0);
    assert(g_dlopen_calls[1].bytes == "LIBBYTES");
    assert(g_memfd_calls == 1);
    assert(g_init_calls.size() == 1 && g_init_calls[0].handle_index == 1);
    assert((ReadDones() == std::vector<std::string>{"a:libmodule.so"}));
}

// A range past the end of the APK is never copied.
static void ApkBackedEntry_RangeBeyondFile_NotCopied() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    MemLib a(std::string(100, 'x'));
    g_fail_inos = {a.ino};
    ModuleEntry e{"a:l.so", "l.so", ""};
    e.lib_offset = 64;
    e.lib_size = 100;
    SendFrameWithFds(g_peer, EncodeReply({e}), {a.fd});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_dlopen_calls.size() == 1);
    assert(g_memfd_calls == 0);
    assert((ReadDones() == std::vector<std::string>{"a:l.so"}));
}

static void DlopenFailsBoth_DoneStillSent_NextModuleLoads() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    MemLib a("AAAA"), b("BBBB");
    g_fail_inos = {a.ino};
    g_fail_copies = true;
    SendFrameWithFds(g_peer, EncodeReply({{"a:l.so", "l.so", ""}, {"b:l.so", "l.so", ""}}), {a.fd, b.fd});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_dlopen_calls.size() == 3);  // a, a's copy, b
    assert(g_dlopen_calls[0].ino == a.ino);
    assert(g_dlopen_calls[1].bytes == "AAAA");
    assert(g_dlopen_calls[2].ino == b.ino);
    assert(g_memfd_calls == 1);  // b loaded first try: no copy
    assert(g_init_calls.size() == 1 && g_init_calls[0].handle_index == 2);
    assert(LogContains("dlopen failed for module a:l.so"));
    assert(g_copy_fds.size() == 1 && IsClosedFd(g_copy_fds[0]));
    assert((ReadDones() == std::vector<std::string>{"a:l.so", "b:l.so"}));
}

static void CopyOverCap_NotAttempted() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    MemLib a("0123456789");
    g_fail_inos = {a.ino};
    LoaderEnv env = MakeEnv();
    env.max_copy_bytes = 4;
    SendFrameWithFds(g_peer, EncodeReply({{"a:l.so", "l.so", ""}}), {a.fd});
    Run(api, env);
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert(g_dlopen_calls.size() == 1);
    assert(g_memfd_calls == 0);
    assert(g_init_calls.empty());
    assert(LogContains("too large"));
    assert((ReadDones() == std::vector<std::string>{"a:l.so"}));
    assert(LoaderEnv{}.max_copy_bytes == kMaxLibCopyBytes);
    assert(kMaxLibCopyBytes == 64u * 1024 * 1024);
}

// (4) kAck: sent exactly once, after the Reply was decoded and before the first dlopen.
static void Ack_SentOnceBeforeFirstDlopen() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    PipeLib a, b;
    SendFrameWithFds(g_peer, EncodeReply({{"a:l.so", "l.so", ""}, {"b:l.so", "l.so", ""}}),
                     {a.w, b.w});
    Run(api, MakeEnv());
    size_t req_len = EncodeRequest(Request{10123, "com.miui.weather2", "com.miui.weather2:remote"}).size();
    assert(g_dlopen_calls.size() == 2);
    // At the first dlopen the companion side already held exactly Request + Ack.
    assert(g_peer_bytes_at_first_dlopen == static_cast<ssize_t>(req_len + EncodeAck().size()));
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    ExpectAck();
    assert((ReadDones() == std::vector<std::string>{"a:l.so", "b:l.so"}));  // no second ack
}

static void Ack_NotSentForEmptyReply() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    SendFrameWithFds(g_peer, EncodeReply({}), {});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    assert(PeerSeesEof());  // nothing after the Request: no ack
}

// Fails (EPIPE) exactly the ack frame; everything else goes through.
static ssize_t FailAckSend(int fd, const void* buf, size_t n, int flags) {
    if (n == 12 && DecodeAck(static_cast<const uint8_t*>(buf), n)) {
        errno = EPIPE;
        return -1;
    }
    return send(fd, buf, n, flags);
}

// The ack cannot be sent (companion end gone after the Reply): nothing is loaded or dlopened.
static void AckSendFails_NothingLoaded() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    PipeLib a;
    SendFrameWithFds(g_peer, EncodeReply({{"a:l.so", "l.so", ""}}), {a.w});
    LoaderEnv env = MakeEnv();
    env.send_fn = &FailAckSend;
    Run(api, env);
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    assert(PeerSeesEof());  // no ack, no Done
    assert(g_dlopen_calls.empty());
    assert(g_init_calls.empty());
    assert(LogContains("sending ack failed"));
    assert(a.AllWritersClosed());
    assert(IsClosedFd(g_companion_fd));
}

static void HostileReply_OversizeDeclaredLength_NoLoad() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    std::vector<uint8_t> head(12, 0);
    PutU32ForTest(head, 0, kMagic);
    PutU32ForTest(head, 4, static_cast<uint32_t>(MsgType::kReply));
    PutU32ForTest(head, 8, 0xFFFFFFFFu);  // a length the receiver must reject before allocating
    SendFrameWithFds(g_peer, head, {});
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    assert(g_dlopen_calls.empty());
    assert(g_init_calls.empty());
    assert(IsClosedFd(g_companion_fd));
}

static void HostileReply_TooManyFds_AllClosed_NoLoad() {
    Reset();
    ZygiskNextAPI api = MakeApi();
    std::vector<PipeLib> libs(kMaxModules + 1);
    std::vector<int> writers;
    for (auto& lib : libs) writers.push_back(lib.w);
    SendFrameWithManyFds(g_peer, EncodeReply({}), writers);
    Run(api, MakeEnv());
    ExpectRequest(10123, "com.miui.weather2", "com.miui.weather2:remote");
    assert(g_dlopen_calls.empty());
    assert(g_init_calls.empty());
    for (auto& lib : libs) assert(lib.AllWritersClosed());  // no fd leaked
    assert(IsClosedFd(g_companion_fd));
}

int main() {
    HostileReply_OversizeDeclaredLength_NoLoad();
    HostileReply_TooManyFds_AllClosed_NoLoad();
    NonTargetUid_NoCompanionCall();
    CompanionFdNegative_NoLoad();
    ReplyEmpty_NoLoad();
    FdCountMismatch_NoLoadAndFdsClosed();
    NativeInit_CallbackRegisteredAndReplayed();
    NativeInitMissing_DoneStillSent_NoCallback();
    NativeInitReturnsNull_DoneStillSent_NoCallback();
    SameLibNameTwoModules_DistinctLinkerNames();
    ModulePkgIsUpToLastColon();
    MalformedEntries_NotLoaded_DoneStillSent();
    DlopenFails_DoneStillSent_NextModuleStillLoads();
    DoneFramesSentExactlyOnePerModule();
    ConnectionClosedAfterLastDone();
    EncodeRequestEmpty_NoSend();
    ReceiveTimeout_NoLoad();
    StrongOnAppSpecializedOverridesWeak();
    Timeouts_Ordered();
    DlopenFailsFirst_CopyAndRetrySucceeds();
    ApkBackedEntry_DlopenWithOffset_NoCopy();
    ApkBackedEntry_DlopenFails_CopiesOnlyTheRange();
    ApkBackedEntry_RangeBeyondFile_NotCopied();
    DlopenFailsBoth_DoneStillSent_NextModuleLoads();
    CopyOverCap_NotAttempted();
    Ack_SentOnceBeforeFirstDlopen();
    Ack_NotSentForEmptyReply();
    AckSendFails_NothingLoaded();
    std::puts("loader_test ok");
    return 0;
}
