#!/usr/bin/env bash
# Nexus payload build pipeline — aapt2 -> javac -> d8 -> zip -> zipalign -> apksigner
# No Gradle, no network, fully reproducible.
set -euo pipefail

# --- JDK selection -------------------------------------------------------
# Some sandboxes ship a system JDK whose conf/security symlinks dangle, which
# makes javac die with "Error loading java.security file". Prefer an explicit
# JAVA_HOME, then a self-contained JDK, then the system one — and verify before
# we pick it, so a broken JDK never silently poisons the build.
pick_jdk() {
  for cand in "${JAVA_HOME:-}" \
              /var/deepbot/sessions/*/home/jdk17 \
              /opt/jdk17 /opt/jdk-17; do
    [ -n "$cand" ] && [ -x "$cand/bin/javac" ] || continue
    if "$cand/bin/javac" -version >/dev/null 2>&1; then echo "$cand"; return 0; fi
  done
  return 1
}
if JDK="$(pick_jdk)"; then
  export JAVA_HOME="$JDK"
  export PATH="$JDK/bin:$PATH"
fi

SDK="${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}"
BT="$SDK/build-tools/35.0.0"
PLATFORM="$SDK/platforms/android-35/android.jar"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/payload"
OUT="$ROOT/build"

[ -x "$BT/aapt2" ] || { echo "aapt2 missing at $BT"; exit 1; }
[ -f "$PLATFORM" ] || { echo "android.jar missing at $PLATFORM"; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/classes" "$OUT/dex" "$OUT/gen"

echo "[1/7] compiling resources"
"$BT/aapt2" compile --dir "$SRC/res" -o "$OUT/compiled/res.zip"

echo "[2/7] linking resources + manifest"
# The manifest carries no package/version attributes (AGP 8 owns them), so the
# generated copy gets them injected here. One source of truth, two build paths.
APP_ID="${APP_ID:-com.zaka.nexus}"
VERSION_CODE="${VERSION_CODE:-3}"
VERSION_NAME="${VERSION_NAME:-3.0.0}"
sed "s|<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">|<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"$APP_ID\">|" \
  "$SRC/AndroidManifest.xml" > "$OUT/AndroidManifest.xml"

"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest "$OUT/AndroidManifest.xml" \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  -R "$OUT/compiled/res.zip" \
  --java "$OUT/gen" \
  --min-sdk-version 24 \
  --target-sdk-version 34 \
  --auto-add-overlay \
  --no-version-vectors 2>/dev/null || \
"$BT/aapt2" link -o "$OUT/base.apk" -I "$PLATFORM" --manifest "$OUT/AndroidManifest.xml" \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  -R "$OUT/compiled/res.zip" --java "$OUT/gen" --min-sdk-version 24 --target-sdk-version 34

# Gradle generates this from gradle.properties; the no-Gradle path has to emit
# an equivalent so the same Config.java compiles under both. Values come from
# the environment, so `TG_TOKEN=... ./tools/build_apk.sh` bakes a deployment
# without editing a tracked file.
mkdir -p "$OUT/gen/com/zaka/nexus"
cat > "$OUT/gen/com/zaka/nexus/BuildConfig.java" <<GEN
package com.zaka.nexus;
public final class BuildConfig {
    public static final boolean DEBUG = false;
    public static final String APPLICATION_ID = "${APP_ID}";
    public static final int VERSION_CODE = ${VERSION_CODE};
    public static final String VERSION_NAME = "${VERSION_NAME}";
    public static final String TG_TOKEN_DEFAULT = "${TG_TOKEN:-}";
    public static final long TG_OWNER_DEFAULT = ${TG_OWNER:-0}L;
    public static final String TG_PAIR_DEFAULT = "${TG_PAIR_CODE:-nexus}";
    public static final int FPS_DEFAULT = ${FPS:-20};
    public static final int QUALITY_DEFAULT = ${QUALITY:-60};
    public static final int WIDTH_DEFAULT = ${WIDTH:-720};
}
GEN

echo "[3/7] compiling java"
find "$SRC/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
set +e
javac -nowarn -source 11 -target 11 \
  -classpath "$PLATFORM" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt" 2> "$OUT/javac.log"
JRC=$?
set -e
grep -v 'bootstrap class path' "$OUT/javac.log" >&2 || true
if [ $JRC -ne 0 ]; then
  echo "COMPILE_FAILED ($JRC errors)"
  exit 1
fi

echo "[4/7] dexing"
"$BT/d8" --min-api 24 --lib "$PLATFORM" --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class' | sort)

echo "[5/7] packaging"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -X "$OUT/unsigned.apk" classes*.dex)

echo "[6/7] aligning"
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[7/7] signing"
KS="$ROOT/keystore/nexus.jks"
if [ ! -f "$KS" ]; then
  mkdir -p "$(dirname "$KS")"
  keytool -genkeypair -keystore "$KS" -alias nexus -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass nexusdev -keypass nexusdev \
    -dname "CN=Nexus, OU=Lab, O=Lab, L=NA, S=NA, C=US" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:nexusdev --key-pass pass:nexusdev \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$OUT/nexus.apk" "$OUT/aligned.apk"

"$BT/apksigner" verify --print-certs "$OUT/nexus.apk" | head -5
ls -l "$OUT/nexus.apk"
echo "BUILD_OK $OUT/nexus.apk"
