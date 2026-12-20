# Covector HyperOS4 UI Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Give Home a ReZygisk/ZN-inspired glass hero, add a HyperOS4 theme with a HyperLight bridge, and pill HyperOS-hooked apps in the scope picker.

**Architecture:** Translate web UI tokens into Compose, compute the per-app HyperOS hook set in the daemon without changing the shared scope snapshot, append one AIDL method with a safe default, and stamp scope-picker rows.

**Tech Stack:** Kotlin, Jetpack Compose, Material 3, AIDL, HyperLight SFG client Java, Gradle.

**Spec:** `docs/superpowers/specs/2026-12-19-covector-hyperos4-ui-design.md`

## Global Constraints

- Keep `IManagerService.PROTOCOL_VERSION = 4`; append `getHyperOSHookPackages()` last with an empty-array default.
- Do not change `HyosModules.ensureScopeSnapshot()` output; its scope file stays the full scoped-app set.
- Scope pill reflects configuration (enabled native_init module scoped to the app), not `hyosState`.
- `theme_variant = hyperos4` affects Covector Home surfaces only; other tabs stay Material.
- Do not commit; the user has not asked.

## Review Focus

- v4 manager against a daemon without the new method → empty set, no crash.
- Runtime disabled but configured apps → pill still shown (design call).
- Non-HyperOS ROM → Compose glass fallback, no HyperLight dependency failure.
- Reduce-motion → no entrance animation.
- Scope list rows without the flag → no pill.

---

### Task 1: HyperOS hook package set

**Files:**
- Modify: `services/manager-service/src/main/aidl/org/matrix/vector/ipc/IManagerService.aidl`
- Modify: `daemon/src/main/kotlin/org/matrix/vector/daemon/ipc/ManagerService.kt`
- Create: `daemon/src/main/kotlin/org/matrix/vector/daemon/data/HyosHookPackages.kt` (pure)
- Test: `daemon/src/test-host/HyosHookPackagesTest.kt`
- Modify: `daemon/src/test-host/run.sh`

**Interfaces:**
- Produces: `HyosHookPackages.onlyNative(rows: List<Pair<String, Boolean>>): Set<String>`; AIDL `String[] getHyperOSHookPackages()`.

- [ ] **Step 1: Write the failing pure test**
`HyosHookPackagesTest.kt`: two scoped rows, one with native libs → only that package; duplicate package deduplicated; empty rows → empty set.

- [ ] **Step 2: Run and confirm failure**
`bash daemon/src/test-host/run.sh` → FAIL (class missing).

- [ ] **Step 3: Implement the pure filter and register it in run.sh**
Minimal object with `onlyNative`; add to `pure=(...)`.

- [ ] **Step 4: Run and confirm pass**
`bash daemon/src/test-host/run.sh` → 8 test files, 0 failures.

- [ ] **Step 5: Add AIDL method and daemon implementation**
Append `String[] getHyperOSHookPackages();` to the AIDL (version stays 4). In `ManagerService`, build rows from scope DB enabled scoped modules; use `HyosModules` native-lib detection to mark each row; return `HyosHookPackages.onlyNative(rows).toTypedArray()`. Never throw: catch and return empty array.

- [ ] **Step 6: Verify compile**
`./gradlew :daemon:compileDebugKotlin` → BUILD SUCCESSFUL.

### Task 2: Scope-picker pill

**Files:**
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/ipc/DaemonClient.kt`
- Create: `manager-ui/src/main/kotlin/org/matrix/vector/ui/HyperOSPill.kt`
- Modify: `manager-ui/src/main/res/values/strings_covector.xml`
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/data/model/AppInfo.kt`
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/ui/screens/modules/ScopeViewModel.kt`
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/ui/screens/modules/ScopeScreen.kt`
- Modify: `manager/src/debug/kotlin/org/matrix/vector/manager/demo/FakeManagerService.kt`

**Interfaces:**
- Consumes: Task 1 AIDL method.
- Produces: `AppInfo.isHyperOSHooked: Boolean`; `HyperOSPill()` composable.

- [ ] **Step 1: Add DaemonClient wrapper and fake override**
`suspend fun getHyperOSHookPackages(): Result<Array<String>> = runIpc { it.hyperOSHookPackages }`; fake returns `emptyArray()`.

- [ ] **Step 2: Stamp AppInfo and render pill**
Add `isHyperOSHooked` default false to `AppInfo`; in `ScopeViewModel` load the set when the screen opens and copy it into rows; in `ScopeScreen.AppRow` show `HyperOSPill()` beside the app label only when the flag is true. Pill uses a tinted rounded container and the existing small-type style; string `pill_hyperos` = "HyperOS".

- [ ] **Step 3: Verify compile**
`./gradlew :manager:compileDebugKotlin` → BUILD SUCCESSFUL.

### Task 3: HyperOS4 glass Home

**Files:**
- Modify: `manager-ui/src/main/kotlin/org/matrix/vector/ui/theme/CovectorPalette.kt`
- Create: `manager-ui/src/main/kotlin/org/matrix/vector/ui/GlassSurface.kt`
- Modify: `manager-ui/src/main/kotlin/org/matrix/vector/ui/status/StatusCards.kt`
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/ui/screens/home/HomeScreen.kt`
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/data/repository/SettingsRepository.kt`
- Modify: `manager/src/main/kotlin/org/matrix/vector/manager/ui/screens/home/HomeAppearanceSheet.kt`
- Create/Modify: HyperLight bridge Java + `manager/src/main/AndroidManifest.xml`

**Interfaces:**
- Produces: `CovectorPalette.hyperos4(dark)`, `GlassSurface`, `theme_variant` preference, `HyperLightGlass` wrapper.

- [ ] **Step 1: Add theme variant preference and palette**
`theme_variant` default `material` with `setThemeVariant`; `CovectorPalette.hyperos4(dark)` returns MIUIX light/dark tokens from the spec.

- [ ] **Step 2: Build GlassSurface and hero**
`GlassSurface` uses a translucent tinted background, hairline border, 28 dp radius and a blurred tint layer; Home shows a hero with eyebrow, large status word and three status chips (Zygisk, dex2oat, HyperOS). Use `StatusCards` inside glass surfaces when variant is hyperos4.

- [ ] **Step 3: Add HyperLight bridge**
Copy `HyperLightSoftGlassClient.java` from `~/work/hyperlight-src` into the manager source, add `<queries>` for `com.kiminonawa.HyperLight`, and apply SFG only when the provider is present and the variant is hyperos4; tag processed views; skip on other ROMs.

- [ ] **Step 4: Add theme variant switch**
Add `Material / HyperOS4` choice to `HomeAppearanceSheet`; respect reduce-motion for the hero entrance.

- [ ] **Step 5: Verify compile**
`./gradlew :manager:compileDebugKotlin` → BUILD SUCCESSFUL.

### Task 4: Build, install, verify

- [ ] **Step 1: Host checks**
`cargo check`, `bash zygisk/src/test/run.sh`, `bash daemon/src/test-host/run.sh`, `git diff --check` → all pass.

- [ ] **Step 2: Build and install**
Build `:zygisk:zipDebug`, `ksud module install`, reboot.

- [ ] **Step 3: Manual verification**
Home hero/glass in both themes and light/dark; HyperLight bridge degrades safely; scope picker pills appear only for HyperOS-hooked apps; other tabs unchanged.

- [ ] **Step 4: Review the diff**
`git diff --stat && git status --short`; no commit.
