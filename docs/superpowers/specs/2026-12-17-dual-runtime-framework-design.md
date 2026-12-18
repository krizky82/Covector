# Vector dual-runtime framework: Xposed + HyperOS native runtime

> **Superseded by the 2026-12-18 native_init rework** (docs/superpowers/plans/2026-12-18-native-init-hyos-runtime.md)
> for the vxh parts: the `vxh_api`/`vxh_module_init` SDK, `libvxh_module.so`, the `vector.hyos.module` flag and
> the `modules.runtime` column no longer exist. HyperOS modules are now ordinary Xposed modules declaring
> `native_init` libs. The text below is kept unchanged as history.

Status: draft for builder check. Supersedes the archived short design in `docs/superpowers/archive/`
(its Xposed-into-HyperOS idea was disproved, see Findings).

## Intent and why
The owner wants an LSPosed-like *platform* (modules, per-app scope, one manager), not a single-purpose
hook. It must (a) keep running existing Xposed modules in normal Java apps, and (b) offer the same
kind of platform for apps run by Xiaomi's HyperOS Rust runtime (`hyos_spawner`), where Xposed cannot
work. Built on Vector (JingMatrix/Vector, an LSPosed fork) so the Xposed side is unchanged.

## Findings that shaped this (verified on the owner's device, HyperOS 4, 2026-12-17)
- Apps forked by `hyos_spawner` (com.miui.home, weather2, gallery) have no ART/JavaVM (0 libart/vdex/oat
  maps; stock binary has no JNI_CreateJavaVM). Upstream Zygisk Next docs say the same. Xposed/Java
  injection there is impossible. Confirmed live: weather2 in a module's scope got no injection.
- `hyos_spawner` itself is a 189 KB, symbol-less launcher. App logic is in per-app libs in the APK:
  weather2 loads `libapp.so` (Dart AOT), `libhyper_os_flutter.so`, `libweather_app.so` (Rust),
  `libsqlite3.so`, `libmglnative.so`. These are the hook targets (not hyos_spawner).
- The owner's provider (ReZygisk + native ZN loader, ~/zygisk-merge/ReZygisk, branch zn-handoff) fires
  `onAppSpecialized(process, package, se_info)` in each HyperOS app and implements pltHook, inlineHook,
  symbol resolver, companion connect. It runs LSPosed's ZN entry too; LSPosed calls `connectCompanion`
  in every HyperOS app (purpose unknown).
- Vector's daemon already has a scope DB (tables modules/scope/auto_include/configs, Database.kt) and a
  unix-socket server for its CLI (env/CliSocketServer.kt) to model a bridge on.
- Java apps reach the daemon via binder through system_server; HyperOS apps cannot (no Java).

## Goals
1. One `libzygisk.so`: Zygisk entry (existing, unchanged behavior) + exported `zn_module` registering a
   HyperOS `onAppSpecialized` handler.
2. HyperOS native modules: shipped as APKs (like Xposed modules), carrying a native lib per ABI and a
   manifest flag marking them HyperOS modules. Installed, enabled and scoped in the existing Vector manager
   and scope DB (same tables; runtime kind distinguishes them).
3. A daemon-side socket endpoint for HyperOS apps: given (package, uid/user), returns the enabled modules
   scoped to it (lib path + per-module config). Reached from the ZN entry via `connectCompanion`
   (companion bridges to the daemon socket) or directly; the builder picks, provided the app-side
   path is short and never blocks app start for long.
4. A loader in the ZN entry that dlopens each module lib in the scoped app and calls its init with a
   small API. Module SDK (header + doc): `hookSymbol(lib, sym, repl, &orig)`, `hookOffset(lib, off, ...)`,
   `onLibLoaded(libname, cb)` (apps load libs late; implemented by hooking dlopen), `log`, `getConfig`.
5. Crash safety: a crash in a HyperOS app attributable to module load/init writes a per-(package,module)
   disable marker the loader honors; `com.miui.home` must never be bootlooped by a module.
6. Milestone 1: one sample HyperOS module (hooks one function in one app, logs) loads in weather2 with
   scope read from the daemon.

## Non-goals / anti-goals
- No Java/ART hooking in HyperOS apps; no Xposed API there. No Dart-level hooking. No scripting engine
  (possible later module). No change to Xposed behavior in Java apps; no double injection.
- Anti-goal: a module or loader bug that stops HyperOS apps (esp. launcher) from starting.
- Do not decompile or copy Zygisk Next (closed) or LSPosed's obfuscated build; only the public
  `zygisk_next_api.h` and observed behavior.

## Constraints
- Public API only: `zygisk_next_api.h` (copy exists in ReZygisk loader/src/include).
- Must work on owner's ReZygisk build; real Zygisk Next compatibility is unverified (assume same API).
- `onAppSpecialized` runs post-fork: avoid thread creation, heavy allocation, inherited locks.
- Scope DB semantics (rows keyed by package name, survive uninstall) stay as is.
- Device access via `rish -c`; test files in /data/local/tmp/test; no adb. Commit only when asked.

## Approaches considered
- Module format: (1) native .so SDK modules, (2) embedded scripting (QuickJS), (3) native first with scripting
  later. Picked 3: native modules in v1.
- Entry: separate ZN-only loader module vs. same `libzygisk.so`. Picked same .so (one artifact, shared code).
- Manager: new WebUI vs. existing Vector manager. Picked existing manager + scope DB (one place for both
  runtimes).
- Daemon access from HyperOS apps: companion bridge vs. direct socket. Left to builder (Goal 3).

## Decided by owner / by me
- Owner: both runtimes in one framework; native first; Xposed compat required.
- My calls (owner saw and accepted in conversation): APK packaging, reuse scope DB, crash-disable markers,
  late-lib watcher via dlopen hook, loader in C/C++ inside zygisk module.

## Left to the builder
- Exact manifest flag name and APK lib layout; DB schema extension (kind column vs separate table).
- Socket protocol and auth (caller identity via SO_PEERCRED; must not let an app request another app's modules).
- How the manager UI shows runtime kind; how config is stored and delivered.
- Hooking details per ABI (arm64 required; arm32 optional), SDK header shape and versioning.
- Test strategy: host tests for protocol/scope; on-device milestone-1 check.

## Resolved after builder check (2026-12-17)
Answered by the project or device:
- Hook primitives: `inlineHook`/`inlineUnhook`/`pltHook`/resolver are in the PUBLIC `zygisk_next_api.h`
  (inlineHook: one hook per address, returns ZN_SUCCESS/ZN_FAILED). The SDK wraps them; no private engine needed.
- Vector does not export `zn_module` today (grep). Multiple modules may register for HyperOS callbacks
  (owner's provider allows up to 4); LSPosed's ZN entry coexists. "No double injection" = the new ZN entry never
  handles a process the Zygisk entry handled (HyperOS apps have no ART, so the sets are disjoint).
- App domain: weather2 runs as `u:r:untrusted_app_34:s0:c...`, so it cannot connect to a root daemon socket.
  Companion is therefore the path: owner's provider has a "companion broker" and root companion processes
  (e.g. `zygiskd64-zygisk_lsposed`, uid root). Goal 3 narrows to: ZN entry -> `connectCompanion` -> companion
  (root) -> daemon socket. The daemon bridge lives in the companion, not in the app.
Decided by me (marked as my calls; owner may override):
- Module lib delivery: the companion extracts the module's `.so` from the APK and passes an fd over the
  companion socket; the loader uses `android_dlopen_ext(ANDROID_DLEXT_USE_LIBRARY_FD)`. This is the same
  technique the owner's ZN loader already uses (zn_loader.c). Milestone 1 must prove it on-device in weather2.
- Daemon/companion unreachable (early boot, daemon down): fail open: load no modules, app starts unmodified.
  No cached snapshot in v1.
- Crash safety mechanism: the companion writes a "loading" sentinel (package+module) before sending a lib and the
  loader clears it after the module's init returns; a leftover sentinel at next start disables that module for that
  package. Additionally the companion marks all of a package's modules disabled if the process dies by SIGSEGV/SIGABRT
  within 10 s of start. Re-enabling is manual in the manager. Hook-time crashes after 10 s are not auto-handled in v1.
- Milestone-1 target: hook `sqlite3_open_v2` (exported by weather2's `libsqlite3.so`) and log the path; offset
  hooking and `libweather_app.so` come after.
- Identity: match on (package_name, user_id = uid / 100000); isolated processes are not targets; `process_name`
  with a `:suffix` matches its package.
Needs owner: nothing outstanding.
