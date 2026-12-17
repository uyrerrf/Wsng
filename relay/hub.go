package main

import (
	"encoding/binary"
	"encoding/json"
	"log"
	"sync"
	"time"
)

// Wire frame types — must stay in sync with com.zaka.nexus.net.Frame.
const (
	frameJSON   byte = 1
	frameScreen byte = 2
	frameFile   byte = 3
	frameShell  byte = 4
)

// packFrame builds [type][headerLen:4 BE][header][body].
func packFrame(typ byte, header, body []byte) []byte {
	out := make([]byte, 5+len(header)+len(body))
	out[0] = typ
	binary.BigEndian.PutUint32(out[1:5], uint32(len(header)))
	copy(out[5:], header)
	copy(out[5+len(header):], body)
	return out
}

func packJSON(v any) ([]byte, error) {
	b, err := json.Marshal(v)
	if err != nil {
		return nil, err
	}
	return packFrame(frameJSON, nil, b), nil
}

// parseFrame splits a wire frame. Header may be empty (JSON body carries it).
func parseFrame(data []byte) (typ byte, header, body []byte, ok bool) {
	if len(data) < 5 {
		return 0, nil, nil, false
	}
	hLen := int(binary.BigEndian.Uint32(data[1:5]))
	if hLen < 0 || 5+hLen > len(data) {
		return 0, nil, nil, false
	}
	return data[0], data[5 : 5+hLen], data[5+hLen:], true
}

// jsonBody returns the JSON payload of a frame regardless of where it lives.
func jsonBody(header, body []byte) []byte {
	if len(header) > 0 {
		return header
	}
	return body
}

// Device is one connected payload.
type Device struct {
	ID        string
	Conn      *WSConn
	Meta      map[string]any
	Connected time.Time
	LastSeen  time.Time
	RTT       int64
	Remote    string

	mu     sync.Mutex
	viewer *Viewer
}

func (d *Device) setViewer(v *Viewer) {
	d.mu.Lock()
	d.viewer = v
	d.mu.Unlock()
}

func (d *Device) currentViewer() *Viewer {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.viewer
}

// Viewer is one operator console attached (or waiting to attach) to a device.
type Viewer struct {
	Conn     *WSConn
	DeviceID string

	mu     sync.Mutex
	device *Device
}

func (v *Viewer) bind(d *Device) {
	v.mu.Lock()
	v.device = d
	v.mu.Unlock()
}

func (v *Viewer) current() *Device {
	v.mu.Lock()
	defer v.mu.Unlock()
	return v.device
}

// Hub owns both registries and all cross-process routing.
type Hub struct {
	mu      sync.RWMutex
	devices map[string]*Device
	viewers map[*Viewer]struct{}

	maxDevices int

	txBytes int64
	rxBytes int64
}

func NewHub(maxDevices int) *Hub {
	if maxDevices <= 0 {
		maxDevices = 128
	}
	return &Hub{
		devices:    make(map[string]*Device),
		viewers:    make(map[*Viewer]struct{}),
		maxDevices: maxDevices,
	}
}

/* ------------------------------------------------------------------ */
/* registry                                                            */
/* ------------------------------------------------------------------ */

// Register adds a device, replacing any stale socket for the same id.
func (h *Hub) Register(d *Device) bool {
	h.mu.Lock()
	defer h.mu.Unlock()

	if old, ok := h.devices[d.ID]; ok {
		// A reconnect while the old socket is half-dead: evict the old one.
		log.Printf("[hub] device %s reconnected, dropping stale socket", d.ID)
		go old.Conn.Close()
		delete(h.devices, d.ID)
	}
	if len(h.devices) >= h.maxDevices {
		return false
	}
	h.devices[d.ID] = d
	return true
}

func (h *Hub) Unregister(d *Device) {
	h.mu.Lock()
	cur, ok := h.devices[d.ID]
	if ok && cur == d {
		delete(h.devices, d.ID)
	}
	h.mu.Unlock()

	if !ok || cur != d {
		return
	}

	if v := d.currentViewer(); v != nil {
		_ = v.Conn.WriteBinary(mustJSON(map[string]any{
			"t": "ev", "ev": "offline", "data": map[string]any{"id": d.ID},
		}))
	}
	h.broadcastDevices()
}

func (h *Hub) Device(id string) (*Device, bool) {
	h.mu.RLock()
	defer h.mu.RUnlock()
	d, ok := h.devices[id]
	return d, ok
}

func (h *Hub) AddViewer(v *Viewer) {
	h.mu.Lock()
	h.viewers[v] = struct{}{}
	h.mu.Unlock()

	// Attach immediately when the device is already online.
	if d, ok := h.Device(v.DeviceID); ok {
		v.bind(d)
		d.setViewer(v)
		_ = v.Conn.WriteBinary(mustJSON(map[string]any{
			"t": "ev", "ev": "attached", "data": map[string]any{"id": d.ID, "meta": d.Meta},
		}))
	} else {
		_ = v.Conn.WriteBinary(mustJSON(map[string]any{
			"t": "ev", "ev": "waiting", "data": map[string]any{"id": v.DeviceID},
		}))
	}
	h.broadcastDevices()
}

func (h *Hub) RemoveViewer(v *Viewer) {
	h.mu.Lock()
	delete(h.viewers, v)
	h.mu.Unlock()

	if d := v.current(); d != nil && d.currentViewer() == v {
		d.setViewer(nil)
	}
}

// AttachPending links every viewer waiting on this device id.
func (h *Hub) AttachPending(d *Device) {
	h.mu.RLock()
	pending := make([]*Viewer, 0, 2)
	for v := range h.viewers {
		if v.DeviceID == d.ID && v.current() == nil {
			pending = append(pending, v)
		}
	}
	h.mu.RUnlock()

	for _, v := range pending {
		// One viewer per device: the newest wins.
		if prev := d.currentViewer(); prev != nil && prev != v {
			_ = prev.Conn.WriteBinary(mustJSON(map[string]any{
				"t": "ev", "ev": "detached", "data": map[string]any{"reason": "replaced"},
			}))
			prev.bind(nil)
		}
		v.bind(d)
		d.setViewer(v)
		_ = v.Conn.WriteBinary(mustJSON(map[string]any{
			"t": "ev", "ev": "attached", "data": map[string]any{"id": d.ID, "meta": d.Meta},
		}))
	}
	h.broadcastDevices()
}

/* ------------------------------------------------------------------ */
/* routing                                                             */
/* ------------------------------------------------------------------ */

// FromDevice fans a device frame out to its viewer.
func (h *Hub) FromDevice(d *Device, raw []byte) {
	d.LastSeen = time.Now()

	v := d.currentViewer()
	if v == nil {
		return
	}
	if err := v.Conn.WriteBinary(raw); err != nil {
		log.Printf("[hub] viewer write failed for %s: %v", d.ID, err)
	}
}

// FromViewer forwards an operator command to the device.
func (h *Hub) FromViewer(v *Viewer, raw []byte) {
	d := v.current()
	if d == nil {
		return
	}
	if err := d.Conn.WriteBinary(raw); err != nil {
		log.Printf("[hub] device write failed for %s: %v", d.ID, err)
	}
}

/* ------------------------------------------------------------------ */
/* snapshots                                                           */
/* ------------------------------------------------------------------ */

// Snapshot is the dashboard row for one device.
type Snapshot struct {
	ID        string         `json:"id"`
	Online    bool           `json:"online"`
	Remote    string         `json:"remote"`
	Connected int64          `json:"connected"`
	LastSeen  int64          `json:"lastSeen"`
	RTT       int64          `json:"rtt"`
	Attached  bool           `json:"attached"`
	Meta      map[string]any `json:"meta"`
}

func (h *Hub) Snapshots() []Snapshot {
	h.mu.RLock()
	defer h.mu.RUnlock()

	out := make([]Snapshot, 0, len(h.devices))
	now := time.Now()
	for _, d := range h.devices {
		out = append(out, Snapshot{
			ID:        d.ID,
			Online:    true,
			Remote:    d.Remote,
			Connected: d.Connected.UnixMilli(),
			LastSeen:  d.LastSeen.UnixMilli(),
			RTT:       d.RTT,
			Attached:  d.currentViewer() != nil,
			Meta:      d.Meta,
		})
	}
	_ = now
	return out
}

func (h *Hub) broadcastDevices() {
	msg := mustJSON(map[string]any{"t": "ev", "ev": "devices", "data": h.Snapshots()})

	h.mu.RLock()
	conns := make([]*WSConn, 0, len(h.devices)+len(h.viewers))
	for _, d := range h.devices {
		conns = append(conns, d.Conn)
	}
	for v := range h.viewers {
		conns = append(conns, v.Conn)
	}
	h.mu.RUnlock()

	for _, c := range conns {
		_ = c.WriteBinary(msg)
	}
}

func mustJSON(v any) []byte {
	b, err := packJSON(v)
	if err != nil {
		return []byte{frameJSON, 0, 0, 0, 0, '{', '}'}
	}
	return b
}
