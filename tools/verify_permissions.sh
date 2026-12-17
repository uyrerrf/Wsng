#!/usr/bin/env bash
# Verifies the permission contract of the built APK:
#  1. every permission the code asks for at runtime is declared in the manifest
#  2. the setup screen and its handler are actually in the dex
#  3. the APK signature is valid
set -euo pipefail
BT="${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}/build-tools/35.0.0"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="$ROOT/build/nexus.apk"

echo "[1/3] declared vs requested"
python3 - "$APK" "$ROOT" "$BT" <<'PY'
import re, subprocess, sys
apk, root, bt = sys.argv[1], sys.argv[2], sys.argv[3]
badging = subprocess.run([bt + '/aapt2', 'dump', 'badging', apk],
                         capture_output=True, text=True).stdout
declared = {m.group(1) for m in re.finditer(r"uses-permission: name='([^']+)'", badging)}
src = open(root + '/payload/src/com/zaka/nexus/access/PermGate.java').read()
requested = {'android.permission.' + p for p in re.findall(r"Manifest\.permission\.(\w+)", src)}
missing = requested - declared
if missing:
    print('  FAIL undeclared runtime permissions: ' + ', '.join(sorted(missing)))
    sys.exit(1)
print('  OK %d runtime permissions, all declared' % len(requested))
PY

echo "[2/3] setup screen present in dex"
TMP=$(mktemp -d)
unzip -o -q "$APK" classes.dex -d "$TMP"
DEC="$TMP/classes.dex"
strings "$DEC" > "$TMP/strings.txt"   # grep -q would SIGPIPE the pipe under pipefail
DUMP="$TMP/strings.txt"
for sym in 'Lcom/zaka/nexus/ui/SetupActivity;' 'Lcom/zaka/nexus/access/PermGate;'; do
  grep -qF "$sym" "$DUMP" || { echo "  FAIL missing class: $sym"; rm -rf "$TMP"; exit 1; }
done
for sym in onRequestPermissionsResult needsSetup prompt markAsked essentialGranted; do
  grep -qF "$sym" "$DUMP" || { echo "  FAIL missing method: $sym"; rm -rf "$TMP"; exit 1; }
done
rm -rf "$TMP"
echo "  OK"

echo "[3/3] signature"
"$BT/apksigner" verify "$APK" && echo "  OK"
echo "VERIFY_OK"
