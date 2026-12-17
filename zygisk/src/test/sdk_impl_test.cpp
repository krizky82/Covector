// Multi-TU host test: see sdk_impl_test.srcs.
#include <unistd.h>

#include <cassert>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "main/cpp/hyos/sdk_impl.h"
#include "main/cpp/hyos/zn_entry.h"

using namespace vector::hyos;

// ---------- fake dl_iterate_phdr snapshot ----------
static const std::vector<LoadedLib> kBaseLibs = {
    {"/system/bin/app_process64", 0x5f00000000},
    {"/apex/com.android.runtime/bin/linker64", 0x7100000000},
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
static std::vector<LoadedLib> With(std::initializer_list<LoadedLib> extra) {
    std::vector<LoadedLib> v = kBaseLibs;
    v.insert(v.end(), extra.begin(), extra.end());
    return v;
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
static int FakeInlineHook(void* target, void* repl, void** orig) {
    if (g_hook_fail) return ZN_FAILED;
    for (auto& h : g_hooks)
        if (h.target == target) return ZN_FAILED;  // one hook per address
    g_hooks.push_back({target, repl});
    if (orig) *orig = reinterpret_cast<void*>(0xABCD);
    return ZN_SUCCESS;
}

static ZygiskNextAPI g_api;

// Fake "original" loader function installed as *orig for the dlopen hooks.
static int g_orig_dlopen_calls = 0;
static void* FakeOrigDlopen(const char*, int, const void* caller) {
    ++g_orig_dlopen_calls;
    assert(caller == reinterpret_cast<void*>(0x55) || caller == nullptr);
    g_libs = With({kSqlite});  // the lib becomes visible once the load completed
    return reinterpret_cast<void*>(0x1);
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

static void Reset() {
    SdkResetForTest();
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
    g_api = ZygiskNextAPI{};
    g_api.newSymbolResolver = &FakeNewResolver;
    g_api.freeSymbolResolver = &FakeFreeResolver;
    g_api.symbolLookup = &FakeLookup;
    g_api.inlineHook = &FakeInlineHookLoader;
    SdkEnv env;
    env.api = &g_api;
    env.list_libs = &FakeList;
    env.loader_lib = "linker64";
    SdkSetEnv(env);
}

struct Fired {
    void* base;
    void* arg;
};
static std::vector<Fired> g_fired;
static void Cb(void* base, void* arg) { g_fired.push_back({base, arg}); }

static void* HookTarget(void* target) {
    for (auto& h : g_hooks)
        if (h.target == target) return h.repl;
    return nullptr;
}
using LoaderDlopen = void* (*)(const char*, int, const void*);
using LoaderDlopenExt = void* (*)(const char*, int, const void*, const void*);

// ---------- tests ----------

static void FindLibBase_MatchesBasenameAndSuffix() {
    std::vector<LoadedLib> libs = With({kSqlite});
    uintptr_t base = 0;
    std::string name;
    assert(FindLibBase(libs, "libc.so", &base, &name));
    assert(base == 0x7200000000 && name == "/system/lib64/libc.so");
    assert(FindLibBase(libs, "lib64/libc.so", &base, &name) && base == 0x7200000000);
    assert(FindLibBase(libs, "/system/lib64/libc.so", &base, &name) && base == 0x7200000000);
    assert(!FindLibBase(libs, "bc.so", &base, &name));        // no partial basename match
    assert(!FindLibBase(libs, "b64/libc.so", &base, &name));  // suffix must start at '/'
    assert(!FindLibBase(libs, "libfoo.so", &base, &name));
    assert(!FindLibBase(libs, "", &base, &name));
    assert(!FindLibBase(libs, nullptr, &base, &name));
    assert(FindLibBase(libs, "libsqlite3.so", &base, &name) && base == 0x7400000000);
}

static void FindBase_ApkEmbeddedLib_Matches() {
    std::vector<LoadedLib> libs = With({kApkFoo});
    uintptr_t base = 0;
    std::string name;
    assert(FindLibBase(libs, "libfoo.so", &base, &name));
    assert(base == 0x7500000000);
    assert(name == "/data/app/x/base.apk!/lib/arm64-v8a/libfoo.so");
    assert(FindLibBase(libs, "arm64-v8a/libfoo.so", &base, &name) && base == 0x7500000000);
    assert(!FindLibBase(libs, "base.apk", &base, &name));
}

static void FindBase_BasenameExactNotSubstring() {
    std::vector<LoadedLib> libs = With({{"/system/lib64/libmisqlite3.so", 0x7600000000}});
    uintptr_t base = 0;
    assert(!FindLibBase(libs, "libsqlite3.so", &base, nullptr));
    assert(!FindLibBase(libs, "libmisqlite3", &base, nullptr));
    libs.push_back(kSqlite);
    assert(FindLibBase(libs, "libsqlite3.so", &base, nullptr) && base == 0x7400000000);
    assert(FindLibBase(libs, "libmisqlite3.so", &base, nullptr) && base == 0x7600000000);
}

static void LibAlreadyMapped_CallbackFiresImmediately() {
    Reset();
    g_fired.clear();
    int arg;
    SdkOnLibLoaded("libc.so", &Cb, &arg);
    assert(g_fired.size() == 1);
    assert(g_fired[0].base == reinterpret_cast<void*>(0x7200000000));
    assert(g_fired[0].arg == &arg);
    assert(g_hooks.empty());  // no load watcher needed
    assert(SdkPendingCountForTest() == 0);
}

static void LibLoadedLater_FiresOnceViaPhdr() {
    Reset();
    g_fired.clear();
    int arg;
    SdkOnLibLoaded("libsqlite3.so", &Cb, &arg);
    assert(g_fired.empty());
    assert(SdkPendingCountForTest() == 1);
    // Load watcher: both linker entry points hooked, resolved in the loader lib.
    assert(g_hooks.size() == 2);
    assert(g_resolver_paths[0] == "linker64");
    assert(g_live_resolvers.empty());
    void* repl = HookTarget(reinterpret_cast<void*>(0x7100001000));
    assert(repl != nullptr);
    assert(HookTarget(reinterpret_cast<void*>(0x7100002000)) != nullptr);
    // The app dlopens: the hooked entry calls the original (caller passed through), then scans.
    auto hooked = reinterpret_cast<LoaderDlopen>(repl);
    int before = g_list_calls;
    void* h = hooked("libsqlite3.so", 2, reinterpret_cast<void*>(0x55));
    assert(h == reinterpret_cast<void*>(0x1));
    assert(g_orig_dlopen_calls == 1);
    assert(g_list_calls == before + 1);  // fresh phdr snapshot after the original returned
    assert(g_fired.size() == 1);
    assert(g_fired[0].base == reinterpret_cast<void*>(0x7400000000));
    assert(g_fired[0].arg == &arg);
    assert(SdkPendingCountForTest() == 0);
    before = g_list_calls;
    hooked("libother.so", 2, nullptr);
    SdkScanPending();
    assert(g_fired.size() == 1);          // exactly once
    assert(g_list_calls == before);       // nothing pending: no iteration at all
    // A later registration reuses the installed watcher.
    SdkOnLibLoaded("libsqlite3.so", &Cb, &arg);
    assert(g_fired.size() == 2);
    assert(g_hooks.size() == 2);
}

static void TwoRegistrationsSameLib_BothFireOnce() {
    Reset();
    g_fired.clear();
    int a1, a2;
    SdkOnLibLoaded("libsqlite3.so", &Cb, &a1);
    SdkOnLibLoaded("libsqlite3.so", &Cb, &a2);
    assert(g_fired.empty());
    assert(SdkPendingCountForTest() == 2);
    assert(g_hooks.size() == 2);  // watcher installed once
    g_libs = With({kSqlite});
    SdkScanPending();
    SdkScanPending();
    assert(g_fired.size() == 2);
    assert(g_fired[0].arg == &a1);
    assert(g_fired[1].arg == &a2);
    assert(SdkPendingCountForTest() == 0);
}

// Re-entrancy: the iteration itself and the fired callback both call back into the SDK (taking
// our mutex). Holding the mutex while iterating or firing would deadlock (alarm() aborts a hang).
static int g_reentrant_fired = 0;
static void ProbeLockFree() { (void)SdkPendingCountForTest(); }
static void ReentrantCb(void* base, void* arg) {
    Cb(base, arg);
    SdkOnLibLoaded("libc.so", [](void*, void*) { ++g_reentrant_fired; }, nullptr);
    SdkOnLibLoaded("libbar.so", &Cb, nullptr);  // registers a new pending entry
}
static void PendingScan_DoesNotHoldLockWhileIterating() {
    Reset();
    g_fired.clear();
    g_reentrant_fired = 0;
    int arg;
    SdkOnLibLoaded("libsqlite3.so", &ReentrantCb, &arg);
    assert(SdkPendingCountForTest() == 1);
    g_libs = With({kSqlite});
    g_on_list = &ProbeLockFree;
    SdkScanPending();
    assert(g_on_list == nullptr);  // the probe ran inside the iteration
    assert(g_fired.size() == 1 && g_fired[0].arg == &arg);
    assert(g_reentrant_fired == 1);
    assert(SdkPendingCountForTest() == 1);  // libbar.so
    // Also through on_lib_loaded's immediate check.
    g_on_list = &ProbeLockFree;
    SdkOnLibLoaded("libc.so", &Cb, nullptr);
    assert(g_on_list == nullptr);
    assert(g_fired.size() == 2);
}

static void HookSymbol_LibNotMapped_Fails() {
    Reset();
    g_api.inlineHook = &FakeInlineHook;
    void* orig = nullptr;
    assert(SdkHookSymbol("libsqlite3.so", "sqlite3_open_v2", reinterpret_cast<void*>(0x9), &orig) != 0);
    assert(orig == nullptr);
    assert(g_resolver_paths.empty());
    assert(g_hooks.empty());
}

static void HookSymbol_SymbolMissing_Fails() {
    Reset();
    g_api.inlineHook = &FakeInlineHook;
    g_libs = With({kSqlite});
    void* orig = nullptr;
    assert(SdkHookSymbol("libsqlite3.so", "nope", reinterpret_cast<void*>(0x9), &orig) != 0);
    assert(orig == nullptr);
    assert(g_hooks.empty());
    assert(g_live_resolvers.empty());  // resolver freed
}

static void HookSymbol_Success_ReturnsZeroAndOrigSet() {
    Reset();
    g_api.inlineHook = &FakeInlineHook;
    g_libs = With({kSqlite});
    void* orig = nullptr;
    assert(SdkHookSymbol("libsqlite3.so", "sqlite3_open_v2", reinterpret_cast<void*>(0x9), &orig) == 0);
    assert(orig == reinterpret_cast<void*>(0xABCD));
    assert(g_resolver_paths.size() == 1);
    assert(g_resolver_paths[0] == "/data/app/~~x/com.miui.weather2/lib/arm64/libsqlite3.so");
    assert(g_resolver_bases[0] == reinterpret_cast<void*>(0x7400000000));
    assert(g_hooks.size() == 1);
    assert(g_hooks[0].target == reinterpret_cast<void*>(0x7400004100));
    assert(g_hooks[0].repl == reinterpret_cast<void*>(0x9));
    assert(g_live_resolvers.empty());
    // Same address again: hook refused.
    assert(SdkHookSymbol("libsqlite3.so", "sqlite3_open_v2", reinterpret_cast<void*>(0x9), &orig) != 0);
    // Null arguments are rejected.
    assert(SdkHookSymbol(nullptr, "x", reinterpret_cast<void*>(0x9), &orig) != 0);
    assert(SdkHookSymbol("libc.so", nullptr, reinterpret_cast<void*>(0x9), &orig) != 0);
    assert(SdkHookSymbol("libc.so", "x", nullptr, &orig) != 0);
}

static void HookSymbol_ApkEmbedded_Success() {
    Reset();
    g_api.inlineHook = &FakeInlineHook;
    g_libs = With({kApkFoo});
    void* orig = nullptr;
    assert(SdkHookSymbol("libfoo.so", "foo_fn", reinterpret_cast<void*>(0x9), &orig) == 0);
    assert(orig == reinterpret_cast<void*>(0xABCD));
    assert(g_resolver_paths.size() == 1);
    assert(g_resolver_paths[0] == "/data/app/x/base.apk!/lib/arm64-v8a/libfoo.so");
    assert(g_resolver_bases[0] == reinterpret_cast<void*>(0x7500000000));
    assert(g_hooks.size() == 1);
    assert(g_hooks[0].target == reinterpret_cast<void*>(0x7500000200));
    assert(g_live_resolvers.empty());
}

static void HookOffset_UsesBasePlusOffset() {
    Reset();
    g_api.inlineHook = &FakeInlineHook;
    void* orig = nullptr;
    assert(SdkHookOffset("libc.so", 0x2345, reinterpret_cast<void*>(0x9), &orig) == 0);
    assert(g_hooks.size() == 1);
    assert(g_hooks[0].target == reinterpret_cast<void*>(0x7200002345));
    assert(orig == reinterpret_cast<void*>(0xABCD));
    assert(SdkHookOffset("libsqlite3.so", 0x10, reinterpret_cast<void*>(0x9), &orig) != 0);
    g_libs = With({kApkFoo});
    assert(SdkHookOffset("libfoo.so", 0x30, reinterpret_cast<void*>(0x9), &orig) == 0);
    assert(g_hooks.size() == 2);
    assert(g_hooks[1].target == reinterpret_cast<void*>(0x7500000030));
    g_hook_fail = true;
    assert(SdkHookOffset("libc.so", 0x10, reinterpret_cast<void*>(0x9), &orig) != 0);
}

static void HookInstallFails_PendingNeverFires_NoCrash() {
    Reset();
    g_fired.clear();
    g_hook_fail = true;
    int arg;
    SdkOnLibLoaded("libsqlite3.so", &Cb, &arg);
    SdkOnLibLoaded("libsqlite3.so", &Cb, &arg);
    assert(g_fired.empty());
    assert(g_hooks.empty());
    assert(SdkPendingCountForTest() == 0);
    g_libs = With({kSqlite});
    SdkScanPending();
    assert(g_fired.empty());
    // Null API (ZN API missing): no crash either.
    SdkResetForTest();
    SdkEnv env;
    env.list_libs = &FakeList;
    SdkSetEnv(env);
    g_libs = kBaseLibs;
    SdkOnLibLoaded("libsqlite3.so", &Cb, &arg);
    void* orig = nullptr;
    assert(SdkHookSymbol("libc.so", "x", reinterpret_cast<void*>(0x9), &orig) != 0);
    assert(g_fired.empty());
}

static void LinkerSymbolTooSmall_NoHook() {
    Reset();
    g_fired.clear();
    g_lookup_size = 8;  // reported, < 16
    int arg;
    SdkOnLibLoaded("libsqlite3.so", &Cb, &arg);
    assert(g_hooks.empty());
    assert(SdkPendingCountForTest() == 0);
    assert(LogCount("not hooking") == 2);
    g_libs = With({kSqlite});
    SdkScanPending();
    assert(g_fired.empty());
    // Exactly at the limit is fine.
    Reset();
    g_lookup_size = kMinHookableSize;
    SdkOnLibLoaded("libsqlite3.so", &Cb, &arg);
    assert(g_hooks.size() == 2);
}

static void LinkerSymbolSizeUnknown_Hooks() {
    Reset();
    g_fired.clear();
    g_lookup_size = 0;  // provider does not report sizes
    int arg;
    SdkOnLibLoaded("libsqlite3.so", &Cb, &arg);
    assert(g_hooks.size() == 2);
    assert(SdkPendingCountForTest() == 1);
    assert(LogCount("unknown; hooking anyway") == 2);
    auto hooked = reinterpret_cast<LoaderDlopen>(HookTarget(reinterpret_cast<void*>(0x7100001000)));
    hooked("libsqlite3.so", 2, nullptr);
    assert(g_fired.size() == 1 && g_fired[0].base == reinterpret_cast<void*>(0x7400000000));
}

static void HookedLoader_NullOrig_ReturnsNullNoCrash() {
    Reset();
    g_fired.clear();
    g_api.inlineHook = &FakeInlineHookNoOrig;
    int arg;
    SdkOnLibLoaded("libsqlite3.so", &Cb, &arg);
    assert(g_hooks.size() == 2);
    auto d = reinterpret_cast<LoaderDlopen>(HookTarget(reinterpret_cast<void*>(0x7100001000)));
    auto e = reinterpret_cast<LoaderDlopenExt>(HookTarget(reinterpret_cast<void*>(0x7100002000)));
    assert(d("libsqlite3.so", 2, nullptr) == nullptr);
    assert(e("libsqlite3.so", 2, nullptr, nullptr) == nullptr);
    assert(d("libsqlite3.so", 2, nullptr) == nullptr);
    assert(LogCount("has no original yet") == 1);  // logged once
    assert(g_fired.empty());
    assert(SdkPendingCountForTest() == 1);
}

int main() {
    alarm(10);  // a deadlock aborts the test instead of hanging the runner
    FindLibBase_MatchesBasenameAndSuffix();
    FindBase_ApkEmbeddedLib_Matches();
    FindBase_BasenameExactNotSubstring();
    LibAlreadyMapped_CallbackFiresImmediately();
    LibLoadedLater_FiresOnceViaPhdr();
    TwoRegistrationsSameLib_BothFireOnce();
    PendingScan_DoesNotHoldLockWhileIterating();
    HookSymbol_LibNotMapped_Fails();
    HookSymbol_SymbolMissing_Fails();
    HookSymbol_Success_ReturnsZeroAndOrigSet();
    HookSymbol_ApkEmbedded_Success();
    HookOffset_UsesBasePlusOffset();
    HookInstallFails_PendingNeverFires_NoCrash();
    LinkerSymbolTooSmall_NoHook();
    LinkerSymbolSizeUnknown_Hooks();
    HookedLoader_NullOrig_ReturnsNullNoCrash();
    std::puts("sdk_impl_test ok");
    return 0;
}
