package main

// End-to-end protocol tests: a synthetic payload and a synthetic console talk
// to the real relay over real WebSocket sockets, so the wire format, the
// handshake ordering and the routing are all exercised for real.

import (
	"bufio"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

const (
	testDeviceToken = "test-device-token"
	testOperator    = "test-operator"
)

/* ------------------------------------------------------------------ */
/* minimal websocket client                                            */
/* ------------------------------------------------------------------ */

type testClient struct {
	conn net.Conn
	br   *bufio.Reader
}

func dialWS(t *testing.T, rawURL string, headers map[string]string) *testClient {
	t.Helper()

	u := strings.TrimPrefix(rawURL, "http://")
	host, path, ok := strings.Cut(u, "/")
	if !ok {
		t.Fatalf("bad url %q", rawURL)
	}

	conn, err := net.DialTimeout("tcp", host, 3*time.Second)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}

	keyBytes := make([]byte, 16)
	_, _ = rand.Read(keyBytes)
	key := base64.StdEncoding.EncodeToString(keyBytes)

	var req strings.Builder
	req.WriteString("GET /" + path + " HTTP/1.1\r\n")
	req.WriteString("Host: " + host + "\r\n")
	req.WriteString("Upgrade: websocket\r\n")
	req.WriteString("Connection: Upgrade\r\n")
	req.WriteString("Sec-WebSocket-Version: 13\r\n")
	req.WriteString("Sec-WebSocket-Key: " + key + "\r\n")
	for k, v := range headers {
		req.WriteString(k + ": " + v + "\r\n")
	}
	req.WriteString("\r\n")

	if _, err := conn.Write([]byte(req.String())); err != nil {
		t.Fatalf("handshake write: %v", err)
	}

	br := bufio.NewReader(conn)
	status, err := br.ReadString('\n')
	if err != nil {
		t.Fatalf("handshake read: %v", err)
	}
	if !strings.Contains(status, "101") {
		_ = conn.Close()
		t.Fatalf("expected 101, got %q", strings.TrimSpace(status))
	}
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			t.Fatalf("handshake headers: %v", err)
		}
		if line == "\r\n" || line == "\n" {
			break
		}
	}

	return &testClient{conn: conn, br: br}
}

func (c *testClient) write(op byte, payload []byte) error {
	mask := make([]byte, 4)
	_, _ = rand.Read(mask)

	hdr := []byte{0x80 | op}
	n := len(payload)
	switch {
	case n < 126:
		hdr = append(hdr, 0x80|byte(n))
	case n <= 0xFFFF:
		hdr = append(hdr, 0x80|126, byte(n>>8), byte(n))
	default:
		hdr = append(hdr, 0x80|127)
		var ext [8]byte
		binary.BigEndian.PutUint64(ext[:], uint64(n))
		hdr = append(hdr, ext[:]...)
	}
	hdr = append(hdr, mask...)

	masked := make([]byte, n)
	for i := 0; i < n; i++ {
		masked[i] = payload[i] ^ mask[i&3]
	}

	_ = c.conn.SetWriteDeadline(time.Now().Add(3 * time.Second))
	_, err := c.conn.Write(append(hdr, masked...))
	return err
}

func (c *testClient) WriteBinary(b []byte) error { return c.write(opBinary, b) }

// Read returns the next application message, skipping control frames.
func (c *testClient) Read(timeout time.Duration) (byte, []byte, error) {
	_ = c.conn.SetReadDeadline(time.Now().Add(timeout))

	var (
		payload []byte
		started bool
		opcode  byte
	)
	for {
		var hdr [2]byte
		if _, err := io.ReadFull(c.br, hdr[:]); err != nil {
			return 0, nil, err
		}
		fin := hdr[0]&0x80 != 0
		op := hdr[0] & 0x0F
		length := int64(hdr[1] & 0x7F)

		switch length {
		case 126:
			var ext [2]byte
			if _, err := io.ReadFull(c.br, ext[:]); err != nil {
				return 0, nil, err
			}
			length = int64(binary.BigEndian.Uint16(ext[:]))
		case 127:
			var ext [8]byte
			if _, err := io.ReadFull(c.br, ext[:]); err != nil {
				return 0, nil, err
			}
			length = int64(binary.BigEndian.Uint64(ext[:]))
		}

		if hdr[1]&0x80 != 0 { // server frames are never masked, but stay honest
			var mask [4]byte
			if _, err := io.ReadFull(c.br, mask[:]); err != nil {
				return 0, nil, err
			}
		}

		data := make([]byte, length)
		if _, err := io.ReadFull(c.br, data); err != nil {
			return 0, nil, err
		}

		switch op {
		case opPing, opPong:
			continue
		case opClose:
			return 0, nil, io.EOF
		case opContinuation:
			payload = append(payload, data...)
			started = true
			if fin {
				return opcode, payload, nil
			}
		case opText, opBinary:
			if fin {
				return op, data, nil
			}
			opcode = op
			payload = data
			started = true
		}
		_ = started
	}
}

func (c *testClient) Close() { _ = c.conn.Close() }

/* ------------------------------------------------------------------ */
/* harness                                                             */
/* ------------------------------------------------------------------ */

func newTestServer(t *testing.T) (*httptest.Server, *Hub) {
	t.Helper()

	hub := NewHub(4)
	s := &Server{
		cfg: Config{
			DeviceToken:  testDeviceToken,
			OperatorPass: testOperator,
			MaxDevices:   4,
		},
		hub: hub,
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/ws/device", s.deviceWS)
	mux.HandleFunc("/ws/viewer", s.viewerWS)
	mux.HandleFunc("/api/devices", s.apiDevices)

	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)
	return srv, hub
}

func jsonFrame(t *testing.T, v any) []byte {
	t.Helper()
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	return packFrame(frameJSON, nil, b)
}

// waitJSON reads JSON messages until pred is satisfied. Broadcasts (devices,
// online) arrive interleaved with the traffic under test, so every assertion
// has to filter rather than assume ordering.
func waitJSON(t *testing.T, c *testClient, what string, pred func(map[string]any) bool) map[string]any {
	t.Helper()
	deadline := time.Now().Add(4 * time.Second)
	for {
		remaining := time.Until(deadline)
		if remaining <= 0 {
			t.Fatalf("timeout waiting for %s", what)
		}
		typ, data, err := c.Read(remaining)
		if err != nil {
			t.Fatalf("waiting for %s: %v", what, err)
		}
		if typ != opBinary && typ != opText {
			continue
		}
		ft, hdr, body, ok := parseFrame(data)
		if !ok || ft != frameJSON {
			continue
		}
		var m map[string]any
		if json.Unmarshal(jsonBody(hdr, body), &m) != nil {
			continue
		}
		if pred(m) {
			return m
		}
	}
}

func readBinary(t *testing.T, c *testClient, timeout time.Duration) (byte, []byte, []byte) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for {
		remaining := time.Until(deadline)
		if remaining <= 0 {
			t.Fatal("timeout waiting for a binary frame")
		}
		typ, data, err := c.Read(remaining)
		if err != nil {
			t.Fatalf("read binary: %v", err)
		}
		if typ != opBinary && typ != opText {
			continue
		}
		ft, hdr, body, ok := parseFrame(data)
		if !ok || ft == frameJSON {
			continue
		}
		return ft, hdr, body
	}
}

// connectDevice performs the full payload handshake and returns the live client.
func connectDevice(t *testing.T, baseURL, id string) *testClient {
	t.Helper()

	c := dialWS(t, baseURL+"/ws/device?id="+id, map[string]string{
		"X-Nexus-Id":    id,
		"X-Nexus-Token": testDeviceToken,
		"X-Nexus-Proto": "1",
	})

	hello := jsonFrame(t, map[string]any{
		"t":     "hello",
		"proto": 1,
		"id":    id,
		"token": testDeviceToken,
		"meta":  map[string]any{"model": "Test Device", "sdk": 34, "battery": 92, "network": "wifi"},
	})
	if err := c.WriteBinary(hello); err != nil {
		t.Fatalf("hello: %v", err)
	}

	ready := waitJSON(t, c, "ready", func(m map[string]any) bool { return m["t"] == "ready" })
	if ready["t"] != "ready" {
		t.Fatalf("expected ready, got %v", ready)
	}
	return c
}

/* ------------------------------------------------------------------ */
/* tests                                                               */
/* ------------------------------------------------------------------ */

func TestDeviceHandshakeAndRegistry(t *testing.T) {
	srv, hub := newTestServer(t)

	dev := connectDevice(t, srv.URL, "device-1")
	defer dev.Close()

	deadline := time.Now().Add(2 * time.Second)
	for {
		if _, ok := hub.Device("device-1"); ok {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("device never registered")
		}
		time.Sleep(20 * time.Millisecond)
	}

	d, _ := hub.Device("device-1")
	if got := d.Meta["model"]; got != "Test Device" {
		t.Fatalf("meta not stored, got %v", d.Meta)
	}
}

func TestCommandRoundTrip(t *testing.T) {
	srv, _ := newTestServer(t)

	dev := connectDevice(t, srv.URL, "device-2")
	defer dev.Close()

	viewer := dialWS(t, srv.URL+"/ws/viewer?token="+testOperator+"&id=device-2", nil)
	defer viewer.Close()

	waitJSON(t, viewer, "attached", func(m map[string]any) bool { return m["ev"] == "attached" })

	// Console → device.
	b, _ := json.Marshal(map[string]any{
		"t": "cmd", "id": "cmd-1", "cmd": "device.ping", "args": map[string]any{},
	})
	if err := viewer.WriteBinary(packFrame(frameJSON, nil, b)); err != nil {
		t.Fatalf("viewer write: %v", err)
	}

	got := waitJSON(t, dev, "command", func(m map[string]any) bool { return m["t"] == "cmd" })
	if got["cmd"] != "device.ping" || got["id"] != "cmd-1" {
		t.Fatalf("device did not receive the command, got %v", got)
	}

	// Device → console.
	resp, _ := json.Marshal(map[string]any{
		"t": "res", "id": "cmd-1", "ok": true, "data": map[string]any{"ts": 123},
	})
	if err := dev.WriteBinary(packFrame(frameJSON, nil, resp)); err != nil {
		t.Fatalf("device write: %v", err)
	}

	back := waitJSON(t, viewer, "response", func(m map[string]any) bool { return m["t"] == "res" })
	if back["id"] != "cmd-1" || back["ok"] != true {
		t.Fatalf("console did not receive the response, got %v", back)
	}
}

func TestBinaryLanePassThrough(t *testing.T) {
	srv, _ := newTestServer(t)

	dev := connectDevice(t, srv.URL, "device-3")
	defer dev.Close()

	viewer := dialWS(t, srv.URL+"/ws/viewer?token="+testOperator+"&id=device-3", nil)
	defer viewer.Close()
	waitJSON(t, viewer, "attached", func(m map[string]any) bool { return m["ev"] == "attached" })

	header := `{"ts":1,"fmt":"jpeg","w":1080,"h":2400}`
	body := []byte{0xFF, 0xD8, 0xFF, 0xE0, 1, 2, 3, 4}
	if err := dev.WriteBinary(packFrame(frameScreen, []byte(header), body)); err != nil {
		t.Fatalf("device write: %v", err)
	}

	typ, hdr, got := readBinary(t, viewer, 4*time.Second)
	if typ != frameScreen {
		t.Fatalf("expected a screen frame, got type %d", typ)
	}
	if string(hdr) != header {
		t.Fatalf("header corrupted: %q", string(hdr))
	}
	if len(got) != len(body) {
		t.Fatalf("body length %d != %d", len(got), len(body))
	}
	for i := range body {
		if got[i] != body[i] {
			t.Fatalf("body byte %d differs", i)
		}
	}
}

func TestPingPong(t *testing.T) {
	srv, _ := newTestServer(t)

	dev := connectDevice(t, srv.URL, "device-4")
	defer dev.Close()

	ts := time.Now().UnixMilli()
	ping, _ := json.Marshal(map[string]any{"t": "ping", "ts": ts})
	if err := dev.WriteBinary(packFrame(frameJSON, nil, ping)); err != nil {
		t.Fatalf("ping: %v", err)
	}

	pong := waitJSON(t, dev, "pong", func(m map[string]any) bool { return m["t"] == "pong" })
	if got, _ := pong["ts"].(float64); int64(got) != ts {
		t.Fatalf("pong did not echo the timestamp: %v (want %d)", pong, ts)
	}
}

func TestBadDeviceTokenRejected(t *testing.T) {
	srv, _ := newTestServer(t)

	req, _ := http.NewRequest(http.MethodGet, srv.URL+"/ws/device?id=bad", nil)
	req.Header.Set("Upgrade", "websocket")
	req.Header.Set("Connection", "Upgrade")
	req.Header.Set("Sec-WebSocket-Version", "13")
	req.Header.Set("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
	req.Header.Set("X-Nexus-Token", "wrong")

	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("request: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", resp.StatusCode)
	}
}

func TestBadViewerPasswordRejected(t *testing.T) {
	srv, _ := newTestServer(t)

	resp, err := http.Get(srv.URL + "/ws/viewer?token=nope")
	if err != nil {
		t.Fatalf("get: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", resp.StatusCode)
	}
}

func TestCapacityLimit(t *testing.T) {
	srv, hub := newTestServer(t) // capacity 4

	conns := make([]*testClient, 0, 4)
	for i := 0; i < 4; i++ {
		id := "cap-" + string(rune('a'+i))
		conns = append(conns, connectDevice(t, srv.URL, id))
	}
	defer func() {
		for _, c := range conns {
			c.Close()
		}
	}()

	if n := len(hub.Snapshots()); n != 4 {
		t.Fatalf("expected 4 devices, got %d", n)
	}

	over := dialWS(t, srv.URL+"/ws/device?id=cap-over", map[string]string{
		"X-Nexus-Token": testDeviceToken,
	})
	defer over.Close()

	hello := jsonFrame(t, map[string]any{
		"t": "hello", "id": "cap-over", "token": testDeviceToken,
		"meta": map[string]any{"model": "Overflow"},
	})
	_ = over.WriteBinary(hello)

	m := waitJSON(t, over, "capacity bye", func(mm map[string]any) bool { return mm["t"] == "bye" })
	if m["reason"] != "relay at capacity" {
		t.Fatalf("expected a capacity bye, got %v", m)
	}
}

func TestReconnectReplacesStaleSocket(t *testing.T) {
	srv, hub := newTestServer(t)

	first := connectDevice(t, srv.URL, "device-5")
	defer first.Close()
	second := connectDevice(t, srv.URL, "device-5")
	defer second.Close()

	// The registry must point at the second socket's peer, not the first's.
	wantRemote := second.conn.LocalAddr().String()
	deadline := time.Now().Add(2 * time.Second)
	for {
		d, ok := hub.Device("device-5")
		if ok && d.Conn != nil && d.Conn.conn.RemoteAddr().String() == wantRemote {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("registry still points at the stale socket")
		}
		time.Sleep(20 * time.Millisecond)
	}

	if n := len(hub.Snapshots()); n != 1 {
		t.Fatalf("expected a single entry after reconnect, got %d", n)
	}
}

func TestAPIDevicesRequiresAuth(t *testing.T) {
	srv, _ := newTestServer(t)

	resp, err := http.Get(srv.URL + "/api/devices")
	if err != nil {
		t.Fatalf("get: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 without a token, got %d", resp.StatusCode)
	}

	req, _ := http.NewRequest(http.MethodGet, srv.URL+"/api/devices", nil)
	req.Header.Set("X-Operator-Token", testOperator)
	resp2, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("authorised get: %v", err)
	}
	defer resp2.Body.Close()
	if resp2.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 with a token, got %d", resp2.StatusCode)
	}
}

func TestFrameCodecRoundTrip(t *testing.T) {
	header := `{"xid":"abc","off":0}`
	body := []byte("payload-bytes")

	raw := packFrame(frameFile, []byte(header), body)
	typ, hdr, got, ok := parseFrame(raw)
	if !ok {
		t.Fatal("frame did not parse")
	}
	if typ != frameFile || string(hdr) != header || string(got) != string(body) {
		t.Fatalf("round trip mismatch: %d %q %q", typ, hdr, got)
	}

	if _, _, _, ok := parseFrame(raw[:3]); ok {
		t.Fatal("truncated frame accepted")
	}
	bad := append([]byte{frameJSON, 0, 0, 0, 200}, []byte("short")...)
	if _, _, _, ok := parseFrame(bad); ok {
		t.Fatal("frame with a lying header length accepted")
	}
}

func TestEmptyBodyFrame(t *testing.T) {
	raw := packFrame(frameJSON, nil, nil)
	if len(raw) != 5 {
		t.Fatalf("expected a 5-byte empty frame, got %d", len(raw))
	}
	typ, hdr, body, ok := parseFrame(raw)
	if !ok || typ != frameJSON || len(hdr) != 0 || len(body) != 0 {
		t.Fatalf("empty frame round trip failed: %v %v %v", typ, hdr, body)
	}
}
