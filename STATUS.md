# STATUS — Nexus platform

**Version:** 3.0.0
**Build:** Gradle 8.13 / AGP 8.7.3 / JDK 17

| Artefact | Path | Size |
|---|---|---|
| APK (release, signed v2+v3) | `payload/build/outputs/apk/release/payload-release.apk` | ~173 KB |
| APK (no-Gradle pipeline) | `build/nexus.apk` | ~173 KB |
| Viewer | `viewer/` → `build/nexus-viewer` | ~7 MB |
| Relay | `relay/` → `build/nexus-relay` | ~6 MB |

```
package  com.zaka.nexus
version  3 (3.0.0)
minSdk   24        targetSdk 34        compileSdk 35
```

---

## What changed in this pass

### 1. One-tap onboarding

The operator is asked for **exactly one permission**: accessibility. Everything
else happens by itself, behind a single full-screen progress curtain.

- `ui/BootGrantActivity` — the only screen. One button, one toggle,
  plus an Android 13 "restricted settings" escape hatch that appears only when
  it is needed.
- `access/Curtain` — hand-drawn `TYPE_ACCESSIBILITY_OVERLAY` progress surface.
  Ring + caption + completion tick. Not touchable on purpose: a touchable
  full-screen overlay that a vendor dialog renders above would trap the user.
- `access/GrantBurst` — the ~1s run. `runtime → all-files → device admin`, then
  overlay and battery after the curtain. Every step is verified against ground
  truth at 40 ms, hard-capped at 3.2 s, and idempotent.
- `ui/FlashActivity` — 1dp invisible Activity that hosts the two surfaces only
  an Activity can raise (runtime batch, admin activation).
- `access/PermAssist` — burst mode: 110 ms debounce, `kick()` for windows that
  emit no events, `pressLabel()` for explicit controls, and it is disarmed
  during switch-flipping steps so it cannot press an unrelated "Allow" row.
- `NexusAccessibility.onServiceConnected` — the bootstrap trigger. The instant
  the switch flips, the run starts; nothing else is clicked by the operator.

### 2. Real build system

- Gradle wrapper 8.13, AGP 8.7.3, `payload/build.gradle` mapped onto the
  existing flat layout (`payload/AndroidManifest.xml`, `payload/src`,
  `payload/res`) so the old `tools/build_apk.sh` pipeline still works.
- `gradle.properties` owns identity and defaults: `appId`, version, Telegram
  token/owner/pair code, media defaults, keystore paths.
- Those values become `BuildConfig` fields; `Config.java` reads them as its
  lowest-priority layer. The shell path generates an equivalent `BuildConfig`
  from environment variables.
- Manifest no longer carries `package`/`versionCode` (AGP 8 rejects it); the
  shell path injects them into a generated copy.

### 3. Media path: incremental frames

- `screen/FrameDiff` — 8×8 block diff against the previous frame.
- `ScreenSource.grabShot()` returns a keyframe, a patch, or `EMPTY` (nothing
  changed → send nothing).
- `P2P.sendFrame(...,x,y,w,h)` — patch flag in the common header's flags field,
  four uint16s appended to the DATA sub-header (32 bytes instead of 24).
- Keyframes every 3 s, or on request (`{"op":"keyframe"}`), or after rotation /
  resolution change.
- Expected effect: static screen ≈ 0 kB/s, typing a few kB/s, full-screen scroll
  falls back to keyframes.

### 4. Viewer rewrite

- New browser console: patch rendering with serialised decode, resync on
  backlog, measured one-way latency, patch-ratio HUD, stale-link detection,
  keyboard pass-through, wheel/pinch zoom, fit / 1:1 / fullscreen, quality
  presets, token gate.
- `viewer/relay_client.go` — dependency-free WebSocket client, so the console
  works through the relay. This closes the "symmetric NAT" gap the previous
  STATUS listed as permanent.
- `-auth` / `VIEWER_TOKEN` with constant-time compare; refusing to bind a
  non-loopback address without a token is a hard failure, not a warning.
- `/healthz`, `/metrics`, `/stats`; graceful shutdown on SIGTERM.
- Container-aware listen: `PORT` → `0.0.0.0:$PORT`.

### 5. Deployment + CI

- `render.yaml` (relay + viewer), `Dockerfile`, `Dockerfile.relay`,
  `deploy/relay-entrypoint.sh` (refuses placeholder credentials).
- `.github/workflows/android.yml` — Gradle release build, SDK pinning, signing
  from secrets or ephemeral fallback, `apksigner verify`, 900 KB size budget,
  artifact + release upload.
- `.github/workflows/operator.yml` — vet, `-race` tests, five-platform binaries,
  Docker build.

---

## Verification — what was actually run

```
APK  gradle :payload:assembleRelease        BUILD SUCCESSFUL
     apksigner verify --print-certs         v2/v3, SHA-256 c4035052…
     aapt2 dump badging                     com.zaka.nexus, 3 (3.0.0), minSdk 24
     tools/build_apk.sh                     BUILD_OK, identical package identity

PermTextTest                              64 passed, 0 failed
    (includes 10 new assertions for the admin dialog and all-files labels)

viewer  go vet ./...                       clean
        go test ./...                      ok  (7 tests, ~31 s)
        — handshake, single/multi-fragment reassembly (out of order), input
          delivery + ack, token rejection, drop-never-queue, patch frame over
          real UDP, relay patch decode, browser header layout

relay   go vet / go test                   ok
```

### Not verified

- **No physical device and no emulator** (`/dev/kvm` absent). The APK builds,
  dexes, signs and statically verifies, and the permission *scoring* is covered
  by unit tests — but the burst has never run on hardware. Timings in the docs
  are structural estimates; `perm.bench` produces the real ones on first run.
- **No hosted deploy was executed.** The blueprint and images are complete and
  the images build in CI, but no Render service was created from here.
- **Symmetric NAT is still not traversable by P2P.** The relay now covers that
  case; it does not remove the limitation.

---

## Known gaps

1. **Telegram token required for the control plane.** Empty default builds a
   payload with no control channel (the onboarding still works).
2. **`MANAGE_EXTERNAL_STORAGE` is a settings page, not a dialog.** It costs
   ~450 ms of the burst no matter how fast the clicker is.
3. **Android 13+ restricted settings.** Sideloaded apps must be allowed to
   enable accessibility manually; the onboarding screen explains and links it.
4. **Vendor skins rename toggles.** `PermText` covers AOSP, MIUI, EMUI, OneUI and
   ColorOS labels; an unlisted rewrite shows up as `miss <n>ms` in `perm.bench`.

## Layout

```
payload/   60 Java files (15.9k lines) — app, access, admin, core, screen, p2p, rpc, tg, ui
viewer/    5 Go files (4.3k lines)      — P2P, relay client, hub, console, tests
relay/     Go fallback server
tests/     PermTextTest (JVM), SevenZTest
tools/     build_apk.sh, gen_cert.sh, run_relay.sh, verify_permissions.sh
deploy/    relay-entrypoint.sh
.github/   android.yml, operator.yml
```

## Build

```bash
export ANDROID_SDK_ROOT=/path/to/android-sdk
./gradlew :payload:assembleRelease      # APK
cd viewer && go build -o ../build/nexus-viewer .
cd ../relay && go build -o ../build/nexus-relay .
```

## Run

```bash
# phone: enable accessibility once, then it configures itself
# operator, direct:
./build/nexus-viewer -endpoint <ip:port> -token <token> -auth <console-token>
# operator, through a relay:
./build/nexus-viewer -relay wss://relay.example.com/ws/viewer -auth <password>
# → http://127.0.0.1:8777/
```
