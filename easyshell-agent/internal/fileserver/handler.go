package fileserver

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"hash"
	"io"
	"io/fs"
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
	dir           *os.Root
	tempName      string
	tempInfo      os.FileInfo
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

// Only a committed protocol-2 final chunk has a replayable receipt.
type uploadReceipt struct {
	index     int
	chunkSHA  [sha256.Size]byte
	fileSHA   string
	expiresAt time.Time
}

type Handler struct {
	config    *SecurityConfig
	uploads   map[string]*uploadState
	uploadsMu sync.Mutex // Guards both active uploads and committed receipts.
	receipts  map[string]uploadReceipt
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
		send(OperationFailed(reqID))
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
		_, hasIndex := raw["index"].(float64)
		_, hasData := raw["data"].(string)
		_, hasFinal := raw["final"].(bool)
		h.handleUploadChunk(data, reqID, hasIndex && hasData && hasFinal, send)
	case "file_mkdir":
		h.handleMkdir(data, reqID, send)
	case "file_delete":
		h.handleDelete(data, reqID, send)
	case "file_rename":
		h.handleRename(data, reqID, send)
	default:
		send(OperationFailed(reqID))
	}
}

func (h *Handler) handleList(data []byte, reqID string, send func(interface{})) {
	var req FileListRequest
	if err := json.Unmarshal(data, &req); err != nil {
		send(OperationFailed(reqID))
		return
	}

	absPath, err := h.config.requestPath(req.Path)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}

	dir, err := h.config.openDirectory(absPath, false)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}
	defer dir.Close()
	entries, err := fs.ReadDir(dir.FS(), ".")
	if err != nil {
		send(fileFailure(reqID, err))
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
		send(OperationFailed(reqID))
		return
	}

	absPath, err := h.config.requestPath(req.Path)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}

	file, info, err := h.config.openDownload(absPath)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}
	defer file.Close()
	if err := h.config.ValidateFileSize(info.Size()); err != nil {
		send(fileFailure(reqID, err))
		return
	}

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
		send(fileFailure(reqID, err))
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
	if err := json.Unmarshal(data, &req); err != nil || reqID == "" {
		send(OperationFailed(reqID))
		return
	}

	absPath, err := h.config.ValidateWriteTarget(req.Path)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}
	if isProtectedPath(absPath, h.config.RootPath) {
		send(fileFailure(reqID, ErrAccessDenied))
		return
	}
	if req.Size < 0 {
		send(OperationFailed(reqID))
		return
	}
	if err := h.config.ValidateFileSize(req.Size); err != nil {
		send(fileFailure(reqID, err))
		return
	}

	dir, _, err := h.config.openParent(absPath)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}
	tempName := ".easyshell_upload_" + rand.Text()
	tempFile, err := dir.OpenFile(tempName, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		dir.Close()
		send(fileFailure(reqID, err))
		return
	}
	tempInfo, err := tempFile.Stat()
	if err != nil {
		tempFile.Close()
		dir.Remove(tempName)
		dir.Close()
		send(fileFailure(reqID, err))
		return
	}

	protocol := req.Protocol
	if protocol < uploadProtocolHashed {
		protocol = uploadProtocolLegacy
	}

	state := &uploadState{
		file:          tempFile,
		dir:           dir,
		tempName:      tempName,
		tempInfo:      tempInfo,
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
	if receipt, found := h.receipts[reqID]; h.uploads[reqID] != nil || (found && time.Now().Before(receipt.expiresAt)) {
		h.uploadsMu.Unlock()
		state.discardTemp()
		send(OperationFailed(reqID))
		return
	}
	delete(h.receipts, reqID)
	h.uploads[reqID] = state
	h.uploadsMu.Unlock()

	result := FileOperationResult{Type: "file_result", RequestID: reqID, Success: true}
	if protocol >= uploadProtocolHashed {
		result.UploadProtocol = uploadProtocolHashed
	}
	send(result)
}

func (h *Handler) handleUploadChunk(data []byte, reqID string, explicitFields bool, send func(interface{})) {
	var req FileUploadChunkRequest
	if err := json.Unmarshal(data, &req); err != nil {
		send(OperationFailed(reqID))
		return
	}
	fail := func(result FileOperationResult) {
		index := req.Index
		result.Index = &index
		send(result)
	}

	h.uploadsMu.Lock()
	state := h.uploads[reqID]
	h.uploadsMu.Unlock()
	if state != nil {
		state.mu.Lock()
	}
	if state == nil || state.phase != uploadReceiving {
		if state != nil {
			state.mu.Unlock()
		}
		if explicitFields && h.matchesReceipt(reqID, &req) {
			index := req.Index
			send(FileOperationResult{Type: "file_result", RequestID: reqID, Index: &index, Success: true})
		} else {
			fail(OperationFailed(reqID))
		}
		return
	}
	state.lastActivity = time.Now()
	decoded, err := base64.StdEncoding.DecodeString(req.Data)
	if err != nil || (state.protocol >= uploadProtocolHashed && !explicitFields) {
		h.discardUploadLocked(reqID, state)
		state.mu.Unlock()
		fail(OperationFailed(reqID))
		return
	}

	digest := sha256.Sum256(decoded)

	if state.protocol >= uploadProtocolHashed {
		want := strings.ToLower(strings.TrimSpace(req.SHA256))
		if want != hex.EncodeToString(digest[:]) {
			h.discardUploadLocked(reqID, state)
			state.mu.Unlock()
			fail(OperationFailed(reqID))
			return
		}

		switch {
		case req.Index == state.nextIndex:
			// Expected chunk; append below.
		case req.Index >= 0 && req.Index < state.nextIndex:
			// A receiving session has never committed any previous index.
			if req.Final || state.chunkSHA[req.Index] != digest {
				h.discardUploadLocked(reqID, state)
				state.mu.Unlock()
				fail(OperationFailed(reqID))
				return
			}
			// Same bytes at the same index: confirm without appending them again.
			index := req.Index
			state.mu.Unlock()
			send(FileOperationResult{Type: "file_result", RequestID: reqID, Index: &index, Success: true})
			return
		default:
			h.discardUploadLocked(reqID, state)
			state.mu.Unlock()
			fail(OperationFailed(reqID))
			return
		}
	}

	n, err := state.file.Write(decoded)
	if err != nil {
		h.discardUploadLocked(reqID, state)
		state.mu.Unlock()
		fail(fileFailure(reqID, err))
		return
	}
	if n != len(decoded) {
		h.discardUploadLocked(reqID, state)
		state.mu.Unlock()
		fail(OperationFailed(reqID))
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
		h.discardUploadLocked(reqID, state)
		state.mu.Unlock()
		fail(OperationFailed(reqID))
		return
	}
	if err := h.config.ValidateFileSize(state.received); err != nil {
		h.discardUploadLocked(reqID, state)
		state.mu.Unlock()
		fail(fileFailure(reqID, err))
		return
	}

	if req.Final {
		if err := h.commitUploadLocked(reqID, state, &req); err != nil {
			state.mu.Unlock()
			fail(fileFailure(reqID, err))
			return
		}
		index := req.Index
		result := FileOperationResult{Type: "file_result", RequestID: reqID, Index: &index, Success: true}
		h.finishUpload(reqID, state, index, digest)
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
	// The destination was validated at upload_start; re-validate it now so a parent
	// directory swapped for a symlink in the meantime cannot redirect the commit.
	validated, err := h.config.ValidateWriteTarget(state.requestedPath)
	if err != nil {
		h.discardUploadLocked(reqID, state)
		return fmt.Errorf("destination rejected: %w", err)
	}
	if validated != state.destPath || isProtectedPath(validated, h.config.RootPath) {
		h.discardUploadLocked(reqID, state)
		return errors.New("destination changed during upload")
	}

	current, name, err := h.config.openParent(validated)
	if err != nil {
		h.discardUploadLocked(reqID, state)
		return err
	}
	defer current.Close()
	if err := sameDirectory(state.dir, current); err != nil {
		h.discardUploadLocked(reqID, state)
		return err
	}
	if err := state.file.Close(); err != nil {
		state.file = nil
		h.discardUploadLocked(reqID, state)
		return fmt.Errorf("failed to close file: %w", err)
	}
	state.file = nil
	if !state.ownsTemp() {
		h.discardUploadLocked(reqID, state)
		return ErrUnsafePath
	}
	if err := state.dir.Rename(state.tempName, name); err != nil {
		h.discardUploadLocked(reqID, state)
		return fmt.Errorf("failed to commit file: %w", err)
	}
	state.dir.Close()
	state.phase = uploadCommitted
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

func (state *uploadState) ownsTemp() bool {
	info, err := state.dir.Lstat(state.tempName)
	return err == nil && os.SameFile(info, state.tempInfo)
}

func (state *uploadState) discardTemp() {
	if state.file != nil {
		_ = state.file.Close()
		state.file = nil
	}
	if state.ownsTemp() {
		_ = state.dir.Remove(state.tempName)
	}
	_ = state.dir.Close()
}

// discardUploadLocked closes and removes a failed session. The caller must hold state.mu.
func (h *Handler) discardUploadLocked(id string, state *uploadState) {
	state.phase = uploadFailed
	state.discardTemp()
	h.removeUpload(id, state)
}

// Publish the receipt atomically with unlinking the session, while holding state.mu.
func (h *Handler) finishUpload(id string, state *uploadState, index int, digest [sha256.Size]byte) {
	h.uploadsMu.Lock()
	defer h.uploadsMu.Unlock()
	delete(h.uploads, id)
	if state.protocol < uploadProtocolHashed {
		return
	}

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
	h.receipts[id] = uploadReceipt{
		index: index, chunkSHA: digest, fileSHA: hex.EncodeToString(state.fileHash.Sum(nil)),
		expiresAt: now.Add(uploadReceiptTTL),
	}
}

func (h *Handler) matchesReceipt(id string, req *FileUploadChunkRequest) bool {
	if !req.Final {
		return false
	}
	h.uploadsMu.Lock()
	receipt, ok := h.receipts[id]
	h.uploadsMu.Unlock()
	if !ok || !time.Now().Before(receipt.expiresAt) || req.Index != receipt.index ||
		strings.ToLower(strings.TrimSpace(req.SHA256)) != hex.EncodeToString(receipt.chunkSHA[:]) ||
		strings.ToLower(strings.TrimSpace(req.FileSHA256)) != receipt.fileSHA {
		return false
	}
	decoded, err := base64.StdEncoding.DecodeString(req.Data)
	return err == nil && sha256.Sum256(decoded) == receipt.chunkSHA
}

func (h *Handler) pruneReceipts(now time.Time) {
	h.uploadsMu.Lock()
	defer h.uploadsMu.Unlock()
	for key, receipt := range h.receipts {
		if now.After(receipt.expiresAt) {
			delete(h.receipts, key)
		}
	}
}

func (h *Handler) handleMkdir(data []byte, reqID string, send func(interface{})) {
	var req FileMkdirRequest
	if err := json.Unmarshal(data, &req); err != nil {
		send(OperationFailed(reqID))
		return
	}

	absPath, err := h.config.ValidateWriteTarget(req.Path)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}

	dir, err := h.config.openDirectory(absPath, true)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}
	dir.Close()

	send(FileOperationResult{Type: "file_result", RequestID: reqID, Success: true})
}

func (h *Handler) handleDelete(data []byte, reqID string, send func(interface{})) {
	var req FileDeleteRequest
	if err := json.Unmarshal(data, &req); err != nil {
		send(OperationFailed(reqID))
		return
	}

	absPath, err := h.config.ValidateWrite(req.Path)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}

	if isProtectedPath(absPath, h.config.RootPath) {
		send(fileFailure(reqID, ErrAccessDenied))
		return
	}

	dir, name, err := h.config.openParent(absPath)
	if err == nil {
		defer dir.Close()
		err = dir.RemoveAll(name)
	}
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		send(fileFailure(reqID, err))
		return
	}

	send(FileOperationResult{Type: "file_result", RequestID: reqID, Success: true})
}

func (h *Handler) handleRename(data []byte, reqID string, send func(interface{})) {
	var req FileRenameRequest
	if err := json.Unmarshal(data, &req); err != nil {
		send(OperationFailed(reqID))
		return
	}

	oldAbs, err := h.config.ValidateWrite(req.OldPath)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}
	newAbs, err := h.config.ValidateWriteTarget(req.NewPath)
	if err != nil {
		send(fileFailure(reqID, err))
		return
	}

	if isProtectedPath(oldAbs, h.config.RootPath) || isProtectedPath(newAbs, h.config.RootPath) {
		send(fileFailure(reqID, ErrAccessDenied))
		return
	}

	if err := h.config.rename(oldAbs, newAbs); err != nil {
		send(fileFailure(reqID, err))
		return
	}

	send(FileOperationResult{Type: "file_result", RequestID: reqID, Success: true})
}

// OperationFailed also covers file requests rejected before reaching the handler.
func OperationFailed(reqID string) FileOperationResult {
	return FileOperationResult{
		Type:      "file_result",
		RequestID: reqID,
		Success:   false,
		ErrorCode: "FILE_OPERATION_FAILED",
		Error:     "file operation failed",
	}
}

// Keep fixed diagnostics for older servers. Filesystem errors can contain private paths.
func fileFailure(reqID string, err error) FileOperationResult {
	result := OperationFailed(reqID)
	switch {
	case errors.Is(err, ErrAccessDenied), errors.Is(err, ErrReadOnly), errors.Is(err, fs.ErrPermission):
		result.ErrorCode, result.Error = "ACCESS_DENIED", "access denied"
	case errors.Is(err, ErrPathTraversal), errors.Is(err, ErrSymlinkTraversal), errors.Is(err, ErrUnsafePath):
		result.ErrorCode, result.Error = "FILE_UNSAFE_PATH", "unsafe path"
	case errors.Is(err, fs.ErrNotExist):
		result.ErrorCode, result.Error = "FILE_NOT_FOUND", "no such file"
	}
	return result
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
		state.discardTemp()
		state.mu.Unlock()

		h.removeUpload(id, state)
		slog.Info("cleaned up abandoned upload session", "name", state.tempName)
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
	root, err := h.config.openDirectory(h.config.RootPath, false)
	if err != nil {
		return
	}
	defer root.Close()
	cleanupTempDirectory(root, time.Now().Add(-time.Hour), 0)
}

func cleanupTempDirectory(dir *os.Root, cutoff time.Time, depth int) {
	entries, err := fs.ReadDir(dir.FS(), ".")
	if err != nil {
		return
	}
	for _, entry := range entries {
		name := entry.Name()
		if entry.IsDir() && depth < 33 {
			child, err := childDirectory(dir, name)
			if err == nil {
				cleanupTempDirectory(child, cutoff, depth+1)
				child.Close()
			}
			continue
		}
		if !strings.HasPrefix(name, ".easyshell_upload_") {
			continue
		}
		info, err := dir.Lstat(name)
		if err == nil && info.Mode().IsRegular() && !info.ModTime().After(cutoff) {
			slog.Info("cleaning up stale temp file", "name", name)
			_ = dir.Remove(name)
		}
	}
}
