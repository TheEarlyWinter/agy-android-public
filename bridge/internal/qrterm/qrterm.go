// Package qrterm draws a QR code with the half-block characters every
// terminal font has, so `agy-bridge pair -qr` needs no image file, no
// clipboard and no extra app: the phone points at the terminal.
//
// The encoding is a plain pure-Go QR encoder (github.com/boombuler/barcode,
// vendored through the module cache); the only thing this package adds is
// the text rendering.
package qrterm

import (
	"errors"
	"fmt"
	"image/color"
	"strings"

	"github.com/boombuler/barcode/qr"
)

// The four characters the renderer uses, and the mapping that makes a
// half-block cover two module rows at once.
const (
	both = '█' // U+2588 full block: dark above, dark below
	top  = '▀' // U+2580 upper half: dark above, light below
	low  = '▄' // U+2584 lower half: light above, dark below
	none = ' '
)

// ANSI SGR: black ink on a white cell. A QR code has to be dark on light; a
// terminal is dark by default, so the code sets its own background instead
// of hoping the user's theme is bright.
const (
	colorOn  = "\x1b[30;47m"
	colorOff = "\x1b[0m"
)

// Options are the knobs `pair` exposes.
type Options struct {
	// Quiet is the light border around the code in modules. A phone camera
	// wants a couple of light modules to find the code's edges; 0 picks 2.
	Quiet int
	// Color wraps each line in black-on-white ANSI escapes. Off prints the
	// blocks in the terminal's own colors — right for a light theme and for
	// anything redirected to a file.
	Color bool
}

// Matrix is the module grid, quiet zone included: true is a dark module.
// Row 0 is the top row, and the QR is not transposed — its three finder
// patterns sit top-left, top-right and bottom-left, as every decoder
// expects.
func Matrix(content string, quiet int) ([][]bool, error) {
	if strings.TrimSpace(content) == "" {
		return nil, errors.New("qrterm: 内容为空")
	}
	if quiet <= 0 {
		quiet = 2
	}
	bc, err := qr.Encode(content, qr.M, qr.Unicode)
	if err != nil {
		return nil, fmt.Errorf("qrterm: 编码失败: %w", err)
	}
	b := bc.Bounds()
	if b.Dx() != b.Dy() || b.Dx() == 0 {
		return nil, fmt.Errorf("qrterm: 二维码边长异常 %dx%d", b.Dx(), b.Dy())
	}
	n := b.Dx()
	size := n + 2*quiet
	m := make([][]bool, size)
	for y := 0; y < size; y++ {
		row := make([]bool, size)
		for x := 0; x < size; x++ {
			mx, my := x-quiet, y-quiet
			if mx < 0 || my < 0 || mx >= n || my >= n {
				continue // the quiet zone stays light
			}
			row[x] = isDark(bc.At(b.Min.X+mx, b.Min.Y+my))
		}
		m[y] = row
	}
	return m, nil
}

// isDark reads one module. The encoder paints dark modules with color.Black
// and light ones with color.White; comparing the red channel against
// mid-gray also copes with a renderer that returns Gray16 instead.
func isDark(c color.Color) bool {
	if c == nil {
		return false
	}
	r, _, _, _ := c.RGBA()
	return r < 0x8000
}

// Render draws the text: one line per two module rows, with the bottom half
// of an odd-sized code padded light.
func Render(content string, opt Options) (string, error) {
	m, err := Matrix(content, opt.Quiet)
	if err != nil {
		return "", err
	}
	var b strings.Builder
	for y := 0; y < len(m); y += 2 {
		if opt.Color {
			b.WriteString(colorOn)
		}
		for x := 0; x < len(m); x++ {
			up := m[y][x]
			down := false
			if y+1 < len(m) {
				down = m[y+1][x]
			}
			switch {
			case up && down:
				b.WriteRune(both)
			case up:
				b.WriteRune(top)
			case down:
				b.WriteRune(low)
			default:
				b.WriteRune(none)
			}
		}
		if opt.Color {
			b.WriteString(colorOff)
		}
		b.WriteByte('\n')
	}
	return b.String(), nil
}
