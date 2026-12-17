// vxh_api implementation (see sdk_impl.h and zygisk/sdk/vector_hyos_sdk.h).
//
// Library lookup uses dl_iterate_phdr (dlpi_name / dlpi_addr), not /proc/self/maps: it sees libs
// loaded straight from an APK ("<apk>!/lib/<abi>/<name>") and, because it takes the linker's lock,
// it never reports a library another thread is still loading (relocations / constructors pending).
// It is never called while our own mutex is held.
//
// on_lib_loaded watcher: when a callback is registered for a lib that is not loaded yet, the
// linker's dynamic-load entry points `__loader_dlopen` and `__loader_android_dlopen_ext` (in
// linker64/linker, found with the ZN symbol resolver) are inline-hooked once. These take the caller
// address as an explicit argument, so the hook passes the app's caller through unchanged and linker
// namespace selection is not affected. An entry point whose REPORTED symbol size is < 16 bytes is
// not hooked (an arm64 inline hook would overwrite the next function); size 0 means unknown and is
// hooked with a warning. After the original returns, pending entries are matched against a fresh
// dl_iterate_phdr snapshot and each fires exactly once, outside the lock. If the watcher cannot be
// installed, registrations for libs that are not loaded are logged and dropped (they never fire).
// If a hooked entry point finds its original pointer still null (ZN made the hook live before
// writing *orig), it logs once and fails that dlopen instead of calling null.
// UNVERIFIED ON DEVICE: symbol availability in the HyperOS linker and ZN inline hooks on it.
#include "sdk_impl.h"

#include <link.h>

#include <atomic>
#include <cerrno>
#include <cinttypes>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <utility>
#include <vector>

#include "zn_entry.h"

namespace vector::hyos {
namespace {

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

int CollectLib(dl_phdr_info* info, size_t, void* data) {
    if (info->dlpi_name && info->dlpi_name[0]) {
        static_cast<std::vector<LoadedLib>*>(data)->push_back(
            {info->dlpi_name, static_cast<uintptr_t>(info->dlpi_addr)});
    }
    return 0;
}

std::vector<LoadedLib> ListLoadedLibs() {
    std::vector<LoadedLib> libs;
    dl_iterate_phdr(&CollectLib, &libs);
    return libs;
}

#if defined(__LP64__)
constexpr const char* kDefaultLoaderLib = "linker64";
#else
constexpr const char* kDefaultLoaderLib = "linker";
#endif

SdkEnv g_env;

std::vector<LoadedLib> Libs() { return g_env.list_libs ? g_env.list_libs() : ListLoadedLibs(); }

bool NameMatches(const std::string& name, const std::string& lib) {
    if (name.empty() || lib.empty()) return false;
    if (lib.find('/') == std::string::npos) {
        size_t s = name.rfind('/');
        return name.compare(s == std::string::npos ? 0 : s + 1, std::string::npos, lib) == 0;
    }
    if (name == lib) return true;
    if (name.size() <= lib.size()) return false;
    if (name.compare(name.size() - lib.size(), lib.size(), lib) != 0) return false;
    return lib[0] == '/' || name[name.size() - lib.size() - 1] == '/';
}

// ---- on_lib_loaded state ----
enum class Watch { kNone, kInstalled, kFailed };

struct Pending {
    std::string lib;
    void (*cb)(void*, void*);
    void* arg;
};

std::mutex g_mu;
Watch g_watch = Watch::kNone;
std::vector<Pending> g_pending;
std::atomic<size_t> g_pending_count{0};

using LoaderDlopenFn = void* (*)(const char*, int, const void*);
using LoaderDlopenExtFn = void* (*)(const char*, int, const void*, const void*);
LoaderDlopenFn g_orig_dlopen = nullptr;
LoaderDlopenExtFn g_orig_dlopen_ext = nullptr;
std::atomic<bool> g_null_orig_logged{false};

void LogNullOrigOnce() {
    if (!g_null_orig_logged.exchange(true))
        Log(kLogError, "on_lib_loaded: hooked dlopen has no original yet; failing that dlopen");
}

void ScanAfterLoad() {
    int saved = errno;
    SdkScanPending();
    errno = saved;
}

void* HookedLoaderDlopen(const char* filename, int flags, const void* caller) {
    LoaderDlopenFn orig = __atomic_load_n(&g_orig_dlopen, __ATOMIC_ACQUIRE);
    if (!orig) {
        LogNullOrigOnce();
        return nullptr;
    }
    void* h = orig(filename, flags, caller);
    ScanAfterLoad();
    return h;
}

void* HookedLoaderDlopenExt(const char* filename, int flags, const void* extinfo,
                            const void* caller) {
    LoaderDlopenExtFn orig = __atomic_load_n(&g_orig_dlopen_ext, __ATOMIC_ACQUIRE);
    if (!orig) {
        LogNullOrigOnce();
        return nullptr;
    }
    void* h = orig(filename, flags, extinfo, caller);
    ScanAfterLoad();
    return h;
}

// Looks up a linker entry point and checks its reported size. Returns null if it must not be hooked.
void* LookupHookable(const ZygiskNextAPI* api, ZnSymbolResolver* r, const char* lib,
                     const char* sym) {
    size_t size = 0;
    void* addr = api->symbolLookup(r, sym, false, &size);
    if (!addr) {
        Logf(kLogWarn, "on_lib_loaded: %s not found in %s", sym, lib);
        return nullptr;
    }
    if (size == 0) {
        Logf(kLogWarn, "on_lib_loaded: size of %s unknown; hooking anyway", sym);
    } else if (size < kMinHookableSize) {
        Logf(kLogError, "on_lib_loaded: %s is only %zu bytes; not hooking", sym, size);
        return nullptr;
    }
    return addr;
}

// Caller holds g_mu. Returns true if at least one entry point was hooked.
bool InstallWatcherLocked() {
    const ZygiskNextAPI* api = g_env.api;
    if (!api || !api->newSymbolResolver || !api->symbolLookup || !api->inlineHook) return false;
    const char* lib = g_env.loader_lib ? g_env.loader_lib : kDefaultLoaderLib;
    ZnSymbolResolver* r = api->newSymbolResolver(lib, nullptr);
    if (!r) {
        Logf(kLogError, "on_lib_loaded: no symbol resolver for %s", lib);
        return false;
    }
    void* d = LookupHookable(api, r, lib, "__loader_dlopen");
    void* e = LookupHookable(api, r, lib, "__loader_android_dlopen_ext");
    if (api->freeSymbolResolver) api->freeSymbolResolver(r);
    bool hd = d && api->inlineHook(d, reinterpret_cast<void*>(&HookedLoaderDlopen),
                                   reinterpret_cast<void**>(&g_orig_dlopen)) == ZN_SUCCESS;
    bool he = e && api->inlineHook(e, reinterpret_cast<void*>(&HookedLoaderDlopenExt),
                                   reinterpret_cast<void**>(&g_orig_dlopen_ext)) == ZN_SUCCESS;
    if (hd != he) Logf(kLogWarn, "on_lib_loaded: partial load watcher (dlopen=%d ext=%d)", hd, he);
    return hd || he;
}

}  // namespace

void SdkSetEnv(const SdkEnv& env) { g_env = env; }

bool FindLibBase(const std::vector<LoadedLib>& libs, const char* lib, uintptr_t* base,
                 std::string* name) {
    if (!lib || !*lib) return false;
    std::string want(lib);
    for (const auto& l : libs) {
        if (!NameMatches(l.name, want)) continue;
        if (base) *base = l.base;
        if (name) *name = l.name;
        return true;
    }
    return false;
}

int SdkHookSymbol(const char* lib, const char* sym, void* repl, void** orig) {
    try {
        const ZygiskNextAPI* api = g_env.api;
        if (!lib || !sym || !repl || !api || !api->newSymbolResolver || !api->symbolLookup ||
            !api->inlineHook)
            return 1;
        uintptr_t base = 0;
        std::string path;
        if (!FindLibBase(Libs(), lib, &base, &path)) {
            Logf(kLogWarn, "hook_symbol: %s is not loaded", lib);
            return 1;
        }
        ZnSymbolResolver* r = api->newSymbolResolver(path.c_str(), reinterpret_cast<void*>(base));
        if (!r) {
            Logf(kLogWarn, "hook_symbol: no symbol resolver for %s", path.c_str());
            return 1;
        }
        size_t size = 0;
        void* addr = api->symbolLookup(r, sym, false, &size);
        if (api->freeSymbolResolver) api->freeSymbolResolver(r);
        if (!addr) {
            Logf(kLogWarn, "hook_symbol: %s not found in %s", sym, lib);
            return 1;
        }
        if (api->inlineHook(addr, repl, orig) != ZN_SUCCESS) {
            Logf(kLogWarn, "hook_symbol: inlineHook refused %s!%s", lib, sym);
            return 1;
        }
        return 0;
    } catch (...) {
        return 1;
    }
}

int SdkHookOffset(const char* lib, uintptr_t off, void* repl, void** orig) {
    try {
        const ZygiskNextAPI* api = g_env.api;
        if (!lib || !repl || !api || !api->inlineHook) return 1;
        uintptr_t base = 0;
        if (!FindLibBase(Libs(), lib, &base, nullptr)) {
            Logf(kLogWarn, "hook_offset: %s is not loaded", lib);
            return 1;
        }
        if (api->inlineHook(reinterpret_cast<void*>(base + off), repl, orig) != ZN_SUCCESS) {
            Logf(kLogWarn, "hook_offset: inlineHook refused %s+0x%" PRIxPTR, lib, off);
            return 1;
        }
        return 0;
    } catch (...) {
        return 1;
    }
}

void SdkOnLibLoaded(const char* lib, void (*cb)(void* base, void* arg), void* arg) {
    try {
        if (!lib || !*lib || !cb) return;
        uintptr_t base = 0;
        if (FindLibBase(Libs(), lib, &base, nullptr)) {  // outside g_mu
            cb(reinterpret_cast<void*>(base), arg);
            return;
        }
        {
            std::lock_guard<std::mutex> lk(g_mu);
            if (g_watch == Watch::kNone) {
                g_watch = InstallWatcherLocked() ? Watch::kInstalled : Watch::kFailed;
                if (g_watch == Watch::kFailed) Log(kLogError, "on_lib_loaded: load watcher unavailable");
            }
            if (g_watch != Watch::kInstalled) {
                Logf(kLogWarn, "on_lib_loaded: callback for %s will not fire", lib);
                return;
            }
            g_pending.push_back({lib, cb, arg});
            g_pending_count.store(g_pending.size());
        }
        SdkScanPending();  // the lib may have been loaded between the first check and registering
    } catch (...) {
        Log(kLogError, "on_lib_loaded: internal error");
    }
}

void SdkLog(int prio, const char* msg) {
    if (msg) Log(prio, msg);
}

void SdkScanPending() {
    if (g_pending_count.load() == 0) return;
    try {
        std::vector<LoadedLib> libs = Libs();  // outside g_mu
        std::vector<std::pair<Pending, uintptr_t>> ready;
        {
            std::lock_guard<std::mutex> lk(g_mu);
            for (size_t i = 0; i < g_pending.size();) {
                uintptr_t base = 0;
                if (FindLibBase(libs, g_pending[i].lib.c_str(), &base, nullptr)) {
                    ready.emplace_back(std::move(g_pending[i]), base);
                    g_pending.erase(g_pending.begin() + static_cast<ptrdiff_t>(i));
                } else {
                    ++i;
                }
            }
            g_pending_count.store(g_pending.size());
        }
        for (auto& [p, base] : ready) p.cb(reinterpret_cast<void*>(base), p.arg);
    } catch (...) {
        Log(kLogError, "on_lib_loaded: scan failed");
    }
}

void SdkResetForTest() {
    std::lock_guard<std::mutex> lk(g_mu);
    g_env = SdkEnv{};
    g_watch = Watch::kNone;
    g_pending.clear();
    g_pending_count.store(0);
    g_orig_dlopen = nullptr;
    g_orig_dlopen_ext = nullptr;
    g_null_orig_logged.store(false);
}

size_t SdkPendingCountForTest() {
    std::lock_guard<std::mutex> lk(g_mu);
    return g_pending.size();
}

}  // namespace vector::hyos
