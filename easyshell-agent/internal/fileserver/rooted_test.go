//go:build unix

package fileserver

import (
	"encoding/base64"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"testing"
)

func TestRootedFileLifecycle(t *testing.T) {
	for _, mode := range []string{"dedicated", "system"} {
		t.Run(mode, func(t *testing.T) {
			root := t.TempDir()
			mount := "/"
			sc := newConfig(t, root, false)
			if mode == "system" {
				sc = newConfig(t, "/", true)
				sc.WhitelistPaths = []string{root}
				mount = root
			}
			h := NewHandler(sc)
			request := func(msg map[string]any) any {
				t.Helper()
				msg["requestId"] = "op"
				var response any
				h.HandleMessage(mustJSON(t, msg), func(v any) { response = v })
				if result, ok := response.(FileOperationResult); ok && !result.Success {
					t.Fatalf("%v: %+v", msg, result)
				}
				return response
			}

			parent := filepath.Join(mount, "work")
			folder := filepath.Join(parent, "nested")
			request(map[string]any{"type": "file_mkdir", "path": folder})
			name := `π: draft\notes + %.txt`
			source := filepath.Join(folder, name)
			c := &resultCollector{}
			data := []byte("file manager fixture")
			uploadStart(t, h, c, "upload", source, int64(len(data)), 2)
			if result := c.last(t); !result.Success {
				t.Fatalf("start: %+v", result)
			}
			uploadChunk(t, h, c, "upload", 0, data, true, shaHex(data), shaHex(data))
			if result := c.last(t); !result.Success {
				t.Fatalf("commit: %+v", result)
			}
			info, err := os.Stat(filepath.Join(root, "work", "nested", name))
			if err != nil || info.Mode().Perm() != 0o600 {
				t.Fatalf("upload metadata: %v, %v", info, err)
			}
			list := request(map[string]any{"type": "file_list", "path": folder}).(FileListResponse)
			if list.Path != folder || len(list.Entries) != 1 || list.Entries[0].Name != name {
				t.Fatalf("listing: %+v", list)
			}
			dest := filepath.Join(parent, "moved.txt")
			request(map[string]any{"type": "file_rename", "oldPath": source, "newPath": dest})
			final := filepath.Join(parent, "final.txt")
			request(map[string]any{"type": "file_rename", "oldPath": dest, "newPath": final})
			chunk := request(map[string]any{"type": "file_download", "path": final}).(FileDownloadChunk)
			if !chunk.Final || chunk.TotalSize != int64(len(data)) || chunk.Data != base64.StdEncoding.EncodeToString(data) {
				t.Fatalf("download: %+v", chunk)
			}
			request(map[string]any{"type": "file_delete", "path": parent})
			entries, err := os.ReadDir(root)
			if err != nil || len(entries) != 0 {
				t.Fatalf("after delete: %v, %v", entries, err)
			}
		})
	}
}

func TestRootedUploadRequiresOriginalDirectory(t *testing.T) {
	root := t.TempDir()
	dir := filepath.Join(root, "work")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	h := NewHandler(newConfig(t, root, false))
	c := &resultCollector{}
	uploadStart(t, h, c, "r", "/work/notes", 0, 2)
	if !c.last(t).Success {
		t.Fatal("upload start failed")
	}
	if err := os.Rename(dir, filepath.Join(root, "archived")); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	uploadChunk(t, h, c, "r", 0, nil, true, shaHex(nil), shaHex(nil))
	if result := c.last(t); result.Success || result.ErrorCode != "FILE_UNSAFE_PATH" {
		t.Fatalf("changed directory: %+v", result)
	}
	for _, folder := range []string{"work", "archived"} {
		if _, err := os.Stat(filepath.Join(root, folder, "notes")); !errors.Is(err, fs.ErrNotExist) {
			t.Fatalf("unexpected commit in %s: %v", folder, err)
		}
	}
	assertNoTempFiles(t, root)
}

func TestFileRootIsListableButNotMutable(t *testing.T) {
	root := t.TempDir()
	h := NewHandler(newConfig(t, root, false))
	h.HandleMessage(mustJSON(t, map[string]any{"type": "file_list", "path": "/"}), func(v any) {
		if result, ok := v.(FileListResponse); !ok || !result.Success {
			t.Fatalf("root listing: %+v", v)
		}
	})
	for _, msg := range []map[string]any{
		{"type": "file_delete", "path": "/"},
		{"type": "file_rename", "oldPath": ".", "newPath": "/new"},
		{"type": "file_upload_start", "path": "/", "size": 0},
	} {
		msg["requestId"] = "r"
		c := &resultCollector{}
		h.HandleMessage(mustJSON(t, msg), c.send)
		if result := c.last(t); result.Success || result.ErrorCode != "ACCESS_DENIED" {
			t.Fatalf("%v: %+v", msg, result)
		}
	}
	if entries, err := os.ReadDir(root); err != nil || len(entries) != 0 {
		t.Fatalf("root changed: %v, %v", entries, err)
	}
}
