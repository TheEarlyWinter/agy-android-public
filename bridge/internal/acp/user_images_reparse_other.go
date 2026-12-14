//go:build !windows

package acp

import "os"

func isUserImageReparsePoint(p string) bool {
	fi, err := os.Lstat(p)
	if err != nil {
		return false
	}
	return fi.Mode()&os.ModeSymlink != 0
}
