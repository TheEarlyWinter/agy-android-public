package acp

import (
	"bytes"
	"encoding/base64"
	"errors"
	"fmt"
	"net/http"
	"path"
	"strings"
	"unicode/utf8"
)

var errEmptyPrompt = errors.New("prompt 不能为空")

// v1.5.0 prompt attachments.
//
// Pictures keep the exact pre-1.5.0 shape: one base64 ACP image block each.
// Documents, text and code files ride the same attachment id channel (the
// phone still sends every id in ClientFrame.Images) but are replayed as text
// blocks instead: small UTF-8 files inline, so the model reads them with zero
// tool round-trips, and PDFs / large files as a host path the agent's
// read_file opens. Nothing here writes to disk; the server materialises the
// read-only copy and hands its absolute path in Image.FilePath.

const (
	// MaxAttachmentBytes mirrors the bridge's 15 MiB per-upload cap. It is
	// repeated here because the whitelist is also the last line of defence
	// for callers that build an Image without going through the handler.
	MaxAttachmentBytes int64 = 15 << 20

	// InlineFileLimit is the largest text file that is embedded in the
	// prompt body itself. Anything bigger goes by path.
	InlineFileLimit = 64 << 10
)

// Attachment kind values; they mirror protocol.UploadResponse.Kind.
const (
	KindImage = "image"
	KindFile  = "file"
)

// Document is one validated non-picture upload.
type Document struct {
	// Name is the display name after sanitization: no directory part, no
	// path separators, no "..", bounded length.
	Name string
	// MIME is the type derived from the extension, never from what the
	// client declared.
	MIME string
	// Ext is the lower-case extension including the dot.
	Ext string
}

// documentExtMIME is the complete set of file types the upload route accepts
// beyond pictures. It is an extension allowlist on purpose: executable
// containers (.exe .bat .ps1 .sh .cmd .dll .msi …) are simply absent, so no
// amount of MIME spoofing can make one valid.
var documentExtMIME = map[string]string{
	".pdf": "application/pdf",

	".log": "text/plain",
	".txt": "text/plain",
	".md":  "text/markdown",
	".csv": "text/csv",

	".json": "application/json",
	".xml":  "application/xml",
	".html": "text/html",
	".htm":  "text/html",
	".yaml": "text/yaml",
	".yml":  "text/yaml",

	// Source code: plain text as far as the model is concerned; the
	// extension is what makes read_file and editors treat it properly.
	".toml":   "text/plain",
	".py":     "text/plain",
	".go":     "text/plain",
	".kt":     "text/plain",
	".kts":    "text/plain",
	".java":   "text/plain",
	".js":     "text/plain",
	".ts":     "text/plain",
	".tsx":    "text/plain",
	".jsx":    "text/plain",
	".c":      "text/plain",
	".cpp":    "text/plain",
	".h":      "text/plain",
	".rs":     "text/plain",
	".sql":    "text/plain",
	".gradle": "text/plain",
	".ini":    "text/plain",
	".conf":   "text/plain",
	".diff":   "text/plain",
	".patch":  "text/plain",
}

// DocumentMIMEForExt reports whether one lower-case extension (with the dot)
// is on the document allowlist.
func DocumentMIMEForExt(ext string) (string, bool) {
	mime, ok := documentExtMIME[strings.ToLower(ext)]
	return mime, ok
}

// SanitizeFileName turns whatever the client called the file into a name that
// is safe to append to an attachment id on disk and to quote inside a prompt
// block. It never returns a name that still contains a separator, a control
// character or a ".." run.
func SanitizeFileName(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	// Both separators end the directory part, on every platform.
	if i := strings.LastIndexAny(s, `/\`); i >= 0 {
		s = s[i+1:]
	}
	var b strings.Builder
	for _, r := range s {
		switch {
		case r == 0 || r < 0x20 || r == 0x7f:
			// Control bytes: never part of a real display name.
			continue
		case r == '/' || r == '\\' || r == ':' || r == '*' || r == '?' || r == '"' || r == '<' || r == '>' || r == '|':
			// Windows-illegal runes plus both separators.
			continue
		}
		b.WriteRune(r)
	}
	out := strings.TrimSpace(b.String())
	// A leading dot would hide the file; a ".." run is a traversal marker
	// even after the separators are gone.
	out = strings.TrimLeft(out, ".")
	for strings.Contains(out, "..") {
		out = strings.ReplaceAll(out, "..", ".")
	}
	if out == "" || out == "." {
		return ""
	}
	// Bound the length but keep the extension, so a 4 KB filename cannot
	// blow past the filesystem limit or the prompt block.
	if runes := []rune(out); len(runes) > 120 {
		ext := path.Ext(out)
		keep := 120 - len([]rune(ext))
		if keep < 1 {
			keep = 1
		}
		base := []rune(strings.TrimSuffix(out, ext))
		if len(base) > keep {
			base = base[:keep]
		}
		out = string(base) + ext
	}
	return out
}

// ClassifyDocument validates one non-picture upload against the document
// allowlist. It is called only after the picture gate refused the payload, so
// a picture renamed to .txt is not a document here either.
func ClassifyDocument(filename, declaredMIME string, data []byte) (Document, bool) {
	name := SanitizeFileName(filename)
	// The document path needs a name to derive the type from; the legacy
	// raw-body shape carries none, which is exactly what keeps a bare
	// text/plain body on the old 415 answer.
	if name == "" || len(data) == 0 || int64(len(data)) > MaxAttachmentBytes {
		return Document{}, false
	}
	ext := strings.ToLower(path.Ext(name))
	mime, ok := documentExtMIME[ext]
	if !ok {
		return Document{}, false
	}
	if ext == ".pdf" {
		// A PDF must actually start with its header; a text file renamed
		// to .pdf is a lie, not a document.
		if len(data) < 5 || string(data[:5]) != "%PDF-" {
			return Document{}, false
		}
		return Document{Name: name, MIME: "application/pdf", Ext: ext}, true
	}
	if !utf8.Valid(data) || bytes.IndexByte(data, 0) >= 0 {
		return Document{}, false
	}
	if looksExecutable(data) {
		return Document{}, false
	}
	// http.DetectContentType's own text heuristic is the binary check: a
	// payload that does not sniff as text is not a text file, whatever its
	// extension says. The declared Content-Type is deliberately ignored —
	// OkHttp sends application/octet-stream for everything outside its
	// short map, and believing the client here would only add a spoofing
	// surface.
	_ = declaredMIME
	if !sniffIsTextual(http.DetectContentType(data)) {
		return Document{}, false
	}
	return Document{Name: name, MIME: mime, Ext: ext}, true
}

// looksExecutable refuses the executable container magic numbers even when a
// whitelisted texture of text surrounds them.
func looksExecutable(data []byte) bool {
	magics := [][]byte{
		{'M', 'Z'},               // DOS / PE (.exe, .dll)
		{0x7f, 'E', 'L', 'F'},    // ELF
		{0xca, 0xfe, 0xba, 0xbe}, // Mach-O universal
		{0xcf, 0xfa, 0xed, 0xfe}, // Mach-O 64
		{0xfe, 0xed, 0xfa, 0xcf}, // Mach-O 64 (big endian)
		{0x1f, 0x8b},             // gzip: a compressed blob is not text
		{'P', 'K', 0x03, 0x04},   // zip container
		{0x89, 'P', 'N', 'G'},    // a picture that dodged the image gate
	}
	for _, magic := range magics {
		if len(data) >= len(magic) && bytes.Equal(data[:len(magic)], magic) {
			return true
		}
	}
	return false
}

// sniffIsTextual accepts the Content-Type families DetectContentType reports
// for genuine text. Everything else (application/octet-stream, image/*,
// application/zip, …) means the bytes are not text.
func sniffIsTextual(sniff string) bool {
	base := strings.ToLower(strings.TrimSpace(strings.Split(sniff, ";")[0]))
	if strings.HasPrefix(base, "text/") {
		return true
	}
	switch base {
	case "application/json", "application/xml", "application/yaml", "application/x-yaml",
		"application/javascript", "application/x-ndjson":
		return true
	}
	return false
}

// IsTextMIME reports whether a prompt attachment of this type can be inlined
// as text. PDFs are binary and always go by path.
func IsTextMIME(mime string) bool {
	base := strings.ToLower(strings.TrimSpace(strings.Split(mime, ";")[0]))
	if strings.HasPrefix(base, "text/") {
		return true
	}
	switch base {
	case "application/json", "application/xml", "application/yaml", "application/x-yaml":
		return true
	}
	return false
}

// HumanAttachmentBytes formats a byte count the way the prompt hint shows it.
func HumanAttachmentBytes(n int64) string {
	const unit = 1024
	if n < unit {
		return fmt.Sprintf("%d B", n)
	}
	div, exp := int64(unit), 0
	for v := n / unit; v >= unit && exp < 2; v /= unit {
		div *= unit
		exp++
	}
	return fmt.Sprintf("%.1f %s", float64(n)/float64(div), []string{"KB", "MB", "GB"}[exp])
}

// promptBlocks projects one prompt into ACP blocks. It is the single place
// that decides how an attachment reaches the model, so the tests can pin all
// three shapes (image, inline text, host path) without a live agent.
func promptBlocks(text string, atts []Image) ([]map[string]any, error) {
	blocks := make([]map[string]any, 0, 1+len(atts))
	if strings.TrimSpace(text) != "" {
		blocks = append(blocks, map[string]any{"type": "text", "text": text})
	}
	for _, att := range atts {
		if att.Kind == KindFile {
			blocks = append(blocks, fileAttachmentBlock(att))
			continue
		}
		blocks = append(blocks, map[string]any{
			"type":     "image",
			"mimeType": att.MIME,
			"data":     base64.StdEncoding.EncodeToString(att.Data),
		})
	}
	if len(blocks) == 0 {
		return nil, errEmptyPrompt
	}
	return blocks, nil
}

// fileAttachmentBlock renders one document. Small UTF-8 text is inlined so
// the model sees it immediately; PDFs and large files point at the read-only
// host copy instead of pushing megabytes through the ACP wire.
func fileAttachmentBlock(att Image) map[string]any {
	name := strings.TrimSpace(att.Name)
	if name == "" {
		name = "attachment"
	}
	if att.FilePath == "" {
		// No host copy (a synthetic caller — tests, replays): inline what we
		// can, and say so plainly when we cannot.
		if IsTextMIME(att.MIME) && len(att.Data) <= InlineFileLimit && utf8.Valid(att.Data) {
			return map[string]any{"type": "text", "text": inlineAttachmentText(name, "", att.Data)}
		}
		return map[string]any{"type": "text", "text": fmt.Sprintf(
			"[用户上传了附件文件：%s（%s，%s），宿主机未提供本地路径。]", name, att.MIME, HumanAttachmentBytes(int64(len(att.Data))))}
	}
	if IsTextMIME(att.MIME) && len(att.Data) <= InlineFileLimit && utf8.Valid(att.Data) {
		return map[string]any{"type": "text", "text": inlineAttachmentText(name, att.FilePath, att.Data)}
	}
	return map[string]any{"type": "text", "text": fmt.Sprintf(
		"[用户上传了附件文件：%s（%s，%s），宿主机本地路径：%s。请按需使用 read_file 读取其内容。]",
		name, att.MIME, HumanAttachmentBytes(int64(len(att.Data))), att.FilePath)}
}

// inlineAttachmentText wraps a small file in the marker the model is told to
// read. The body is not escaped: mangling the user's source would be worse
// than the (inherent) prompt-injection surface of an uploaded file.
func inlineAttachmentText(name, hostPath string, data []byte) string {
	var b strings.Builder
	b.WriteString(`<attached_file name="`)
	b.WriteString(name)
	b.WriteString(`" path="`)
	b.WriteString(hostPath)
	b.WriteString("\">\n")
	b.Write(data)
	if !bytes.HasSuffix(data, []byte("\n")) {
		b.WriteString("\n")
	}
	b.WriteString("</attached_file>")
	return b.String()
}
