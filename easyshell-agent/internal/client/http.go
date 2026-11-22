package client

import (
	"bytes"
	"context"
	"encoding/json"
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
}

// HeartbeatRequest matches AgentHeartbeatRequest on server
type HeartbeatRequest struct {
	AgentID   string  `json:"agentId"`
	CPUUsage  float64 `json:"cpuUsage"`
	MemUsage  float64 `json:"memUsage"`
	DiskUsage float64 `json:"diskUsage"`
}

// JobResultRequest matches JobResultRequest on server
type JobResultRequest struct {
	JobID         string `json:"jobId"`
	AgentID       string `json:"agentId"`
	Status        int    `json:"status"`
	ExitCode      int    `json:"exitCode"`
	Output        string `json:"output"`
	ResultPayload string `json:"resultPayload,omitempty"`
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

func (c *HTTPClient) Register(req *RegisterRequest) error {
	if c.bound != nil {
		return fmt.Errorf("bound identity cannot use legacy registration")
	}
	slog.Info("registering agent", "agent_id", req.AgentID, "hostname", req.Hostname, "url", c.ServerURL+"/api/v1/agent/register")

	data, err := json.Marshal(req)
	if err != nil {
		return fmt.Errorf("marshal register request: %w", err)
	}

	httpReq, err := http.NewRequest(http.MethodPost, c.ServerURL+"/api/v1/agent/register", bytes.NewReader(data))
	if err != nil {
		return fmt.Errorf("build register request: %w", err)
	}
	httpReq.Header.Set("Content-Type", "application/json")
	if err := c.authHeader(httpReq); err != nil {
		return err
	}
	if c.registerSecret != "" {
		// Only used to bootstrap the very first token; afterwards the token itself is sent.
		httpReq.Header.Set("X-Agent-Register-Secret", c.registerSecret)
	}

	resp, err := c.httpClient.Do(httpReq)
	if err != nil {
		return fmt.Errorf("register: %w", err)
	}
	defer resp.Body.Close()

	body, err := readLimited(resp.Body, maxAPIResponseBytes)
	if err != nil {
		return fmt.Errorf("register: read response: %w", err)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("register returned %d: %s", resp.StatusCode, string(body))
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
		if err := json.Unmarshal(apiResp.Data, &registerResp); err == nil && registerResp.AgentToken != "" {
			c.SetAgentToken(registerResp.AgentToken)
			slog.Info("agent credential received", "agent_id", req.AgentID, "token_length", len(registerResp.AgentToken))
		}
	}

	slog.Info("agent registered successfully", "agent_id", req.AgentID)
	return nil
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

func (c *HTTPClient) GetConfig(agentID string) (map[string]string, error) {
	url := c.ServerURL + "/api/v1/agent/config?agentId=" + url.QueryEscape(agentID)
	req, err := http.NewRequest(http.MethodGet, url, nil)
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
