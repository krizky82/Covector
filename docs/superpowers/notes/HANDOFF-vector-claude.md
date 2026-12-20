# Handoff — Covector Framework work (2026-12-19)

## Scope and environment

- Project: `/data/data/com.termux/files/home/work/vector-src` (Vector Framework, JingMatrix LSPosed fork).
- Branch: `feat/zn-api-hyos-runtime`; upstream base `7afa2b8`, HEAD `f6645ec`. All work below is **uncommitted** on top of that (42 modified files; `.superpowers/` untracked — do not delete without asking).
- Device access: use `rish -c '…'` only. Do **not** use `adb` (daemon intentionally off). Temporary files go under `/data/local/tmp/test`.
- Root manager: KernelSU `ksud 4.2.0-rc3` at `/data/adb/ksud`. Module id `zygisk_covector`. Device runs Android 17, arm64 only.
- Build: `./gradlew :zygisk:zipDebug` with `ANDROID_HOME=$HOME/android-sdk-vector` and `-Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`.

## Current installed state

- Final build built and installed with `/data/adb/ksud module install …/zygisk/release/Vector-vcanary-3120-1-Debug.zip`, then rebooted. Active (not just staged).
- Per-install token: read from `/data/adb/modules/zygisk_covector/.token` (mode 0600). **It changes on every install** — do not hardcode it. Current value at handoff: `w5wcfrsg7durnfv4955b5rgbq7o31a3k`.
- The state root is now the bare token `/data/adb/<token>` (no "vector" directory name); both it and the cache dir are registered with KernelSU SusFS at boot via `service.sh` so unmounted app processes cannot see them. Legacy `/data/adb/vector` is removed on install/uninstall.
- Verified after reboot: `sys.boot_completed=1`, dex2oat bind mount (wrapper/target inode equal), `dalvik.vm.dex2oat-flags` empty, zero SELinux denials for the ELF cache, single per-install state dir and cache dir, cache dir `0755` + `u:object_r:xposed_data:s0`, 2,214,752-byte cached libart debug image, HyperOS server on `/data/adb/<token>/s`.

## What was done

### 1. Read-only security/latency audits
Initial audit covered Rust companion, Kotlin daemon, C++ loader, build, docs. Findings drove the work below. No secrets or keys were ever committed.

### 2. Functional and correctness fixes
- Native-only modules (only `native_init.list`, no Java entry/DEX) are now detected by the manager and loadable by the daemon; `FileSystem.loadModule` gained a `MODERN_NATIVE` strategy.
- `ConfigCache.getModuleZip` reuses one open `ZipFile` for module detection and static-scope reading; closes it in failure paths.
- `HyosModules.openLibrary` re-validates APK offset/size against the fd actually opened; `appInfoCache` key now includes the APK path; snapshot validity uses follow-based stat semantics to match Rust `scope.rs`; known-invalid snapshots are rewritten immediately; KDoc corrected.
- `HyosProtocol` token is configured from the patched native library at daemon startup; if it is unavailable/invalid the HyperOS server is **not** started (previously it silently listened on the placeholder path).
- Rust: daemon socket peer must be uid 0; received fds must be regular files; checked `cmsg_len`; CLOEXEC/owned pidfd; `pidfd_open` flags fixed to `0` (the previous `0x80000000` returns EINVAL — verified on device); `kill_verified` falls back to `kill_fn` on signal failure; `recovered` flag only set after successful kill; watcher slot is RAII-managed; early-death strikes cleared after our own hung-init kill.
- C++: overflow-safe APK range check, validated package component in linker namespace, UTF-8 validation aligned across C++/Rust/Kotlin (embedded NUL now legal on the wire), `waitpid` EINTR loop, exact dex2oat mount-target allowlist checked on both mount and unmount.

### 3. dex2oat wrapper mount
Mount had been failing because the Java daemon runs with euid 1000 (caps cleared). The fork child now calls `seteuid(0)` before `setns`/`mount`, and `doMountNative` returns a `jboolean` based on the child's exit status. Kotlin trusts that result instead of re-statting the target (path-redirection modules can hide a successful mount). Verified working.

### 4. Stealth / per-install artifacts
One install-time secret (placeholder `5291374ceda0aef7c5d86cd2a4f6a3ac`) is patched by `customize.sh` into `daemon.apk`, `libzygisk.so`, and `dex2oat64`. It drives:
- HyperOS socket/state path, log tag, linker namespace prefix, memfd/ashmem names, daemon process name (`v` + 11 token chars), and the ELF cache directory.
- Generic log tags (`sys`) replace `VectorNative`/`VectorNativeDaemon`/`VectorHyos` and identifying thread names.
- JDWP options and the world-writable `/data/local/tmp/daemon.apk` override were removed from the `daemon` launcher.
- `.gitignore` now ignores `*.jks`/`*.keystore`/`key.jks`.
- Stale per-install dirs under `/data/adb` (marked `.vector`) and `/data/misc` are cleaned on install and by `service.sh`.
- `uninstall.sh` removes this install's token-named state/cache.

### 5. Latency work
- System-service and binder polling steps reduced from 1000 ms to 100 ms (logging once per second).
- `Dex2OatServer.start()` moved off the main thread to `Dispatchers.IO`.
- ELF `.gnu_debugdata` cache: decompressed once, stored as `<token-named>/elf/<hash>.bin` with a validated header; subsequent processes load from file. Cache dir is `0755` root-writable (apps can read, not poison), labeled `xposed_data`; `service.sh` re-applies the label with `chcon -R` for the first 2 minutes because `restorecon` resets it at boot.
- Public ELF parsing is now bounds-checked (section headers, string table, hash tables) so a poisoned cache cannot cause OOB reads.
- Native-only module metadata no longer reopens the same APK three times per rebuild.

## Build / install / test commands

```bash
# Build
cd /data/data/com.termux/files/home/work/vector-src
ANDROID_HOME=$HOME/android-sdk-vector ./gradlew :zygisk:zipDebug \
  -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2 --console=plain

# Install (stages to modules_update; reboot to activate)
rish -c '/data/adb/ksud module install /data/data/com.termux/files/home/work/vector-src/zygisk/release/Vector-vcanary-3120-1-Debug.zip'
rish -c 'reboot'

# Host tests
cd zygisk/src/main/rust && cargo check --offline --all-targets
cd zygisk/src/test && bash run.sh
cd ../../../.. && bash daemon/src/test-host/run.sh
bash -n zygisk/module/customize.sh && bash -n zygisk/module/service.sh && bash -n zygisk/module/daemon
git diff --check
```

All of the above passed at handoff. Rust `cargo test` cannot link on this host because `-llog` is Android-only; it is intended to run on device.

## Known gaps / unverified

- `docs/superpowers/notes/milestone1.md` still has blank `Result:` fields from the original plan; many on-device assumptions there were never formally recorded, though the paths touched above have been exercised.
- The non-whole-archive Rust link option in `zygisk/src/main/cpp/CMakeLists.txt` (`VECTOR_RUST_WHOLE_ARCHIVE=OFF`) is untested on device.
- KernelSU compatibility of `allow * xposed_data {file dir} *` and `chcon` in `service.sh` was observed working on this device, not on other ROMs.
- Token discoverability from an app's own linker namespace (relevant to cache poisoning) was mitigated structurally (dir not app-writable + bounds checks), not measured.
- Support is intentionally arm64-only and `minSdk` remains 27; changing either was evaluated and rejected as no latency win for this device.
- No commit was made. Review `git diff` before committing; do not stage `.superpowers/` without checking with the user first.
