# Vector HyperOS native module SDK

HyperOS "Rust runtime" apps have no ART, so Xposed does not apply to them. Vector loads native
modules into those apps instead. A module is a normal APK carrying one native library.

## Packaging

- `AndroidManifest.xml`, inside `<application>`:
  `<meta-data android:name="vector.hyos.module" android:value="true" />`
- Library: `lib/arm64-v8a/libvxh_module.so` (exact name). arm64 only in v1.
- Install the APK, enable it in the Vector manager and scope it to the apps it should load into.

## Entry point

Include `vector_hyos_sdk.h` and export one C function with default visibility:

```c
#include <string.h>
#include "vector_hyos_sdk.h"

static int (*orig_open_v2)(const char*, void**, int, const char*);
static const vxh_api* g_api;

static int my_open_v2(const char* path, void** db, int flags, const char* vfs) {
    g_api->log(4, path);
    return orig_open_v2(path, db, flags, vfs);
}

__attribute__((visibility("default")))
int vxh_module_init(const vxh_api* api) {
    if (api->version < VXH_API_VERSION) return 1;
    g_api = api;
    const char* cfg = api->get_config();      /* "" when nothing is configured */
    (void)cfg;
    if (api->hook_symbol("libsqlite3.so", "sqlite3_open_v2", (void*)my_open_v2,
                         (void**)&orig_open_v2) != 0) {
        api->log(6, "hook sqlite3_open_v2 failed");
        return 1;                              /* non-zero = failure, logged by Vector */
    }
    return 0;
}
```

If the library is loaded later by the app, use `on_lib_loaded("libfoo.so", cb, arg)` and hook from
the callback. It fires right away (on the calling thread) when the library is already loaded,
otherwise once, when a `dlopen` on some thread observes the library as loaded (it is then fully
relocated and its constructors have run); the callback runs on that thread. Libraries that were
already unloaded (`dlclose`) are not matched.

Libraries are matched by exact file name, including libraries the app loads straight from its APK
(`.../base.apk!/lib/arm64-v8a/libfoo.so` matches `"libfoo.so"`). `base` is the load bias, so
`base + st_value` / `base + vaddr` from the ELF file is the runtime address.

## API summary

| Member | Meaning |
|---|---|
| `version` | `VXH_API_VERSION` of the loader. Check it. |
| `hook_symbol(lib, sym, repl, &orig)` | Inline hook of `sym` in the loaded `lib` (exact file name or path suffix). 0 = ok. |
| `hook_offset(lib, off, repl, &orig)` | Inline hook at `load_bias(lib) + off` (`off` = ELF virtual address). 0 = ok. |
| `on_lib_loaded(lib, cb, arg)` | `cb(base, arg)` once when `lib` is loaded. May never fire if the load watcher cannot be installed. |
| `log(prio, msg)` | Android log (tag `VectorHyos`); prio 3 debug, 4 info, 5 warn, 6 error. |
| `get_config()` | This module's config string for this app, set in the manager. `""` if none. Opaque to Vector (pick your own format, e.g. JSON); at most 4096 bytes, longer configs are dropped. Valid for the process lifetime. |
| `package_name` | Package of the app. Valid for the process lifetime. |

## Rules and warnings

- `vxh_module_init` runs post-fork on the app's main thread, before any app code. Keep it fast:
  if it crashes, Vector disables the module for that app at the next start; if it has not
  returned within about 10 s (counted from when the libraries were handed to the app, for all
  modules of that app together), Vector treats it as hung, disables it for that app right away and
  kills the app process so it restarts without it. To re-enable a module that was disabled this
  way, toggle it off and on again in the manager (this clears its disabled state for every app).
- Do not create threads in `vxh_module_init` (post-fork state; inherited locks).
- Every hook can fail (library not loaded yet, symbol not exported, address already hooked by
  another module: one hook per address). Always check the return value; never call `orig` when
  the hook failed.
- Hooks stay for the life of the process. There is no unload.
- Callbacks from `on_lib_loaded` run on whatever thread loaded the library; keep them short.
