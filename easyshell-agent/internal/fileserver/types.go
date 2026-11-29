package fileserver

// === Request messages (Server → Agent via WebSocket) ===

type FileListRequest struct {
	Type      string `json:"type"`
	RequestID string `json:"requestId"`
	Path      string `json:"path"`
}

type FileDownloadRequest struct {
	Type      string `json:"type"`
	RequestID string `json:"requestId"`
	Path      string `json:"path"`
}

type FileUploadStartRequest struct {
	Type      string `json:"type"`
	RequestID string `json:"requestId"`
	Path      string `json:"path"`
	Size      int64  `json:"size"`
	// Protocol is 2 when the server supports chunk checksums and idempotent retries.
	// Older servers omit it; those sessions keep the legacy append semantics.
	Protocol int `json:"protocol,omitempty"`
}

type FileUploadChunkRequest struct {
	Type      string `json:"type"`
	RequestID string `json:"requestId"`
	Index     int    `json:"index"`
	Data      string `json:"data"`
	Final     bool   `json:"final"`
	// SHA256 is the hex digest of this chunk (protocol 2). The last chunk also carries
	// FileSHA256, the digest of the whole file.
	SHA256     string `json:"sha256,omitempty"`
	FileSHA256 string `json:"fileSha256,omitempty"`
}

type FileMkdirRequest struct {
	Type      string `json:"type"`
	RequestID string `json:"requestId"`
	Path      string `json:"path"`
}

type FileDeleteRequest struct {
	Type      string `json:"type"`
	RequestID string `json:"requestId"`
	Path      string `json:"path"`
}

type FileRenameRequest struct {
	Type      string `json:"type"`
	RequestID string `json:"requestId"`
	OldPath   string `json:"oldPath"`
	NewPath   string `json:"newPath"`
}

// === Response messages (Agent → Server via WebSocket) ===

type FileListResponse struct {
	Type      string     `json:"type"`
	RequestID string     `json:"requestId"`
	Success   bool       `json:"success"`
	Error     string     `json:"error,omitempty"`
	Path      string     `json:"path"`
	Entries   []FileInfo `json:"entries,omitempty"`
}

type FileInfo struct {
	Name    string `json:"name"`
	IsDir   bool   `json:"isDir"`
	Size    int64  `json:"size"`
	Mode    string `json:"mode"`
	ModTime int64  `json:"modTime"`
}

type FileDownloadChunk struct {
	Type      string `json:"type"`
	RequestID string `json:"requestId"`
	Index     int    `json:"index"`
	Data      string `json:"data"`
	Final     bool   `json:"final"`
	TotalSize int64  `json:"totalSize"`
}

type FileOperationResult struct {
	Type      string `json:"type"`
	RequestID string `json:"requestId"`
	Index     *int   `json:"index,omitempty"`
	Success   bool   `json:"success"`
	Error     string `json:"error,omitempty"`
	// UploadProtocol is 2 on a file_upload_start response when the agent supports the
	// checksummed, idempotent upload protocol. Servers that do not see it must not retry
	// chunks, because a retry could append the same bytes twice.
	UploadProtocol int `json:"uploadProtocol,omitempty"`
}
