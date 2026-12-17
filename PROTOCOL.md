# Protocol

Three protocols, three jobs. They never share a connection.

| Plane | Transport | Direction | Purpose |
|---|---|---|---|
| Control | HTTPS long-poll to `api.telegram.org` | outbound only | commands, menus, files |
| Media | UDP, hole-punched | peer-to-peer | screen frames, input |
| Relay | TLS + WebSocket | outbound | fallback when P2P traversal fails |

The device never listens on a port. Nothing is exposed inbound, which is the
whole reason this works from behind carrier NAT.

---

## 1. Control plane — Telegram

Standard Bot API. No custom server, no webhook. The payload calls:

```
POST https://api.telegram.org/bot<token>/getUpdates
     timeout=45&offset=<n>&limit=100&allowed_updates=message,callback_query
```

### Offset discipline

`offset` is persisted **before** the update is dispatched. A process death
mid-command therefore loses the command rather than replaying it. Replaying is
not a cosmetic bug — "uninstall app X" twice is a different outcome than once.

### Dispatch

```
text starts with "/"  → command      "/screen", "/files /sdcard"
text otherwise        → shell         executed directly, output returned
callback_query        → inline button  data is "<verb>[:<arg>[:<arg>]]"
```

Callback data is capped at 64 bytes by the API and is **silently truncated**
past that, which then dispatches to the wrong handler. Every builder in
`TgMenus` stays inside the budget by construction; paths and JSON never go in
callback data.

### Auth

A chat must be in the allowlist (`Config.tgOwner`) or the update is dropped and
logged. While unpaired (`tgOwner == 0`) exactly one command is accepted:
`/pair <code>`. Anything else is refused. The first successful pairing binds
that chat and closes the window.

### Flood control

`429` carries `retry_after`. The loop sleeps exactly that long. Retrying
immediately escalates the ban interval — this is not optional politeness.

### Fatal errors

`401 Unauthorized` / `404 Not Found` mean the token was revoked or is malformed.
The loop stops rather than spinning: no amount of retrying fixes a dead token,
and a hot loop against the API gets the bot banned outright.

---

## 2. Media plane — P2P over UDP

### Wire format

Fixed 12-byte header, big endian:

```
 0        1        2        3
+--------+--------+--------+--------+
| 'N'    | 'X'    | '2'    | 'P'    |   magic
+--------+--------+--------+--------+
| version| type   | flags (2 bytes)   |
+--------+--------+--------+--------+
| sequence (4 bytes)                |
+--------+--------+--------+--------+
| body …                            |
```

`version = 2`. A peer speaking any other version is dropped, not negotiated
with — there is exactly one implementation on each side.

### Types

| Code | Name | Body | Notes |
|---|---|---|---|
| 1 | `HELLO` | JSON `{t,token,v,attempt,ts}` | opens the punch |
| 2 | `HELLO_ACK` | — | handshake complete |
| 3 | `PUNCH` | — | NAT keepalive / mapping probe |
| 4 | `PUNCH_ACK` | — | |
| 5 | `DATA` | see below | media frame fragment |
| 6 | `NACK` | frame id | loss signal (never retransmitted) |
| 7 | `PING` | 4-byte timestamp | |
| 8 | `PONG` | 4-byte timestamp echoed | RTT = now − echo |
| 9 | `BYE` | — | graceful close |
| 10 | `INPUT` | 4-byte id + JSON | reliable |
| 11 | `INPUT_ACK` | — (id in **sequence** field) | |
| 12 | `STAT` | JSON | unreliable device → viewer |

### Flags (offset 6, 2 bytes, big endian)

| Bit | Name | Meaning |
|---|---|---|
| 0 | `FLAG_PATCH` | payload is a sub-rectangle of the frame, not a whole frame |

A peer that does not know the flag still parses the rest of the datagram
correctly; it draws the patch at the origin and self-corrects on the next
keyframe. Deliberate degradation instead of a parse error — an old viewer stays
usable against a new device.

> **The ack id lives in the sequence field, not the body.** `INPUT_ACK` and
> `PONG` both carry their identifier at offset 8, because the body is empty.
> Reading it from offset 12 — where a body *would* start — never matches, and
> the sender then retransmits every input until it gives up. This is exactly the
> bug the integration test `TestInputDeliveryAndAck` pins down.

### DATA sub-header (24 bytes, or 32 with the patch flag)

```
12      13      14      15
+-------------------------+
| frame id (4)            |
+------+------+-----+-----+
| frag | frag |           |
| count| idx  |           |
+------+------+-----+-----+
| capture timestamp (4)   |
+-------------------------+
| x (2)  y (2)            |   ← only when FLAG_PATCH
| w (2)  h (2)            |   ←
+-------------------------+
| payload …               |
```

- `frag count` / `frag idx`: big endian, 16-bit, max 2048 fragments.
- Payload chunk: 1200 bytes — under the 1280 IPv6 minimum MTU once headers are
  counted, so no path fragmentation.
- A single-fragment frame (`count == 1`) takes a zero-copy fast path.
- With `FLAG_PATCH` the receiver must skip 32 bytes, not 24. Reading it with the
  short header offsets every subsequent patch by eight bytes, which decodes to a
  JPEG that renders as grey — and looks like a device bug, not a parser bug.

### Incremental frames (why patches exist)

The device diffs the captured bitmap against the previous frame in 8×8 blocks
(`screen/FrameDiff.java`) and sends one of three things:

| Result | Sent | Cost |
|---|---|---|
| nothing changed | **nothing** — the tick is skipped | 0 bytes |
| changed < 55% of blocks | a crop of the bounding rectangle | a few kB |
| changed ≥ 55%, or 3 s since the last one | a full frame (keyframe) | ~50 kB |

Consequences worth knowing:

- An idle screen costs **zero** bandwidth. This is what lets a session stay up
  for hours without cooking the phone.
- A patch is meaningless without the frame it patches, so a new viewer is primed
  with the last **keyframe**, never the last patch.
- A browser that drops a patch has silently diverged; it must ask for a keyframe
  (`{"op":"keyframe"}`) rather than continue.
- Rotation, resolution change and `width` changes reset the diff and force the
  next frame to be a keyframe.

### Reassembly

A window of at most 8 in-flight frames. When it is full, the **oldest** frame
is evicted. Frames older than 1500 ms are useless and dropped.

This is lossy on purpose. A JPEG split over a dozen datagrams is not worth
retransmitting: by the time the retransmit lands, two newer frames exist and the
operator is looking at the past. **Media is never queued.**

### Reliability

| Direction | Guarantee |
|---|---|
| device → viewer (frames) | unreliable, drop-oldest |
| viewer → device (input) | reliable, retransmit ≤ 8× every 180 ms |
| device → viewer (stat) | unreliable |

Input is reliable because a lost tap is invisible to the operator. Frames are
not, because a late frame is worse than no frame.

### Handshake

```
viewer                                    device
  |                                          |
  |-- HELLO {token} ------------------------>|   (also opens our NAT mapping)
  |                                          |
  |<--------------------------- HELLO_ACK ---|
  |                       [established]      |
  |                                          |
  |<=========== DATA (screen frames) ========|
  |                                          |
  |============ INPUT (tap, text) ==========>|
  |<------------ INPUT_ACK ------------------|
```

Both sides punch. Whichever completes second carries the handshake: the viewer
normally initiates because it has an endpoint first, but the device completes
just as well if it learns the viewer's address out of band.

**Token check.** A `HELLO` whose token does not match is dropped silently. This
is the only authentication on an open UDP port — a guessable token lets a
stranger on the same network attach to the stream, which is why
`Config.p2pToken()` generates 128 bits rather than using a fixed string.

### Coordinates

Input coordinates are **normalized 0–1000**, mapped to real pixels on the device
via `AccessibilityService` screen rect. The viewer never needs to know the
device resolution, and a frame downscaled for bandwidth still lands on the right
pixel. A tap with unavailable metrics is dropped rather than guessed — a guessed
coordinate lands on whatever control happens to be there.

### Control ops (viewer → device)

| `op` | Body | Effect |
|---|---|---|
| `tap` | `x`,`y` (0–1000) | tap |
| `long` | `x`,`y`,`ms` | long press |
| `swipe` | `x1`,`y1`,`x2`,`y2`,`ms` | swipe |
| `wheel` | `x`,`y`,`dir`,`amount` | scroll |
| `text` | `text` | type into the focused field |
| `key` | `code` (1 back, 2 home, 3 recents, 4 notifications, 5 lock, 6 wake) | global action |
| `config` | `quality`,`fps`,`width` | operator override of adaptation |
| `keyframe` | — | force a full frame now |
| `stop` | — | end the session |

### Adaptation

Runs on the pump thread at most twice per second:

```
RTT > 220 ms  or  loss > 5%     →  quality −8  →  width −80  →  fps −2
clean for 3 s (hysteresis)      →  fps +1     →  width +40  →  quality +4
```

Quality drops before frame rate: a blurry 30 fps is far more usable for remote
control than a sharp 5 fps. The 3-second recovery window exists to stop the
classic oscillation between two adjacent quality levels.

---

## 3. Relay (the path that always works)

The relay is not a fallback in the "we hope not to need it" sense: it is the
only transport that works when the phone is behind a symmetric or carrier-grade
NAT, and the only one that works from a hosting provider that blocks outbound
UDP. The viewer speaks it directly (`viewer/relay_client.go`), so a hosted
console can watch a device without any UDP at all.

```
phone ──wss──► relay ──wss──► viewer ──ws (same origin)──► browser
```

The viewer connects to `/ws/viewer?id=<device>&token=<operator password>`, then
receives `SCREEN` frames whose JSON header carries the same patch fields as the
UDP extension:

```json
{"seq":42,"ts":1699999999,"w":720,"h":1600,"x":0,"y":540,"pw":720,"ph":260,"full":false}
```

A header without `"full"` means a whole frame — that is what a payload built
before the patch extension sends, and treating it as such keeps old devices
working.

### Browser wire format

The viewer multiplexes all tabs over one WebSocket. Binary messages are a fixed
17-byte header plus the JPEG:

```
 0       1    2    3    4    5    6    7    8
+-------+----+----+----+----+----+----+----+----+
| flags |  x (u16) |  y (u16) |  w (u16) |  h (u16) |
+-------+----+----+----+----+----+----+----+----+
 9        10   11            14   15            18
+---------+----+-------------+----+-------------+-------+
| lat u16 |   ts (u32)      |     len (u32)     | jpeg… |
+---------+-----------------+-------------------+-------+
```

`lat` is the viewer's one-way estimate (arrival − capture, less the running
clock-offset baseline). It is computed once, in the viewer, because the device
stamp is monotonic-since-boot and the browser has no way to relate it to its own
epoch.

### Timestamps are monotonic, not wall clock

Both transports carry `elapsedRealtime()` in their 32-bit stamp field. A wall
clock does not fit in 32 bits — truncating `System.currentTimeMillis()` produces
a number whose difference from `now` is garbage, which is why the latency HUD
read `–` until this was fixed. Uptime in ms fits for 49 days, which outlives any
session.

`flags` bit 0 = patch. Nothing on the render path parses JSON; status messages
are the only JSON the console sees.

## 3b. Legacy relay details

The Go relay under `relay/` still speaks the original WebSocket framing
(`Frame`: `[type:1][headerLen:int32][header JSON][body]`) and still routes
`JSON` / `SCREEN` / `FILE` / `SHELL` frames. It is not on the control path any
more and is not required for operation.

Use it when the phone is behind a symmetric NAT and the punch cannot complete.
The viewer reports that case explicitly instead of showing a frozen screen.
