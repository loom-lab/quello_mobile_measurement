#!/usr/bin/env bash
# Install / upgrade the Quello measurement server on Ubuntu 22.04+.
# Run from a checkout of this repo:   sudo server/deploy/install.sh <public-ip>
#
# Idempotent: safe to re-run for upgrades (keeps certs, devices, config).
set -euo pipefail
MSAK_VERSION=${MSAK_VERSION:-v0.4.7}
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
IP=${1:-}

[ "$(id -u)" = 0 ] || { echo "run as root"; exit 1; }

echo "== packages"
apt-get update -qq
# build-essential: msak-server uses cgo for TCP_INFO / congestion control.
apt-get install -y -qq golang-go build-essential msmtp-mta curl openssl python3 ufw ca-certificates cron >/dev/null
export PATH=/usr/local/go/bin:$PATH
if ! go version 2>/dev/null | grep -qE 'go1\.(2[2-9]|[3-9][0-9])'; then
  echo "Ubuntu's Go is too old; installing Go 1.23 to /usr/local/go"
  rm -rf /usr/local/go
  curl -fsSL "https://go.dev/dl/go1.23.4.linux-$(dpkg --print-architecture).tar.gz" | tar -C /usr/local -xz
fi

echo "== user and directories"
id quello >/dev/null 2>&1 || useradd --system --home /var/lib/quello --shell /usr/sbin/nologin quello
install -d -o quello -g quello -m 750 /var/lib/quello /var/lib/quello/data /var/lib/quello/msak
install -d -o root -g root -m 755 /var/lib/quello/watchdog
install -d -o root -g quello -m 750 /etc/quello /etc/quello/config /etc/quello/tls
install -d -m 755 /usr/local/lib/quello

if [ ! -f /etc/quello/quello.env ]; then
  [ -n "$IP" ] || { echo "first install needs the public IP: install.sh <ip>"; exit 1; }
  sed "s/^SERVER_IP=.*/SERVER_IP=$IP/" "$HERE/quello.env.example" > /etc/quello/quello.env
  echo "!! Edit /etc/quello/quello.env (ALERT_TO etc.) and /etc/msmtprc before relying on alerts."
fi
. /etc/quello/quello.env
[ -f /etc/msmtprc ] || { install -m 600 "$HERE/msmtprc.example" /etc/msmtprc; echo "!! Edit /etc/msmtprc"; }
[ -f /etc/quello/devices.json ] || echo '{"devices":{}}' > /etc/quello/devices.json
chown root:quello /etc/quello/devices.json; chmod 640 /etc/quello/devices.json
[ -f /etc/quello/config/default.json ] || install -m 644 "$REPO/config/default.json" /etc/quello/config/default.json

echo "== TLS"
[ -f /etc/quello/tls/server.crt ] || "$HERE/scripts/gen-cert.sh" "$SERVER_IP"

echo "== build binaries"
export GOPATH=/root/go GOFLAGS=-mod=mod
(cd "$REPO/server" && go build -trimpath -o /usr/local/bin/quello-ingest ./cmd/quello-ingest)
# qmsak (the phones' test client) is also used by the hourly end-to-end check.
(cd "$REPO/probe" && go build -trimpath -o /usr/local/bin/qmsak .)
GOBIN=/usr/local/bin go install "github.com/m-lab/msak/cmd/msak-server@$MSAK_VERSION"

echo "== kernel: BBR + socket buffers for high-throughput tests"
cat > /etc/sysctl.d/90-quello-msak.conf <<'EOF'
net.core.default_qdisc = fq
net.ipv4.tcp_congestion_control = bbr
net.ipv4.tcp_allowed_congestion_control = reno cubic bbr
net.core.rmem_max = 67108864
net.core.wmem_max = 67108864
net.ipv4.tcp_rmem = 4096 131072 67108864
net.ipv4.tcp_wmem = 4096 65536 67108864
EOF
echo tcp_bbr > /etc/modules-load.d/tcp_bbr.conf
modprobe tcp_bbr || true
sysctl --system >/dev/null

echo "== scripts and units"
install -m 755 "$HERE/scripts/alert.sh" "$HERE/scripts/watchdog.sh" /usr/local/lib/quello/
install -m 755 "$HERE/scripts/endpoint-check.sh" "$HERE/scripts/boot-check.sh" /usr/local/lib/quello/
install -m 755 "$HERE/scripts/fleet_report.py" /usr/local/lib/quello/
install -m 755 "$HERE/scripts/gen-cert.sh" "$HERE/scripts/add-device.sh" /usr/local/sbin/
install -m 644 "$HERE"/systemd/*.service "$HERE"/systemd/*.timer /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now msak-server.service quello-ingest.service
systemctl enable --now quello-watchdog.timer quello-report.timer
systemctl restart msak-server.service quello-ingest.service

echo "== cron: reboot notice + hourly end-to-end endpoint check"
install -m 644 "$HERE/cron/quello" /etc/cron.d/quello
systemctl enable --now cron >/dev/null

echo "== boot: never wait at the GRUB menu after a power loss"
# After an unclean shutdown Ubuntu's GRUB shows its menu ("recordfail"), and on
# some installs it waits there for a keypress, so the server never comes back.
if command -v update-grub >/dev/null && [ -d /etc/default/grub.d ]; then
  printf 'GRUB_RECORDFAIL_TIMEOUT=10\n' > /etc/default/grub.d/90-quello.cfg
  update-grub >/dev/null 2>&1 || echo "   (update-grub failed; check /etc/default/grub.d/90-quello.cfg)"
fi

echo "== firewall"
ufw allow OpenSSH >/dev/null
ufw allow "$INGEST_PORT/tcp" >/dev/null
ufw allow "$MSAK_WS_PORT/tcp" >/dev/null
ufw allow "$MSAK_WSS_PORT/tcp" >/dev/null
ufw allow "$MSAK_UDP_PORT/udp" >/dev/null
ufw --force enable >/dev/null

echo "== journald: keep logs across reboots, cap size"
mkdir -p /etc/systemd/journald.conf.d
printf '[Journal]\nStorage=persistent\nSystemMaxUse=1G\n' > /etc/systemd/journald.conf.d/quello.conf
systemctl restart systemd-journald

sleep 3
systemctl --no-pager --lines=0 status msak-server quello-ingest || true
echo
echo "== end-to-end endpoint check (dry run)"
/usr/local/lib/quello/endpoint-check.sh --dry-run || echo "!! endpoint check FAILED: see above"
echo
echo "Done. SPKI pin: sha256/$(cat /etc/quello/tls/pin.txt)"
echo "Next: send a test alert:  sudo /usr/local/lib/quello/alert.sh 'test alert' 'hello'"
echo "      register phones:    sudo add-device.sh px9-tmo-01 'Pixel 9' 'T-Mobile'"
