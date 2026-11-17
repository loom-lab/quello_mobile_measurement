#!/usr/bin/env bash
# Install and fully configure the app on one USB-connected phone.
#
#   tools/provision-phone.sh px9-tmo-01.env [path/to/app.apk]
#
# The .env file comes from `sudo add-device.sh ...` on the server
# (/etc/quello/provision/<id>.env). Requires adb with USB debugging enabled.
# With several phones attached, set ANDROID_SERIAL to pick one.
set -euo pipefail
ENV=${1:?usage: provision-phone.sh <device.env> [apk]}
APK=${2:-$(dirname "$0")/../android/app/build/outputs/apk/release/app-release.apk}
PKG=edu.msu.quello.mm
. "$ENV"

adb get-state >/dev/null
MODEL=$(adb shell getprop ro.product.model | tr -d '\r')
MFR=$(adb shell getprop ro.product.manufacturer | tr -d '\r')
echo "== $DEVICE_ID -> $MFR $MODEL ($(adb get-serialno))"

echo "== install"
adb install -r -g "$APK"

echo "== runtime permissions"
for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION \
         READ_PHONE_STATE ACTIVITY_RECOGNITION POST_NOTIFICATIONS; do
  adb shell pm grant $PKG android.permission.$p || echo "   (could not grant $p — grant in app)"
done

echo "== background execution"
adb shell dumpsys deviceidle whitelist +$PKG
adb shell cmd appops set $PKG SCHEDULE_EXACT_ALARM allow
adb shell cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow
adb shell cmd appops set $PKG RUN_IN_BACKGROUND allow
adb shell am set-standby-bucket $PKG active || true
# Don't let "unused app" hibernation revoke permissions mid-pilot.
adb shell cmd appops set $PKG AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore || true

echo "== device settings for an unattended measurement phone"
adb shell settings put global stay_on_while_plugged_in 0   # screen off saves power/heat
adb shell settings put global mobile_data_always_on 1
adb shell svc wifi disable || true                          # tests must use cellular (until a LEO CPE path is added)
adb shell settings put global auto_time 1
if [ "$MFR" = "samsung" ]; then
  # One UI aggressively sleeps background apps; these are best-effort and
  # still need checking in Settings → Battery → Background usage limits.
  adb shell cmd appops set $PKG WAKE_LOCK allow || true
  echo "   Samsung: ALSO add the app to 'Never sleeping apps' manually (Settings → Battery)."
fi

echo "== provision identity"
adb shell am start -n $PKG/.MainActivity \
  --es device_id "$DEVICE_ID" --es token "$DEVICE_TOKEN" \
  --es server_ip "$SERVER_IP" --es ingest_port "$INGEST_PORT" --es pin "$SERVER_PIN"

cat <<EOF

Done. Remaining manual checks on the phone:
  - Screen lock set to None/Swipe (a PIN blocks the app after reboot until unlocked)
  - System updates: postpone; auto-update apps OFF in Play Store
  - Pixel only: enable boot-on-charger from the bootloader:
        adb reboot bootloader && fastboot oem off-mode-charge 0 && fastboot reboot
  - Open the app: status should show no missing permissions; tap "Run light test now"
EOF
