// Multi-TU host test: see native_host_test.srcs.
#include <unistd.h>

#include <cassert>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "main/cpp/hyos/native_host.h"
#include "main/cpp/hyos/zn_entry.h"

using namespace vector::hyos;

// ---------- fake dl_iterate_phdr snapshot ----------
static const std::vector<LoadedLib> kBaseLibs = {
    {"/system_ext/lib64/libhyper_os_flutter.so", 0x7300000000},
    {"/system/lib64/libc.so", 0x7200000000},
};
static const LoadedLib kSqlite = {"/data/app/~~x/com.miui.weather2/lib/arm64/libsqlite3.so",
                                  0x7400000000};
static const LoadedLib kApkFoo = {"/data/app/x/base.apk!/lib/arm64-v8a/libfoo.so", 0x7500000000};
static std::vector<LoadedLib> g_libs;
static int g_list_calls = 0;
static void (*g_on_list)() = nullptr;  // runs inside the fake iteration (re-entrancy probe)
static std::vector<LoadedLib> FakeList() {
    ++g_list_calls;
    if (g_on_list) {
        auto f = g_on_list;
        g_on_list = nullptr;  // one shot, no recursion
        f();
    }
    return g_libs;
}

// ---------- logs ----------
static std::vector<std::string> g_logs;
static void CaptureLog(int, const char* msg) { g_logs.emplace_back(msg); }
static int LogCount(const std::string& needle) {
    int n = 0;
    for (const auto& l : g_logs)
        if (l.find(needle) != std::string::npos) ++n;
    return n;
}

// ---------- fake ZN API ----------
struct Resolver {
    std::string path;
    void* base;
};
static std::vector<Resolver*> g_live_resolvers;
static std::vector<std::string> g_resolver_paths;
static std::vector<void*> g_resolver_bases;
static ZnSymbolResolver* FakeNewResolver(const char* path, void* base) {
    auto* r = new Resolver{path, base};
    g_live_resolvers.push_back(r);
    g_resolver_paths.emplace_back(path);
    g_resolver_bases.push_back(base);
    return reinterpret_cast<ZnSymbolResolver*>(r);
}
static void FakeFreeResolver(ZnSymbolResolver* rr) {
    auto* r = reinterpret_cast<Resolver*>(rr);
    for (size_t i = 0; i < g_live_resolvers.size(); ++i) {
        if (g_live_resolvers[i] == r) {
            g_live_resolvers.erase(g_live_resolvers.begin() + i);
            delete r;
            return;
        }
    }
    assert(false && "double free / unknown resolver");
}
static size_t g_lookup_size = 64;  // reported symbol size (0 = unknown)
static void* FakeLookup(ZnSymbolResolver* rr, const char* name, bool prefix, size_t* size) {
    auto* r = reinterpret_cast<Resolver*>(rr);
    assert(!prefix);
    if (size) *size = g_lookup_size;
    uintptr_t base = reinterpret_cast<uintptr_t>(r->base);
    std::string n = name;
    if (n == "sqlite3_open_v2") return reinterpret_cast<void*>(base + 0x4100);
    if (n == "foo_fn") return reinterpret_cast<void*>(base + 0x200);
    if (n == "__loader_dlopen") return reinterpret_cast<void*>(0x7100001000);
    if (n == "__loader_android_dlopen_ext") return reinterpret_cast<void*>(0x7100002000);
    return nullptr;
}

struct HookCall {
    void* target;
    void* repl;
};
static std::vector<HookCall> g_hooks;
static bool g_hook_fail = false;
static void (*g_in_zn_hook)() = nullptr;
static int FakeInlineHook(void* target, void* repl, void** orig) {
    if (g_in_zn_hook) { auto f = g_in_zn_hook; g_in_zn_hook = nullptr; f(); }
    if (g_hook_fail) return ZN_FAILED;
    for (auto& h : g_hooks)
        if (h.target == target) return ZN_FAILED;  // one hook per address
    g_hooks.push_back({target, repl});
    if (orig) *orig = reinterpret_cast<void*>(0xABCD);
    return ZN_SUCCESS;
}

static ZygiskNextAPI g_api;
static int g_unhooked = 0;
static int FakeUnhook(void*) { ++g_unhooked; return ZN_SUCCESS; }
static int g_hooks_inside = 0;
static void HookingCb(const char*, void*) {
    void* b = nullptr;
    static uintptr_t next = 0x9000;
    if (HostHook(reinterpret_cast<void*>(next++), reinterpret_cast<void*>(0x8888), &b) == 0)
        ++g_hooks_inside;
}


// Fake "original" loader function installed as *orig for the dlopen hooks.
static int g_orig_dlopen_calls = 0;
static bool g_orig_returns_null = false;
static void* FakeOrigDlopen(const char*, int flags, const void* caller) {
    ++g_orig_dlopen_calls;
    assert(caller == reinterpret_cast<void*>(0x55) || caller == nullptr);
    if (g_orig_returns_null) return nullptr;
    if (flags & 4) return reinterpret_cast<void*>(0x1);  // RTLD_NOLOAD: fixed handle
    return reinterpret_cast<void*>(0x1 + 0x10 * (g_orig_dlopen_calls - 1));  // distinct per load
}
static int FakeInlineHookLoader(void* target, void* repl, void** orig) {
    int r = FakeInlineHook(target, repl, orig);
    if (r == ZN_SUCCESS && orig) *orig = reinterpret_cast<void*>(&FakeOrigDlopen);
    return r;
}
// ZN made the hook live but has not written *orig.
static int FakeInlineHookNoOrig(void* target, void* repl, void**) {
    g_hooks.push_back({target, repl});
    return ZN_SUCCESS;
}


static std::vector<void*> g_noload_calls_h;
static std::vector<std::string> g_noload_names;
static void* FakeNoload(const char* name) {
    g_noload_names.emplace_back(name);
    return reinterpret_cast<void*>(0x1000 + g_noload_names.size());
}

static void Reset() {
    HostResetForTest();
    g_logs.clear();
    SetLogHook(&CaptureLog);
    g_libs = kBaseLibs;
    g_list_calls = 0;
    g_on_list = nullptr;
    for (auto* r : g_live_resolvers) delete r;
    g_live_resolvers.clear();
    g_resolver_paths.clear();
    g_resolver_bases.clear();
    g_hooks.clear();
    g_hook_fail = false;
    g_lookup_size = 64;
    g_orig_dlopen_calls = 0;
    g_noload_names.clear();
    g_api = ZygiskNextAPI{};
    g_api.newSymbolResolver = &FakeNewResolver;
    g_api.freeSymbolResolver = &FakeFreeResolver;
    g_api.symbolLookup = &FakeLookup;
    g_api.inlineHook = &FakeInlineHookLoader;
    g_api.inlineUnhook = &FakeUnhook;
    HostEnv env;
    env.api = &g_api;
    env.list_libs = &FakeList;
    env.noload_fn = &FakeNoload;
    env.loader_lib = "linker64";
    HostSetEnv(env);
}

struct Got {
    std::string name;
    void* handle;
};
static std::vector<Got> g_got;
static void Cb(const char* name, void* h) { g_got.push_back({name, h}); }
static std::vector<Got> g_got2;
static void Cb2(const char* name, void* h) { g_got2.push_back({name, h}); }
static void ReentrantCb(const char* name, void* h) {
    g_got.push_back({name, h});
    HostAddCallback(&Cb2);  // would deadlock if invoked under the lock
}

static void* HookTarget(void* target) {
    for (auto& h : g_hooks)
        if (h.target == target) return h.repl;
    return nullptr;
}
using LoaderDlopen = void* (*)(const char*, int, const void*);
using LoaderDlopenExt = void* (*)(const char*, int, const void*, const void*);

// ---------- tests ----------

static void Entries_Version2() {
    Reset();
    const NativeAPIEntries* e = HostEntries();
    assert(e && e->version == 2);
    assert(e->hookFunc == &HostHook && e->unhookFunc == &HostUnhook);
}

static void Hook_Success_SetsBackup() {
    Reset();
    void* backup = nullptr;
    assert(HostHook(reinterpret_cast<void*>(0x1234), reinterpret_cast<void*>(0x5678), &backup) == 0);
    assert(backup != nullptr);  // written by the fake inlineHook
    assert(HookTarget(reinterpret_cast<void*>(0x1234)) == reinterpret_cast<void*>(0x5678));
}

static void Hook_Failures_ReturnMinusOne() {
    Reset();
    void* backup = nullptr;
    assert(HostHook(nullptr, reinterpret_cast<void*>(0x5678), &backup) == -1);
    assert(HostHook(reinterpret_cast<void*>(0x1234), nullptr, &backup) == -1);
    assert(g_hooks.empty());
    g_hook_fail = true;
    assert(HostHook(reinterpret_cast<void*>(0x1234), reinterpret_cast<void*>(0x5678), &backup) == -1);
    g_hook_fail = false;
    g_api.inlineHook = nullptr;  // no ZN api -> failure, not a crash
    assert(HostHook(reinterpret_cast<void*>(0x1234), reinterpret_cast<void*>(0x5678), &backup) == -1);
}

static void Unhook_Works() {
    Reset();
    g_unhooked = 0;
    assert(HostUnhook(reinterpret_cast<void*>(0x1234)) == 0);
    assert(g_unhooked == 1);
    assert(HostUnhook(nullptr) == -1);
}

static void AddCallback_ReplaysLoadedLibsThenLaterLoads() {
    Reset();
    g_got.clear();
    HostAddCallback(&Cb);
    assert(g_got.size() == 2);
    assert(g_got[0].name == "/system_ext/lib64/libhyper_os_flutter.so");
    assert(g_got[1].name == "/system/lib64/libc.so");
    assert(g_got[0].handle == reinterpret_cast<void*>(0x1001));  // handles from noload_fn
    assert(g_got[1].handle == reinterpret_cast<void*>(0x1002));
    assert(g_noload_names.size() == 2);
    HostNotifyLoaded("libz.so", reinterpret_cast<void*>(0x77));
    assert(g_got.size() == 3 && g_got[2].name == "libz.so" && g_got[2].handle == reinterpret_cast<void*>(0x77));
}

static void AddCallback_NullIgnored_NoNoloadFnSkipsReplay() {
    Reset();
    g_got.clear();
    HostAddCallback(nullptr);
    HostNotifyLoaded("libz.so", nullptr);  // must not crash
    HostEnv env;
    env.api = &g_api;
    env.list_libs = &FakeList;
    env.noload_fn = nullptr;
    env.loader_lib = "linker64";
    HostSetEnv(env);
    HostAddCallback(&Cb);
    assert(g_got.empty());
    HostNotifyLoaded("libz.so", reinterpret_cast<void*>(0x77));
    assert(g_got.size() == 1);
}

static void* g_dup_h = reinterpret_cast<void*>(0x1001);
static void LiveDuringReplayCb(const char* name, void* h) {
    g_got.push_back({name, h});
    if (g_got.size() == 1) HostNotifyLoaded("/late/libx.so", reinterpret_cast<void*>(0x2222));  // live event mid-replay
}
static void* SameHandleNoload(const char*) { return g_dup_h; }
static void* NoloadViaHook(const char* name) {
    auto d = reinterpret_cast<LoaderDlopen>(HookTarget(reinterpret_cast<void*>(0x7100001000)));
    return d(name, 4 /*RTLD_NOLOAD*/, nullptr);
}
static void NoloadReplay_ThroughHook_NoDuplicateForEarlierCallbacks() {
    Reset();
    g_got.clear();
    g_got2.clear();
    HostAddCallback(&Cb);  // installs hooks; default replay (fake noload)
    size_t before = g_got.size();
    HostEnv env;
    env.api = &g_api;
    env.list_libs = &FakeList;
    env.noload_fn = &NoloadViaHook;  // like the default dlopen(RTLD_NOLOAD) going through our hook
    env.loader_lib = "linker64";
    HostSetEnv(env);
    HostAddCallback(&Cb2);
    assert(g_got.size() == before);  // earlier callback not re-notified by the NOLOAD replay
    assert(g_got2.size() == 1);      // both libs resolve to handle 0x1: deduped to one
}

static void* g_h1 = reinterpret_cast<void*>(0x1001);
static void Dedup_LiveThenReplay() {
    Reset();
    g_got.clear();
    HostAddCallback(&Cb);  // replays libs with handles 0x1001, 0x1002
    size_t n = g_got.size();
    HostNotifyLoaded("/again/libx.so", g_h1);  // same handle live: already delivered
    assert(g_got.size() == n);
    HostNotifyLoaded("libnew.so", reinterpret_cast<void*>(0x5555));
    assert(g_got.size() == n + 1);
}

static void ThrowingCb(const char*, void*) { throw 1; }
static void Callback_Throws_OthersStillCalled() {
    Reset();
    g_got.clear();
    g_libs.clear();
    HostAddCallback(&ThrowingCb);
    HostAddCallback(&Cb);
    HostNotifyLoaded("libz.so", reinterpret_cast<void*>(0x77));
    assert(g_got.size() == 1);
}

static void Install_NotHoldingLockDuringZn() {
    Reset();
    g_in_zn_hook = []() { HostInstallLoaderHooks(); };  // re-entrant call: must not deadlock/redo
    HostInstallLoaderHooks();
    g_in_zn_hook = nullptr;
    assert(g_hooks.size() == 2);
}

static void Replay_SkipsLibDeliveredLiveMeanwhile() {
    Reset();
    g_got.clear();
    HostEnv env;
    env.api = &g_api;
    env.list_libs = &FakeList;
    env.noload_fn = &SameHandleNoload;  // both listed libs resolve to the handle delivered live
    env.loader_lib = "linker64";
    HostSetEnv(env);
    HostAddCallback(&LiveDuringReplayCb);
    // 1st replay delivery, then a live one; the 2nd replayed lib (same handle as the 1st) is deduped.
    assert(g_got.size() == 2);
    assert(g_got[1].name == "/late/libx.so");
    HostNotifyLoaded("libz.so", g_dup_h);  // handle already delivered: not again
    assert(g_got.size() == 2);
}

static void Callback_AddedInsideCallback_NoDeadlock() {
    Reset();
    g_got.clear();
    g_got2.clear();
    g_libs.clear();  // nothing to replay
    HostAddCallback(&ReentrantCb);
    HostNotifyLoaded("libz.so", reinterpret_cast<void*>(0x77));
    assert(g_got.size() == 1);
    assert(g_got2.empty());  // list was copied before the call: new cb not called for this event
    HostNotifyLoaded("liby.so", reinterpret_cast<void*>(0x78));
    assert(g_got2.size() == 1 && g_got2[0].name == "liby.so");
}

static void AddCallback_InstallsLoaderHooksAndNotifiesOnDlopen() {
    Reset();
    g_got.clear();
    HostAddCallback(&Cb);
    assert(g_hooks.size() == 2);
    assert(g_resolver_paths[0] == "linker64");
    assert(g_live_resolvers.empty());
    g_got.clear();
    auto d = reinterpret_cast<LoaderDlopen>(HookTarget(reinterpret_cast<void*>(0x7100001000)));
    assert(d != nullptr);
    void* h = d("libsqlite3.so", 2, reinterpret_cast<void*>(0x55));
    assert(h == reinterpret_cast<void*>(0x1));
    assert(g_orig_dlopen_calls == 1);
    assert(g_got.size() == 1 && g_got[0].name == "libsqlite3.so" && g_got[0].handle == h);
    auto e = reinterpret_cast<LoaderDlopenExt>(HookTarget(reinterpret_cast<void*>(0x7100002000)));
    g_got.clear();
    e("libfoo.so", 2, nullptr, nullptr);
    assert(g_got.size() == 1 && g_got[0].name == "libfoo.so");
    // Idempotent.
    HostInstallLoaderHooks();
    assert(g_hooks.size() == 2);
}

static void HookedDlopen_FailedLoad_NoNotify() {
    Reset();
    g_got.clear();
    HostAddCallback(&Cb);
    g_got.clear();
    g_orig_returns_null = true;
    auto d = reinterpret_cast<LoaderDlopen>(HookTarget(reinterpret_cast<void*>(0x7100001000)));
    assert(d("libnope.so", 2, nullptr) == nullptr);
    assert(g_got.empty());
    g_orig_returns_null = false;
}

static void HookedDlopen_CallbackMayHook_NoDeadlock() {
    Reset();
    g_hooks_inside = 0;
    HostAddCallback(&HookingCb);  // replays 2 libs, hooking inside each call
    assert(g_hooks_inside == 2);
    g_hooks_inside = 0;
    auto d = reinterpret_cast<LoaderDlopen>(HookTarget(reinterpret_cast<void*>(0x7100001000)));
    d("libsqlite3.so", 2, nullptr);
    assert(g_hooks_inside == 1);
}

static void LinkerSymbolTooSmall_Refused() {
    Reset();
    g_lookup_size = 8;
    HostInstallLoaderHooks();
    assert(g_hooks.empty());
    assert(LogCount("not hooking") == 2);
    Reset();
    g_lookup_size = 0;
    HostInstallLoaderHooks();
    assert(g_hooks.size() == 2);
    assert(LogCount("unknown; hooking anyway") == 2);
    Reset();
    g_lookup_size = kMinHookableSize;
    HostInstallLoaderHooks();
    assert(g_hooks.size() == 2);
}

static void HookInstallFails_CallbacksStillRegistered() {
    Reset();
    g_got.clear();
    g_hook_fail = true;
    HostAddCallback(&Cb);  // replay still happens
    assert(g_got.size() == 2);
    assert(g_hooks.empty());
    assert(LogCount("load watcher unavailable") == 1);
    g_hook_fail = false;
    HostInstallLoaderHooks();  // not retried
    assert(g_hooks.empty());
}

static void HookedLoader_NullOrig_ReturnsNullNoCrash() {
    Reset();
    g_api.inlineHook = &FakeInlineHookNoOrig;
    g_got.clear();
    HostInstallLoaderHooks();
    assert(g_hooks.size() == 2);
    auto d = reinterpret_cast<LoaderDlopen>(HookTarget(reinterpret_cast<void*>(0x7100001000)));
    auto e = reinterpret_cast<LoaderDlopenExt>(HookTarget(reinterpret_cast<void*>(0x7100002000)));
    assert(d("libsqlite3.so", 2, nullptr) == nullptr);
    assert(e("libsqlite3.so", 2, nullptr, nullptr) == nullptr);
    assert(LogCount("has no original yet") == 1);
    assert(g_got.empty());
}

static void SelfLib_DeliveredOnceFirst_EvenWhenListerReportsIt() {
    Reset();
    g_got.clear();
    // The lister + noload report 0x1001 under a path; the module lib is the same handle.
    void* self = reinterpret_cast<void*>(0x1001);
    HostAddCallback(&Cb, "/vxh/p/libm.so", self);
    assert(!g_got.empty());
    assert(g_got[0].name == "/vxh/p/libm.so" && g_got[0].handle == self);
    int n = 0;
    for (const auto& g : g_got) n += g.handle == self;
    assert(n == 1);
}

static void SelfLib_NotReplayable_StillDeliveredOnce() {
    Reset();
    g_got.clear();
    void* self = reinterpret_cast<void*>(0x9999);  // lister knows nothing of it
    HostAddCallback(&Cb, "/vxh/p/libm.so", self);
    int n = 0;
    for (const auto& g : g_got) n += g.handle == self;
    assert(n == 1);
    HostNotifyLoaded("/vxh/p/libm.so", self);  // live duplicate
    n = 0;
    for (const auto& g : g_got) n += g.handle == self;
    assert(n == 1);
}

static void SelfLib_LaterCallbackSeesEarlierModuleLib() {
    Reset();
    g_got.clear();
    g_got2.clear();
    void* a = reinterpret_cast<void*>(0x9001);
    HostAddCallback(&Cb, "/vxh/a/liba.so", a);
    void* b = reinterpret_cast<void*>(0x9002);
    HostAddCallback(&Cb2, "/vxh/b/libb.so", b);
    int na = 0, nb = 0;
    for (const auto& g : g_got2) {
        na += g.handle == a && g.name == "/vxh/a/liba.so";
        nb += g.handle == b;
    }
    assert(na == 1 && nb == 1);
    // The first callback is not told about its own lib again, nor about b by replay.
    int ca = 0;
    for (const auto& g : g_got) ca += g.handle == a;
    assert(ca == 1);
}

static void SelfLib_AlsoInLister_NoDuplicateForLaterCallback() {
    Reset();
    g_got.clear();
    g_got2.clear();
    void* a = reinterpret_cast<void*>(0x1002);  // same handle the fake lister yields
    HostAddCallback(&Cb, "/vxh/a/liba.so", a);
    HostAddCallback(&Cb2, "/vxh/b/libb.so", reinterpret_cast<void*>(0x9002));
    int n = 0;
    for (const auto& g : g_got2) n += g.handle == a;
    assert(n == 1);
}

int main() {
    alarm(10);  // a deadlock aborts the test instead of hanging the runner
    Entries_Version2();
    Hook_Success_SetsBackup();
    Hook_Failures_ReturnMinusOne();
    Unhook_Works();
    AddCallback_ReplaysLoadedLibsThenLaterLoads();
    AddCallback_NullIgnored_NoNoloadFnSkipsReplay();
    NoloadReplay_ThroughHook_NoDuplicateForEarlierCallbacks();
    Dedup_LiveThenReplay();
    SelfLib_DeliveredOnceFirst_EvenWhenListerReportsIt();
    SelfLib_NotReplayable_StillDeliveredOnce();
    SelfLib_LaterCallbackSeesEarlierModuleLib();
    SelfLib_AlsoInLister_NoDuplicateForLaterCallback();
    Callback_Throws_OthersStillCalled();
    Install_NotHoldingLockDuringZn();
    Replay_SkipsLibDeliveredLiveMeanwhile();
    Callback_AddedInsideCallback_NoDeadlock();
    AddCallback_InstallsLoaderHooksAndNotifiesOnDlopen();
    HookedDlopen_FailedLoad_NoNotify();
    HookedDlopen_CallbackMayHook_NoDeadlock();
    LinkerSymbolTooSmall_Refused();
    HookInstallFails_CallbacksStillRegistered();
    HookedLoader_NullOrig_ReturnsNullNoCrash();
    std::puts("native_host_test ok");
    return 0;
}
