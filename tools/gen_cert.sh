#!/usr/bin/env bash
# Generates a self-signed certificate for the relay.
#
# The payload accepts self-signed certificates (Config.DEFAULT_ALLOW_SELF_SIGNED),
# which makes this sufficient for a lab. Use a real CA certificate in production.
#
# The config is generated inline on purpose: minimal container images ship
# openssl without /usr/lib/ssl/openssl.cnf and then every invocation fails with
# a confusing "BIO_new_file" error.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/certs"
HOST="${1:-localhost}"

mkdir -p "$OUT"

if [ -f "$OUT/relay.crt" ] && [ -f "$OUT/relay.key" ]; then
  echo "certs already exist: $OUT/relay.crt"
  exit 0
fi

CONF="$(mktemp)"
trap 'rm -f "$CONF"' EXIT
cat > "$CONF" <<EOF
[req]
distinguished_name = dn
x509_extensions = ext
prompt = no

[dn]
CN = $HOST
O = Nexus Relay

[ext]
subjectAltName = DNS:$HOST,DNS:localhost,IP:127.0.0.1
basicConstraints = critical,CA:TRUE
keyUsage = critical,digitalSignature,keyEncipherment,keyCertSign
extendedKeyUsage = serverAuth
EOF

openssl req -x509 -newkey rsa:2048 -nodes \
  -keyout "$OUT/relay.key" \
  -out "$OUT/relay.crt" \
  -days 3650 \
  -config "$CONF" >/dev/null 2>&1

chmod 600 "$OUT/relay.key"
chmod 644 "$OUT/relay.crt"

echo "certificate: $OUT/relay.crt"
echo "private key: $OUT/relay.key"
echo
echo "Set relay/config.json: \"tls_cert\": \"certs/relay.crt\", \"tls_key\": \"certs/relay.key\""
