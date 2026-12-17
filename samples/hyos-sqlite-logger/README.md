# hyos-sqlite-logger

Sample Vector HyperOS native module. Hooks `sqlite3_open_v2` in `libsqlite3.so` and logs the
database path and package (logcat tag `VectorHyos`).

## Build the library (Termux or any clang)

    ./build.sh

Produces `out/lib/arm64-v8a/libvxh_module.so` and checks it exports only `vxh_module_init`.

## Package into an APK (machine with the Android SDK; this device has none)

Set `SDK=<sdk>/platforms/android-34/android.jar` and `BT=<sdk>/build-tools/<version>`.

1. Link the manifest:
   `$BT/aapt2 link -o base.apk -I $SDK --manifest AndroidManifest.xml`
2. Add the lib (path inside the zip must be exact, stored uncompressed):
   `mkdir -p stage && cp -r out/lib stage/ && (cd stage && zip -0 -r ../base.apk lib/arm64-v8a/libvxh_module.so)`
3. Align:
   `$BT/zipalign -f -p 4 base.apk aligned.apk`
4. Sign:
   `$BT/apksigner sign --ks <keystore> --out hyos-sqlite-logger.apk aligned.apk`
   (create a test key with `keytool -genkeypair -keystore test.jks -alias k -keyalg RSA -keysize 2048 -validity 10000`)

Then install it, enable it in the Vector manager and scope it to `com.miui.weather2`.
