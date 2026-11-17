# quello_mobile_measurement

This repo holds the code and documentation for a vehicle-mounted mobile broadband measurement unit. Android phones in fleet vehicles run [M-Lab msak](https://github.com/m-lab/msak) tests against our own msak-server. Each test is tied to a location, battery state, carrier and RAN context. Results are saved on the phone and uploaded opportunistically over HTTPS.

```
 Android phone (Pixel 9 / Galaxy S25)                     Ubuntu server (bare IP, no DNS)
┌─────────────────────────────────────────┐              ┌──────────────────────────────────┐
│ MeasurementService (FGS, type=location) │   ws :8080   │ msak-server  (throughput1 TCP,   │
│  ├ Scheduler ← Policy(home/away/moving, │─────────────▶│   latency1 UDP :1053)            │
│  │              power, heat, satellite) │   udp :1053  │                                  │
│  ├ qmsak (Go, wraps msak) — exec'd      │              │ quello-ingest  https :8443       │
│  ├ Radio: cells, NR/LTE signal, NTN     │  https :8443 │   POST /v1/upload (gzip JSONL,   │
│  ├ Locator: GNSS fix at start + end     │─────────────▶│        idempotent, sha256)       │
│  ├ RecordStore: spool → outbox → sent   │  (key-pinned │   GET  /v1/config (remote config)│
│  └ UploadWorker (WorkManager, backoff)  │  self-signed)│ watchdog.timer → restart → email │
└─────────────────────────────────────────┘              └──────────────────────────────────┘
```

## Measurements

| Type | What | Default cadence (on car power) |
|---|---|---|
| `heavy_tcp` | throughput1, 4 streams, 10 s download + 10 s upload | every 90 min moving / 4 h away / 24 h at home |
| `light_tcp` | throughput1, 1 stream, 3 s download + 3 s upload | every 10 min moving / 30 min away / 2 h at home |
| `latency` | latency1 UDP RTT and loss, 5 s (before every throughput test) | same as light + heavy |
| `ran` | serving and neighbor cells, signal, 5G NSA state, bandwidths, satellite flag | every 2 min moving / 30 min parked, and ~1 Hz during every test |
| `battery` | battery %, charging, temperature, thermal state, current, and a status heartbeat | every 5 min (15 min unplugged) |

When the phone is unplugged, low on battery, hot, over its data budget or on satellite, the schedule scales back. The policy is in [Policy.kt](android/app/src/main/java/edu/msu/quello/mm/Policy.kt) and is tunable from the server via [config/default.json](config/default.json).

## Layout

| Path | Contents |
|---|---|
| [probe/](probe/) | `qmsak`: a Go wrapper around the msak client library that prints JSON. It is cross-compiled for Android. |
| [android/](android/) | Kotlin app |
| [server/](server/) | `quello-ingest` (Go, stdlib only), plus systemd units, watchdog, email alerts and the install script in [server/deploy/](server/deploy/) |
| [config/default.json](config/default.json) | Fleet config. It is bundled into the APK and served from `/etc/quello/config/`. |
| [tools/](tools/) | `build-probe.sh` (NDK cross-compile) and `provision-phone.sh` (one-command phone setup over adb) |
| [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) | Server install, app build, phone provisioning, bench-test plan |
| [docs/DATA_SCHEMA.md](docs/DATA_SCHEMA.md) | Every record type and field |
| [docs/LOGISTICS.md](docs/LOGISTICS.md) | Satellite, the future LEO CPE, power and heat, data budgets, IRB, operations |

## Quick start

```bash
# server
sudo server/deploy/install.sh <public-ip>
sudo add-device.sh px9-tmo-01 "Pixel 9" "T-Mobile"
```

On the laptop, build the probe:
```bash
tools/build-probe.sh
```
Then build the APK in Android Studio (open `android/`), and provision a phone:
```bash
tools/provision-phone.sh px9-tmo-01.env
```

Tests:
```bash
cd server && go test ./...
```
And for the app (needs the Android SDK):
```bash
cd android && ./gradlew test
```
