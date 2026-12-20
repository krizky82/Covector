# Hand-off: Vector HyperOS runtime work vs. the Zygisk / ZN provider

> **Update 2026-12-18:** the vxh SDK (`vxh_api`, `vxh_module_init`, `libvxh_module.so`, `vector.hyos.module`,
> `modules.runtime`) described below was replaced by the libxposed `native_init` contract. HyperOS-scoped
> ordinary Xposed modules ship `META-INF/xposed/native_init.list` (or `assets/native_init`) libs; the loader
> calls `native_init(const NativeAPIEntries*{version=2,hookFunc,unhookFunc})` and delivers the returned
> `NativeOnModuleLoaded` callback for already-loaded libs (replay) and later dlopens. See
> docs/superpowers/plans/2026-12-18-native-init-hyos-runtime.md. Sections that mention the old SDK are historical.

Written 2026-12-17 for whoever assesses the provider side (ReZygisk + ZNNext, ~/zygisk-merge) in another
project. Source of this note: the Vector feature branch `feat/zn-api-hyos-runtime`
(repo clone ~/work/vector-src; design in docs/superpowers/specs/2026-12-17-dual-runtime-framework-design.md).

IMPORTANT HONESTY NOTE: nothing from this feature has run on the device yet. Nothing was observed "broken"
by the provider. Everything under "Unverified" is an assumption the Vector code makes about the provider that
a device test must settle. "Verified" items were observed on the device or read directly in source.

## Verified
1. The installed provider is NOT the same as the source tree in ~/zygisk-merge/ReZygisk.
   - Installed: module `rezygisk-zn`, "v1.0.0 (515-333d423-release) + ZN", description says "pure-Rust daemon,
     native Zygisk Next API v4 loader, HyperOS runtime". Device log tags: `zygisk-zn64`.
   - Its log shows: `hyos: PLT hooked fork`, `PLT hooked selinux_android_setcontext`, `inline hooked
     pthread_setname_np`, `companion broker up`, `zn-loader: direct companion 'zygisk_lsposed' -> fd=6`.
   - The C tree (branch zn-handoff, 17 uncommitted files) differs: loader/src/injector/hyos_runtime.c uses
     pthread_atfork + an inline hook of selinux_android_setcontext (no PLT hook of fork, no pthread_setname_np
     hook), and zn_loader.c:251 `connectCompanion` is a stub: "not implemented in this phase" (returns -1).
   - ACTION: find which source tree produced the installed build and review THAT one. Vector's companion
     path needs a working `connectCompanion` (the installed build appears to have it).
2. HyperOS runtime apps (com.miui.home, weather2, gallery) are launched by /system_ext/bin/hyos_spawner and
   have NO ART: 0 libart/vdex/oat/dalvik maps; the stock binary has no JNI_CreateJavaVM string. Upstream
   Zygisk Next docs (ZygiskNext/docs/hyos_runtime.md) say the same. No provider can give them Java/Xposed.
   Confirmed live: weather2 scoped to a module got no injection. Apps are Flutter + Rust
   (libapp.so, libhyper_os_flutter.so, libweather_app.so, libsqlite3.so in the APK lib dir).
3. The provider's `onAppSpecialized` fires correctly: `hyos: app specialized process=com.miui.weather2
   package=... se_info=...`. weather2's SELinux domain is `u:r:untrusted_app_34:s0:c...`.
4. LSPosed (v2.2.2, 7954) on this phone exports zn_module and zn_companion_module; its ZN entry calls
   getRuntime() and tests for type 1 (HyperOS) and connects to its companion in every HyperOS app.
   Its purpose there is unknown (code is obfuscated; not reverse engineered, by decision).
5. `zn_modules.txt` grammar used by Vector (matches inject_zn.c parser): `path=/system_ext/bin/hyos_spawner
   companion zygisk/arm64-v8a.so` (the last token is the library; `companion` is a flag).
6. Per earlier session notes (not re-read now): the C tree's symbolLookup does not populate the `size`
   out-parameter. Vector's native host treats size 0 as "unknown" and proceeds with a warning, so the
   "linker function too small to inline hook" guard is effectively OFF on this provider.

## Unverified assumptions Vector makes about the provider (settle on a device, in this order)
1. `connectCompanion(handle)` called from `onAppSpecialized` returns a connected stream whose SO_PEERCRED
   reports the APP's uid and pid (companion identity check depends on it). If the provider proxies the
   connection through its own socket, every request gets an empty reply (fails open, feature does nothing).
2. The app's uid/SELinux context are already applied when `onAppSpecialized` / `connectCompanion` run
   (doc says so).
3. Ownership of the fd passed to `onModuleConnected`: Vector's companion closes it itself on a detached
   thread (header says the module closes it). Provider must not close/reuse it after the call returns.
4. Thread model: a reviewer reported (from ZNNext daemon/src/companion.rs, not re-read by me) that
   `onModuleConnected` is invoked synchronously in one poll loop per hyos_spawner. Vector's companion
   returns immediately and works on its own thread; if the provider uses one thread per connection instead,
   nothing breaks.
5. `inlineHook` writes `*original` BEFORE the hook goes live (Vector hooks linker64 `__loader_dlopen` /
   `__loader_android_dlopen_ext`; a concurrent dlopen with a null original would be a null call; Vector
   guards it by returning nullptr and logging once). `inlineHook` on linker code is accepted. One hook per
   address: if LSPosed's ZN entry hooks the same address the second install fails (Vector logs, no crash).
6. `newSymbolResolver(path, base)` accepts the `<apk>!/lib/arm64-v8a/lib.so` style name that
   dl_iterate_phdr reports for libs loaded straight from an APK (Vector falls back to failing the hook,
   not crashing; a basename-path fallback is a possible improvement).
7. SELinux: (a) companion (root, provider domain) can connect() to /data/adb/vector/hyos/hyos.sock,
   read /proc/<pid>/status of an app and kill() it; (b) the daemon-created memfd can be mapped executable by
   untrusted_app_34 (otherwise Vector copies it into an app-side memfd; that copy needs the same right).
   Expect AVC denials; capture them (logcat in the same rish call).
8. The root companion process loads the same libzygisk.so that holds Vector's Zygisk entry: confirm its
   global constructors (native/lsplant/dobby) are harmless there and in hyos_spawner.
9. The daemon (Kotlin, root) later calls seteuid(1000); confirm the listener thread keeps root and the
   hyos dir ends up root 0700.

10. (native_init rework) bionic with `ANDROID_DLEXT_USE_LIBRARY_FD` may report the fd-loaded module lib under a
    `/memfd:...` name instead of `/vxh/<pkg>/<lib>`: verify the names callbacks receive.
11. `HostInstallLoaderHooks` through the ZN symbol resolver on linker64: check the size/null-orig guards.
12. Replaying already-loaded libs to the callback is an extension beyond Vector's Java-process semantics.
13. HyperLight's native source is not public; compatibility is verified only on-device.
14. Do not scope `com.miui.home` before the weather2 milestone passes (docs/superpowers/notes/milestone1.md).

## Things in the provider worth assessing regardless of Vector
- Source/binary drift (Verified 1): the tree under review does not describe the installed behavior.
- `connectCompanion`, `forEachSymbols` stubs in the C tree's zn_loader.c ("not implemented in this phase").
- The provider has no cap on concurrent companion connections that Vector can rely on; Vector adds its own
  (32 total, 4 per uid) and kills an app whose module init hangs >10 s (disables the module first).
- Phase notes in memory file rezygisk-znnext-merge.md describe the C tree's phases; reconcile with the
  installed Rust-daemon build.

## Where the Vector side lives (for cross-reading)
- zygisk/src/main/cpp/hyos/{zn_entry,protocol,loader,native_host}.cpp, native_abi.h
- The root companion is now Rust: `zygisk/src/main/rust/src/` (`ffi.rs`, `conn.rs`, `protocol.rs`,
  `scope.rs`, `state.rs`, `sys.rs`), linked as a staticlib into `libzygisk.so`. The old
  `hyos/companion.cpp` was removed in commit f6645ec; the wire magic is `VXH2`, not `VXH1`.
- daemon/.../env/HyosSocketServer.kt, data/{HyosModules,HyosSelection,HyosDisabledMarkers,ModuleDatabase}.kt
- Device-test checklist: docs/superpowers/notes/milestone1.md

## Known module limitations
- Module-bundled dependency libs (e.g. `libc++_shared.so` in the APK) are not loadable: the module lib is
  loaded by fd without an APK lib search path, so `dlopen` fails cleanly and kDone is still sent.
- Replay of already-loaded libs (`dlopen(path, RTLD_NOLOAD)`) is limited by linker namespace and leaves
  unreleased refs. Only `.so`-suffixed names are accepted from native_init.list (Vector matches any suffix).
