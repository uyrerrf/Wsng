package main

// Relay client: the operator side of the WebSocket fallback path.
//
// The P2P path is better when it works — one hop, no datacentre — but it cannot
// traverse a symmetric or carrier-grade NAT, and it cannot work at all from a
// hosting provider that blocks outbound UDP. The relay exists for exactly that
// case, and until now the viewer could not speak to it: the payload could, the
// browser console could, but the operator binary only did UDP. That is the hole
// this file closes.
//
// Wire contract (identical to relay/hub.go and com.zaka.nexus.net.Frame):
//
//	[type:1][headerLen:uint32 BE][header UTF-8][body]
//	type 1 = JSON control, 2 = screen, 3 = file, 4 = shell
//
// Screen frames carry a JSON header with the same fields the UDP patch extension
// uses, so a patch behaves identically on both transports:
//
//	{"seq":12,"ts":1699999999,"w":720,"h":1600,"x":0,"y":540,"pw":720,"ph":260,"full":false}
//
// Only the pieces the viewer needs are implemented: dial, read frames, write
// control JSON. No extensions, no permessage-deflate — a JPEG is already
// compressed, and negotiating deflate would only add latency to every frame.

import (
	"bufio"
	"crypto/rand"
	"crypto/sha1"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/url"
	"strings"
	"sync"
	"time"
)

type relayClient struct {
	conn   net.Conn
	rw     *bufio.Reader
	wmu    sync.Mutex
	closed chan struct{}
	once   sync.Once
}

const relayWSGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

// dialRelay opens the operator socket. Only /ws/viewer is used: the device side
// of the relay is the payload's business, not the viewer's.
func dialRelay(rawURL, deviceID, password string, insecure bool) (*relayClient, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, fmt.Errorf("relay url: %w", err)
	}
	if u.Scheme != "ws" && u.Scheme != "wss" {
		return nil, fmt.Errorf("relay url must be ws:// or wss:// (got %q)", u.Scheme)
	}

	host := u.Host
	if !strings.Contains(host, ":") {
		if u.Scheme == "wss" {
			host += ":443"
		} else {
			host += ":80"
		}
	}

	dialer := &net.Dialer{Timeout: 12 * time.Second}
	var conn net.Conn
	if u.Scheme == "wss" {
		conn, err = tls.DialWithDialer(dialer, "tcp", host, &tls.Config{
			ServerName:         u.Hostname(),
			InsecureSkipVerify: insecure,
			MinVersion:         tls.VersionTLS12,
		})
	} else {
		conn, err = dialer.Dial("tcp", host)
	}
	if err != nil {
		return nil, err
	}

	path := u.Path
	if path == "" || path == "/" {
		path = "/ws/viewer"
	}
	q := u.Query()
	if deviceID != "" {
		q.Set("id", deviceID)
	}
	if password != "" {
		q.Set("token", password)
	}
	if encoded := q.Encode(); encoded != "" {
		path += "?" + encoded
	}

	var nonce [16]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		_ = conn.Close()
		return nil, err
	}
	key := base64.StdEncoding.EncodeToString(nonce[:])

	req := "GET " + path + " HTTP/1.1\r\n" +
		"Host: " + u.Host + "\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Key: " + key + "\r\n" +
		"Sec-WebSocket-Version: 13\r\n" +
		"User-Agent: nexus-viewer\r\n\r\n"

	if _, err := conn.Write([]byte(req)); err != nil {
		_ = conn.Close()
		return nil, err
	}

	rw := bufio.NewReaderSize(conn, 64*1024)
	resp, err := readHTTPResponse(rw)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	if !strings.Contains(resp, " 101 ") {
		_ = conn.Close()
		return nil, fmt.Errorf("relay refused the upgrade: %s", firstLine(resp))
	}

	sum := sha1.Sum([]byte(key + relayWSGUID))
	if want := base64.StdEncoding.EncodeToString(sum[:]); !strings.Contains(resp, want) {
		_ = conn.Close()
		return nil, errors.New("relay handshake: bad Sec-WebSocket-Accept")
	}

	return &relayClient{conn: conn, rw: rw, closed: make(chan struct{})}, nil
}

func readHTTPResponse(r *bufio.Reader) (string, error) {
	var sb strings.Builder
	for {
		line, err := r.ReadString('\n')
		if err != nil {
			return sb.String(), err
		}
		sb.WriteString(line)
		if line == "\r\n" || line == "\n" {
			return sb.String(), nil
		}
		if sb.Len() > 16*1024 {
			return sb.String(), errors.New("response header too large")
		}
	}
}

func firstLine(s string) string {
	if i := strings.IndexByte(s, '\n'); i >= 0 {
		return strings.TrimSpace(s[:i])
	}
	return strings.TrimSpace(s)
}

/* ------------------------------------------------------------------ */
/* frames                                                              */
/* ------------------------------------------------------------------ */

func (c *relayClient) writeFrame(opcode byte, payload []byte) error {
	c.wmu.Lock()
	defer c.wmu.Unlock()

	var hdr [14]byte
	hdr[0] = 0x80 | opcode
	n := 2
	l := len(payload)

	switch {
	case l < 126:
		hdr[1] = 0x80 | byte(l)
	case l <= 0xFFFF:
		hdr[1] = 0x80 | 126
		binary.BigEndian.PutUint16(hdr[2:], uint16(l))
		n = 4
	default:
		hdr[1] = 0x80 | 127
		binary.BigEndian.PutUint64(hdr[2:], uint64(l))
		n = 10
	}

	// Client-to-server frames must be masked (RFC 6455 §5.3).
	var mask [4]byte
	if _, err := rand.Read(mask[:]); err != nil {
		return err
	}
	copy(hdr[n:], mask[:])
	n += 4

	masked := make([]byte, len(payload))
	for i := range payload {
		masked[i] = payload[i] ^ mask[i%4]
	}

	if _, err := c.conn.Write(hdr[:n]); err != nil {
		return err
	}
	_, err := c.conn.Write(masked)
	return err
}

func (c *relayClient) readFrame() (byte, []byte, error) {
	var h [2]byte
	if _, err := io.ReadFull(c.rw, h[:]); err != nil {
		return 0, nil, err
	}
	opcode := h[0] & 0x0F
	masked := h[1]&0x80 != 0
	length := int(h[1] & 0x7F)

	switch length {
	case 126:
		var b [2]byte
		if _, err := io.ReadFull(c.rw, b[:]); err != nil {
			return 0, nil, err
		}
		length = int(binary.BigEndian.Uint16(b[:]))
	case 127:
		var b [8]byte
		if _, err := io.ReadFull(c.rw, b[:]); err != nil {
			return 0, nil, err
		}
		length = int(binary.BigEndian.Uint64(b[:]))
	}
	const maxFrame = 8 << 20
	if length < 0 || length > maxFrame {
		return 0, nil, errors.New("frame too large")
	}

	var mask [4]byte
	if masked {
		if _, err := io.ReadFull(c.rw, mask[:]); err != nil {
			return 0, nil, err
		}
	}
	payload := make([]byte, length)
	if _, err := io.ReadFull(c.rw, payload); err != nil {
		return 0, nil, err
	}
	if masked {
		for i := range payload {
			payload[i] ^= mask[i%4]
		}
	}
	return opcode, payload, nil
}

func (c *relayClient) close() {
	c.once.Do(func() {
		_ = c.writeFrame(0x8, nil)
		_ = c.conn.Close()
		close(c.closed)
	})
}

/* ------------------------------------------------------------------ */
/* relay framing                                                       */
/* ------------------------------------------------------------------ */

const (
	relayJSON   byte = 1
	relayScreen byte = 2
	relayFile   byte = 3
	relayShell  byte = 4
)

func relayPack(typ byte, header, body []byte) []byte {
	out := make([]byte, 5+len(header)+len(body))
	out[0] = typ
	binary.BigEndian.PutUint32(out[1:], uint32(len(header)))
	copy(out[5:], header)
	copy(out[5+len(header):], body)
	return out
}

func relayParse(data []byte) (typ byte, header, body []byte, ok bool) {
	if len(data) < 5 {
		return 0, nil, nil, false
	}
	hl := int(binary.BigEndian.Uint32(data[1:]))
	if hl < 0 || 5+hl > len(data) {
		return 0, nil, nil, false
	}
	return data[0], data[5 : 5+hl], data[5+hl:], true
}

/* ------------------------------------------------------------------ */
/* session                                                             */
/* ------------------------------------------------------------------ */

// readLoop consumes relay frames and hands screen steps to the hub in the same
// shape the UDP path produces, so everything downstream — patch drawing, the
// browser protocol, the stats — is transport-agnostic.
func (c *relayClient) readLoop(sink frameSink, onControl func(map[string]any), onState func(bool)) {
	for {
		op, data, err := c.readFrame()
		if err != nil {
			if onState != nil {
				onState(false)
			}
			return
		}
		switch op {
		case 0x8:
			if onState != nil {
				onState(false)
			}
			return
		case 0x9:
			_ = c.writeFrame(0xA, data)
			continue
		case 0x1, 0x2:
		default:
			continue
		}

		typ, hdr, body, ok := relayParse(data)
		if !ok {
			continue
		}

		switch typ {
		case relayScreen:
			if img, ok := screenFromRelay(hdr, body); ok {
				sink(img)
			}

		case relayJSON:
			var m map[string]any
			if json.Unmarshal(hdr, &m) != nil {
				if json.Unmarshal(body, &m) != nil {
					continue
				}
			}
			if onControl != nil {
				onControl(m)
			}
		}
	}
}

// screenFromRelay turns one relay SCREEN frame into the transport-neutral
// frameImage. Split out from readLoop so the mapping is covered by a test: a
// patch decoded as a full frame paints a thumbnail in the corner of the canvas
// and every subsequent patch lands on the wrong pixels.
//
// Absent "full" means a whole frame — that is what a payload built before the
// patch extension sends, and treating it as such keeps old devices working.
func screenFromRelay(hdr, body []byte) (frameImage, bool) {
	if len(body) == 0 {
		return frameImage{}, false
	}
	var h struct {
		TS   int64 `json:"ts"`
		W    int   `json:"w"`
		H    int   `json:"h"`
		X    int   `json:"x"`
		Y    int   `json:"y"`
		PW   int   `json:"pw"`
		PH   int   `json:"ph"`
		Full *bool `json:"full"`
	}
	if len(hdr) > 0 {
		if err := json.Unmarshal(hdr, &h); err != nil {
			return frameImage{}, false
		}
	}
	full := h.Full == nil || *h.Full
	img := frameImage{
		JPEG: body,
		TS:   uint32(h.TS),
		X:    h.X,
		Y:    h.Y,
		W:    h.PW,
		H:    h.PH,
		Full: full,
	}
	if full {
		img.X, img.Y, img.W, img.H = 0, 0, h.W, h.H
		return img, true
	}
	if img.W <= 0 || img.H <= 0 {
		return frameImage{}, false
	}
	return img, true
}

// sendInput posts an operator action to the relay, which forwards it to the
// device that is currently attached.
func (c *relayClient) sendInput(m map[string]any) error {
	b, err := json.Marshal(m)
	if err != nil {
		return err
	}
	// The relay forwards JSON control frames verbatim; the device reads the
	// same map from its RPC layer.
	return c.writeFrame(0x2, relayPack(relayJSON, nil, b))
}
