package main

import (
	"os"
	"path/filepath"
	"syscall"
)

// No sharing. Windows releases this handle even if the demo crashes.
func lockDir(dir string) (*os.File, error) {
	path := filepath.Join(dir, "case.lock")
	name, err := syscall.UTF16PtrFromString(path)
	if err != nil {
		return nil, err
	}
	h, err := syscall.CreateFile(name, syscall.GENERIC_WRITE, 0, nil, syscall.OPEN_ALWAYS, syscall.FILE_ATTRIBUTE_NORMAL, 0)
	if err != nil {
		return nil, err
	}
	return os.NewFile(uintptr(h), path), nil
}
