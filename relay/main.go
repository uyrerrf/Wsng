// Command relay is the Nexus C2 relay: device ingress, operator consoles and
// the pair-wise frame router between them.
//
// Wire contract (shared with the payload, com.zaka.nexus.net.Frame):
//
//	[type:1][headerLen:uint32 BE][header UTF-8][body]
//	type 1 = JSON control, 2 = screen, 3 = file, 4 = shell
//
// Control messages are JSON in the body (header empty):
//
//	device -> relay : {"t":"hello","id":..,"token":..,"meta":{..}}
//	                  {"t":"ping","ts":..}  {"t":"meta",..}  {"t":"res"|"ev",..}
//	relay  -> device: {"t":"ready"}  {"t":"pong","ts":..}  {"t":"cmd","id":..,"cmd":..,"args":{..}}
//
// Everything else is forwarded verbatim, so the relay never has to understand
// a screen frame, a file chunk or a shell chunk.
package main

import (
	"crypto/subtle"
	"encoding/json"
	"flag"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

type Config struct {
	Listen       string `json:"listen"`
	TLSCert      string `json:"tls_cert"`
	TLSKey       string `json:"tls_key"`
	DeviceToken  string `json:"device_token"`
	OperatorPass string `json:"operator_password"`
	MaxDevices   int    `json:"max_devices"`
	WebRoot      string `json:"web_root"`
	ReadTimeout  int    `json:"read_timeout_sec"`
}

func defaults() Config {
	return Config{
		Listen:       ":8443",
		DeviceToken:  "CHANGE_ME_DEVICE_TOKEN",
		OperatorPass: "CHANGE_ME_OPERATOR",
		MaxDevices:   128,
		WebRoot:      "web",
		ReadTimeout:  0,
	}
}

// loadConfig resolves configuration in three layers, later wins:
// compiled defaults -> JSON file -> explicit flags -> environment variables.
func loadConfig() Config {
	fs := flag.NewFlagSet("relay", flag.ExitOnError)

	cfgPath := fs.String("config", env("NEXUS_CONFIG", ""), "path to config.json")
	listen := fs.String("listen", "", "listen address, e.g. :8443")
	tlsCert := fs.String("tls-cert", "", "TLS certificate (PEM); empty = plain HTTP")
	tlsKey := fs.String("tls-key", "", "TLS private key (PEM)")
	deviceToken := fs.String("device-token", "", "pre-shared device token")
	operatorPass := fs.String("operator-password", "", "operator console password")
	maxDevices := fs.Int("max-devices", 0, "maximum concurrent devices")
	webRoot := fs.String("web", "", "console static root")
	_ = fs.Parse(os.Args[1:])

	cfg := defaults()

	if *cfgPath != "" {
		if b, err := os.ReadFile(*cfgPath); err == nil {
			if err := json.Unmarshal(b, &cfg); err != nil {
				log.Fatalf("config %s: %v", *cfgPath, err)
			}
		} else if !os.IsNotExist(err) {
			log.Fatalf("config %s: %v", *cfgPath, err)
		}
	}

	// Only flags that were actually passed override the file.
	fs.Visit(func(f *flag.Flag) {
		switch f.Name {
		case "listen":
			cfg.Listen = *listen
		case "tls-cert":
			cfg.TLSCert = *tlsCert
		case "tls-key":
			cfg.TLSKey = *tlsKey
		case "device-token":
			cfg.DeviceToken = *deviceToken
		case "operator-password":
			cfg.OperatorPass = *operatorPass
		case "max-devices":
			cfg.MaxDevices = *maxDevices
		case "web":
			cfg.WebRoot = *webRoot
		}
	})

	// Environment overrides everything, so containers can be configured
	// without mounting a file.
	if v, ok := os.LookupEnv("NEXUS_LISTEN"); ok && v != "" {
		cfg.Listen = v
	}
	if v, ok := os.LookupEnv("NEXUS_TLS_CERT"); ok && v != "" {
		cfg.TLSCert = v
	}
	if v, ok := os.LookupEnv("NEXUS_TLS_KEY"); ok && v != "" {
		cfg.TLSKey = v
	}
	if v, ok := os.LookupEnv("NEXUS_DEVICE_TOKEN"); ok && v != "" {
		cfg.DeviceToken = v
	}
	if v, ok := os.LookupEnv("NEXUS_OPERATOR_PASSWORD"); ok && v != "" {
		cfg.OperatorPass = v
	}

	return cfg
}

func env(key, def string) string {
	if v, ok := os.LookupEnv(key); ok && v != "" {
		return v
	}
	return def
}

/* ------------------------------------------------------------------ */

type Server struct {
	cfg Config
	hub *Hub
}

func main() {
	cfg := loadConfig()

	log.SetFlags(log.Ltime)
	log.Printf("nexus relay starting — listen=%s devices<=%d tls=%v",
		cfg.Listen, cfg.MaxDevices, cfg.TLSCert != "")

	if cfg.DeviceToken == "CHANGE_ME_DEVICE_TOKEN" {
		log.Printf("WARNING: device token is still the default; set NEXUS_DEVICE_TOKEN or config.json")
	}
	if cfg.OperatorPass == "CHANGE_ME_OPERATOR" {
		log.Printf("WARNING: operator password is still the default")
	}

	s := &Server{cfg: cfg, hub: NewHub(cfg.MaxDevices)}

	mux := http.NewServeMux()
	mux.HandleFunc("/ws/device", s.deviceWS)
	mux.HandleFunc("/ws/viewer", s.viewerWS)
	mux.HandleFunc("/api/devices", s.apiDevices)
	mux.HandleFunc("/api/health", s.apiHealth)

	webRoot := cfg.WebRoot
	if abs, err := filepath.Abs(webRoot); err == nil {
		webRoot = abs
	}
	mux.Handle("/", http.FileServer(http.Dir(webRoot)))

	srv := &http.Server{
		Addr:              cfg.Listen,
		Handler:           logging(mux),
		ReadHeaderTimeout: 15 * time.Second,
	}

	// Graceful shutdown so connected devices get a clean close frame.
	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGINT, syscall.SIGTERM)
	go func() {
		<-stop
		log.Println("shutting down")
		os.Exit(0)
	}()

	// Keep the device registry honest: drop sockets that stopped reading.
	go s.sweeper()

	var err error
	if cfg.TLSCert != "" && cfg.TLSKey != "" {
		err = srv.ListenAndServeTLS(cfg.TLSCert, cfg.TLSKey)
	} else {
		log.Printf("WARNING: TLS disabled — payload must set DEFAULT_TLS=false for local lab use")
		err = srv.ListenAndServe()
	}
	if err != nil && err != http.ErrServerClosed {
		log.Fatalf("listen: %v", err)
	}
}

/* ------------------------------------------------------------------ */
/* middleware                                                          */
/* ------------------------------------------------------------------ */

type statusWriter struct {
	http.ResponseWriter
	code int
}

func (w *statusWriter) WriteHeader(code int) {
	w.code = code
	w.ResponseWriter.WriteHeader(code)
}

func logging(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// WebSocket upgrades must not be wrapped in a way that hides Hijacker.
		if strings.HasPrefix(r.URL.Path, "/ws/") {
			next.ServeHTTP(w, r)
			return
		}
		sw := &statusWriter{ResponseWriter: w, code: 200}
		start := time.Now()
		next.ServeHTTP(sw, r)
		if !strings.HasPrefix(r.URL.Path, "/api/") {
			return
		}
		log.Printf("%s %s -> %d (%s)", r.Method, r.URL.Path, sw.code, time.Since(start).Round(time.Millisecond))
	})
}

func secureEqual(a, b string) bool {
	if len(a) != len(b) {
		// Constant-time compare still runs, but lengths differ.
		subtle.ConstantTimeCompare([]byte(a), []byte(a))
		return false
	}
	return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1
}

func operatorToken(r *http.Request) string {
	if t := r.Header.Get("X-Operator-Token"); t != "" {
		return t
	}
	if t := r.URL.Query().Get("token"); t != "" {
		return t
	}
	if c, err := r.Cookie("operator"); err == nil {
		return c.Value
	}
	return ""
}

/* ------------------------------------------------------------------ */
/* device endpoint                                                     */
/* ------------------------------------------------------------------ */

func (s *Server) deviceWS(w http.ResponseWriter, r *http.Request) {
	id := r.URL.Query().Get("id")
	if id == "" {
		id = r.Header.Get("X-Nexus-Id")
	}
	if id == "" {
		http.Error(w, "id required", http.StatusBadRequest)
		return
	}

	// Header auth first (the payload always sends it), query as a fallback.
	auth := r.Header.Get("X-Nexus-Token")
	if auth == "" {
		auth = r.URL.Query().Get("token")
	}
	if !secureEqual(auth, s.cfg.DeviceToken) {
		log.Printf("[device] rejected %s: bad token", id)
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}

	conn, err := Upgrade(w, r)
	if err != nil {
		log.Printf("[device] upgrade %s: %v", id, err)
		return
	}
	defer conn.Close()

	// The first message must be the hello, and it carries the identity we
	// trust — the id in the query string is only a routing hint.
	_, first, err := conn.ReadMessage()
	if err != nil {
		return
	}
	typ, hdr, body, ok := parseFrame(first)
	if !ok || typ != frameJSON {
		_ = conn.WriteBinary(mustJSON(map[string]any{"t": "bye", "reason": "hello expected"}))
		return
	}
	var hello struct {
		T     string         `json:"t"`
		ID    string         `json:"id"`
		Token string         `json:"token"`
		Meta  map[string]any `json:"meta"`
	}
	if err := json.Unmarshal(jsonBody(hdr, body), &hello); err != nil || hello.T != "hello" {
		_ = conn.WriteBinary(mustJSON(map[string]any{"t": "bye", "reason": "malformed hello"}))
		return
	}
	if !secureEqual(hello.Token, s.cfg.DeviceToken) {
		_ = conn.WriteBinary(mustJSON(map[string]any{"t": "bye", "reason": "bad device token"}))
		log.Printf("[device] %s hello rejected: bad token", hello.ID)
		return
	}
	if hello.ID == "" {
		_ = conn.WriteBinary(mustJSON(map[string]any{"t": "bye", "reason": "empty device id"}))
		return
	}

	now := time.Now()
	dev := &Device{
		ID:        hello.ID,
		Conn:      conn,
		Meta:      hello.Meta,
		Connected: now,
		LastSeen:  now,
		Remote:    conn.Remote,
	}
	if !s.hub.Register(dev) {
		_ = conn.WriteBinary(mustJSON(map[string]any{"t": "bye", "reason": "relay at capacity"}))
		log.Printf("[device] %s refused: capacity %d", dev.ID, s.cfg.MaxDevices)
		return
	}
	defer s.hub.Unregister(dev)

	// Ready unlocks the payload's send gate; nothing else may precede it.
	if err := conn.WriteBinary(mustJSON(map[string]any{"t": "ready"})); err != nil {
		return
	}
	log.Printf("[device] %s online from %s", dev.ID, dev.Remote)
	s.hub.AttachPending(dev)
	s.hub.broadcastDevices()

	for {
		op, data, err := conn.ReadMessage()
		if err != nil {
			log.Printf("[device] %s read: %v", dev.ID, err)
			return
		}
		if op != opBinary && op != opText {
			continue
		}

		ft, fh, fb, ok := parseFrame(data)
		if !ok {
			continue
		}

		if ft == frameJSON {
			var m map[string]any
			if err := json.Unmarshal(jsonBody(fh, fb), &m); err == nil {
				switch m["t"] {
				case "ping":
					ts := int64(0)
					switch v := m["ts"].(type) {
					case float64:
						ts = int64(v)
					case json.Number:
						ts, _ = v.Int64()
					case string:
						ts, _ = strconv.ParseInt(v, 10, 64)
					}
					if ts > 0 {
						dev.RTT = time.Now().UnixMilli() - ts
					}
					_ = conn.WriteBinary(mustJSON(map[string]any{"t": "pong", "ts": ts}))
					continue
				case "meta":
					if meta, ok := m["meta"].(map[string]any); ok {
						dev.Meta = meta
						s.hub.broadcastDevices()
					}
					dev.LastSeen = time.Now()
					continue
				}
			}
		}

		dev.LastSeen = time.Now()
		s.hub.FromDevice(dev, data)
	}
}

/* ------------------------------------------------------------------ */
/* operator endpoint                                                   */
/* ------------------------------------------------------------------ */

func (s *Server) viewerWS(w http.ResponseWriter, r *http.Request) {
	if !secureEqual(operatorToken(r), s.cfg.OperatorPass) {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	target := r.URL.Query().Get("id")

	conn, err := Upgrade(w, r)
	if err != nil {
		log.Printf("[viewer] upgrade: %v", err)
		return
	}
	defer conn.Close()

	v := &Viewer{Conn: conn, DeviceID: target}
	s.hub.AddViewer(v)
	defer s.hub.RemoveViewer(v)

	log.Printf("[viewer] %s attached to %q", conn.Remote, target)

	for {
		op, data, err := conn.ReadMessage()
		if err != nil {
			return
		}
		if op != opBinary && op != opText {
			continue
		}
		// Console-side control frames (attach/refresh) are handled here; all
		// others are commands for the device.
		if ft, fh, fb, ok := parseFrame(data); ok && ft == frameJSON {
			var m map[string]any
			if err := json.Unmarshal(jsonBody(fh, fb), &m); err == nil {
				switch m["t"] {
				case "attach":
					if id, ok := m["id"].(string); ok && id != "" {
						v.DeviceID = id
						if d, exists := s.hub.Device(id); exists {
							v.bind(d)
							d.setViewer(v)
							_ = conn.WriteBinary(mustJSON(map[string]any{
								"t": "ev", "ev": "attached",
								"data": map[string]any{"id": d.ID, "meta": d.Meta},
							}))
						}
					}
					continue
				case "devices":
					_ = conn.WriteBinary(mustJSON(map[string]any{
						"t": "ev", "ev": "devices", "data": s.hub.Snapshots(),
					}))
					continue
				}
			}
		}
		s.hub.FromViewer(v, data)
	}
}

/* ------------------------------------------------------------------ */
/* REST                                                                */
/* ------------------------------------------------------------------ */

func (s *Server) apiDevices(w http.ResponseWriter, r *http.Request) {
	if !secureEqual(operatorToken(r), s.cfg.OperatorPass) {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	writeJSON(w, map[string]any{
		"devices": s.hub.Snapshots(),
		"count":   len(s.hub.Snapshots()),
		"max":     s.cfg.MaxDevices,
		"time":    time.Now().UnixMilli(),
	})
}

func (s *Server) apiHealth(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, map[string]any{
		"ok":      true,
		"devices": len(s.hub.Snapshots()),
		"uptime":  time.Since(startedAt).String(),
		"version": version,
	})
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	if err := json.NewEncoder(w).Encode(v); err != nil {
		log.Printf("[api] encode: %v", err)
	}
}

/* ------------------------------------------------------------------ */

var startedAt = time.Now()

const version = "1.0.0"

// sweeper closes sockets that have gone quiet without a close handshake.
func (s *Server) sweeper() {
	tick := time.NewTicker(30 * time.Second)
	defer tick.Stop()
	for range tick.C {
		cutoff := time.Now().Add(-5 * time.Minute)
		s.hub.mu.RLock()
		stale := make([]*Device, 0, 4)
		for _, d := range s.hub.devices {
			if d.LastSeen.Before(cutoff) {
				stale = append(stale, d)
			}
		}
		s.hub.mu.RUnlock()

		for _, d := range stale {
			log.Printf("[sweeper] %s idle too long, closing", d.ID)
			_ = d.Conn.Close()
		}
	}
}
