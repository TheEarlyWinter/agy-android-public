//go:build windows

package acp

import (
	"fmt"
	"os"
	"syscall"
)

// fileIdentityKey identifies an open file by volume serial + file index
// (audit A03). os.Stat's Win32FileAttributeData carries neither, which
// makes os.SameFile report distinct files as the same one on Windows;
// GetFileInformationByHandle on the open handle is the reliable identity.
func fileIdentityKey(f *os.File) (string, bool) {
	var info syscall.ByHandleFileInformation
	if err := syscall.GetFileInformationByHandle(syscall.Handle(f.Fd()), &info); err != nil {
		return "", false
	}
	return fmt.Sprintf("vol=%d,idx=%d-%d", info.VolumeSerialNumber,
		info.FileIndexHigh, info.FileIndexLow), true
}
