package main

// Process-level plumbing: auth, environment, stats, shutdown. Kept out of
// main.go so the transport wiring there stays readable.

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

func envOr(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}

func isLoopback(addr string) bool {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return false
	}
	if host == "localhost" {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

/*
requireAuth guards every route with a shared secret.

Two acceptance paths, because a WebSocket upgrade from a browser cannot set an
Authorization header:

	- Authorization: Bearer <token>      (curl, scripts, health probes)
	- ?token=<token>                     (the browser tab, which is opened by URL)

The comparison is constant-time. The token is compared as strings of equal
length only after a length check, so a timing probe learns nothing useful about
a correct prefix.
*/
func requireAuth(token string, next http.Handler) http.Handler {
	want := []byte(token)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got := r.URL.Query().Get("token")
		if got == "" {
			auth := r.Header.Get("Authorization")
			if strings.HasPrefix(auth, "Bearer ") {
				got = strings.TrimSpace(auth[len("Bearer "):])
			}
		}
		if got == "" || subtle.ConstantTimeCompare([]byte(got), want) != 1 {
			w.Header().Set("WWW-Authenticate", `Bearer realm="nexus"`)
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		next.ServeHTTP(w, r)
	})
}

/* ------------------------------------------------------------------ */
/* stats                                                               */
/* ------------------------------------------------------------------ */

// statsBucket is the single source for /stats, /metrics and /healthz. Counters
// are atomic so the render path never takes a lock.
type statsBucket struct {
	started   time.Time
	frames    atomic.Uint64
	keyframes atomic.Uint64
	patches   atomic.Uint64
	bytes     atomic.Uint64
	isLive    atomic.Bool
	mu        sync.Mutex
	lastRTT   int64
}

func (s *statsBucket) onFrame(img frameImage) {
	s.frames.Add(1)
	s.bytes.Add(uint64(len(img.JPEG)))
	if img.Full {
		s.keyframes.Add(1)
	} else {
		s.patches.Add(1)
	}
	s.isLive.Store(true)
}

func (s *statsBucket) setLive(v bool) { s.isLive.Store(v) }

func (s *statsBucket) live() bool { return s.isLive.Load() }

func (s *statsBucket) snapshot(h *hub, sess *session, rc *relayClient) map[string]any {
	out := map[string]any{
		"frames":    s.frames.Load(),
		"keyframes": s.keyframes.Load(),
		"patches":   s.patches.Load(),
		"bytesIn":   s.bytes.Load(),
		"kBIn":      s.bytes.Load() / 1024,
		"clients":   h.count(),
		"live":      s.isLive.Load(),
		"uptimeS":   int(time.Since(s.started).Seconds()),
		"transport": transportName(rc),
	}
	if sess != nil {
		out["kBOut"] = sess.bytesOut.Load() / 1024
		out["bytesOut"] = sess.bytesOut.Load()
		out["dropped"] = sess.dropped.Load()
		out["rttMs"] = sess.rttMs.Load()
		out["peer"] = sess.peerString()
	} else {
		out["kBOut"] = 0
		out["bytesOut"] = 0
		out["dropped"] = 0
		out["rttMs"] = 0
	}
	// Ratio is what tells the operator whether the incremental encoder is
	// actually working: 95% patches on a static screen is the expected shape,
	// 0% means every frame is a keyframe and something reset the diff.
	if f := s.frames.Load(); f > 0 {
		out["patchRatio"] = float64(s.patches.Load()) / float64(f)
	} else {
		out["patchRatio"] = 0.0
	}
	return out
}

/* ------------------------------------------------------------------ */
/* shutdown                                                            */
/* ------------------------------------------------------------------ */

func signalContext() (context.Context, context.CancelFunc) {
	return signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
}

func contextWithTimeout(d time.Duration) (context.Context, context.CancelFunc) {
	return context.WithTimeout(context.Background(), d)
}

// writeJSON is a small convenience used by the handlers that are not on the
// hot path.
func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(v)
}

// writeMetrics emits Prometheus text format by hand. Six counters do not justify
// the client_golang dependency in a binary whose whole point is having none.
func writeMetrics(w http.ResponseWriter, s *statsBucket, h *hub, sess *session, rc *relayClient) {
	snap := s.snapshot(h, sess, rc)
	w.Header().Set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
	fmt.Fprintf(w, "# HELP nexus_frames_total Screen steps received (keyframes + patches)\n")
	fmt.Fprintf(w, "# TYPE nexus_frames_total counter\nnexus_frames_total %v\n", snap["frames"])
	fmt.Fprintf(w, "# TYPE nexus_keyframes_total counter\nnexus_keyframes_total %v\n", snap["keyframes"])
	fmt.Fprintf(w, "# TYPE nexus_patches_total counter\nnexus_patches_total %v\n", snap["patches"])
	fmt.Fprintf(w, "# TYPE nexus_bytes_in_total counter\nnexus_bytes_in_total %v\n", snap["bytesIn"])
	fmt.Fprintf(w, "# TYPE nexus_bytes_out_total counter\nnexus_bytes_out_total %v\n", snap["bytesOut"])
	fmt.Fprintf(w, "# TYPE nexus_rtt_milliseconds gauge\nnexus_rtt_milliseconds %v\n", snap["rttMs"])
	fmt.Fprintf(w, "# TYPE nexus_clients gauge\nnexus_clients %v\n", snap["clients"])
	fmt.Fprintf(w, "# TYPE nexus_live gauge\nnexus_live %v\n", boolTo01(s.live()))
}
