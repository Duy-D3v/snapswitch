#!/usr/bin/env bash
# Phase 3 live on-device install & end-to-end verification script for HyperOS Android tablets.
# Run either from a host connected via `adb` OR directly on the tablet (Termux + `rish`).
set -euo pipefail

DEFAULT_APK="app/build/outputs/apk/release/app-release.apk"
if [[ ! -f "$DEFAULT_APK" && -f "releases/SnapSwitch-v1.0.4-release.apk" ]]; then
  DEFAULT_APK="releases/SnapSwitch-v1.0.4-release.apk"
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

echo "=== 3. Verify Package & Accessibility Registration ==="
run_shell dumpsys package "$PKG" | grep -E "versionName|SnapSwitchAccessibilityService|ShizukuProvider" || true

echo "=== 4. Enable Accessibility Service (Appending Safely) ==="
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

echo "=== 5. Runtime Smoke Test & Diagnostic Hooks ==="
run_shell logcat -c
run_shell am start -n "$PKG/.ui.MainActivity" --es verify status
sleep 1
run_shell am broadcast -a com.snapswitch.ACTION_VERIFY_OVERLAY --es mode recents
sleep 1
run_shell am broadcast -a com.snapswitch.ACTION_VERIFY_OVERLAY --es mode preview
# Wait for async Shizuku TaskSnapshot fetches to populate thumbnails and log hit rate
sleep 2
run_shell am broadcast -a com.snapswitch.ACTION_VERIFY_OVERLAY --es mode dismiss

echo "=== 6. Logcat Health (SnapSwitchVerify + Fatal Exceptions) ==="
run_shell logcat -d -s SnapSwitchVerify:I AndroidRuntime:E

echo "=== 7. Memory Footprint (PSS) ==="
run_shell dumpsys meminfo "$PKG" | grep -E "TOTAL PSS|TOTAL:" || true

echo "=== 8. Animation Scale Restoration Check ==="
echo "window_animation_scale: $(run_shell settings get global window_animation_scale)"
echo "transition_animation_scale: $(run_shell settings get global transition_animation_scale)"
