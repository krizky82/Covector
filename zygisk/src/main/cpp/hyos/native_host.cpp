// Native host (see native_host.h): the libxposed native_init contract over Zygisk Next.
//
// Library listing uses dl_iterate_phdr (never called while our mutex is held). Library loads are
// observed by inline-hooking the linker's `__loader_dlopen` and `__loader_android_dlopen_ext`
// (found with the ZN symbol resolver, once, lazily). These take the caller address explicitly, so the
// hook passes it through unchanged and linker namespace selection is unaffected. An entry point whose
// REPORTED symbol size is < 16 bytes is not hooked (an arm64 inline hook would overwrite the next
// function); size 0 means unknown and is hooked with a warning. After the original returns a
// non-null handle, every registered callback gets (name, handle), outside our lock, so a callback may
// call HostHook / HostAddCallback. If the watcher cannot be installed, callbacks still get the
// replay of already-loaded libraries but never later loads (logged). If a hooked entry point finds
// its original pointer still null (ZN made the hook live before writing *orig), it logs once and
// fails that dlopen instead of calling null.
// UNVERIFIED ON DEVICE: symbol availability in the HyperOS linker and ZN inline hooks on it.
#include "native_host.h"

#include <dlfcn.h>
#include <link.h>

#include <atomic>
#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <algorithm>
#include <memory>
#include <mutex>
#include <unordered_set>
#include <vector>

#include "zn_entry.h"

namespace vector::hyos {

void* HostDefaultNoload(const char* name) { return dlopen(name, RTLD_NOLOAD); }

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

HostEnv g_env;
std::mutex g_mu;

const ZygiskNextAPI* EnvApi() {
    std::lock_guard<std::mutex> lk(g_mu);
    return g_env.api;
}

std::vector<LoadedLib> Libs() {
    LibLister f;
    {
        std::lock_guard<std::mutex> lk(g_mu);
        f = g_env.list_libs;
    }
    return f ? f() : ListLoadedLibs();
}

enum class Watch { kIdle, kInstalling, kInstalled, kFailed };

Watch g_watch = Watch::kIdle;
// `delivered` is the exact set of handles this callback has already received (updated under g_mu
// when deciding to deliver), so replay and live notification never deliver the same handle twice.
struct CbEntry {
    NativeOnModuleLoaded cb;
    std::unordered_set<void*> delivered;
};

bool MarkDelivered(CbEntry& e, void* h) {  // caller holds g_mu
    return e.delivered.insert(h).second;
}

void SafeCall(NativeOnModuleLoaded cb, const char* name, void* h) {
    try {
        cb(name, h);
    } catch (...) {
        Log(kLogError, "native host: a module callback threw");
    }
}
std::vector<std::shared_ptr<CbEntry>> g_callbacks;
// True once a callback is registered: lets the dlopen hooks skip the mutex and the vector copy
// (every dlopen in the process passes through them) while nobody listens.
std::atomic<bool> g_has_callbacks{false};
// Module libs registered through HostAddCallback(cb, self_name, self_handle), for later replays.
std::vector<LoadedLib> g_module_names;
std::vector<void*> g_module_handles;

using LoaderDlopenFn = void* (*)(const char*, int, const void*);
using LoaderDlopenExtFn = void* (*)(const char*, int, const void*, const void*);
LoaderDlopenFn g_orig_dlopen = nullptr;
LoaderDlopenExtFn g_orig_dlopen_ext = nullptr;
std::atomic<bool> g_null_orig_logged{false};

void LogNullOrigOnce() {
    if (!g_null_orig_logged.exchange(true))
        Log(kLogError, "native host: hooked dlopen has no original yet; failing that dlopen");
}

void* HookedLoaderDlopen(const char* filename, int flags, const void* caller) {
    LoaderDlopenFn orig = __atomic_load_n(&g_orig_dlopen, __ATOMIC_ACQUIRE);
    if (!orig) {
        LogNullOrigOnce();
        return nullptr;
    }
    void* h = orig(filename, flags, caller);
    if (h && filename && !(flags & RTLD_NOLOAD)) {
        int saved = errno;
        HostNotifyLoaded(filename, h);
        errno = saved;
    }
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
    if (h && filename && !(flags & RTLD_NOLOAD)) {
        int saved = errno;
        HostNotifyLoaded(filename, h);
        errno = saved;
    }
    return h;
}

// Looks up a linker entry point and checks its reported size. Returns null if it must not be hooked.
void* LookupHookable(const ZygiskNextAPI* api, ZnSymbolResolver* r, const char* lib,
                     const char* sym) {
    size_t size = 0;
    void* addr = api->symbolLookup(r, sym, false, &size);
    if (!addr) {
        Logf(kLogWarn, "native host: %s not found in %s", sym, lib);
        return nullptr;
    }
    if (size == 0) {
        Logf(kLogWarn, "native host: size of %s unknown; hooking anyway", sym);
    } else if (size < kMinHookableSize) {
        Logf(kLogError, "native host: %s is only %zu bytes; not hooking", sym, size);
        return nullptr;
    }
    return addr;
}

// Runs WITHOUT g_mu held (ZN calls may be slow / re-enter). Returns true if at least one entry point was hooked.
bool InstallWatcher(const HostEnv& env) {
    const ZygiskNextAPI* api = env.api;
    if (!api || !api->newSymbolResolver || !api->symbolLookup || !api->inlineHook) return false;
    const char* lib = env.loader_lib ? env.loader_lib : kDefaultLoaderLib;
    ZnSymbolResolver* r = api->newSymbolResolver(lib, nullptr);
    if (!r) {
        Logf(kLogError, "native host: no symbol resolver for %s", lib);
        return false;
    }
    void* d = LookupHookable(api, r, lib, "__loader_dlopen");
    void* e = LookupHookable(api, r, lib, "__loader_android_dlopen_ext");
    if (api->freeSymbolResolver) api->freeSymbolResolver(r);
    bool hd = d && api->inlineHook(d, reinterpret_cast<void*>(&HookedLoaderDlopen),
                                   reinterpret_cast<void**>(&g_orig_dlopen)) == ZN_SUCCESS;
    bool he = e && api->inlineHook(e, reinterpret_cast<void*>(&HookedLoaderDlopenExt),
                                   reinterpret_cast<void**>(&g_orig_dlopen_ext)) == ZN_SUCCESS;
    if (hd != he) Logf(kLogWarn, "native host: partial load watcher (dlopen=%d ext=%d)", hd, he);
    return hd || he;
}

}  // namespace

void HostSetEnv(const HostEnv& env) {
    std::lock_guard<std::mutex> lk(g_mu);
    g_env = env;
}

int HostHook(void* func, void* replace, void** backup) {
    try {
        const ZygiskNextAPI* api = EnvApi();
        if (!func || !replace || !api || !api->inlineHook) return -1;
        if (api->inlineHook(func, replace, backup) != ZN_SUCCESS) {
            Logf(kLogWarn, "native host: inlineHook refused %p", func);
            return -1;
        }
        return 0;
    } catch (...) {
        return -1;
    }
}

int HostUnhook(void* func) {
    try {
        const ZygiskNextAPI* api = EnvApi();
        if (!func || !api || !api->inlineUnhook) return -1;
        return api->inlineUnhook(func) == ZN_SUCCESS ? 0 : -1;
    } catch (...) {
        return -1;
    }
}

const NativeAPIEntries* HostEntries() {
    static const NativeAPIEntries entries{2, &HostHook, &HostUnhook};
    return &entries;
}

void HostInstallLoaderHooks() {
    try {
        HostEnv env;
        {
            std::lock_guard<std::mutex> lk(g_mu);
            if (g_watch != Watch::kIdle) return;  // installing elsewhere, done, or failed: proceed
            g_watch = Watch::kInstalling;
            env = g_env;
        }
        bool ok = false;
        try {
            ok = InstallWatcher(env);  // outside g_mu
        } catch (...) {
        }
        {
            std::lock_guard<std::mutex> lk(g_mu);
            g_watch = ok ? Watch::kInstalled : Watch::kFailed;
        }
        if (!ok)
            Log(kLogError, "native host: load watcher unavailable; later library loads are not reported");
    } catch (...) {
        Log(kLogError, "native host: installing load watcher failed");
    }
}

void HostNotifyLoaded(const char* name, void* handle) {
    if (!name || !g_has_callbacks.load(std::memory_order_acquire)) return;
    try {
        std::vector<std::shared_ptr<CbEntry>> cbs;
        {
            std::lock_guard<std::mutex> lk(g_mu);
            for (auto& e : g_callbacks)
                if (MarkDelivered(*e, handle)) cbs.push_back(e);
        }
        for (auto& e : cbs) SafeCall(e->cb, name, handle);  // outside g_mu
    } catch (...) {
        Log(kLogError, "native host: notify failed");
    }
}

void HostAddCallback(NativeOnModuleLoaded cb, const char* self_name, void* self_handle) {
    if (!cb) return;
    try {
        auto entry = std::make_shared<CbEntry>();
        entry->cb = cb;
        void* (*noload)(const char*) = nullptr;
        std::vector<LoadedLib> modlibs;
        std::vector<void*> modhandles;
        bool deliver_self = false;
        {
            std::lock_guard<std::mutex> lk(g_mu);
            // Earlier modules' libs first (snapshot before adding our own).
            modlibs = g_module_names;
            modhandles = g_module_handles;
            if (self_name && self_handle) {
                g_module_names.push_back({self_name, 0});
                g_module_handles.push_back(self_handle);
                deliver_self = MarkDelivered(*entry, self_handle);
            }
            g_callbacks.push_back(entry);
            g_has_callbacks.store(true, std::memory_order_release);
            noload = g_env.noload_fn;
        }
        if (deliver_self) SafeCall(cb, self_name, self_handle);  // outside g_mu
        HostInstallLoaderHooks();
        auto deliver = [&](const char* name, void* h) {
            {
                std::lock_guard<std::mutex> lk(g_mu);
                if (!MarkDelivered(*entry, h)) return;  // already delivered (live or earlier)
            }
            SafeCall(cb, name, h);
        };
        for (size_t i = 0; i < modlibs.size(); ++i)
            deliver(modlibs[i].name.c_str(), modhandles[i]);
        if (!noload) return;
        for (const auto& l : Libs()) {  // outside g_mu
            void* h = noload(l.name.c_str());
            if (h) deliver(l.name.c_str(), h);
        }
    } catch (...) {
        Log(kLogError, "native host: add callback failed");
    }
}

void HostResetForTest() {
    std::lock_guard<std::mutex> lk(g_mu);
    g_env = HostEnv{};
    g_watch = Watch::kIdle;
    g_callbacks.clear();
    g_has_callbacks.store(false);
    g_module_names.clear();
    g_module_handles.clear();
    g_orig_dlopen = nullptr;
    g_orig_dlopen_ext = nullptr;
    g_null_orig_logged.store(false);
}

}  // namespace vector::hyos
