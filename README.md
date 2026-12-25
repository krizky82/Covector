<div align="center">

# Covector

**Personal-use fork of [Vector](https://github.com/JingMatrix/Vector) — an ART hooking framework for Android with Xposed, Zygisk Next API, and HyperOS native runtime support.**

![Version](https://img.shields.io/badge/Version-v1.0.0--alpha-14B8A6)
![Arch](https://img.shields.io/badge/Arch-arm64--v8a-blue)
![Use](https://img.shields.io/badge/Status-Personal%20Use-orange)
![License](https://img.shields.io/badge/License-GPL--3.0-green)

</div>

---

> [!IMPORTANT]
> **Personal Use Notice:** This repository is maintained **strictly for personal use** and experimentation on my own device(s). It is **not** an official Vector release, is not intended as a drop-in public distribution, and comes with no support, SLA, or guarantee of stability on other devices or ROMs. Upstream issues and feature requests belong on [JingMatrix/Vector](https://github.com/JingMatrix/Vector).

---

### Introduction

**Covector** is a rebranded, customized fork of [JingMatrix/Vector](https://github.com/JingMatrix/Vector) (built on [LSPlant](https://github.com/JingMatrix/LSPlant)). It provides an in-memory ART hooking framework compatible with both the legacy Xposed API and the modern `libxposed` API, alongside a **HyperOS native runtime** bridge using the Zygisk Next API.

Because module hooks run in memory without modifying APKs on disk, changes remain non-destructive and reversible via reboot.

---

### Core Features

* **Xposed & `libxposed` Runtime:** Full support for legacy Xposed modules and modern `libxposed` modules via Zygisk injection and the root daemon.
* **HyperOS Native Runtime:** Optional native runtime running alongside Xposed (via Zygisk Next API, Rust companion, and daemon bridge) that loads HyperOS modules from their APKs using the `libxposed` `native_init` contract. Automatically disables itself on ROMs where the HYOS runtime is absent.
* **Modern Jetpack Compose Manager:** Parasitic manager (running inside `com.android.shell`) with liquid glass navigation (Docked, Floating, and Buttons modes), customizable hero card and app backgrounds, live system health ring, logs viewer, module management, and built-in module store.
* **Built-in Store Translation:** One-tap translation for module titles, summaries, and full README HTML content in the Store tab via Google Translate's GTX endpoint (with cancellation-aware requests and bounded LRU caching).
* **Custom Branding & Notifications:** Consistent Covector splash screen, adaptive/monochrome launcher icon, status-bar notification icon, and HyperOS lock-screen/shade notification icon override (`miui.appIcon`) replacing the generic grey wrench icon.
* **Root CLI & Daemon:** Root-privileged daemon (`app_process`), hardened Unix domain socket CLI, native `dex2oat` wrapper, and zero-copy native logcat monitor.

---

### Key Changes from Upstream Vector

#### 1. Rebranding & Versioning
* Rebranded framework, manager UI, notifications, and module packaging from **Vector** to **Covector**.
* Set version string to **`1.0.0-alpha`**.
* Changed the secret dialer code from `*#*#832867#*#*` (`VECTOR`) to **`*#*#26832867#*#*`** (`COVECTOR`).
* Updated credits to attribute JingMatrix for the upstream Vector source code rather than as maintainer of this fork.
* Built as **arm64-only** (`arm64-v8a`) to match the target device and reduce package size.

#### 2. HyperOS Native Runtime & Performance
* Added HyperOS native runtime alongside Xposed (Zygisk Next entry point, Rust companion, daemon bridge).
* Reworked HyperOS runtime to the `libxposed` `native_init` contract, loading modules directly from their APKs with scoped snapshots.
* Streamed HyperOS hook packages and made the `dex2oat` probe table-driven.
* Automatically disabled HyperOS runtime and hid HyperOS ready state on ROMs without `hyos` runtime support.
* Added caching and indexing optimizations:
  * Cached `system_server` module list across legacy and modern queries.
  * Indexed daemon modules by app ID for self-identification lookups.
  * Preloaded `libbinder` ELF in the Zygisk module's `onLoad` and released inherited cache in non-injected children.
  * Fixed Zygisk crash caused by GNU hash constant.
  * Parallelized independent binder calls in `HomeViewModel.refreshStatus()` with `coroutineScope { async { ... } }`.

#### 3. Manager UI Redesign & Features
* **Home Tab:** Rebuilt with a compact header, streamlined hero status card with 2×2 runtime tiles (Xposed, Zygisk, dex2oat, HyperOS), conditional alert banners, unified Device + quick-action card, and styled launcher prompt—while preserving the liquid glass appearance in Docked, Floating, and Buttons navigation modes.
* **Dark & Light Theme Fixes:** Fixed `GlassSurface` layering, `CreditsCard` surface colors, and `HyperOSPill` contrast (dark: `#4A3500` bg / `#FFE082` text; light: `#FFF0C2` bg / `#5C4100` text).
* **Modules & Store Tabs:** Modernized with spaced `surfaceContainer` cards, removed cluttering dividers, and added bottom padding to clear the floating nav bar.
* **Logs Tab:** Adjusted jump-button insets so they no longer overlap the floating tab bar.
* **Store Translation:** Added `StoreTranslator` to translate module names, summaries, and full README HTML (preserving markup, `<script>`, `<style>`, `<pre>`, and `<code>`) in both `RepoScreen` and `RepoDetailsScreen`.
* **System Status Screen:** Redesigned with an animated circular health-score ring, error-count pill, copy-report button, 2-column feature/runtime grid (including HyperOS runtime & scope), grouped Build/Device cards, framework toggles, and access routes card. Removed the broken "Install as an app" option.
* **Appearance Customization:** Added persisted options in `SettingsRepository` and `HomeAppearanceSheet` to change the hero card background (`primary`, `tonal`, `gradient`, `glass`) and app background (`default`, `tonal`, `gradient`, `pure`).
* **Custom Assets & Notifications:**
  * Matching splash screen and adaptive/monochrome launcher icon (`ic_covector_launcher_img.jpg`, `ic_covector_monochrome.xml`, `splash_covector_bg.jpg`).
  * Status-bar folded-ribbon notification icon (`ic_covector_notification.xml`).
  * HyperOS `miui.appIcon` override and teal accent (`#14B8A6`) on daemon notifications, with the redundant right-side `largeIcon` removed.

#### 4. Security & Reliability Audit Fixes
* `SystemServerService.attachProcess()`: Enforced `getCallingUid() == 1000 && getCallingPid() == pid`.
* `CovectorService`: Enforced `Binder.getCallingUid() == 1000` in `dispatchSystemServerContext()` and fixed `deleteModulePrefs()` to pass `targetUser`.
* `CliSocketServer`: Made `isRunning` `@Volatile`, enforced `peerCredentials.uid == 0`, used constant-time `MessageDigest.isEqual` token comparison, closed `FileInputStream` with `.use`, and cleared ancillary FDs on `log stream`.
* `CliHandler`: Escaped single quotes and rejected blank/NUL paths in `VACUUM INTO`; validated the 16-byte SQLite header and cleaned `-wal`/`-shm` files on `db restore`.
* `FileSystem.readDex()`: Switched from `available()` + single `channel.read()` to `inputStream.readBytes()`.
* `FrameworkService` & `ManagerService`: Guarded `binderDied()` removals (`processes.remove(key, this)` and `if (ManagerService.guard === this)`) and removed duplicate `ensureRegistered()`.
* `zygisk/src/main/rust/src/conn.rs`: Moved `label_lib()` after component safety / disabled / sentinel checks.
* Handled ignored `runCatching` results and cleared Rust clippy warnings.

#### 5. Dead-Code Removal & Cleanup
* Removed unused screens and components: `CanaryScreen`, `TroubleshootScreen`, `FrameworkUpdateScreen`, `FrameworkUpdateRepository`, `FrameworkInstaller`, `CanaryLayout`, `data/github/*`, `Avatar`, `CommitTimeline`, `TakePart`, `CovectorAmbienceSettings`, and associated routes/DI entries/unused strings.

#### 6. Toolchain Uplift & Clang 24 Compatibility
* Uplifted build stack to **Gradle 9.9.4**, **Kotlin 2.5.0**, **Compose BOM 2026.12.00**, and **Rust 2024**.
* Scoped `#pragma clang diagnostic ignored "-Wreturn-type"` around the `[[gnu::naked]]` x86 trampoline lambda in `external/lsplant` (`class_linker.cxx`) for **Clang 24** compatibility.
  > **Note:** That commit (`b725548`) currently lives in the local `external/lsplant` submodule. If cloning fresh on Clang 24, apply the same pragma or point `external/lsplant` to a fork containing that commit.

---

### Compatibility & Requirements

* **Android:** Android 8.1 through Android 17 Beta (tested on Xiaomi HyperOS, Android 17 / API 37, `arm64-v8a`).
* **Root:** KernelSU or Magisk with Zygisk enabled (e.g., [NeoZygisk](https://github.com/JingMatrix/NeoZygisk)).
* **Architecture:** `arm64-v8a` only in this fork.

---

### Building

```sh
./gradlew :zygisk:zipRelease --no-daemon
```

The generated module zip is written to `zygisk/release/`.

---

### Installation

1. Build or obtain the release zip (`Covector-v1.0.0-alpha-*.zip`).
2. Install it via KernelSU / Magisk (e.g., `/data/adb/ksud module install <zip>`).
3. Ensure a Zygisk implementation is active.
4. Reboot the device.
5. Open the manager from the Covector notification or dial `*#*#26832867#*#*`.

---

### Architecture Docs

Subsystem architecture notes (retained from upstream Vector) live in:
* [`daemon/README.md`](./daemon/README.md) — Root daemon, IPC, scope DB, `dex2oat` wrapper, native logcat
* [`manager/README.md`](./manager/README.md) — Parasitic Jetpack Compose manager
* [`zygisk/README.md`](./zygisk/README.md) — Zygisk injection engine & Binder relay

---

### Credits

* **Upstream Project:** Based on [Vector](https://github.com/JingMatrix/Vector) source code by **JingMatrix**.
* [LSPlant](https://github.com/JingMatrix/LSPlant) — Core ART hooking engine.
* [LSPosed](https://github.com/LSPosed/LSPosed) & [EdXposed](https://github.com/ElderDrivers/EdXposed) — Historical upstream foundations.
* [Magisk](https://github.com/topjohnwu/Magisk/) & [KernelSU](https://github.com/tiann/KernelSU) — Android root & module infrastructure.
* [Dobby](https://github.com/JingMatrix/Dobby) — Inline hooking library.
* [XposedBridge](https://github.com/rovo89/XposedBridge) — Legacy Xposed APIs.
* [xz-embedded](https://github.com/tukaani-project/xz-embedded) — Library decompression utilities.

---

### License

Covector, like upstream Vector, is licensed under the [GNU General Public License v3](http://www.gnu.org/copyleft/gpl.html).
