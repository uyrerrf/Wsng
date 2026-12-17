// Command nexus-viewer is the operator-side peer for the Nexus live-control
// session.
//
// It speaks the same UDP wire format as payload/src/com/zaka/nexus/p2p/P2P.java
// and renders frames in a browser. The browser talks to this process over a
// loopback WebSocket, so the media path is:
//
//	phone  ──UDP (P2P, hole-punched)──►  this process  ──WS (loopback)──►  browser
//
// There is no relay on that path and no server-side component. The only
// external service involved is Telegram, and it is used solely to exchange the
// two endpoints before the punch.
//
// Design notes:
//   - Frames are reassembled into a small ring, never a queue. If the browser
//     cannot keep up, the oldest frame is dropped: for remote control, showing
//     the present is worth more than showing every frame.
//   - Input is sent reliably (retransmit until the device acks), because a lost
//     tap is invisible to the operator.
//   - The process binds loopback only. Exposing the viewer on 0.0.0.0 would put
//     an unauthenticated control surface on the network.
package main

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

/* ------------------------------------------------------------------ */
/* wire protocol — must match P2P.java                                 */
/* ------------------------------------------------------------------ */

const (
	Version = 2

	Hello    byte = 1
	HelloAck byte = 2
	Punch    byte = 3
	PunchAck byte = 4
	Data     byte = 5
	Nack     byte = 6
	Ping     byte = 7
	Pong     byte = 8
	Bye      byte = 9
	Input    byte = 10
	InputAck byte = 11
	Stat     byte = 12

	headerLen = 12
	// DATA base header: frame id, fragment count/index, capture timestamp.
	dataHeaderLen = 24
	// Extended DATA header used when flagPatch is set: the above plus the
	// patch rectangle as four uint16s.
	dataHeaderPatchLen = 32
	flagPatch          = 0x0001

	fragSize  = 1200
	maxPacket = 1400
)

var magic = [4]byte{'N', 'X', '2', 'P'}

func putU32(b []byte, off int, v uint32) {
	binary.BigEndian.PutUint32(b[off:], v)
}

func u32(b []byte, off int) uint32 {
	return binary.BigEndian.Uint32(b[off:])
}

/* ------------------------------------------------------------------ */
/* frame reassembly                                                    */
/* ------------------------------------------------------------------ */

// frameImage is one decoded step from the device: either a whole frame or a
// sub-rectangle of the previous one. The distinction is what keeps the link
// quiet on a still screen — a patch is a few kilobytes, a keyframe is a hundred.
type frameImage struct {
	JPEG []byte
	TS   uint32
	X, Y int
	W, H int
	Full bool
	// Lat is one-way transport time in ms, estimated by the hub from the
	// device's monotonic capture stamp. Not a claim of end-to-end accuracy:
	// it is arrival − capture − baseline, where the baseline absorbs the
	// unknown offset between the two clocks.
	Lat int
}

type frame struct {
	chunks [][]byte
	recv   int
	ts     uint32
	patch  bool
	x, y   int
	w, h   int
	at     time.Time
}

type reassembler struct {
	mu      sync.Mutex
	window  map[uint32]*frame
	maxSize int
}

func newReassembler(max int) *reassembler {
	return &reassembler{window: make(map[uint32]*frame), maxSize: max}
}

func (r *reassembler) push(id uint32, idx, count uint16, ts uint32, meta frameImage, payload []byte) []byte {
	r.mu.Lock()
	defer r.mu.Unlock()

	if count == 0 || count > 2048 || idx >= count {
		return nil
	}

	// Single-fragment fast path.
	if count == 1 {
		return payload
	}

	// Evict the oldest when the window is full: latency beats completeness.
	if len(r.window) >= r.maxSize {
		var oldestID uint32
		var oldest time.Time
		first := true
		for k, v := range r.window {
			if first || v.at.Before(oldest) {
				oldest, oldestID, first = v.at, k, false
			}
		}
		if !first {
			delete(r.window, oldestID)
		}
	}

	f, ok := r.window[id]
	if !ok {
		f = &frame{chunks: make([][]byte, count), ts: ts, at: time.Now(),
			patch: !meta.Full, x: meta.X, y: meta.Y, w: meta.W, h: meta.H}
		r.window[id] = f
	}
	if f.chunks[idx] != nil {
		return nil
	}
	f.chunks[idx] = payload
	f.recv++

	if f.recv == int(count) {
		delete(r.window, id)
		total := 0
		for _, c := range f.chunks {
			if c == nil {
				return nil
			}
			total += len(c)
		}
		out := make([]byte, 0, total)
		for _, c := range f.chunks {
			out = append(out, c...)
		}
		return out
	}
	return nil
}

/* ------------------------------------------------------------------ */
/* session                                                             */
/* ------------------------------------------------------------------ */

type session struct {
	conn    *net.UDPConn
	// peer is guarded by peerMu, not by mu. send() needs it while retransmit()
	// already holds mu; one mutex for both is a self-deadlock (a Go mutex is not
	// reentrant). This split is the fix for exactly that: the retransmit loop
	// held mu, called send(), and send() blocked on mu forever, which also took
	// /stats down with it because peerString() needs the same lock.
	peerMu  sync.RWMutex
	peer    *net.UDPAddr
	token   string
	mu      sync.Mutex
	nextID  uint32
	pending map[uint32]*pendingInput

	// stats
	frames   atomic.Uint64
	bytesIn  atomic.Uint64
	bytesOut atomic.Uint64
	dropped  atomic.Uint64
	rttMs    atomic.Int64
	lastRecv atomic.Int64
	live     atomic.Bool
}

type pendingInput struct {
	payload  []byte
	sentAt   time.Time
	attempts int
}

func dialSession(endpoint, token string, timeout time.Duration) (*session, error) {
	addr, err := net.ResolveUDPAddr("udp", endpoint)
	if err != nil {
		return nil, fmt.Errorf("resolve %q: %w", endpoint, err)
	}

	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
	if err != nil {
		return nil, fmt.Errorf("bind udp: %w", err)
	}
	_ = conn.SetReadBuffer(1 << 20)
	_ = conn.SetWriteBuffer(1 << 20)

	s := &session{
		conn:    conn,
		peer:    addr,
		token:   token,
		pending: make(map[uint32]*pendingInput),
	}
	s.lastRecv.Store(time.Now().UnixNano())
	return s, nil
}

func (s *session) send(t byte, seq uint32, body []byte) error {
	pkt := make([]byte, headerLen+len(body))
	copy(pkt[0:4], magic[:])
	pkt[4] = Version
	pkt[5] = t
	putU32(pkt, 8, seq)
	copy(pkt[headerLen:], body)

	peer := s.peerAddr()
	if peer == nil {
		return errors.New("no peer")
	}

	n, err := s.conn.WriteToUDP(pkt, peer)
	if err == nil {
		s.bytesOut.Add(uint64(n))
	}
	return err
}

// punch performs the handshake. Both sides send; the first valid HELLO_ACK
// (or an inbound HELLO, which happens when the phone is the initiator after
// it learns our endpoint) completes it.
func (s *session) punch(timeout time.Duration) error {
	hello, _ := json.Marshal(map[string]any{
		"t":     "hello",
		"token": s.token,
		"v":     Version,
		"ts":    time.Now().UnixMilli(),
	})

	deadline := time.Now().Add(timeout)
	attempt := 0

	// Reader is started by the caller; this loop just keeps knocking.
	for attempt = 0; time.Now().Before(deadline); attempt++ {
		if s.live.Load() {
			return nil
		}
		if err := s.send(Hello, uint32(attempt+1), hello); err != nil {
			return err
		}
		time.Sleep(200 * time.Millisecond)
	}
	if s.live.Load() {
		return nil
	}
	return errors.New("handshake timed out (no HELLO_ACK within " + timeout.String() + ")")
}

func (s *session) sendInput(msg map[string]any) {
	payload, err := json.Marshal(msg)
	if err != nil {
		return
	}
	s.mu.Lock()
	s.nextID++
	id := s.nextID
	s.pending[id] = &pendingInput{payload: payload, sentAt: time.Now()}
	s.mu.Unlock()

	body := make([]byte, 4+len(payload))
	putU32(body, 0, id)
	copy(body[4:], payload)
	_ = s.send(Input, id, body)
}

// retransmit resends unacknowledged input until it is acked or exhausted.
func (s *session) retransmit(stop <-chan struct{}) {
	tick := time.NewTicker(180 * time.Millisecond)
	defer tick.Stop()

	for {
		select {
		case <-stop:
			return
		case <-tick.C:
		}

		s.mu.Lock()
		for id, p := range s.pending {
			p.attempts++
			if p.attempts > 8 {
				delete(s.pending, id)
				continue
			}
			if time.Since(p.sentAt) < 180*time.Millisecond {
				continue
			}
			p.sentAt = time.Now()
			body := make([]byte, 4+len(p.payload))
			putU32(body, 0, id)
			copy(body[4:], p.payload)
			_ = s.send(Input, id, body)
		}
		s.mu.Unlock()
	}
}

/* ------------------------------------------------------------------ */
/* receive loop                                                        */
/* ------------------------------------------------------------------ */

type frameSink func(img frameImage)

func (s *session) readLoop(sink frameSink, onControl func(map[string]any)) {
	re := newReassembler(8)
	buf := make([]byte, maxPacket*2)

	for {
		n, from, err := s.conn.ReadFromUDP(buf)
		if err != nil {
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				continue
			}
			log.Printf("read: %v", err)
			return
		}
		if n < headerLen {
			continue
		}
		if buf[0] != magic[0] || buf[1] != magic[1] || buf[2] != magic[2] || buf[3] != magic[3] {
			continue
		}
		if buf[4] != Version {
			continue
		}

		s.bytesIn.Add(uint64(n))
		s.lastRecv.Store(time.Now().UnixNano())

		typ := buf[5]
		seq := u32(buf, 8)

		switch typ {
		case HelloAck:
			s.setPeer(from)
			s.live.Store(true)

		case Hello:
			// Inbound handshake: the phone punched at us. Reply so it can
			// complete, and adopt its address.
			s.setPeer(from)
			_ = s.send(HelloAck, 0, nil)
			s.live.Store(true)

		case Punch:
			_ = s.send(PunchAck, seq, nil)

		case Ping:
			var body [4]byte
			putU32(body[:], 0, uint32(time.Now().UnixMilli()))
			_ = s.send(Pong, seq, body[:])

		case Pong:
			// RTT comes from the echoed timestamp in the body; the sequence
			// field is a counter, not a clock.
			if n >= headerLen+4 {
				sent := int64(u32(buf, headerLen))
				if rtt := time.Now().UnixMilli() - sent; rtt >= 0 && rtt < 60_000 {
					s.rttMs.Store(rtt)
				}
			}

		case Data:
			// The extended header is only present when the patch flag is set;
			// everything else keeps the original 24-byte layout.
			flags := int(binary.BigEndian.Uint16(buf[6:8]))
			hdr := dataHeaderLen
			meta := frameImage{Full: true}
			if flags&flagPatch != 0 {
				hdr = dataHeaderPatchLen
				if n < hdr {
					continue
				}
				meta.Full = false
				meta.X = int(binary.BigEndian.Uint16(buf[headerLen+12:]))
				meta.Y = int(binary.BigEndian.Uint16(buf[headerLen+14:]))
				meta.W = int(binary.BigEndian.Uint16(buf[headerLen+16:]))
				meta.H = int(binary.BigEndian.Uint16(buf[headerLen+18:]))
			}
			if n < hdr {
				continue
			}

			id := u32(buf, headerLen)
			count := binary.BigEndian.Uint16(buf[headerLen+4:])
			idx := binary.BigEndian.Uint16(buf[headerLen+6:])
			ts := u32(buf, headerLen+8)
			meta.TS = ts

			payload := make([]byte, n-hdr)
			copy(payload, buf[hdr:n])

			if jpeg := re.push(id, idx, count, ts, meta, payload); jpeg != nil {
				s.frames.Add(1)
				meta.JPEG = jpeg
				sink(meta)
			}

		case Stat:
			if onControl != nil && n > headerLen {
				var m map[string]any
				if json.Unmarshal(buf[headerLen:n], &m) == nil {
					onControl(m)
				}
			}

		case InputAck:
			// The device puts the id in the sequence field and sends no body.
			id := u32(buf, 8)
			s.mu.Lock()
			delete(s.pending, id)
			s.mu.Unlock()

		case Bye:
			s.live.Store(false)
			log.Printf("peer closed the session")
			return
		}
	}
}

// setPeer records the device address discovered by the handshake.
func (s *session) setPeer(a *net.UDPAddr) {
	s.peerMu.Lock()
	s.peer = a
	s.peerMu.Unlock()
}

func (s *session) peerAddr() *net.UDPAddr {
	s.peerMu.RLock()
	defer s.peerMu.RUnlock()
	return s.peer
}

// peerString reports the device address for the operator UI.
func (s *session) peerString() string {
	if p := s.peerAddr(); p != nil {
		return p.String()
	}
	return ""
}

func (s *session) close() {
	_ = s.send(Bye, 0, nil)
	_ = s.conn.Close()
}

/* ------------------------------------------------------------------ */
/* main                                                                */
/* ------------------------------------------------------------------ */

func main() {
	var (
		endpoint = flag.String("endpoint", "", "device UDP endpoint, ip:port (required unless -relay)")
		token    = flag.String("token", "", "P2P token from the device (required unless -relay)")
		listen   = flag.String("listen", defaultListen(),
			"bind address; use 0.0.0.0:PORT only behind a TLS proxy and only with -auth")
		relayURL = flag.String("relay", envOr("NEXUS_RELAY", ""),
			"relay WebSocket URL (wss://host/ws/viewer) — the fallback for symmetric NAT")
		deviceID = flag.String("device-id", envOr("NEXUS_DEVICE_ID", ""), "device id to attach to on the relay")
		timeout  = flag.Duration("timeout", 15*time.Second, "handshake timeout")
		auth     = flag.String("auth", envOr("VIEWER_TOKEN", ""),
			"shared secret required on every request (also: VIEWER_TOKEN)")
		insecure = flag.Bool("relay-insecure", envOr("NEXUS_RELAY_INSECURE", "") == "1",
			"skip relay TLS verification (self-signed relay, testing only)")
	)
	flag.Parse()

	if *endpoint == "" && *relayURL == "" {
		fmt.Fprintln(os.Stderr, "nexus-viewer: -endpoint/-token or -relay is required")
		flag.Usage()
		os.Exit(2)
	}
	if *endpoint != "" && *token == "" {
		fmt.Fprintln(os.Stderr, "nexus-viewer: -token is required with -endpoint")
		os.Exit(2)
	}

	// A viewer that listens on anything but loopback is a control surface on the
	// network. Refuse to do that without a shared secret rather than warn and
	// hope: the failure mode is a stranger driving someone's phone.
	public := !isLoopback(*listen)
	if public && *auth == "" {
		log.Fatalf("refusing to bind %s without -auth (or VIEWER_TOKEN): "+
			"an unauthenticated viewer is remote control for anyone who finds it", *listen)
	}

	hub := newHub()
	stats := &statsBucket{started: time.Now()}

	var sess *session
	var rc *relayClient

	if *relayURL != "" {
		// The relay password and the browser token are different secrets on
		// purpose: rotating the console URL must not re-key the relay.
		relayPass := envOr("NEXUS_RELAY_PASSWORD", *auth)
		c, err := dialRelay(*relayURL, *deviceID, relayPass, *insecure)
		if err != nil {
			log.Fatalf("relay: %v", err)
		}
		rc = c
		defer rc.close()
		log.Printf("relay connected: %s (device %q)", *relayURL, *deviceID)

		go rc.readLoop(
			func(img frameImage) { hub.broadcast(img); stats.onFrame(img) },
			func(m map[string]any) { hub.status(m) },
			func(live bool) { stats.setLive(live) },
		)
	} else {
		s, err := dialSession(*endpoint, *token, *timeout)
		if err != nil {
			log.Fatalf("dial: %v", err)
		}
		sess = s
		defer sess.close()

		go sess.readLoop(
			func(img frameImage) { hub.broadcast(img); stats.onFrame(img) },
			func(m map[string]any) { hub.status(m) },
		)
		go sess.retransmit(hub.done)

		// Keep the mapping alive and measure RTT.
		go func() {
			tick := time.NewTicker(time.Second)
			defer tick.Stop()
			for range tick.C {
				_ = sess.send(Ping, uint32(time.Now().UnixMilli()), nil)
				if time.Since(time.Unix(0, sess.lastRecv.Load())) > 25*time.Second && sess.live.Load() {
					log.Printf("peer silent for 25s — session considered dead")
					sess.live.Store(false)
				}
			}
		}()

		log.Printf("handshaking with %s …", *endpoint)
		if err := sess.punch(*timeout); err != nil {
			log.Printf("warning: %v", err)
			log.Printf("the device may still punch in; keeping the socket open")
		} else {
			log.Printf("P2P established with %s", *endpoint)
		}
	}

	// One input path for both transports so the UI never branches on it.
	sendInput := func(m map[string]any) {
		if rc != nil {
			_ = rc.sendInput(m)
			return
		}
		sess.sendInput(m)
	}
	// A viewer that reconnects asks for a keyframe rather than waiting for the
	// device's periodic 3-second one: without it the first painted frame after a
	// tab suspend is a patch against a canvas the tab no longer remembers.
	hub.onAttach = func() { sendInput(map[string]any{"op": "keyframe"}) }

	// Authenticated surface: everything that touches the device. The page
	// itself is public — it carries no device data and has to load before the
	// operator can type a token into it.
	guard := func(h http.HandlerFunc) http.HandlerFunc {
		if *auth == "" {
			return h
		}
		wrapped := requireAuth(*auth, h)
		return func(w http.ResponseWriter, r *http.Request) { wrapped.ServeHTTP(w, r) }
	}

	mux := http.NewServeMux()

	mux.HandleFunc("/ws", guard(func(w http.ResponseWriter, r *http.Request) {
		hub.serveWS(w, r, sendInput)
	}))

	mux.HandleFunc("/stats", guard(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Cache-Control", "no-store")
		_ = json.NewEncoder(w).Encode(stats.snapshot(hub, sess, rc))
	}))

	mux.HandleFunc("/metrics", guard(func(w http.ResponseWriter, r *http.Request) {
		writeMetrics(w, stats, hub, sess, rc)
	}))

	mux.HandleFunc("/healthz", func(w http.ResponseWriter, r *http.Request) {
		// Render (and every other PaaS) polls this. It answers 200 while the
		// process is up; link state is reported in the body, not the status
		// code, so a transient device disconnect does not get the container
		// recycled out from under the operator.
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ok":        true,
			"live":      stats.live(),
			"clients":   hub.count(),
			"uptimeS":   int(time.Since(stats.started).Seconds()),
			"transport": transportName(rc),
		})
	})

	ui := func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Frame-Options", "DENY")
		w.Header().Set("Referrer-Policy", "no-referrer")
		_, _ = w.Write([]byte(indexHTML))
	}
	mux.HandleFunc("/", ui)

	handler := http.Handler(mux)

	srv := &http.Server{
		Addr:              *listen,
		Handler:           handler,
		ReadHeaderTimeout: 10 * time.Second,
	}

	log.Printf("viewer ready → http://%s/  (transport=%s, auth=%v)",
		*listen, transportName(rc), *auth != "")

	// Graceful shutdown: a container restart mid-frame leaves the browser tab
	// retrying against a dead port, which looks like a viewer bug.
	ctx, stop := signalContext()
	defer stop()
	go func() {
		<-ctx.Done()
		hub.stop()
		shutdownCtx, cancel := contextWithTimeout(5 * time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdownCtx)
	}()

	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Fatalf("http: %v", err)
	}
}

// defaultListen resolves the bind address for both worlds:
//
//	locally  → 127.0.0.1:8777, so a laptop viewer is not a network service
//	PaaS     → 0.0.0.0:$PORT, because a container that binds loopback is
//	           unreachable and the health check fails with no explanation
//
// VIEWER_LISTEN wins over both. The public-bind guard in main() still applies,
// so a container cannot come up without a token.
func defaultListen() string {
	if v := strings.TrimSpace(os.Getenv("VIEWER_LISTEN")); v != "" {
		return v
	}
	if port := strings.TrimSpace(os.Getenv("PORT")); port != "" {
		return "0.0.0.0:" + port
	}
	return "127.0.0.1:8777"
}

func transportName(rc *relayClient) string {
	if rc != nil {
		return "relay"
	}
	return "p2p"
}

func boolTo01(b bool) int {
	if b {
		return 1
	}
	return 0
}
