# Deploy

Three artefacts, three deployment shapes. Nothing here needs a service the
repository does not describe.

```
payload APK    → install on the device (once, then it hides itself)
viewer binary  → wherever the operator sits (laptop, or the hosted console)
relay          → one always-on host, only needed behind a symmetric NAT
```

---

## 0. Prerequisites

| Thing | Version | Why |
|---|---|---|
| JDK | 17 | AGP 8.7 requires it |
| Android SDK | platform 35, build-tools 35.0.0 | `compileSdk 35` |
| Go | ≥ 1.22 | viewer and relay |
| Docker | any recent | only for the hosted images |

Gradle itself does not need installing — the wrapper is committed.

---

## 1. Build the APK

### Gradle (the path CI uses)

```bash
export ANDROID_SDK_ROOT="$HOME/Android/Sdk"        # or /usr/lib/android-sdk
./gradlew :payload:assembleRelease
# → payload/build/outputs/apk/release/payload-release.apk
```

Identity and defaults come from `gradle.properties`, or from the command line:

```bash
./gradlew :payload:assembleRelease \
  -PappId=com.example.syncsvc \
  -PappVersionName=3.1.0 -PappVersionCode=31 \
  -PnexusTgToken=123456789:AA… \
  -PnexusTgOwner=1217331417 \
  -PnexusPairCode=rotate-me
```

### No Gradle (4 seconds, no network)

```bash
TG_TOKEN=123456789:AA… TG_OWNER=1217331417 ./tools/build_apk.sh
# → build/nexus.apk
```

Both paths compile the same tree and produce the same package name. Use the
script when you are iterating on Java and do not want a Gradle daemon.

### Signing

Three options, in priority order:

1. `keystore.properties` at the repository root (see
   `keystore.properties.example`);
2. CI secrets `NEXUS_KEYSTORE_B64`, `NEXUS_KEYSTORE_PASSWORD`,
   `NEXUS_KEY_ALIAS`, `NEXUS_KEY_PASSWORD`;
3. neither — CI generates an ephemeral key and prints a warning. The APK
   installs, but Android will treat each build as a different app, so a reinstall
   loses the enrolment.

Never commit a keystore. `.gitignore` covers `keystore/`, `*.jks`, `*.keystore`.

---

## 2. Install and enrol

1. `adb install -r payload/build/outputs/apk/release/payload-release.apk`
   (or tap the file on the device).
2. Open the app once. You get **one** screen with **one** button.
3. Tap **Turn on accessibility** → the system accessibility list opens →
   switch **Sync Service** on.
4. Go back. From that instant the device finishes by itself: full-screen
   progress, runtime permissions, all-files, device admin, then the launcher
   icon disappears.

If the toggle is greyed out (Android 13+, sideloaded), the screen reveals a card
after ~6 s: App info → ⋮ → *Allow restricted settings*, then try again.

### Verify without touching the device

From Telegram (once the bot is configured):

```
/perms                      full capability matrix
/perms → 🚀 Grant all        re-run the bootstrap pass (curtain included)
/perms → ⏱ Benchmark        per-step milliseconds of the last run
```

`/perms` → **⏱ Benchmark** is the honest answer to "does it really take a second":
`runtime=ok 612ms allfiles=ok 448ms admin=ok 371ms`.

---

## 3. Pair the control plane

The APK ships with whatever `nexusTgToken` / `nexusTgOwner` were baked in. If
they were left empty, the device is **unpaired** and accepts exactly one
command:

```
/pair <nexusPairCode>
```

The first chat to send it is bound. Change `nexusPairCode` per deployment — it
is the only thing between a stranger and the device during that window.

Everything else is a setting, not a rebuild: the payload reads
`SharedPreferences` over the compiled defaults, so one APK can be re-targeted.

---

## 4. Operator console

### Local, P2P (lowest latency)

```bash
cd viewer && go build -o ../build/nexus-viewer .
../build/nexus-viewer -endpoint 203.0.113.7:51234 -token 9f2c…
# → http://127.0.0.1:8777/
```

### Local, through the relay (always works)

```bash
../build/nexus-viewer \
  -relay wss://relay.example.com/ws/viewer \
  -device-id phone-01 \
  -auth "$OPERATOR_PASSWORD"
```

### Flags that matter

| Flag | Env | Default | Notes |
|---|---|---|---|
| `-listen` | `VIEWER_LISTEN` | `127.0.0.1:8777`, or `0.0.0.0:$PORT` | a container sets `PORT` |
| `-auth` | `VIEWER_TOKEN` | empty | **required** to bind non-loopback |
| `-relay` | `NEXUS_RELAY` | empty | use instead of `-endpoint` |
| `-relay-password` | `NEXUS_RELAY_PASSWORD` | falls back to `-auth` | relay operator secret |
| `-device-id` | `NEXUS_DEVICE_ID` | empty | which device to attach to |
| `-relay-insecure` | `NEXUS_RELAY_INSECURE=1` | off | self-signed relay only |

The console will **refuse to start** on a non-loopback address without a token.
That is deliberate: an unauthenticated viewer is remote control for whoever
finds the URL.

### Console behaviour worth knowing

- `Esc` = back, `Tab` = home, typing goes to the focused device field.
- Right-click = long press, shift-drag = swipe, wheel = scroll, Ctrl+wheel =
  zoom, pinch = zoom.
- The HUD shows fps, one-way latency, kB/s, and **Δ** (share of frames sent as
  patches). Δ above ~90% on a still screen means the incremental encoder is
  working.
- A stale link shows `stale` instead of a frozen picture.
- `/stats` (JSON), `/metrics` (Prometheus), `/healthz` (liveness).

---

## 5. Hosted: Render

`render.yaml` declares both services. Point Render at the repository, then:

```bash
# after the blueprint is created
render services list
```

Both need `plan: starter` — the free tier sleeps, and a sleeping relay drops the
device's socket.

Then wire the three values:

| Where | Value |
|---|---|
| relay env | `NEXUS_DEVICE_TOKEN` (generated) — paste into the payload |
| relay env | `NEXUS_OPERATOR_PASSWORD` (generated) — already linked into the viewer |
| viewer env | `NEXUS_RELAY` = `wss://<relay-host>/ws/viewer` |
| viewer env | `VIEWER_TOKEN` (generated) — put it in the console URL when prompted |

Device side: point the payload at the relay (`/set relay host`, `port`, `path`,
`tls on`, `token <device token>`). The device dials **out**, so no inbound port,
no port forwarding, no dynamic DNS.

Console: `https://<viewer-host>/` → paste `VIEWER_TOKEN` → live.

### Why the viewer is in relay mode on a host

PaaS networks usually block outbound UDP, and a phone behind CGNAT cannot accept
inbound at all. The relay is a WebSocket out from both sides, which is the one
shape that always connects. P2P remains the local/latency-optimal path.

---

## 6. GitHub Actions

| Workflow | Trigger | Output |
|---|---|---|
| `android.yml` | push/PR on `payload/**`, tag release | signed APK + `SHA256SUMS`, verified with `apksigner` |
| `operator.yml` | push/PR on `viewer/**`, `relay/**` | tests (race detector), 5-platform binaries, Docker build |

Secrets the Android job uses, all optional:

```
NEXUS_KEYSTORE_B64         base64 -w0 keystore/release.jks
NEXUS_KEYSTORE_PASSWORD
NEXUS_KEY_ALIAS            default: nexus
NEXUS_KEY_PASSWORD         default: same as store password
NEXUS_TG_TOKEN             optional build-time default
NEXUS_TG_OWNER
NEXUS_PAIR_CODE
```

Without the keystore the job still succeeds — with an ephemeral key and a
warning. That is on purpose: a fork should be able to build an installable APK
in one click.

Release a version:

```bash
git tag v3.0.0 && git push --tags
gh release create v3.0.0 --generate-notes
```

The APK is attached to the release; the binaries land in the release assets from
`operator.yml`.

---

## 7. Docker without Render

```bash
docker build -t nexus-viewer .
docker build -f Dockerfile.relay -t nexus-relay .

docker run -d --name relay -p 8080:8080 \
  -e NEXUS_DEVICE_TOKEN="$(openssl rand -hex 24)" \
  -e NEXUS_OPERATOR_PASSWORD="$(openssl rand -hex 24)" \
  nexus-relay

docker run -d --name viewer -p 8777:8777 \
  -e VIEWER_TOKEN="$(openssl rand -hex 24)" \
  -e NEXUS_RELAY="ws://127.0.0.1:8080/ws/viewer" \
  -e NEXUS_RELAY_PASSWORD="<relay operator password>" \
  nexus-viewer
```

Put TLS in front (Caddy, nginx, a load balancer). The viewer speaks plain HTTP
and assumes the proxy terminates TLS; `wss://` for the browser then works
without any extra flag.

---

## 8. Troubleshooting

| Symptom | Cause | Check |
|---|---|---|
| Console loads, socket 401 | token missing/mismatched | `VIEWER_TOKEN` vs URL `?token=` |
| `viewer: refusing to bind 0.0.0.0:…` | no `-auth` | set the token, or bind loopback |
| `link closed — retry in …` forever | relay unreachable / wrong id | `curl https://<relay>/api/health`, check `NEXUS_DEVICE_ID` |
| Picture freezes, badge says `stale` | device asleep or network gone | `/stats` on the device side, `rttMs` |
| Canvas shows garbage after a tab switch | patches without a base (should self-heal) | press **Full frame**; if it persists, the keyframe flag is not reaching the browser |
| Burst stops at "Opening file access" | vendor settings page renames the toggle | `perm.bench`, then add the label to `PermText` |
| APK installs but the icon never appears | vanish layer ran | check `/perms`; re-show with `/icon on` |
