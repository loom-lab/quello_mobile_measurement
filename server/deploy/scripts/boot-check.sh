#!/usr/bin/env bash
# Run once at every boot by /etc/cron.d/quello (@reboot).
#
# systemd already starts msak-server and quello-ingest at boot. This script
# waits for them, runs the end-to-end endpoint check straight away (instead of
# waiting up to an hour), and emails a "server rebooted" notice saying whether
# the previous shutdown was clean or looked like a power loss / crash, how long
# the server was down, and whether the endpoint passed.
set -uo pipefail
[ -f /etc/quello/quello.env ] && . /etc/quello/quello.env
ALERT=/usr/local/lib/quello/alert.sh
SERVICES=(msak-server.service quello-ingest.service)

# Give the network and services time to come up.
sleep 60
for _ in $(seq 1 24); do   # up to 2 more minutes
  all=1
  for s in "${SERVICES[@]}"; do systemctl is-active --quiet "$s" || all=0; done
  [ "$all" = 1 ] && break
  sleep 5
done

# --- what happened before this boot? (needs persistent journald; install.sh sets it)
boot_ts=$(date -d "$(uptime -s)" +%s)
prev_last=$(journalctl -b -1 -n 1 -o short-unix --no-pager 2>/dev/null | awk 'NR==1 {print int($1)}')
if [ -z "$prev_last" ]; then
  how="unknown (no journal from the previous boot)"
  down="unknown"
elif journalctl -b -1 -n 300 --no-pager 2>/dev/null |
     grep -qE 'Reached target .*(Power-Off|Power Off|Reboot|Shutdown)|systemd-shutdown|Shutting down'; then
  how="clean shutdown or reboot"
  down="$(( (boot_ts - prev_last) / 60 )) min"
else
  how="UNCLEAN: the previous boot ended abruptly (power loss, kernel hang or hard reset)"
  down="$(( (boot_ts - prev_last) / 60 )) min (from the last log line before the outage)"
fi

/usr/local/lib/quello/endpoint-check.sh
last_check=$(tail -n 1 /var/lib/quello/endpoint-checks.jsonl 2>/dev/null)
if printf '%s' "$last_check" | grep -q '"ok": true'; then verdict="measurement endpoint OK"; else verdict="measurement endpoint FAILING"; fi

"$ALERT" "server rebooted: $verdict" "The server booted at $(date -u -d "@$boot_ts" +%FT%TZ).

Previous shutdown: $how
Last log before boot: $( [ -n "$prev_last" ] && date -u -d "@$prev_last" +%FT%TZ || echo unknown)
Approximate downtime: $down

--- services ---
$(systemctl --no-pager --lines=0 status "${SERVICES[@]}" 2>&1 | grep -E '●|Active:')

--- end-to-end endpoint check ---
$last_check

Phones keep their data while the server is down and upload it on their own once it is back."
logger -t quello-boot "boot notice sent: $how; $verdict"
exit 0
