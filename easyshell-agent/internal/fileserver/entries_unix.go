//go:build unix

package fileserver

import (
	"os"

	"golang.org/x/sys/unix"
)

// Root.Open follows links within the root. Open only the checked leaf and
// avoid waiting for a writer if a special file appears during the lookup.
func openEntry(dir *os.Root, name string) (*os.File, error) {
	parent, err := dir.Open(".")
	if err != nil {
		return nil, err
	}
	defer parent.Close()
	fd, err := unix.Openat(int(parent.Fd()), name, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	return os.NewFile(uintptr(fd), name), nil
}

// Root.Rename accepts only one root. Use the two pinned parent descriptors
// for cross-directory moves instead of resolving either parent a second time.
func renameBetween(from *os.Root, oldName string, to *os.Root, newName string) error {
	src, err := from.Open(".")
	if err != nil {
		return err
	}
	defer src.Close()
	dst, err := to.Open(".")
	if err != nil {
		return err
	}
	defer dst.Close()
	return unix.Renameat(int(src.Fd()), oldName, int(dst.Fd()), newName)
}
