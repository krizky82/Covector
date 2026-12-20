# Covector Manager Redesign Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Rebuild the manager Home as a real Xposed + HyperOS status console, strip Vector-only GitHub/activity UI, add credits, and switch to a clean Material 3 + MIUI-flavoured light/dark interface.

**Architecture:** Add a versioned AIDL status API for HyperOS, expose daemon state through a pure classifier, feed a rebuilt Home composable with both runtimes' status, and trim settings to what Covector actually uses. Modules/Store/Logs stay untouched.

**Tech Stack:** Kotlin, Jetpack Compose, Material 3 Expressive, AIDL (binder), Gradle, KernelSU module packaging.

**Spec:** `docs/superpowers/specs/2026-12-19-covector-home-redesign-design.md`

## Global Constraints

- Bump `IManagerService.PROTOCOL_VERSION` from 3 to 4 in the same commit as the new methods; manager handshake check must accept 4.
- HYOS constants: `UNAVAILABLE=0`, `READY=1`, `DEGRADED=2`, `DISABLED=3`; scoped-app count is `-1` unless READY.
- Keep module id `zygisk_covector`, applicationId `org.matrix.vector.manager`, and all native package names.
- Material You/dynamic colour and seed colour remain app-wide; fixed palette tokens tint only new status/credit cards.
- Other tabs (Modules, Store, Logs) and their routes/settings are unchanged.
- Do **not** commit: the user has not asked for a commit.

## Review Focus

- Old daemon with protocol 3 → `Mismatched`, no crash, no status fetch.
- HyperOS token gate fails → card shows `DISABLED`, never `READY`.
- Socket server starts then fails/stops → `DEGRADED`, not `READY`.
- Scope snapshot unreadable → `DEGRADED`, count `-1`.
- Light/dark choice persists across manager restart; AMOLED still applies.

---

## File Structure

- `services/manager-service/src/main/aidl/org/matrix/vector/ipc/IManagerService.aidl` — protocol 4 + two methods + constants.
- `daemon/src/main/kotlin/org/matrix/vector/daemon/env/HyosRuntimeStatus.kt` — pure state classifier.
- `daemon/src/test-host/HyosRuntimeStatusTest.kt` — host tests for the classifier.
- `daemon/src/test-host/run.sh` — add the pure file to the compile list.
- `daemon/src/main/kotlin/org/matrix/vector/daemon/env/HyosSocketServer.kt` — state flags.
- `daemon/src/main/kotlin/org/matrix/vector/daemon/ipc/VectorService.kt` — AIDL implementations.
- `manager/src/main/kotlin/org/matrix/vector/manager/ipc/DaemonClient.kt` — wrappers.
- `manager/src/main/kotlin/org/matrix/vector/manager/Constants.kt:68-71` — handshake already compares against `IManagerService.PROTOCOL_VERSION`; no separate constant to edit.
- `manager/src/main/kotlin/org/matrix/vector/manager/ui/screens/home/HomeViewModel.kt` — status fields.
- `manager/src/main/kotlin/org/matrix/vector/manager/ui/screens/home/HomeScreen.kt` — rebuilt Home.
- `manager-ui/src/main/kotlin/org/matrix/vector/ui/status/StatusCards.kt` — Xposed/HyperOS/framework cards.
- `manager-ui/src/main/kotlin/org/matrix/vector/ui/credits/CreditsCard.kt` — credits.
- `manager/src/main/kotlin/org/matrix/vector/manager/ui/screens/home/HomeAppearanceSheet.kt` — trimmed settings.
- `manager/src/main/kotlin/org/matrix/vector/manager/data/repository/SettingsRepository.kt` — remove `header_ambience` key/flow.
- `manager/src/main/res/values/strings.xml` and other `values*/strings.xml` — new status/credits strings; remove feed-only strings where unused.

### Task 1: HyperOS runtime status API

**Files:**
- Modify: `services/manager-service/src/main/aidl/org/matrix/vector/ipc/IManagerService.aidl`
- Create: `daemon/src/main/kotlin/org/matrix/vector/daemon/env/HyosRuntimeStatus.kt`
- Test: `daemon/src/test-host/HyosRuntimeStatusTest.kt`
- Modify: `daemon/src/test-host/run.sh`
- Modify: `daemon/src/main/kotlin/org/matrix/vector/daemon/env/HyosSocketServer.kt`
- Modify: `daemon/src/main/kotlin/org/matrix/vector/daemon/ipc/VectorService.kt`

**Interfaces:**
- Consumes: `HyosSocketServer` lifecycle, `HyosProtocol.token`, scope snapshot file.
- Produces: `HyosRuntimeStatus.stateOf(attempted, listening, failed, snapshotValid, tokenReady): Int`; AIDL `getHyperOSRuntimeState()`, `getHyperOSScopedAppCount()`.

- [ ] **Step 1: Write the failing classifier test**

`daemon/src/test-host/HyosRuntimeStatusTest.kt`: assert `stateOf(false,false,false,false,true) == UNAVAILABLE`, `stateOf(true,true,false,true,true) == READY`, `stateOf(true,true,false,false,true) == DEGRADED`, `stateOf(true,false,true,true,true) == DEGRADED`, `stateOf(true,true,false,true,false) == DISABLED`.

- [ ] **Step 2: Run it and confirm it fails**

Run: `bash daemon/src/test-host/run.sh`
Expected: FAIL (classifier file missing).

- [ ] **Step 3: Add `HyosRuntimeStatus` and register it in the host runner**

Add the pure object with the four constants and `stateOf`; add its path to `pure=(...)` in `daemon/src/test-host/run.sh`.

- [ ] **Step 4: Run the test again**

Run: `bash daemon/src/test-host/run.sh`
Expected: PASS, 7 test files.

- [ ] **Step 5: Add AIDL methods and daemon state**

In `IManagerService.aidl`: `PROTOCOL_VERSION = 4`, four constants, two methods. In `HyosSocketServer`: `@Volatile` flags `startAttempted`, `listening`, `failed`, `snapshotValid` updated at start/success/failure and after snapshot writes. In `VectorService`: implement both methods using `HyosRuntimeStatus.stateOf(...)`, `HyosProtocol.token != HyosProtocol.DEFAULT_TOKEN`, and the snapshot app count (`-1` unless READY).

- [ ] **Step 6: Verify compile**

Run: `./gradlew :daemon:compileDebugKotlin --console=plain`
Expected: BUILD SUCCESSFUL.

### Task 2: Manager binding and ViewModel status

**Files:**
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/ipc/DaemonClient.kt`
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/Constants.kt` (verify only — handshake uses the AIDL constant)
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/ui/screens/home/HomeViewModel.kt`

**Interfaces:**
- Consumes: Task 1 AIDL constants/methods.
- Produces: `FrameworkStatus.hyosState: Int`, `FrameworkStatus.hyosScopedApps: Int`; `DaemonClient.getHyperOSRuntimeState()`, `getHyperOSScopedAppCount()`.

- [ ] **Step 1: Confirm the handshake follows the AIDL version**

Verify `manager/.../Constants.kt:68-71` compares `IManagerService.PROTOCOL_VERSION`; bumping the AIDL constant in Task 1 therefore makes protocol-3 daemons `Mismatched` with no manager-side constant change.

- [ ] **Step 2: Add DaemonClient wrappers and ViewModel fields**

Wrap both AIDL methods via `runIpc`; add the two fields to `FrameworkStatus` with defaults `UNAVAILABLE` and `-1`; collect them in `refreshStatus()` only when `daemonUsable`.

- [ ] **Step 3: Verify compile**

Run: `./gradlew :manager:compileDebugKotlin --console=plain`
Expected: BUILD SUCCESSFUL.

### Task 3: Rebuild Home and add credits

**Files:**
- Create: `manager-ui/src/main/kotlin/org/matrix/vector/ui/status/StatusCards.kt`
- Create: `manager-ui/src/main/kotlin/org/matrix/vector/ui/credits/CreditsCard.kt`
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/ui/screens/home/HomeScreen.kt`
- Modify: `manager/src/main/res/values/strings.xml`

**Interfaces:**
- Consumes: Task 2 status fields, existing `FrameworkState`, `StatusTone`, `ThemeMode`.
- Produces: `CovectorHome` composable registered on `Route.Home`; `StatusCards`, `CreditsCard`.

- [ ] **Step 1: Add status and credits composables**

`StatusCards(status: FrameworkStatus, hyosState: Int, hyosScopedApps: Int, onOpenStatus: () -> Unit, onToggleTheme: (String) -> Unit, themeMode: String)`: two cards with headline state, one detail line, and metadata; a framework row with root implementation, enabled module count and Logs entry. `CreditsCard`: static maintainer line (JingMatrix) and upstream projects (LSPosed, EdXposed, Magisk, KernelSU, LSPlant, Dobby, xz-embedded). Use the spec's hex tokens locally, sentence-case strings, no gradients/shadows.

- [ ] **Step 2: Replace HomeScreen content**

Remove `communitySection`, `QuarterHeadline`, `AuthorFilterBar`, `ContributorRow`, `TakePartSection`, `ProjectFooter`, `UpdatableVersion`, splash/wordmark egg and feed/update fetches. Keep launcher prompt and `onOpenStatus`; add a `system / light / dark` segmented control bound to `settings.setThemeMode`. Add credits at the bottom.

- [ ] **Step 3: Add strings**

Add `status_xposed_title`, `status_hyos_title`, `status_hyos_*`, `credits_*`, `theme_*` to `manager/src/main/res/values/strings.xml`; sentence case, plain verbs.

- [ ] **Step 4: Verify compile**

Run: `./gradlew :manager:compileDebugKotlin --console=plain`
Expected: BUILD SUCCESSFUL.

### Task 4: Trim Vector-only settings

**Files:**
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/ui/screens/home/HomeAppearanceSheet.kt`
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/data/repository/SettingsRepository.kt`
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/data/repository/FrameworkUpdateRepository.kt` (remove Home refresh entry point only)

**Interfaces:**
- Consumes: existing `SettingsRepository` flows.
- Produces: appearance sheet without feed window, contributor order, header ambience, or update entries.

- [ ] **Step 1: Remove settings entries**

Delete activity-feed window chips, contributor-order chips and header-ambience chips from `HomeAppearanceSheet`; remove `header_ambience` preference/flow from `SettingsRepository`; remove `FrameworkUpdateRepository.refresh()` call from `ServiceLocator`/Home init path while leaving the class and Store route intact.

- [ ] **Step 2: Verify compile and no dangling references**

Run: `./gradlew :manager:compileDebugKotlin --console=plain && grep -R "header_ambience\|activity_window_months\|contributor_order" manager/src/main/kotlin`
Expected: BUILD SUCCESSFUL and no output from grep in Home/Settings paths (remaining module-scope uses are allowed if unrelated).

### Task 5: Build, install and verify

- [ ] **Step 1: Run all host checks**

Run: `cargo check --offline --all-targets` in `zygisk/src/main/rust`; `bash zygisk/src/test/run.sh`; `bash daemon/src/test-host/run.sh`; `git diff --check`.
Expected: all pass.

- [ ] **Step 2: Build the module**

Run: `ANDROID_HOME=$HOME/android-sdk-vector ./gradlew :zygisk:zipDebug -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2 --console=plain`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Install and reboot**

Run: `rish -c '/data/adb/ksud module install …/zygisk/release/Vector-vcanary-3120-1-Debug.zip'`, then `rish -c 'reboot'`.
Expected: install completes; after reboot module list shows `zygisk_covector` as active.

- [ ] **Step 4: Manual UI verification**

Open manager: Home shows real Xposed and HyperOS states, no GitHub feed or canary prompt, credits present, light/dark switch works and persists, Modules/Store/Logs unchanged. With an old protocol-3 daemon the manager shows `Mismatched`.

- [ ] **Step 5: Review the diff**

Run: `git diff --stat && git status --short`
Expected: only intended files changed; no commit created.
