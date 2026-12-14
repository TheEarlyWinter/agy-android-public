package server

import (
	"compress/gzip"
	"io"
	"net/http"
	"strings"
	"sync"
)

// gzipThreshold is the smallest body worth compressing: below it the CPU
// and the extra header cost more than the phone saves on the wire.
const gzipThreshold = 1024

var gzipPool = sync.Pool{
	New: func() any {
		w, _ := gzip.NewWriterLevel(io.Discard, gzip.DefaultCompression)
		return w
	},
}

// gzipMiddleware compresses JSON/text responses of at least 1 KiB when the
// caller accepts gzip. Images, range requests and the WebSocket upgrade
// pass through untouched; small bodies are buffered and sent plain, so
// nothing is compressed merely for the line count.
func gzipMiddleware(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !acceptsGzip(r) || r.URL.Path == "/api/v1/ws" || r.Header.Get("Upgrade") != "" || r.Header.Get("Range") != "" {
			next.ServeHTTP(w, r)
			return
		}
		gw := &gzipResponseWriter{ResponseWriter: w, req: r, status: http.StatusOK}
		next.ServeHTTP(gw, r)
		gw.finish()
	})
}

func acceptsGzip(r *http.Request) bool {
	for _, part := range strings.Split(r.Header.Get("Accept-Encoding"), ",") {
		part = strings.TrimSpace(part)
		if part == "gzip" || strings.HasPrefix(part, "gzip;") {
			return true
		}
	}
	return false
}

func compressibleType(ct string) bool {
	if i := strings.IndexByte(ct, ';'); i >= 0 {
		ct = strings.TrimSpace(ct[:i])
	}
	return ct == "application/json" || strings.HasPrefix(ct, "text/")
}

type gzipResponseWriter struct {
	http.ResponseWriter
	req         *http.Request
	gz          *gzip.Writer
	buf         []byte
	status      int
	wroteHeader bool
	decided     bool
	gzOn        bool
}

func (w *gzipResponseWriter) WriteHeader(status int) {
	if w.decided || w.wroteHeader {
		return
	}
	w.wroteHeader = true
	w.status = status
}

func (w *gzipResponseWriter) Write(p []byte) (int, error) {
	if !w.decided {
		w.buf = append(w.buf, p...)
		if len(w.buf) >= gzipThreshold && w.canCompress() {
			w.startGzip()
		}
		return len(p), nil
	}
	if w.gzOn {
		return w.gz.Write(p)
	}
	return w.ResponseWriter.Write(p)
}

// Flush implements http.Flusher: a handler flushing mid-body gets a plain
// (uncompressed) stream from here on rather than a half-started gzip.
func (w *gzipResponseWriter) Flush() {
	if !w.decided {
		w.decidePlain()
	}
	if f, ok := w.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func (w *gzipResponseWriter) canCompress() bool {
	if w.req.Method == http.MethodHead {
		return false
	}
	if w.status == http.StatusNoContent || w.status == http.StatusNotModified {
		return false
	}
	return compressibleType(w.Header().Get("Content-Type"))
}

func (w *gzipResponseWriter) startGzip() {
	w.decided = true
	w.Header().Set("Content-Encoding", "gzip")
	w.Header().Add("Vary", "Accept-Encoding")
	w.Header().Del("Content-Length")
	w.ResponseWriter.WriteHeader(w.status)
	w.gz = gzipPool.Get().(*gzip.Writer)
	w.gz.Reset(w.ResponseWriter)
	w.gzOn = true
	_, _ = w.gz.Write(w.buf)
	w.buf = nil
}

func (w *gzipResponseWriter) decidePlain() {
	if w.decided {
		return
	}
	w.decided = true
	w.ResponseWriter.WriteHeader(w.status)
	if len(w.buf) > 0 {
		_, _ = w.ResponseWriter.Write(w.buf)
		w.buf = nil
	}
}

func (w *gzipResponseWriter) finish() {
	if !w.decided {
		if w.canCompress() && len(w.buf) >= gzipThreshold {
			w.startGzip()
		} else {
			w.decidePlain()
		}
	}
	if w.gzOn {
		_ = w.gz.Close()
		gzipPool.Put(w.gz)
		w.gz = nil
		w.gzOn = false
	}
}
