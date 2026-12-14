package server

import (
	"bytes"
	"compress/gzip"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"agy-android/shared/protocol"
)

func historyPayload(turns int) []byte {
	msgs := make([]protocol.Message, 0, turns)
	for i := 1; i <= turns; i++ {
		msgs = append(msgs, protocol.Message{
			ID: fmt.Sprintf("m%d", i), Role: protocol.RoleAssistant, Seq: int64(i),
			Text: strings.Repeat("这是一段重复的助手回复内容，包含 Markdown **加粗** 与 `code` 样式。", 4),
		})
	}
	b, _ := json.Marshal(protocol.HistoryResponse{
		Source: protocol.SourceDesktop, CID: srvCID, Title: "长会话", Messages: msgs, TotalSeq: int64(turns),
	})
	return b
}

// The middleware must actually shrink a 200-turn history by at least 75%
// and round-trip it losslessly; small bodies stay plain.
func TestGzipMiddlewareRatioAndPassthrough(t *testing.T) {
	payload := historyPayload(200)
	h := gzipMiddleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(payload)
	}))
	req := httptest.NewRequest(http.MethodGet, "/api/v1/sessions/x/history", nil)
	req.Header.Set("Accept-Encoding", "gzip")
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Header().Get("Content-Encoding") != "gzip" {
		t.Fatalf("encoding = %q, want gzip", rec.Header().Get("Content-Encoding"))
	}
	zr, err := gzip.NewReader(rec.Body)
	if err != nil {
		t.Fatal(err)
	}
	got, _ := io.ReadAll(zr)
	if !bytes.Equal(got, payload) {
		t.Fatal("gzip round-trip changed the body")
	}
	ratio := 1 - float64(rec.Body.Len())/float64(len(payload))
	if ratio < 0.75 {
		t.Fatalf("gzip saving %.1f%% on %d bytes, want >= 75%%", ratio*100, len(payload))
	}

	// No Accept-Encoding: plain pass-through.
	req2 := httptest.NewRequest(http.MethodGet, "/api/v1/sessions/x/history", nil)
	rec2 := httptest.NewRecorder()
	h.ServeHTTP(rec2, req2)
	if rec2.Header().Get("Content-Encoding") != "" || rec2.Body.Len() != len(payload) {
		t.Fatal("identity request was compressed")
	}

	// Small body stays plain even when gzip is accepted.
	small := gzipMiddleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	req3 := httptest.NewRequest(http.MethodGet, "/api/v1/health", nil)
	req3.Header.Set("Accept-Encoding", "gzip")
	rec3 := httptest.NewRecorder()
	small.ServeHTTP(rec3, req3)
	if rec3.Header().Get("Content-Encoding") != "" {
		t.Fatal("small body was compressed")
	}
}

// BenchmarkHistoryGzipRatio measures compressing a 200-turn history
// response through the middleware (handler write + gzip).
func BenchmarkHistoryGzipRatio(b *testing.B) {
	payload := historyPayload(200)
	h := gzipMiddleware(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(payload)
	}))
	b.ReportMetric(float64(len(payload)), "orig_bytes")
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		req := httptest.NewRequest(http.MethodGet, "/api/v1/sessions/x/history", nil)
		req.Header.Set("Accept-Encoding", "gzip")
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		if i == 0 {
			b.ReportMetric(float64(rec.Body.Len()), "gzip_bytes")
		}
	}
}
