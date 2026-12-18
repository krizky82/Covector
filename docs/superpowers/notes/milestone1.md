# Milestone 1: on-device test (weather2, sqlite3_open_v2 via native_init)

Template. Leave result fields blank until run. Needs user go-ahead before any device step.
All device access via `rish -c '<cmd>'`; temp files in `/data/local/tmp/test`.

Environment: device ______  build ______  Vector zip ______  sample APK ______  date ______

## 1. Build and host check
- [ ] `samples/hyos-native-init-logger/build.sh` prints "OK: only native_init exported" (host check; NDK build via `CLANG=`). Result: ______
- [ ] Sample APK packaged per its README (needs Android SDK machine). Result: ______

## 2. Install and scope
- [ ] Vector zip installed via the user's normal flow, rebooted. Result: ______
- [ ] Sample APK installed; shows as an ordinary Xposed module in manager (no separate HyperOS type). Result: ______
- [ ] Module enabled and scoped to `com.miui.weather2`. Result: ______

## 3. Run
- [ ] `am force-stop com.miui.weather2`, then launch it. Result: ______
- [ ] One rish call: `logcat -d` (capture to `/data/local/tmp/test/m1.log`), pid of weather2, `cat /proc/<pid>/maps | grep -e vxh -e memfd`. Result: ______

Expected log lines (tag `VectorHyos` / Vector loader):
- [ ] loader line for weather2 (uid matched, companion connected): ______
- [ ] `HyosLogger: native_init version=2` (tag `HyosLogger`): ______
- [ ] callback seen for `libsqlite3.so` (replay if already loaded, else on dlopen), then `hooked sqlite3_open_v2 in ...libsqlite3.so`: ______
- [ ] `HyosLogger: sqlite3_open_v2(<path>)` (one or more): ______
- [ ] `/proc/<pid>/maps` shows the module lib (`/vxh/<pkg>/libhyos_logger.so` or a `/memfd:` mapping): ______
- [ ] weather2 behaves normally (no crash, UI loads): ______

## 4. SELinux denials
- [ ] `logcat -d | grep -i avc` and `dmesg | grep avc` (untrusted_app_34, zygote/zygiskd, daemon socket, memfd exec): ______
- [ ] If `dlopen` fails under `untrusted_app_34`: STOP and report the exact denial: ______

## 5. Crash-safety variant
- [ ] Build variant whose `native_init` faults (e.g. null write). Result: ______
- [ ] Relaunch weather2 twice (force-stop between). Result: ______
- [ ] Expected: module auto-disabled for weather2, weather2 starts normally: ______
- [ ] `/data/adb/vector/hyos/disabled/com.miui.weather2/<moduleId>` exists: ______
- [ ] Re-enable = toggle the module off and on in the manager; the marker above is deleted and the module loads into weather2 again: ______
- [ ] Hang variant (`native_init` loops forever): after ~10 s the app is killed, the marker is written, the next start runs without the module: ______
- [ ] Two modules, the FIRST one faulting/hanging: only the first gets a `disabled/` marker; the second has neither marker nor sentinel and loads on the next start: ______

Ack + first-unfinished blame (companion <-> app only; the daemon never sees these frames): after
decoding a non-empty Reply and taking its fds, the loader sends one `kAck` frame (type 4, no
payload) before loading the first module. The companion waits `ack_wait_ms` (3 s) for it; without
a valid kAck (timeout, EOF, other frame) the reply counts as undelivered: the sentinels it just
wrote are removed and no marker, strike or early-death watcher follows (one warning in the log).
Modules run in reply order and each sends kDone before the next starts, so of the unfinished
modules only the first can be at fault: hung-init recovery, the third early-death strike and
leftover sentinels disable only that first one and just remove the later ones' sentinels. Sentinel
files record the reply index (`<pid> <ms> <index>`, one ms per connection); leftovers are grouped
per run (pid + written ms, so a reused pid does not merge runs), and a group with a missing index
falls back to the smallest module id. An early death only counts as a strike while a module of
that connection is still unfinished; otherwise nobody is blamed and the strikes reset, so nothing
is ever disabled wholesale. The companion's own hung-init SIGKILL is never a strike.

## 5b. Device-only checks (cannot be settled on host)
- [ ] (a) bionic with `ANDROID_DLEXT_USE_LIBRARY_FD` may report the fd-loaded module lib under a `/memfd:...` name instead of `/vxh/<pkg>/<lib>`: verify the names the callbacks receive and that name matching (suffix on the lib basename) still works: ______
- [ ] (b) `HostInstallLoaderHooks` with the ZN symbol resolver on linker64 (`__loader_dlopen`, `__loader_android_dlopen_ext`): check the size/null-orig guards behave (hook installed or cleanly skipped, no null call): ______
- [ ] (c) Replay of already-loaded libs to the callback is an extension beyond Vector's Java-process semantics (there the callback only sees later loads). Confirm modules tolerate the replay: ______
- [ ] (d) HyperLight's native source is not public, so compatibility with it is verified only on-device: ______
- [ ] (e) Do NOT scope `com.miui.home` before the weather2 milestone above passes, and only with explicit user approval. Then HyperLight on `com.miui.home` only: ______
- [ ] (f) Replay uses `dlopen(path, RTLD_NOLOAD)`, which is limited by the caller's linker namespace: libs in other namespaces (e.g. `libapp.so` / `libapp_launcher.so`) may be missed by the replay. Each successful NOLOAD also adds a reference that is never released. Check which libs a module sees: ______
- [ ] (g) Module-bundled dependency libs (e.g. `libc++_shared.so` in the APK) are NOT loadable: the module lib is loaded by fd without an APK lib search path, so `dlopen` fails cleanly (kDone is still sent). Build modules with static libc++ / no extra bundled deps. Verify the failure is clean: ______
- [ ] (h) Only `.so`-suffixed lib names are accepted from `META-INF/xposed/native_init.list` (Vector matches any suffix); entries beyond the reply cap are dropped with a `Log.w` in `HyosModules`: ______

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
