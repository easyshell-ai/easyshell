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
