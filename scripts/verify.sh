#!/usr/bin/env bash
set -euo pipefail

adb=(adb)
if [[ ${1:-} == --serial && $# == 2 ]]; then
  adb+=(-s "$2")
elif (($#)); then
  printf 'Usage: scripts/verify.sh [--serial SERIAL]\n' >&2
  exit 2
fi
pkg=io.github.oviron.eldershell
status=0
owners=$("${adb[@]}" shell dpm list-owners)
printf '%s\n' "$owners"
if [[ "$owners" != *"admin=$pkg/.dpc.ElderDeviceAdminReceiver"* || "$owners" != *DeviceOwner* ]]; then
  status=1
fi
activities=$("${adb[@]}" shell dumpsys activity activities)
if ! grep -E 'mLockTaskModeState[=:][[:space:]]*LOCKED' <<< "$activities"; then
  printf 'Lock Task state LOCKED was not observed.\n' >&2
  status=1
fi
for key in navigation_mode incall_power_button_behavior; do
  printf '%s = ' "$key"
  "${adb[@]}" shell settings get secure "$key"
done
printf 'font_scale = '
"${adb[@]}" shell settings get system font_scale
"${adb[@]}" shell wm density
holders=$("${adb[@]}" shell cmd role get-role-holders --user 0 android.app.role.CALL_SCREENING | tr -d '\r')
if [[ ";$holders;" == *";$pkg;"* ]]; then
  printf 'CALL_SCREENING holder: %s\n' "$pkg"
else
  printf 'CALL_SCREENING role could not be confirmed (holders: %s).\n' "${holders:-none}" >&2
  status=1
fi
behavior=$("${adb[@]}" shell settings get secure incall_power_button_behavior | tr -d '\r')
if [[ "$behavior" != 1 ]]; then
  printf 'incall_power_button_behavior must be 1 (screen off, no hang-up); found %s.\n' "$behavior" >&2
  status=1
fi
listeners=$("${adb[@]}" shell settings get secure enabled_notification_listeners)
if [[ ":$listeners:" != *":$pkg/"*ElderNotificationListenerService":"* ]]; then
  printf 'Elder notification listener access could not be confirmed.\n' >&2
  status=1
else
  printf 'Elder notification listener enabled.\n'
fi
if "${adb[@]}" shell dumpsys package "$pkg" | grep -q 'android.permission.WRITE_SECURE_SETTINGS: granted=true'; then
  printf 'WRITE_SECURE_SETTINGS granted (remote support sessions).\n'
else
  printf 'WRITE_SECURE_SETTINGS is not granted: remote support cannot enable wireless debugging.\n' >&2
  status=1
fi
"${adb[@]}" shell cmd appops get "$pkg"
exit "$status"
