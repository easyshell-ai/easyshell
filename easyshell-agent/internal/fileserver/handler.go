package fileserver

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"hash"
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

// uploadPhase tracks an upload session's lifecycle. Only uploadReceiving accepts chunks;
// once the session enters uploadCommitting the reaper and late chunks must leave it alone.
type uploadPhase int

const (
	uploadReceiving uploadPhase = iota
	uploadCommitting
	uploadCommitted
	uploadFailed
	uploadCleaned
)

const (
	uploadProtocolLegacy = 1
	uploadProtocolHashed = 2

	uploadReceiptLimit = 256
	uploadReceiptTTL   = 10 * time.Minute
)

type uploadState struct {
	// Lock order: state.mu may be held while taking uploadsMu (to unlink the session from
	// the handler), but uploadsMu must NEVER be held while taking state.mu. The reaper
	// copies the map under uploadsMu and releases it before touching a state.mu; the chunk
	// handler takes state.mu first and only then uploadsMu.
	mu sync.Mutex

	file          *os.File
	tempPath      string
	destPath      string
	requestedPath string
	protocol      int
	phase         uploadPhase
	received      int64
	expected      int64
	nextIndex     int
	chunkSHA      [][32]byte
	fileHash      hash.Hash
	lastActivity  time.Time
}

// uploadReceipt remembers the commit result so a final chunk whose acknowledgement was
// lost can be retransmitted without reporting a committed upload as failed.
type uploadReceipt struct {
	result    FileOperationResult
	expiresAt time.Time
}

type Handler struct {
	config     *SecurityConfig
	uploads    map[string]*uploadState
	uploadsMu  sync.Mutex
	receipts   map[string]uploadReceipt
	receiptsMu sync.Mutex
}

const ChunkSize = 256 * 1024

func NewHandler(config *SecurityConfig) *Handler {
	return &Handler{
		config:   config,
		uploads:  make(map[string]*uploadState),
		receipts: make(map[string]uploadReceipt),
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

	protocol := req.Protocol
	if protocol < uploadProtocolHashed {
		protocol = uploadProtocolLegacy
	}

	state := &uploadState{
		file:          tempFile,
		tempPath:      tempFile.Name(),
		destPath:      absPath,
		requestedPath: req.Path,
		protocol:      protocol,
		phase:         uploadReceiving,
		expected:      req.Size,
		lastActivity:  time.Now(),
	}
	if protocol >= uploadProtocolHashed {
		state.fileHash = sha256.New()
	}

	h.uploadsMu.Lock()
	h.uploads[reqID] = state
	h.uploadsMu.Unlock()

	result := FileOperationResult{Type: "file_result", RequestID: reqID, Success: true}
	if protocol >= uploadProtocolHashed {
		result.UploadProtocol = uploadProtocolHashed
	}
	send(result)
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
		// The commit acknowledgement may have been lost. Only the final chunk is replayed:
		// answering an arbitrary retry with the commit receipt would confirm bytes that the
		// server may never have sent.
		if req.Final {
			if receipt, found := h.lookupReceipt(reqID); found {
				send(receipt)
				return
			}
		}
		h.sendError(reqID, "upload session not found", send)
		return
	}

	state.mu.Lock()
	state.lastActivity = time.Now()

	if state.phase != uploadReceiving {
		state.mu.Unlock()
		if req.Final {
			if receipt, found := h.lookupReceipt(reqID); found {
				send(receipt)
				return
			}
		}
		h.sendError(reqID, "upload session is not receiving", send)
		return
	}

	decoded, err := base64.StdEncoding.DecodeString(req.Data)
	if err != nil {
		h.discardUploadLocked(reqID, state)
		state.mu.Unlock()
		h.sendError(reqID, "invalid base64 chunk", send)
		return
	}

	digest := sha256.Sum256(decoded)

	if state.protocol >= uploadProtocolHashed {
		want := strings.ToLower(strings.TrimSpace(req.SHA256))
		if want == "" {
			h.discardUploadLocked(reqID, state)
			state.mu.Unlock()
			h.sendError(reqID, "missing chunk checksum", send)
			return
		}
		if want != hex.EncodeToString(digest[:]) {
			h.discardUploadLocked(reqID, state)
			state.mu.Unlock()
			h.sendError(reqID, "chunk checksum mismatch", send)
			return
		}

		switch {
		case req.Index == state.nextIndex:
			// Expected chunk; append below.
		case req.Index >= 0 && req.Index < state.nextIndex:
			if state.chunkSHA[req.Index] != digest {
				h.discardUploadLocked(reqID, state)
				state.mu.Unlock()
				h.sendError(reqID, "chunk replay does not match the bytes already written", send)
				return
			}
			// Same bytes at the same index: confirm without appending them again.
			index := req.Index
			state.mu.Unlock()
			send(FileOperationResult{Type: "file_result", RequestID: reqID, Index: &index, Success: true})
			return
		default:
			expected := state.nextIndex
			h.discardUploadLocked(reqID, state)
			state.mu.Unlock()
			h.sendError(reqID, fmt.Sprintf("out-of-order upload chunk %d (expected %d)", req.Index, expected), send)
			return
		}
	}

	n, err := state.file.Write(decoded)
	if err != nil {
		h.discardUploadLocked(reqID, state)
		state.mu.Unlock()
		h.sendError(reqID, "write error: "+err.Error(), send)
		return
	}
	if n != len(decoded) {
		h.discardUploadLocked(reqID, state)
		state.mu.Unlock()
		h.sendError(reqID, "short write", send)
		return
	}
	state.received += int64(n)
	if state.protocol >= uploadProtocolHashed {
		state.chunkSHA = append(state.chunkSHA, digest)
		_, _ = state.fileHash.Write(decoded)
		state.nextIndex++
	}

	// The declared size is only a hint: enforce both it and the configured maximum on the
	// bytes actually received, otherwise a client can write unbounded data to disk. This
	// also covers expected == 0, where any byte is already too much.
	if state.received > state.expected {
		expected := state.expected
		h.discardUploadLocked(reqID, state)
		state.mu.Unlock()
		h.sendError(reqID, fmt.Sprintf("upload exceeds declared size of %d bytes", expected), send)
		return
	}
	if err := h.config.ValidateFileSize(state.received); err != nil {
		h.discardUploadLocked(reqID, state)
		state.mu.Unlock()
		h.sendError(reqID, err.Error(), send)
		return
	}

	if req.Final {
		if err := h.commitUploadLocked(reqID, state, &req); err != nil {
			state.mu.Unlock()
			h.sendError(reqID, err.Error(), send)
			return
		}
		index := req.Index
		result := FileOperationResult{Type: "file_result", RequestID: reqID, Index: &index, Success: true}
		h.rememberReceipt(reqID, result)
		state.mu.Unlock()
		send(result)
		return
	}
	index := req.Index
	state.mu.Unlock()
	send(FileOperationResult{Type: "file_result", RequestID: reqID, Index: &index, Success: true})
}

// commitUploadLocked performs the final checks and moves the temp file into place. The
// caller must hold state.mu and the session must be in uploadReceiving.
func (h *Handler) commitUploadLocked(reqID string, state *uploadState, req *FileUploadChunkRequest) error {
	state.phase = uploadCommitting

	if state.received != state.expected {
		received, expected := state.received, state.expected
		h.discardUploadLocked(reqID, state)
		return fmt.Errorf("upload size mismatch: received %d bytes, expected %d", received, expected)
	}

	if state.protocol >= uploadProtocolHashed {
		actual := hex.EncodeToString(state.fileHash.Sum(nil))
		expected := strings.ToLower(strings.TrimSpace(req.FileSHA256))
		if expected == "" {
			h.discardUploadLocked(reqID, state)
			return errors.New("missing file checksum")
		}
		if actual != expected {
			h.discardUploadLocked(reqID, state)
			return errors.New("file checksum mismatch")
		}
	}

	if err := state.file.Sync(); err != nil {
		h.discardUploadLocked(reqID, state)
		return fmt.Errorf("failed to sync file: %w", err)
	}
	if err := state.file.Close(); err != nil {
		state.file = nil
		h.discardUploadLocked(reqID, state)
		return fmt.Errorf("failed to close file: %w", err)
	}
	state.file = nil

	// The destination was validated at upload_start; re-validate it now so a parent
	// directory swapped for a symlink in the meantime cannot redirect the commit.
	validated, err := h.config.ValidateWriteTarget(state.requestedPath)
	if err != nil {
		h.discardUploadLocked(reqID, state)
		return fmt.Errorf("destination rejected: %w", err)
	}
	if validated != state.destPath {
		h.discardUploadLocked(reqID, state)
		return errors.New("destination changed during upload")
	}

	if err := os.Rename(state.tempPath, state.destPath); err != nil {
		h.discardUploadLocked(reqID, state)
		return fmt.Errorf("failed to commit file: %w", err)
	}

	state.phase = uploadCommitted
	h.removeUpload(reqID, state)
	return nil
}

// removeUpload unlinks id only when it still points at state, so a late reaper cannot
// delete a newer session that happened to reuse the same request id.
func (h *Handler) removeUpload(id string, state *uploadState) {
	h.uploadsMu.Lock()
	if h.uploads[id] == state {
		delete(h.uploads, id)
	}
	h.uploadsMu.Unlock()
}

// discardUploadLocked closes and removes a failed session. The caller must hold state.mu.
func (h *Handler) discardUploadLocked(id string, state *uploadState) {
	state.phase = uploadFailed
	if state.file != nil {
		_ = state.file.Close()
		state.file = nil
	}
	_ = os.Remove(state.tempPath)
	h.removeUpload(id, state)
}

func (h *Handler) rememberReceipt(id string, result FileOperationResult) {
	h.receiptsMu.Lock()
	defer h.receiptsMu.Unlock()

	now := time.Now()
	for key, receipt := range h.receipts {
		if now.After(receipt.expiresAt) {
			delete(h.receipts, key)
		}
	}
	for len(h.receipts) >= uploadReceiptLimit {
		oldestKey := ""
		var oldest time.Time
		for key, receipt := range h.receipts {
			if oldestKey == "" || receipt.expiresAt.Before(oldest) {
				oldestKey, oldest = key, receipt.expiresAt
			}
		}
		if oldestKey == "" {
			break
		}
		delete(h.receipts, oldestKey)
	}
	h.receipts[id] = uploadReceipt{result: result, expiresAt: now.Add(uploadReceiptTTL)}
}

func (h *Handler) lookupReceipt(id string) (FileOperationResult, bool) {
	h.receiptsMu.Lock()
	defer h.receiptsMu.Unlock()

	receipt, ok := h.receipts[id]
	if !ok {
		return FileOperationResult{}, false
	}
	if time.Now().After(receipt.expiresAt) {
		delete(h.receipts, id)
		return FileOperationResult{}, false
	}
	return receipt.result, true
}

func (h *Handler) pruneReceipts(now time.Time) {
	h.receiptsMu.Lock()
	defer h.receiptsMu.Unlock()
	for key, receipt := range h.receipts {
		if now.After(receipt.expiresAt) {
			delete(h.receipts, key)
		}
	}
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
	// Snapshot under uploadsMu and release it before touching any state.mu. Taking state.mu
	// while holding uploadsMu deadlocks against the chunk handler, which holds state.mu and
	// then takes uploadsMu to unlink a failed session.
	h.uploadsMu.Lock()
	snapshot := make(map[string]*uploadState, len(h.uploads))
	for id, state := range h.uploads {
		snapshot[id] = state
	}
	h.uploadsMu.Unlock()

	for id, state := range snapshot {
		state.mu.Lock()
		if state.phase != uploadReceiving || now.Sub(state.lastActivity) <= idle {
			state.mu.Unlock()
			continue
		}
		state.phase = uploadCleaned
		if state.file != nil {
			_ = state.file.Close()
			state.file = nil
		}
		_ = os.Remove(state.tempPath)
		state.mu.Unlock()

		h.removeUpload(id, state)
		slog.Info("cleaned up abandoned upload session", "path", state.tempPath)
	}

	h.pruneReceipts(now)
}

func (h *Handler) CleanupStaleTempFiles() {
	if !h.config.Enabled {
		return
	}
	// Walking a system root on startup can traverse the whole host (including mounts
	// and pseudo filesystems). Upload temp files are created next to their destination
	// and are still removed by the per-session reaper.
	if h.config.SystemRoot {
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
