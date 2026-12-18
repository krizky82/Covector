# Dual-Runtime Framework (Xposed + HyperOS native) Implementation Plan

> **Superseded by the 2026-12-18 native_init rework** (docs/superpowers/plans/2026-12-18-native-init-hyos-runtime.md)
> for the vxh parts: the `vxh_api`/`vxh_module_init` SDK, `libvxh_module.so`, the `vector.hyos.module` flag and
> the `modules.runtime` column no longer exist. HyperOS modules are now ordinary Xposed modules declaring
> `native_init` libs. The text below is kept unchanged as history.

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Vector's `libzygisk.so` also loads as a Zygisk Next module and runs native "HyperOS modules" (APK-packaged, scoped in the existing Vector scope DB) inside apps forked by `hyos_spawner`.

**Architecture:** `zn_module` registers a HyperOS `onAppSpecialized` handler. The handler `connectCompanion`s to a root companion (`zn_companion_module`, same `.so`), which asks the Vector daemon over a new unix socket for the enabled HyperOS modules scoped to (package, user) and returns their libs as fds (SCM_RIGHTS). The handler `android_dlopen_ext`s each lib (library-fd) and calls its `vxh_module_init(const vxh_api*)`. Fail open everywhere.

**Tech Stack:** C++23 (NDK/CMake, host-compiled tests with Termux clang), Kotlin (daemon, manager-ui), public `zygisk_next_api.h`.

**Spec:** `docs/superpowers/specs/2026-12-17-dual-runtime-framework-design.md`

## Global Constraints

- Only public `zygisk_next_api.h`; never decompile Zygisk Next or LSPosed binaries.
- Zygisk (API v4) path and Xposed behavior unchanged; HyperOS handler never handles a process the Zygisk entry handled.
- Fail open: companion/daemon unreachable -> load no modules, app starts unmodified.
- Match on (package_name, user_id = uid / 100000); skip isolated UIDs; `pkg:suffix` process matches `pkg`.
- `onAppSpecialized` is post-fork: no thread creation, minimal allocation.
- `zn_modules.txt` line format (provider parser, inject_zn.c): `path=/system_ext/bin/hyos_spawner companion zygisk/arm64-v8a.so`.
- Device access via `rish -c` only (never adb); temp files only in `/data/local/tmp/test`; commit only when the user asks; flashing/installing on the device needs the user's go-ahead.

## Review Focus

- Daemon down / companion missing / socket EOF mid-reply: app starts with no modules, no hang (bounded timeouts).
- App asks for another package's modules: refused (identity from SO_PEERCRED/uid, never from the request body).
- Module lib crashes in init: sentinel left, next start disables it; launcher (`com.miui.home`) still starts.
- Malformed/oversized companion reply (count, name lengths): rejected without overflow.
- Same module scoped to many users/profiles, uninstall then reinstall of the target: scope rows still match by name.

---

### Task 1: Baseline build and host-test harness

**Files:**
- Create: `zygisk/src/test/CMakeLists.txt` (host build, Termux clang, no Android deps), `zygisk/src/test/run.sh`
- Modify: none

**Interfaces:**
- Produces: `bash zygisk/src/test/run.sh` builds and runs all `zygisk/src/test/*_test.cpp` (plain asserts, exit code = failures); later tasks add tests there.

- [ ] **Step 1:** Run the repo's documented native build (`./gradlew :zygisk:assembleDebug`, or whatever works in Termux) once; record in `docs/superpowers/notes/build.md` whether it works on-device. If Gradle cannot run here, record the exact blocker and mark "device build: external CI/PC" (later tasks then only require host tests plus a build on a machine that can).
- [ ] **Step 2:** Add `run.sh` + a trivial passing `smoke_test.cpp`; run it; expect exit 0.

### Task 2: ZN entry, runtime registration, module packaging

**Files:**
- Create: `zygisk/src/main/cpp/include/zygisk_next_api.h` (verbatim copy of `~/zygisk-merge/ReZygisk/loader/src/include/zygisk_next_api.h`), `zygisk/src/main/cpp/hyos/zn_entry.cpp`, `zygisk/src/main/cpp/hyos/zn_entry.h`, `zygisk/module/zn_modules.txt`
- Modify: `zygisk/src/main/cpp/CMakeLists.txt` (add sources), `zygisk/build.gradle.kts` (include `zn_modules.txt` in the module zip root, near the `module.prop` include at ~line 118)
- Test: `zygisk/src/test/zn_entry_test.cpp`

**Interfaces:**
- Produces: `extern "C" ZygiskNextModule zn_module` (default visibility, `target_api_version = ZYGISK_NEXT_API_VERSION`); `bool vector::hyos::ShouldRegister(const ZygiskNextRuntime*)` (non-null, `type == ZN_RUNTIME_HYOS`, `api_version >= ZYGISK_NEXT_HYOS_API_VERSION`); `void vector::hyos::OnAppSpecialized(const ZnHyosAppSpecializeArgs*)` (declared here, defined in Task 7; weak no-op until then); `static const void* g_self_handle` stored from `onModuleLoaded` and exposed as `void* vector::hyos::SelfHandle()`.

- [ ] **Step 1:** Tests: `ShouldRegister_Null_False`, `_WrongType_False`, `_ApiVersion0_False`, `_Hyos_True`, `OnModuleLoaded_RegistersExactlyOnce_WhenHyos`, `OnModuleLoaded_NoRegister_WhenRuntimeNull` (fake `ZygiskNextAPI`, counting `registerModule`).
- [ ] **Step 2:** Run `run.sh`; expect FAIL (undefined).
- [ ] **Step 3:** Implement `zn_entry.cpp`. `zn_modules.txt` content: `path=/system_ext/bin/hyos_spawner companion zygisk/arm64-v8a.so`.
- [ ] **Step 4:** `run.sh` passes; (if device build available) `llvm-nm -D libzygisk.so | grep zn_module` shows it exported and the zip contains `zn_modules.txt`.

### Task 3: Wire protocol and target matching (pure logic)

**Files:**
- Create: `zygisk/src/main/cpp/hyos/protocol.h`, `zygisk/src/main/cpp/hyos/protocol.cpp`, `zygisk/src/main/cpp/hyos/match.h`
- Test: `zygisk/src/test/protocol_test.cpp`

**Interfaces:**
- Produces: `struct Request { uint32_t uid; std::string package; std::string process; }`; `struct ModuleEntry { std::string id; std::string lib_name; std::string config; }` (fd travels out-of-band, one per entry, same order); `std::vector<uint8_t> EncodeRequest(const Request&)`, `bool DecodeRequest(const uint8_t*, size_t, Request*)`; `std::vector<uint8_t> EncodeReply(const std::vector<ModuleEntry>&)`, `bool DecodeReply(const uint8_t*, size_t, std::vector<ModuleEntry>*)`; limits `kMaxModules = 16`, `kMaxStr = 4096`, `kMaxMsg = 65536`; `bool IsTargetUid(uid_t)` (false for 90000-99999 app ids per `module.cpp` constants); `std::string PackageOf(const std::string& process)` (strip `:suffix`).
- Also: `enum class MsgType : uint32_t { kRequest = 1, kReply = 2, kDone = 3 }` and `EncodeDone/DecodeDone(const std::string& module_id)` (used by Tasks 6-7 for the `VXH_DONE` message); tests `Done_RoundTrip`, `Done_EmptyId_False`.
- Wire format: little-endian, `u32 magic 'VXH1'`, `u32 msg_type`, `u32 payload_len`, then fields as `u32 len + bytes`.

- [ ] **Step 1:** Tests: round-trip request/reply; `DecodeReply_CountOverMax_False`; `_StringLenOverMax_False`; `_Truncated_False`; `_BadMagic_False`; `PackageOf("com.a:remote")=="com.a"`; `IsTargetUid(99001)==false`, `IsTargetUid(10143)==true`, `IsTargetUid(1010143)==true`.
- [ ] **Step 2:** Run; expect FAIL.
- [ ] **Step 3:** Implement with bounds-checked cursor reads (no raw casts).
- [ ] **Step 4:** Run; expect PASS.

### Task 4: Daemon - HyperOS module registry and socket service

**Files:**
- Create: `daemon/src/main/kotlin/org/matrix/vector/daemon/env/HyosSocketServer.kt`, `daemon/src/main/kotlin/org/matrix/vector/daemon/data/HyosModules.kt`
- Modify: `daemon/src/main/kotlin/org/matrix/vector/daemon/data/Database.kt` (add `runtime integer NOT NULL DEFAULT 0` to `modules`, 0 = xposed, 1 = hyos, with a versioned migration like the existing `onUpgrade` pattern), `daemon/.../VectorDaemon.kt` (start the server next to `CliSocketServer.start()`), `daemon/.../data/FileSystem.kt` (socket path under the existing daemon dir, mode 0600, root only)
- Test: `daemon/src/test/kotlin/.../HyosModulesTest.kt` (JVM unit test for the query/lookup if the module has a test setup; otherwise a documented manual check)

**Interfaces:**
- Consumes: Task 3 wire format (re-implemented in Kotlin: `HyosProtocol.kt` with the same constants).
- Produces: `object HyosModules { fun scopedFor(pkg: String, userId: Int): List<HyosModule> }` where `HyosModule(id, apkPath, libEntry, config)` and only rows with `enabled = 1`, `runtime = 1`, and a matching `scope` row are returned; `HyosSocketServer.start()` serving the Task 3 protocol, replying with entries plus lib fds (`LocalSocket.setFileDescriptorsForSend`, each lib extracted from the APK into a `memfd`/anonymous file).
- Identity: the server derives (package, user) from the peer's uid via `getsockopt(SO_PEERCRED)` + package lookup; the request body's `package` is checked against it and a mismatch yields an empty reply.

- [ ] **Step 1:** Tests/checks: `scopedFor` returns only enabled, runtime=1, scoped rows; unscoped/disabled/xposed rows excluded; mismatched request package -> empty reply.
- [ ] **Step 2:** Run; expect FAIL.
- [ ] **Step 3:** Implement DB migration, query, socket server; reply must complete or close within 2 s.
- [ ] **Step 4:** Run tests; build `:daemon`; expect PASS.

### Task 5: Module detection and manager display

**Files:**
- Modify: `manager-ui/src/main/kotlin/org/matrix/vector/ui/module/ModuleDetection.kt` (detect manifest meta-data `vector.hyos.module=true` and a native lib `lib/<abi>/libvxh_module.so`), `manager/src/main/kotlin/org/matrix/vector/manager/data/model/InstalledModule.kt` (add `runtime`), the module list/detail UI to show a "HyperOS" badge and the app picker limited to installed apps, and the daemon call that registers a module (`ModuleDatabase`) to set `runtime`
- Test: extend the existing detection tests in `manager-ui` if present; else add a unit test for the manifest-flag parser.

**Interfaces:**
- Consumes: Task 4 `runtime` column. Produces: `enum class ModuleRuntime { XPOSED, HYOS }` on `InstalledModule`.

- [ ] **Step 1:** Test: manifest with the flag + lib -> HYOS; flag without lib -> not a module; legacy xposed meta-data -> XPOSED; both present -> XPOSED (documented tie-break).
- [ ] **Step 2:** Run; expect FAIL. **Step 3:** Implement. **Step 4:** Run; expect PASS; build `:manager`.

### Task 6: Companion bridge and crash sentinel

**Files:**
- Create: `zygisk/src/main/cpp/hyos/companion.cpp`
- Test: `zygisk/src/test/companion_test.cpp` (socketpair-based, daemon side faked)

**Interfaces:**
- Consumes: Task 3 protocol; Task 4 daemon socket path (constant `kDaemonSocketPath` shared via `protocol.h`).
- Produces: `extern "C" ZygiskNextCompanionModule zn_companion_module` (`onCompanionLoaded`, `onModuleConnected(int fd)`); `onModuleConnected` reads one request, takes the app's identity from `SO_PEERCRED` on `fd` (ignores the body's uid), connects to the daemon with a 1.5 s timeout, forwards, relays the reply and lib fds with SCM_RIGHTS, writes a sentinel file `/data/adb/vector/hyos/sentinel/<pkg>/<moduleId>` for each module sent, and consults `disabled/<pkg>/<moduleId>` markers (skip those). Also provides `void ClearSentinel(pkg, id)` handler for a "init done" message (`VXH_DONE`, extra message type in the protocol).
- Crash rule: on the next request for the same (pkg, module), a leftover sentinel moves the module to `disabled/`; additionally if the app process (pid from `SO_PEERCRED`) is seen to exit by SIGSEGV/SIGABRT within 10 s (companion polls `/proc/<pid>` at 1 s steps on a detached thread, max 10 steps), all that package's modules are disabled.

- [ ] **Step 1:** Tests: `Bridge_DaemonDown_EmptyReply`, `Bridge_Timeout_EmptyReply`, `Bridge_ForgedBodyUid_UsesPeerCred`, `Sentinel_Leftover_DisablesModule`, `Disabled_Module_NotSent`, `Done_ClearsSentinel`.
- [ ] **Step 2:** Run; expect FAIL. **Step 3:** Implement. **Step 4:** Run; expect PASS.

### Task 7: In-app loader and module SDK

**Files:**
- Create: `zygisk/src/main/cpp/hyos/loader.cpp`, `zygisk/src/main/cpp/hyos/sdk_impl.cpp`, `zygisk/sdk/vector_hyos_sdk.h`, `zygisk/sdk/README.md`
- Modify: `zygisk/src/main/cpp/hyos/zn_entry.cpp` (route `OnAppSpecialized` here), `CMakeLists.txt`
- Test: `zygisk/src/test/loader_test.cpp` (fake API + fake dlopen)

**Interfaces:**
- Produces: `vector::hyos::OnAppSpecialized(args)`: if `!IsTargetUid(getuid())` return; `connectCompanion(SelfHandle())` (fd < 0 -> return); send `Request` (package/process from args); receive reply + fds with a 1 s receive timeout; for each module `android_dlopen_ext(..., ANDROID_DLEXT_USE_LIBRARY_FD)` then `dlsym("vxh_module_init")` and call it with `vxh_api`; on success send `VXH_DONE` for that module; close all fds.
- SDK (`vector_hyos_sdk.h`, C ABI, `VXH_API_VERSION 1`): `typedef struct vxh_api { int version; int (*hook_symbol)(const char* lib, const char* sym, void* repl, void** orig); int (*hook_offset)(const char* lib, uintptr_t off, void* repl, void** orig); void (*on_lib_loaded)(const char* lib, void (*cb)(void* base, void* arg), void* arg); void (*log)(int prio, const char* msg); const char* (*get_config)(void); const char* package_name; } vxh_api;` and `int vxh_module_init(const vxh_api* api)` (module exports; non-zero return = failed, logged).
- `hook_symbol`/`hook_offset` wrap `newSymbolResolver`+`symbolLookup`/`getBaseAddress` and `inlineHook`; `on_lib_loaded` fires immediately if the lib is already mapped (check `/proc/self/maps` base), otherwise installs a one-time `pltHook` on `dlopen`/`android_dlopen_ext` in the process and fires after the lib appears.

- [ ] **Step 1:** Tests: `NonTargetUid_NoCompanionCall`; `CompanionFdNegative_NoLoad`; `ReplyEmpty_NoLoad`; `InitReturnsNonZero_LoggedAndContinues`; `LibAlreadyMapped_CallbackFiresImmediately`; `LibLoadedLater_CallbackFiresOnce`; `HookSymbol_UnknownSymbol_ReturnsFail`.
- [ ] **Step 2:** Run; expect FAIL. **Step 3:** Implement. **Step 4:** Run; expect PASS.

### Task 8: Sample module and on-device milestone 1

**Files:**
- Create: `samples/hyos-sqlite-logger/` (Gradle APK module or minimal manual APK build): manifest meta-data `vector.hyos.module=true`, `libvxh_module.so` that hooks `sqlite3_open_v2` in `libsqlite3.so` and logs the path; `docs/superpowers/notes/milestone1.md` (results)

**Interfaces:** Consumes the SDK header from Task 7.

- [ ] **Step 1:** Build the sample; host-check it exports `vxh_module_init`.
- [ ] **Step 2 (needs user go-ahead):** Build the Vector zip, install the zip and sample APK on the device via the user's normal flow, add `com.miui.weather2` to the sample's scope, `am force-stop` weather2 and launch it.
- [ ] **Step 3:** In one `rish` call capture `logcat -d`; expected: loader line, module init, and `sqlite3_open_v2` hook log lines from weather2. Also check `/proc/<pid>/maps` shows the module lib. Record results (including SELinux denials, if any) in `milestone1.md`. If `dlopen` fails under `untrusted_app_34`, stop and report with the exact denial.
- [ ] **Step 4:** Test crash safety: a variant module that faults in init; relaunch twice; expect the module disabled and weather2 starts. Roll back the module/scope afterwards if the user asks.
