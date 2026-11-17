#!/usr/bin/env bash
# Send an alert email via the local sendmail (msmtp-mta).
#
#   alert.sh [--unit UNIT] [--stdin] SUBJECT [BODY]
#
# --unit  appends the last 40 journal lines of UNIT to the body
# --stdin reads the body from stdin
# Failed sends are queued in $SPOOL and retried by the next call.
set -uo pipefail

[ -f /etc/quello/quello.env ] && . /etc/quello/quello.env
ALERT_TO=${ALERT_TO:?ALERT_TO not set in /etc/quello/quello.env}
ALERT_FROM=${ALERT_FROM:-quello@$(hostname -f 2>/dev/null || hostname)}
PREFIX=${ALERT_SUBJECT_PREFIX:-[quello-mm]}
SPOOL=/var/lib/quello/watchdog/unsent

unit="" from_stdin=0
while [ $# -gt 0 ]; do
  case "$1" in
    --unit) unit=$2; shift 2 ;;
    --stdin) from_stdin=1; shift ;;
    *) break ;;
  esac
done
subject=${1:?subject required}
body=${2:-}
[ "$from_stdin" = 1 ] && body="$(cat)"

if [ -n "$unit" ]; then
  body="$body

--- systemctl status $unit ---
$(systemctl status --no-pager "$unit" 2>&1 | head -20)

--- journalctl -u $unit (last 40) ---
$(journalctl -u "$unit" -n 40 --no-pager 2>&1)"
fi

msg="To: $ALERT_TO
From: $ALERT_FROM
Subject: $PREFIX $subject
Date: $(date -R)
Content-Type: text/plain; charset=UTF-8

Host: $(hostname)  Time: $(date -u +%FT%TZ)

$body
"

mkdir -p "$SPOOL"
send() { /usr/sbin/sendmail -t < "$1"; }

# Retry anything that failed earlier (e.g. network was down).
for f in "$SPOOL"/*.eml; do
  [ -e "$f" ] || continue
  send "$f" && rm -f "$f"
done

tmp=$(mktemp "$SPOOL/.XXXXXX")
printf '%s' "$msg" > "$tmp"
if send "$tmp"; then
  rm -f "$tmp"
  logger -t quello-alert "sent: $subject"
else
  mv "$tmp" "$SPOOL/$(date +%s)-$$.eml"
  logger -t quello-alert "FAILED to send (queued): $subject"
  exit 1
fi
