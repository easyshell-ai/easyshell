package fileserver

import (
	"bytes"
	"fmt"
	"io"
	"testing"
)

type shortReadReader struct {
	data []byte
	pos  int
	max  int
}

func (r *shortReadReader) Read(p []byte) (int, error) {
	if r.pos >= len(r.data) {
		return 0, io.EOF
	}
	limit := r.max
	if limit > len(p) {
		limit = len(p)
	}
	if remaining := len(r.data) - r.pos; limit > remaining {
		limit = remaining
	}
	n := copy(p[:limit], r.data[r.pos:r.pos+limit])
	r.pos += n
	return n, nil
}

func collectDownload(t *testing.T, content []byte, readMax int) ([]byte, []bool) {
	t.Helper()
	var got bytes.Buffer
	var finals []bool
	err := streamDownloadChunks(&shortReadReader{data: content, max: readMax}, int64(len(content)), func(_ int, data []byte, final bool) {
		got.Write(data)
		finals = append(finals, final)
	})
	if err != nil {
		t.Fatalf("streamDownloadChunks() error = %v", err)
	}
	return got.Bytes(), finals
}

func TestStreamDownloadChunksHandlesShortReadsAndBoundaries(t *testing.T) {
	content := bytes.Repeat([]byte("0123456789abcdef"), ChunkSize/8+128)
	for _, size := range []int{0, 1, ChunkSize - 1, ChunkSize, ChunkSize + 1, len(content)} {
		t.Run(fmt.Sprintf("size_%d", size), func(t *testing.T) {
			got, finals := collectDownload(t, content[:size], 1000)
			if !bytes.Equal(got, content[:size]) {
				t.Fatalf("downloaded %d bytes, want %d", len(got), size)
			}
			if len(finals) == 0 || !finals[len(finals)-1] {
				t.Fatalf("last chunk is not final: %v", finals)
			}
			for i, final := range finals[:len(finals)-1] {
				if final {
					t.Fatalf("chunk %d marked final before EOF", i)
				}
			}
		})
	}
}

func TestStreamDownloadChunksRejectsSizeChange(t *testing.T) {
	content := []byte("short")
	err := streamDownloadChunks(&shortReadReader{data: content, max: 2}, int64(len(content)+1), func(int, []byte, bool) {})
	if err == nil {
		t.Fatal("expected an error for a file that changed size during download")
	}
}
