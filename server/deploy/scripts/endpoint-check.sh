#!/usr/bin/env bash
# Hourly end-to-end check of the measurement endpoint (run by /etc/cron.d/quello).
#
# The 5-minute watchdog only checks that the ports answer. This script runs
# real tests the way a phone does, against SERVER_IP (the address the phones use):
#   1. latency   msak latency1: HTTP authorize on MSAK_WS_PORT + UDP on MSAK_UDP_PORT
#   2. tput      msak throughput1: 1 stream, short download + upload
#   3. upload    HTTPS /healthz on INGEST_PORT, checked against the phones' pinned key
#
# If a check fails it restarts the service behind it, tests again, and emails
# if it still fails (edge-triggered: one email, a reminder every REALERT_HOURS,
# and a RECOVERED email). Every run appends one JSON line to
# /var/lib/quello/endpoint-checks.jsonl, so you also get an hourly server-side
# history. Self-test measurements use mids starting with "selfcheck-", which
# makes them easy to exclude from msak-server's archive.
#
#   endpoint-check.sh            normal run (root)
#   endpoint-check.sh --dry-run  run the tests and print the result only:
#                                no restarts, no email, no log file
set -uo pipefail

DRY=0
[ "${1:-}" = "--dry-run" ] && DRY=1

[ -f /etc/quello/quello.env ] && . /etc/quello/quello.env
HOST=${ENDPOINT_CHECK_HOST:-${SERVER_IP:-127.0.0.1}}
INGEST_PORT=${INGEST_PORT:-8443}
MSAK_WS_PORT=${MSAK_WS_PORT:-8080}
MSAK_UDP_PORT=${MSAK_UDP_PORT:-1053}
REALERT_HOURS=${REALERT_HOURS:-6}
QMSAK=${QMSAK:-/usr/local/bin/qmsak}
PIN_FILE=${PIN_FILE:-/etc/quello/tls/pin.txt}
LOG=${ENDPOINT_LOG:-/var/lib/quello/endpoint-checks.jsonl}
STATE=${WATCHDOG_STATE:-/var/lib/quello/watchdog/state}
ALERT=${ALERT_CMD:-/usr/local/lib/quello/alert.sh}
now=$(date +%s)

log() { logger -t quello-endpoint "$*"; [ "$DRY" = 1 ] && echo "$*" >&2; return 0; }
with_timeout() { local s=$1; shift; if command -v timeout >/dev/null; then timeout "$s" "$@"; else "$@"; fi; }

# Never run at the same time as the watchdog: both may restart services.
if [ "$DRY" = 0 ] && command -v flock >/dev/null; then
  exec 9>/run/lock/quello-check.lock
  flock -w 300 9 || { log "skipped: watchdog still holds the lock after 300 s"; exit 0; }
fi

# --- the three checks. Each sets <name>_ok (1/0) and <name>_msg (one line). ---
check_latency() {
  local out
  out=$(with_timeout 40 "$QMSAK" latency -server "$HOST:$MSAK_WS_PORT" -udp-port "$MSAK_UDP_PORT" \
        -duration 3s -mid "selfcheck-$now-lat" 2>/dev/null)
  latency_msg=$(printf '%s' "$out" | python3 -c '
import json, sys
try:
    r = json.load(sys.stdin)
except Exception:
    print("FAIL no output from qmsak"); sys.exit()
if r.get("error"):
    print("FAIL " + str(r["error"])[:200]); sys.exit()
rx, tx = r.get("packets_received") or 0, r.get("packets_sent") or 0
if rx == 0:
    print("FAIL 0/%d UDP packets returned" % tx); sys.exit()
print("OK %d/%d packets, loss %.1f%%, rtt avg %.1f ms" % (rx, tx, 100 * (r.get("loss") or 0), (r.get("rtt_avg_us") or 0) / 1000))')
  [[ $latency_msg == OK* ]] && latency_ok=1 || latency_ok=0
}

check_tput() {
  local out
  out=$(with_timeout 90 "$QMSAK" throughput -server "$HOST:$MSAK_WS_PORT" -streams 1 -duration 2s \
        -bytes 50000000 -mid "selfcheck-$now-tput" 2>/dev/null)
  tput_msg=$(printf '%s' "$out" | python3 -c '
import json, sys
try:
    r = json.load(sys.stdin)
except Exception:
    print("FAIL no output from qmsak"); sys.exit()
if r.get("error"):
    print("FAIL " + str(r["error"])[:200]); sys.exit()
subs = {s.get("subtest"): s for s in r.get("subtests") or []}
parts, bad = [], []
for name in ("download", "upload"):
    s = subs.get(name)
    if not s:
        bad.append(name + " missing"); continue
    if s.get("errors"):
        bad.append("%s: %s" % (name, str(s["errors"][0])[:120])); continue
    bps = s.get("goodput_bps") or 0
    if bps <= 0:
        bad.append(name + " moved no data"); continue
    parts.append("%s %.0f Mbps" % (name, bps / 1e6))
print(("FAIL " + "; ".join(bad)) if bad else ("OK " + ", ".join(parts)))')
  [[ $tput_msg == OK* ]] && tput_ok=1 || tput_ok=0
}

check_upload() {
  local pin err
  pin=$(cat "$PIN_FILE" 2>/dev/null)
  if [ -z "$pin" ]; then upload_ok=0; upload_msg="FAIL cannot read $PIN_FILE"; return; fi
  # -k skips CA validation (the cert is self-signed); --pinnedpubkey still
  # enforces the exact key the phones pin, so a changed key fails here too.
  if err=$(curl -sS -k --max-time 15 --pinnedpubkey "sha256//$pin" \
           "https://$HOST:$INGEST_PORT/healthz" 2>&1) && [ "$err" = "ok" ]; then
    upload_ok=1; upload_msg="OK /healthz answered with the pinned key"
  else
    upload_ok=0; upload_msg="FAIL ${err:0:200}"
  fi
}

run_checks() { check_latency; check_tput; check_upload; }

summary() {
  printf 'latency: %s\nthroughput: %s\nupload: %s\n' "$latency_msg" "$tput_msg" "$upload_msg"
}

# --- run, and repair once if needed --------------------------------------------
run_checks
restarted=()
if [ "$DRY" = 0 ] && [ $((latency_ok & tput_ok & upload_ok)) = 0 ]; then
  first=$(summary)
  [ $((latency_ok & tput_ok)) = 0 ] && restarted+=(msak-server.service)
  [ "$upload_ok" = 0 ] && restarted+=(quello-ingest.service)
  for u in "${restarted[@]}"; do
    log "end-to-end check failed; restarting $u"
    systemctl reset-failed "$u" 2>/dev/null
    systemctl restart "$u"
  done
  sleep 15
  run_checks
fi
all_ok=$((latency_ok & tput_ok & upload_ok))

# --- record ----------------------------------------------------------------------
line=$(NOW="$now" HOST="$HOST" ALL="$all_ok" LAT="$latency_msg" TP="$tput_msg" UP="$upload_msg" \
       RS="${restarted[*]:-}" python3 -c '
import json, os
print(json.dumps({
    "ts": int(os.environ["NOW"]), "host": os.environ["HOST"], "ok": os.environ["ALL"] == "1",
    "latency": os.environ["LAT"], "throughput": os.environ["TP"], "upload": os.environ["UP"],
    "restarted": os.environ["RS"].split(),
}))')

if [ "$DRY" = 1 ]; then
  echo "$line"
  [ "$all_ok" = 1 ]; exit
fi
echo "$line" >> "$LOG"
log "$( [ "$all_ok" = 1 ] && echo OK || echo FAIL ) | $(summary | tr '\n' '|')"

# --- alert (edge-triggered, shares state with the watchdog) ----------------------
mkdir -p "$STATE"
f="$STATE/endpoint"
if [ "$all_ok" = 1 ]; then
  if [ -f "$f" ]; then
    "$ALERT" "RECOVERED: measurement endpoint end-to-end check" \
      "The hourly end-to-end check passes again at $(date -u +%FT%TZ).

$(summary)" && rm -f "$f"
  elif [ ${#restarted[@]} -gt 0 ]; then
    "$ALERT" "measurement endpoint failed its hourly check and was restarted" \
      "Restarted: ${restarted[*]}. It passes now.

Before the restart:
$first

After:
$(summary)"
  fi
else
  send=1 subj="measurement endpoint FAILING end-to-end check"
  if [ -f "$f" ]; then
    if [ $((now - $(cat "$f"))) -lt $((REALERT_HOURS * 3600)) ]; then send=0; fi
    subj="STILL FAILING: $subj"
  fi
  if [ "$send" = 1 ]; then
    units=(); [ ${#restarted[@]} -gt 0 ] && units=(--unit "${restarted[0]}")
    "$ALERT" "${units[@]}" "$subj" \
      "The hourly end-to-end test against $HOST failed, and still failed after restarting: ${restarted[*]:-nothing}.
Phones cannot measure or upload until this is fixed.

$(summary)
History: $LOG" && echo "$now" > "$f"
  fi
fi

# --- optional dead-man's switch for this job ---------------------------------------
if [ -n "${ENDPOINT_HEALTHCHECK_URL:-}" ]; then
  if [ "$all_ok" = 1 ]; then
    curl -fsS -m 10 --retry 3 "$ENDPOINT_HEALTHCHECK_URL" >/dev/null 2>&1
  else
    curl -fsS -m 10 --retry 3 --data-raw "$(summary)" "$ENDPOINT_HEALTHCHECK_URL/fail" >/dev/null 2>&1
  fi
fi
exit 0
