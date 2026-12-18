package fileserver

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/config"
)

func TestUploadChunkResponseCarriesIndex(t *testing.T) {
	root := t.TempDir()
	sc, err := NewSecurityConfig(&config.FileConfig{Root: root, Enabled: true, MaxSizeMB: 10})
	if err != nil {
		t.Fatal(err)
	}
	h := NewHandler(sc)
	var results []FileOperationResult
	send := func(value interface{}) {
		results = append(results, value.(FileOperationResult))
	}
	start, _ := json.Marshal(map[string]interface{}{
		"type": "file_upload_start", "requestId": "r1", "path": "out.txt", "size": 4,
	})
	h.HandleMessage(start, send)
	chunk, _ := json.Marshal(map[string]interface{}{
		"type": "file_upload_chunk", "requestId": "r1", "index": 0,
		"data": "dGVzdA==", "final": true,
	})
	h.HandleMessage(chunk, send)

	if len(results) != 2 || results[1].Index == nil || *results[1].Index != 0 {
		t.Fatalf("chunk response must carry index 0: %#v", results)
	}
	if data, err := os.ReadFile(filepath.Join(root, "out.txt")); err != nil || string(data) != "test" {
		t.Fatalf("uploaded file = %q, %v", data, err)
	}
}

func TestUploadCommitFailureKeepsIndexAndHidesSandbox(t *testing.T) {
	root := t.TempDir()
	config := newConfig(t, root, false)
	h := NewHandler(config)
	collector := &resultCollector{}
	uploadStart(t, h, collector, "r", "out", 2, 2)
	part := []byte{1}
	uploadChunk(t, h, collector, "r", 0, part, false, shaHex(part), "")
	if !collector.last(t).Success {
		t.Fatal("first chunk failed")
	}
	config.ReadOnly = true
	uploadChunk(t, h, collector, "r", 1, part, true, shaHex(part), shaHex([]byte{1, 1}))
	result := collector.last(t)
	if result.Success || result.Index == nil || *result.Index != 1 || result.ErrorCode != "ACCESS_DENIED" || result.Error != "access denied" {
		t.Fatalf("unexpected failure: %+v", result)
	}
	assertNoTempFiles(t, root)
}

func TestUploadReceiptRequiresExactFinalReplay(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}
	part, other := []byte("b"), []byte("c")
	chunkSHA, fileSHA := shaHex(part), shaHex([]byte("ab"))
	uploadStart(t, h, c, "r", "out", 2, 2)
	uploadChunk(t, h, c, "r", 0, []byte("a"), false, shaHex([]byte("a")), "")
	uploadChunk(t, h, c, "r", 1, part, true, chunkSHA, fileSHA)
	if !c.last(t).Success {
		t.Fatal("commit failed")
	}
	for _, test := range []struct {
		index int
		data  []byte
		final bool
		chunk string
		file  string
	}{
		{0, part, true, chunkSHA, fileSHA},
		{1, other, true, chunkSHA, fileSHA},
		{1, other, true, shaHex(other), fileSHA},
		{1, part, false, chunkSHA, fileSHA},
		{1, part, true, shaHex(other), fileSHA},
		{1, part, true, chunkSHA, shaHex(other)},
		{1, part, true, "", fileSHA},
		{1, part, true, chunkSHA, ""},
	} {
		c.reset()
		uploadChunk(t, h, c, "r", test.index, test.data, test.final, test.chunk, test.file)
		if result := c.last(t); result.Success || result.ErrorCode != "FILE_OPERATION_FAILED" || result.Index == nil || *result.Index != test.index {
			t.Fatalf("unexpected replay result for %+v: %+v", test, result)
		}
	}
	uploadStart(t, h, c, "r", "other", 1, 2)
	if c.last(t).Success {
		t.Fatal("a new upload must not inherit a live receipt")
	}
	uploadChunk(t, h, c, "r", 1, part, true, chunkSHA, fileSHA)
	if result := c.last(t); !result.Success || result.Index == nil || *result.Index != 1 {
		t.Fatalf("lost the valid receipt: %+v", result)
	}
	if data, err := os.ReadFile(filepath.Join(root, "out")); err != nil || string(data) != "ab" {
		t.Fatalf("destination changed: %q, %v", data, err)
	}
	assertNoTempFiles(t, root)
}

func TestUploadReplayCannotPromoteNonfinalChunk(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}
	part := []byte("a")
	uploadStart(t, h, c, "r", "out", 1, 2)
	uploadChunk(t, h, c, "r", 0, part, false, shaHex(part), "")
	if !c.last(t).Success {
		t.Fatal("first chunk failed")
	}
	uploadChunk(t, h, c, "r", 0, part, true, shaHex(part), shaHex(part))
	if c.last(t).Success {
		t.Fatal("replayed nonfinal chunk acknowledged as committed")
	}
	if _, err := os.Stat(filepath.Join(root, "out")); !os.IsNotExist(err) {
		t.Fatalf("unexpected destination: %v", err)
	}
	assertNoTempFiles(t, root)
}

func TestUploadEmptyReceiptRequiresExplicitIndexAndData(t *testing.T) {
	h := NewHandler(newConfig(t, t.TempDir(), false))
	c := &resultCollector{}
	empty := shaHex(nil)
	uploadStart(t, h, c, "r", "empty", 0, 2)
	uploadChunk(t, h, c, "r", 0, nil, true, empty, empty)
	if !c.last(t).Success {
		t.Fatal("empty commit failed")
	}
	for _, field := range []string{"index", "data", "final"} {
		msg := map[string]interface{}{
			"type": "file_upload_chunk", "requestId": "r", "index": 0, "data": "",
			"final": true, "sha256": empty, "fileSha256": empty,
		}
		delete(msg, field)
		h.HandleMessage(mustJSON(t, msg), c.send)
		if c.last(t).Success {
			t.Fatalf("receipt accepted without %s", field)
		}
	}
	uploadChunk(t, h, c, "r", 0, nil, true, empty, empty)
	if !c.last(t).Success {
		t.Fatal("exact empty replay rejected")
	}
}
