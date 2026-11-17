// quello-ingest is the HTTPS endpoint that phones upload measurement batches
// to and fetch their remote configuration from.
//
// It uses a self-signed certificate on a bare IP address (no DNS, no CA). The
// phones pin the certificate's public key (SPKI SHA-256), which is at least as
// strong as CA validation. See server/deploy/scripts/gen-cert.sh.
//
// Endpoints:
//
//	GET  /healthz                 unauthenticated liveness check (watchdog)
//	POST /v1/upload               gzip'd JSONL batch; idempotent on X-Batch-Id
//	GET  /v1/config               merged default + per-device JSON config
//
// Auth: "Authorization: Bearer <token>" + "X-Device-Id: <id>". Only the
// SHA-256 of each token is stored on the server (devices.json).
package main

import (
	"bufio"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"
)

var (
	flagListen   = flag.String("listen", ":8443", "HTTPS listen address")
	flagCert     = flag.String("cert", "/etc/quello/tls/server.crt", "TLS certificate (PEM)")
	flagKey      = flag.String("key", "/etc/quello/tls/server.key", "TLS key (PEM)")
	flagData     = flag.String("data", "/var/lib/quello/data", "directory for uploaded batches")
	flagDevices  = flag.String("devices", "/etc/quello/devices.json", "device registry")
	flagConfDir  = flag.String("config-dir", "/etc/quello/config", "dir with default.json and <device>.json overrides")
	flagMaxBody  = flag.Int64("max-body", 8<<20, "max upload body bytes")
	flagPlainDev = flag.Bool("insecure-plain-http", false, "serve plain HTTP (local testing only)")
)

var idRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)

type device struct {
	TokenSHA256 string `json:"token_sha256"`
	Model       string `json:"model,omitempty"`
	Carrier     string `json:"carrier,omitempty"`
	Disabled    bool   `json:"disabled,omitempty"`
}

type registry struct {
	path  string
	mu    sync.Mutex
	mtime time.Time
	devs  map[string]device
}

func (r *registry) get(id string) (device, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	// Reload when the file changes so adding a phone needs no restart.
	if st, err := os.Stat(r.path); err == nil && !st.ModTime().Equal(r.mtime) {
		var f struct {
			Devices map[string]device `json:"devices"`
		}
		if b, err := os.ReadFile(r.path); err == nil && json.Unmarshal(b, &f) == nil {
			r.devs, r.mtime = f.Devices, st.ModTime()
			log.Printf("loaded %d devices from %s", len(r.devs), r.path)
		} else {
			log.Printf("ERROR reading %s: %v (keeping previous registry)", r.path, err)
		}
	}
	d, ok := r.devs[id]
	return d, ok
}

type server struct {
	reg     *registry
	dataDir string
	confDir string
	maxBody int64
	now     func() time.Time
}

func (s *server) auth(w http.ResponseWriter, r *http.Request) (string, bool) {
	id := r.Header.Get("X-Device-Id")
	tok := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !idRe.MatchString(id) || tok == "" {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return "", false
	}
	d, ok := s.reg.get(id)
	sum := sha256.Sum256([]byte(tok))
	if !ok || d.Disabled || subtle.ConstantTimeCompare([]byte(hex.EncodeToString(sum[:])), []byte(strings.ToLower(d.TokenSHA256))) != 1 {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return "", false
	}
	return id, true
}

func (s *server) touch(id, what string, r *http.Request) {
	dir := filepath.Join(s.dataDir, id)
	_ = os.MkdirAll(dir, 0o750)
	line := fmt.Sprintf("%d %s %s\n", s.now().Unix(), what, r.RemoteAddr)
	_ = os.WriteFile(filepath.Join(dir, ".last_seen"), []byte(line), 0o640)
}

type uploadResp struct {
	Status  string `json:"status"`
	Records int    `json:"records,omitempty"`
	Error   string `json:"error,omitempty"`
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func (s *server) upload(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	id, ok := s.auth(w, r)
	if !ok {
		return
	}
	batch := r.Header.Get("X-Batch-Id")
	if !idRe.MatchString(batch) {
		writeJSON(w, http.StatusBadRequest, uploadResp{Status: "rejected", Error: "bad X-Batch-Id"})
		return
	}
	// Batch IDs embed the creation day (yyyymmdd-...), but we don't trust the
	// phone clock for layout: index by batch ID only, bucket by server day.
	dir := filepath.Join(s.dataDir, id)
	if existing := s.findBatch(dir, batch); existing != "" {
		s.touch(id, "upload-dup", r)
		writeJSON(w, http.StatusOK, uploadResp{Status: "duplicate"})
		return
	}

	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, s.maxBody))
	if err != nil {
		writeJSON(w, http.StatusRequestEntityTooLarge, uploadResp{Status: "rejected", Error: err.Error()})
		return
	}
	sum := sha256.Sum256(body)
	if want := r.Header.Get("X-Content-SHA256"); !strings.EqualFold(want, hex.EncodeToString(sum[:])) {
		// Truncated/corrupted in transit: client should simply retry.
		writeJSON(w, http.StatusBadRequest, uploadResp{Status: "retry", Error: "checksum mismatch"})
		return
	}
	n, err := countJSONL(body)
	if err != nil {
		writeJSON(w, http.StatusBadRequest, uploadResp{Status: "rejected", Error: err.Error()})
		return
	}

	day := filepath.Join(dir, s.now().UTC().Format("2006-01-02"))
	if err := os.MkdirAll(day, 0o750); err != nil {
		writeJSON(w, http.StatusInternalServerError, uploadResp{Status: "retry", Error: "storage"})
		return
	}
	final := filepath.Join(day, batch+".jsonl.gz")
	if err := atomicWrite(final, body); err != nil {
		log.Printf("ERROR write %s: %v", final, err)
		writeJSON(w, http.StatusInternalServerError, uploadResp{Status: "retry", Error: "storage"})
		return
	}
	s.touch(id, "upload", r)
	log.Printf("stored device=%s batch=%s records=%d bytes=%d", id, batch, n, len(body))
	writeJSON(w, http.StatusOK, uploadResp{Status: "stored", Records: n})
}

// findBatch looks for an already-stored batch in any day directory.
func (s *server) findBatch(dir, batch string) string {
	m, _ := filepath.Glob(filepath.Join(dir, "*", batch+".jsonl.gz"))
	if len(m) > 0 {
		return m[0]
	}
	return ""
}

func countJSONL(gz []byte) (int, error) {
	zr, err := gzip.NewReader(bytes.NewReader(gz))
	if err != nil {
		return 0, fmt.Errorf("not gzip: %w", err)
	}
	sc := bufio.NewScanner(zr)
	sc.Buffer(make([]byte, 1<<20), 16<<20)
	n := 0
	for sc.Scan() {
		line := bytes.TrimSpace(sc.Bytes())
		if len(line) == 0 {
			continue
		}
		if !json.Valid(line) {
			return n, fmt.Errorf("invalid JSON on line %d", n+1)
		}
		n++
	}
	if err := sc.Err(); err != nil {
		return n, fmt.Errorf("gzip stream: %w", err)
	}
	return n, nil
}

func atomicWrite(path string, data []byte) error {
	tmp, err := os.CreateTemp(filepath.Dir(path), ".incoming-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Chmod(tmp.Name(), 0o640); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), path)
}

// mergeJSON deep-merges b into a (objects merged, everything else replaced).
func mergeJSON(a, b map[string]any) map[string]any {
	out := map[string]any{}
	for k, v := range a {
		out[k] = v
	}
	for k, v := range b {
		if bm, ok := v.(map[string]any); ok {
			if am, ok := out[k].(map[string]any); ok {
				out[k] = mergeJSON(am, bm)
				continue
			}
		}
		out[k] = v
	}
	return out
}

func readJSONFile(path string) (map[string]any, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var m map[string]any
	return m, json.Unmarshal(b, &m)
}

func (s *server) config(w http.ResponseWriter, r *http.Request) {
	id, ok := s.auth(w, r)
	if !ok {
		return
	}
	def, err := readJSONFile(filepath.Join(s.confDir, "default.json"))
	if err != nil {
		log.Printf("ERROR default config: %v", err)
		http.Error(w, "config unavailable", http.StatusInternalServerError)
		return
	}
	merged := def
	if over, err := readJSONFile(filepath.Join(s.confDir, id+".json")); err == nil {
		merged = mergeJSON(def, over)
	} else if !errors.Is(err, os.ErrNotExist) {
		log.Printf("ERROR override for %s: %v", id, err)
	}
	b, _ := json.Marshal(merged)
	sum := sha256.Sum256(b)
	etag := `"` + hex.EncodeToString(sum[:8]) + `"`
	s.touch(id, "config", r)
	w.Header().Set("ETag", etag)
	if r.Header.Get("If-None-Match") == etag {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	_, _ = w.Write(b)
}

func (s *server) mux() *http.ServeMux {
	m := http.NewServeMux()
	m.HandleFunc("/healthz", func(w http.ResponseWriter, r *http.Request) {
		if err := checkWritable(s.dataDir); err != nil {
			http.Error(w, "data dir not writable: "+err.Error(), http.StatusServiceUnavailable)
			return
		}
		fmt.Fprintln(w, "ok")
	})
	m.HandleFunc("/v1/upload", s.upload)
	m.HandleFunc("/v1/config", s.config)
	return m
}

func checkWritable(dir string) error {
	f, err := os.CreateTemp(dir, ".healthz-*")
	if err != nil {
		return err
	}
	name := f.Name()
	f.Close()
	return os.Remove(name)
}

func main() {
	flag.Parse()
	log.SetFlags(log.LstdFlags | log.LUTC)
	if err := os.MkdirAll(*flagData, 0o750); err != nil {
		log.Fatal(err)
	}
	s := &server{
		reg:     &registry{path: *flagDevices},
		dataDir: *flagData,
		confDir: *flagConfDir,
		maxBody: *flagMaxBody,
		now:     time.Now,
	}
	srv := &http.Server{
		Addr:              *flagListen,
		Handler:           s.mux(),
		ReadHeaderTimeout: 15 * time.Second,
		// Generous: a cellular uplink at the cell edge can be very slow.
		ReadTimeout:  5 * time.Minute,
		WriteTimeout: 5 * time.Minute,
		IdleTimeout:  2 * time.Minute,
		TLSConfig:    &tls.Config{MinVersion: tls.VersionTLS12},
	}
	log.Printf("quello-ingest listening on %s", *flagListen)
	var err error
	if *flagPlainDev {
		err = srv.ListenAndServe()
	} else {
		err = srv.ListenAndServeTLS(*flagCert, *flagKey)
	}
	log.Fatal(err)
}
