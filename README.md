# SnapSwitch

Ultra-lightweight, zero-lag Windows-style **Alt+Tab** app switcher for Android tablets (Android 11–16 / HyperOS), built with pure Kotlin + Android View System + Shizuku Binder `UserService`.

## Highlights
- **Tiny footprint**: ~306 KB signed R8 release APK, zero Compose/Material3/AppCompat bloat, zero background polling loops, idle-timeout worker threads.
- **Exact 1:1 HyperOS Recents**: Filters out `FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS`, non-standard task types, launchers, and non-launchable system daemons; strict package deduplication; Shizuku as single source of truth.
- **Windows-style 2-row tablet grid & controls**: Automatically expands to 2 rows (up to 12 apps/page on landscape tablets, 8/page portrait); **Quick-Tap `Alt+Tab`** (65ms reveal delay = zero flash on fast toggles); mouse **hover selection**, **scroll wheel** cycling, **`↑↓←→` arrows**, **`×` close button**, **`Delete` key**, and **middle-click** to close apps.
- **3-tier live preview pipeline**: Zero-copy Shizuku `HardwareBuffer` `TaskSnapshot` IPC with a reusable GPU `HardwareRenderer` downscaler (released on standby/low-RAM), proactive previous-app snapshot pre-warm, visible-page-first 2-thread snapshot fetching, hardened `takeScreenshot` fallback (race-guarded against Home/Drawer/Recents leaks), and throttled disk cache for instant previews after restarts.
- **ART Baseline Profile**: Hot runtime classes (`SnapSwitchAccessibilityService`, `HudOverlayController`, `CycleStateMachine`, `HudPaginator`, `ThumbnailCache`, `HardwareKeyboardDetector`, `RecentsParser`, `SnapSwitchPrefs`, `ShizukuBridge`, `SwitcherUserService`) are pre-compiled via `app/src/main/baselineProfiles/baseline-prof.txt` for lower JIT overhead on cold wake and first `Alt+Tab`.
- **In-app GitHub Releases updater**: On-demand **Check / Update / Install** button right in `MainActivity` (zero background polling, HTTPS host-verified redirects, ZIP/APK magic verification, seamless in-place `FileProvider` install).
- **Hardware Keyboard Only (Battery Saver) & live status**: Event-driven `InputManager.InputDeviceListener` puts SnapSwitch into deep standby (`eventTypes = 0`, Shizuku `UserService` unbound, RAM/GPU caches trimmed, silent `KeepAliveService` shield preserved so HyperOS never kills Accessibility) when no Bluetooth/USB/Pogo-Pin keyboard is connected, waking up instantly on connect (disk cache preserved). Settings (`MainActivity`) displays live connected hardware keyboard and engine standby/active status.
- **Key-Mapper-grade Accessibility durability (Shizuku + `WRITE_SECURE_SETTINGS`)**: One-tap Shizuku auto-enable/auto-fix grants `WRITE_SECURE_SETTINGS`, Doze whitelist, and `RUN_IN_BACKGROUND`/`RUN_ANY_IN_BACKGROUND` permanently across reboots; `BootAndHealReceiver` and `KeepAliveService` automatically heal dead bindings after reboots or APK updates while preserving Key Mapper and other Accessibility services verbatim.
- **Near-0ms switching & resilient daemon**: Direct `IActivityTaskManager.moveTaskToFront` + `IWindowManager` zero-animation IPC (~0.3ms, no shell spawn on hot path), `onBackPressed()` preserves daemon process, `KeepAliveService` (`IMPORTANCE_MIN` silent shield), and exponential backoff Shizuku rebind.
- **Key Mapper coexistence**: Never consumes `Alt` `ACTION_DOWN` or unrelated `Alt+<key>` shortcuts (`Alt+C/T/G/E/Y/F4` pass through untouched).

## Quick Install on HyperOS Tablet
1. Download the latest APK directly from [**GitHub Releases**](https://github.com/Duy-D3v/snapswitch/releases/latest) (single signed versioned APK per release, permanent signing key for seamless in-place updates).
2. Open **SnapSwitch** → tap **Accessibility** → enable **SnapSwitch** *(on HyperOS, if restricted settings appear, open App Info → top-right menu → Allow restricted settings)*.
3. Tap **Authorize** to grant **Shizuku** permission.
4. Tap **App Info** → enable **Autostart**, **Display pop-up windows while running in the background** (*Other permissions*), and set **Battery saver** to **No restrictions**.
5. Disable any conflicting `Alt+Tab` rule in Key Mapper. If HyperOS intercepts `Alt+Tab`, switch trigger to **`Alt + Grave (\`)`** or **`Alt + Q`**.

## CI & Build from Source
Every push to `main` automatically runs unit tests, builds the signed release APK (verified `< 2 MB`), and publishes it to [GitHub Releases](https://github.com/Duy-D3v/snapswitch/releases).
```bash
./gradlew test assembleRelease
```
