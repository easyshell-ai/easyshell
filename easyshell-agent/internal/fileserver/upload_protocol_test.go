package fileserver

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/config"
)

type resultCollector struct {
	mu      sync.Mutex
	results []FileOperationResult
}

func (c *resultCollector) send(value interface{}) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.results = append(c.results, value.(FileOperationResult))
}

func (c *resultCollector) last(t *testing.T) FileOperationResult {
	t.Helper()
	c.mu.Lock()
	defer c.mu.Unlock()
	if len(c.results) == 0 {
		t.Fatal("no result was sent")
	}
	return c.results[len(c.results)-1]
}

func (c *resultCollector) reset() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.results = nil
}

func shaHex(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func mustJSON(t *testing.T, value map[string]interface{}) []byte {
	t.Helper()
	data, err := json.Marshal(value)
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func uploadStart(t *testing.T, h *Handler, c *resultCollector, reqID, path string, size int64, protocol int) {
	t.Helper()
	msg := map[string]interface{}{
		"type": "file_upload_start", "requestId": reqID, "path": path, "size": size,
	}
	if protocol > 0 {
		msg["protocol"] = protocol
	}
	h.HandleMessage(mustJSON(t, msg), c.send)
}

func uploadChunk(t *testing.T, h *Handler, c *resultCollector, reqID string, index int, data []byte, final bool, chunkHash, fileHash string) {
	t.Helper()
	msg := map[string]interface{}{
		"type": "file_upload_chunk", "requestId": reqID, "index": index,
		"data": base64.StdEncoding.EncodeToString(data), "final": final,
	}
	if chunkHash != "" {
		msg["sha256"] = chunkHash
	}
	if fileHash != "" {
		msg["fileSha256"] = fileHash
	}
	h.HandleMessage(mustJSON(t, msg), c.send)
}

func assertNoTempFiles(t *testing.T, root string) {
	t.Helper()
	err := filepath.Walk(root, func(path string, info os.FileInfo, err error) error {
		if err != nil {
			return nil
		}
		if !info.IsDir() && strings.HasPrefix(filepath.Base(path), ".easyshell_upload_") {
			t.Errorf("leftover upload temp file: %s", path)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
}

func TestUploadProtocol2SignalsSupport(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}

	uploadStart(t, h, c, "r1", "out.txt", 0, 2)
	result := c.last(t)
	if !result.Success || result.UploadProtocol != 2 {
		t.Fatalf("expected protocol 2 confirmation, got %#v", result)
	}

	c.reset()
	uploadStart(t, h, c, "legacy", "old.txt", 0, 0)
	if c.last(t).UploadProtocol != 0 {
		t.Fatal("legacy upload must not advertise protocol 2")
	}
}

func TestUploadChunkReplaySameBytesIsIdempotent(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}
	first := []byte("hello ")
	second := []byte("world")
	whole := append(append([]byte{}, first...), second...)

	uploadStart(t, h, c, "r1", "out.txt", int64(len(whole)), 2)
	if !c.last(t).Success {
		t.Fatalf("start failed: %#v", c.last(t))
	}

	uploadChunk(t, h, c, "r1", 0, first, false, shaHex(first), "")
	if r := c.last(t); !r.Success || r.Index == nil || *r.Index != 0 {
		t.Fatalf("first chunk failed: %#v", r)
	}

	// The acknowledgement was lost and the server retransmits the same index.
	uploadChunk(t, h, c, "r1", 0, first, false, shaHex(first), "")
	if r := c.last(t); !r.Success || r.Index == nil || *r.Index != 0 {
		t.Fatalf("replayed chunk must be confirmed: %#v", r)
	}

	uploadChunk(t, h, c, "r1", 1, second, true, shaHex(second), shaHex(whole))
	if r := c.last(t); !r.Success {
		t.Fatalf("final chunk failed: %#v", r)
	}

	data, err := os.ReadFile(filepath.Join(root, "out.txt"))
	if err != nil {
		t.Fatal(err)
	}
	if string(data) != string(whole) {
		t.Fatalf("file = %q, want %q (replay must not append twice)", data, whole)
	}
	assertNoTempFiles(t, root)
}

func TestUploadChunkReplayWithDifferentBytesIsRejected(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}
	first := []byte("hello ")

	uploadStart(t, h, c, "r1", "out.txt", 10, 2)
	uploadChunk(t, h, c, "r1", 0, first, false, shaHex(first), "")
	uploadChunk(t, h, c, "r1", 0, []byte("HELLO "), false, shaHex([]byte("HELLO ")), "")

	result := c.last(t)
	if result.Success {
		t.Fatal("replay with different bytes must be rejected")
	}
	if _, ok := h.uploads["r1"]; ok {
		t.Fatal("failed session must be removed")
	}
	if _, err := os.Stat(filepath.Join(root, "out.txt")); !os.IsNotExist(err) {
		t.Fatalf("destination must not exist: %v", err)
	}
	assertNoTempFiles(t, root)
}

func TestUploadOutOfOrderChunkIsRejected(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}

	uploadStart(t, h, c, "r1", "out.txt", 8, 2)
	uploadChunk(t, h, c, "r1", 1, []byte("world"), true, shaHex([]byte("world")), shaHex([]byte("helloworld")))

	if c.last(t).Success {
		t.Fatal("out-of-order chunk must be rejected")
	}
	assertNoTempFiles(t, root)
}

func TestUploadFinalLengthMismatchIsRejected(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}
	data := []byte("short")

	uploadStart(t, h, c, "r1", "out.txt", 10, 2)
	uploadChunk(t, h, c, "r1", 0, data, true, shaHex(data), shaHex(data))

	if c.last(t).Success {
		t.Fatal("final commit with fewer bytes than declared must fail")
	}
	if _, err := os.Stat(filepath.Join(root, "out.txt")); !os.IsNotExist(err) {
		t.Fatalf("destination must not exist: %v", err)
	}
	assertNoTempFiles(t, root)
}

func TestUploadZeroByteFileSucceeds(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}
	emptyHash := shaHex(nil)

	uploadStart(t, h, c, "r1", "empty.txt", 0, 2)
	uploadChunk(t, h, c, "r1", 0, nil, true, emptyHash, emptyHash)

	if r := c.last(t); !r.Success {
		t.Fatalf("zero byte upload failed: %#v", r)
	}
	info, err := os.Stat(filepath.Join(root, "empty.txt"))
	if err != nil {
		t.Fatal(err)
	}
	if info.Size() != 0 {
		t.Fatalf("expected an empty file, got %d bytes", info.Size())
	}
}

func TestUploadFinalLengthMismatchLegacyIsRejected(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}
	data := []byte("short")

	// Legacy servers do not send a protocol; the length check must still hold.
	uploadStart(t, h, c, "r1", "out.txt", 10, 0)
	uploadChunk(t, h, c, "r1", 0, data, true, "", "")

	if c.last(t).Success {
		t.Fatal("legacy final commit with fewer bytes than declared must fail")
	}
	assertNoTempFiles(t, root)
}

func TestUploadFinalChunkResendReturnsOriginalReceipt(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}
	data := []byte("once only")

	uploadStart(t, h, c, "r1", "out.txt", int64(len(data)), 2)
	uploadChunk(t, h, c, "r1", 0, data, true, shaHex(data), shaHex(data))
	first := c.last(t)
	if !first.Success {
		t.Fatalf("commit failed: %#v", first)
	}

	// The final acknowledgement was lost; the server resends the final chunk.
	uploadChunk(t, h, c, "r1", 0, data, true, shaHex(data), shaHex(data))
	resend := c.last(t)
	if !resend.Success || resend.Error != "" {
		t.Fatalf("resend must return the original success, got %#v", resend)
	}
	if resend.Index == nil || *resend.Index != 0 {
		t.Fatalf("receipt must carry the original index: %#v", resend)
	}

	content, err := os.ReadFile(filepath.Join(root, "out.txt"))
	if err != nil {
		t.Fatal(err)
	}
	if string(content) != string(data) {
		t.Fatalf("file = %q, want %q", content, data)
	}
	assertNoTempFiles(t, root)
}

func TestUploadCommitRejectsSymlinkedParent(t *testing.T) {
	root := t.TempDir()
	outside := t.TempDir()
	dir := filepath.Join(root, "dir")
	if err := os.Mkdir(dir, 0o755); err != nil {
		t.Fatal(err)
	}

	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}
	uploadStart(t, h, c, "r1", "dir/file.txt", 4, 2)
	if !c.last(t).Success {
		t.Fatalf("start failed: %#v", c.last(t))
	}

	// Between upload_start and the final chunk the parent directory is replaced by a
	// symlink to an unrelated location.
	moved := filepath.Join(root, "dir.bak")
	if err := os.Rename(dir, moved); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, dir); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}

	data := []byte("test")
	uploadChunk(t, h, c, "r1", 0, data, true, shaHex(data), shaHex(data))

	if c.last(t).Success {
		t.Fatal("commit through a replacement symlink must be rejected")
	}
	if _, err := os.Stat(filepath.Join(outside, "file.txt")); !os.IsNotExist(err) {
		t.Fatalf("file escaped the root: %v", err)
	}
}

func TestUploadWhitelistAppliesToWriteTargets(t *testing.T) {
	root := t.TempDir()
	allowed := filepath.Join(root, "allowed")
	if err := os.Mkdir(allowed, 0o755); err != nil {
		t.Fatal(err)
	}
	sc, err := NewSecurityConfig(&config.FileConfig{
		Enabled: true, Root: root, MaxSizeMB: 10,
		Whitelist: []string{allowed},
	})
	if err != nil {
		t.Fatal(err)
	}
	h := NewHandler(sc)
	c := &resultCollector{}

	uploadStart(t, h, c, "r1", "outside.txt", 4, 2)
	if c.last(t).Success {
		t.Fatal("upload outside the whitelist must be rejected")
	}

	mkdir, _ := json.Marshal(map[string]interface{}{
		"type": "file_mkdir", "requestId": "m1", "path": "outside-dir",
	})
	h.HandleMessage(mkdir, c.send)
	if c.last(t).Success {
		t.Fatal("mkdir outside the whitelist must be rejected")
	}
	if _, err := os.Stat(filepath.Join(root, "outside-dir")); !os.IsNotExist(err) {
		t.Fatalf("mkdir escaped the whitelist: %v", err)
	}

	if err := os.WriteFile(filepath.Join(allowed, "inside.txt"), []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	rename, _ := json.Marshal(map[string]interface{}{
		"type": "file_rename", "requestId": "n1",
		"oldPath": "allowed/inside.txt", "newPath": "outside.txt",
	})
	h.HandleMessage(rename, c.send)
	if c.last(t).Success {
		t.Fatal("rename onto a path outside the whitelist must be rejected")
	}

	// A read inside the whitelist still works.
	inside, err := sc.ValidatePath("/allowed/inside.txt")
	if err != nil {
		t.Fatalf("whitelisted read rejected: %v", err)
	}
	if inside != filepath.Join(allowed, "inside.txt") {
		t.Fatalf("unexpected resolved path: %s", inside)
	}
}

func TestCleanupUploadsDoesNotTakeStateLockWhileHoldingUploadsLock(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	tempPath := filepath.Join(root, ".easyshell_upload_deadlock")
	file, err := os.Create(tempPath)
	if err != nil {
		t.Fatal(err)
	}
	state := &uploadState{
		file: file, tempPath: tempPath, phase: uploadReceiving,
		lastActivity: time.Now().Add(-time.Hour),
	}
	h.uploads["u1"] = state

	state.mu.Lock()

	cleanupDone := make(chan struct{})
	go func() {
		h.cleanupUploads(time.Now(), 10*time.Minute)
		close(cleanupDone)
	}()

	// Give the reaper time to block on state.mu. If it is holding uploadsMu while waiting,
	// this unlink (what the chunk failure path does under state.mu) can never proceed.
	time.Sleep(100 * time.Millisecond)
	removeDone := make(chan struct{})
	go func() {
		h.removeUpload("u1", state)
		close(removeDone)
	}()

	select {
	case <-removeDone:
	case <-time.After(2 * time.Second):
		state.mu.Unlock()
		t.Fatal("removeUpload blocked: cleanupUploads holds uploadsMu while waiting for state.mu")
	}

	state.mu.Unlock()
	select {
	case <-cleanupDone:
	case <-time.After(2 * time.Second):
		t.Fatal("cleanupUploads did not finish")
	}
}
