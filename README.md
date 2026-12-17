# Nexus — Android Remote Control Platform

A self-hosted remote-control system: an Android payload, a Telegram control
plane, and a peer-to-peer media transport. Everything here is source — no
prebuilt binaries, no third-party services beyond the Bot API.

```
nexus/
├── payload/           Android app (Java, no Gradle, no third-party libs)
│   ├── AndroidManifest.xml
│   ├── res/           resources (icons, accessibility config, admin policy)
│   └── src/com/zaka/nexus/
│       ├── App.java            process entry, crash handler
│       ├── Config.java         persisted runtime configuration
│       ├── core/               foreground service, boot + watchdog receivers
│       ├── tg/                 Telegram control plane (bot loop, commands, menus)
│       ├── p2p/                STUN discovery + UDP media transport
│       ├── admin/              device administration (anti-uninstall)
│       ├── rpc/                command router + one class per command family
│       ├── access/             accessibility engine, guard, layout dump, radar
│       ├── screen/             MediaProjection capture pipeline
│       ├── fs/                 file browser + pure-Java 7z writer
│       ├── apps/               package inventory and control
│       ├── device/             device metadata, shell execution
│       ├── keylog/             in-memory accessibility event ring
│       └── ui/                 launcher + consent + setup screens
├── viewer/            Operator console (Go, stdlib only) — P2P and relay
├── relay/             WebSocket relay (Go) — the path that always connects
├── tests/             JVM-level tests (permission scoring, 7z writer)
├── tools/             build and run scripts
├── deploy/            container entrypoint
└── .github/workflows/ APK build, Go tests, cross-platform binaries, Docker
```

**Docs:** [DEPLOY.md](DEPLOY.md) for build/deploy/CI, [IMPROVEMENTS.md](IMPROVEMENTS.md)
for what changed in 3.0 and why, [PROTOCOL.md](PROTOCOL.md) for the wire formats.

## Architecture

Three planes, deliberately separate:

**Control plane — Telegram.** The payload long-polls `getUpdates` over HTTPS.
There is no inbound listener and no web server, which is what makes it work from
behind carrier-grade NAT with no port forwarding, no dynamic DNS and no relay.
Commands, inline keyboards and file transfer all ride the same channel.

**Media plane — UDP peer-to-peer.** Screen frames go straight from the phone to
the operator's viewer: STUN discovers the public mapping, both sides punch, and
JPEG frames are fragmented across datagrams. No relay, no datacentre round trip,
no TCP head-of-line blocking. See `PROTOCOL.md` for the wire format.

**Trust plane — device administration.** Device admin plus an accessibility
guard intercepts the uninstall flow. See *Anti-uninstall* below for what this
does and does not guarantee.

The relay under `relay/` is still here and still works. It is no longer on the
control path; it exists for the one case P2P cannot solve (a symmetric NAT that
refuses traversal).

## What it does

| Area | Capability |
|---|---|
| Live screen | MediaProjection → JPEG → UDP P2P, adaptive FPS/quality, drop-not-queue pacing |
| Silent capture | Accessibility `takeScreenshot` path — no consent dialog, no capture indicator |
| Control | Tap, long-press, swipe, wheel, text injection, back/home/recents, lock/wake |
| Radar | Structural overlay drawing the node tree over any app, including secure surfaces |
| Files | Browse, download (resumable), upload (sequential chunking), delete, search, 7z archive |
| Apps | Inventory with icons, launch, force-stop, uninstall, per-package detail |
| Shell | Streaming command execution with hard timeouts |
| Keylog | Accessibility event ring (last 500, memory only), searchable |
| Permissions | Autonomous acquisition engine, grant re-assertion, graceful exit |
| System | Radio toggles, volume/media, app ops, package state, security sweep, self-removal |
| Survival | Sticky service, boot receiver, alarm watchdog, jittered backoff, bounded wakelock |
| Anti-uninstall | Device admin + accessibility interception + policy hard block (device owner) |

## Build the payload

Requires JDK 17 and an Android SDK with build-tools 35 + platform 35.

**Gradle** (what CI runs; the wrapper is committed):

```bash
export ANDROID_SDK_ROOT=/path/to/android-sdk
./gradlew :payload:assembleRelease
# -> payload/build/outputs/apk/release/payload-release.apk   (~173 KB)
```

**No Gradle** (4 seconds, no network — handy while iterating on Java):

```bash
TG_TOKEN=123456789:AA… ./tools/build_apk.sh
# -> build/nexus.apk
```

Both compile the same tree and stamp the same package identity. The Gradle
direct pipeline is `aapt2 → javac → d8 → zip → zipalign → apksigner`; a compile
error fails the build, it is not swallowed.

Product identity (package, version, Telegram token/owner, media defaults) lives
in `gradle.properties`. Nothing secret is committed: pass `-PnexusTgToken=…` or
an environment variable, or set the secrets in CI. Signing reads
`keystore.properties`; with none, the build uses `keystore/nexus.jks`
(`storepass`/`keypass`: `nexusdev` — replace before shipping).

## Configure the control plane

**This is the only mandatory step.** Without a token the payload runs but has no
control channel.

1. Create a bot with [@BotFather](https://t.me/BotFather) → copy the token.
2. Get your numeric chat id from [@userinfobot](https://t.me/userinfobot).
3. Set both in `payload/src/com/zaka/nexus/Config.java`:

```java
public static final String DEFAULT_TG_TOKEN    = "123456789:AAH…";
public static final long   DEFAULT_TG_OWNER    = 1217331417L;
public static final String DEFAULT_TG_PAIR_CODE = "change-me";
```

Rebuild, install, and open the app once. From then on the payload is managed
entirely from Telegram.

**Pairing.** If `DEFAULT_TG_OWNER` is left at `0`, the device is unpaired and
accepts a single `/pair <code>` from any chat, binding that chat. Change
`DEFAULT_TG_PAIR_CODE` per deployment — it is the only thing between a stranger
and full control during that window.

All settings are also in `SharedPreferences` (`nexus`), so one APK can be
re-targeted without a rebuild.

## Live control

On the phone, send `/screen`, then **Start P2P**. The bot replies with the
discovered endpoint and the media token:

```
🟡 Awaiting viewer
port: 51234
token: 9f2c…
```

On the operator machine:

```bash
cd viewer && go build -o ../build/nexus-viewer .

# direct P2P (lowest latency)
../build/nexus-viewer -endpoint 203.0.113.7:51234 -token 9f2c… -auth <console-token>

# or through the relay (works behind any NAT, and from a host with no UDP)
../build/nexus-viewer -relay wss://relay.example.com/ws/viewer -auth <password>
# → http://127.0.0.1:8777/
```

The viewer punches out; the phone completes the handshake from the other side,
so no inbound port is required on either end.

### The console

- Patches are drawn into the canvas as they arrive; a still screen costs nothing.
- HUD: fps, **measured one-way latency**, kB/s, and **Δ** — the share of frames
  that were patches. Δ above ~90% on a quiet screen means the incremental
  encoder is working; 0 means every frame is a keyframe.
- `Esc` back, `Tab` home, typing passes through, right-click long-press,
  shift-drag swipe, wheel scroll, Ctrl+wheel zoom, pinch zoom, fullscreen.
- A silent link shows `stale` instead of a frozen picture, and the tab asks for
  a keyframe when it regains focus.
- `/stats`, `/metrics`, `/healthz`. Binds loopback by default and **refuses** a
  public bind without `-auth`.

If the phone is behind a symmetric NAT the punch will not complete — the viewer
says so explicitly rather than showing a frozen screen, and you fall back to
`relay/`.

## Anti-uninstall

Two levels, and it matters which one you have:

| Level | Requirement | Effect |
|---|---|---|
| Device admin | one tap on a system dialog | Package manager refuses uninstall until admin is deactivated first |
| Device owner | provisioning (not grantable at runtime) | `setUninstallBlocked` — hard block, no user bypass |

The guard watches for:

- **Package installer** uninstall confirmation → presses Cancel, else Back
- **Settings → App info → Uninstall** → same
- **Admin deactivation screen** → backs out, then re-arms activation

This is a speed bump, not a wall. On a device with neither admin nor ownership,
the package manager will remove the app. What the guard buys is time: the
uninstall path is no longer one tap, and the resurrection path
(`BootReceiver` → `CoreService` → `UninstallGuard.armReRequest`) runs in the
window that opens.

The guard is structural, not text-only: it requires both a destructive control
*and* a reference to this package. A settings page that happens to say
"uninstall" about some other app is left alone — pressing Back there would be a
bug, not a defence.

## Device setup — one permission

1. Install and open. One screen, one button.
2. **Turn on accessibility** → the list opens → switch *Sync Service* on → back.
3. That is the whole interaction. A full-screen progress curtain appears and the
   burst runs underneath it: runtime permissions, all-files, device admin, then
   overlay and battery — all granted by the payload, none by the operator.

The curtain holds a 1 s minimum so it never flashes; a typical run lands at
1.4–1.8 s because the settings-page steps are OS-bound (an activity launch, a
toggle, a back press each). `perm.bench` reports the real numbers from that
device instead of a marketing claim.

If the accessibility toggle is greyed out (Android 13+, sideloaded), the screen
explains *App info → ⋮ → Allow restricted settings* after ~6 s and links it.

Later revocations are visible from the bot (`/perms`, `/guard`) and re-acquired
with `/perms` → **🚀 Grant all**.

## Testing

```bash
# P2P wire protocol — real sockets, two peers
cd viewer && go test ./... -v

# Permission scoring — the "never press a denial" rule
cd .. && javac -d /tmp/pt payload/src/com/zaka/nexus/util/PermText.java \
              tests/PermTextTest.java && java -cp /tmp/pt PermTextTest

# 7z writer — round-trips against the real binary
javac -cp $ANDROID_SDK_ROOT/platforms/android-35/android.jar -d /tmp/sz \
      payload/src/com/zaka/nexus/util/U.java \
      payload/src/com/zaka/nexus/fs/SevenZ.java tests/SevenZTest.java
java -cp /tmp/sz SevenZTest

# Relay (optional path)
cd relay && go test ./...
```

The viewer suite drives a synthetic payload over real UDP sockets: handshake,
single- and multi-fragment reassembly (out of order), input delivery with
per-packet ack, token rejection, drop-never-queue under backpressure, **a patch
frame with the 32-byte header over real UDP**, relay patch decoding, and the
fixed layout of the browser frame header. `make test` runs all three suites.

## Constraints

- `minSdk 24`, `targetSdk 34`, `compileSdk 35`.
- Payload APK stays well under 600 KB (~160 KB) — no AndroidX, no Kotlin
  runtime, no reflection-heavy libraries.
- Screen capture requires the device to be interactive.
- The viewer binds **loopback only**. Exposing it on `0.0.0.0` puts an
  unauthenticated control surface on the network.

## Known gaps

- No emulator here (`/dev/kvm` absent), so the APK compiles, dexes, signs and
  statically verifies, but capture, gestures, the grant burst and
  foreground-service transitions have not been exercised on a physical device.
- P2P does not traverse a symmetric NAT. The relay covers that case (the viewer
  now speaks it directly), so it is a latency difference rather than a wall:
  `-relay` instead of `-endpoint`.
- The all-files grant is a settings page, not a dialog, so it costs ~450 ms of
  the bootstrap no matter how fast the clicker is.

## Legal

For authorised testing on devices you own or have written permission to test.
