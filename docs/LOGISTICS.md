# Pilot logistics and design notes

## Fleet layout

| ID | Model | Carrier | Satellite-to-phone (verify current status) |
|---|---|---|---|
| px9-tmo-01 | Pixel 9 | T-Mobile | T-Satellite (Starlink): messaging, plus data for some apps |
| s25-tmo-01 | Galaxy S25 | T-Mobile | T-Satellite (Starlink) |
| px9-vzw-01 | Pixel 9 | Verizon | Skylo: mainly messaging |
| s25-vzw-01 | Galaxy S25 | Verizon | Skylo: mainly messaging |
| px9-att-01 | Pixel 9 | AT&T | check what is available |
| s25-att-01 | Galaxy S25 | AT&T | check what is available |

Every model × carrier pair appears exactly once, so you can separate a modem/OS effect from a carrier effect. With n = 1 per cell, though, treat differences as hypotheses, not findings. Rotate phones between vehicles midway through the pilot so that vehicle or route doesn't line up perfectly with the phone.

## Satellite

- The app logs `ServiceState.isUsingNonTerrestrialNetwork()` in every radio sample (`radio.ntn`), and the satellite transport (`network.transport == "satellite"`).
- Phones only switch to satellite where there is no terrestrial coverage, so you will only see it on rural routes. Plan at least one route through a known dead zone.
- By default, a phone on satellite runs only the UDP latency probe (`satellite.on_ntn = latency_only`). Carriers often whitelist which apps may use satellite data, so expect our tests to fail or be blocked there. A failed test with `radio.ntn == true` is a finding in its own right. Set the mode to `light` to try a short throughput test.

## Future: LEO CPE over Wi-Fi

The design already allows for this. A "path" is a config entry, and every test record carries `test.path_label` and the actual `network.transport`. To add a vehicle LEO terminal (Starlink Mini or similar):

```json
"paths": [
  { "label": "leo_cpe",  "transport": "wifi", "ssid": "QUELLO-LEO" },
  { "label": "cellular", "transport": "cellular" }
]
```

and allow Wi-Fi on that phone. A test only runs when the phone's default network matches one of the paths.

**One limitation:** the bundled msak binary uses whatever network is the phone's default. A single phone can't measure LEO and cellular *in the same cycle*. Pick one of these:

1. **Dedicate phones.** One phone per vehicle joins the CPE Wi-Fi and the rest stay cellular-only. This needs no code changes and is the recommended option.
2. **Per-network binding (v2).** Build `probe/` as a gomobile library instead of an executable. Add a dialer `Control` hook that calls Android's `Network.bindSocket(fd)`, so each cycle can target cellular and then Wi-Fi explicitly. That's a contained change to `probe/` and `MsakRunner.kt`.

Also log the CPE's own telemetry (obstruction, latency, firmware) from its local API, if it has one. That's where you learn *why* LEO performance changed.

## Power, battery and heat

- **Car power as an ignition signal.** Power connected or disconnected events are logged and trigger an immediate re-plan. Check with the fleet operator whether each vehicle's USB port stays powered with the ignition off. If it does, the phones never see "unplugged" and may drain the car battery over long parking periods.
- **Auto-boot.** Pixels can be set to boot on charger (see DEPLOYMENT). Galaxy phones typically show the charging animation and don't boot. If a Samsung phone's battery dies with the car off, it stays off until someone presses the power button. That's the main reason for the 15% "critical" cutoff: at that point the app stops testing and only logs. The watchdog emails you when a phone goes quiet.
- **Heat.** A phone on a dashboard in summer can pass 45 °C. The app stops testing above `max_battery_temp_c` and logs thermal status. Mount the phones out of direct sun (vent mount or under the dash), and use short, good-quality cables with adapters rated at least 18 W.
- **What the battery policy does:**
  - Plugged in: full schedule.
  - Unplugged: intervals × 2, and no heavy test below 60%.
  - Below 30%: intervals × 4, light tests only.
  - Below 15%: logging only.
  - A plugged-in phone never enters Doze, so test timing is exact while the car runs.

## Data and cost

- One heavy test (4 streams, 10 s download + 10 s upload) can move **0.5–1.5 GB on good 5G**. At one heavy test every 90 min of driving, a month can add up to tens of GB per phone. Set `data_budget.monthly_mb` to match each plan:
  - At 80% of the budget, heavy tests stop.
  - At 100%, only latency tests run.
  - You can also lower the heavy test's `duration_s`, or pass a byte limit.
- Find out each plan's **deprioritization threshold** (premium data). Results after the threshold are a different measurement, so record the plan details in your field log.
- Uploads hold the same lock as tests, so they never overlap. Uploads use cellular data too, but compressed JSONL is small: a few MB per day.

## Measurement validity checklist

- Wi-Fi is disabled on cellular phones, and the app also refuses to test unless the default network matches the path.
- `traffic.other_*` flags background traffic during a test, such as Play Store updates. Turn auto-updates off.
- The start and end radio snapshots, plus the ~1 Hz samples during the test, catch handovers and RAT changes within a test.
- **One fixed server.** Every test goes to your msak-server, so results are comparable across phones but reflect the path to *your* server. Note its location and upstream ISP in any write-up. If the analysis needs geographic diversity later, you can add M-Lab public servers through `msak.host`.
- **Clocks.** Phones use network time (`auto_time`). The server watchdog alerts on NTP loss. Records also carry monotonic time and the boot count.

## Privacy, IRB and agreements

- Vehicle tracks are personal data about the drivers. You need a data-use agreement with the fleet operator, driver notice or consent, and an IRB determination before deployment.
- The home-base coordinate is sensitive too. Coarsen or truncate locations near home base (and anywhere the vehicle stops for long periods) in anything you publish.
- Nothing is sent to M-Lab: you run your own msak-server. The server stores client IPs in msak archives, so add that to your data-management plan.
- On the phone, data sits in app-private storage. Uploads use TLS with key pinning, and each phone has its own revocable token. To revoke a lost phone, set `"disabled": true` for it in `/etc/quello/devices.json`.

## Operations

- **Field log.** For each phone record: install date, SIM ICCID and plan, vehicle, mount position, app and config version, and every incident ("phone found dead", "moved to van 3").
- **Remote control.** Everything in `config/default.json` can be changed on the server, and phones pick it up within 6 h. Bump `config_version` every time; every record carries it.
- **App updates.** Sideload with `adb install -r`. Keep the same signing key, or Android refuses the update.
- **Server backups.** Run a nightly rsync of `/var/lib/quello/data` and `/var/lib/quello/msak` to a second location. Phones also keep 30 days of sent data locally (`upload.keep_sent_days`).
- **Spares.** Keep one spare phone and SIM, pre-provisioned, so a failure costs a day instead of a week.
