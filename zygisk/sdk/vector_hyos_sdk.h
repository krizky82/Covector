/* Vector HyperOS native module SDK (C ABI). See README.md next to this file. */
#ifndef VECTOR_HYOS_SDK_H
#define VECTOR_HYOS_SDK_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define VXH_API_VERSION 1

typedef struct vxh_api {
    /* Must be checked by the module: >= the version it was built against. */
    int version;
    /* Inline-hooks exported/internal symbol `sym` of the already loaded library `lib` (exact file
     * name, e.g. "libsqlite3.so", also for libs loaded straight from an APK; or a path suffix).
     * Returns 0 on success, non-zero on failure (lib not loaded, symbol missing, address already
     * hooked). *orig receives the trampoline. */
    int (*hook_symbol)(const char* lib, const char* sym, void* repl, void** orig);
    /* Inline-hooks load_bias(lib) + off (off = ELF virtual address). Same return convention. */
    int (*hook_offset)(const char* lib, uintptr_t off, void* repl, void** orig);
    /* Calls cb(base, arg) once when `lib` is loaded (base = load bias): immediately (on the calling
     * thread) if it is already loaded, otherwise once a dlopen on some thread observes the library as
     * loaded (fully relocated, constructors run), on that thread. Each registration fires at most
     * once. Libraries already unloaded (dlclose) are not matched. It may never fire if the load
     * watcher cannot be installed. */
    void (*on_lib_loaded)(const char* lib, void (*cb)(void* base, void* arg), void* arg);
    /* Android log priority (3 = DEBUG, 4 = INFO, 5 = WARN, 6 = ERROR). */
    void (*log)(int prio, const char* msg);
    /* This module's config string for this app ("" when none). Valid for the process lifetime. */
    const char* (*get_config)(void);
    /* Package of the current app. Valid for the process lifetime. */
    const char* package_name;
} vxh_api;

/* Exported by the module (default visibility). Return 0 on success; non-zero is logged as a
 * failure. Runs post-fork on the app's main thread before any app code: keep it short. */
int vxh_module_init(const vxh_api* api);

#ifdef __cplusplus
}
#endif

#endif /* VECTOR_HYOS_SDK_H */
