// qmsak is a thin wrapper around the M-Lab msak client library that emits a
// single machine-readable JSON object on stdout, so the Android app can exec
// it and parse the result. It is cross-compiled for android/arm64 and shipped
// inside the APK as lib/arm64-v8a/libqmsak.so (Android only allows exec of
// binaries from the app's nativeLibraryDir).
//
// Usage:
//
//	qmsak throughput -server 203.0.113.10:8080 -scheme ws -streams 4 -duration 10s
//	qmsak latency    -server 203.0.113.10:8080 -udp-port 1053
//
// Exit status is 0 if a JSON object was printed (even if the test failed; see
// the "error" field) and non-zero only on usage errors.
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"sync"
	"time"

	"github.com/google/uuid"
	"github.com/gorilla/websocket"
	"github.com/m-lab/msak/pkg/client"
	"github.com/m-lab/msak/pkg/latency1/model"
	latencyspec "github.com/m-lab/msak/pkg/latency1/spec"
	tmodel "github.com/m-lab/msak/pkg/throughput1/model"
	"github.com/m-lab/msak/pkg/throughput1/spec"
)

const (
	clientName    = "quello-mm-qmsak"
	clientVersion = "0.1.0"
)

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: qmsak throughput|latency [flags]")
		os.Exit(2)
	}
	switch os.Args[1] {
	case "throughput":
		runThroughput(os.Args[2:])
	case "latency":
		runLatency(os.Args[2:])
	case "version":
		emit(map[string]any{"client": clientName, "version": clientVersion})
	default:
		fmt.Fprintln(os.Stderr, "unknown subcommand", os.Args[1])
		os.Exit(2)
	}
}

func emit(v any) {
	enc := json.NewEncoder(os.Stdout)
	_ = enc.Encode(v)
}

func nowMs() int64 { return time.Now().UnixMilli() }

// ---------------------------------------------------------------- throughput

type sample struct {
	ElapsedMs  int64   `json:"t_ms"`
	GoodputBps float64 `json:"goodput_bps"`
	RTTus      uint32  `json:"rtt_us"`
}

type streamInfo struct {
	StreamID   int                    `json:"stream_id"`
	UUID       string                 `json:"uuid,omitempty"`
	LocalAddr  string                 `json:"local_addr,omitempty"`
	RemoteAddr string                 `json:"remote_addr,omitempty"`
	CC         string                 `json:"cc,omitempty"`
	Last       *tmodel.WireMeasurement `json:"last_measurement,omitempty"`
}

type subtestResult struct {
	Subtest      string        `json:"subtest"`
	StartMs      int64         `json:"start_epoch_ms"`
	EndMs        int64         `json:"end_epoch_ms"`
	GoodputBps   float64       `json:"goodput_bps"`
	ElapsedMs    int64         `json:"elapsed_ms"`
	RTTus        uint32        `json:"rtt_us"`
	MinRTTus     uint32        `json:"min_rtt_us"`
	Streams      int           `json:"streams"`
	AppBytes     int64         `json:"app_bytes"`
	Errors       []string      `json:"errors,omitempty"`
	Timeseries   []sample      `json:"timeseries,omitempty"`
	StreamDetail []*streamInfo `json:"stream_detail,omitempty"`
}

// jsonEmitter implements client.Emitter and accumulates everything we want to
// keep. Timeseries are downsampled to one point per sampleEvery.
type jsonEmitter struct {
	mu          sync.Mutex
	cur         *subtestResult
	lastSample  time.Time
	sampleEvery time.Duration
	streams     map[int]*streamInfo
	bytes       map[int]int64
}

func (e *jsonEmitter) begin(kind string, streams int) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.cur = &subtestResult{Subtest: kind, StartMs: nowMs(), Streams: streams}
	e.streams = map[int]*streamInfo{}
	e.bytes = map[int]int64{}
	e.lastSample = time.Time{}
}

func (e *jsonEmitter) end() *subtestResult {
	e.mu.Lock()
	defer e.mu.Unlock()
	r := e.cur
	r.EndMs = nowMs()
	for id, s := range e.streams {
		_ = id
		r.StreamDetail = append(r.StreamDetail, s)
	}
	for _, b := range e.bytes {
		r.AppBytes += b
	}
	return r
}

func (e *jsonEmitter) OnStart(server string, kind spec.SubtestKind) {}
func (e *jsonEmitter) OnConnect(server string)                     {}
func (e *jsonEmitter) OnDebug(msg string)                          {}
func (e *jsonEmitter) OnStreamComplete(streamID int, server string) {}
func (e *jsonEmitter) OnSummary(map[spec.SubtestKind]client.Result) {}

func (e *jsonEmitter) OnMeasurement(id int, m tmodel.WireMeasurement) {
	e.mu.Lock()
	defer e.mu.Unlock()
	s, ok := e.streams[id]
	if !ok {
		s = &streamInfo{StreamID: id}
		e.streams[id] = s
	}
	if m.UUID != "" {
		s.UUID = m.UUID
	}
	if m.LocalAddr != "" {
		s.LocalAddr = m.LocalAddr
	}
	if m.RemoteAddr != "" {
		s.RemoteAddr = m.RemoteAddr
	}
	if m.CC != "" {
		s.CC = m.CC
	}
	mm := m
	s.Last = &mm
	if m.Application.BytesReceived > e.bytes[id] {
		e.bytes[id] = m.Application.BytesReceived
	}
}

func (e *jsonEmitter) OnResult(r client.Result) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.cur.GoodputBps = r.Goodput
	e.cur.ElapsedMs = r.Elapsed.Milliseconds()
	e.cur.RTTus = r.RTT
	e.cur.MinRTTus = r.MinRTT
	if time.Since(e.lastSample) >= e.sampleEvery {
		e.lastSample = time.Now()
		e.cur.Timeseries = append(e.cur.Timeseries, sample{r.Elapsed.Milliseconds(), r.Goodput, r.RTT})
	}
}

func (e *jsonEmitter) OnError(err error) {
	if websocket.IsCloseError(err, websocket.CloseNormalClosure) {
		return
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.cur != nil && len(e.cur.Errors) < 10 {
		e.cur.Errors = append(e.cur.Errors, err.Error())
	}
}

func runThroughput(args []string) {
	fs := flag.NewFlagSet("throughput", flag.ExitOnError)
	server := fs.String("server", "", "host:port of msak-server (required)")
	scheme := fs.String("scheme", "ws", "ws or wss")
	streams := fs.Int("streams", 1, "number of streams (1-4)")
	duration := fs.Duration("duration", 5*time.Second, "test length")
	delay := fs.Duration("delay", 0, "delay between stream starts")
	cc := fs.String("cc", "bbr", "congestion control requested from server")
	byteLimit := fs.Int("bytes", 0, "byte limit per subtest (0 = none)")
	download := fs.Bool("download", true, "run download")
	upload := fs.Bool("upload", true, "run upload")
	noVerify := fs.Bool("no-verify", true, "skip TLS verification (self-signed server)")
	mid := fs.String("mid", uuid.NewString(), "measurement id")
	sampleEvery := fs.Duration("sample-every", 250*time.Millisecond, "timeseries resolution")
	_ = fs.Parse(args)

	if *server == "" || *streams < 1 || *streams > 4 {
		fmt.Fprintln(os.Stderr, "need -server and 1<=streams<=4")
		os.Exit(2)
	}

	em := &jsonEmitter{sampleEvery: *sampleEvery}
	cfg := client.Config{
		Server:            *server,
		Scheme:            *scheme,
		NumStreams:        *streams,
		CongestionControl: *cc,
		Delay:             *delay,
		Length:            *duration,
		MeasurementID:     *mid,
		Emitter:           em,
		NoVerify:          *noVerify,
		ByteLimit:         *byteLimit,
	}
	out := map[string]any{
		"tool":           clientName,
		"tool_version":   clientVersion,
		"protocol":       "throughput1",
		"mid":            *mid,
		"server":         *server,
		"scheme":         *scheme,
		"streams":        *streams,
		"duration_ms":    duration.Milliseconds(),
		"cc":             *cc,
		"start_epoch_ms": nowMs(),
	}
	var results []*subtestResult
	// Hard ceiling so a wedged connection can never hang the app's runner.
	ctx, cancel := context.WithTimeout(context.Background(), 2*(*duration)+30*time.Second)
	defer cancel()

	cl := client.New(clientName, clientVersion, cfg)
	if *download {
		em.begin("download", *streams)
		cl.Download(ctx)
		results = append(results, em.end())
	}
	if *upload {
		em.begin("upload", *streams)
		cl.Upload(ctx)
		results = append(results, em.end())
	}
	out["end_epoch_ms"] = nowMs()
	out["subtests"] = results
	emit(out)
}

// ---------------------------------------------------------------- latency

func runLatency(args []string) {
	fs := flag.NewFlagSet("latency", flag.ExitOnError)
	server := fs.String("server", "", "host:port of msak-server HTTP endpoint (required)")
	scheme := fs.String("scheme", "http", "http or https")
	udpPort := fs.Int("udp-port", 1053, "msak-server latency UDP port")
	mid := fs.String("mid", uuid.NewString(), "measurement id")
	limit := fs.Duration("duration", 6*time.Second, "UDP session time limit")
	_ = fs.Parse(args)
	if *server == "" {
		fmt.Fprintln(os.Stderr, "need -server")
		os.Exit(2)
	}
	out := map[string]any{
		"tool":           clientName,
		"tool_version":   clientVersion,
		"protocol":       "latency1",
		"mid":            *mid,
		"server":         *server,
		"start_epoch_ms": nowMs(),
	}
	defer func() {
		out["end_epoch_ms"] = nowMs()
		emit(out)
	}()

	httpc := &http.Client{Timeout: 10 * time.Second}
	host, _, err := net.SplitHostPort(*server)
	if err != nil {
		out["error"] = "bad server: " + err.Error()
		return
	}
	q := "mid=" + url.QueryEscape(*mid)
	authURL := (&url.URL{Scheme: *scheme, Host: *server, Path: latencyspec.AuthorizeV1, RawQuery: q}).String()
	resultURL := (&url.URL{Scheme: *scheme, Host: *server, Path: latencyspec.ResultV1, RawQuery: q}).String()

	resp, err := httpc.Get(authURL)
	if err != nil {
		out["error"] = "authorize: " + err.Error()
		return
	}
	kickoff, err := io.ReadAll(resp.Body)
	resp.Body.Close()
	if err != nil || resp.StatusCode != 200 {
		out["error"] = fmt.Sprintf("authorize status %d: %v", resp.StatusCode, err)
		return
	}

	raddr, err := net.ResolveUDPAddr("udp", net.JoinHostPort(host, fmt.Sprint(*udpPort)))
	if err != nil {
		out["error"] = "resolve udp: " + err.Error()
		return
	}
	conn, err := net.DialUDP("udp", nil, raddr)
	if err != nil {
		out["error"] = "dial udp: " + err.Error()
		return
	}
	_ = conn.SetDeadline(time.Now().Add(*limit))
	if _, err = conn.Write(kickoff); err != nil {
		conn.Close()
		out["error"] = "kickoff: " + err.Error()
		return
	}
	buf := make([]byte, 512)
	echoed := 0
	for {
		n, err := conn.Read(buf)
		if err != nil {
			break // deadline reached: normal end of session
		}
		if _, err = conn.Write(buf[:n]); err != nil {
			break
		}
		echoed++
	}
	conn.Close()
	out["packets_echoed"] = echoed

	resp, err = httpc.Get(resultURL)
	if err != nil {
		out["error"] = "result: " + err.Error()
		return
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	var sum model.Summary
	if err := json.Unmarshal(body, &sum); err != nil {
		out["error"] = "parse result: " + err.Error()
		return
	}
	out["packets_sent"] = sum.PacketsSent
	out["packets_received"] = sum.PacketsReceived
	if sum.PacketsSent > 0 {
		out["loss"] = 1 - float64(sum.PacketsReceived)/float64(sum.PacketsSent)
	}
	if len(sum.RoundTrips) > 0 {
		var mn, mx, total, n int
		mn = -1
		rtts := make([]int, 0, len(sum.RoundTrips))
		for _, rt := range sum.RoundTrips {
			if rt.Lost {
				continue
			}
			if mn < 0 || rt.RTT < mn {
				mn = rt.RTT
			}
			if rt.RTT > mx {
				mx = rt.RTT
			}
			total += rt.RTT
			n++
			rtts = append(rtts, rt.RTT)
		}
		if n > 0 {
			out["rtt_min_us"] = mn
			out["rtt_avg_us"] = total / n
			out["rtt_max_us"] = mx
			out["rtts_us"] = rtts
		}
	}
}
