package client

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestAgentTokenFileRoundTripIsPrivate(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state", "agent-token")
	token := strings.Repeat("a", 40) + ".payload.signature"
	if err := SaveAgentToken(path, token); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0600 {
		t.Fatalf("token file mode = %04o, want 0600", info.Mode().Perm())
	}
	got, err := LoadAgentToken(path)
	if err != nil || got != token {
		t.Fatalf("LoadAgentToken = %q, %v", got, err)
	}

	// Replacement must also end up 0600 and leave no temporary file behind.
	if err := os.Chmod(path, 0644); err != nil {
		t.Fatal(err)
	}
	if err := SaveAgentToken(path, "second-token"); err != nil {
		t.Fatal(err)
	}
	info, err = os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0600 {
		t.Fatalf("replaced token file mode = %04o, want 0600", info.Mode().Perm())
	}
	entries, err := os.ReadDir(filepath.Dir(path))
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != 1 || entries[0].Name() != "agent-token" {
		t.Fatalf("unexpected token directory entries: %v", entries)
	}
}

func TestAgentTokenFileMissingAndUnsafe(t *testing.T) {
	dir := t.TempDir()
	missing := filepath.Join(dir, "missing")
	if token, err := LoadAgentToken(missing); err != nil || token != "" {
		t.Fatalf("missing token = %q, %v", token, err)
	}

	worldReadable := filepath.Join(dir, "world")
	if err := os.WriteFile(worldReadable, []byte("token"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(worldReadable, 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := LoadAgentToken(worldReadable); err == nil {
		t.Fatal("world-readable token file accepted")
	}

	target := filepath.Join(dir, "target")
	if err := os.WriteFile(target, []byte("token"), 0600); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(dir, "link")
	if err := os.Symlink(target, link); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}
	if _, err := LoadAgentToken(link); err == nil {
		t.Fatal("symlinked token file accepted")
	}

	if _, err := LoadAgentToken(dir); err == nil {
		t.Fatal("directory accepted as token file")
	}
}

func TestRemoveTokenFileIsIdempotent(t *testing.T) {
	path := filepath.Join(t.TempDir(), "bootstrap")
	if err := os.WriteFile(path, []byte("token"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := RemoveTokenFile(path); err != nil {
		t.Fatal(err)
	}
	if err := RemoveTokenFile(path); err != nil {
		t.Fatalf("removing a missing token file must be a no-op: %v", err)
	}
}
