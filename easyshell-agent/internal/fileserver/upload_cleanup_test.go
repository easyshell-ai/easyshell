package fileserver

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/config"
)

func TestCleanupUploadsRemovesAbandonedSessions(t *testing.T) {
	root := t.TempDir()
	sc, err := NewSecurityConfig(&config.FileConfig{Root: root, Enabled: true, MaxSizeMB: 10})
	if err != nil {
		t.Fatal(err)
	}
	h := NewHandler(sc)
	c := &resultCollector{}
	uploadStart(t, h, c, "old", "out.txt", 1, 2)
	if !c.last(t).Success {
		t.Fatal("upload start failed")
	}
	state := h.uploads["old"]
	path := filepath.Join(root, state.tempName)
	state.lastActivity = time.Now().Add(-11 * time.Minute)

	h.cleanupUploads(time.Now(), 10*time.Minute)

	if _, ok := h.uploads["old"]; ok {
		t.Fatal("abandoned session must be removed")
	}
	if _, err := os.Stat(path); !os.IsNotExist(err) {
		t.Fatalf("temp file still exists: %v", err)
	}
}

func TestCleanupStaleTempFilesRecursesIntoSubdirectories(t *testing.T) {
	root := t.TempDir()
	sc, err := NewSecurityConfig(&config.FileConfig{Root: root, Enabled: true, MaxSizeMB: 10})
	if err != nil {
		t.Fatal(err)
	}
	h := NewHandler(sc)
	sub := filepath.Join(root, "nested", "deeper")
	if err := os.MkdirAll(sub, 0o755); err != nil {
		t.Fatal(err)
	}
	oldPath := filepath.Join(sub, ".easyshell_upload_old")
	recentPath := filepath.Join(sub, ".easyshell_upload_recent")
	for _, path := range []string{oldPath, recentPath} {
		if err := os.WriteFile(path, []byte("partial"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	old := time.Now().Add(-2 * time.Hour)
	if err := os.Chtimes(oldPath, old, old); err != nil {
		t.Fatal(err)
	}

	h.CleanupStaleTempFiles()

	if _, err := os.Stat(oldPath); !os.IsNotExist(err) {
		t.Fatalf("old nested temp file still exists: %v", err)
	}
	if _, err := os.Stat(recentPath); err != nil {
		t.Fatalf("recent temp file must be kept: %v", err)
	}
}
