# hyos-timing-probe

A native_init module (libxposed API 102 layout) that logs, under tag `HyosProbe`, how many ms after
the process was created its `native_init` ran. The same APK works under any runtime implementing the
contract, so the numbers compare runtimes (Vector vs. LSPosed) on the same device and app.

Build: compile `probe.c` with the NDK (see the clang line in the commit notes: `--target=aarch64-linux-android34`,
`-shared -fPIC -O2 -fvisibility=hidden -llog`) into `out/lib/arm64-v8a/libhyos_probe.so`, then `./build-apk.sh`
(Termux: aapt2, zip, zipalign, apksigner, keytool; signs with a throwaway keystore in `$HOME`).

Use: install `out/hyos-probe.apk`, enable it in the manager and scope it to `com.miui.home`, restart the app, read
`logcat -s HyosProbe`. Timer resolution is one clock tick (10 ms), so compare medians over several launches.
