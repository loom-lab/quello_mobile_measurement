# Deployment guide

## 1. Server (Ubuntu 22.04 / 24.04)

Requirements: a public, static IPv4 address, and inbound access on TCP 8443, 8080 and 4443 and UDP 1053. If the box sits behind a campus firewall or NAT, ask for those ports to be forwarded. You don't need DNS or a CA certificate.

```bash
git clone <this repo> && cd quello_mobile_measurement
sudo server/deploy/install.sh 203.0.113.10        # your server's public IP
```

The install script:
- creates a `quello` user
- builds `quello-ingest` and installs `msak-server` (pinned to v0.4.7)
- enables BBR and larger TCP buffers
- generates a self-signed certificate for the IP and prints the **SPKI pin**
- installs the systemd units and watchdog, and opens the firewall ports

Then finish the setup:

1. **Email.** Edit `/etc/msmtprc`. For a Gmail account, create an App Password first. Then edit `ALERT_TO` and `ALERT_FROM` in `/etc/quello/quello.env`, and test:
   ```bash
   sudo /usr/local/lib/quello/alert.sh "test alert" "hello from quello"
   ```
2. **Dead-man's switch.** The server can't email you if it's dead. Create a free check at healthchecks.io with a 5-minute period and 15-minute grace, and put its URL in `HEALTHCHECK_URL`. healthchecks.io then emails you when the watchdog stops checking in.
3. **Home base.** Set `home_base` in `/etc/quello/config/default.json`. Phones pick up config changes within `config_refresh_min`, so no app rebuild is needed. To override settings for one phone, add `/etc/quello/config/<device_id>.json`.
4. **Register the phones.** Fully crossing model × carrier gives you one Pixel and one S25 on each carrier:
   ```bash
   sudo add-device.sh px9-tmo-01 "Pixel 9"    "T-Mobile"
   sudo add-device.sh px9-att-01 "Pixel 9"    "AT&T"
   sudo add-device.sh px9-vzw-01 "Pixel 9"    "Verizon"
   sudo add-device.sh s25-tmo-01 "Galaxy S25" "T-Mobile"
   sudo add-device.sh s25-att-01 "Galaxy S25" "AT&T"
   sudo add-device.sh s25-vzw-01 "Galaxy S25" "Verizon"
   ```
   Each command writes `/etc/quello/provision/<id>.env`. Copy those files to your laptop over scp. **They contain secrets**, and `.gitignore` excludes `*.env` so they don't end up in git.

### What keeps the server up

| Layer | Mechanism | You get emailed when… |
|---|---|---|
| Process crash | systemd `Restart=always`, 5 s backoff | — (silent unless repeated) |
| Crash loop | `StartLimitBurst=5` in 10 min → `OnFailure=quello-alert@` | systemd gives up |
| Reboot or power loss | Both services are enabled at boot (systemd). The `@reboot` job in `/etc/cron.d/quello` runs `boot-check.sh`. | every reboot: was the shutdown clean or abrupt, how long was the server down, does the endpoint pass |
| Hung or broken service | `quello-watchdog.timer` (every 5 min) probes `/healthz`, the msak HTTP port and the UDP socket, and restarts up to 3× | a restart was needed, and again if the restarts fail |
| Endpoint up but not measuring | The hourly cron job `endpoint-check.sh` (minute 17) runs a real msak latency test, a short throughput test and a pinned-key HTTPS check against `SERVER_IP`, the way a phone does. It restarts the failing service and tests again. | a restart was needed, and again if it still fails |
| Host problems | the same watchdog checks disk space, NTP sync and certificate expiry | thresholds are crossed |
| Phones | the same watchdog checks each phone's `.last_seen` against `STALE_HOURS` | a phone goes silent, and again when it recovers |
| Whole server dead | the healthchecks.io dead-man's switch | the watchdog stops pinging |
| Daily | `quello-report.timer` at 07:00 | every morning: per-phone summary |

Unresolved alerts repeat every `REALERT_HOURS`, and you get a "RECOVERED" email when a condition clears. Emails that fail to send are queued and retried.

Optional: turn on the kernel hardware watchdog so a hung kernel reboots itself. Set `RuntimeWatchdogSec=60s` in `/etc/systemd/system.conf`.

### Surviving a power outage

Software can only take over once the machine is running again. Two settings decide whether it does:

1. **Power on when AC power returns.** This is a firmware setting, not something Linux controls. Reboot into the BIOS/UEFI setup and set **"Restore on AC Power Loss"** (also called "AC Recovery" or "After Power Failure") to **Power On**. On a server with a BMC you can set it from Linux instead:
   ```bash
   sudo ipmitool chassis policy always-on
   ```
   Test it once: shut the server down cleanly, pull the power cord, plug it back in, and check that it boots by itself.
2. **Don't stop at the GRUB menu.** After an unclean shutdown, Ubuntu shows the boot menu, and on some installs it waits for a keypress. `install.sh` sets `GRUB_RECORDFAIL_TIMEOUT=10` so it boots on its own after 10 seconds.

A UPS (uninterruptible power supply) rides through short outages and protects the disk from sudden power cuts. Phones keep everything locally during an outage and upload it when the server is back.

The hourly check's results build up in `/var/lib/quello/endpoint-checks.jsonl`, one line per hour, which gives you a record of server uptime. To run the check by hand without restarting or emailing anything:
```bash
sudo /usr/local/lib/quello/endpoint-check.sh --dry-run
```
Its test runs show up in msak-server's archive with measurement IDs starting `selfcheck-`; exclude them from analysis.

The server checks itself, so it cannot tell when the *campus firewall* blocks the phones. Phone staleness alerts catch that indirectly. For a direct check, add a free external port monitor (such as UptimeRobot) on TCP 8443.

Useful commands:
```bash
systemctl status msak-server quello-ingest
journalctl -u quello-ingest -f
journalctl -t quello-watchdog -t quello-endpoint -t quello-boot -t quello-alert --since today
tail -n 24 /var/lib/quello/endpoint-checks.jsonl
python3 /usr/local/lib/quello/fleet_report.py --hours 6
```

## 2. Build the app (laptop with Android Studio)

1. In Android Studio, open SDK Manager → SDK Tools and install **NDK (Side by side)**. You also need Go 1.22 or newer.
2. Build the measurement binary:
   ```bash
   tools/build-probe.sh
   ```
   It writes `android/app/src/main/jniLibs/arm64-v8a/libqmsak.so`.
3. Open the `android/` folder in Android Studio and let Gradle sync. Then run Build → Generate APKs. From the command line instead: run `gradle wrapper` once in `android/`, then:
   ```bash
   ./gradlew assembleRelease
   ```
   The APK lands at `android/app/build/outputs/apk/release/app-release.apk`.

## 3. Provision each phone

Prepare each phone before running the script:
1. Factory reset, then sign in with a Google account. A shared project account is fine.
2. Enable Developer options and turn on USB debugging.
3. Set the screen lock to **None** or Swipe. A lock-screen PIN stops the app after a reboot until someone unlocks the phone.
4. Install the SIM, confirm data works, and turn off Wi-Fi.

Then, with the phone connected over USB:
```bash
tools/provision-phone.sh ~/quello-provision/px9-tmo-01.env
```

The script installs the APK, grants every permission, exempts the app from Doze and app standby, allows exact alarms, disables Wi-Fi, and loads the device ID, token, server IP and pin into the app.

Manual steps afterwards:
- **Pixel:** make the phone boot automatically when car power returns:
  ```bash
  adb reboot bootloader
  ```
  then:
  ```bash
  fastboot oem off-mode-charge 0
  ```
  then:
  ```bash
  fastboot reboot
  ```
- **Galaxy S25:**
  - Go to Settings → Battery → Background usage limits and add the app to **Never sleeping apps**.
  - Turn off "Put unused apps to sleep".
  - Turn on Settings → Battery → Protect battery (charges only to about 85%, which helps with in-car heat).
  - Samsung phones generally don't auto-boot when power is connected. Plan for that (see LOGISTICS).
- **Both:** postpone system updates, and turn off Play Store auto-updates.
- Open the app. It should show no missing permissions, and battery optimization and exact alarms both granted. Tap **Run light test now** and confirm the result appears in the server's journal.

## 4. Bench test (strongly recommended: 1 week, before going in vehicles)

Leave all 6 phones on the same desk: 3 plugged in, 3 unplugged.

**Days 1–3:** check that
- every phone uploads continuously, and the daily report looks right
- unplugged phones drain at an acceptable rate: compare `battery.pct` against time
- the phones stay below `max_battery_temp_c`
- the monthly data projection fits your plans: `status.data_used_month_mb` × 30 / days elapsed

**Days 4–5:**
- Pull the server's network cable for 2 hours. Uploads should resume with no gaps or duplicates.
- Reboot each phone. The app should restart on its own.
- Let one phone drain to 0%, then plug it in. Does it boot? Does the app restart?

**Days 6–7:** drive all phones together on one route. This gives you a same-time, same-place baseline across carriers and models, plus home-geofence exit and entry events.
