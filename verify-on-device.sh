#!/usr/bin/env bash
# Phase 2 & 3 live on-device install, HyperOS/Shizuku whitelist, and daemon survival verification.
# Run either from a host connected via `adb` OR directly on the tablet (Termux + `rish`).
set -euo pipefail

DEFAULT_APK="app/build/outputs/apk/release/app-release.apk"
if [[ ! -f "$DEFAULT_APK" && -f "releases/SnapSwitch-v1.0.13-release.apk" ]]; then
  DEFAULT_APK="releases/SnapSwitch-v1.0.13-release.apk"
elif [[ ! -f "$DEFAULT_APK" && -f "releases/SnapSwitch-v1.0.12-release.apk" ]]; then
  DEFAULT_APK="releases/SnapSwitch-v1.0.12-release.apk"
elif [[ ! -f "$DEFAULT_APK" && -f "releases/SnapSwitch-v1.0.11-release.apk" ]]; then
  DEFAULT_APK="releases/SnapSwitch-v1.0.11-release.apk"
elif [[ ! -f "$DEFAULT_APK" && -f "releases/SnapSwitch-v1.0.10-release.apk" ]]; then
  DEFAULT_APK="releases/SnapSwitch-v1.0.10-release.apk"
elif [[ ! -f "$DEFAULT_APK" && -f "releases/SnapSwitch-v1.0.9-release.apk" ]]; then
  DEFAULT_APK="releases/SnapSwitch-v1.0.9-release.apk"
elif [[ ! -f "$DEFAULT_APK" && -f "releases/SnapSwitch-v1.0.8-release.apk" ]]; then
  DEFAULT_APK="releases/SnapSwitch-v1.0.8-release.apk"
elif [[ ! -f "$DEFAULT_APK" && -f "releases/SnapSwitch-v1.0.7-release.apk" ]]; then
  DEFAULT_APK="releases/SnapSwitch-v1.0.7-release.apk"
elif [[ ! -f "$DEFAULT_APK" && -f "releases/SnapSwitch-v1.0.6-release.apk" ]]; then
  DEFAULT_APK="releases/SnapSwitch-v1.0.6-release.apk"
elif [[ ! -f "$DEFAULT_APK" && -f "releases/SnapSwitch-v1.0.5-release.apk" ]]; then
  DEFAULT_APK="releases/SnapSwitch-v1.0.5-release.apk"
fi
APK_PATH="${1:-$DEFAULT_APK}"
PKG="com.snapswitch"
SVC="com.snapswitch/com.snapswitch.service.SnapSwitchAccessibilityService"

if [[ ! -f "$APK_PATH" ]]; then
  echo "ERROR: APK not found at $APK_PATH"
  exit 1
fi

run_shell() {
  if command -v adb >/dev/null 2>&1 && adb get-state >/dev/null 2>&1; then
    adb shell "$@"
  elif command -v rish >/dev/null 2>&1; then
    rish -c "$*"
  else
    sh -c "$*"
  fi
}

echo "=== 1. Device Environment ==="
echo "SDK: $(run_shell getprop ro.build.version.sdk)"
echo "HyperOS/MIUI: $(run_shell getprop ro.miui.ui.version.name)"
run_shell wm size
run_shell wm density

echo "=== 2. Install Release APK ($APK_PATH) ==="
if command -v adb >/dev/null 2>&1 && adb get-state >/dev/null 2>&1; then
  adb push "$APK_PATH" /sdcard/Download/SnapSwitch-release.apk
  adb install -r "$APK_PATH"
elif command -v rish >/dev/null 2>&1; then
  cp "$APK_PATH" /sdcard/Download/SnapSwitch-release.apk || true
  cp "$APK_PATH" /data/local/tmp/SnapSwitch-release.apk
  rish -c "pm install -r /data/local/tmp/SnapSwitch-release.apk"
else
  echo "No ADB or rish detected. Copy $APK_PATH to /sdcard/Download/SnapSwitch-release.apk and install manually."
  exit 1
fi

echo "=== 3. Apply One-Time Persistent System Background Whitelists ==="
run_shell cmd deviceidle whitelist "+$PKG" || true
run_shell cmd appops set "$PKG" RUN_IN_BACKGROUND allow || true
run_shell cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow || true
run_shell cmd appops set "$PKG" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore || true

echo "=== 4. Verify Package, Services & Accessibility Registration ==="
run_shell dumpsys package "$PKG" | grep -E "versionName|SnapSwitchAccessibilityService|KeepAliveService|ShizukuProvider" || true

echo "=== 5. Enable Accessibility Service (Appending Safely) ==="
EXISTING=$(run_shell settings get secure enabled_accessibility_services | tr -d '\r')
if [[ "$EXISTING" != *"$SVC"* ]]; then
  if [[ -z "$EXISTING" || "$EXISTING" == "null" ]]; then
    NEW_VAL="$SVC"
  else
    NEW_VAL="${EXISTING}:${SVC}"
  fi
  run_shell settings put secure enabled_accessibility_services "$NEW_VAL" || true
  run_shell settings put secure accessibility_enabled 1 || true
fi

echo "=== 6. Phase 3 Survival Check: Open MainActivity -> Close Normally -> Confirm Absent From Recents ==="
run_shell logcat -c
run_shell am start -n "$PKG/.ui.MainActivity" --es verify status
sleep 1
# Return to home screen (do NOT force-stop) so autoRemoveFromRecents + excludeFromRecents remove the UI card
run_shell input keyevent KEYCODE_HOME || true
sleep 1
echo "--- Recents check (should be empty for com.snapswitch) ---"
run_shell dumpsys activity recents | grep -i "$PKG" || echo "OK: $PKG excluded from Recents"

echo "--- Active services & daemon processes ---"
run_shell dumpsys activity services "$PKG" | grep -E "ServiceRecord|app=ProcessRecord|isForeground" || true
run_shell ps -A | grep -i snapswitch || true

echo "=== 7. Runtime Diagnostic Hooks (1:1 Recents Comparison, Thumbnails, Pagination) ==="
echo "--- HyperOS Visible recent tasks (dumpsys activity recents) ---"
run_shell dumpsys activity recents | sed -n '/Visible recent tasks/,/^$/p' || true
run_shell am broadcast -a com.snapswitch.ACTION_VERIFY_OVERLAY --es mode recents
sleep 1
run_shell am broadcast -a com.snapswitch.ACTION_VERIFY_OVERLAY --es mode preview
sleep 2
run_shell am broadcast -a com.snapswitch.ACTION_VERIFY_OVERLAY --es mode dismiss
run_shell am broadcast -a com.snapswitch.ACTION_VERIFY_OVERLAY --es mode status
sleep 1

echo "=== 8. Logcat Health (SnapSwitchVerify + Fatal Exceptions) ==="
run_shell logcat -d -s SnapSwitchVerify:I SnapSwitchShizuku:I AndroidRuntime:E

echo "=== 9. Idle Memory Footprint (PSS) ==="
run_shell dumpsys meminfo "$PKG" | grep -E "TOTAL PSS|TOTAL:" || true

echo "=== 10. Animation Scale Restoration Check ==="
echo "window_animation_scale: $(run_shell settings get global window_animation_scale)"
echo "transition_animation_scale: $(run_shell settings get global transition_animation_scale)"
