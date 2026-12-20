/* Sample libxposed-style native module (native_init contract, NativeAPIEntries version 2).
 * Hooks the Rust `on_log_message` export of libweather_app.so in the app the module is scoped to. */
#include <stdatomic.h>
#include <android/log.h>
#include <dlfcn.h>
#include <stddef.h>
#include <stdint.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#define TAG "HyosRustHook"
#define LIB_SUFFIX "libweather_app.so"
#define SYM "on_log_message"
/* Version-specific offset in this device's libweather_app.so; only a proof of concept. */
#define SYM_OFFSET 0x382734UL

/* Mirror of native/include/core/native_api.h. */
typedef int (*HookFunType)(void* func, void* replace, void** backup);
typedef int (*UnhookFunType)(void* func);
typedef void (*NativeOnModuleLoaded)(const char* name, void* handle);
typedef struct {
    uint32_t version;
    HookFunType hookFunc;
    UnhookFunType unhookFunc;
} NativeAPIEntries;

/* Signature from the app's exported symbol: void(int, const char*, const char*). */
typedef void (*LogMessageFn)(int, const char*, const char*);

static HookFunType g_hook;
static atomic_int g_hooked;
static _Atomic(LogMessageFn) g_orig;
static atomic_int g_failed; /* a failed hook is final: stop retrying */

static void repl(int level, const char* a, const char* b) {
    __android_log_print(ANDROID_LOG_INFO, TAG, SYM "(level=%d, %s | %s)", level,
                        a ? a : "(null)", b ? b : "(null)");
    /* Published only after the hook call returns, so repl never calls a half-written pointer. */
    LogMessageFn orig = atomic_load(&g_orig);
    if (orig) orig(level, a, b);
}

static int ends_with(const char* s, const char* suffix) {
    size_t n = strlen(s), m = strlen(suffix);
    return n >= m && strcmp(s + n - m, suffix) == 0;
}

/* The app loads its Rust library in another linker namespace, so dlsym(handle, ...) from this
 * module cannot see it. Find the mapping base by name instead and hook by static offset. */
static uintptr_t lib_base(const char* needle) {
    FILE* f = fopen("/proc/self/maps", "r");
    if (!f) return 0;
    char line[512];
    uintptr_t base = 0;
    while (fgets(line, sizeof(line), f)) {
        unsigned long start, offset;
        if (sscanf(line, "%lx-%*lx %*4s %lx", &start, &offset) != 2 || offset != 0) continue;
        if (strstr(line, needle)) { base = (uintptr_t)start; break; }
    }
    fclose(f);
    return base;
}

static int install_hook(void* target) {
    if (!target || !g_hook) return 0;
    if (atomic_exchange(&g_hooked, 1)) return 0;
    void* backup = NULL;
    if (g_hook(target, (void*)repl, &backup) != 0) {
        atomic_store(&g_failed, 1);
        __android_log_print(ANDROID_LOG_ERROR, TAG, "hook %s failed", SYM);
        return 0;
    }
    atomic_store(&g_orig, (LogMessageFn)backup);
    __android_log_print(ANDROID_LOG_INFO, TAG, "hooked %s at %p", SYM, target);
    return 1;
}

static void on_library_loaded(const char* name, void* handle) {
    if (name && handle) __android_log_print(ANDROID_LOG_INFO, TAG, "loaded %s", name);
    if (!name || !handle || atomic_load(&g_hooked) || atomic_load(&g_failed) || !ends_with(name, LIB_SUFFIX)) return;
    void* target = dlsym(handle, SYM);
    if (!target) {
        __android_log_print(ANDROID_LOG_WARN, TAG, "%s not found in %s", SYM, name);
        return;
    }
    install_hook(target);
}

/* native_init runs before the app maps its own Rust library; wait for it in the background. */
static void* hook_when_mapped(void* unused) {
    (void)unused;
    for (int i = 0; i < 100 && !atomic_load(&g_hooked) && !atomic_load(&g_failed); ++i) {
        uintptr_t base = lib_base("libweather_app.so");
        if (base) install_hook((void*)(base + SYM_OFFSET));
        usleep(100000);
    }
    return NULL;
}

__attribute__((visibility("default")))
NativeOnModuleLoaded native_init(const NativeAPIEntries* entries) {
    if (!entries || entries->version < 2 || !entries->hookFunc) return NULL;
    g_hook = entries->hookFunc;
    __android_log_print(ANDROID_LOG_INFO, TAG, "native_init version=%u", entries->version);

    /* Already-loaded libraries are the common case for the app's own Rust/AOT libs, and the
     * replay callback misses other linker namespaces. Hook by mapped base as a fallback. */
    uintptr_t base = lib_base("libweather_app.so");
    if (base) {
        install_hook((void*)(base + SYM_OFFSET));
    } else {
        pthread_t thread;
        if (pthread_create(&thread, NULL, hook_when_mapped, NULL) == 0) pthread_detach(thread);
    }
    return on_library_loaded;
}
