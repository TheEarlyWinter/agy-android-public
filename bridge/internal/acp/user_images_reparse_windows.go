//go:build windows

package acp

import "syscall"

// fileAttributeReparsePointUserImage marks a symlink, junction or mount
// point. filepath.EvalSymlinks does not resolve NTFS junctions on Windows,
// so the attribute (the same signal artifacts.Resolve relies on) is the
// reliable refusal signal here.
const fileAttributeReparsePointUserImage = 0x400

func isUserImageReparsePoint(p string) bool {
	ptr, err := syscall.UTF16PtrFromString(p)
	if err != nil {
		return true // unrepresentable path: treat as unsafe
	}
	attrs, err := syscall.GetFileAttributes(ptr)
	if err != nil {
		return false // missing: the stat that follows reports it
	}
	return attrs&fileAttributeReparsePointUserImage != 0
}
