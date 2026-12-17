/* Vector HyperOS sample: logs the database path of every sqlite3_open_v2 call. */
#include <stdio.h>
#include <stddef.h>
#include "../../zygisk/sdk/vector_hyos_sdk.h"

struct sqlite3; /* opaque; sqlite3.h is intentionally not included */

#define LIB "libsqlite3.so"
#define SYM "sqlite3_open_v2"

static const vxh_api* g_api;
static int (*g_orig)(const char*, struct sqlite3**, int, const char*);

static int repl(const char* filename, struct sqlite3** ppDb, int flags, const char* zVfs) {
    char buf[512];
    snprintf(buf, sizeof buf, "%s: open_v2(%s) pkg=%s", SYM, filename ? filename : "(null)",
             g_api->package_name ? g_api->package_name : "?");
    g_api->log(4, buf);
    if (!g_orig) return 1; /* SQLITE_ERROR, never crash */
    return g_orig(filename, ppDb, flags, zVfs);
}

static void on_loaded(void* base, void* arg) {
    char buf[160];
    (void)arg;
    int rc = g_api->hook_symbol(LIB, SYM, (void*)repl, (void**)&g_orig);
    snprintf(buf, sizeof buf, "hook %s base=%p rc=%d", SYM, base, rc);
    g_api->log(rc == 0 ? 4 : 6, buf);
    if (rc != 0) g_orig = NULL; /* never call orig after a failed hook */
}

__attribute__((visibility("default")))
int vxh_module_init(const vxh_api* api) {
    if (!api || api->version < VXH_API_VERSION) return 1;
    g_api = api;
    api->log(4, "sqlite-logger init");
    api->on_lib_loaded(LIB, on_loaded, NULL);
    return 0;
}
