package main

// indexHTML is the operator console.
//
// It is inlined so the binary stays a single file with nothing to deploy
// alongside it.
//
// Design notes that are not obvious from reading the JS:
//
//   - Frames are keyframes or patches. A patch is drawn into the canvas at the
//     rectangle the device reports; only a keyframe resizes the canvas. This is
//     what makes a still screen cost ~0 kB/s instead of a full JPEG per tick.
//
//   - Decoding is serialised through a promise chain, never parallel. Two
//     createImageBitmap calls racing on the same canvas can land out of order,
//     and an out-of-order patch corrupts every subsequent frame. If the chain
//     backs up past a hard limit the console stops applying patches, asks for a
//     keyframe and resyncs — cheaper and more correct than a bigger queue.
//
//   - Latency is measured, not guessed: the device stamps each capture with its
//     wall clock, the console records `now - ts` and subtracts the minimum ever
//     observed for that link. That minimum is the clock offset plus the floor
//     one-way delay, so what is displayed is one-way transport + decode time.
//
//   - Nothing on the render path parses JSON. Status messages are the only JSON.

const indexHTML = `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<title>Nexus · console</title>
<style>
  :root{
    --bg:#07090c; --panel:#0e1319; --panel2:#131a22; --line:#1e2731;
    --fg:#e8eef6; --dim:#7b8a9d; --dim2:#55637a;
    --accent:#3d8bff; --ok:#2fd07a; --warn:#ffb020; --bad:#ff5c5c;
    --mono:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;
  }
  *{box-sizing:border-box}
  html,body{margin:0;height:100%;background:var(--bg);color:var(--fg);
    font:13px/1.45 var(--mono);overflow:hidden;-webkit-tap-highlight-color:transparent}
  #app{display:flex;flex-direction:column;height:100%}
  /* Header on top, then a row of stage + sidebar. Without this wrapper the
     sidebar is a sibling in the column and its content height squeezes the
     stage to zero — the canvas renders into a 0px-tall clipped box. */
  #body{flex:1;display:flex;min-height:0;overflow:hidden}

  /* ---- top bar ---- */
  header{height:46px;flex:none;display:flex;align-items:center;gap:14px;
    padding:0 14px;border-bottom:1px solid var(--line);background:var(--panel)}
  .brand{display:flex;align-items:center;gap:9px;font-weight:600;letter-spacing:.16em;font-size:11px}
  .brand i{width:9px;height:9px;border-radius:50%;background:var(--accent);
    box-shadow:0 0 12px var(--accent);display:block}
  .pill{display:flex;align-items:center;gap:6px;font-size:11px;color:var(--dim);
    background:var(--panel2);border:1px solid var(--line);border-radius:999px;padding:4px 10px}
  .pill b{color:var(--fg);font-weight:600}
  .dot{width:7px;height:7px;border-radius:50%;background:var(--bad);flex:none}
  .dot.on{background:var(--ok);box-shadow:0 0 8px var(--ok)}
  .dot.warn{background:var(--warn)}
  #spacer{flex:1}

  /* ---- stage ---- */
  #stage{flex:1;position:relative;overflow:hidden;min-width:0;min-height:0;background:
    radial-gradient(circle at 50% 40%,#0d1218 0%,#05070a 70%)}
  /* The canvas is positioned by transform only. Flex-centering it as well would
     stack a second offset on top of translate() and push the picture out of the
     clipped stage — which looks exactly like "no signal". */
  #viewport{position:absolute;inset:0;overflow:hidden;cursor:crosshair}
  canvas{position:absolute;left:0;top:0;transform-origin:0 0;will-change:transform;
    image-rendering:auto;box-shadow:0 24px 60px rgba(0,0,0,.65);
    border-radius:4px;background:#000;touch-action:none}
  canvas.pixel{image-rendering:pixelated}
  #overlay{position:absolute;inset:0;display:none;align-items:center;justify-content:center;
    flex-direction:column;gap:12px;background:rgba(5,7,10,.82);backdrop-filter:blur(3px);z-index:5}
  #overlay.show{display:flex}
  #overlay .ring{width:46px;height:46px;border-radius:50%;border:3px solid #1c2733;
    border-top-color:var(--accent);animation:spin 1s linear infinite}
  @keyframes spin{to{transform:rotate(360deg)}}
  #overlay p{margin:0;color:var(--dim);font-size:12px}
  #overlay button{margin-top:4px}

  /* ---- side ---- */
  #side{width:268px;flex:none;border-left:1px solid var(--line);background:var(--panel);
    display:flex;flex-direction:column;overflow:hidden}
  #sideScroll{overflow-y:auto;overflow-x:hidden;flex:1;scrollbar-width:thin}
  .grp{padding:11px 13px;border-bottom:1px solid var(--line)}
  .grp h3{margin:0 0 9px;font-size:9.5px;letter-spacing:.18em;text-transform:uppercase;color:var(--dim2)}
  .row{display:flex;gap:6px;margin-bottom:6px;flex-wrap:wrap}
  .row:last-child{margin-bottom:0}
  button{flex:1 1 0;min-width:56px;padding:8px 6px;border:1px solid var(--line);
    background:var(--panel2);color:var(--fg);border-radius:7px;cursor:pointer;
    font:inherit;font-size:11.5px;transition:background .12s,border-color .12s,transform .06s}
  button:hover{background:#19222c;border-color:#2b3745}
  button:active{transform:scale(.975)}
  button.on{background:#0f2f52;border-color:#1f6099;color:#a9d4ff}
  button.pri{background:#10305a;border-color:#1d5c8f;color:#a9d4ff}
  button.danger{background:#2c1114;border-color:#66202a;color:#ffb8bf}
  input{width:100%;padding:8px 9px;border:1px solid var(--line);border-radius:7px;
    background:#0a0f14;color:var(--fg);font:inherit;font-size:11.5px}
  input:focus{outline:none;border-color:var(--accent)}
  .kv{display:flex;justify-content:space-between;font-size:10.5px;color:var(--dim2);padding:2px 0}
  .kv span:last-child{color:var(--fg)}
  #log{height:132px;flex:none;overflow-y:auto;font-size:10px;color:var(--dim2);
    padding:8px 12px;border-top:1px solid var(--line);white-space:pre-wrap;word-break:break-all}
  #log .e{color:var(--bad)}
  #log .o{color:var(--ok)}
  .hint{font-size:10px;color:var(--dim2);margin:6px 0 0;line-height:1.5}
  kbd{background:#1a232d;border:1px solid var(--line);border-radius:4px;
    padding:0 4px;font-size:10px;color:var(--dim)}

  /* ---- token gate ---- */
  #gate{position:fixed;inset:0;background:#07090c;display:none;align-items:center;
    justify-content:center;z-index:50}
  #gate.show{display:flex}
  #gate form{width:320px;background:var(--panel);border:1px solid var(--line);
    border-radius:14px;padding:22px}
  #gate h2{margin:0 0 6px;font-size:15px}
  #gate p{margin:0 0 14px;color:var(--dim);font-size:11.5px}
</style>
</head>
<body>
<div id="app">
  <header>
    <div class="brand"><i></i>NEXUS</div>
    <div class="pill"><span class="dot" id="d-live"></span><b id="s-live">connecting</b></div>
    <div class="pill">fps <b id="s-fps">0</b></div>
    <div class="pill">lat <b id="s-lat">–</b></div>
    <div class="pill">rx <b id="s-rate">0</b> kB/s</div>
    <div class="pill">Δ <b id="s-patch">0</b>%</div>
    <div id="spacer"></div>
    <div class="pill" id="s-transport">p2p</div>
    <div class="pill">zoom <b id="s-zoom">fit</b></div>
  </header>

  <div id="body">
  <div id="stage">
    <div id="viewport"><canvas id="cv" width="720" height="1280"></canvas></div>
    <div id="overlay">
      <div class="ring"></div>
      <p id="ov-text">waiting for the device…</p>
      <button id="ov-resync" style="display:none;flex:none;padding:8px 16px">Request keyframe</button>
    </div>
  </div>

  <div id="side">
    <div id="sideScroll">
      <div class="grp">
        <h3>Navigation</h3>
        <div class="row">
          <button data-key="back">◀ Back</button>
          <button data-key="home">● Home</button>
          <button data-key="recents">▣ Recents</button>
        </div>
        <div class="row">
          <button data-key="notifications">◍ Shade</button>
          <button data-key="lock">🔒 Lock</button>
          <button data-key="wake">◐ Wake</button>
        </div>
      </div>

      <div class="grp">
        <h3>Touch</h3>
        <div class="row">
          <button id="m-swipe">Swipe mode</button>
          <button id="m-wheel">Wheel mode</button>
        </div>
        <p class="hint">Tap = click · right-click = long press ·
          <kbd>⇧</kbd>+drag = swipe</p>
      </div>

      <div class="grp">
        <h3>Input</h3>
        <input id="txt" placeholder="type into the focused field" autocomplete="off" spellcheck="false">
        <div class="row" style="margin-top:6px">
          <button id="send" class="pri">Send</button>
          <button id="enter">⏎</button>
          <button id="bksp">⌫</button>
        </div>
        <p class="hint"><kbd>Esc</kbd> back · <kbd>Tab</kbd> home ·
          focused input keeps its own keys</p>
      </div>

      <div class="grp">
        <h3>Quality</h3>
        <div class="row">
          <button data-preset="saver">Saver</button>
          <button data-preset="balanced" class="on">Balanced</button>
          <button data-preset="sharp">Sharp</button>
        </div>
        <div class="row">
          <button data-preset="full">Native width</button>
          <button id="keyframe">Full frame</button>
        </div>
      </div>

      <div class="grp">
        <h3>View</h3>
        <div class="row">
          <button id="v-fit" class="on">Fit</button>
          <button id="v-100">1:1</button>
          <button id="v-full">Fullscreen</button>
        </div>
      </div>

      <div class="grp">
        <h3>Session</h3>
        <div class="kv"><span>frames</span><span id="s-frames">0</span></div>
        <div class="kv"><span>keyframes</span><span id="s-keys">0</span></div>
        <div class="kv"><span>received</span><span id="s-in">0 kB</span></div>
        <div class="kv"><span>sent</span><span id="s-out">0 kB</span></div>
        <div class="kv"><span>rtt</span><span id="s-rtt">–</span></div>
        <div class="kv"><span>dropped</span><span id="s-drop">0</span></div>
        <div class="row" style="margin-top:8px">
          <button id="stop" class="danger">End session</button>
        </div>
      </div>
    </div>
    <div id="log"></div>
  </div>
  </div>
</div>

<div id="gate">
  <form id="gate-form">
    <h2>Access token</h2>
    <p>This console controls a device. Enter the viewer token it was started with.</p>
    <input id="gate-input" type="password" placeholder="VIEWER_TOKEN" autocomplete="off">
    <div class="row" style="margin-top:12px">
      <button class="pri" type="submit" style="flex:1">Connect</button>
    </div>
  </form>
</div>

<script>
(() => {
  'use strict';

  const cv = document.getElementById('cv');
  // Note: no "desynchronized" option here. It lets the canvas bypass
  // compositor sync, which on some GPU/driver combinations shows as a black
  // stage even though the pixels are demonstrably there. The saving is a
  // fraction of a frame; the failure mode is a viewer that looks broken.
  const ctx = cv.getContext('2d', {alpha:false});
  const viewport = document.getElementById('viewport');
  const $ = id => document.getElementById(id);

  /* ------------------------------------------------------------------ */
  /* state                                                              */
  /* ------------------------------------------------------------------ */

  let ws = null;
  let reconnectDelay = 800;
  const MAX_DELAY = 8000;

  let resync = true;          // ignore patches until the next keyframe
  let backlog = 0;
  let chain = Promise.resolve();

  let frames = 0, keyframes = 0, dropped = 0;
  let bytesWindow = 0, lastRateAt = performance.now(), lastFpsAt = performance.now();
  let framesSince = 0;
  let lastFrameAt = 0;

  let zoom = 'fit', scale = 1, panX = 0, panY = 0, dragging = null;
  let haveFrame = false;      // the canvas has been sized by a real frame
  let swipeMode = false, wheelMode = true, swipeStart = null;

  const token = new URLSearchParams(location.search).get('token') || '';

  /* ------------------------------------------------------------------ */
  /* log                                                                */
  /* ------------------------------------------------------------------ */

  function log(msg, kind) {
    const el = document.createElement('div');
    if (kind) el.className = kind;
    el.textContent = new Date().toLocaleTimeString() + '  ' + msg;
    $('log').prepend(el);
    while ($('log').childElementCount > 80) $('log').lastChild.remove();
  }

  function setLive(state) {
    const d = $('d-live');
    d.className = 'dot' + (state === 'live' ? ' on' : state === 'stale' ? ' warn' : '');
    $('s-live').textContent = state;
  }

  function showOverlay(text, resyncable) {
    $('ov-text').textContent = text;
    $('ov-resync').style.display = resyncable ? 'inline-block' : 'none';
    $('overlay').classList.add('show');
  }
  function hideOverlay() { $('overlay').classList.remove('show'); }

  /* ------------------------------------------------------------------ */
  /* view transform                                                     */
  /* ------------------------------------------------------------------ */

  function applyTransform() {
    cv.style.transform = 'translate(' + panX + 'px,' + panY + 'px) scale(' + scale + ')';
    cv.classList.toggle('pixel', scale >= 1.5);
    $('s-zoom').textContent = zoom === 'fit' ? 'fit' : Math.round(scale * 100) + '%';
  }

  function fit() {
    const pad = 18;
    const w = cv.width, h = cv.height;
    const availW = viewport.clientWidth - pad, availH = viewport.clientHeight - pad;
    // Before the first frame the canvas is still 720x1280 and the viewport may
    // not have been laid out yet. Fitting against a zero-sized stage produced a
    // scale of 0, and because the first keyframe usually matches the canvas
    // dimensions there was nothing to trigger a re-fit — the picture existed and
    // was simply zero pixels wide.
    if (!w || !h || availW <= 0 || availH <= 0) return;
    scale = Math.min(availW / w, availH / h);
    panX = (viewport.clientWidth - w * scale) / 2;
    panY = (viewport.clientHeight - h * scale) / 2;
    zoom = 'fit';
    applyTransform();
  }

  function actualSize() {
    scale = 1; zoom = '100%';
    panX = (viewport.clientWidth - cv.width) / 2;
    panY = (viewport.clientHeight - cv.height) / 2;
    applyTransform();
  }

  /* ------------------------------------------------------------------ */
  /* connection                                                         */
  /* ------------------------------------------------------------------ */

  function connect() {
    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    let url = proto + '//' + location.host + '/ws';
    if (token) url += '?token=' + encodeURIComponent(token);

    ws = new WebSocket(url);
    ws.binaryType = 'arraybuffer';

    ws.onopen = () => {
      reconnectDelay = 800;
      log('linked', 'o');
      setLive('live');
      hideOverlay();
      resync = true;
      send({op:'keyframe'});
    };

    ws.onclose = ev => {
      setLive('down');
      if (ev.code === 1008 || ev.code === 4401) { askToken(); return; }
      log('link closed — retry in ' + Math.round(reconnectDelay / 1000) + 's', 'e');
      showOverlay('reconnecting…', false);
      setTimeout(connect, reconnectDelay);
      reconnectDelay = Math.min(MAX_DELAY, reconnectDelay * 1.7);
    };

    ws.onerror = () => {};

    ws.onmessage = ev => {
      if (typeof ev.data === 'string') { onStatus(ev.data); return; }
      onFrame(ev.data);
    };
  }

  function askToken() {
    $('gate').classList.add('show');
    $('gate-input').focus();
  }

  $('gate-form').onsubmit = ev => {
    ev.preventDefault();
    const v = $('gate-input').value.trim();
    if (!v) return;
    const u = new URL(location.href);
    u.searchParams.set('token', v);
    location.replace(u.toString());
  };

  /* ------------------------------------------------------------------ */
  /* frames                                                             */
  /* ------------------------------------------------------------------ */

  function onFrame(buf) {
    if (buf.byteLength < 19) return;

    const dv = new DataView(buf);
    const flags = dv.getUint8(0);
    const x = dv.getUint16(1), y = dv.getUint16(3);
    const w = dv.getUint16(5), h = dv.getUint16(7);
    const latMs = dv.getUint16(9);
    const ts = dv.getUint32(11);
    const len = dv.getUint32(15);
    if (19 + len > buf.byteLength) return;

    const patch = (flags & 1) !== 0;
    const now = Date.now();
    lastFrameAt = now;
    bytesWindow += len;

    // Latency comes pre-computed from the viewer, which owns the clock-offset
    // baseline. The device stamp is monotonic-since-boot, so there is nothing
    // for the browser to subtract: adding its own epoch would be wrong by an
    // unknown constant (which is exactly what made this read "-" before).
    if (latMs) $('s-lat').textContent = latMs + 'ms';

    if (patch && resync) return;   // no base frame yet

    if (backlog > 10) {
      // The tab cannot keep up. Dropping patches silently would corrupt the
      // canvas; dropping the backlog and asking for a keyframe is the only
      // correct recovery.
      backlog = 0;
      resync = true;
      dropped++;
      $('s-drop').textContent = dropped;
      send({op:'keyframe'});
      return;
    }
    backlog++;

    const blob = new Blob([new Uint8Array(buf, 19, len)], {type:'image/jpeg'});
    chain = chain.then(() => createImageBitmap(blob)).then(bmp => {
      if (!patch) {
        const resized = cv.width !== bmp.width || cv.height !== bmp.height;
        if (resized) {
          cv.width = bmp.width; cv.height = bmp.height;
        }
        // Always (re)fit on the first real frame: sizing the canvas from a
        // default value is not a resize, so the 'resized' branch would skip it.
        if ((resized || !haveFrame) && zoom === 'fit') fit();
        haveFrame = true;
        ctx.drawImage(bmp, 0, 0);
        resync = false;
        keyframes++;
        hideOverlay();
        setLive('live');
      } else {
        // draw at the reported destination rect: the encoder crops from a
        // 1:1 pixel grid, so the natural size already matches, but being
        // explicit survives a future downscaled-patch mode.
        ctx.drawImage(bmp, x, y, w, h);
      }
      bmp.close();
      backlog--;
      frames++; framesSince++;
    }).catch(() => { backlog--; });
  }

  /* ------------------------------------------------------------------ */
  /* stats                                                              */
  /* ------------------------------------------------------------------ */

  function tickStats() {
    const t = performance.now();
    if (t - lastFpsAt > 500) {
      $('s-fps').textContent = Math.round(framesSince * 1000 / (t - lastFpsAt));
      const rate = bytesWindow / ((t - lastRateAt) / 1000) / 1024;
      $('s-rate').textContent = rate.toFixed(0);
      $('s-patch').textContent = frames ? Math.round(100 * (frames - keyframes) / frames) : 0;
      $('s-frames').textContent = frames;
      $('s-keys').textContent = keyframes;
      framesSince = 0; lastFpsAt = t; bytesWindow = 0; lastRateAt = t;
    }
    // A link that has been silent for 2.5s is stale even if the socket is up:
    // say so instead of leaving a frozen picture that looks live.
    if (frames && t - lastFrameAt > 2500 && ws && ws.readyState === 1) {
      setLive('stale');
    }
  }
  setInterval(tickStats, 500);

  function onStatus(text) {
    try {
      const m = JSON.parse(text);
      const d = m.t === 'status' ? m.data : m;
      if (d && d.transport) $('s-transport').textContent = d.transport;
      if (d && d.rttMs) $('s-rtt').textContent = d.rttMs + 'ms';
    } catch (_) {}
  }

  setInterval(() => {
    if (!token) return;
    fetch('/stats?token=' + encodeURIComponent(token))
      .then(r => r.json())
      .then(s => {
        $('s-in').textContent = (s.kBIn|0) + ' kB';
        $('s-out').textContent = (s.kBOut|0) + ' kB';
        $('s-drop').textContent = s.dropped|0;
        if (s.rttMs) $('s-rtt').textContent = s.rttMs + 'ms';
        if (s.transport) $('s-transport').textContent = s.transport;
        if (s.live) setLive('live');
      })
      .catch(() => {});
  }, 2000);

  /* ------------------------------------------------------------------ */
  /* input                                                              */
  /* ------------------------------------------------------------------ */

  function send(obj) {
    if (ws && ws.readyState === 1) { ws.send(JSON.stringify(obj)); return true; }
    log('not linked', 'e');
    return false;
  }

  function norm(ev) {
    const r = cv.getBoundingClientRect();
    const x = Math.round(((ev.clientX - r.left) / r.width) * 1000);
    const y = Math.round(((ev.clientY - r.top) / r.height) * 1000);
    return [Math.max(0, Math.min(1000, x)), Math.max(0, Math.min(1000, y))];
  }

  cv.addEventListener('pointerdown', ev => {
    ev.preventDefault();
    cv.setPointerCapture(ev.pointerId);

    if (ev.button === 1 || (ev.shiftKey && ev.buttons === 1)) {
      dragging = {sx: ev.clientX, sy: ev.clientY, px: panX, py: panY};
      return;
    }
    if (ev.button === 2) {
      const [x, y] = norm(ev);
      send({op:'long', x, y, ms:650});
      return;
    }
    const [x, y] = norm(ev);
    if (swipeMode || ev.shiftKey) { swipeStart = [x, y]; return; }
    send({op:'tap', x, y});
  });

  cv.addEventListener('pointermove', ev => {
    if (dragging) {
      panX = dragging.px + (ev.clientX - dragging.sx);
      panY = dragging.py + (ev.clientY - dragging.sy);
      applyTransform();
    }
  });

  cv.addEventListener('pointerup', ev => {
    if (dragging) { dragging = null; return; }
    if (!swipeStart) return;
    const [x2, y2] = norm(ev);
    const [x1, y1] = swipeStart;
    swipeStart = null;
    const dist = Math.hypot(x2 - x1, y2 - y1);
    if (dist < 12) send({op:'tap', x:x1, y:y1});
    else send({op:'swipe', x1, y1, x2, y2, ms: Math.min(900, 120 + dist * 2)});
  });

  cv.addEventListener('contextmenu', ev => ev.preventDefault());

  // Wheel: scroll the device, or zoom the local view with Ctrl.
  let lastWheel = 0;
  cv.addEventListener('wheel', ev => {
    if (ev.ctrlKey || ev.metaKey) {
      ev.preventDefault();
      const k = ev.deltaY < 0 ? 1.12 : 1 / 1.12;
      const r = cv.getBoundingClientRect();
      const px = ev.clientX - r.left, py = ev.clientY - r.top;
      panX -= px * (k - 1); panY -= py * (k - 1);
      scale = Math.max(0.1, Math.min(8, scale * k));
      zoom = 'free';
      applyTransform();
      return;
    }
    if (!wheelMode) return;
    ev.preventDefault();
    const now = performance.now();
    if (now - lastWheel < 55) return;
    lastWheel = now;
    const [x, y] = norm(ev);
    send({op:'wheel', x, y, dir: ev.deltaY > 0 ? 1 : -1, amount: 1});
  }, {passive:false});

  // Pinch zoom on touch/trackpad.
  let pinch = null;
  viewport.addEventListener('touchstart', ev => {
    if (ev.touches.length === 2) {
      pinch = {d: Math.hypot(ev.touches[0].clientX - ev.touches[1].clientX,
                             ev.touches[0].clientY - ev.touches[1].clientY), s: scale};
    }
  }, {passive:true});
  viewport.addEventListener('touchmove', ev => {
    if (!pinch || ev.touches.length !== 2) return;
    const d = Math.hypot(ev.touches[0].clientX - ev.touches[1].clientX,
                         ev.touches[0].clientY - ev.touches[1].clientY);
    scale = Math.max(0.1, Math.min(8, pinch.s * d / pinch.d));
    zoom = 'free';
    applyTransform();
  }, {passive:true});
  viewport.addEventListener('touchend', () => { pinch = null; }, {passive:true});

  /* ---- keyboard ---- */

  document.addEventListener('keydown', ev => {
    const tag = (ev.target.tagName || '').toLowerCase();
    if (tag === 'input' || tag === 'textarea') {
      if (ev.key === 'Enter') { send({op:'text', text: $('txt').value + '\n'}); $('txt').value = ''; }
      return;
    }
    const map = {Escape:1, Home:2, Tab:2};
    if (map[ev.key] !== undefined) {
      ev.preventDefault();
      send({op:'key', code: map[ev.key]});
      return;
    }
    if (ev.key === 'Backspace') { ev.preventDefault(); send({op:'key', code:4}); return; }
    if (ev.key.length === 1 && !ev.ctrlKey && !ev.metaKey && !ev.altKey) {
      // Type-through: a printable key goes to the device's focused field.
      ev.preventDefault();
      send({op:'text', text: ev.key});
    }
  });

  /* ---- sidebar wiring ---- */

  document.querySelectorAll('[data-key]').forEach(b => {
    b.onclick = () => {
      const map = {back:1, home:2, recents:3, notifications:4, lock:5, wake:6};
      send({op:'key', code: map[b.dataset.key] || 1});
    };
  });

  const presets = {
    saver:    {quality:42, fps:10, width:540},
    balanced: {quality:60, fps:18, width:720},
    sharp:    {quality:78, fps:24, width:960},
    full:     {quality:82, fps:20, width:1440}
  };
  document.querySelectorAll('[data-preset]').forEach(b => {
    b.onclick = () => {
      document.querySelectorAll('[data-preset]').forEach(o => o.classList.remove('on'));
      b.classList.add('on');
      const p = presets[b.dataset.preset];
      send(Object.assign({op:'config'}, p));
      log('preset ' + b.dataset.preset);
    };
  });

  $('keyframe').onclick = () => { resync = true; send({op:'keyframe'}); log('keyframe requested'); };
  $('ov-resync').onclick = () => { resync = true; send({op:'keyframe'}); };

  $('send').onclick = () => {
    const t = $('txt').value;
    if (!t) return;
    send({op:'text', text:t});
    $('txt').value = '';
  };
  $('txt').addEventListener('keydown', ev => {
    if (ev.key === 'Enter') { ev.preventDefault(); $('send').click(); }
  });
  $('enter').onclick = () => send({op:'text', text:'\n'});
  $('bksp').onclick = () => send({op:'key', code:4});

  $('m-swipe').onclick = () => {
    swipeMode = !swipeMode;
    $('m-swipe').classList.toggle('on', swipeMode);
    log('swipe mode ' + (swipeMode ? 'on' : 'off'));
  };
  $('m-wheel').onclick = () => {
    wheelMode = !wheelMode;
    $('m-wheel').classList.toggle('on', wheelMode);
    log('wheel mode ' + (wheelMode ? 'on' : 'off'));
  };
  $('m-wheel').classList.add('on');

  $('v-fit').onclick = () => { fit(); mark('v-fit'); };
  $('v-100').onclick = () => { actualSize(); mark('v-100'); };
  $('v-full').onclick = () => {
    if (document.fullscreenElement) document.exitFullscreen();
    else document.documentElement.requestFullscreen().catch(() => {});
  };
  function mark(id) {
    ['v-fit','v-100'].forEach(o => $(o).classList.toggle('on', o === id));
  }

  $('stop').onclick = () => { send({op:'stop'}); log('session stop requested'); };

  window.addEventListener('resize', () => { if (zoom === 'fit') fit(); });
  // The stage can also change size without a window resize (sidebar overflow,
  // devtools). Re-fit so a "fit" view is never left mis-scaled.
  if (window.ResizeObserver) {
    new ResizeObserver(() => { if (zoom === 'fit' && haveFrame) fit(); }).observe(viewport);
  }

  // A backgrounded tab stops painting; on return everything it has is stale.
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) {
      resync = true;
      send({op:'keyframe'});
      if (zoom === 'fit') fit();
    }
  });

  /* ------------------------------------------------------------------ */

  fit();
  showOverlay('connecting…', false);
  if (!token) { askToken(); } else { connect(); }
})();
</script>
</body>
</html>
`
