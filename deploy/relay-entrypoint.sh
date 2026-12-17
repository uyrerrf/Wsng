#!/bin/sh
# Container entrypoint.
#
# Two jobs: map the platform's PORT onto the relay's -listen flag, and refuse to
# start with the shipped placeholder credentials. A relay that comes up with
# CHANGE_ME_DEVICE_TOKEN is open to anyone who reads this file.
set -eu

listen=":${PORT:-8080}"
dev_token="${NEXUS_DEVICE_TOKEN:-}"
op_pass="${NEXUS_OPERATOR_PASSWORD:-}"

if [ -z "$dev_token" ] || [ -z "$op_pass" ]; then
  echo "relay: NEXUS_DEVICE_TOKEN and NEXUS_OPERATOR_PASSWORD must be set" >&2
  exit 1
fi

if [ "$dev_token" = "CHANGE_ME_DEVICE_TOKEN" ] || [ "$op_pass" = "CHANGE_ME_OPERATOR" ]; then
  echo "relay: refusing to start with the example credentials" >&2
  exit 1
fi

exec /usr/local/bin/nexus-relay \
  -listen "$listen" \
  -web /app/web \
  -device-token "$dev_token" \
  -operator-password "$op_pass" \
  -max-devices "${NEXUS_MAX_DEVICES:-64}"
