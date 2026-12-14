//go:build !windows

package artifacts

import "os"

// isReparsePoint reports whether path is a symlink (or, on some systems, a
// mount point exposed as one).
func isReparsePoint(path string) bool {
	fi, err := os.Lstat(path)
	if err != nil {
		return false
	}
	return fi.Mode()&os.ModeSymlink != 0
}
