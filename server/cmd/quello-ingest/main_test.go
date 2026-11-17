package main

import (
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

const testToken = "s3cret-token"

func setup(t *testing.T) (*server, *httptest.Server) {
	t.Helper()
	tmp := t.TempDir()
	sum := sha256.Sum256([]byte(testToken))
	reg := map[string]any{"devices": map[string]any{
		"px9-tmo-01": map[string]any{"token_sha256": hex.EncodeToString(sum[:])},
	}}
	b, _ := json.Marshal(reg)
	os.WriteFile(filepath.Join(tmp, "devices.json"), b, 0o600)
	os.MkdirAll(filepath.Join(tmp, "conf"), 0o755)
	os.WriteFile(filepath.Join(tmp, "conf", "default.json"),
		[]byte(`{"config_version":"v1","schedule":{"light_min":15,"heavy_min":120}}`), 0o644)
	os.WriteFile(filepath.Join(tmp, "conf", "px9-tmo-01.json"),
		[]byte(`{"schedule":{"heavy_min":60}}`), 0o644)
	s := &server{
		reg:     &registry{path: filepath.Join(tmp, "devices.json")},
		dataDir: filepath.Join(tmp, "data"),
		confDir: filepath.Join(tmp, "conf"),
		maxBody: 1 << 20,
		now:     func() time.Time { return time.Date(2026, 11, 17, 0, 0, 0, 0, time.UTC) },
	}
	os.MkdirAll(s.dataDir, 0o755)
	return s, httptest.NewServer(s.mux())
}

func gz(lines ...string) []byte {
	var buf bytes.Buffer
	w := gzip.NewWriter(&buf)
	for _, l := range lines {
		w.Write([]byte(l + "\n"))
	}
	w.Close()
	return buf.Bytes()
}

func post(t *testing.T, url, token, batch string, body []byte, hash string) (*http.Response, uploadResp) {
	req, _ := http.NewRequest("POST", url+"/v1/upload", bytes.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("X-Device-Id", "px9-tmo-01")
	req.Header.Set("X-Batch-Id", batch)
	if hash == "" {
		s := sha256.Sum256(body)
		hash = hex.EncodeToString(s[:])
	}
	req.Header.Set("X-Content-SHA256", hash)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var ur uploadResp
	json.NewDecoder(resp.Body).Decode(&ur)
	resp.Body.Close()
	return resp, ur
}

func TestUploadStoredThenDuplicate(t *testing.T) {
	s, ts := setup(t)
	defer ts.Close()
	body := gz(`{"type":"heartbeat"}`, `{"type":"battery","pct":80}`)
	resp, ur := post(t, ts.URL, testToken, "20261117-abc", body, "")
	if resp.StatusCode != 200 || ur.Status != "stored" || ur.Records != 2 {
		t.Fatalf("got %d %+v", resp.StatusCode, ur)
	}
	if _, err := os.Stat(filepath.Join(s.dataDir, "px9-tmo-01", "2026-11-17", "20261117-abc.jsonl.gz")); err != nil {
		t.Fatal(err)
	}
	resp, ur = post(t, ts.URL, testToken, "20261117-abc", body, "")
	if resp.StatusCode != 200 || ur.Status != "duplicate" {
		t.Fatalf("dup: got %d %+v", resp.StatusCode, ur)
	}
}

func TestUploadRejects(t *testing.T) {
	_, ts := setup(t)
	defer ts.Close()
	body := gz(`{"ok":1}`)
	if resp, _ := post(t, ts.URL, "wrong", "b1", body, ""); resp.StatusCode != 401 {
		t.Fatalf("bad token: %d", resp.StatusCode)
	}
	if resp, ur := post(t, ts.URL, testToken, "b2", body, "00"); resp.StatusCode != 400 || ur.Status != "retry" {
		t.Fatalf("bad hash: %d %+v", resp.StatusCode, ur)
	}
	if resp, _ := post(t, ts.URL, testToken, "b3", gz(`{not json`), ""); resp.StatusCode != 400 {
		t.Fatalf("bad json: %d", resp.StatusCode)
	}
	if resp, _ := post(t, ts.URL, testToken, "../evil", body, ""); resp.StatusCode != 400 {
		t.Fatalf("bad batch id: %d", resp.StatusCode)
	}
}

func TestConfigMerge(t *testing.T) {
	_, ts := setup(t)
	defer ts.Close()
	req, _ := http.NewRequest("GET", ts.URL+"/v1/config", nil)
	req.Header.Set("Authorization", "Bearer "+testToken)
	req.Header.Set("X-Device-Id", "px9-tmo-01")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	json.NewDecoder(resp.Body).Decode(&m)
	resp.Body.Close()
	sched := m["schedule"].(map[string]any)
	if sched["heavy_min"].(float64) != 60 || sched["light_min"].(float64) != 15 {
		t.Fatalf("merge wrong: %v", m)
	}
	req.Header.Set("If-None-Match", resp.Header.Get("ETag"))
	resp, _ = http.DefaultClient.Do(req)
	if resp.StatusCode != 304 {
		t.Fatalf("etag: %d", resp.StatusCode)
	}
}
