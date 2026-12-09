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
roles=$("${adb[@]}" shell dumpsys role)
if ! awk -v package="$pkg" '
  /android\.app\.role\.CALL_SCREENING/ { remaining=12 }
  remaining > 0 && index($0, package) { found=1 }
  remaining > 0 { remaining-- }
  END { if (found) print "CALL_SCREENING holder: " package; exit !found }
' <<< "$roles"; then
  printf 'CALL_SCREENING role could not be confirmed.\n' >&2
  status=1
fi
listeners=$("${adb[@]}" shell settings get secure enabled_notification_listeners)
if [[ ":$listeners:" != *":$pkg/"*ElderNotificationListenerService":"* ]]; then
  printf 'Elder notification listener access could not be confirmed.\n' >&2
  status=1
else
  printf 'Elder notification listener enabled.\n'
fi
"${adb[@]}" shell cmd appops get "$pkg"
exit "$status"
