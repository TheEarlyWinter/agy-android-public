//go:build windows

package artifacts

import (
	"os"
	"syscall"
)

// fileAttributeReparsePoint marks a symlink, junction or mount point.
//
// Go's filepath.EvalSymlinks does not resolve NTFS junctions (os.Lstat reports
// them as plain directories), so the prefix check alone would let a junction
// point outside brain/<cid>. GetFileAttributes is the reliable signal.
const fileAttributeReparsePoint = 0x400

func isReparsePoint(path string) bool {
	p, err := syscall.UTF16PtrFromString(path)
	if err != nil {
		return true // unrepresentable path: treat as unsafe
	}
	attrs, err := syscall.GetFileAttributes(p)
	if err != nil {
		// Missing file is not a reparse point; Resolve will report ErrNotFound.
		return !os.IsNotExist(err) && !isNotExist(err)
	}
	return attrs&fileAttributeReparsePoint != 0
}

func isNotExist(err error) bool {
	var errno syscall.Errno
	if ok := asErrno(err, &errno); ok {
		return errno == syscall.ERROR_FILE_NOT_FOUND || errno == syscall.ERROR_PATH_NOT_FOUND
	}
	return false
}

func asErrno(err error, target *syscall.Errno) bool {
	for err != nil {
		if e, ok := err.(syscall.Errno); ok {
			*target = e
			return true
		}
		type unwrapper interface{ Unwrap() error }
		u, ok := err.(unwrapper)
		if !ok {
			return false
		}
		err = u.Unwrap()
	}
	return false
}
