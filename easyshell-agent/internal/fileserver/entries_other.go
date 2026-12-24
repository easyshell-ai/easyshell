//go:build !unix

package fileserver

import (
	"errors"
	"os"
)

func openEntry(dir *os.Root, name string) (*os.File, error) {
	return dir.Open(name)
}

func renameBetween(from *os.Root, oldName string, to *os.Root, newName string) error {
	return errors.ErrUnsupported
}
