package fileserver

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

// protectedPaths are top level directories that must never be deleted or renamed.
// The check is prefix based: "/etc/nginx" is protected just like "/etc" itself, which the
// previous exact-match map allowed through.
var protectedPaths = []string{
	"/", "/bin", "/sbin", "/etc",
	"/usr", "/var", "/lib", "/lib64",
	"/boot", "/proc", "/sys", "/dev",
	"/home", "/root", "/tmp", "/run",
	"/opt", "/srv", "/mnt", "/media",
}

// isProtectedPath reports whether a path may not be deleted or renamed.
//
// Two rules keep the file manager fully usable while making it impossible to destroy the
// host by accident:
//   - inside a dedicated file root (the default) nothing is protected, so the operator can
//     manage their own files freely;
//   - when the root is a system directory (explicit allow-system-root opt-in) only the
//     protected directories themselves are off limits ("/etc" cannot be removed), while
//     their contents stay manageable as before.
var protectedPathsSet = func() map[string]bool {
	set := make(map[string]bool, len(protectedPaths))
	for _, p := range protectedPaths {
		set[p] = true
	}
	return set
}()

func isProtectedPath(path string, root string) bool {
	clean := filepath.Clean(path)
	rootClean := filepath.Clean(root)

	if rootClean != "/" && (clean == rootClean || strings.HasPrefix(clean, rootClean+"/")) {
		return false
	}

	if systemRoots[rootClean] {
		return protectedPathsSet[clean]
	}

	for _, protected := range protectedPaths {
		if clean == protected || strings.HasPrefix(clean, protected+"/") {
			return true
		}
	}
	return false
}

type uploadState struct {
	mu           sync.Mutex
	file         *os.File
	tempPath     string
	destPath     string
	received     int64
	expected     int64
	lastActivity time.Time
}

type Handler struct {
	config    *SecurityConfig
	uploads   map[string]*uploadState
	uploadsMu sync.Mutex
}

const ChunkSize = 256 * 1024

func NewHandler(config *SecurityConfig) *Handler {
	return &Handler{
		config:  config,
		uploads: make(map[string]*uploadState),
	}
}

func (h *Handler) HandleMessage(data []byte, send func(interface{})) {
	var raw map[string]interface{}
	if err := json.Unmarshal(data, &raw); err != nil {
		slog.Error("failed to decode file message", "error", err)
		return
	}

	msgType, _ := raw["type"].(string)
	reqID, _ := raw["requestId"].(string)

	if !h.config.Enabled {
		send(FileOperationResult{
			Type:      "file_result",
			RequestID: reqID,
			Success:   false,
			Error:     "file server is disabled",
		})
		return
	}

	switch msgType {
	case "file_list":
		h.handleList(data, reqID, send)
	case "file_download":
		h.handleDownload(data, reqID, send)
	case "file_upload_start":
		h.handleUploadStart(data, reqID, send)
	case "file_upload_chunk":
		h.handleUploadChunk(data, reqID, send)
	case "file_mkdir":
		h.handleMkdir(data, reqID, send)
	case "file_delete":
		h.handleDelete(data, reqID, send)
	case "file_rename":
		h.handleRename(data, reqID, send)
	default:
		send(FileOperationResult{
			Type:      "file_result",
			RequestID: reqID,
			Success:   false,
			Error:     "unknown file operation type",
		})
	}
}

func (h *Handler) handleList(data []byte, reqID string, send func(interface{})) {
	var req FileListRequest
	if err := json.Unmarshal(data, &req); err != nil {
		h.sendError(reqID, "invalid list request", send)
		return
	}

	absPath, err := h.config.ValidatePath(req.Path)
	if err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}

	entries, err := os.ReadDir(absPath)
	if err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}

	var fileInfos []FileInfo
	for _, entry := range entries {
		if len(fileInfos) >= h.config.MaxListEntries {
			break
		}
		info, err := entry.Info()
		if err != nil {
			continue
		}
		fileInfos = append(fileInfos, FileInfo{
			Name:    info.Name(),
			IsDir:   info.IsDir(),
			Size:    info.Size(),
			Mode:    info.Mode().String(),
			ModTime: info.ModTime().UnixMilli(),
		})
	}

	sort.Slice(fileInfos, func(i, j int) bool {
		if fileInfos[i].IsDir != fileInfos[j].IsDir {
			return fileInfos[i].IsDir
		}
		return strings.ToLower(fileInfos[i].Name) < strings.ToLower(fileInfos[j].Name)
	})

	send(FileListResponse{
		Type:      "file_list_result",
		RequestID: reqID,
		Success:   true,
		Path:      req.Path,
		Entries:   fileInfos,
	})
}

func (h *Handler) handleDownload(data []byte, reqID string, send func(interface{})) {
	var req FileDownloadRequest
	if err := json.Unmarshal(data, &req); err != nil {
		h.sendError(reqID, "invalid download request", send)
		return
	}

	absPath, err := h.config.ValidatePath(req.Path)
	if err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}

	info, err := os.Stat(absPath)
	if err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}
	if info.IsDir() {
		h.sendError(reqID, "cannot download directory", send)
		return
	}
	if err := h.config.ValidateFileSize(info.Size()); err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}

	file, err := os.Open(absPath)
	if err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}
	defer file.Close()

	totalSize := info.Size()

	err = streamDownloadChunks(file, totalSize, func(i int, chunkData []byte, final bool) {
		chunk := FileDownloadChunk{
			Type:      "file_download_chunk",
			RequestID: reqID,
			Index:     i,
			Data:      base64.StdEncoding.EncodeToString(chunkData),
			Final:     final,
		}
		if i == 0 {
			chunk.TotalSize = totalSize
		}
		send(chunk)
	})
	if err != nil {
		h.sendError(reqID, "read error: "+err.Error(), send)
	}
}

// streamDownloadChunks emits every chunk from reader and marks only the true end of the
// file as Final. io.ReadFull avoids treating a short read from a slow or special file as
// EOF, which used to truncate downloads silently. A file that changes size mid-download
// is reported as an error instead of a truncated success.
func streamDownloadChunks(reader io.Reader, totalSize int64, emit func(index int, data []byte, final bool)) error {
	buf := make([]byte, ChunkSize)
	var sent int64
	index := 0
	for {
		n, err := io.ReadFull(reader, buf)
		final := errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF)
		if err != nil && !final {
			return err
		}
		if final && sent+int64(n) != totalSize {
			return fmt.Errorf("file size changed during download: expected %d bytes, read %d", totalSize, sent+int64(n))
		}
		emit(index, buf[:n], final)
		sent += int64(n)
		index++
		if final {
			return nil
		}
	}
}

func (h *Handler) handleUploadStart(data []byte, reqID string, send func(interface{})) {
	var req FileUploadStartRequest
	if err := json.Unmarshal(data, &req); err != nil {
		h.sendError(reqID, "invalid upload start request", send)
		return
	}

	absPath, err := h.config.ValidateWriteTarget(req.Path)
	if err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}
	if isProtectedPath(absPath, h.config.RootPath) {
		h.sendError(reqID, "cannot write to system protected path", send)
		return
	}
	if req.Size < 0 {
		h.sendError(reqID, "invalid upload size", send)
		return
	}
	if err := h.config.ValidateFileSize(req.Size); err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}

	tempFile, err := os.CreateTemp(filepath.Dir(absPath), ".easyshell_upload_"+reqID+"_*")
	if err != nil {
		h.sendError(reqID, "failed to create temp file: "+err.Error(), send)
		return
	}

	h.uploadsMu.Lock()
	h.uploads[reqID] = &uploadState{
		file:         tempFile,
		tempPath:     tempFile.Name(),
		destPath:     absPath,
		expected:     req.Size,
		lastActivity: time.Now(),
	}
	h.uploadsMu.Unlock()

	send(FileOperationResult{Type: "file_result", RequestID: reqID, Success: true})
}

func (h *Handler) handleUploadChunk(data []byte, reqID string, send func(interface{})) {
	var req FileUploadChunkRequest
	if err := json.Unmarshal(data, &req); err != nil {
		h.sendError(reqID, "invalid upload chunk request", send)
		return
	}

	h.uploadsMu.Lock()
	state, ok := h.uploads[reqID]
	h.uploadsMu.Unlock()

	if !ok {
		h.sendError(reqID, "upload session not found", send)
		return
	}

	state.mu.Lock()
	state.lastActivity = time.Now()
	decoded, err := base64.StdEncoding.DecodeString(req.Data)
	if err != nil {
		state.mu.Unlock()
		h.sendError(reqID, "invalid base64 chunk", send)
		return
	}

	n, err := state.file.Write(decoded)
	if err != nil {
		state.mu.Unlock()
		h.sendError(reqID, "write error: "+err.Error(), send)
		return
	}
	state.received += int64(n)

	// The declared size is only a hint: enforce both it and the configured maximum on the
	// bytes actually received, otherwise a client can write unbounded data to disk.
	if state.expected > 0 && state.received > state.expected {
		state.file.Close()
		h.uploadsMu.Lock()
		delete(h.uploads, reqID)
		h.uploadsMu.Unlock()
		_ = os.Remove(state.tempPath)
		state.mu.Unlock()
		h.sendError(reqID, fmt.Sprintf("upload exceeds declared size of %d bytes", state.expected), send)
		return
	}
	if err := h.config.ValidateFileSize(state.received); err != nil {
		state.file.Close()
		h.uploadsMu.Lock()
		delete(h.uploads, reqID)
		h.uploadsMu.Unlock()
		_ = os.Remove(state.tempPath)
		state.mu.Unlock()
		h.sendError(reqID, err.Error(), send)
		return
	}

	if req.Final {
		state.file.Close()
		h.uploadsMu.Lock()
		delete(h.uploads, reqID)
		h.uploadsMu.Unlock()

		if err := os.Rename(state.tempPath, state.destPath); err != nil {
			state.mu.Unlock()
			h.sendError(reqID, "failed to commit file: "+err.Error(), send)
			return
		}
	}
	state.mu.Unlock()

	index := req.Index
	send(FileOperationResult{Type: "file_result", RequestID: reqID, Index: &index, Success: true})
}

func (h *Handler) handleMkdir(data []byte, reqID string, send func(interface{})) {
	var req FileMkdirRequest
	if err := json.Unmarshal(data, &req); err != nil {
		h.sendError(reqID, "invalid mkdir request", send)
		return
	}

	absPath, err := h.config.ValidateWriteTarget(req.Path)
	if err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}

	if err := os.MkdirAll(absPath, 0755); err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}

	send(FileOperationResult{Type: "file_result", RequestID: reqID, Success: true})
}

func (h *Handler) handleDelete(data []byte, reqID string, send func(interface{})) {
	var req FileDeleteRequest
	if err := json.Unmarshal(data, &req); err != nil {
		h.sendError(reqID, "invalid delete request", send)
		return
	}

	absPath, err := h.config.ValidateWrite(req.Path)
	if err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}

	if isProtectedPath(absPath, h.config.RootPath) {
		h.sendError(reqID, "cannot delete system protected path", send)
		return
	}

	if err := os.RemoveAll(absPath); err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}

	send(FileOperationResult{Type: "file_result", RequestID: reqID, Success: true})
}

func (h *Handler) handleRename(data []byte, reqID string, send func(interface{})) {
	var req FileRenameRequest
	if err := json.Unmarshal(data, &req); err != nil {
		h.sendError(reqID, "invalid rename request", send)
		return
	}

	oldAbs, err := h.config.ValidateWrite(req.OldPath)
	if err != nil {
		h.sendError(reqID, "old path: "+err.Error(), send)
		return
	}
	newAbs, err := h.config.ValidateWriteTarget(req.NewPath)
	if err != nil {
		h.sendError(reqID, "new path: "+err.Error(), send)
		return
	}

	if isProtectedPath(oldAbs, h.config.RootPath) {
		h.sendError(reqID, "cannot rename system protected path", send)
		return
	}
	if isProtectedPath(newAbs, h.config.RootPath) {
		h.sendError(reqID, "cannot rename onto a system protected path", send)
		return
	}

	if err := os.Rename(oldAbs, newAbs); err != nil {
		h.sendError(reqID, err.Error(), send)
		return
	}

	send(FileOperationResult{Type: "file_result", RequestID: reqID, Success: true})
}

func (h *Handler) sendError(reqID string, errStr string, send func(interface{})) {
	send(FileOperationResult{
		Type:      "file_result",
		RequestID: reqID,
		Success:   false,
		Error:     errStr,
	})
}

// StartUploadReaper expires abandoned upload sessions and their temp files.
func (h *Handler) StartUploadReaper(ctx context.Context) {
	go func() {
		ticker := time.NewTicker(time.Minute)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				h.cleanupUploads(time.Now(), 10*time.Minute)
			}
		}
	}()
}

func (h *Handler) cleanupUploads(now time.Time, idle time.Duration) {
	var stale []*uploadState
	h.uploadsMu.Lock()
	for id, state := range h.uploads {
		state.mu.Lock()
		if now.Sub(state.lastActivity) > idle {
			stale = append(stale, state)
			delete(h.uploads, id)
		}
		state.mu.Unlock()
	}
	h.uploadsMu.Unlock()
	for _, state := range stale {
		state.mu.Lock()
		_ = state.file.Close()
		_ = os.Remove(state.tempPath)
		state.mu.Unlock()
		slog.Info("cleaned up abandoned upload session", "path", state.tempPath)
	}
}

func (h *Handler) CleanupStaleTempFiles() {
	if !h.config.Enabled {
		return
	}
	root := h.config.RootPath
	cutoff := time.Now().Add(-time.Hour)
	_ = filepath.Walk(root, func(path string, info os.FileInfo, err error) error {
		if err != nil {
			return nil
		}
		if info.IsDir() {
			rel, relErr := filepath.Rel(root, path)
			if relErr == nil && strings.Count(rel, string(os.PathSeparator)) > 32 {
				return filepath.SkipDir
			}
			return nil
		}
		if info.Mode()&os.ModeSymlink != 0 || info.ModTime().After(cutoff) {
			return nil
		}
		if strings.HasPrefix(filepath.Base(path), ".easyshell_upload_") {
			slog.Info("cleaning up stale temp file", "path", path)
			_ = os.Remove(path)
		}
		return nil
	})
}
