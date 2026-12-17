# Zygisk Next API + HyperOS Runtime Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Vector's `libzygisk.so` also loads as a Zygisk Next native module and injects the framework into apps forked by HyperOS `hyos_spawner`.

**Architecture:** Add `zn_module` (exported) to the existing `zygisk` CMake target. `onModuleLoaded` calls `api->getRuntime()`; for `ZN_RUNTIME_HYOS` it registers `onAppSpecialized`, which obtains a JNIEnv from the process's JavaVM and runs the existing inject path (daemon binder -> DEX -> `forkCommon`). Gated by a Task 1 spike proving ART is reachable there.

**Tech Stack:** C++23, Android NDK/CMake (Gradle), public `zygisk_next_api.h` (copied from `~/zygisk-merge/ReZygisk/loader/src/include/`), owner's ReZygisk+ZN build as provider.

**Spec:** `docs/superpowers/specs/2026-12-17-zn-api-hyos-runtime-design.md`

## Global Constraints

- Only the public `zygisk_next_api.h` is used; never copy/decompile Zygisk Next binaries.
- Standard Zygisk (API v4) path behavior unchanged; no double injection of one process.
- Temporary device files only under `/data/local/tmp/test`; device access via `rish -c`, never `adb`.
- Device system property changes (`rust.runtime_active`) must be reverted after testing.
- Commit only when the user asks.

## Review Focus

- Process not in daemon scope under HyOS: no injection, no crash.
- `getRuntime()` returns NULL or non-HYOS type: module does nothing, no crash.
- `onAppSpecialized` fires in a process without ART/JavaVM: log and bail cleanly.
- Same process reached by both the Zygisk and ZN paths: inject once.
- Provider reports unsupported `api_version`: register nothing.

---

### Task 1: Spike - is ART reachable in a hyos_spawner child?

**Files:**
- Create (throwaway): `/data/local/tmp/test/hyos-spike/spike.c`, built with Termux clang for aarch64-android

**Interfaces:**
- Produces: a yes/no answer recorded in the spec's Open section; Tasks 2-4 only proceed on "yes".

- [ ] **Step 1:** Write `spike.c` exporting `zn_module` (target_api_version 4). `onModuleLoaded` calls `getRuntime()`, logs type/api_version, registers a `ZygiskNextHyosModule` (version 1) whose `onAppSpecialized` logs process/package and the result of `dlsym(RTLD_DEFAULT,"JNI_GetCreatedJavaVMs")` plus the returned VM count.
- [ ] **Step 2:** Install it as a ZN module for the owner's ReZygisk (`/data/adb/modules/<id>/zn_modules.txt` convention used in `~/zygisk-merge/ReZygisk/loader/src/ptracer/inject_zn.c`), set `rust.runtime_active=1` via `rish -c 'setprop ...'`, launch a user app.
- [ ] **Step 3:** Read `logcat -d` in the same `rish` call. Expected: callback line for the app; VM count >= 1 means PASS.
- [ ] **Step 4:** Revert `rust.runtime_active`, remove the spike module, record result in the spec. If FAIL, stop and report to the user.

### Task 2: ZN entry point and runtime registration

**Files:**
- Create: `zygisk/src/main/cpp/include/zygisk_next_api.h` (verbatim copy), `zygisk/src/main/cpp/zn_entry.cpp`
- Modify: `zygisk/src/main/cpp/CMakeLists.txt` (add `zn_entry.cpp`)
- Test: host-compilable `zygisk/src/test/zn_entry_test.cpp` with a fake `ZygiskNextAPI`

**Interfaces:**
- Produces: `extern "C" ZygiskNextModule zn_module` (visibility default); `bool vector::native::zn::ShouldRegisterHyos(const ZygiskNextRuntime*)` (true only if non-null, `type==ZN_RUNTIME_HYOS`, `api_version>=1`); `void OnHyosAppSpecialized(const ZnHyosAppSpecializeArgs*)` (stub that logs; wired in Task 3).

- [ ] **Step 1:** Write tests `ShouldRegisterHyos_NullRuntime_False`, `_WrongType_False`, `_ApiVersion0_False`, `_Hyos_True`, and `OnModuleLoaded_RegistersOnce_WhenHyos` (fake `registerModule` counts calls; expect 1).
- [ ] **Step 2:** Build/run host test; expect FAIL (symbols undefined).
- [ ] **Step 3:** Implement the above in `zn_entry.cpp`; `onModuleLoaded` stores `self_handle`, calls `getRuntime()`, registers a `ZygiskNextHyosModule{target_api_version=ZYGISK_NEXT_HYOS_API_VERSION, onAppSpecialized}` when `ShouldRegisterHyos`.
- [ ] **Step 4:** Run host test; expect PASS. Run `./gradlew :zygisk:assembleDebug` (or the repo's documented target); expect the `.so` exports `zn_module` (`llvm-nm -D`).

### Task 3: Inject from onAppSpecialized

**Files:**
- Modify: `zygisk/src/main/cpp/module.cpp` (extract the post-specialize body into a reusable `InjectApp(JNIEnv*, jstring nice_name, jstring app_data_dir, bool manager)`), `zygisk/src/main/cpp/zn_entry.cpp`
- Test: extend `zn_entry_test.cpp`

**Interfaces:**
- Consumes: Task 2's `OnHyosAppSpecialized`.
- Produces: `bool vector::native::module::InjectApp(...)` returning true if entered; a process-wide `std::atomic<bool> g_injected` guard.

- [ ] **Step 1:** Tests: `Hyos_NoJavaVM_ReturnsWithoutInject`, `Hyos_AlreadyInjected_Skips` (guard set -> `InjectApp` not called, via injectable function pointer).
- [ ] **Step 2:** Run; expect FAIL.
- [ ] **Step 3:** Refactor `postAppSpecialize` to call `InjectApp` and set the guard; in `OnHyosAppSpecialized` get the VM via `JNI_GetCreatedJavaVMs`, attach/get JNIEnv, build jstrings from `process_name`, derive `app_data_dir` from `/data/user/<uid/100000>/<package_name>`, skip isolated/app-zygote UIDs with the same constants as `preAppSpecialize`, then call `InjectApp`.
- [ ] **Step 4:** Run tests; expect PASS; standard build still passes.

### Task 4: On-device verification

**Files:** build output zip in `/sdcard/Documents/` (per owner's convention).

- [ ] **Step 1:** Build debug zip, install via `ksud module install` only with the user's go-ahead (LSPosed stays; test with Vector on a single scoped app).
- [ ] **Step 2:** With `rust.runtime_active=1`, launch an in-scope app; expect Vector log "Injected Vector framework into '<pkg>'" exactly once and the app runs. Launch an out-of-scope app; expect "daemon has no binder" and no crash.
- [ ] **Step 3:** Revert property, report results; roll back the module if the user wants.
