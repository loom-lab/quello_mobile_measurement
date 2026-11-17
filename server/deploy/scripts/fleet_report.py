#!/usr/bin/env python3
"""Summarize recent uploads per phone (used by the daily report email).

    python3 fleet_report.py [--hours 24] [--data /var/lib/quello/data]

Reads batches whose files were stored in the last N hours. Stdlib only.
"""
import argparse
import collections
import glob
import gzip
import json
import os
import time


def fmt_age(sec):
    if sec is None:
        return "never"
    h = sec / 3600
    return f"{h:.1f}h ago" if h < 48 else f"{h / 24:.1f}d ago"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--hours", type=float, default=24)
    ap.add_argument("--data", default="/var/lib/quello/data")
    ap.add_argument("--devices", default="/etc/quello/devices.json")
    a = ap.parse_args()
    now = time.time()
    cutoff = now - a.hours * 3600

    try:
        devices = json.load(open(a.devices)).get("devices", {})
    except OSError:
        devices = {}
    ids = sorted(set(devices) | {os.path.basename(p) for p in glob.glob(os.path.join(a.data, "*"))})

    print(f"Fleet report — last {a.hours:g} h — generated {time.strftime('%Y-%m-%d %H:%M UTC', time.gmtime(now))}\n")
    for dev in ids:
        meta = devices.get(dev, {})
        seen_file = os.path.join(a.data, dev, ".last_seen")
        last_seen = None
        if os.path.exists(seen_file):
            last_seen = now - int(open(seen_file).read().split()[0])
        counts = collections.Counter()
        status = collections.Counter()
        last_batt = None
        last_loc = None
        ntn_records = 0
        transports = collections.Counter()
        tput = collections.defaultdict(list)
        for f in glob.glob(os.path.join(a.data, dev, "*", "*.jsonl.gz")):
            if os.path.getmtime(f) < cutoff:
                continue
            try:
                with gzip.open(f, "rt") as fh:
                    for line in fh:
                        try:
                            r = json.loads(line)
                        except ValueError:
                            continue
                        t = r.get("type", "?")
                        counts[t] += 1
                        ts = r.get("ts_ms", 0)
                        if t == "battery" and (last_batt is None or ts > last_batt[0]):
                            last_batt = (ts, r.get("battery", {}))
                        if t in ("heavy_tcp", "light_tcp", "latency"):
                            status[f"{t}:{r.get('status')}"] += 1
                            snap = r.get("start") or {}
                            loc = snap.get("location")
                            if loc and (last_loc is None or ts > last_loc[0]):
                                last_loc = (ts, loc)
                            test = r.get("test") or {}
                            transports[f"{test.get('path_label', '?')}/{(snap.get('network') or {}).get('transport', '?')}"] += 1
                            for st in (r.get("result") or {}).get("subtests") or []:
                                if st.get("goodput_bps"):
                                    tput[f"{t}/{st['subtest']}"].append(st["goodput_bps"] / 1e6)
                        radio = r.get("radio") or (r.get("start") or {}).get("radio") or {}
                        if radio.get("ntn") is True:
                            ntn_records += 1
            except (OSError, EOFError):
                counts["corrupt_file"] += 1

        print(f"== {dev}  ({meta.get('model', '')} / {meta.get('carrier', '')})")
        print(f"   last contact: {fmt_age(last_seen)}")
        if last_batt:
            b = last_batt[1]
            print(f"   battery: {b.get('pct')}% charging={b.get('charging')} temp={b.get('temp_c')}C "
                  f"({fmt_age(now - last_batt[0] / 1000)})")
        if last_loc:
            l = last_loc[1]
            print(f"   last location: {l.get('lat'):.4f},{l.get('lng'):.4f} ±{l.get('acc_m')}m "
                  f"({fmt_age(now - last_loc[0] / 1000)})")
        print(f"   records: {dict(counts) or 'none'}")
        if status:
            print(f"   test status: {dict(status)}")
        if transports:
            print(f"   paths: {dict(transports)}")
        for k, v in sorted(tput.items()):
            v.sort()
            print(f"   {k}: n={len(v)} median={v[len(v) // 2]:.1f} Mb/s max={v[-1]:.1f}")
        if ntn_records:
            print(f"   ** satellite (NTN) records: {ntn_records}")
        print()


if __name__ == "__main__":
    main()
