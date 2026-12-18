#!/data/data/com.termux/files/usr/bin/bash
# Packages the probe as a signed APK (Termux: aapt2, zip, zipalign, apksigner, keytool) from
# out/lib/arm64-v8a/libhyos_probe.so (see README for the NDK compile line).
set -euo pipefail
cd "$(dirname "$0")"
ANDROID_JAR="${ANDROID_JAR:-$HOME/android-sdk-vector/platforms/android-37/android.jar}"
W=$(mktemp -d "$HOME/hyos-probe-apk.XXXXXX")
trap 'rm -rf "$W"' EXIT
cat > "$W/AndroidManifest.xml" <<'M'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="aaa.hyos.probe">
    <application android:label="HyOS timing probe" />
</manifest>
M
aapt2 link -o "$W/base.apk" --manifest "$W/AndroidManifest.xml" -I "$ANDROID_JAR" --min-sdk-version 30 --target-sdk-version 36
mkdir -p "$W/pkg/META-INF/xposed" "$W/pkg/lib/arm64-v8a"
printf 'minApiVersion=102\ntargetApiVersion=102\nstaticScope=true\n' > "$W/pkg/META-INF/xposed/module.prop"
printf 'com.miui.home\n' > "$W/pkg/META-INF/xposed/scope.list"
printf 'p.P\n' > "$W/pkg/META-INF/xposed/java_init.list"
printf 'libhyos_probe.so\n' > "$W/pkg/META-INF/xposed/native_init.list"
cp out/lib/arm64-v8a/libhyos_probe.so "$W/pkg/lib/arm64-v8a/"
cp out/dex/classes.dex "$W/pkg/classes.dex"
(cd "$W/pkg" && zip -qr -X "$W/base.apk" META-INF classes.dex && zip -qr -X -0 "$W/base.apk" lib)  # libs stored: loaders may map them straight from the APK
zipalign -f -p 4 "$W/base.apk" "$W/aligned.apk"
KS="$HOME/.hyos-probe.keystore"
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass probe123 -keypass probe123 -alias probe -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=hyos probe" >/dev/null 2>&1
apksigner sign --ks "$KS" --ks-pass pass:probe123 --key-pass pass:probe123 --out out/hyos-probe.apk "$W/aligned.apk"
apksigner verify out/hyos-probe.apk && ls -l out/hyos-probe.apk
