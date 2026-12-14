//go:build !windows

package acp

import (
	"fmt"
	"os"
	"syscall"
)

// fileIdentityKey identifies an open file by device + inode (audit
// A03): two different files at one path never share the pair.
func fileIdentityKey(f *os.File) (string, bool) {
	info, err := f.Stat()
	if err != nil {
		return "", false
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return "", false
	}
	return fmt.Sprintf("dev=%d,ino=%d", st.Dev, st.Ino), true
}
