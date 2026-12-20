# hyos-native-init-logger

An ordinary Xposed module (libxposed API 102) that also ships a native library using the libxposed
`native_init` contract. Vector loads that library into HyperOS (`hyos_spawner`) apps the module is
scoped to, where there is no ART and no Java side.

## APK layout

- `module.prop` (xposed metadata, api 102) and `META-INF/xposed/scope.list` (e.g. `com.miui.weather2`)
- `META-INF/xposed/native_init.list` containing `libhyos_logger.so` (legacy: `assets/native_init`)
- `lib/arm64-v8a/libhyos_logger.so`
- Java entry (`META-INF/xposed/java_init.list`) is optional; it is not used in HyperOS apps.

## Contract

The library exports `NativeOnModuleLoaded native_init(const NativeAPIEntries*)`. `entries->version` is 2,
`hookFunc(func, replace, &backup)` returns 0 on success. The returned callback gets `(name, handle)` for
every library the app has loaded (already loaded ones are replayed, best effort: see below) and each later `dlopen`. This
sample now hooks Rust `on_log_message` in `libweather_app.so` (Xiaomi weather) and logs under tag
`HyosRustHook`. The app maps that library into another linker namespace before the replay callback
sees it, so the sample finds the mapping in `/proc/self/maps` and hooks a version-specific static
offset. That offset is only valid for the device this was built on; a real module must resolve it per
version.

## Build

`bash build.sh` compiles with Termux clang (host syntax check and host `.so` with a stub log header) and
checks that only `native_init` is exported. Set `CLANG=<ndk>/aarch64-linux-android34-clang` for the
real arm64 library in `out/lib/arm64-v8a/`. Packaging/signing the APK needs an Android SDK machine.

## Limitations

- The replay of already-loaded libraries uses `dlopen(path, RTLD_NOLOAD)`, so libs in other linker
  namespaces (e.g. `libapp.so`, `libapp_launcher.so`) may be missed.
- Dependency libs bundled in the APK (e.g. `libc++_shared.so`) are not loadable: the module lib is
  loaded by fd without an APK lib search path, so `dlopen` fails cleanly (the loader still reports done).
  Link the C++ runtime statically and bundle no other shared libs.
- Only lib names ending in `.so` are accepted in `native_init.list` (Vector accepts any suffix).
