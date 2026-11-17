#!/usr/bin/env bash
# Quello watchdog, run every 5 min by quello-watchdog.timer (as root).
#
#  1. Each service must be active AND answer a functional probe. If not:
#     restart it (up to 3 attempts per run); email if it still fails.
#  2. Disk space, NTP sync, certificate expiry.
#  3. Fleet staleness: email when a phone hasn't checked in for STALE_HOURS.
#  4. Ping an external dead-man's switch (HEALTHCHECK_URL) so a dead box alerts.
#
# Alerts are edge-triggered with state files: one email when something breaks,
# a reminder every REALERT_HOURS, and a RECOVERED email when it clears.
set -uo pipefail

[ -f /etc/quello/quello.env ] && . /etc/quello/quello.env
INGEST_PORT=${INGEST_PORT:-8443}
MSAK_WS_PORT=${MSAK_WS_PORT:-8080}
MSAK_UDP_PORT=${MSAK_UDP_PORT:-1053}
STALE_HOURS=${STALE_HOURS:-12}
REALERT_HOURS=${REALERT_HOURS:-6}
MIN_FREE_PCT=${MIN_FREE_PCT:-10}
DATA=/var/lib/quello/data
STATE=/var/lib/quello/watchdog/state
ALERT=/usr/local/lib/quello/alert.sh
mkdir -p "$STATE"

now=$(date +%s)
problems=0

# --- edge-triggered alert helpers -------------------------------------------
bad() {   # bad KEY SUBJECT BODY [UNIT]
  local key=$1 subj=$2 body=$3 unit=${4:-} f="$STATE/$1"
  problems=$((problems + 1))
  if [ -f "$f" ]; then
    local last; last=$(cat "$f")
    [ $((now - last)) -lt $((REALERT_HOURS * 3600)) ] && return 0
    subj="STILL FAILING: $subj"
  fi
  if [ -n "$unit" ]; then
    "$ALERT" --unit "$unit" "$subj" "$body" && echo "$now" > "$f"
  else
    "$ALERT" "$subj" "$body" && echo "$now" > "$f"
  fi
}
ok() {    # ok KEY SUBJECT
  local f="$STATE/$1"
  if [ -f "$f" ]; then
    "$ALERT" "RECOVERED: $2" "Condition cleared at $(date -u +%FT%TZ)." && rm -f "$f"
  fi
}

# --- functional probes --------------------------------------------------------
probe_ingest() { curl -fsk --max-time 10 "https://127.0.0.1:${INGEST_PORT}/healthz" >/dev/null; }
probe_msak() {
  # Any HTTP response (404 on /) proves the TCP server is serving; UDP must be bound.
  local code
  code=$(curl -s -o /dev/null --max-time 10 -w '%{http_code}' "http://127.0.0.1:${MSAK_WS_PORT}/") || return 1
  [ "$code" != "000" ] || return 1
  ss -Huln "sport = :${MSAK_UDP_PORT}" | grep -q . || return 1
}

check_service() {  # check_service UNIT PROBE_FN
  local unit=$1 probe=$2 attempt
  if systemctl is-active --quiet "$unit" && $probe; then
    ok "svc-$unit" "$unit"
    return 0
  fi
  logger -t quello-watchdog "$unit unhealthy; attempting restart"
  for attempt in 1 2 3; do
    systemctl reset-failed "$unit" 2>/dev/null
    systemctl restart "$unit"
    sleep $((5 * attempt))
    if systemctl is-active --quiet "$unit" && $probe; then
      logger -t quello-watchdog "$unit recovered after restart attempt $attempt"
      # Restarted successfully: tell you once, but it's not a standing problem.
      "$ALERT" --unit "$unit" "$unit was down and was restarted (attempt $attempt)" \
        "The watchdog found $unit unhealthy and restarted it successfully."
      ok "svc-$unit" "$unit"
      return 0
    fi
  done
  bad "svc-$unit" "$unit is DOWN and restarts failed" \
    "The watchdog tried 3 restarts of $unit and it is still not healthy. Manual intervention needed." "$unit"
}

check_service quello-ingest.service probe_ingest
check_service msak-server.service probe_msak

# --- host checks -------------------------------------------------------------------
free_pct=$(df -P "$DATA" | awk 'NR==2 {gsub("%","",$5); print 100-$5}')
if [ "${free_pct:-100}" -lt "$MIN_FREE_PCT" ]; then
  bad disk "low disk: ${free_pct}% free on $DATA" "$(df -h "$DATA")"
else
  ok disk "disk space"
fi

if [ "$(timedatectl show -p NTPSynchronized --value 2>/dev/null)" = "no" ]; then
  bad ntp "server clock not NTP-synchronized" "$(timedatectl 2>&1)"
else
  ok ntp "NTP sync"
fi

if ! openssl x509 -checkend $((30 * 86400)) -noout -in /etc/quello/tls/server.crt >/dev/null 2>&1; then
  bad cert "TLS certificate expires within 30 days" \
    "Regenerate with gen-cert.sh and re-provision the pin on every phone BEFORE it expires."
else
  ok cert "TLS certificate expiry"
fi

# --- fleet staleness -----------------------------------------------------------------
if [ -f /etc/quello/devices.json ]; then
  while read -r dev; do
    [ -n "$dev" ] || continue
    seen_file="$DATA/$dev/.last_seen"
    if [ ! -f "$seen_file" ]; then
      continue  # never checked in yet (not deployed) — the daily report lists these
    fi
    last=$(awk '{print $1}' "$seen_file")
    age_h=$(( (now - last) / 3600 ))
    if [ "$age_h" -ge "$STALE_HOURS" ]; then
      bad "stale-$dev" "phone $dev silent for ${age_h}h" \
        "Last contact: $(date -u -d "@$last" +%FT%TZ) ($(cut -d' ' -f2- "$seen_file")).
Possible causes: car parked without power (battery died), app killed, SIM/data problem, phone off.
Check whether it fails to auto-boot when power returns."
    else
      ok "stale-$dev" "phone $dev checking in again"
    fi
  done < <(python3 -c '
import json
d = json.load(open("/etc/quello/devices.json")).get("devices", {})
print("\n".join(k for k, v in d.items() if not v.get("disabled")))')
fi

# --- dead-man's switch ----------------------------------------------------------------
if [ -n "${HEALTHCHECK_URL:-}" ]; then
  if [ "$problems" -eq 0 ]; then
    curl -fsS -m 10 --retry 3 "$HEALTHCHECK_URL" >/dev/null 2>&1
  else
    curl -fsS -m 10 --retry 3 --data-raw "problems=$problems" "$HEALTHCHECK_URL/fail" >/dev/null 2>&1
  fi
fi

logger -t quello-watchdog "run complete: $problems problem(s)"
exit 0
