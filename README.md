# SnapSwitch

Ultra-lightweight, zero-lag Windows-style **Alt+Tab** app switcher for Android tablets (Android 11–16 / HyperOS), built with pure Kotlin + Android View System + Shizuku Binder `UserService`.

## Highlights
- **Tiny footprint**: ~222 KB signed R8 release APK, zero Compose/Material3/AppCompat bloat, zero background polling loops.
- **Desktop Alt+Tab ergonomics**: Hold `Alt` + tap `Tab` (or `Alt+Grave` / `Alt+Q`) to open HUD at previous app; cycle with `Tab`, `Shift+Tab`, or `DPAD_LEFT/RIGHT`; `Esc` cancels; releasing `Alt` switches immediately.
- **Key Mapper coexistence**: Never consumes `Alt` `ACTION_DOWN` or unrelated `Alt+<key>` shortcuts (`Alt+C/T/G/E/Y/F4` pass through untouched).
- **Glassmorphic live preview HUD**: Pre-inflated once (`TYPE_ACCESSIBILITY_OVERLAY`, `windowAnimations = 0`, API 31+ blur behind), 16:10 `RGB_565` thumbnail cache (< 1.3 MB max RAM), 0ms selection snap.
- **Shizuku Binder switching**: Direct `IActivityTaskManager` / `IActivityManager` reflection with `dumpsys activity recents` and `cmd activity start-activity` fallbacks + cancellable zero-animation switch.

## Quick Install on HyperOS Tablet
1. Download [**SnapSwitch-v1.0.3-release.apk (246 KB)**](https://github.com/Duy-D3v/snapswitch/raw/main/releases/SnapSwitch-v1.0.3-release.apk) directly on your tablet and tap to install (or run `./verify-on-device.sh` via ADB / Termux `rish`).
2. Open **SnapSwitch** → tap **Accessibility** → enable **SnapSwitch** *(on HyperOS, if restricted settings appear, open App Info → top-right menu → Allow restricted settings)*.
3. Tap **Authorize** to grant **Shizuku** permission.
4. Tap **App Info** → enable **Display pop-up windows while running in the background** (*Other permissions*) and set **Battery saver** to **No restrictions**.
5. Disable any conflicting `Alt+Tab` rule in Key Mapper. If HyperOS intercepts `Alt+Tab`, switch trigger to **`Alt + Grave (\`)`** or **`Alt + Q`**.

## Build from Source
```bash
./gradlew test assembleRelease
```
