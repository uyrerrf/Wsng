#!/usr/bin/env bash
# Builds (if needed) and starts the relay.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BIN="$ROOT/build/nexus-relay"
CONFIG="$ROOT/relay/config.json"

mkdir -p "$ROOT/build"

if [ ! -x "$BIN" ] || [ -n "$(find "$ROOT/relay" -name '*.go' -newer "$BIN" -print -quit 2>/dev/null)" ]; then
  echo "[build] compiling relay"
  (cd "$ROOT/relay" && go build -trimpath -ldflags="-s -w" -o "$BIN" .)
fi

if [ ! -f "$CONFIG" ]; then
  echo "[config] creating $CONFIG from the example"
  cp "$ROOT/relay/config.example.json" "$CONFIG"
  echo "[config] EDIT IT: set device_token and operator_password"
fi

if [ ! -f "$ROOT/certs/relay.crt" ]; then
  echo "[tls] no certificate yet — run tools/gen_cert.sh <host> for wss://"
fi

echo "[run] $BIN -config $CONFIG"
exec "$BIN" -config "$CONFIG"
