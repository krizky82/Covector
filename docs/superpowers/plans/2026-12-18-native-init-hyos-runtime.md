# HyperOS native_init Runtime Rework Implementation Plan

> **Implementation note (2026-12-18):** the shipped code supersedes two details below — the companion
> is now Rust (`zygisk/src/main/rust`, replacing `hyos/companion.cpp`), and the wire magic is `VXH2`
> (`kMagic = 0x32485856`), not `VXH1`. An on-disk scope snapshot and `kAck` were also added. Read the
> source for the current contract; this plan is the design history.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the HyperOS runtime (hyos_spawner apps, no ART, via Zygisk Next API) load the `native_init` libraries of ordinary Xposed modules scoped to the app, with the libxposed `native_init(NativeAPIEntries*)` contract, replacing the custom `vxh_*` module type from commit a2f30fb.

**Architecture:** Keep the ZN entry, companion, wire protocol, daemon socket and safety machinery. The daemon now selects enabled+scoped *Xposed* modules whose APK lists `native_init` libs and serves each lib as an fd. The in-app loader dlopens each lib by fd under `/vxh/<module>/<libname>`, calls `native_init` with hook/unhook backed by ZN `inlineHook/inlineUnhook`, and feeds the returned `NativeOnModuleLoaded` callback with the lib itself, every already-loaded library, and every later dlopen.

**Tech Stack:** C++20 (zygisk module, host tests with Termux clang), Kotlin (daemon/manager, host tests with kotlinc), ZN API header `zygisk_next_api.h`, `native/include/core/native_api.h`.

**Spec:** this plan's goal + the approved design in the conversation of 2026-12-18; prior context `docs/superpowers/specs/2026-12-17-dual-runtime-framework-design.md` (superseded where it defines `vxh_*`, `vector.hyos.module`, `modules.runtime`).

## Global Constraints

- Contract = `native/include/core/native_api.h`: `NativeAPIEntries{uint32_t version; HookFunType hookFunc(void*func,void*replace,void**backup)->int; UnhookFunType unhookFunc(void*)->int}`, `version = 2`; export `native_init` returns `NativeOnModuleLoaded(const char* name, void* handle)`; 0 = success for hookFunc/unhookFunc.
- Module declaration: `META-INF/xposed/native_init.list` (modern) or `assets/native_init` (legacy); one lib basename per line, `#` comments and blanks ignored (same as FileSystem.kt readList). arm64 only (`Build.SUPPORTED_64_BIT_ABIS`, fall back to 32-bit).
- Wire format unchanged (magic 'VXH1', limits kMaxModules=16, kMaxStr=4096, kMaxMsg=262144). One ModuleEntry per (module, lib): `id = "<modulePkg>:<libBasename>"` (no `/`), `lib_name = <libBasename>`, `config = ""`.
- dlopen name given to the linker: `/vxh/<modulePkg>/<libBasename>` (ends with the basename; unique per module).
- Identity/safety rules from a2f30fb stay: identity only from SO_PEERCRED, peer uid 0 at daemon, package owned by uid, caps, timeouts, markers, hung-init recovery.
- No decompiling/copying Zygisk Next or LSPosed builds. Never `adb`; device access via `rish -c`; temp files in `/data/local/tmp/test`. Commit only when the user asks; never push.
- Android code cannot be compiled on this device; verification = host suites: `bash zygisk/src/test/run.sh`, `bash daemon/src/test-host/run.sh`.

## Review Focus

- Module lib already loaded before us (e.g. `libhyper_os_flutter.so`): callback must still see it (Task 3 test).
- `native_init` missing/returns null/crashes-by-returning-error: other modules must still load, one kDone per entry still sent (Task 4).
- Two modules shipping the same lib basename (e.g. `libandroidx.graphics.path.so`): both load, distinct names (Task 2/4).
- Module listing a lib not present for this ABI or path-traversal names (`../x.so`, `/abs`): skipped (Task 2).
- Callback invoked re-entrantly from inside a dlopen hook / module calls hookFunc inside callback: no deadlock (Task 3).

---

### Task 1: Revert the custom module-type plumbing

**Files:**
- Modify (restore to upstream 7afa2b8 content): `daemon/src/main/kotlin/org/matrix/vector/daemon/data/{Database.kt,ModuleDatabase.kt,ConfigCache.kt}`, `manager/src/main/kotlin/org/matrix/vector/manager/data/model/{InstalledModule.kt,ModuleDetectionCache.kt}`, `manager/src/main/kotlin/.../ui/screens/modules/{ModulesScreen.kt,ModulesViewModel.kt}`, `manager/src/main/res/values/strings.xml`, `manager-ui/src/main/kotlin/org/matrix/vector/ui/module/ModuleDetection.kt`
- Delete: `daemon/.../data/ModuleRuntime.kt`, `daemon/src/test-host/ModuleRuntimeTest.kt`, `manager-ui/.../ModuleRuntime.kt`, `manager-ui/src/test-host/` (whole dir), `HyosDisabledMarkers` stays.
- Keep `HyosDisabledMarkers.kt` + its test; drop any call into the removed enableModule runtime/marker-clearing logic only if it no longer compiles (re-enable of a module should still clear markers: keep that single call in `ModuleDatabase.enableModule`).

**Interfaces:**
- Produces: DB schema back to v5 with no `runtime` column; `ModuleDatabase.enableModule` unchanged except the marker-clear call.

- [ ] **Step 1:** `git diff 7afa2b8 a2f30fb -- <each Modify path>` to see what a2f30fb added; restore each with `git checkout 7afa2b8 -- <path>`, then re-add only the `HyosDisabledMarkers.clear(...)` call on enable in `ModuleDatabase.enableModule` (and `setModuleScope` path if present in the old diff).
- [ ] **Step 2:** Delete the files listed; update `daemon/src/test-host/run.sh` to drop `ModuleRuntimeTest.kt`; remove manager-ui test-host dir.
- [ ] **Step 3:** `grep -rn "runtime\b.*RUNTIME_HYOS\|ModuleRuntime\|modules_runtime_hyperos" daemon manager manager-ui` returns nothing.
- [ ] **Step 4:** `bash daemon/src/test-host/run.sh` → 0 failures (HyosSelection tests will fail until Task 2; mark Task 1 verified with the remaining test files only by temporarily excluding `HyosSelectionTest.kt`, restored in Task 2).
- [ ] **Step 5:** Commit locally only if the user has asked; otherwise leave staged for the final commit.

---

### Task 2: Daemon selects Xposed modules by their `native_init` libs

**Files:**
- Modify: `daemon/.../data/HyosSelection.kt`, `daemon/.../data/HyosModules.kt`, `daemon/.../env/HyosSocketServer.kt`
- Test: `daemon/src/test-host/HyosSelectionTest.kt` (rewrite)

**Interfaces:**
- Produces (HyosSelection, pure):
  - `data class HyosScopeRow(modulePkg: String, apkPath: String?, enabled: Boolean, appPkg: String, userId: Int)` (no `runtime`).
  - `data class HyosModule(id: String, modulePkg: String, apkPath: String, libEntry: String, libName: String, config: String)`; `id = "$modulePkg:$libName"`.
  - `fun select(rows, pkg, userId): List<HyosScopeRow>` — enabled, scope matches pkg+user, not `lspd`, distinct module, sorted, **not truncated** (truncation moves to the lib level).
  - `fun parseNativeList(text: String): List<String>` — trims, drops blanks/`#` lines, drops names containing `/`, `\`, `..` or not ending `.so`, distinct.
  - `fun libEntryFor(abis: List<String>, libName: String, hasEntry: (String)->Boolean): String?` — `lib/<abi>/<libName>` first existing.
  - `fun cap(mods: List<HyosModule>): List<HyosModule>` — first `HyosProtocol.MAX_MODULES`, order preserved.
  - `fun toEntries(mods): List<HyosProtocol.ModuleEntry>` — `ModuleEntry(id, libName, config)`.
- HyosModules: `scopedFor(pkg, userId)` reads `native_init.list` (then `assets/native_init`) from each module APK via ZipFile, resolves entries per ABI, returns capped list; `openLibrary(module)` unchanged (memfd).
- SQL: drop `AND m.runtime = ?` and the runtime column.

- [ ] **Step 1: Write failing tests** in `HyosSelectionTest.kt`: `parseNativeList("# c\nlibA.so\n\n../evil.so\n/abs.so\nlibA.so\nnote.txt\n") == ["libA.so"]`; `select` keeps only enabled rows for the exact pkg/user, excludes `lspd`, sorts by module pkg; two modules both listing `libandroidx.graphics.path.so` yield two modules with ids `"a:libandroidx.graphics.path.so"` and `"b:libandroidx.graphics.path.so"`; `libEntryFor(["arm64-v8a"], "libX.so") { it == "lib/arm64-v8a/libX.so" } == "lib/arm64-v8a/libX.so"` and null when absent; `cap` of 20 returns 16 in order; ids contain no `/`.
- [ ] **Step 2:** `bash daemon/src/test-host/run.sh` → FAIL (undefined functions).
- [ ] **Step 3:** Implement as per Interfaces; `HyosModules.scopedFor` composes select → read list → libEntryFor → cap. `HyosSocketServer` serves `modulesToServe` unchanged in flow but uses `toEntries`.
- [ ] **Step 4:** Re-add `HyosSelectionTest.kt` to run.sh if excluded in Task 1; run → 0 failures.
- [ ] **Step 5:** Commit if asked.

---

### Task 3: Native host — `NativeAPIEntries` over ZN + library-load dispatch

Replaces `sdk_impl.{h,cpp}`/`vector_hyos_sdk.h`.

**Files:**
- Create: `zygisk/src/main/cpp/hyos/native_host.{h,cpp}` (git mv from sdk_impl.* and rewrite; keep `FindLibBase`-style helpers only if still used, linker-hook + size/null-orig guards, `LibLister`/`LoadedLib`/`SdkEnv`-style env injection renamed `HostEnv`)
- Modify: `zygisk/src/main/cpp/CMakeLists.txt`, `zygisk/src/test/{CMakeLists.txt,run.sh,sdk_impl_test.srcs}` → `native_host_test.*`
- Delete: `zygisk/sdk/vector_hyos_sdk.h`, `zygisk/src/test/sdk_impl_test.cpp`
- Test: `zygisk/src/test/native_host_test.cpp`

**Interfaces:**
- Consumes: `ZygiskNextAPI` (`inlineHook`, `inlineUnhook`, `newSymbolResolver`, `symbolLookup`); `native/include/core/native_api.h` (include by relative path; only the `NativeAPIEntries`, `NativeOnModuleLoaded` types are used).
- Produces:
  - `const NativeAPIEntries* HostEntries()` — static, `version = 2`, `hookFunc = &HostHook`, `unhookFunc = &HostUnhook`.
  - `int HostHook(void* func, void* replace, void** backup)` → 0 on success else -1 (null func/replace, inlineHook failure).
  - `int HostUnhook(void* func)`.
  - `void HostAddCallback(NativeOnModuleLoaded cb)` — appends; **replays** every currently loaded lib (via `HostEnv.list_libs`) to `cb(name, handle)` synchronously after registering, handle obtained via `dlopen(name, RTLD_NOLOAD)` through injectable `HostEnv.noload_fn` (skip when null).
  - `void HostNotifyLoaded(const char* name, void* handle)` — calls every callback; callbacks list copied under lock, invoked outside it.
  - `void HostInstallLoaderHooks()` — lazy hook of `__loader_dlopen` / `__loader_android_dlopen_ext` in linker; after the original returns a non-null handle calls `HostNotifyLoaded(name, handle)`.
  - `HostEnv{ const ZygiskNextAPI* api; LibLister list_libs; void* (*noload_fn)(const char*); const char* loader_lib; }`, `HostSetEnv(const HostEnv&)`, `HostResetForTest()`.

- [ ] **Step 1: Failing tests** (fake api with recording `inlineHook`, fake lister): `HostHook` returns 0 and sets `*backup` from the fake; returns -1 when fake fails or `replace==nullptr`; `HostEntries()->version == 2`; `HostAddCallback` replays two pre-listed libs (`/system_ext/lib64/libhyper_os_flutter.so`, `libc.so`) in list order then receives later `HostNotifyLoaded("libz.so", h)`; callback registered *during* a callback does not deadlock (callback calls `HostAddCallback`); a throwing-free null callback is ignored; linker hook guard: size 8 reported → install refused with error log, size 0 → proceeds.
- [ ] **Step 2:** `bash zygisk/src/test/run.sh` → FAIL.
- [ ] **Step 3:** Implement per Interfaces, reusing sdk_impl's linker-hook code and guards.
- [ ] **Step 4:** run → all pass.
- [ ] **Step 5:** Commit if asked.

---

### Task 4: Loader uses `native_init`

**Files:**
- Modify: `zygisk/src/main/cpp/hyos/loader.{h,cpp}`, `zygisk/src/test/loader_test.cpp`, `loader_test.srcs`
- Possibly modify: `companion.cpp` only if it rejects `:` in module ids (it must accept `[A-Za-z0-9._:-]`, reject `/`, empty, `..`; add test in `companion_test.cpp` for `"com.a.b:libfoo.so"` accepted, `"a/b"` rejected).

**Interfaces:**
- Consumes: Task 3 (`HostEntries`, `HostAddCallback`, `HostInstallLoaderHooks`, `HostSetEnv`).
- Produces: `OnAppSpecialized` flow: for each ModuleEntry with fd: `dlopen_ext(fd, "/vxh/<modulePkgFromId>/<lib_name>")` where modulePkg = id up to last `:`; `dlsym("native_init")`; absent → log, no callback; call `native_init(HostEntries())`; non-null result → `HostAddCallback(result)` (replays libs) then `result(libname_path, handle)` is NOT called separately (replay covers the lib itself if listed; the lib is in the lister because it is loaded). Always send exactly one kDone per entry after processing; first call `HostInstallLoaderHooks()` once before loading any module.
- Injectable `dlsym_fn`/`dlopen_fn` seams already in loader.cpp stay.

- [ ] **Step 1: Failing tests:** fake dlopen/dlsym; (a) entry whose lib exports `native_init` returning a recording callback → `native_init` called once with `version==2` entries, callback registered, one kDone for that id; (b) lib without `native_init` → kDone still sent, no callback; (c) `native_init` returns nullptr → kDone sent, no callback; (d) two entries same lib name, different module → dlopen names `/vxh/a/libX.so` and `/vxh/b/libX.so`; (e) dlopen failure for one entry → other entries still processed, kDone for both; (f) memfd fallback path test from before still passes unchanged.
- [ ] **Step 2:** run → FAIL. **Step 3:** implement; remove `vxh_api`/`vxh_module_init`/per-module config storage and `VXH_API_VERSION`. **Step 4:** run → pass. **Step 5:** commit if asked.

---

### Task 5: Sample, docs, provider hand-off

**Files:**
- Delete: `samples/hyos-sqlite-logger/*`
- Create: `samples/hyos-native-init-logger/{libhyos_logger.c,build.sh,README.md}` — libxposed-style module lib: `native_init` saves `hookFunc`, returns a callback that on seeing a lib whose name ends `libsqlite3.so` hooks `sqlite3_open_v2` via `dlsym(handle, ...)`; README: APK layout (`META-INF/xposed/native_init.list`, `module.prop` api 102, `scope.list`, `lib/arm64-v8a/`) — it is an ordinary Xposed module.
- Modify: `docs/superpowers/notes/{build.md,milestone1.md,provider-handoff.md}`, `~/zygisk-merge/notes/HANDOFF-vector-hyos-runtime.md`, `docs/superpowers/specs/2026-12-17-dual-runtime-framework-design.md` (add "Superseded by 2026-12-18 native_init rework" banner).
- Note in docs: replay of already-loaded libs is an extension beyond Vector's Java-process semantics; HyperLight's native source is not public, so compatibility with it is verified only on-device.

- [ ] **Step 1:** write sample; `bash build.sh` compiles with Termux clang for host syntax (`-fsyntax-only` fallback) — expected: no errors.
- [ ] **Step 2:** update docs; milestone1 checklist: weather2 scoped to the sample module first, check logcat for `native_init` call + `libsqlite3.so` callback; then HyperLight on `com.miui.home` only with user approval.
- [ ] **Step 3:** `grep -rn "vxh_api\|vxh_module_init\|libvxh_module\|vector.hyos.module" . --include=* -I | grep -v "^./docs/superpowers/archive\|^./.superpowers"` → only intentional historical mentions.
- [ ] **Step 4:** run all three/two host suites → 0 failures. **Step 5:** commit if asked.

---

### Task 6: Whole-branch review

- [ ] Run all host suites; dispatch one fresh reviewer over `git diff 7afa2b8..HEAD` focused on: contract fidelity vs `native_api.h`, safety rules preserved, leftover dead code, Android compile risk (CMake lists, Kotlin imports). Fix findings; report faithfully that nothing was built for Android or run on-device.

---

## Self-review notes
- Coverage: modules by native_init (T2), no custom type (T1), ZN-backed hook/unhook + callbacks + replay (T3), contract flow (T4), docs/sample (T5), review (T6).
- Names consistent: `HostEntries/HostHook/HostUnhook/HostAddCallback/HostNotifyLoaded/HostInstallLoaderHooks/HostEnv`; ids `"<pkg>:<lib>"`.
- Risk: companion id validation (T4 note) and Task 1's temporary test exclusion.
