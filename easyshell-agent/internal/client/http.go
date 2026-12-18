package client

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/url"
	"sync"
	"time"
)

type HTTPClient struct {
	ServerURL      string
	registerSecret string
	agentToken     string
	tokenFile      string
	bootstrapFile  string
	tokenMu        sync.Mutex
	httpClient     *http.Client
	bound          *boundAuth
}

func NewHTTPClient(serverURL string, registerSecret string) *HTTPClient {
	return &HTTPClient{
		ServerURL:      serverURL,
		registerSecret: registerSecret,
		httpClient: &http.Client{
			Timeout: 10 * time.Second,
			// Never forward bootstrap secrets or bearer tokens through a redirect,
			// including same-origin redirects. The configured endpoint is authoritative.
			CheckRedirect: func(_ *http.Request, _ []*http.Request) error {
				return fmt.Errorf("agent HTTP redirects are disabled")
			},
		},
	}
}

// SetAgentToken installs the credential returned by the server at registration time.
func (c *HTTPClient) SetAgentToken(token string) {
	c.tokenMu.Lock()
	defer c.tokenMu.Unlock()
	c.agentToken = token
}

// AgentToken returns the current credential (empty when not registered yet).
func (c *HTTPClient) AgentToken() string {
	c.tokenMu.Lock()
	defer c.tokenMu.Unlock()
	return c.agentToken
}

// SetTokenFile configures where the legacy agent token is persisted. An empty
// path disables persistence.
func (c *HTTPClient) SetTokenFile(path string) {
	c.tokenMu.Lock()
	defer c.tokenMu.Unlock()
	c.tokenFile = path
}

// SetBootstrapTokenFile configures the one-time legacy registration token.
func (c *HTTPClient) SetBootstrapTokenFile(path string) {
	c.tokenMu.Lock()
	defer c.tokenMu.Unlock()
	c.bootstrapFile = path
}

// LoadPersistedToken installs the token from the configured token file. It is
// called at startup before registration; a missing file leaves the client
// unregistered.
func (c *HTTPClient) LoadPersistedToken() error {
	c.tokenMu.Lock()
	path := c.tokenFile
	c.tokenMu.Unlock()
	token, err := LoadAgentToken(path)
	if err != nil {
		return err
	}
	if token != "" {
		c.SetAgentToken(token)
	}
	return nil
}

func (c *HTTPClient) tokenPaths() (tokenFile, bootstrapFile string) {
	c.tokenMu.Lock()
	defer c.tokenMu.Unlock()
	return c.tokenFile, c.bootstrapFile
}

func (c *HTTPClient) authHeader(req *http.Request) error {
	if err := c.RefreshToken(req.Context(), false); err != nil {
		return err
	}
	if token := c.AgentToken(); token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	return nil
}

// APIResponse is the generic server response wrapper: {"code":200,"message":"success","data":...}
type APIResponse struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data"`
}

// RegisterRequest matches AgentRegisterRequest on server
type RegisterRequest struct {
	AgentID           string `json:"agentId"`
	Hostname          string `json:"hostname"`
	IP                string `json:"ip"`
	OS                string `json:"os"`
	Arch              string `json:"arch"`
	Kernel            string `json:"kernel"`
	CPUModel          string `json:"cpuModel"`
	CPUCores          int    `json:"cpuCores"`
	MemTotal          uint64 `json:"memTotal"`
	AgentVersion      string `json:"agentVersion"`
	InstallationProof string `json:"installationProof,omitempty"`
	ReconnectProof    string `json:"reconnectProof,omitempty"`
}

// HeartbeatRequest matches AgentHeartbeatRequest on server
type HeartbeatRequest struct {
	*SampleQuality
	AgentID   string       `json:"agentId"`
	CPUUsage  float64      `json:"cpuUsage"`
	MemUsage  float64      `json:"memUsage"`
	DiskUsage float64      `json:"diskUsage"`
	Runtime   *RuntimeInfo `json:"runtime,omitempty"`
}

// Omit the whole group for old callers, but never omit an explicit false validity flag.
type SampleQuality struct {
	SampleID  string `json:"sampleId"`
	SampledAt string `json:"sampledAt"`
	CPUValid  bool   `json:"cpuValid"`
	MemValid  bool   `json:"memValid"`
	DiskValid bool   `json:"diskValid"`
}

// RuntimeInfo is bounded diagnostic metadata shown in the console. It must never
// contain tokens, private keys, registration secrets or raw command output.
type RuntimeInfo struct {
	AgentVersion       string   `json:"agentVersion,omitempty"`
	BuildCommit        string   `json:"buildCommit,omitempty"`
	BuildTime          string   `json:"buildTime,omitempty"`
	GoVersion          string   `json:"goVersion,omitempty"`
	ProtocolVersion    int      `json:"protocolVersion,omitempty"`
	AuthMode           string   `json:"authMode,omitempty"`
	ServerURL          string   `json:"serverUrl,omitempty"`
	IdentityServerURL  string   `json:"identityServerUrl,omitempty"`
	HeartbeatInterval  int      `json:"heartbeatInterval,omitempty"`
	MetricsInterval    int      `json:"metricsInterval,omitempty"`
	LogLevel           string   `json:"logLevel,omitempty"`
	FileRoot           string   `json:"fileRoot,omitempty"`
	FileReadOnly       bool     `json:"fileReadOnly"`
	FileMaxSizeMb      int      `json:"fileMaxSizeMb,omitempty"`
	FileMaxListEntries int      `json:"fileMaxListEntries,omitempty"`
	AllowSystemRoot    bool     `json:"allowSystemRoot"`
	ConfigHash         string   `json:"configHash,omitempty"`
	ConfigAppliedAt    string   `json:"configAppliedAt,omitempty"`
	UptimeSeconds      int64    `json:"uptimeSeconds,omitempty"`
	HostUptimeSeconds  int64    `json:"hostUptimeSeconds,omitempty"`
	Capabilities       []string `json:"capabilities,omitempty"`
}

type OutputCoverage string

const (
	OutputComplete  OutputCoverage = "COMPLETE"
	OutputTruncated OutputCoverage = "TRUNCATED"
	OutputMissing   OutputCoverage = "MISSING"
)

// JobResultRequest matches JobResultRequest on server
type JobResultRequest struct {
	JobID          string         `json:"jobId"`
	AgentID        string         `json:"agentId"`
	Status         int            `json:"status"`
	ExitCode       int            `json:"exitCode"`
	Output         string         `json:"output"`
	OutputCoverage OutputCoverage `json:"outputCoverage"`
	ResultPayload  string         `json:"resultPayload,omitempty"`
}

// PendingJob represents a job from GET /api/v1/agent/jobs/pending/{agentId}
type PendingJob struct {
	ID             string `json:"id"`
	TaskID         string `json:"taskId"`
	AgentID        string `json:"agentId"`
	Status         int    `json:"status"`
	ScriptContent  string `json:"scriptContent,omitempty"`
	TimeoutSeconds int    `json:"timeoutSeconds,omitempty"`
}

func (c *HTTPClient) postJSON(path string, body interface{}) (*APIResponse, error) {
	return c.postJSONContext(context.Background(), path, body)
}

func (c *HTTPClient) postJSONContext(ctx context.Context, path string, body interface{}) (*APIResponse, error) {
	data, err := json.Marshal(body)
	if err != nil {
		return nil, fmt.Errorf("marshal request: %w", err)
	}

	url := c.ServerURL + path
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(data))
	if err != nil {
		return nil, fmt.Errorf("build POST %s: %w", path, err)
	}
	req.Header.Set("Content-Type", "application/json")
	if err := c.authHeader(req); err != nil {
		return nil, err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("POST %s: %w", path, err)
	}
	defer resp.Body.Close()

	respBody, err := readLimited(resp.Body, maxAPIResponseBytes)
	if err != nil {
		return nil, fmt.Errorf("read response: %w", err)
	}

	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		if c.bound != nil {
			return nil, fmt.Errorf("POST %s returned %d", path, resp.StatusCode)
		}
		return nil, fmt.Errorf("POST %s returned %d: %s", path, resp.StatusCode, string(respBody))
	}

	var apiResp APIResponse
	if err := json.Unmarshal(respBody, &apiResp); err != nil {
		return nil, fmt.Errorf("unmarshal response: %w", err)
	}

	if apiResp.Code != 200 {
		if c.bound != nil {
			return nil, fmt.Errorf("API error %d", apiResp.Code)
		}
		return nil, fmt.Errorf("API error %d: %s", apiResp.Code, apiResp.Message)
	}

	return &apiResp, nil
}

// Register obtains the legacy bearer token. The persisted token is tried
// first; only a 401/403 is retried once without the bearer when a one-time
// bootstrap token is available. Transport failures, 5xx responses and other
// rejections are never retried.
func (c *HTTPClient) Register(req *RegisterRequest) error {
	if c.bound != nil {
		return fmt.Errorf("bound identity cannot use legacy registration")
	}
	slog.Info("registering agent", "agent_id", req.AgentID, "hostname", req.Hostname, "url", c.ServerURL+"/api/v1/agent/register")

	data, err := json.Marshal(req)
	if err != nil {
		return fmt.Errorf("marshal register request: %w", err)
	}

	tokenFile, bootstrapFile := c.tokenPaths()
	if c.AgentToken() == "" && tokenFile != "" {
		if err := c.LoadPersistedToken(); err != nil {
			slog.Warn("ignoring unusable persisted agent token", "error", err)
		}
	}
	bootstrapToken, err := LoadAgentToken(bootstrapFile)
	if err != nil {
		// Fail closed: never send a token file that is not private. A valid
		// persisted bearer can still register without it.
		slog.Warn("ignoring unusable bootstrap token file", "error", err)
		bootstrapToken = ""
	}

	token := c.AgentToken()
	status, body, apiCode, err := c.registerAttempt(data, token, bootstrapToken)
	if err != nil {
		return err
	}
	if (status == http.StatusUnauthorized || status == http.StatusForbidden || apiCode == http.StatusUnauthorized || apiCode == http.StatusForbidden) &&
		token != "" && (bootstrapToken != "" || c.registerSecret != "") {
		slog.Warn("stored agent token was rejected; retrying registration with the configured recovery credential", "agent_id", req.AgentID)
		status, body, apiCode, err = c.registerAttempt(data, "", bootstrapToken)
		if err != nil {
			c.SetAgentToken("")
			return err
		}
		if status < 200 || status >= 300 || (apiCode != 0 && apiCode != 200) {
			c.SetAgentToken("")
		}
	}

	if status < 200 || status >= 300 {
		// Do not include the response body: a server error could echo request
		// material, and these errors are logged.
		return fmt.Errorf("register returned %d", status)
	}

	var apiResp struct {
		Code    int             `json:"code"`
		Message string          `json:"message"`
		Data    json.RawMessage `json:"data"`
	}
	if err := json.Unmarshal(body, &apiResp); err != nil {
		return fmt.Errorf("register: unmarshal response: %w", err)
	}
	if apiResp.Code != 200 {
		return fmt.Errorf("register: API error %d: %s", apiResp.Code, apiResp.Message)
	}

	var registerResp struct {
		AgentToken string `json:"agentToken"`
	}
	if len(apiResp.Data) > 0 {
		if err := json.Unmarshal(apiResp.Data, &registerResp); err != nil {
			return fmt.Errorf("register: invalid response payload")
		}
	}
	if registerResp.AgentToken == "" {
		return fmt.Errorf("register: server did not return an agent token")
	}
	c.SetAgentToken(registerResp.AgentToken)
	slog.Info("agent credential received", "agent_id", req.AgentID, "token_length", len(registerResp.AgentToken))

	if tokenFile != "" {
		if err := SaveAgentToken(tokenFile, registerResp.AgentToken); err != nil {
			// The credential is valid in memory. Failing startup here would strand
			// an agent whose server already consumed the bootstrap token.
			slog.Error("failed to persist agent token; a restart may require reinstallation", "error", err)
		}
	}
	if bootstrapToken != "" {
		if err := RemoveTokenFile(bootstrapFile); err != nil {
			slog.Warn("failed to remove consumed bootstrap token file", "error", err)
		}
	}

	slog.Info("agent registered successfully", "agent_id", req.AgentID)
	return nil
}

// registerAttempt performs one registration request and returns the HTTP
// status, raw body and any API envelope code (zero when the body is not an
// envelope). An empty bearer deliberately omits the Authorization header.
func (c *HTTPClient) registerAttempt(data []byte, bearer, bootstrapToken string) (int, []byte, int, error) {
	httpReq, err := http.NewRequest(http.MethodPost, c.ServerURL+"/api/v1/agent/register", bytes.NewReader(data))
	if err != nil {
		return 0, nil, 0, fmt.Errorf("build register request: %w", err)
	}
	httpReq.Header.Set("Content-Type", "application/json")
	if bearer != "" {
		httpReq.Header.Set("Authorization", "Bearer "+bearer)
	}
	if bootstrapToken != "" {
		httpReq.Header.Set("X-Agent-Bootstrap-Token", bootstrapToken)
	}
	if c.registerSecret != "" {
		// Only used to bootstrap the very first token; afterwards the token itself is sent.
		httpReq.Header.Set("X-Agent-Register-Secret", c.registerSecret)
	}

	resp, err := c.httpClient.Do(httpReq)
	if err != nil {
		return 0, nil, 0, fmt.Errorf("register: %w", err)
	}
	defer resp.Body.Close()

	body, err := readLimited(resp.Body, maxAPIResponseBytes)
	if err != nil {
		return resp.StatusCode, nil, 0, fmt.Errorf("register: read response: %w", err)
	}
	var envelope struct {
		Code int `json:"code"`
	}
	apiCode := 0
	if json.Unmarshal(body, &envelope) == nil {
		apiCode = envelope.Code
	}
	return resp.StatusCode, body, apiCode, nil
}

func (c *HTTPClient) SendHeartbeat(req *HeartbeatRequest) error {
	slog.Debug("sending heartbeat", "agent_id", req.AgentID, "cpu", req.CPUUsage, "mem", req.MemUsage, "disk", req.DiskUsage)
	_, err := c.postJSON("/api/v1/agent/heartbeat", req)
	if err != nil {
		return fmt.Errorf("heartbeat: %w", err)
	}
	return nil
}

func (c *HTTPClient) ReportJobResult(req *JobResultRequest) error {
	return c.ReportJobResultContext(context.Background(), req)
}

// ReportJobResultContext only reports evidence for an existing job; it never claims execution.
func (c *HTTPClient) ReportJobResultContext(ctx context.Context, req *JobResultRequest) error {
	slog.Info("reporting job result", "job_id", req.JobID, "status", req.Status, "exit_code", req.ExitCode)
	_, err := c.postJSONContext(ctx, "/api/v1/agent/jobs/result", req)
	if err != nil {
		return fmt.Errorf("report job result: %w", err)
	}
	return nil
}

func (c *HTTPClient) ReportJobLog(jobID string, logLine string) error {
	body := map[string]string{
		"jobId": jobID,
		"log":   logLine,
	}
	_, err := c.postJSON("/api/v1/agent/jobs/log", body)
	if err != nil {
		return fmt.Errorf("report job log: %w", err)
	}
	return nil
}

func (c *HTTPClient) GetPendingJobs(agentID string) ([]PendingJob, error) {
	url := c.ServerURL + "/api/v1/agent/jobs/pending/" + url.PathEscape(agentID)
	req, err := http.NewRequest(http.MethodGet, url, nil)
	if err != nil {
		return nil, fmt.Errorf("build pending jobs request: %w", err)
	}
	if err := c.authHeader(req); err != nil {
		return nil, err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("GET pending jobs: %w", err)
	}
	defer resp.Body.Close()

	respBody, err := readLimited(resp.Body, maxPendingJobsResponseBytes)
	if err != nil {
		return nil, fmt.Errorf("read response: %w", err)
	}

	var apiResp APIResponse
	if err := json.Unmarshal(respBody, &apiResp); err != nil {
		return nil, fmt.Errorf("unmarshal response: %w", err)
	}

	if apiResp.Code != 200 {
		if c.bound != nil {
			return nil, fmt.Errorf("API error %d", apiResp.Code)
		}
		return nil, fmt.Errorf("API error %d: %s", apiResp.Code, apiResp.Message)
	}

	var jobs []PendingJob
	if apiResp.Data != nil {
		if err := json.Unmarshal(apiResp.Data, &jobs); err != nil {
			return nil, fmt.Errorf("unmarshal jobs: %w", err)
		}
	}

	return jobs, nil
}

func (c *HTTPClient) GetConfig(ctx context.Context, agentID string) (map[string]string, error) {
	url := c.ServerURL + "/api/v1/agent/config?agentId=" + url.QueryEscape(agentID)
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, fmt.Errorf("build config request: %w", err)
	}
	if err := c.authHeader(req); err != nil {
		return nil, err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("GET config: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("GET config returned %d", resp.StatusCode)
	}

	respBody, err := readLimited(resp.Body, maxAPIResponseBytes)
	if err != nil {
		return nil, fmt.Errorf("read response: %w", err)
	}

	var apiResp APIResponse
	if err := json.Unmarshal(respBody, &apiResp); err != nil {
		return nil, fmt.Errorf("unmarshal response: %w", err)
	}

	if apiResp.Code != 200 {
		if c.bound != nil {
			return nil, fmt.Errorf("API error %d", apiResp.Code)
		}
		return nil, fmt.Errorf("API error %d: %s", apiResp.Code, apiResp.Message)
	}

	configMap := make(map[string]string)
	if apiResp.Data != nil {
		if err := json.Unmarshal(apiResp.Data, &configMap); err != nil {
			return nil, fmt.Errorf("unmarshal config: %w", err)
		}
	}

	return configMap, nil
}

// ConfigV2 is the server-merged desired configuration. Values are restricted to
// the server's whitelist; the agent still applies only keys it understands.
type ConfigV2 struct {
	Hash      string            `json:"hash"`
	Values    map[string]string `json:"values"`
	ServerURL string            `json:"serverUrl"`
	Mode      string            `json:"mode"`
}

// ErrConfigV2Unsupported is the legacy server's route-not-found response.
var ErrConfigV2Unsupported = errors.New("configuration v2 endpoint not found")

// GetConfigV2 distinguishes a missing endpoint from an unavailable configuration.
func (c *HTTPClient) GetConfigV2(ctx context.Context) (*ConfigV2, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.ServerURL+"/api/v1/agent/config/v2", nil)
	if err != nil {
		return nil, fmt.Errorf("build config v2 request: %w", err)
	}
	if err := c.authHeader(req); err != nil {
		return nil, err
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("GET config v2: %w", err)
	}
	defer resp.Body.Close()

	respBody, err := readLimited(resp.Body, maxAPIResponseBytes)
	if err != nil {
		return nil, fmt.Errorf("read config v2 response: %w", err)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		if resp.StatusCode == http.StatusNotFound {
			var missing struct {
				Code      int    `json:"code"`
				ErrorCode string `json:"errorCode"`
			}
			if json.Unmarshal(respBody, &missing) == nil && missing.Code == http.StatusNotFound && missing.ErrorCode == "NOT_FOUND" {
				return nil, ErrConfigV2Unsupported
			}
		}
		return nil, fmt.Errorf("GET config v2 returned %d", resp.StatusCode)
	}

	var apiResp APIResponse
	if err := json.Unmarshal(respBody, &apiResp); err != nil {
		return nil, fmt.Errorf("unmarshal config v2 response: %w", err)
	}
	if apiResp.Code != 200 {
		if c.bound != nil {
			return nil, fmt.Errorf("config v2 API error %d", apiResp.Code)
		}
		return nil, fmt.Errorf("config v2 API error %d: %s", apiResp.Code, apiResp.Message)
	}

	var cfg ConfigV2
	if len(apiResp.Data) > 0 {
		if err := json.Unmarshal(apiResp.Data, &cfg); err != nil {
			return nil, fmt.Errorf("unmarshal config v2 payload: %w", err)
		}
	}
	if cfg.Values == nil {
		cfg.Values = map[string]string{}
	}
	return &cfg, nil
}

const (
	maxAPIResponseBytes         = 1 << 20
	maxPendingJobsResponseBytes = 8 << 20
)

func readLimited(r io.Reader, max int64) ([]byte, error) {
	data, err := io.ReadAll(io.LimitReader(r, max+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > max {
		return nil, fmt.Errorf("response body exceeds %d bytes", max)
	}
	return data, nil
}
