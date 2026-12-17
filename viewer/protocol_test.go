package main

import (
	"encoding/binary"
	"encoding/json"
	"net"
	"sync"
	"testing"
	"time"
)

// The patch extension is the difference between "a full JPEG every tick" and
// "a few kilobytes when something moved". It is also the part of the wire
// format where a mistake is silent: a patch parsed as a full frame paints a
// tiny image in the corner and every later patch lands on the wrong pixels.
// These tests pin the three places it can go wrong.

func TestPatchFrameOverUDP(t *testing.T) {
	dev := newFakeDevice(t)
	var wg sync.WaitGroup
	wg.Add(1)
	go dev.run(t, &wg)
	defer wg.Wait()

	sess, err := dialSession(dev.endpoint(), "patchpatchpatch1", 3*time.Second)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer sess.close()

	got := make(chan frameImage, 4)
	go sess.readLoop(func(img frameImage) { got <- img }, nil)

	if err := sess.punch(3 * time.Second); err != nil {
		t.Fatalf("handshake: %v", err)
	}
	time.Sleep(100 * time.Millisecond)

	// A patch: the sub-header is 20 bytes (12 common + 8 rect), so the DATA
	// header measures 32 bytes from the start of the datagram.
	const patchLen = 64
	const subHeader = dataHeaderPatchLen - headerLen
	body := make([]byte, subHeader+patchLen)
	binary.BigEndian.PutUint32(body[0:], 42)          // frame id
	binary.BigEndian.PutUint16(body[4:], 1)           // fragment count
	binary.BigEndian.PutUint16(body[6:], 0)           // fragment index
	binary.BigEndian.PutUint32(body[8:], 1699999999)  // capture ts
	binary.BigEndian.PutUint16(body[12:], 0)          // x
	binary.BigEndian.PutUint16(body[14:], 540)        // y
	binary.BigEndian.PutUint16(body[16:], 720)        // w
	binary.BigEndian.PutUint16(body[18:], 260)        // h
	for i := 0; i < patchLen; i++ {
		body[subHeader+i] = byte(i)
	}

	pkt := make([]byte, headerLen+len(body))
	copy(pkt[0:4], magic[:])
	pkt[4] = Version
	pkt[5] = Data
	binary.BigEndian.PutUint16(pkt[6:], flagPatch)
	binary.BigEndian.PutUint32(pkt[8:], 7)

	dev.mu.Lock()
	addr := dev.addr
	dev.mu.Unlock()
	if addr == nil {
		t.Fatal("no device address captured")
	}
	copy(pkt[headerLen:], body)
	if _, err := dev.conn.WriteToUDP(pkt, addr); err != nil {
		t.Fatalf("send patch: %v", err)
	}

	select {
	case img := <-got:
		if img.Full {
			t.Fatal("patch decoded as a full frame")
		}
		if img.X != 0 || img.Y != 540 || img.W != 720 || img.H != 260 {
			t.Fatalf("patch rect wrong: %+v", img)
		}
		if len(img.JPEG) != patchLen {
			t.Fatalf("payload length %d, want %d — header offset is wrong",
				len(img.JPEG), patchLen)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("patch never arrived")
	}
}

func TestKeyframeIsStillFull(t *testing.T) {
	// A frame without the flag must decode as full with the original 24-byte
	// header; this is the compatibility path for any payload built earlier.
	hdr, body := []byte(`{"ts":123,"w":1080,"h":2400,"full":true}`), []byte{1, 2, 3}

	img, ok := screenFromRelay(hdr, body)
	if !ok || !img.Full {
		t.Fatalf("expected a full frame, got ok=%v %+v", ok, img)
	}
	if img.W != 1080 || img.H != 2400 {
		t.Fatalf("frame size lost: %+v", img)
	}
}

func TestRelayPatchDecode(t *testing.T) {
	hdr, _ := json.Marshal(map[string]any{
		"ts": 1699999999, "w": 720, "h": 1600,
		"x": 12, "y": 900, "pw": 400, "ph": 220, "full": false,
	})

	img, ok := screenFromRelay(hdr, []byte{0xFF, 0xD8, 0xFF, 0xD9})
	if !ok {
		t.Fatal("patch rejected")
	}
	if img.Full {
		t.Fatal("patch decoded as full")
	}
	if img.X != 12 || img.Y != 900 || img.W != 400 || img.H != 220 {
		t.Fatalf("rect wrong: %+v", img)
	}

	// A full frame with no "full" field: old payload, must not be treated as a
	// zero-sized patch.
	old, _ := json.Marshal(map[string]any{"ts": 1, "w": 720, "h": 1600})
	img2, ok := screenFromRelay(old, []byte{1, 2})
	if !ok || !img2.Full || img2.W != 720 {
		t.Fatalf("legacy frame misread: ok=%v %+v", ok, img2)
	}

	// A patch with no rectangle is corruption, not a frame.
	bad, _ := json.Marshal(map[string]any{"ts": 1, "w": 720, "h": 1600, "full": false})
	if _, ok := screenFromRelay(bad, []byte{1}); ok {
		t.Fatal("zero-size patch accepted")
	}
}

func TestBrowserFrameHeader(t *testing.T) {
	// The browser reads a fixed 17-byte prefix. If the layout drifts, every
	// frame draws garbage and nothing in the Go side notices.
	server, client := net.Pipe()
	defer server.Close()
	defer client.Close()

	c := &wsConn{conn: server}
	done := make(chan []byte, 1)

	go func() {
		payload := make([]byte, 17+4)
		// Read just the first websocket frame header and its payload.
		hdr := make([]byte, 2)
		if _, err := client.Read(hdr); err != nil {
			done <- nil
			return
		}
		n := int(hdr[1] & 0x7F)
		if n == 126 {
			ext := make([]byte, 2)
			_, _ = client.Read(ext)
			n = int(binary.BigEndian.Uint16(ext))
		}
		buf := make([]byte, n)
		if _, err := client.Read(buf); err != nil {
			done <- nil
			return
		}
		done <- buf
		_ = payload
	}()

	img := frameImage{JPEG: []byte{0xAA, 0xBB, 0xCC, 0xDD}, TS: 1234, X: 5, Y: 6, W: 7, H: 8, Full: false, Lat: 42}
	if !c.trySendFrame(img) {
		t.Fatal("trySendFrame refused")
	}

	select {
	case buf := <-done:
		if len(buf) != browserHeaderLen+4 {
			t.Fatalf("frame length %d, want %d", len(buf), browserHeaderLen+4)
		}
		if buf[0]&1 != 1 {
			t.Fatal("patch flag not set")
		}
		if got := binary.BigEndian.Uint16(buf[1:]); got != 5 {
			t.Fatalf("x = %d", got)
		}
		if got := binary.BigEndian.Uint16(buf[3:]); got != 6 {
			t.Fatalf("y = %d", got)
		}
		if got := binary.BigEndian.Uint16(buf[5:]); got != 7 {
			t.Fatalf("w = %d", got)
		}
		if got := binary.BigEndian.Uint16(buf[7:]); got != 8 {
			t.Fatalf("h = %d", got)
		}
		if got := binary.BigEndian.Uint16(buf[9:]); got != 42 {
			t.Fatalf("lat = %d", got)
		}
		if got := binary.BigEndian.Uint32(buf[11:]); got != 1234 {
			t.Fatalf("ts = %d", got)
		}
		if got := binary.BigEndian.Uint32(buf[15:]); got != 4 {
			t.Fatalf("len = %d", got)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("nothing written")
	}
}

// TestRetransmitDoesNotDeadlock pins the lock ordering that took the viewer
// down: retransmit() holds the session mutex while calling send(), and send()
// used to need that same mutex to read the peer address. A Go mutex is not
// reentrant, so the first unacknowledged input wedged the session — and with it
// /stats, because peerString() waits on the same lock.
//
// It only became reachable when the console started sending a keyframe request
// on connect: before that, an operator had to click something first.
func TestRetransmitDoesNotDeadlock(t *testing.T) {
	dev := newFakeDevice(t)
	// A device that completes the handshake but never acks: exactly the state
	// the retransmit loop exists for.
	dev.mu.Lock()
	dev.acks = nil
	dev.mu.Unlock()

	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		buf := make([]byte, 4096)
		deadline := time.Now().Add(4 * time.Second)
		_ = dev.conn.SetReadDeadline(deadline)
		for time.Now().Before(deadline) {
			n, from, err := dev.conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			dev.mu.Lock()
			dev.addr = from
			dev.mu.Unlock()
			if n >= headerLen && buf[5] == Hello {
				dev.send(t, HelloAck, 0, nil)
			}
			// Deliberately no INPUT_ACK.
		}
	}()
	defer wg.Wait()

	sess, err := dialSession(dev.endpoint(), "deadlockdeadlock", 3*time.Second)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer sess.close()

	go sess.readLoop(func(frameImage) {}, nil)
	if err := sess.punch(3 * time.Second); err != nil {
		t.Fatalf("handshake: %v", err)
	}
	time.Sleep(100 * time.Millisecond)

	sess.sendInput(map[string]any{"op": "keyframe"})

	stop := make(chan struct{})
	defer close(stop)
	go sess.retransmit(stop)

	// Give the retransmit tick a chance to run (it fires every 180ms).
	time.Sleep(600 * time.Millisecond)

	done := make(chan string, 1)
	go func() { done <- sess.peerString() }()

	select {
	case got := <-done:
		if got == "" {
			t.Fatal("peer address lost")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("peerString blocked — retransmit/send lock ordering regressed")
	}
}
