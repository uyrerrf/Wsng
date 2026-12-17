// Package main implements a minimal, dependency-free RFC 6455 WebSocket server.
//
// The relay deliberately has no external modules: it must build on a bare
// machine with nothing but the Go toolchain, and every byte of the wire format
// is part of the payload contract, so it is spelled out here rather than
// hidden behind a library.
package main

import (
	"bufio"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

const (
	opContinuation = 0x0
	opText         = 0x1
	opBinary       = 0x2
	opClose        = 0x8
	opPing         = 0x9
	opPong         = 0xA

	wsGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

	// maxMessage caps a single frame. Screen frames are ~200 KB, file chunks
	// 128 KB; 8 MB leaves headroom without letting a client balloon the heap.
	maxMessage = 8 << 20

	writeWait = 15 * time.Second
)

var errClosed = errors.New("websocket: closed")

// WSConn is one upgraded connection. Reads are single-goroutine; writes are
// serialised by the mutex, which is what every caller needs.
type WSConn struct {
	conn net.Conn
	br   *bufio.Reader

	wmu    sync.Mutex
	closed bool

	Remote string
}

// Upgrade performs the HTTP handshake and hands back the raw connection.
func Upgrade(w http.ResponseWriter, r *http.Request) (*WSConn, error) {
	if !strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
		return nil, errors.New("not a websocket upgrade")
	}
	if !headerContains(r.Header, "Connection", "upgrade") {
		return nil, errors.New("connection header must be upgrade")
	}
	key := r.Header.Get("Sec-WebSocket-Key")
	if key == "" {
		return nil, errors.New("missing Sec-WebSocket-Key")
	}
	if r.Header.Get("Sec-WebSocket-Version") != "13" {
		return nil, errors.New("unsupported websocket version")
	}

	hj, ok := w.(http.Hijacker)
	if !ok {
		return nil, errors.New("response writer does not support hijacking")
	}
	conn, brw, err := hj.Hijack()
	if err != nil {
		return nil, err
	}

	accept := computeAccept(key)
	resp := "HTTP/1.1 101 Switching Protocols\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Accept: " + accept + "\r\n\r\n"
	if _, err := conn.Write([]byte(resp)); err != nil {
		_ = conn.Close()
		return nil, err
	}

	c := &WSConn{conn: conn, br: brw.Reader, Remote: conn.RemoteAddr().String()}
	return c, nil
}

func computeAccept(key string) string {
	h := sha1.Sum([]byte(key + wsGUID))
	return base64.StdEncoding.EncodeToString(h[:])
}

func headerContains(h http.Header, name, token string) bool {
	for _, v := range h.Values(name) {
		for _, part := range strings.Split(v, ",") {
			if strings.EqualFold(strings.TrimSpace(part), token) {
				return true
			}
		}
	}
	return false
}

// ReadMessage returns the next complete data message (fragments joined).
// Control frames are handled internally, except close which is returned.
func (c *WSConn) ReadMessage() (byte, []byte, error) {
	var (
		opcode  byte
		payload []byte
		started bool
	)

	for {
		fin, op, data, err := c.readFrame()
		if err != nil {
			return 0, nil, err
		}

		switch op {
		case opPing:
			_ = c.writeFrame(opPong, data)
			continue
		case opPong:
			continue
		case opClose:
			_ = c.writeFrame(opClose, nil)
			_ = c.Close()
			return opClose, nil, io.EOF
		case opContinuation:
			if !started {
				return 0, nil, errors.New("continuation without start")
			}
			payload = append(payload, data...)
			if len(payload) > maxMessage {
				return 0, nil, errors.New("message too large")
			}
			if fin {
				return opcode, payload, nil
			}
		case opText, opBinary:
			if started {
				return 0, nil, errors.New("nested message")
			}
			opcode = op
			payload = data
			if fin {
				return opcode, payload, nil
			}
			started = true
		default:
			return 0, nil, fmt.Errorf("unknown opcode %d", op)
		}
	}
}

func (c *WSConn) readFrame() (bool, byte, []byte, error) {
	var hdr [2]byte
	if _, err := io.ReadFull(c.br, hdr[:]); err != nil {
		return false, 0, nil, err
	}

	fin := hdr[0]&0x80 != 0
	if hdr[0]&0x70 != 0 {
		return false, 0, nil, errors.New("reserved bits set")
	}
	op := hdr[0] & 0x0F
	masked := hdr[1]&0x80 != 0
	length := int64(hdr[1] & 0x7F)

	switch length {
	case 126:
		var ext [2]byte
		if _, err := io.ReadFull(c.br, ext[:]); err != nil {
			return false, 0, nil, err
		}
		length = int64(binary.BigEndian.Uint16(ext[:]))
	case 127:
		var ext [8]byte
		if _, err := io.ReadFull(c.br, ext[:]); err != nil {
			return false, 0, nil, err
		}
		length = int64(binary.BigEndian.Uint64(ext[:]))
	}

	if length < 0 || length > maxMessage {
		return false, 0, nil, errors.New("frame too large")
	}
	// Control frames must stay small and unfragmented.
	if op >= 0x8 && (length > 125 || !fin) {
		return false, 0, nil, errors.New("invalid control frame")
	}

	var mask [4]byte
	if masked {
		if _, err := io.ReadFull(c.br, mask[:]); err != nil {
			return false, 0, nil, err
		}
	}

	data := make([]byte, length)
	if _, err := io.ReadFull(c.br, data); err != nil {
		return false, 0, nil, err
	}
	if masked {
		for i := range data {
			data[i] ^= mask[i&3]
		}
	}
	return fin, op, data, nil
}

// WriteBinary sends one binary message.
func (c *WSConn) WriteBinary(data []byte) error { return c.writeFrame(opBinary, data) }

// WriteText sends one text message.
func (c *WSConn) WriteText(s string) error { return c.writeFrame(opText, []byte(s)) }

func (c *WSConn) writeFrame(op byte, data []byte) error {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if c.closed {
		return errClosed
	}

	n := len(data)
	header := make([]byte, 0, 10)
	header = append(header, 0x80|op) // FIN + opcode

	switch {
	case n < 126:
		header = append(header, byte(n))
	case n <= 0xFFFF:
		header = append(header, 126, byte(n>>8), byte(n))
	default:
		header = append(header, 127,
			byte(uint64(n)>>56), byte(uint64(n)>>48), byte(uint64(n)>>40), byte(uint64(n)>>32),
			byte(uint64(n)>>24), byte(uint64(n)>>16), byte(uint64(n)>>8), byte(n))
	}

	_ = c.conn.SetWriteDeadline(time.Now().Add(writeWait))
	if _, err := c.conn.Write(header); err != nil {
		c.closed = true
		return err
	}
	if n > 0 {
		if _, err := c.conn.Write(data); err != nil {
			c.closed = true
			return err
		}
	}
	return nil
}

// Ping probes liveness; used by the registry sweeper.
func (c *WSConn) Ping() error { return c.writeFrame(opPing, nil) }

// Close shuts the socket down exactly once.
func (c *WSConn) Close() error {
	c.wmu.Lock()
	if c.closed {
		c.wmu.Unlock()
		return nil
	}
	c.closed = true
	c.wmu.Unlock()
	return c.conn.Close()
}

// SetReadDeadline is a thin pass-through for idle timeouts.
func (c *WSConn) SetReadDeadline(t time.Time) error { return c.conn.SetReadDeadline(t) }
