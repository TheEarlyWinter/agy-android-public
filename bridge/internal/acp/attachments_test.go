package acp

import (
	"bytes"
	"encoding/base64"
	"strings"
	"testing"
)

func TestSanitizeFileName(t *testing.T) {
	for _, tc := range []struct {
		name string
		in   string
		want string
	}{
		{"plain", "report.md", "report.md"},
		{"posix path", "/tmp/a/b/notes.txt", "notes.txt"},
		{"windows path", `C:\Users\x\Desktop\App.kt`, "App.kt"},
		{"mixed path", `..\..\etc/passwd.txt`, "passwd.txt"},
		{"traversal dots", `....evil.txt`, "evil.txt"},
		{"inner dot runs", "a..b..c.txt", "a.b.c.txt"},
		{"control chars", "a\x00b\x1fc.txt", "abc.txt"},
		{"windows illegal", `a:b*c?d"e<f>g|h.txt`, "abcdefgh.txt"},
		{"leading dots", ".hidden.md", "hidden.md"},
		{"empty", "", ""},
		{"only separators", `\\//`, ""},
		{"only dots", "...", ""},
		{"unicode", "实验记录 2026.md", "实验记录 2026.md"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := SanitizeFileName(tc.in); got != tc.want {
				t.Fatalf("SanitizeFileName(%q) = %q, want %q", tc.in, got, tc.want)
			}
		})
	}

	// The length cap keeps the extension, so the prompt path still knows the
	// type even for an absurd name.
	long := strings.Repeat("长", 400) + ".pdf"
	got := SanitizeFileName(long)
	if len([]rune(got)) > 120 {
		t.Fatalf("sanitized name is %d runes", len([]rune(got)))
	}
	if !strings.HasSuffix(got, ".pdf") {
		t.Fatalf("sanitized name lost the extension: %q", got)
	}
}

func TestClassifyDocument(t *testing.T) {
	pdf := []byte("%PDF-1.7\n1 0 obj\n<<>>\nendobj\n%%EOF\n")
	for _, tc := range []struct {
		name     string
		filename string
		declared string
		data     []byte
		wantOK   bool
		wantMIME string
		wantName string
	}{
		{"markdown", "notes.md", "text/markdown", []byte("# hi\n"), true, "text/markdown", "notes.md"},
		{"kotlin code", "Main.kt", "application/octet-stream", []byte("fun main() = 1\n"), true, "text/plain", "Main.kt"},
		{"go code", "main.go", "", []byte("package main\n"), true, "text/plain", "main.go"},
		{"json", "data.json", "application/json", []byte(`{"a":1}`), true, "application/json", "data.json"},
		{"yaml", "conf.yml", "application/octet-stream", []byte("a: 1\n"), true, "text/yaml", "conf.yml"},
		{"html", "page.html", "text/html", []byte("<html><body>x</body></html>"), true, "text/html", "page.html"},
		{"real pdf", "spec.pdf", "application/pdf", pdf, true, "application/pdf", "spec.pdf"},
		{"uppercase extension", "NOTES.MD", "", []byte("# hi\n"), true, "text/markdown", "NOTES.MD"},
		{"path stripped", `..\..\x\notes.md`, "", []byte("# hi\n"), true, "text/markdown", "notes.md"},

		{"fake pdf", "fake.pdf", "application/pdf", []byte("not a pdf\n"), false, "", ""},
		{"pdf by extension only", "spec.pdf", "text/plain", pdf, true, "application/pdf", "spec.pdf"},
		{"exe extension", "run.exe", "application/octet-stream", []byte("MZ\x90\x00"), false, "", ""},
		{"shell", "run.sh", "text/plain", []byte("#!/bin/sh\n"), false, "", ""},
		{"batch", "run.bat", "text/plain", []byte("@echo off\n"), false, "", ""},
		{"powershell", "run.ps1", "text/plain", []byte("Write-Host x\n"), false, "", ""},
		{"unknown extension", "blob.bin", "application/octet-stream", []byte("abc"), false, "", ""},
		{"no extension", "README", "text/plain", []byte("abc"), false, "", ""},
		{"no name", "", "text/plain", []byte("abc"), false, "", ""},
		{"empty body", "notes.md", "text/markdown", nil, false, "", ""},
		{"binary behind text name", "readme.txt", "text/plain", []byte("PK\x03\x04zip"), false, "", ""},
		{"nul byte", "readme.txt", "text/plain", []byte("a\x00b"), false, "", ""},
		{"invalid utf8", "readme.txt", "text/plain", []byte{0xff, 0xfe, 0x41}, false, "", ""},
		{"exe magic behind text name", "readme.txt", "text/plain", []byte("MZ\x90\x00payload"), false, "", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			doc, ok := ClassifyDocument(tc.filename, tc.declared, tc.data)
			if ok != tc.wantOK {
				t.Fatalf("ok = %v, want %v (%+v)", ok, tc.wantOK, doc)
			}
			if !tc.wantOK {
				if doc != (Document{}) {
					t.Fatalf("rejected document returned %+v", doc)
				}
				return
			}
			if doc.MIME != tc.wantMIME || doc.Name != tc.wantName {
				t.Fatalf("doc = %+v, want mime %q name %q", doc, tc.wantMIME, tc.wantName)
			}
			if !strings.HasPrefix(doc.Ext, ".") {
				t.Fatalf("ext = %q", doc.Ext)
			}
		})
	}
}

// TestPromptBlocksImageOurs pins the pre-1.5.0 shape byte for byte: a picture
// is one base64 image block behind the text block.
func TestPromptBlocksImageOurs(t *testing.T) {
	data := []byte{0x89, 'P', 'N', 'G', 0x01, 0x02}
	blocks, err := promptBlocks("look", []Image{{MIME: "image/png", Data: data}})
	if err != nil {
		t.Fatal(err)
	}
	if len(blocks) != 2 {
		t.Fatalf("blocks = %d", len(blocks))
	}
	if blocks[0]["type"] != "text" || blocks[0]["text"] != "look" {
		t.Fatalf("text block = %+v", blocks[0])
	}
	img := blocks[1]
	if img["type"] != "image" || img["mimeType"] != "image/png" {
		t.Fatalf("image block = %+v", img)
	}
	if img["data"] != base64.StdEncoding.EncodeToString(data) {
		t.Fatalf("image data is not the legacy base64")
	}
}

// TestPromptBlocksInlineText: a small UTF-8 document is embedded in the prompt
// itself, marker and all, so the model reads it without a tool round-trip.
func TestPromptBlocksInlineText(t *testing.T) {
	content := []byte("package demo\n\nfun answer() = 42\n")
	blocks, err := promptBlocks("看一下", []Image{{
		MIME: "text/plain", Data: content, Kind: KindFile, Name: "Answer.kt",
		FilePath: "/host/state/uploads/files/cid/att_1_Answer.kt",
	}})
	if err != nil {
		t.Fatal(err)
	}
	if len(blocks) != 2 {
		t.Fatalf("blocks = %d", len(blocks))
	}
	if blocks[1]["type"] != "text" {
		t.Fatalf("document block = %+v", blocks[1])
	}
	text := blocks[1]["text"].(string)
	for _, want := range []string{
		`<attached_file name="Answer.kt" path="/host/state/uploads/files/cid/att_1_Answer.kt">`,
		"fun answer() = 42",
		"</attached_file>",
	} {
		if !strings.Contains(text, want) {
			t.Fatalf("inline block missing %q:\n%s", want, text)
		}
	}
	if strings.Contains(text, "read_file") {
		t.Fatalf("inline block should not ask for a tool round-trip:\n%s", text)
	}
}

// TestPromptBlocksLargeTextGoesByPath: past the inline limit the block is a
// hint carrying the absolute host path, never the content.
func TestPromptBlocksLargeTextGoesByPath(t *testing.T) {
	content := bytes.Repeat([]byte("x"), InlineFileLimit+1)
	blocks, err := promptBlocks("", []Image{{
		MIME: "text/plain", Data: content, Kind: KindFile, Name: "big.log",
		FilePath: `C:\state\uploads\files\cid\att_2_big.log`,
	}})
	if err != nil {
		t.Fatal(err)
	}
	if len(blocks) != 1 {
		t.Fatalf("blocks = %d", len(blocks))
	}
	text := blocks[0]["text"].(string)
	if strings.Contains(text, strings.Repeat("x", 100)) {
		t.Fatalf("large file content leaked into the prompt")
	}
	for _, want := range []string{"big.log", "64.0 KB", `C:\state\uploads\files\cid\att_2_big.log`, "read_file"} {
		if !strings.Contains(text, want) {
			t.Fatalf("path hint missing %q:\n%s", want, text)
		}
	}
}

// TestPromptBlocksPDFGoesByPath: a PDF is binary, so even a small one is only
// ever pointed at.
func TestPromptBlocksPDFGoesByPath(t *testing.T) {
	pdf := []byte("%PDF-1.4 small")
	blocks, err := promptBlocks("", []Image{{
		MIME: "application/pdf", Data: pdf, Kind: KindFile, Name: "spec.pdf",
		FilePath: "/host/uploads/files/cid/att_3_spec.pdf",
	}})
	if err != nil {
		t.Fatal(err)
	}
	text := blocks[0]["text"].(string)
	if strings.Contains(text, "%PDF") {
		t.Fatalf("pdf bytes leaked into the prompt")
	}
	if !strings.Contains(text, "application/pdf") || !strings.Contains(text, "read_file") {
		t.Fatalf("pdf hint = %s", text)
	}
}

// TestPromptBlocksFileWithoutHostPath covers the synthetic caller (tests,
// replays): small text still inlines, but a PDF with no path says so instead
// of pretending a file exists.
func TestPromptBlocksFileWithoutHostPath(t *testing.T) {
	small, err := promptBlocks("", []Image{{MIME: "text/plain", Data: []byte("hi\n"), Kind: KindFile, Name: "a.txt"}})
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(small[0]["text"].(string), "<attached_file") {
		t.Fatalf("small text without path = %v", small[0])
	}
	pdf, err := promptBlocks("", []Image{{MIME: "application/pdf", Data: []byte("%PDF-1.4"), Kind: KindFile, Name: "b.pdf"}})
	if err != nil {
		t.Fatal(err)
	}
	text := pdf[0]["text"].(string)
	if !strings.Contains(text, "未提供本地路径") {
		t.Fatalf("pathless pdf hint = %s", text)
	}
}

func TestPromptBlocksEmpty(t *testing.T) {
	if _, err := promptBlocks("   ", nil); err == nil {
		t.Fatal("empty prompt must be refused")
	}
	if _, err := promptBlocks("", []Image{}); err == nil {
		t.Fatal("empty attachment list must be refused")
	}
}

func TestHumanAttachmentBytes(t *testing.T) {
	for _, tc := range []struct {
		in   int64
		want string
	}{
		{0, "0 B"},
		{512, "512 B"},
		{1024, "1.0 KB"},
		{2048, "2.0 KB"},
		{64 << 10, "64.0 KB"},
		{15 << 20, "15.0 MB"},
	} {
		if got := HumanAttachmentBytes(tc.in); got != tc.want {
			t.Fatalf("HumanAttachmentBytes(%d) = %q, want %q", tc.in, got, tc.want)
		}
	}
}
