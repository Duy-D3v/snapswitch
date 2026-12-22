# SnapSwitch

Ultra-lightweight, zero-lag Windows-style **Alt+Tab** app switcher for Android tablets (Android 11–16 / HyperOS), built with pure Kotlin + Android View System + Shizuku Binder `UserService`.

## Highlights
- **Tiny footprint**: ~278 KB signed R8 release APK, zero Compose/Material3/AppCompat bloat, zero background polling loops.
- **Persistent background daemon**: 100% decoupled from `MainActivity` (excluded from Recents via `excludeFromRecents` + `autoRemoveFromRecents`), `stopWithTask="false"`, Shizuku sticky/dead listeners owned by `SnapSwitchAccessibilityService` with exponential backoff auto-rebind, optional zero-polling `specialUse` `KeepAliveService` (`IMPORTANCE_MIN` silent shield, default ON on MIUI/HyperOS), and automatic `onTrimMemory` cache trimming.
- **Desktop Alt+Tab ergonomics**: Hold `Alt` + tap `Tab` (or `Alt+Grave` / `Alt+Q`) to open HUD at previous app; cycle with `Tab`, `Shift+Tab`, or `DPAD_LEFT/RIGHT`; `Esc` cancels; releasing `Alt` switches immediately.
- **Key Mapper coexistence**: Never consumes `Alt` `ACTION_DOWN` or unrelated `Alt+<key>` shortcuts (`Alt+C/T/G/E/Y/F4` pass through untouched).
- **Glassmorphic paged live preview HUD**: Pre-inflated once (`TYPE_ACCESSIBILITY_OVERLAY`, `windowAnimations = 0`, API 31+ blur behind), responsive paging for up to 40 open apps (0ms snap within page, 130ms slide across pages, pill dots, `‹`/`›` chevrons, swipe support), 3-tier thumbnail pipeline (Shizuku `TaskSnapshot` + hardened `takeScreenshot` + dominant-color gradient fallback, 24 × `480×300` `RGB_565` cache).
- **Shizuku Binder switching**: Direct `IActivityTaskManager` / `IActivityManager` reflection with full `dumpsys activity recents` merging and `cmd activity start-activity` fallbacks + cancellable zero-animation switch.

## Quick Install on HyperOS Tablet
1. Download [**SnapSwitch-v1.0.5-release.apk (278 KB)**](https://github.com/Duy-D3v/snapswitch/raw/main/releases/SnapSwitch-v1.0.5-release.apk) directly on your tablet and tap to install (or run `./verify-on-device.sh` via ADB / Termux `rish` to install, apply `deviceidle`/`appops` whitelists, and run survival verification).
2. Open **SnapSwitch** → tap **Accessibility** → enable **SnapSwitch** *(on HyperOS, if restricted settings appear, open App Info → top-right menu → Allow restricted settings)*.
3. Tap **Authorize** to grant **Shizuku** permission.
4. Tap **App Info** → enable **Autostart**, **Display pop-up windows while running in the background** (*Other permissions*), and set **Battery saver** to **No restrictions**.
5. Disable any conflicting `Alt+Tab` rule in Key Mapper. If HyperOS intercepts `Alt+Tab`, switch trigger to **`Alt + Grave (\`)`** or **`Alt + Q`**.

## Build from Source
```bash
./gradlew test assembleRelease
```
