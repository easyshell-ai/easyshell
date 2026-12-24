package fileserver

import (
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
)

// Root confines lookups to its tree, but follows relative symlinks inside it.
// Pin each directory separately and verify the opened identity against Lstat
// before using it, so a link cannot redirect an operation past a path rule.
func checkedDirectory(dir *os.Root, expected os.FileInfo) (*os.Root, error) {
	actual, err := dir.Stat(".")
	if err == nil && !os.SameFile(expected, actual) {
		err = ErrSymlinkTraversal
	}
	if err != nil {
		dir.Close()
		return nil, err
	}
	return dir, nil
}

func childDirectory(parent *os.Root, name string) (*os.Root, error) {
	info, err := parent.Lstat(name)
	if err != nil {
		return nil, err
	}
	if info.Mode()&os.ModeSymlink != 0 {
		return nil, ErrSymlinkTraversal
	}
	if !info.IsDir() {
		return nil, fs.ErrInvalid
	}
	child, err := parent.OpenRoot(name)
	if err != nil {
		return nil, err
	}
	return checkedDirectory(child, info)
}

func (sc *SecurityConfig) openDirectory(path string, create bool) (*os.Root, error) {
	local, err := filepath.Rel(sc.RootPath, path)
	if err != nil || !filepath.IsLocal(local) {
		return nil, ErrPathTraversal
	}
	dir, err := os.OpenRoot(sc.RootPath)
	if err != nil {
		return nil, err
	}
	dir, err = checkedDirectory(dir, sc.rootInfo)
	if err != nil || local == "." {
		return dir, err
	}
	for name := range strings.SplitSeq(local, string(filepath.Separator)) {
		child, err := childDirectory(dir, name)
		if create && errors.Is(err, fs.ErrNotExist) {
			child, err = sc.createDirectory(dir, name)
		}
		dir.Close()
		if err != nil {
			return nil, err
		}
		dir = child
	}
	return dir, nil
}

func (sc *SecurityConfig) createDirectory(dir *os.Root, name string) (*os.Root, error) {
	// Check every missing prefix before creating it, even if the nearest
	// existing ancestor changed since the request was validated.
	if err := sc.checkResolved(dir.Name()); err != nil {
		return nil, err
	}
	if err := sc.checkResolved(filepath.Join(dir.Name(), name)); err != nil {
		return nil, err
	}
	if err := dir.Mkdir(name, 0o755); err != nil && !errors.Is(err, fs.ErrExist) {
		return nil, err
	}
	return childDirectory(dir, name)
}

// Only a single local entry may be mutated. In particular, the configured
// root is a valid listing or mkdir target, never a rename or delete operand.
func (sc *SecurityConfig) openParent(path string) (*os.Root, string, error) {
	name := filepath.Base(path)
	if path == sc.RootPath || name == "." || !filepath.IsLocal(name) {
		return nil, "", ErrAccessDenied
	}
	dir, err := sc.openDirectory(filepath.Dir(path), false)
	if err != nil {
		return nil, "", err
	}
	info, err := dir.Lstat(name)
	if err == nil && info.Mode()&os.ModeSymlink != 0 {
		err = ErrSymlinkTraversal
	}
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		dir.Close()
		return nil, "", err
	}
	return dir, name, nil
}

func (sc *SecurityConfig) openDownload(path string) (*os.File, os.FileInfo, error) {
	dir, name, err := sc.openParent(path)
	if err != nil {
		return nil, nil, err
	}
	defer dir.Close()
	expected, err := dir.Lstat(name)
	if err != nil {
		return nil, nil, err
	}
	if !expected.Mode().IsRegular() {
		return nil, nil, fs.ErrInvalid
	}
	file, err := openEntry(dir, name)
	if err != nil {
		return nil, nil, err
	}
	info, err := file.Stat()
	if err == nil && !os.SameFile(info, expected) {
		err = ErrSymlinkTraversal
	}
	if err != nil {
		file.Close()
		return nil, nil, err
	}
	return file, info, nil
}

func sameDirectory(first, second *os.Root) error {
	a, err := first.Stat(".")
	if err != nil {
		return err
	}
	b, err := second.Stat(".")
	if err != nil {
		return err
	}
	if !os.SameFile(a, b) {
		return ErrUnsafePath
	}
	return nil
}

func (sc *SecurityConfig) rename(oldPath, newPath string) error {
	from, oldName, err := sc.openParent(oldPath)
	if err != nil {
		return err
	}
	defer from.Close()
	to, newName, err := sc.openParent(newPath)
	if err != nil {
		return err
	}
	defer to.Close()
	if filepath.Dir(oldPath) == filepath.Dir(newPath) {
		if err := sameDirectory(from, to); err != nil {
			return err
		}
		return from.Rename(oldName, newName)
	}
	// Match os.Rename's refusal to replace an existing directory.
	if info, err := to.Lstat(newName); err == nil && info.IsDir() {
		return fs.ErrExist
	}
	return renameBetween(from, oldName, to, newName)
}
