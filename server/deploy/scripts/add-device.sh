#!/usr/bin/env bash
# Register a phone: generate its upload token, store only the token's SHA-256
# in /etc/quello/devices.json, and write a provisioning file for the laptop.
#
#   sudo add-device.sh px9-tmo-01 "Pixel 9" "T-Mobile"
#
# Re-running for an existing ID rotates its token.
set -euo pipefail
. /etc/quello/quello.env

ID=${1:?usage: add-device.sh <device-id> [model] [carrier]}
MODEL=${2:-}
CARRIER=${3:-}
[[ "$ID" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ ]] || { echo "bad device id"; exit 1; }

TOKEN=$(openssl rand -base64 33 | tr -d '\n=+/')
HASH=$(printf '%s' "$TOKEN" | sha256sum | cut -d' ' -f1)
REG=/etc/quello/devices.json
[ -f "$REG" ] || echo '{"devices":{}}' > "$REG"

python3 - "$REG" "$ID" "$HASH" "$MODEL" "$CARRIER" <<'EOF'
import json, os, sys
path, dev, h, model, carrier = sys.argv[1:]
reg = json.load(open(path))
reg.setdefault("devices", {})[dev] = {"token_sha256": h, "model": model, "carrier": carrier}
tmp = path + ".tmp"
with open(tmp, "w") as f:
    json.dump(reg, f, indent=2)
os.replace(tmp, path)
EOF
chown root:quello "$REG"; chmod 640 "$REG"

mkdir -p /etc/quello/provision && chmod 700 /etc/quello/provision
OUT=/etc/quello/provision/$ID.env
cat > "$OUT" <<EOF
DEVICE_ID=$ID
DEVICE_TOKEN=$TOKEN
SERVER_IP=$SERVER_IP
INGEST_PORT=$INGEST_PORT
SERVER_PIN=$(cat /etc/quello/tls/pin.txt)
EOF
chmod 600 "$OUT"
echo "Registered $ID. Provisioning file: $OUT"
echo "Copy it to your laptop (scp) and run tools/provision-phone.sh with it."
