package qrterm

import (
	"strings"
	"testing"
)

// finder reports whether the 7x7 finder pattern a QR code has in three of its
// corners starts at (x, y): a dark ring, a light ring, a 3x3 dark core.
func finder(m [][]bool, x, y int) bool {
	for dy := 0; dy < 7; dy++ {
		for dx := 0; dx < 7; dx++ {
			ring := dx == 0 || dy == 0 || dx == 6 || dy == 6
			core := dx >= 2 && dx <= 4 && dy >= 2 && dy <= 4
			want := ring || core
			if m[y+dy][x+dx] != want {
				return false
			}
		}
	}
	return true
}

// A QR code is a square, it is 21 + 4·(version−1) modules a side, and its
// three finder patterns are where a decoder looks for them — top-left,
// top-right, bottom-left. A transposed or clipped matrix would fail here
// before anyone tries to scan it.
func TestMatrixIsAReadableQR(t *testing.T) {
	const quiet = 2
	m, err := Matrix("agy://pair?code=123456&url=https%3A%2F%2F1.2.3.4%3A30443", quiet)
	if err != nil {
		t.Fatal(err)
	}
	size := len(m)
	if size != len(m[0]) {
		t.Fatalf("not square: %dx%d", size, len(m[0]))
	}
	n := size - 2*quiet
	if n < 21 || (n-21)%4 != 0 {
		t.Fatalf("%d modules is not a QR version's size", n)
	}
	for y := 0; y < size; y++ {
		if len(m[y]) != size {
			t.Fatalf("row %d has %d modules", y, len(m[y]))
		}
	}
	if !finder(m, quiet, quiet) {
		t.Error("no finder pattern top-left")
	}
	if !finder(m, size-quiet-7, quiet) {
		t.Error("no finder pattern top-right")
	}
	if !finder(m, quiet, size-quiet-7) {
		t.Error("no finder pattern bottom-left")
	}

	// The quiet zone is light all the way round, which is what a camera
	// needs to find the code's edge.
	for i := 0; i < size; i++ {
		for _, q := range []int{0, 1, size - 2, size - 1} {
			if m[q][i] || m[i][q] {
				t.Fatalf("quiet zone is dark at %d,%d", q, i)
			}
		}
	}

	// The timing pattern alternates along row 6 and column 6 of the code.
	y := quiet + 6
	for x := quiet + 8; x < size-quiet-8; x++ {
		want := (x-quiet)%2 == 0
		if m[y][x] != want {
			t.Fatalf("timing row is wrong at x=%d: %v", x, m[y][x])
		}
	}
}

// A short code picks a small version, a long one grows: the encoder is
// choosing, not truncating.
func TestMatrixGrowsWithTheContent(t *testing.T) {
	small, err := Matrix("hi", 0)
	if err != nil {
		t.Fatal(err)
	}
	long, err := Matrix("agy://pair?url=https%3A%2F%2F1.2.3.4%3A30443&code=123456&fp=sha256:"+
		strings.Repeat("ab", 32), 0)
	if err != nil {
		t.Fatal(err)
	}
	if len(small) != 21+4 {
		t.Errorf("short content made %d modules, want a version 1 code plus 2 quiet", len(small))
	}
	if len(long) <= len(small) {
		t.Errorf("long content made %d modules, not more than %d", len(long), len(small))
	}
}

// Render draws two module rows per line, with only the four half-block
// characters, and every line the same width — that is what makes it a
// rectangle a camera can line up.
func TestRenderUsesHalfBlocks(t *testing.T) {
	content := "agy://pair?code=123456&url=http%3A%2F%2F127.0.0.1%3A18766"
	m, err := Matrix(content, 2)
	if err != nil {
		t.Fatal(err)
	}
	out, err := Render(content, Options{Quiet: 2})
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSuffix(out, "\n"), "\n")
	if want := (len(m) + 1) / 2; len(lines) != want {
		t.Fatalf("%d lines for %d module rows", len(lines), len(m))
	}
	for i, line := range lines {
		if got := len([]rune(line)); got != len(m) {
			t.Fatalf("line %d is %d wide, want %d", i, got, len(m))
		}
		for _, r := range line {
			switch r {
			case both, top, low, none:
			default:
				t.Fatalf("line %d has %q, which is not a half block", i, r)
			}
		}
	}
	// The first row of a quiet zone is completely blank.
	if strings.TrimSpace(lines[0]) != "" {
		t.Errorf("the quiet zone is not blank: %q", lines[0])
	}
	if !strings.Contains(out, string(both)) {
		t.Error("the code has no dark modules")
	}
}

func TestRenderColorWrapsEveryLine(t *testing.T) {
	out, err := Render("123456", Options{Color: true})
	if err != nil {
		t.Fatal(err)
	}
	for i, line := range strings.Split(strings.TrimSuffix(out, "\n"), "\n") {
		if !strings.HasPrefix(line, colorOn) || !strings.HasSuffix(line, colorOff) {
			t.Fatalf("line %d is not wrapped: %q", i, line)
		}
	}
	plain, err := Render("123456", Options{})
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(plain, "\x1b") {
		t.Error("plain rendering carries escape codes")
	}
}

func TestRenderRejectsEmpty(t *testing.T) {
	if _, err := Render("   ", Options{}); err == nil {
		t.Fatal("empty content was encoded")
	}
}
