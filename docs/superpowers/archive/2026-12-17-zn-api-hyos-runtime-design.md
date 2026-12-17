# Zygisk Next API + HyperOS runtime for Vector (short design)

## Intent
Vector should load as a Zygisk Next (ZN) native module and inject into apps forked by
HyperOS `hyos_spawner`, which the Zygisk API v4 path never sees. Owner runs a custom
ReZygisk build with ZN module loading + HyOS runtime (provider side) and stock LSPosed.

## Goals
- Export `zn_module` from the existing `libzygisk.so` (same binary still works as a Zygisk API module).
- On `getRuntime()` == `ZN_RUNTIME_HYOS`, register `onAppSpecialized`; reuse the existing inject path
  (daemon binder -> DEX -> `forkCommon`).
- Works under owner's ReZygisk build (target), and ideally Zygisk Next.

## Non-goals / anti-goals
- No provider-side work (ReZygisk already has it). No companion process. No use of Zygisk Next's closed binaries.
- Must not regress the standard Zygisk path or double-inject a process.

## Constraints / findings
- ZN callback gives only strings (process, package, se_info); no JNIEnv, nice_name or app_data_dir.
- Device: HyperOS 4. `hyos_spawner` is declared in init (Rust Runtime Extension) but is NOT running;
  it starts only when `rust.runtime_active=1`. Whether its children host ART is unverified.

## Approaches
1. Thin ZN entry in the same .so reusing VectorModule logic (recommended).
2. Separate ZN-only .so + zip target (duplicate loader, more maintenance).
3. Approach 1 gated by runtime check for HyOS only (same as 1, standard Zygisk untouched).
Picked: 1/3 combined.

## Open for builder
- Step 0 spike: confirm JavaVM/ART reachable (JNI_GetCreatedJavaVMs) in a hyos_spawner child; if not, stop and re-scope.
- Derive app_data_dir/uid from /proc/self; keep daemon scope check as the authority.
- CMake export of `zn_module`; vendoring `zygisk_next_api.h` (public header).

- Spike result (Task 1, 2026-12-17): ART reachable in hyos_spawner child = NO (static evidence). Live children of hyos_spawner (com.miui.home, com.miui.weather2, com.miui.gallery) map libzygisk_zn.so (ZN injection works) but have no libart.so, no dalvik heaps, no boot image/oat/vdex, no libdexfile/libopenjdk; threads are Rust (tokio). Only libnativehelper.so is mapped. A JavaVM cannot exist there. Not verified with a live onAppSpecialized probe. See .superpowers/sdd/2026-12-17-zn-api-hyos-runtime/task-1-report.md.
