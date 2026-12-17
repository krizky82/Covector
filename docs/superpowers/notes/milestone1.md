# Milestone 1: on-device test (weather2, sqlite3_open_v2)

Template. Leave result fields blank until run. Needs user go-ahead before any device step.
All device access via `rish -c '<cmd>'`; temp files in `/data/local/tmp/test`.

Environment: device ______  build ______  Vector zip ______  sample APK ______  date ______

## 1. Build and host check
- [ ] `samples/hyos-sqlite-logger/build.sh` prints "OK: only vxh_module_init exported". Result: ______
- [ ] Sample APK packaged per its README (needs Android SDK machine). Result: ______

## 2. Install and scope
- [ ] Vector zip installed via the user's normal flow, rebooted. Result: ______
- [ ] Sample APK installed; shows as HyperOS module in manager. Result: ______
- [ ] Module enabled and scoped to `com.miui.weather2`. Result: ______

## 3. Run
- [ ] `am force-stop com.miui.weather2`, then launch it. Result: ______
- [ ] One rish call: `logcat -d` (capture to `/data/local/tmp/test/m1.log`), pid of weather2, `cat /proc/<pid>/maps | grep vxh`. Result: ______

Expected log lines (tag `VectorHyos` / Vector loader):
- [ ] loader line for weather2 (uid matched, companion connected): ______
- [ ] `sqlite-logger init` : ______
- [ ] `hook sqlite3_open_v2 base=... rc=0` : ______
- [ ] `sqlite3_open_v2: open_v2(<path>) pkg=com.miui.weather2` (one or more): ______
- [ ] `/proc/<pid>/maps` shows libvxh_module.so (or memfd mapping): ______
- [ ] weather2 behaves normally (no crash, UI loads): ______

## 4. SELinux denials
- [ ] `logcat -d | grep -i avc` and `dmesg | grep avc` (untrusted_app_34, zygote/zygiskd, daemon socket, memfd exec): ______
- [ ] If `dlopen` fails under `untrusted_app_34`: STOP and report the exact denial: ______

## 5. Crash-safety variant
- [ ] Build variant whose `vxh_module_init` faults (e.g. null write). Result: ______
- [ ] Relaunch weather2 twice (force-stop between). Result: ______
- [ ] Expected: module auto-disabled for weather2, weather2 starts normally: ______
- [ ] `/data/adb/vector/hyos/disabled/com.miui.weather2/<moduleId>` exists: ______
- [ ] Re-enable = toggle the module off and on in the manager; the marker above is deleted and the module loads into weather2 again: ______
- [ ] Hang variant (`vxh_module_init` loops forever): after ~10 s the app is killed, the marker is written, the next start runs without the module: ______

## 6. Revert / cleanup
- [ ] Remove scope for weather2, disable/uninstall sample APK: ______
- [ ] Uninstall Vector zip if requested; reboot: ______
- [ ] Delete `/data/local/tmp/test/*` artifacts: ______

## Unverified assumptions this test must settle
From the ledger (progress.md):
- Task 4: SELinux (zygiskd -> daemon socket; app exec of daemon memfd); seteuid per-thread; LocalSocket.close() unblocking; android.jar compile.
- Task 6: does the provider pass the app's own socket (SO_PEERCRED uid) to onModuleConnected; is connectCompanion called after the uid is applied; can untrusted apps reach the provider socket; SELinux for companion -> daemon socket, /proc/<pid>/stat, /data/adb/vector/hyos; combined .so static initialisers in the root companion.
- Task 7: __loader_* exported to the ZN resolver and their sizes; inlineHook on linker code and orig ordering; fd-dlopen in the untrusted_app domain/namespace; stored ZygiskNextAPI* validity; anti-tamper.

Settled / findings: ______
