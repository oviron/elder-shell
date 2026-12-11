#!/usr/bin/env bash
set -euo pipefail

usage() {
  cat <<'HELP'
Usage: scripts/provision.sh [--dry-run] [--serial SERIAL] [--density 480|504] [--font-scale 1.2|1.25] [--oxygenos] APK

Use a dedicated Android 14+ test device with a confirmed recovery path.
If OxygenOS rejects device-owner enrollment, capture the dpm error and use
the OEM-supported signed pilot APK or a compatible test DPC. This script
does not reset the device, remove accounts, or change the firmware.
HELP
}

dry_run=false
oxygenos=false
serial=""
density=504
font_scale=1.2
apk=""
while (($#)); do
  case "$1" in
    --dry-run) dry_run=true; shift ;;
    --oxygenos) oxygenos=true; shift ;;
    --serial|--density|--font-scale)
      (($# >= 2)) || { usage >&2; exit 2; }
      case "$1" in
        --serial) serial=$2 ;;
        --density) density=$2 ;;
        --font-scale) font_scale=$2 ;;
      esac
      shift 2 ;;
    -h|--help) usage; exit 0 ;;
    -*) usage >&2; exit 2 ;;
    *) [[ -z "$apk" ]] || { usage >&2; exit 2; }; apk=$1; shift ;;
  esac
done
[[ -n "$apk" && "$density" =~ ^(480|504)$ && "$font_scale" =~ ^(1\.2|1\.25)$ ]] ||
  { usage >&2; exit 2; }

pkg=io.github.oviron.eldershell
admin="$pkg/.dpc.ElderDeviceAdminReceiver"
listener="$pkg/.ElderNotificationListenerService"
adb=(adb)
[[ -z "$serial" ]] || adb+=(-s "$serial")

run() {
  if "$dry_run"; then
    printf '%q ' "${adb[@]}" "$@"
    printf '\n'
  else
    "${adb[@]}" "$@"
  fi
}

owners=""
if ! "$dry_run"; then
  [[ -f "$apk" ]] || { printf 'APK is missing: %s\n' "$apk" >&2; exit 2; }
  sdk=$("${adb[@]}" shell getprop ro.build.version.sdk | tr -d '\r')
  [[ "$sdk" =~ ^[0-9]+$ && "$sdk" -ge 34 ]] || {
    printf 'Android 14 or newer is required. Detected SDK: %s\n' "$sdk" >&2; exit 1;
  }
  owners=$("${adb[@]}" shell dpm list-owners)
  if [[ "$owners" == *DeviceOwner* && "$owners" != *"admin=$admin"* ]]; then
    printf 'Another Device Owner is already present. Stop and inspect the device before proceeding.\n' >&2
    exit 1
  fi
fi
run install -r -t -g "$apk"
if [[ "$owners" != *"admin=$admin"* ]]; then
  run shell dpm set-device-owner --user 0 "$admin"
fi
run shell cmd role add-role-holder --user 0 android.app.role.CALL_SCREENING "$pkg"
run shell cmd notification allow_listener "$listener" 0
# Remote support sessions toggle wireless debugging (adb_wifi_enabled) themselves.
run shell pm grant "$pkg" android.permission.WRITE_SECURE_SETTINGS
if ! run shell cmd overlay enable-exclusive --user 0 --category com.android.internal.systemui.navbar.threebutton; then
  printf 'Three-button overlay unavailable. Enable three-button navigation in the OEM settings.\n' >&2
fi
run shell settings put secure navigation_mode 0
run shell settings put secure assist_long_press_home_enabled 0
run shell settings put secure assist_long_press_power_enabled 0
run shell settings put secure camera_double_tap_power_gesture_disabled 1
run shell settings put secure wake_gesture_enabled 0
run shell settings put secure double_tap_to_wake 0
run shell settings put secure doze_pulse_on_pick_up 0
run shell settings put secure lockscreen_show_controls 0
run shell settings put secure lockscreen_show_wallet 0
run shell cmd lock_settings set-disabled true || true
run shell wm dismiss-keyguard || true
# AOSP: 1 = power button only turns the screen off during a call, 2 = power button hangs up.
run shell settings put secure incall_power_button_behavior 1
run shell settings put secure emergency_gesture_enabled 0
run shell settings put global low_power_trigger_level 0
run shell settings put system haptic_feedback_enabled 1
run shell settings put secure high_text_contrast_enabled 1
run shell settings put secure long_press_timeout 1000
run shell settings put system screen_off_timeout 90000
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
  run shell settings put global "$scale" 0.0
done
if "$oxygenos"; then
  run shell settings put secure edge_panel_toggle 0
  run shell settings put system oplus_customize_smart_apperceive_screen_capture 0
fi
run shell wm density "$density"
run shell settings put system font_scale "$font_scale"
run shell am start --user 0 -n "$pkg/.HomeActivity"
