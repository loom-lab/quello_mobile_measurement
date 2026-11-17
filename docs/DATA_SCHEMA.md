# Data schema (schema version 1)

Phones write **JSON Lines**: one JSON object per line. Lines are batched into gzip files and uploaded. On the server they land at:

```
/var/lib/quello/data/<device_id>/<server-UTC-date>/<batch_id>.jsonl.gz
```

msak-server also keeps its own server-side archival data (TCP_INFO and BBR state per stream, latency round-trips) in `/var/lib/quello/msak/`. To join the two, match the `mid` and the per-stream `uuid` in the client records against the server's records.

## Envelope (every record)

| field | meaning |
|---|---|
| `schema` | 1 |
| `type` | `heavy_tcp`, `light_tcp`, `latency`, `ran`, `battery`, `event` |
| `record_id` | UUID |
| `device_id` | provisioning ID, e.g. `px9-tmo-01` |
| `app_version`, `config_version` | which code and which config produced the record |
| `ts_ms` | **epoch milliseconds** (wall clock) when the record was written |
| `elapsed_realtime_ms` | monotonic ms since boot. Use it to detect wall-clock jumps. |
| `boot_count` | increments on every reboot. Use it to find power-loss gaps. |

## Test records: `latency`, `light_tcp`, `heavy_tcp`

A *cycle* is one scheduled run. Light cycle = `latency` + `light_tcp`. Heavy cycle = `latency` + `heavy_tcp`. On satellite the default policy runs `latency` only. Records from the same run share `test.cycle_id`.

```jsonc
{
  "type": "light_tcp",
  "test": { "cycle_id", "cycle_kind": "light|heavy", "trigger": "alarm|power_connected|vehicle|manual|…",
            "path_label": "cellular", "path_transport": "cellular", "mid", "wall_ms", "exit_code" },
  "plan": { "mobility": "HOME_PARKED|AWAY_PARKED|MOVING", "power": "CHARGING|BATTERY|LOW|CRITICAL",
            "light_min", "heavy_min", "light_throughput", "reasons": ["satellite_latency_only", …] },
  "status": "ok|error", "error": null,
  "start": Snapshot, "end": Snapshot,          // lat/lng at test start and end
  "result": { …qmsak JSON, see below… },
  "ran_samples": [ RadioSample, … ],           // ~1 Hz during the test (cached cell info)
  "traffic": { "app_rx_bytes", "app_tx_bytes", "mobile_rx_bytes", "mobile_tx_bytes",
               "other_rx_bytes", "other_tx_bytes" }  // other_* > 0 means background traffic during the test
}
```

**Snapshot**
```jsonc
{ "ts_ms",
  "location": { "lat", "lng", "acc_m", "alt_m", "vacc_m", "speed_mps", "speed_acc_mps",
                "bearing_deg", "fix_time_ms", "fix_age_ms", "provider", "mock" },
  "battery":  { "pct", "charging", "plugged", "status", "temp_c", "voltage_mv",
                "current_ua", "charge_counter_uah", "thermal_status", "power_save", "doze" },
  "network":  { "transport": "cellular|satellite|wifi|…", "satellite_transport", "validated",
                "not_metered", "link_down_kbps", "link_up_kbps", "iface", "wifi": {…} },
  "radio":    RadioSample (fresh) }
```

**RadioSample**
```jsonc
{ "ts_ms", "fresh",
  "carrier": { "sim_operator": "310260", "sim_operator_name", "sim_carrier_id", "sim_carrier_name",
               "network_operator", "network_operator_name", "network_country", "roaming", "sub_id" },
  "data_network_type": "LTE|NR|…",
  "display": { "network_type", "override": "NONE|LTE_CA|NR_NSA|NR_ADVANCED|…" }, // 5G NSA shows up here
  "ntn": true|false|null,           // ServiceState.isUsingNonTerrestrialNetwork() — SATELLITE
  "service": { "state", "roaming", "operator", "operator_numeric", "channel_number", "duplex_mode",
               "cell_bandwidths_khz": [20000, 10000], "registrations": [ … ] },
  "signal": { "level", "strengths": [ { "rat": "LTE", "rsrp", "rsrq", "rssnr", "cqi", "ta", … } ] },
  "cells": [ { "registered", "conn_status", "age_ms", "rat": "LTE|NR|WCDMA|GSM",
               "ci|nci", "pci", "tac", "earfcn|nrarfcn", "bands", "bw_khz", "mcc", "mnc",
               "sig": { "rsrp|ss_rsrp", "rsrq|ss_rsrq", "rssnr|ss_sinr", "csi_*", "cqi", "ta|ta_us", "level" } } ] }
```
`null` means the modem reported the value as unavailable. Neighbor cells are only included in fresh samples.

**`result` (throughput1)**: `mid`, `server`, `streams`, `duration_ms`, `cc`, `start_epoch_ms`, `end_epoch_ms`, and `subtests[]`. Each subtest has `subtest` (download or upload), `goodput_bps`, `rtt_us`, `min_rtt_us`, `app_bytes`, `elapsed_ms`, `timeseries[]` (`t_ms`, `goodput_bps`, `rtt_us` every 250 ms), `stream_detail[]` (`uuid`, `local_addr`, `remote_addr`, and the last measurement, which includes the server's TCPInfo), and `errors[]`.

**`result` (latency1)**: `packets_sent`, `packets_received`, `loss`, `rtt_min_us`, `rtt_avg_us`, `rtt_max_us`, `rtts_us[]`, and `error` if the test failed.

## Other records

- **`battery`** (every 5 min on power, every 15 min unplugged, and on every power change): `battery`, `plan`, `location` (the cheap fix from the scheduler tick), `network`, and `status` (outbox size, free storage, monthly data used, last error, whether the probe binary is present). This record doubles as the device heartbeat.
- **`ran`** (every 2 min while moving, every 30 min parked, scaled up on battery): `radio` (fresh), `location`, `network`, `mobility`. These records build the coverage map between tests.
- **`event`**: `event` is one of `state`, `power_connected`, `power_disconnected`, `power_battery_low`, `vehicle_transition`, `boot`, `service_start`, `provisioned`, `config_updated`, `test_skipped`, `error`. The event's data is in `details`.

## Analysis gotchas

- A `status: "ok"` test can still be contaminated. Check `traffic.other_*`, and compare the start and end `radio` for handovers and `network.transport` for path changes.
- `fix_age_ms` larger than about 30 s means the location is stale, usually from a cold GNSS start.
- To find satellite periods, look for `radio.ntn == true` or `network.transport == "satellite"`.
- To find power-loss gaps, look for a `boot` event with a jump in `boot_count`, or a gap in `battery` records.
