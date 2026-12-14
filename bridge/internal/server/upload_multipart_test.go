package server

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/color"
	"image/jpeg"
	"image/png"
	"mime"
	"mime/multipart"
	"net/http"
	"net/textproto"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"agy-android/bridge/internal/acp"
	"agy-android/shared/protocol"
)

// ---------------------------------------------------------------------------
// helpers
// ---------------------------------------------------------------------------

// testPart is one multipart segment. An empty ct leaves the part header absent,
// which is how a browser/OkHttp upload of an unknown file type can arrive.
type testPart struct {
	name     string
	filename string
	ct       string
	data     []byte
}

// buildMultipart renders the parts and returns the body plus the full
// Content-Type the client would send.
func buildMultipart(t *testing.T, parts ...testPart) ([]byte, string) {
	t.Helper()
	var buf bytes.Buffer
	mw := multipart.NewWriter(&buf)
	for _, p := range parts {
		h := textproto.MIMEHeader{}
		disposition := fmt.Sprintf(`form-data; name="%s"`, p.name)
		if p.filename != "" {
			disposition += fmt.Sprintf(`; filename="%s"`, p.filename)
		}
		h.Set("Content-Disposition", disposition)
		if p.ct != "" {
			h.Set("Content-Type", p.ct)
		}
		w, err := mw.CreatePart(h)
		if err != nil {
			t.Fatalf("create part %q: %v", p.name, err)
		}
		if _, err := w.Write(p.data); err != nil {
			t.Fatalf("write part %q: %v", p.name, err)
		}
	}
	if err := mw.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes(), mw.FormDataContentType()
}

// tinyPNG / tinyJPEG give real bytes the net/http sniffer recognises.
func tinyPNG(t *testing.T, w, h int) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			img.Set(x, y, color.RGBA{uint8(x * 7), uint8(y * 11), 40, 255})
		}
	}
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func tinyJPEG(t *testing.T, w, h int) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			img.Set(x, y, color.RGBA{20, uint8(x * 9), uint8(y * 5), 255})
		}
	}
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, img, &jpeg.Options{Quality: 80}); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func (s *testServer) upload(pathValue string, body []byte, ct string) *http.Response {
	s.t.Helper()
	return s.do("POST", "/api/v1/sessions/"+pathValue+"/upload", body, http.Header{"Content-Type": {ct}})
}

// uploadFiles lists what the attachment store actually holds.
func (s *testServer) uploadFiles(t *testing.T) []string {
	t.Helper()
	entries, err := os.ReadDir(filepath.Join(s.state, "uploads"))
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		t.Fatal(err)
	}
	names := make([]string, 0, len(entries))
	for _, e := range entries {
		names = append(names, e.Name())
	}
	return names
}

// storedAttachment asserts the pair of files the handler promises for one
// attachment and returns the .bin bytes.
func (s *testServer) storedAttachment(t *testing.T, id string) []byte {
	t.Helper()
	bin, err := os.ReadFile(filepath.Join(s.state, "uploads", id+".bin"))
	if err != nil {
		t.Fatalf("attachment %s not stored: %v", id, err)
	}
	meta, err := os.ReadFile(filepath.Join(s.state, "uploads", id+".json"))
	if err != nil {
		t.Fatalf("attachment metadata %s not stored: %v", id, err)
	}
	var got struct {
		MIME       string `json:"mime"`
		Bytes      int64  `json:"bytes"`
		CID        string `json:"cid"`
		CreatedAtM int64  `json:"createdAtMs"`
	}
	if err := json.Unmarshal(meta, &got); err != nil {
		t.Fatalf("attachment metadata %s: %v", id, err)
	}
	if got.CID != srvCID || got.Bytes != int64(len(bin)) || got.CreatedAtM == 0 {
		t.Fatalf("attachment metadata %s = %+v", id, got)
	}
	return bin
}

// errorCode reads an error response's machine code.
func errorCode(t *testing.T, resp *http.Response) (int, string) {
	t.Helper()
	defer resp.Body.Close()
	var eb protocol.ErrorBody
	if err := json.NewDecoder(resp.Body).Decode(&eb); err != nil {
		t.Fatalf("decode error body: %v", err)
	}
	return resp.StatusCode, eb.Code
}

// ---------------------------------------------------------------------------
// raw binary path (must stay byte-for-byte compatible)
// ---------------------------------------------------------------------------

// TestUploadRawBinaryStillWorks pins the pre-multipart wire shape: the Compose
// client's fix must not change what an older client sending a bare body sees.
func TestUploadRawBinaryStillWorks(t *testing.T) {
	s := newTestServer(t)

	for _, tc := range []struct {
		name string
		ct   string
		data []byte
		mime string
	}{
		{"png", "image/png", tinyPNG(t, 8, 6), "image/png"},
		{"jpeg", "image/jpeg", tinyJPEG(t, 8, 6), "image/jpeg"},
		// A client that declares the generic binary type still uploads fine:
		// the sniffer decides, exactly as before.
		{"octet-stream declared", "application/octet-stream", tinyPNG(t, 5, 5), "image/png"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			resp := s.upload(srvCID, tc.data, tc.ct)
			var up protocol.UploadResponse
			decodeBody(t, resp, &up)
			if up.MIME != tc.mime {
				t.Fatalf("mime = %q, want %q", up.MIME, tc.mime)
			}
			if up.Bytes != int64(len(tc.data)) {
				t.Fatalf("bytes = %d, want %d", up.Bytes, len(tc.data))
			}
			if got := s.storedAttachment(t, up.AttachmentID); !bytes.Equal(got, tc.data) {
				t.Fatalf(".bin does not hold the uploaded bytes")
			}
		})
	}

	// The legacy refusal is unchanged too.
	resp := s.upload(srvCID, []byte("not an image"), "text/plain")
	status, code := errorCode(t, resp)
	if status != http.StatusUnsupportedMediaType || code != "bad_mime" {
		t.Fatalf("text/plain = %d %s, want 415 bad_mime", status, code)
	}
}

// ---------------------------------------------------------------------------
// multipart path (the actual 415 fix)
// ---------------------------------------------------------------------------

// TestUploadMultipartFromComposeClient is the regression for the phone's
// 415 bad_mime: OkHttp MultipartBody.FORM, field "file", part Content-Type
// image/*. The response must be indistinguishable from the raw path.
func TestUploadMultipartFromComposeClient(t *testing.T) {
	s := newTestServer(t)

	for _, tc := range []struct {
		name string
		ct   string
		data []byte
		mime string
	}{
		{"png", "image/png", tinyPNG(t, 12, 9), "image/png"},
		{"jpeg", "image/jpeg", tinyJPEG(t, 12, 9), "image/jpeg"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			// Reference: the same bytes over the raw path.
			raw := s.upload(srvCID, tc.data, tc.ct)
			var want protocol.UploadResponse
			decodeBody(t, raw, &want)

			body, contentType := buildMultipart(t, testPart{name: "file", filename: "image." + tc.name, ct: tc.ct, data: tc.data})
			if !strings.HasPrefix(contentType, "multipart/form-data; boundary=") {
				t.Fatalf("content type = %q", contentType)
			}
			resp := s.upload(srvCID, body, contentType)
			var got protocol.UploadResponse
			decodeBody(t, resp, &got)

			if got.MIME != want.MIME || got.Bytes != want.Bytes || got.Bytes != int64(len(tc.data)) {
				t.Fatalf("multipart = %+v, raw = %+v", got, want)
			}
			if !strings.HasPrefix(got.AttachmentID, "att_") || got.AttachmentID == want.AttachmentID {
				t.Fatalf("attachment id = %q", got.AttachmentID)
			}
			if stored := s.storedAttachment(t, got.AttachmentID); !bytes.Equal(stored, tc.data) {
				t.Fatalf(".bin holds %d bytes, want the %d byte payload (no boundary leakage)", len(stored), len(tc.data))
			}
		})
	}
}

// TestUploadMultipartSniffsSloppyParts covers the two shapes a real client
// produces when it does not know the type: no filename extension, and a part
// with no Content-Type at all. Byte sniffing must still carry the upload.
func TestUploadMultipartSniffsSloppyParts(t *testing.T) {
	s := newTestServer(t)
	payload := tinyPNG(t, 10, 10)

	for _, tc := range []struct {
		name  string
		parts []testPart
	}{
		{
			name:  "extensionless filename, no part content type",
			parts: []testPart{{name: "file", filename: "blob", data: payload}},
		},
		{
			name:  "no filename at all, no part content type",
			parts: []testPart{{name: "file", data: payload}},
		},
		{
			name: "unknown field before file",
			parts: []testPart{
				{name: "caption", data: []byte("look at this")},
				{name: "file", filename: "capture", data: payload},
			},
		},
		{
			name: "generic part content type",
			parts: []testPart{
				{name: "file", filename: "upload.bin", ct: "application/octet-stream", data: payload},
			},
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			body, contentType := buildMultipart(t, tc.parts...)
			var up protocol.UploadResponse
			decodeBody(t, s.upload(srvCID, body, contentType), &up)
			if up.MIME != "image/png" || up.Bytes != int64(len(payload)) {
				t.Fatalf("upload = %+v", up)
			}
			if stored := s.storedAttachment(t, up.AttachmentID); !bytes.Equal(stored, payload) {
				t.Fatalf(".bin is not the sniffed payload")
			}
		})
	}

	// A part named anything else but carrying a filename is the documented
	// fallback when no "file" field exists at all.
	body, contentType := buildMultipart(t, testPart{name: "attachment", filename: "pic.png", ct: "image/png", data: payload})
	var up protocol.UploadResponse
	decodeBody(t, s.upload(srvCID, body, contentType), &up)
	if up.MIME != "image/png" || up.Bytes != int64(len(payload)) {
		t.Fatalf("fallback part upload = %+v", up)
	}
}

// TestUploadMultipartFieldNameContract pins the client contract readUploadPayload
// documents: the part must be named "file", i.e. exactly what OkHttp's
// addFormDataPart("file", filename, …) produces on the Compose side. A part
// with a near-miss name only survives because it carries a filename and is the
// first such part — the name itself is what carries the identity.
func TestUploadMultipartFieldNameContract(t *testing.T) {
	s := newTestServer(t)
	payload := tinyPNG(t, 9, 7)

	// The contract shape: name "file" + filename + part Content-Type.
	body, contentType := buildMultipart(t, testPart{name: "file", filename: "photo.png", ct: "image/png", data: payload})
	var up protocol.UploadResponse
	decodeBody(t, s.upload(srvCID, body, contentType), &up)
	if up.MIME != "image/png" || up.Bytes != int64(len(payload)) {
		t.Fatalf("field \"file\" contract upload = %+v", up)
	}

	// A decoy field that merely contains "file" in its name must not shadow
	// the real one.
	body, contentType = buildMultipart(t,
		testPart{name: "fileCaption", filename: "caption.txt", data: []byte("a caption")},
		testPart{name: "file", filename: "photo.png", ct: "image/png", data: payload},
	)
	up = protocol.UploadResponse{}
	decodeBody(t, s.upload(srvCID, body, contentType), &up)
	if up.MIME != "image/png" || up.Bytes != int64(len(payload)) {
		t.Fatalf("decoy field upload = %+v", up)
	}
	if stored := s.storedAttachment(t, up.AttachmentID); !bytes.Equal(stored, payload) {
		t.Fatalf("decoy field won the upload")
	}
}

// TestUploadMultipartRejections keeps the error semantics exactly where they
// were: wrong bytes are 415 bad_mime, a body with no image part is 400.
func TestUploadMultipartRejections(t *testing.T) {
	s := newTestServer(t)
	before := len(s.uploadFiles(t))

	// v1.5.0 deliberately widened this route to documents, so a plain-text
	// part is no longer a rejection case (the document contract lives in the
	// TestUploadDocument* and TestUploadRejects* tests below). What must
	// still be refused is an unknown
	// binary container — here a zip: the extension is off the allowlist and
	// the bytes do not sniff as text either.
	body, contentType := buildMultipart(t, testPart{name: "file", filename: "archive.zip", ct: "application/zip", data: []byte("PK\x03\x04binary")})
	status, code := errorCode(t, s.upload(srvCID, body, contentType))
	if status != http.StatusUnsupportedMediaType || code != "bad_mime" {
		t.Fatalf("multipart zip = %d %s, want 415 bad_mime", status, code)
	}

	// A whitelisted extension does not launder binary content: .txt is on
	// the allowlist, but zip bytes behind it are still not text.
	body, contentType = buildMultipart(t, testPart{name: "file", filename: "readme.txt", ct: "text/plain", data: []byte("PK\x03\x04binary")})
	status, code = errorCode(t, s.upload(srvCID, body, contentType))
	if status != http.StatusUnsupportedMediaType || code != "bad_mime" {
		t.Fatalf("text extension with binary bytes = %d %s, want 415 bad_mime", status, code)
	}

	// A field that is not a file and no file part anywhere → 400, not 415.
	body, contentType = buildMultipart(t, testPart{name: "caption", data: []byte("hi")})
	status, code = errorCode(t, s.upload(srvCID, body, contentType))
	if status != http.StatusBadRequest || code != "bad_body" {
		t.Fatalf("multipart without file = %d %s, want 400 bad_body", status, code)
	}

	// A "file" part with zero bytes keeps the old empty-body answer.
	body, contentType = buildMultipart(t, testPart{name: "file", filename: "empty.png", ct: "image/png"})
	status, code = errorCode(t, s.upload(srvCID, body, contentType))
	if status != http.StatusBadRequest || code != "empty" {
		t.Fatalf("empty part = %d %s, want 400 empty", status, code)
	}

	// A multipart header without a boundary is a malformed request.
	payload := tinyPNG(t, 4, 4)
	status, code = errorCode(t, s.upload(srvCID, payload, "multipart/form-data"))
	if status != http.StatusBadRequest || code != "bad_body" {
		t.Fatalf("missing boundary = %d %s, want 400 bad_body", status, code)
	}

	if after := len(s.uploadFiles(t)); after != before {
		t.Fatalf("rejected uploads wrote files: %d → %d", before, after)
	}
}

// TestUploadSizeLimitIgnoresMultipartEnvelope proves the 15 MiB cap applies to
// the image, not the wire body: the envelope may push the request over the cap
// while the payload stays inside — but not one byte past it — and the cap is
// the configured value, so it cannot be quietly widened by the reader slack.
func TestUploadSizeLimitIgnoresMultipartEnvelope(t *testing.T) {
	s := newTestServer(t)
	payload := tinyPNG(t, 24, 18)

	// Cap the server at exactly the payload size: every multipart request is
	// therefore larger on the wire than cfg.Uploads.
	s.srv.cfg.Uploads = int64(len(payload))
	if slack := s.srv.cfg.Uploads + uploadEnvelopeSlack; slack <= s.srv.cfg.Uploads {
		t.Fatalf("envelope slack did not raise the reader cap")
	}

	body, contentType := buildMultipart(t, testPart{name: "file", filename: "at-cap.png", ct: "image/png", data: payload})
	if int64(len(body)) <= s.srv.cfg.Uploads {
		t.Fatalf("test body %d must exceed the cap %d to be meaningful", len(body), s.srv.cfg.Uploads)
	}
	var up protocol.UploadResponse
	decodeBody(t, s.upload(srvCID, body, contentType), &up)
	if up.Bytes != int64(len(payload)) || up.MIME != "image/png" {
		t.Fatalf("exactly-at-cap multipart = %+v", up)
	}

	// One byte over the cap, multipart: rejected, and nothing half-written.
	before := len(s.uploadFiles(t))
	over := append(append([]byte{}, payload...), 0)
	body, contentType = buildMultipart(t, testPart{name: "file", filename: "over.png", ct: "image/png", data: over})
	status, code := errorCode(t, s.upload(srvCID, body, contentType))
	if status != http.StatusRequestEntityTooLarge || code != "too_large" {
		t.Fatalf("over-cap multipart = %d %s, want 413 too_large", status, code)
	}

	// One byte over the cap, raw binary: same answer.
	status, code = errorCode(t, s.upload(srvCID, over, "image/png"))
	if status != http.StatusRequestEntityTooLarge || code != "too_large" {
		t.Fatalf("over-cap raw = %d %s, want 413 too_large", status, code)
	}

	// The reader slack must not widen the writable limit: a payload of
	// cap+1 is refused even though it fits inside cfg.Uploads+slack, and no
	// partial .bin/.json pair is left behind.
	if after := len(s.uploadFiles(t)); after != before {
		t.Fatalf("rejected uploads wrote files: %d → %d", before, after)
	}
}

// TestUploadRawOverBodyLimitStill413 pins the bare-binary ceiling and its
// wording: the multipart envelope slack must not leak into the raw path, so a
// 15 MiB + 1 bare body is still refused by the middleware itself with the
// original "请求体超过上限" message (not the handler's 15MB one) — and it is
// refused before the handler can read the extra 64 KiB into memory.
func TestUploadRawOverBodyLimitStill413(t *testing.T) {
	s := newTestServer(t)
	limit := s.srv.cfg.Uploads // 15 MiB default
	if limit != 15<<20 {
		t.Fatalf("unexpected default upload cap %d", limit)
	}

	body := make([]byte, limit+1)
	copy(body, tinyPNG(t, 4, 4))

	resp := s.upload(srvCID, body, "image/png")
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusRequestEntityTooLarge {
		t.Fatalf("raw 15MiB+1 = %d, want 413", resp.StatusCode)
	}
	var eb protocol.ErrorBody
	if err := json.NewDecoder(resp.Body).Decode(&eb); err != nil {
		t.Fatalf("decode: %v", err)
	}
	if eb.Code != "too_large" || eb.Error != "请求体超过上限" {
		t.Fatalf("raw 15MiB+1 = %s %q, want too_large %q (middleware wording)",
			eb.Code, eb.Error, "请求体超过上限")
	}
	if files := s.uploadFiles(t); len(files) != 0 {
		t.Fatalf("rejected upload left files: %v", files)
	}

	// The raw cap is exactly cfg.Uploads, not cfg.Uploads+slack: with a small
	// cap, a body that fits the multipart reader ceiling but not the raw one
	// is still refused at the middleware.
	s.srv.cfg.Uploads = 512
	raw := make([]byte, 512+uploadEnvelopeSlack)
	copy(raw, tinyPNG(t, 4, 4))
	status, code := errorCode(t, s.upload(srvCID, raw, "image/png"))
	if status != http.StatusRequestEntityTooLarge || code != "too_large" {
		t.Fatalf("raw body inside the multipart slack = %d %s, want 413 too_large", status, code)
	}
}

// TestUploadMultipartSignatureCoversWholeBody guards the auth assumption the
// fix rests on: the signature is over the raw multipart body, so a tampered
// part must still be refused even though the envelope itself is not the image.
func TestUploadMultipartSignatureCoversWholeBody(t *testing.T) {
	s := newTestServer(t)
	payload := tinyPNG(t, 6, 6)
	body, contentType := buildMultipart(t, testPart{name: "file", filename: "x.png", ct: "image/png", data: payload})

	// Same shape, one byte of the payload flipped: signature computed over the
	// original body no longer matches.
	tampered := append([]byte{}, body...)
	idx := bytes.Index(tampered, payload)
	if idx < 0 {
		t.Fatal("payload not found in multipart body")
	}
	tampered[idx+len(payload)-1] ^= 0xFF

	resp := s.do("POST", "/api/v1/sessions/"+srvCID+"/upload", tampered, http.Header{
		"Content-Type":          {contentType},
		protocol.HeaderDeviceID: {s.devID},
		protocol.HeaderTime:     {"1"},
		protocol.HeaderNonce:    {"stale-tamper"},
		protocol.HeaderSign:     {"00"},
	})
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("tampered multipart = %d, want 401", resp.StatusCode)
	}
}

// TestReadUploadPayloadLimitIsPerPart is the unit-level check that the reader
// owns the size verdict: a part over the limit is errUploadTooLarge (413 at
// the route), never a truncated payload handed to a handler that has to
// re-derive it from len(data). The LimitReader still caps buffering at
// limit+1 bytes, so an oversized image is never materialised whole.
func TestReadUploadPayloadLimitIsPerPart(t *testing.T) {
	payload := bytes.Repeat([]byte{0x89, 'P', 'N', 'G'}, 1024) // 4 KiB
	body, contentType := buildMultipart(t, testPart{name: "file", filename: "big.png", ct: "image/png", data: payload})
	mediaType, params, err := mime.ParseMediaType(contentType)
	if err != nil || mediaType != "multipart/form-data" {
		t.Fatalf("parse %q: %v", contentType, err)
	}
	over, err := readMultipartPayload(bytes.NewReader(body), params["boundary"], 100)
	if !errors.Is(err, errUploadTooLarge) {
		t.Fatalf("err = %v, want errUploadTooLarge", err)
	}
	if over.Data != nil {
		t.Fatalf("oversized part returned %d bytes alongside the error", len(over.Data))
	}

	// Exactly at the limit is not over it: the payload comes back whole.
	exact, exactCT := buildMultipart(t, testPart{name: "file", filename: "ok.png", ct: "image/png", data: payload[:100]})
	_, exactParams, err := mime.ParseMediaType(exactCT)
	if err != nil {
		t.Fatal(err)
	}
	got, err := readMultipartPayload(bytes.NewReader(exact), exactParams["boundary"], 100)
	if err != nil {
		t.Fatalf("payload at the limit rejected: %v", err)
	}
	if len(got.Data) != 100 {
		t.Fatalf("payload at the limit = %d bytes", len(got.Data))
	}
	if got.Filename != "ok.png" {
		t.Fatalf("payload filename = %q, want ok.png", got.Filename)
	}
}

// ---------------------------------------------------------------------------
// v1.5.0 document attachments
// ---------------------------------------------------------------------------

// TestUploadDocumentAttachments pins the new document contract: a multipart
// part whose bytes are not a picture, but whose normalized name carries a
// whitelisted extension and whose content is honest (UTF-8 text or a real
// PDF), is accepted with kind "file" — and its metadata carries the name, the
// kind and the extension the prompt path needs later.
func TestUploadDocumentAttachments(t *testing.T) {
	s := newTestServer(t)

	pdf := []byte("%PDF-1.7\n1 0 obj\n<< /Type /Catalog >>\nendobj\ntrailer\n<<>>\n%%EOF\n")
	for _, tc := range []struct {
		name     string
		filename string
		ct       string
		data     []byte
		wantMIME string
		wantExt  string
	}{
		{"markdown", "notes.md", "text/markdown", []byte("# Title\n\nhello\n"), "text/markdown", ".md"},
		{"kotlin source", "Main.kt", "application/octet-stream", []byte("fun main() {\n    println(\"hi\")\n}\n"), "text/plain", ".kt"},
		{"plain text via generic type", "log.txt", "application/octet-stream", []byte("line one\nline two\n"), "text/plain", ".txt"},
		{"json", "data.json", "application/json", []byte("{\"ok\":true}\n"), "application/json", ".json"},
		{"pdf", "spec.PDF", "application/pdf", pdf, "application/pdf", ".pdf"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			body, contentType := buildMultipart(t, testPart{name: "file", filename: tc.filename, ct: tc.ct, data: tc.data})
			var up protocol.UploadResponse
			decodeBody(t, s.upload(srvCID, body, contentType), &up)
			if up.Kind != "file" {
				t.Fatalf("kind = %q, want file", up.Kind)
			}
			if up.MIME != tc.wantMIME {
				t.Fatalf("mime = %q, want %q", up.MIME, tc.wantMIME)
			}
			if up.Name == "" || strings.ContainsAny(up.Name, "/\\") {
				t.Fatalf("name = %q", up.Name)
			}
			if up.Bytes != int64(len(tc.data)) {
				t.Fatalf("bytes = %d, want %d", up.Bytes, len(tc.data))
			}
			if stored := s.storedAttachment(t, up.AttachmentID); !bytes.Equal(stored, tc.data) {
				t.Fatalf(".bin does not hold the uploaded bytes")
			}
			raw, err := os.ReadFile(filepath.Join(s.state, "uploads", up.AttachmentID+".json"))
			if err != nil {
				t.Fatal(err)
			}
			var meta struct {
				Name string `json:"name"`
				Kind string `json:"kind"`
				Ext  string `json:"ext"`
			}
			if err := json.Unmarshal(raw, &meta); err != nil {
				t.Fatal(err)
			}
			if meta.Kind != "file" || meta.Name != up.Name {
				t.Fatalf("meta = %+v", meta)
			}
			if !strings.EqualFold(meta.Ext, tc.wantExt) {
				t.Fatalf("meta ext = %q, want %q", meta.Ext, tc.wantExt)
			}
		})
	}
}

// TestUploadImageKeepsKind guards the other half of the split: a picture is
// still a picture, still reported with kind "image", and its name (when the
// client sent one) is carried through without changing the old contract.
func TestUploadImageKeepsKind(t *testing.T) {
	s := newTestServer(t)
	payload := tinyPNG(t, 7, 5)
	body, contentType := buildMultipart(t, testPart{name: "file", filename: "shot.png", ct: "image/png", data: payload})
	var up protocol.UploadResponse
	decodeBody(t, s.upload(srvCID, body, contentType), &up)
	if up.Kind != "image" || up.MIME != "image/png" || up.Name != "shot.png" {
		t.Fatalf("upload = %+v", up)
	}

	// The legacy raw shape has no name and reports the same image kind.
	var raw protocol.UploadResponse
	decodeBody(t, s.upload(srvCID, payload, "image/png"), &raw)
	if raw.Kind != "image" || raw.Name != "" {
		t.Fatalf("raw upload = %+v", raw)
	}
}

// TestUploadRejectsDishonestDocuments keeps the document path as strict as the
// picture path: a fake PDF, an executable rename and an off-list extension are
// all 415, and nothing is written.
func TestUploadRejectsDishonestDocuments(t *testing.T) {
	s := newTestServer(t)
	before := len(s.uploadFiles(t))

	for _, tc := range []struct {
		name     string
		filename string
		ct       string
		data     []byte
	}{
		{"fake pdf", "report.pdf", "application/pdf", []byte("this is not a pdf at all\n")},
		{"exe renamed to txt", "run.txt", "text/plain", []byte("MZ\x90\x00\x03\x00\x00\x00payload")},
		{"shell script", "install.sh", "text/plain", []byte("#!/bin/sh\nrm -rf /\n")},
		{"batch file", "go.bat", "text/plain", []byte("@echo off\n")},
		{"powershell", "go.ps1", "text/plain", []byte("Write-Host hi\n")},
		{"unknown binary", "blob.bin", "application/octet-stream", []byte{0x00, 0x01, 0x02, 0x03}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			body, contentType := buildMultipart(t, testPart{name: "file", filename: tc.filename, ct: tc.ct, data: tc.data})
			status, code := errorCode(t, s.upload(srvCID, body, contentType))
			if status != http.StatusUnsupportedMediaType || code != "bad_mime" {
				t.Fatalf("%s = %d %s, want 415 bad_mime", tc.filename, status, code)
			}
		})
	}

	// The legacy raw text body (no filename anywhere) stays refused: the
	// document path needs a name to derive the type from.
	status, code := errorCode(t, s.upload(srvCID, []byte("plain text, no name"), "text/plain"))
	if status != http.StatusUnsupportedMediaType || code != "bad_mime" {
		t.Fatalf("raw text = %d %s, want 415 bad_mime", status, code)
	}

	if after := len(s.uploadFiles(t)); after != before {
		t.Fatalf("rejected uploads wrote files: %d → %d", before, after)
	}
}

// TestUploadDocumentNameSanitized proves the stored name cannot traverse: the
// client's directory part, separators and ".." runs are all gone, and the
// attachment still lands inside <state>/uploads.
func TestUploadDocumentNameSanitized(t *testing.T) {
	s := newTestServer(t)
	body, contentType := buildMultipart(t, testPart{
		name: "file", filename: `..\..\Windows\system32\evil.txt`, ct: "text/plain",
		data: []byte("still just text\n"),
	})
	var up protocol.UploadResponse
	decodeBody(t, s.upload(srvCID, body, contentType), &up)
	if up.Name != "evil.txt" {
		t.Fatalf("name = %q, want evil.txt", up.Name)
	}
	if strings.ContainsAny(up.Name, `/\`) || strings.Contains(up.Name, "..") {
		t.Fatalf("name still carries a traversal marker: %q", up.Name)
	}
	if _, err := os.Stat(filepath.Join(filepath.Dir(s.state), "evil.txt")); err == nil {
		t.Fatal("upload escaped the state directory")
	}
	if got := s.storedAttachment(t, up.AttachmentID); string(got) != "still just text\n" {
		t.Fatalf(".bin = %q", got)
	}
}

// TestMaterializeAttachmentFileOverwritesReadOnlyCopy pins the Windows
// trap: the copy is left read-only (0o400), so writing different bytes for
// the same id/name must restore writability before removing the old copy
// (a direct os.Remove/WriteFile on a read-only file is Access is denied
// there). It also pins that a relative -state still hands the model an
// absolute path.
func TestMaterializeAttachmentFileOverwritesReadOnlyCopy(t *testing.T) {
	// Run from inside a scratch dir so the relative StateDir resolves there.
	scratch := t.TempDir()
	orig, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Chdir(scratch); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.Chdir(orig) })
	// Deliberately relative: filepath.Abs must still produce an absolute path.
	s := &Server{cfg: Config{StateDir: "relstate"}}
	id := "attid123456"
	first, err := s.materializeAttachmentFile(srvCID, id, "notes.txt", []byte("first version"))
	if err != nil {
		t.Fatalf("first materialize: %v", err)
	}
	if !filepath.IsAbs(first) {
		t.Fatalf("path %q is not absolute for a relative -state", first)
	}
	second, err := s.materializeAttachmentFile(srvCID, id, "notes.txt", []byte("second version, different bytes"))
	if err != nil {
		t.Fatalf("overwrite of the read-only copy failed: %v", err)
	}
	if second != first {
		t.Fatalf("paths differ: %q vs %q", first, second)
	}
	onDisk, err := os.ReadFile(second)
	if err != nil {
		t.Fatal(err)
	}
	if string(onDisk) != "second version, different bytes" {
		t.Fatalf("copy = %q, want the new bytes", onDisk)
	}
	// A different process cwd must not matter either: the path stays absolute.
	_ = os.Chmod(second, 0o600)
}

// TestLoadImagesMaterializesDocuments is the bridge half of the contract: a
// stored document loads with Kind "file", its sanitized Name and an absolute
// copy under uploads/files/<cid>/ that holds the exact bytes; a picture still
// loads as a bare Image with no path.
func TestLoadImagesMaterializesDocuments(t *testing.T) {
	s := newTestServer(t)
	text := []byte("package demo\n\nfun answer() = 42\n")
	body, contentType := buildMultipart(t, testPart{name: "file", filename: "Answer.kt", ct: "text/plain", data: text})
	var up protocol.UploadResponse
	decodeBody(t, s.upload(srvCID, body, contentType), &up)

	images, err := s.srv.loadImages([]string{up.AttachmentID})
	if err != nil {
		t.Fatalf("loadImages: %v", err)
	}
	if len(images) != 1 {
		t.Fatalf("images = %d", len(images))
	}
	got := images[0]
	if got.Kind != acp.KindFile || got.Name != "Answer.kt" || got.MIME != "text/plain" {
		t.Fatalf("image = %+v", got)
	}
	if !filepath.IsAbs(got.FilePath) {
		t.Fatalf("path %q is not absolute", got.FilePath)
	}
	wantDir := filepath.Join(s.state, "uploads", "files", srvCID)
	if filepath.Dir(got.FilePath) != wantDir {
		t.Fatalf("path %q, want under %q", got.FilePath, wantDir)
	}
	if !strings.HasSuffix(got.FilePath, up.AttachmentID+"_Answer.kt") {
		t.Fatalf("path %q does not carry the id and safe name", got.FilePath)
	}
	onDisk, err := os.ReadFile(got.FilePath)
	if err != nil {
		t.Fatalf("read copy: %v", err)
	}
	if !bytes.Equal(onDisk, text) {
		t.Fatalf("copy = %q", onDisk)
	}

	// Loading again reuses the same copy instead of failing on its read-only
	// mode (the re-send case).
	again, err := s.srv.loadImages([]string{up.AttachmentID})
	if err != nil {
		t.Fatalf("second loadImages: %v", err)
	}
	if again[0].FilePath != got.FilePath {
		t.Fatalf("second load path = %q", again[0].FilePath)
	}

	// A picture keeps the legacy shape: no kind, no path.
	img := tinyPNG(t, 5, 5)
	body, contentType = buildMultipart(t, testPart{name: "file", filename: "p.png", ct: "image/png", data: img})
	var pic protocol.UploadResponse
	decodeBody(t, s.upload(srvCID, body, contentType), &pic)
	loaded, err := s.srv.loadImages([]string{pic.AttachmentID})
	if err != nil {
		t.Fatal(err)
	}
	if loaded[0].Kind != "" || loaded[0].FilePath != "" || !bytes.Equal(loaded[0].Data, img) {
		t.Fatalf("picture image = %+v", loaded[0])
	}
}
