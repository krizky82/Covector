# Covector HyperOS4 UI design

## Intent

Make Home look like the ReZygisk + ZN web console (translated to Compose, not copied), add a selectable HyperOS4 liquid-glass theme with a real HyperLight bridge when available, and mark apps that are hooked by the HyperOS runtime with a pill in the scope picker.

## Goals

- Home has a hero status block, tinted status chips and status rows in the style of `~/zygisk-merge-clone/combined/webroot`.
- A "HyperOS4" theme option gives glass-like surfaces; where HyperLight is installed, real SFG glass is applied.
- Scope-picker rows show a small "HyperOS" pill only for apps with an enabled native_init module scoped to them.

## Non-goals

- No copy of ZN source (its AGENTS.md forbids picking; reimplement the visual language only).
- No change to Modules, Store, Logs navigation or their data beyond the scope pill.
- No new network dependency.

## Constraints

- ZN web UI source: `~/zygisk-merge/ZNNext/webui` (Vue 3) and `~/zygisk-merge-clone/combined/webroot/styles.css` (tokens at :1-82, hero :143-225, chips :204-213, blurred nav :385-398).
- HyperLight API: `~/work/hyperlight-src/HyperLight SFG API/SOFT_GLASS_API.md`; requires `<queries>` for `com.kiminonawa.HyperLight` and the 7-step render sequence at :373-382.
- Existing palette `manager-ui/.../theme/CovectorPalette.kt`; theme preference `theme_mode`, new `theme_variant` key in `SettingsRepository`.
- Scope screen data: `ScopeViewModel`/`AppInfo`; AIDL protocol stays at 4; the new method is appended with a safe default.

## Approaches

1. **Visual translation (chosen)** — use combined webroot's MIUIX light/dark tokens (light bg `#f4f5f7`, primary `#2f6fed`, accent `#ff6d2e`; dark bg `#000000`, surface `#1c1c1e`, primary `#3482ff`, hero `#1e57c8`) with 28/16/12 dp radii, 38 dp glyph tiles and pills. Reimplement in Compose; no verbatim code.
2. **Glass (chosen)** — a `GlassSurface` composable using layered translucent fills, a blurred backdrop tint and a hairline border, plus a HyperLight `AndroidView` bridge applying SFG when the provider is present. Source fallback keeps the Compose glass on every ROM.
3. **Pill source (chosen)** — new `IManagerService.getHyperOSHookPackages()` returning only apps whose enabled scoped modules declare native_init; DaemonClient wrapper stamps `AppInfo`, ScopeScreen renders a pill beside the app name.

Rejected: WebView embedding the ZN webroot (license and integration cost); HyperLight-only glass (breaks off-HyperOS devices); deriving the pill from the device-wide scoped count (wrong per app).

## Design

### Home redesign

- Replace the current title + chips + three cards column with:
  - a rounded hero (28 dp) showing "Covector" eyebrow, the Xposed state as the large word, and three chips: Zygisk, dex2oat, HyperOS.
  - a two-column status-card grid using 38 dp glyph tiles and status rows (ReZygisk/ZnStatusCard pattern).
  - a thin framework row (version, root, module count) and the existing credits card.
  - theme variant switch: `Material` / `HyperOS4` alongside the existing system/light/dark control.
- Keep all status data from `HomeViewModel`; no new fetches on Home.

### HyperOS4 theme and glass

- New preference `theme_variant` (`material` default, `hyperos4`); exposed in the appearance sheet.
- `CovectorPalette.hyperos4(dark)` returns the MIUIX tokens above.
- `GlassSurface`: `Box` with a translucent `Color`, a soft inner highlight, 1 dp `outlineVariant` border, and a blurred tint layer using `Modifier.blur` on a background-composable copy where supported; 20-28 dp radii.
- `HyperLightGlass` AndroidView wrapper built from `HyperLightSoftGlassClient.java`: detect provider, apply the seven SFG calls after layout with measured size, tag processed views `0x484C5347`, skip when absent. Manifest `<queries>` added.
- Reduce-motion respected; hero entrance is one short tween.

### Scope-picker pill

- AIDL `PROTOCOL_VERSION = 4` (unchanged), `String[] getHyperOSHookPackages()` appended last.
- Daemon: build the set from the same scope snapshot writer, restricted to modules with native libs (reuse `HyosModules`/`HyosSelection.nativeLibs`, cached), package names only, sorted.
- Manager: `DaemonClient.getHyperOSHookPackages()`, `ScopeViewModel` loads it when the screen opens and sets `AppInfo.isHyperOSHooked`; `ScopeScreen.AppRow` shows a `HyperOSPill` (pill shape, tinted container, small text) next to the app label.
- FakeManagerService implements the new method (empty set) so demo mode compiles.

## Decisions from builder check

- **Protocol:** keep `PROTOCOL_VERSION = 4` and append `getHyperOSHookPackages()` at the end with a safe empty-array default. A v4 daemon answering an unknown transaction yields an empty array, so an older manager copy with a newer framework (or vice versa) still works elsewhere. Cost: no hard guard against an unimplemented method, but the default is honest ("no HyperOS hooks").
- **Pill gating:** show the pill from configuration (enabled native_init module scoped to the app), independent of `hyosState`. Cost: the pill can appear while the runtime is disabled; it describes scope, not current health.
- **Snapshot:** do not narrow `HyosModules.ensureScopeSnapshot()`; compute the hook-package set separately from enabled scoped modules that declare native libs. Cost: one extra read, no runtime behaviour change.
- **Home count:** leave `hyosScopedApps` as the full scoped-app count. Cost: Home's count and the pill set can differ; they answer different questions.
- **Theme scope:** `theme_variant = hyperos4` restyles Covector Home surfaces (hero, status cards, credits) only. Other tabs stay Material. Cost: no app-wide HyperOS4 styling.

## Builder latitude

- Exact composable split and the precise blur implementation inside `GlassSurface`.
- How the daemon filters native-init modules, as long as only scoped apps with enabled native modules are returned.
- Pill wording and placement inside `AppRow`.

## Verification

- Host checks unchanged; Gradle build; install/reboot; Home shows hero/glass theme with both light and dark and HyperOS4 variant; scope picker shows the pill only for actual HyperOS-hooked apps; other tabs unchanged.
