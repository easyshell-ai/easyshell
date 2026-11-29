package client

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

const maxAgentTokenFileBytes = 8 * 1024

// LoadAgentToken reads a private one-line token file. A missing file is not an
// error: a brand new agent legitimately has no persisted credential yet.
// Symlinks, non-regular files, group/world-readable files and oversized files
// are refused rather than silently trusted.
func LoadAgentToken(path string) (string, error) {
	if path == "" {
		return "", nil
	}
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		return "", nil
	}
	if err != nil {
		return "", fmt.Errorf("read token file: %w", err)
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return "", errors.New("token file must be a regular, non-symlink file")
	}
	if info.Mode().Perm()&0o077 != 0 {
		return "", fmt.Errorf("token file permissions %04o must be 0600", info.Mode().Perm())
	}
	if info.Size() > maxAgentTokenFileBytes {
		return "", errors.New("token file is too large")
	}

	f, err := os.Open(path)
	if err != nil {
		return "", fmt.Errorf("read token file: %w", err)
	}
	defer f.Close()

	opened, err := f.Stat()
	if err != nil {
		return "", fmt.Errorf("read token file: %w", err)
	}
	// os.Open follows symlinks; make sure the path was not swapped after Lstat.
	if !os.SameFile(info, opened) || !opened.Mode().IsRegular() {
		return "", errors.New("token file changed while opening")
	}
	if opened.Mode().Perm()&0o077 != 0 {
		return "", fmt.Errorf("token file permissions %04o must be 0600", opened.Mode().Perm())
	}

	data, err := io.ReadAll(io.LimitReader(f, maxAgentTokenFileBytes+1))
	if err != nil {
		return "", fmt.Errorf("read token file: %w", err)
	}
	if len(data) > maxAgentTokenFileBytes {
		return "", errors.New("token file is too large")
	}
	token := strings.TrimSpace(string(data))
	if strings.ContainsAny(token, "\x00\r\n") || strings.ContainsAny(token, " \t") {
		return "", errors.New("token file contains invalid characters")
	}
	return token, nil
}

// SaveAgentToken atomically replaces path with token using a 0600 temporary
// file in the same directory, then fsyncs it before rename. The parent
// directory is created with 0700 when missing.
func SaveAgentToken(path, token string) error {
	if path == "" {
		return errors.New("token file path is empty")
	}
	if token == "" {
		return errors.New("refusing to persist an empty agent token")
	}
	if len(token) > maxAgentTokenFileBytes || strings.ContainsAny(token, "\x00\r\n \t") {
		return errors.New("agent token contains invalid characters")
	}

	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return fmt.Errorf("create token directory: %w", err)
	}

	tmp, err := os.CreateTemp(dir, "."+filepath.Base(path)+".tmp-*")
	if err != nil {
		return fmt.Errorf("create token temporary file: %w", err)
	}
	tmpName := tmp.Name()
	defer func() { _ = os.Remove(tmpName) }()

	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("secure token temporary file: %w", err)
	}
	if _, err := tmp.WriteString(token); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("write token temporary file: %w", err)
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("sync token temporary file: %w", err)
	}
	if err := tmp.Close(); err != nil {
		return fmt.Errorf("close token temporary file: %w", err)
	}
	if err := os.Rename(tmpName, path); err != nil {
		return fmt.Errorf("replace token file: %w", err)
	}
	// Best effort: the credential is already durable; a directory fsync failure
	// only weakens crash durability, so it must not discard a valid token.
	if d, err := os.Open(dir); err == nil {
		_ = d.Sync()
		_ = d.Close()
	}
	return nil
}

// RemoveTokenFile removes one-time token material after it has been consumed.
// A missing file is success because another start may already have removed it.
func RemoveTokenFile(path string) error {
	if path == "" {
		return nil
	}
	if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	return nil
}
