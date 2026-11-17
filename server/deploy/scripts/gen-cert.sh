#!/usr/bin/env bash
# Generate a self-signed TLS certificate for a bare IP address (no DNS needed)
# and print the public-key pin the phones use to trust it.
#
#   sudo gen-cert.sh 203.0.113.10 [days]
#
# The pin is the base64 SHA-256 of the certificate's SubjectPublicKeyInfo. As
# long as you keep the same KEY, you can re-issue the certificate (e.g. before
# expiry) and the pin stays the same: pass --reuse-key.
set -euo pipefail

reuse=0
if [ "${1:-}" = "--reuse-key" ]; then reuse=1; shift; fi
IP=${1:?usage: gen-cert.sh [--reuse-key] <server-ip> [days]}
DAYS=${2:-1095}
DIR=/etc/quello/tls
mkdir -p "$DIR"

if [ "$reuse" = 0 ] || [ ! -f "$DIR/server.key" ]; then
  openssl ecparam -name prime256v1 -genkey -noout -out "$DIR/server.key"
fi
openssl req -x509 -new -key "$DIR/server.key" -sha256 -days "$DAYS" \
  -subj "/CN=quello-mm-$IP" \
  -addext "subjectAltName=IP:$IP" \
  -addext "basicConstraints=critical,CA:FALSE" \
  -addext "keyUsage=critical,digitalSignature" \
  -addext "extendedKeyUsage=serverAuth" \
  -out "$DIR/server.crt"

chown root:quello "$DIR/server.key" "$DIR/server.crt" 2>/dev/null || true
chmod 640 "$DIR/server.key"
chmod 644 "$DIR/server.crt"

PIN=$(openssl x509 -in "$DIR/server.crt" -pubkey -noout \
  | openssl pkey -pubin -outform der \
  | openssl dgst -sha256 -binary | base64)
echo "$PIN" > "$DIR/pin.txt"
echo "Certificate: $DIR/server.crt (valid $DAYS days, SAN IP:$IP)"
echo "SPKI pin (give this to every phone): sha256/$PIN"
