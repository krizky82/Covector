# Build notes (Termux, aarch64)

device build: external CI/PC

## `./gradlew :zygisk:assembleDebug --offline`
Failed (plugin cache empty, not an SDK issue):
`Plugin [id: 'com.android.library', version: '9.5.3', apply: false] was not found` (build.gradle.kts line 13).

## `./gradlew :zygisk:assembleDebug` (online, 8 min cap)
Plugins resolved; failed at configuration after 42s:
`A problem occurred configuring project ':daemon'. SDK location not found. Define a valid SDK location with an ANDROID_HOME environment variable or by setting the sdk.dir ... local.properties`

Blocker: no Android SDK/NDK/CMake for an aarch64-linux host on this device (none installed; system packages not installed per task rules). Native/APK builds must run on external CI or a PC.

## Host tests (work on-device)
`bash zygisk/src/test/run.sh` builds each `zygisk/src/test/*_test.cpp` with Termux clang++ 21 (-std=c++23) and runs them. Exit code = number of failures.

## Sample module
`bash samples/hyos-native-init-logger/build.sh` syntax-checks and builds a host `.so` with Termux clang (stub `<android/log.h>`); set `CLANG=<ndk>/aarch64-linux-android34-clang` for the arm64 library. Host suites: `bash zygisk/src/test/run.sh`, `bash daemon/src/test-host/run.sh`.

## Native build in Termux with the official NDK r31 beta 1 (works, arm64 host)
`https://dl.google.com/android/repository/android-ndk-r31-beta1-linux-arm64.zip` (687,475,634 bytes; sha1 be1d2d5505fcee614bb81e43b77abf06b8751be3 as downloaded). Its host tools run directly in Termux (musl-built, no glibc-runner needed). Needed tweaks:
- `ln -s linux-arm64/sysroot <ndk>/toolchains/llvm/prebuilt/sysroot` (Termux cmake reports host "Android", so the toolchain file leaves the host tag empty) and pass `-DCMAKE_ANDROID_NDK_TOOLCHAIN_HOST_TAG=linux-arm64 -DANDROID_HOST_TAG=linux-arm64`.
- `git submodule update --init --recursive --depth 1 external/{dobby,fmt,lsplant,lsplt,xz-embedded}`.
- Gradle-supplied defines go in CMAKE_C_FLAGS/CMAKE_CXX_FLAGS: `-DVERSION_CODE=1 -DVERSION_NAME="\"dev\"" -DPHMAP_HAVE_SSE2=0 -DPHMAP_HAVE_SSSE3=0 -DINJECTED_PACKAGE_NAME="\"com.android.shell\"" -DINJECTED_PACKAGE_UID=2000 -DMANAGER_PACKAGE_NAME="\"org.matrix.vector.manager\""`.
- `cmake -G Ninja -S zygisk/src/main/cpp -B out -DCMAKE_TOOLCHAIN_FILE=<ndk>/build/cmake/android.toolchain.cmake -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static -DVECTOR_ROOT=$PWD -DCMAKE_BUILD_TYPE=Release -DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384 ...; ninja zygisk`.
Result: `libzygisk.so` (arm64, Release+-g, 20 MB unstripped) links; exports `zygisk_module_entry`, `zn_module`, `zn_companion_module`; NEEDED = liblog, libz, libm, libdl, libc only. Not run on a device. Daemon/manager (Kotlin/AGP) not built here yet.

## Full module zip in Termux (works): `./gradlew :zygisk:zipDebug`
Result: `zygisk/release/Vector-vcanary-3120-1-Debug.zip` (35 MB: daemon.apk, manager.apk, libzygisk.so arm64 only, zn_modules.txt, ...). Built on-device; not installed or run. This build is arm64-only: the Rust companion and the HyperOS runtime have no 32-bit/x86 targets.
SDK assembled by hand at `~/android-sdk-vector` (no sdkmanager, no licence prompts; packages downloaded from dl.google.com):
- `platforms/android-37.2` from `platform-37.2_r02.zip` + a hand-written `package.xml` (the zip has none; AGP ignores a platform without it).
- `build-tools/37.0.0` from `build-tools_r37_linux.zip`; replace the x86 binaries `aapt2 aapt zipalign aidl` with symlinks to the Termux packages (`pkg install aidl aapt aapt2 zipalign d8 apksigner`).
- `ndk/30.0.16248370/` = symlinks to NDK r31 beta1 entries plus a written `source.properties` (`Pkg.Revision = 30.0.16248370`).
- In the NDK dir make `toolchains/llvm/prebuilt/<each entry of linux-arm64>` symlinks and `prebuilt/linux-x86_64 -> linux-arm64` (AGP/Termux-CMake leave the host tag empty; the strip task asks for linux-x86_64).
- `local.properties`: `sdk.dir=$HOME/android-sdk-vector`; run with `ANDROID_HOME=$HOME/android-sdk-vector ./gradlew :zygisk:zipDebug -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2`.
- `git submodule update --init --recursive --depth 1` first. Note $TMPDIR gets wiped during long builds; keep logs elsewhere.

## Rust companion (arm64 only)

The HyperOS root companion lives in `zygisk/src/main/rust` (crate `vector_hyos_companion`, one
dependency: `libc`, pinned by the committed `Cargo.lock`). CMake runs `cargo build --locked --release
--target aarch64-linux-android` for the `arm64-v8a` ABI and links the staticlib whole-archive into
`libzygisk.so`, which then exports `zn_companion_module`. Other ABIs build without it (the HyperOS
runtime is arm64-only).

- Needs `cargo`/`rustc` with the `aarch64-linux-android` std on PATH (Termux: `pkg install rust`).
- `--offline` is chosen automatically when `libc` is already in `$CARGO_HOME/registry` (or
  `~/.cargo/registry`); otherwise CMake lets cargo fetch it. Override with
  `-DVECTOR_CARGO_OFFLINE=ON|OFF`.
- Unit and connection tests: `cd zygisk/src/main/rust && cargo test` (host = device, no emulator).
