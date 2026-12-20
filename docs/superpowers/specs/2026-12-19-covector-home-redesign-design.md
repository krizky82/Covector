# Covector manager redesign — design

## Intent

Rebrand the fork from Vector to Covector and make the manager a status console rather than a project-activity feed. The Home tab reports the real state of both runtimes (ART/Xposed and HyperOS native), the settings surface drops every Vector-only GitHub item, a credits box acknowledges upstream work, and the visual language becomes a clean Material 3 + MIUI-flavoured interface with a user-controlled light/dark switch. Modules, Store and Logs tabs stay as they are.

## Goals

- Home answers "is the framework working, and is HyperOS working?" in one glance.
- HyperOS status comes from the daemon through a real AIDL method, not a guess.
- No Vector-only GitHub feed, commit list, discussion links, bug-report prompts, canary prompt, or related settings remain in the manager.
- Credits box names JingMatrix and upstream contributors without a network call.
- Light/dark is switchable from Home; system/light/dark already exist in `SettingsRepository`.

## Non-goals

- No redesign of Modules, Store, Logs, Scope, Canary or store screens.
- No change to package names, applicationId, module id (`zygisk_covector`), or the root/native protocol beyond the status method.
- No new network dependency, no GitHub API call from the new Home.

## Anti-goals

- A Home that still shows a commit feed with a new coat of paint.
- A HyperOS card that reports "ready" when the daemon cannot confirm it.
- Breaking the binder handshake with an unversioned AIDL addition.

## Constraints

- Compose + Material 3 Expressive theme (`manager/.../ui/theme/Theme.kt:19`) with existing `theme_mode`, `dynamic_color`, `amoled_black`, `seed_color` preferences (`SettingsRepository.kt:28-49`).
- Manager binds to `IManagerService`; protocol version must be bumped in the same commit as a new method (`IManagerService.aidl:56,76`). Manager descriptor check is `Constants.kt:47-55`, protocol check `:67-75`.
- No Settings tab: settings are sheets (`HomeAppearanceSheet.kt:81-102`).
- HyperOS currently has no manager-facing status: daemon owns `HyosSocketServer` and `HyosProtocol` (`VectorDaemon.kt:119-136`).

## Approaches

1. **Real status API (chosen).** Add `PROTOCOL_VERSION = 4`, `getHyperOSRuntimeState()`, and `getHyperOSScopedAppCount()` to `IManagerService`; implement in daemon from `HyosSocketServer` state and the on-disk scope snapshot; add `DaemonClient` wrappers and Home fields. Truthful status; costs an AIDL/protocol change and coordinated daemon+manager rebuild.
2. **Derived locally (rejected).** Infer HyperOS from device properties and Zygisk module presence. Smaller, but can show "ready" when the runtime is disabled.
3. **Static card (rejected).** Show "not reported". Honest but useless for a status console.

## Design

### Runtime status API

- `IManagerService.aidl`: `PROTOCOL_VERSION = 4`; constants `HYOS_UNAVAILABLE = 0`, `HYOS_READY = 1`, `HYOS_DEGRADED = 2`, `HYOS_DISABLED = 3`; methods `int getHyperOSRuntimeState()`, `int getHyperOSScopedAppCount()`.
- Daemon: `HyosSocketServer` exposes a state flow (started / failed / stopped) and the count of apps in the current scope snapshot; `VectorService` implements the two methods.
- Manager: `DaemonClient` wrappers; `HomeViewModel.FrameworkStatus` gains `hyosState` and `hyosScopedApps`; `refreshStatus()` collects them alongside Xposed health.
- Bump manager's accepted protocol constant; old daemons become `Mismatched` (existing behaviour).

### Home screen (rebuilt)

Single scrolling column, left aligned, no feed:

```
Covector                         [system|light|dark]
┌─ Xposed ───────────────────────────────────────────┐
│ Active                              API 100        │
│ system_server attached · sepolicy loaded           │
│ dex2oat: ok                         v1.2 (42)      │
└────────────────────────────────────────────────────┘
┌─ HyperOS ──────────────────────────────────────────┐
│ Ready                               3 scoped apps  │
│ companion socket: listening                        │
└────────────────────────────────────────────────────┘
┌─ Framework ────────────────────────────────────────┐
│ Root: KernelSU · modules enabled: 7 · logs         │
└────────────────────────────────────────────────────┘
┌─ Credits ──────────────────────────────────────────┐
│ JingMatrix — maintainer                            │
│ LSPosed, EdXposed, Magisk, KernelSU, LSPlant,      │
│ Dobby, xz-embedded — upstream work                  │
└────────────────────────────────────────────────────┘
```

- Remove `communitySection`, `QuarterHeadline`, `AuthorFilterBar`, `ContributorRow`, `TakePartSection`, `ProjectFooter`, `UpdatableVersion` mark, and the feed/update fetches they require from Home.
- Keep launcher prompt and the SystemStatus detail route (now reachable from the status cards).
- "Framework" row uses data already available: root implementation, enabled module count from the existing module repository, and a link to Logs/SystemStatus.
- Theme control: segmented `system / light / dark` bound to `settings.themeMode` via existing `setThemeMode`.

### Settings trim

- Keep: theme, dynamic colour, AMOLED, seed colour, header ambience, floating nav, panel order, DoH, open-links-externally.
- Remove from `HomeAppearanceSheet`: activity feed window choices, contributor order choices, and any GitHub/update-only entries.
- Remove `FrameworkUpdateRepository` refresh path and its Home entry point; leave `updateJson` out of the new module metadata if no Covector endpoint exists.

### Credits

Static composable in `manager-ui` with a title and two short lists (maintainer; upstream projects), no network, no click-through. Strings are new resources under `credits_*`.

### Visual language

- Palette tokens (Material 3 roles plus MIUI-ish neutrals):
  - Dark: base `#0E1114`, surface `#171C21`, surface-2 `#20262C`, accent `#2FD8A6`, warn `#FFB454`, bad `#FF6B5B`, text `#E8ECEF`, muted `#9AA5AD`.
  - Light: base `#F5F7F8`, surface `#FFFFFF`, surface-2 `#EDF1F3`, accent `#00796B`, warn `#A85C00`, bad `#C0392B`, text `#182025`, muted `#5F6B72`.
- Shape: 20 dp cards, 1 dp outline `surface-2`, 12 dp inner chips; no gradients, no drop shadows, no numbered markers.
- Type: one family (system sans / Material You), `Type.Mono` only for versions and identifiers; 28 sp status headline, 16 sp body, 13 sp metadata, sentence case, left aligned.
- Motion: one restrained reveal on first composition; respect reduce-motion; toggle animates only the card colour transition.
- Both themes come from the existing `VectorTheme`; light/dark switch updates `themeMode`, AMOLED remains an optional override.

## Decisions from builder check

- **HyperOS state mapping** (builder call): `DISABLED` when the install-token gate in `VectorDaemon` fails or the module is disabled; `UNAVAILABLE` when the runtime was never started on this boot (no socket, no prior attempt); `DEGRADED` when the socket server failed or stopped after starting, or the scope snapshot could not be read; `READY` only when the server is listening and the snapshot is valid. "Never started" and "stopped after starting" are distinct because the daemon records whether a start was attempted. `getHyperOSScopedAppCount()` is `-1` unless `READY`.
- **Palette scope** (builder call): Material You remains the app-wide scheme (dynamic colour and seed colour keep working). The hex tokens tint the new status/credit cards and the light/dark switch only; they do not replace `VectorTheme`/`SeedScheme`. This keeps the two colour settings functional while giving the Home its MIUI-flavoured surface.
- **Status header** (builder call): replace `StatusHeader` and its animated ambience on Home with the flat header in the mockup. Drop the `header_ambience` setting from the appearance sheet because its only consumer is gone. The gear action opens the trimmed appearance sheet; language stays reachable from its existing sheet/locale route. The brand-tap easter egg and badge hint are removed with the old Home feed.

## Builder latitude

- Exact composable/file split and naming.
- How `HyosSocketServer` stores its state (flow vs atomic) and how the scope count is read.
- Whether the credits list is one card or two; wording of status strings.
- Keep the existing `SystemStatusScreen` detail route and reuse its components where sensible.

## Verification

- `cargo check`, `bash zygisk/src/test/run.sh`, `bash daemon/src/test-host/run.sh` still pass.
- Gradle `:zygisk:zipDebug` builds; install with ksud, reboot; manager Home shows real Xposed and HyperOS states, no GitHub feed, credits present, light/dark switch works, other tabs unchanged.
