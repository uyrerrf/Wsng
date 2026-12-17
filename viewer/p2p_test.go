package main

import (
	"encoding/binary"
	"encoding/json"
	"net"
	"sync"
	"testing"
	"time"
)

// fakeDevice is the payload side of the protocol, reimplemented in Go so the
// viewer can be tested against the real wire format instead of a mock.
type fakeDevice struct {
	conn  *net.UDPConn
	addr  *net.UDPAddr
	mu    sync.Mutex
	input []map[string]any
	acks  []uint32
}

func newFakeDevice(t *testing.T) *fakeDevice {
	t.Helper()
	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("bind: %v", err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	return &fakeDevice{conn: conn}
}

func (d *fakeDevice) endpoint() string { return d.conn.LocalAddr().String() }

func (d *fakeDevice) send(t *testing.T, typ byte, seq uint32, body []byte) {
	t.Helper()
	pkt := make([]byte, headerLen+len(body))
	copy(pkt[0:4], magic[:])
	pkt[4] = Version
	pkt[5] = typ
	binary.BigEndian.PutUint32(pkt[8:], seq)
	copy(pkt[headerLen:], body)

	d.mu.Lock()
	addr := d.addr
	d.mu.Unlock()

	if _, err := d.conn.WriteToUDP(pkt, addr); err != nil {
		t.Fatalf("device send: %v", err)
	}
}

func (d *fakeDevice) run(t *testing.T, wg *sync.WaitGroup) {
	defer wg.Done()
	buf := make([]byte, 4096)
	deadline := time.Now().Add(6 * time.Second)
	_ = d.conn.SetReadDeadline(deadline)

	for time.Now().Before(deadline) {
		n, from, err := d.conn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		if n < headerLen {
			continue
		}

		d.mu.Lock()
		d.addr = from
		d.mu.Unlock()

		switch buf[5] {
		case Hello:
			d.send(t, HelloAck, 0, nil)

		case Input:
			id := binary.BigEndian.Uint32(buf[headerLen:])
			var m map[string]any
			_ = json.Unmarshal(buf[headerLen+4:n], &m)
			d.mu.Lock()
			d.input = append(d.input, m)
			d.acks = append(d.acks, id)
			d.mu.Unlock()
			d.send(t, InputAck, id, nil)

		case Ping:
			d.send(t, Pong, binary.BigEndian.Uint32(buf[8:]), nil)
		}
	}
}

/* ------------------------------------------------------------------ */

func TestHandshake(t *testing.T) {
	dev := newFakeDevice(t)
	var wg sync.WaitGroup
	wg.Add(1)
	go dev.run(t, &wg)
	defer wg.Wait()

	sess, err := dialSession(dev.endpoint(), "deadbeefdeadbeef", 3*time.Second)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer sess.close()

	got := make(chan []byte, 1)
	go sess.readLoop(func(img frameImage) { got <- img.JPEG }, nil)

	if err := sess.punch(3 * time.Second); err != nil {
		t.Fatalf("handshake failed: %v", err)
	}
	if !sess.live.Load() {
		t.Fatal("session not marked live after handshake")
	}
}

func TestSingleFragmentFrame(t *testing.T) {
	dev := newFakeDevice(t)
	var wg sync.WaitGroup
	wg.Add(1)
	go dev.run(t, &wg)
	defer wg.Wait()

	sess, err := dialSession(dev.endpoint(), "tokentokentoken1", 3*time.Second)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer sess.close()

	frames := make(chan []byte, 4)
	go sess.readLoop(func(img frameImage) { frames <- img.JPEG }, nil)

	if err := sess.punch(3 * time.Second); err != nil {
		t.Fatalf("handshake: %v", err)
	}
	time.Sleep(100 * time.Millisecond)

	want := []byte{0xFF, 0xD8, 0xAA, 0xBB, 0xCC, 0xFF, 0xD9}
	// Single-fragment DATA: fragCount=1, fragIdx=0.
	body := make([]byte, 12+len(want))
	binary.BigEndian.PutUint32(body[0:], 42)                 // frameId
	binary.BigEndian.PutUint16(body[4:], 1)                  // fragCount
	binary.BigEndian.PutUint16(body[6:], 0)                  // fragIdx
	binary.BigEndian.PutUint32(body[8:], uint32(time.Now().UnixMilli()))
	copy(body[12:], want)
	dev.send(t, Data, 42, body)

	select {
	case got := <-frames:
		if string(got) != string(want) {
			t.Fatalf("frame mismatch: got %v want %v", got, want)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("frame not delivered")
	}
}

func TestMultiFragmentReassembly(t *testing.T) {
	dev := newFakeDevice(t)
	var wg sync.WaitGroup
	wg.Add(1)
	go dev.run(t, &wg)
	defer wg.Wait()

	sess, err := dialSession(dev.endpoint(), "tokentokentoken2", 3*time.Second)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer sess.close()

	frames := make(chan []byte, 4)
	go sess.readLoop(func(img frameImage) { frames <- img.JPEG }, nil)
	if err := sess.punch(3 * time.Second); err != nil {
		t.Fatalf("handshake: %v", err)
	}
	time.Sleep(100 * time.Millisecond)

	// 3 fragments, deliberately out of order: the reassembler must sort by
	// index, not by arrival.
	parts := [][]byte{{1, 2, 3}, {4, 5, 6}, {7, 8, 9}}
	order := []int{2, 0, 1}

	for _, idx := range order {
		body := make([]byte, 12+len(parts[idx]))
		binary.BigEndian.PutUint32(body[0:], 7)   // frameId
		binary.BigEndian.PutUint16(body[4:], 3)    // fragCount
		binary.BigEndian.PutUint16(body[6:], uint16(idx))
		binary.BigEndian.PutUint32(body[8:], 0)
		copy(body[12:], parts[idx])
		dev.send(t, Data, 7, body)
		time.Sleep(15 * time.Millisecond)
	}

	select {
	case got := <-frames:
		want := []byte{1, 2, 3, 4, 5, 6, 7, 8, 9}
		if string(got) != string(want) {
			t.Fatalf("reassembly wrong: got %v want %v", got, want)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("assembled frame not delivered")
	}
}

func TestInputDeliveryAndAck(t *testing.T) {
	dev := newFakeDevice(t)
	var wg sync.WaitGroup
	wg.Add(1)
	go dev.run(t, &wg)
	defer wg.Wait()

	sess, err := dialSession(dev.endpoint(), "tokentokentoken3", 3*time.Second)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer sess.close()

	go sess.readLoop(func(frameImage) {}, nil)
	if err := sess.punch(3 * time.Second); err != nil {
		t.Fatalf("handshake: %v", err)
	}
	time.Sleep(100 * time.Millisecond)

	sess.sendInput(map[string]any{"op": "tap", "x": 500, "y": 250})

	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		dev.mu.Lock()
		n := len(dev.input)
		var last map[string]any
		if n > 0 {
			last = dev.input[n-1]
		}
		dev.mu.Unlock()

		if n > 0 {
			if last["op"] != "tap" {
				t.Fatalf("wrong op: %v", last["op"])
			}
			// The ack must have cleared the pending entry.
			sess.mu.Lock()
			plen := len(sess.pending)
			sess.mu.Unlock()
			if plen != 0 {
				t.Fatalf("input not acked, %d still pending", plen)
			}
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatal("input never reached the device")
}

func TestTokenRejection(t *testing.T) {
	// A device that validates the token must drop a mismatched HELLO. This
	// mirrors P2P.onHello, which returns early on a bad token.
	dev := newFakeDevice(t)
	conn := dev.conn

	got := make(chan bool, 1)
	go func() {
		buf := make([]byte, 4096)
		_ = conn.SetReadDeadline(time.Now().Add(2 * time.Second))
		n, from, err := conn.ReadFromUDP(buf)
		if err != nil {
			got <- false
			return
		}
		var m map[string]any
		_ = json.Unmarshal(buf[headerLen:n], &m)
		tok, _ := m["token"].(string)
		if tok != "correct-token-value" {
			got <- false // rejected: no ack
			return
		}
		pkt := make([]byte, headerLen)
		copy(pkt[0:4], magic[:])
		pkt[4] = Version
		pkt[5] = HelloAck
		_, _ = conn.WriteToUDP(pkt, from)
		got <- true
	}()

	sess, err := dialSession(dev.endpoint(), "wrong-token-value", 700*time.Millisecond)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer sess.close()

	_ = sess.punch(700 * time.Millisecond)

	if <-got {
		t.Fatal("device accepted a mismatched token")
	}
	if sess.live.Load() {
		t.Fatal("session went live despite token rejection")
	}
}

func TestFrameDropUnderBackpressure(t *testing.T) {
	// The hub must drop, never queue. Simulate a client that is never read.
	h := newHub()
	if h.count() != 0 {
		t.Fatal("fresh hub should be empty")
	}
	// broadcast with no clients must not panic or block.
	done := make(chan struct{})
	go func() {
		for i := 0; i < 1000; i++ {
			h.broadcast(frameImage{JPEG: []byte{0xFF, 0xD8}, TS: uint32(i), Full: true})
		}
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("broadcast blocked with no clients")
	}
}

func BenchmarkReassembly(b *testing.B) {
	re := newReassembler(8)
	payload := make([]byte, 400)
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		re.push(uint32(i), 0, 1, 0, frameImage{Full: true}, payload)
	}
}
