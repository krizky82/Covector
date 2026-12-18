/* Sample libxposed-style native module (native_init contract, NativeAPIEntries version 2).
 * Logs every sqlite3_open_v2 call made by the app the module is scoped to. */
#include <android/log.h>
#include <dlfcn.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#define TAG "HyosLogger"
#define LIB_SUFFIX "libsqlite3.so"
#define SYM "sqlite3_open_v2"

/* Mirror of native/include/core/native_api.h. */
typedef int (*HookFunType)(void* func, void* replace, void** backup);
typedef int (*UnhookFunType)(void* func);
typedef void (*NativeOnModuleLoaded)(const char* name, void* handle);
typedef struct {
    uint32_t version;
    HookFunType hookFunc;
    UnhookFunType unhookFunc;
} NativeAPIEntries;

struct sqlite3; /* opaque */

static HookFunType g_hook;
static int g_hooked;
static int (*g_orig)(const char*, struct sqlite3**, int, const char*);

static int repl(const char* filename, struct sqlite3** ppDb, int flags, const char* zVfs) {
    __android_log_print(ANDROID_LOG_INFO, TAG, SYM "(%s)", filename ? filename : "(null)");
    /* g_orig is written by the hook call itself, so it cannot be set before repl may run; if repl
     * fires in that window (or the hook failed) g_orig is NULL: fail the call, never crash. */
    if (!g_orig) return 1; /* SQLITE_ERROR; never crash the app */
    return g_orig(filename, ppDb, flags, zVfs);
}

static int ends_with(const char* s, const char* suffix) {
    size_t n = strlen(s), m = strlen(suffix);
    return n >= m && strcmp(s + n - m, suffix) == 0;
}

static void on_library_loaded(const char* name, void* handle) {
    if (!name || !handle || g_hooked || !ends_with(name, LIB_SUFFIX)) return;
    void* target = dlsym(handle, SYM);
    if (!target) {
        __android_log_print(ANDROID_LOG_WARN, TAG, "%s not found in %s", SYM, name);
        return;
    }
    g_hooked = 1;
    if (g_hook(target, (void*)repl, (void**)&g_orig) != 0) {
        g_orig = NULL; /* never call orig after a failed hook */
        __android_log_print(ANDROID_LOG_ERROR, TAG, "hook %s failed", SYM);
        return;
    }
    __android_log_print(ANDROID_LOG_INFO, TAG, "hooked %s in %s", SYM, name);
}

__attribute__((visibility("default")))
NativeOnModuleLoaded native_init(const NativeAPIEntries* entries) {
    if (!entries || entries->version < 2 || !entries->hookFunc) return NULL;
    g_hook = entries->hookFunc;
    __android_log_print(ANDROID_LOG_INFO, TAG, "native_init version=%u", entries->version);
    return on_library_loaded;
}
