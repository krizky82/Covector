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
