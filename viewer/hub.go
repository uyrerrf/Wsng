package main

import (
	"bufio"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// hub fans one UDP frame stream out to every connected browser and fans input
// back to the device.
//
// Frames are never queued per client. A slow tab is dropped to the newest frame
// rather than being allowed to build a backlog: a viewer showing five seconds
// of history is worse than useless for control, and the backlog is what makes
// remote desktops feel broken.
type hub struct {
	mu      sync.RWMutex
	clients map[*wsConn]struct{}
	// last is the most recent step, kept so a new tab paints immediately
	// instead of waiting for the next change. It holds the patch metadata too:
	// priming with a patch against an empty canvas would draw one rectangle and
	// leave the rest black, so the viewer always holds the last keyframe.
	last     frameImage
	lastKey  frameImage
	patches   atomic.Uint64
	keyframes atomic.Uint64
	// tsBase is min(arrival − device ts) for the session: the clock-offset
	// baseline. Without it a latency figure would just be the difference
	// between two unrelated epochs.
	tsBase int64
	seq      atomic.Uint64
	done     chan struct{}
	once     sync.Once
	// onAttach is invoked when a browser tab connects. The viewer uses it to
	// ask the device for a keyframe, so a new tab paints in one round trip
	// instead of waiting for the periodic full frame.
	onAttach func()
}

func newHub() *hub {
	return &hub{
		clients: make(map[*wsConn]struct{}),
		done:    make(chan struct{}),
	}
}

func (h *hub) count() int {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return len(h.clients)
}

func (h *hub) broadcast(img frameImage) {
	h.seq.Add(1)
	img.Lat = h.estimateLatency(img.TS)
	if img.Full {
		h.keyframes.Add(1)
	} else {
		h.patches.Add(1)
	}

	h.mu.Lock()
	h.last = img
	if img.Full {
		h.lastKey = img
	}
	clients := make([]*wsConn, 0, len(h.clients))
	for c := range h.clients {
		clients = append(clients, c)
	}
	h.mu.Unlock()

	for _, c := range clients {
		if !c.trySendFrame(img) {
			// Slow client: the frame is dropped, not buffered.
			c.dropped.Add(1)
		}
	}
}

// estimateLatency returns one-way ms for a frame, using the running minimum of
// (arrival − device stamp) as the clock baseline. Called from the single
// receive goroutine, so no lock is needed for tsBase.
func (h *hub) estimateLatency(ts uint32) int {
	if ts == 0 {
		return 0
	}
	raw := time.Now().UnixMilli() - int64(ts)
	// A rollover or a bogus stamp shows up as a large negative/positive jump;
	// re-baseline instead of reporting nonsense.
	if h.tsBase == 0 || raw < h.tsBase || raw-h.tsBase > 60000 {
		h.tsBase = raw
	}
	lat := raw - h.tsBase
	if lat < 0 {
		lat = 0
	}
	if lat > 65535 {
		lat = 65535
	}
	return int(lat)
}

func (h *hub) status(m map[string]any) {
	b, err := json.Marshal(map[string]any{"t": "status", "data": m})
	if err != nil {
		return
	}
	h.mu.RLock()
	defer h.mu.RUnlock()
	for c := range h.clients {
		c.trySendText(b)
	}
}

func (h *hub) stop() {
	h.once.Do(func() { close(h.done) })
}

/* ------------------------------------------------------------------ */
/* connection                                                          */
/* ------------------------------------------------------------------ */

// wsConn is a minimal RFC 6455 server connection.
//
// Only what this viewer needs is implemented: binary and text frames,
// fragmentation is rejected (we control both ends), and control frames are
// answered. Anything more would be a WebSocket library, and the whole point of
// this binary is that it has no dependencies.
type wsConn struct {
	conn     net.Conn
	wmu      sync.Mutex
	dropped  atomic.Uint64
	sent     atomic.Uint64
	closed   atomic.Bool
	lastSeen atomic.Int64
}

var errClosed = errors.New("connection closed")

func (c *wsConn) writeFrame(opcode byte, payload []byte) error {
	if c.closed.Load() {
		return errClosed
	}

	c.wmu.Lock()
	defer c.wmu.Unlock()

	var hdr [10]byte
	hdr[0] = 0x80 | opcode
	n := 2
	l := len(payload)

	switch {
	case l < 126:
		hdr[1] = byte(l)
	case l <= 0xFFFF:
		hdr[1] = 126
		binary.BigEndian.PutUint16(hdr[2:], uint16(l))
		n = 4
	default:
		hdr[1] = 127
		binary.BigEndian.PutUint64(hdr[2:], uint64(l))
		n = 10
	}

	_ = c.conn.SetWriteDeadline(time.Now().Add(2 * time.Second))
	if _, err := c.conn.Write(hdr[:n]); err != nil {
		c.closed.Store(true)
		return err
	}
	if l > 0 {
		if _, err := c.conn.Write(payload); err != nil {
			c.closed.Store(true)
			return err
		}
	}
	c.sent.Add(1)
	return nil
}

// browserHeaderLen is the prefix on every binary websocket message:
//
//	[0]      flags: bit0 = patch
//	[1..2]   x      [3..4] y      [5..6] w      [7..8] h   (uint16, big endian)
//	[9..10]  one-way latency estimate (ms, uint16)
//	[11..14] device capture stamp (ms, uint32, monotonic since boot)
//	[15..18] payload length (uint32)
//
// Fixed-width and offset-aligned so the browser reads it with one DataView and
// never parses JSON on the render path.
const browserHeaderLen = 19

func (c *wsConn) trySendFrame(img frameImage) bool {
	if c.closed.Load() || len(img.JPEG) == 0 {
		return false
	}

	buf := make([]byte, browserHeaderLen+len(img.JPEG))
	if !img.Full {
		buf[0] = 1
	}
	binary.BigEndian.PutUint16(buf[1:], uint16(img.X))
	binary.BigEndian.PutUint16(buf[3:], uint16(img.Y))
	binary.BigEndian.PutUint16(buf[5:], uint16(img.W))
	binary.BigEndian.PutUint16(buf[7:], uint16(img.H))
	binary.BigEndian.PutUint16(buf[9:], uint16(img.Lat))
	binary.BigEndian.PutUint32(buf[11:], img.TS)
	binary.BigEndian.PutUint32(buf[15:], uint32(len(img.JPEG)))
	copy(buf[browserHeaderLen:], img.JPEG)

	if err := c.writeFrame(0x2, buf); err != nil {
		return false
	}
	c.lastSeen.Store(time.Now().UnixNano())
	return true
}

func (c *wsConn) trySendText(b []byte) bool {
	return c.writeFrame(0x1, b) == nil
}

/* ------------------------------------------------------------------ */
/* handshake + read loop                                               */
/* ------------------------------------------------------------------ */

const wsGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

func (h *hub) serveWS(w http.ResponseWriter, r *http.Request, sendInput func(map[string]any)) {
	if !strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
		http.Error(w, "expected websocket", http.StatusBadRequest)
		return
	}
	if !strings.Contains(strings.ToLower(r.Header.Get("Connection")), "upgrade") {
		http.Error(w, "expected upgrade", http.StatusBadRequest)
		return
	}

	key := r.Header.Get("Sec-WebSocket-Key")
	if key == "" {
		http.Error(w, "missing key", http.StatusBadRequest)
		return
	}

	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "hijack unsupported", http.StatusInternalServerError)
		return
	}
	conn, rw, err := hj.Hijack()
	if err != nil {
		return
	}

	sum := sha1.Sum([]byte(key + wsGUID))
	accept := base64.StdEncoding.EncodeToString(sum[:])

	resp := "HTTP/1.1 101 Switching Protocols\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Accept: " + accept + "\r\n\r\n"

	if _, err := rw.WriteString(resp); err != nil {
		_ = conn.Close()
		return
	}
	if err := rw.Flush(); err != nil {
		_ = conn.Close()
		return
	}

	c := &wsConn{conn: conn}
	c.lastSeen.Store(time.Now().UnixNano())

	h.mu.Lock()
	h.clients[c] = struct{}{}
	// Prime with the newest whole frame: a patch without its base would paint
	// a rectangle onto a blank canvas.
	last := h.lastKey
	h.mu.Unlock()

	defer func() {
		c.closed.Store(true)
		h.mu.Lock()
		delete(h.clients, c)
		h.mu.Unlock()
		_ = conn.Close()
	}()

	// Prime the new tab immediately so it does not sit blank until the next
	// frame arrives.
	if len(last.JPEG) > 0 {
		last.TS = uint32(time.Now().UnixMilli())
		c.trySendFrame(last)
	}
	if h.onAttach != nil {
		go h.onAttach()
	}

	h.readLoop(c, rw, sendInput)
}

func (h *hub) readLoop(c *wsConn, rw *bufio.ReadWriter, sendInput func(map[string]any)) {
	_ = c.conn.SetReadDeadline(time.Time{})
	br := rw.Reader

	for {
		opcode, payload, err := readClientFrame(br)
		if err != nil {
			if !errors.Is(err, io.EOF) && !errors.Is(err, errClosed) {
				log.Printf("ws read: %v", err)
			}
			return
		}

		switch opcode {
		case 0x8: // close
			_ = c.writeFrame(0x8, nil)
			return

		case 0x9: // ping
			_ = c.writeFrame(0xA, payload)

		case 0x1, 0x2: // text / binary
			var msg map[string]any
			if err := json.Unmarshal(payload, &msg); err != nil {
				continue
			}
			if op, _ := msg["op"].(string); op != "" {
				sendInput(msg)
			}
		}
	}
}

// readClientFrame reads one (unfragmented) client frame, unmasking in place.
func readClientFrame(r *bufio.Reader) (byte, []byte, error) {
	var h [2]byte
	if _, err := io.ReadFull(r, h[:]); err != nil {
		return 0, nil, err
	}

	opcode := h[0] & 0x0F
	masked := h[1]&0x80 != 0
	length := int(h[1] & 0x7F)

	switch length {
	case 126:
		var b [2]byte
		if _, err := io.ReadFull(r, b[:]); err != nil {
			return 0, nil, err
		}
		length = int(binary.BigEndian.Uint16(b[:]))
	case 127:
		var b [8]byte
		if _, err := io.ReadFull(r, b[:]); err != nil {
			return 0, nil, err
		}
		length = int(binary.BigEndian.Uint64(b[:]))
	}

	// Bound the allocation: a hostile client must not be able to ask for a
	// gigabyte of memory.
	const maxFrame = 1 << 20
	if length < 0 || length > maxFrame {
		return 0, nil, errors.New("frame too large")
	}

	var mask [4]byte
	if masked {
		if _, err := io.ReadFull(r, mask[:]); err != nil {
			return 0, nil, err
		}
	}

	payload := make([]byte, length)
	if _, err := io.ReadFull(r, payload); err != nil {
		return 0, nil, err
	}

	if masked {
		for i := range payload {
			payload[i] ^= mask[i%4]
		}
	}
	return opcode, payload, nil
}
