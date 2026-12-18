package ws

import (
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"math/rand/v2"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/gorilla/websocket"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/executor"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/fileserver"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/hostaction"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/terminal"
)

const (
	// Reconnect backoff: fixed 5s forever hammered a struggling server and never gave up.
	minReconnectDelay    = 2 * time.Second
	maxReconnectDelay    = 60 * time.Second
	stableConnection     = 60 * time.Second
	readDeadline         = 90 * time.Second
	maxMessageBytes      = 4 * 1024 * 1024
	maxConcurrentJobs    = 8
	pingInterval         = 30 * time.Second
	pingWriteTimeout     = 10 * time.Second
	resultReportAttempts = 3
	resultReportDeadline = 32 * time.Second
)

type Client struct {
	MigrationSession string
	ServerURL        string
	AgentID          string
	httpClient       *client.HTTPClient
	executor         *executor.Executor
	termManager      *terminal.Manager
	fileHandler      *fileserver.Handler
	hostActions      *hostaction.Handler
	conn             *websocket.Conn
	mu               sync.Mutex
	jobs             chan struct{}
	downloads        chan struct{}
	writeCh          chan outbound
	writerDone       chan struct{}
	jobsMu           sync.Mutex
	cancelMu         sync.Mutex
	jobCancels       map[string]context.CancelFunc
	jobsWG           sync.WaitGroup
	stopping         bool
}

type outbound struct {
	data []byte
	done chan error
}

type ExecuteMessage struct {
	Type    string `json:"type"`
	JobID   string `json:"jobId"`
	TaskID  string `json:"taskId"`
	Script  string `json:"script"`
	Timeout int    `json:"timeout"`
}

type LogMessage struct {
	Type  string `json:"type"`
	JobID string `json:"jobId"`
	Log   string `json:"log"`
}

type ResultMessage struct {
	Type           string                `json:"type"`
	JobID          string                `json:"jobId"`
	Status         int                   `json:"status"`
	ExitCode       int                   `json:"exitCode"`
	Output         string                `json:"output"`
	OutputCoverage client.OutputCoverage `json:"outputCoverage"`
	ResultPayload  string                `json:"resultPayload,omitempty"`
}

// HostActionMessage is the server -> agent lifecycle action frame.
type HostActionMessage struct {
	Type         string `json:"type"`
	ActionID     string `json:"actionId"`
	Action       string `json:"action"`
	DelaySeconds int    `json:"delaySeconds"`
}

// HostActionResultMessage is the agent -> server acknowledgement.
type HostActionResultMessage struct {
	Type     string `json:"type"`
	ActionID string `json:"actionId"`
	Status   string `json:"status"`
	Detail   string `json:"detail,omitempty"`
}

// SetHostActionHandler installs the lifecycle action executor. Tests and
// embedders that do not need host actions may leave it unset.
func (c *Client) SetHostActionHandler(handler *hostaction.Handler) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.hostActions = handler
}

func NewClient(serverURL string, agentID string, httpClient *client.HTTPClient, exec *executor.Executor, fileHandler *fileserver.Handler) *Client {
	return &Client{
		ServerURL:   serverURL,
		AgentID:     agentID,
		httpClient:  httpClient,
		executor:    exec,
		termManager: terminal.NewManager(),
		fileHandler: fileHandler,
		jobs:        make(chan struct{}, maxConcurrentJobs),
		downloads:   make(chan struct{}, 2),
		jobCancels:  make(map[string]context.CancelFunc),
	}
}

func (c *Client) beginJob() bool {
	c.jobsMu.Lock()
	defer c.jobsMu.Unlock()
	if c.stopping {
		return false
	}
	c.jobsWG.Add(1)
	return true
}

// Wait stops accepting new jobs and waits for running jobs, including their
// terminal result report. It returns false when ctx ends first; callers must
// then kill the task process groups and give reporting one last short window.
func (c *Client) Wait(ctx context.Context) bool {
	c.jobsMu.Lock()
	c.stopping = true
	c.jobsMu.Unlock()
	done := make(chan struct{})
	go func() {
		c.jobsWG.Wait()
		close(done)
	}()
	select {
	case <-done:
		return true
	case <-ctx.Done():
		return false
	}
}

func (c *Client) Start(ctx context.Context) {
	delay := minReconnectDelay
	var outage time.Time
	for ctx.Err() == nil {
		connectedFor, err := c.connectAndListen(ctx)
		if ctx.Err() != nil {
			return
		}
		if err != nil {
			slog.Error("websocket connection error", "error", err)
		}
		if outage.IsZero() || connectedFor >= stableConnection {
			outage = time.Now()
		}
		delay = nextReconnectDelay(delay, connectedFor)
		wait := reconnectWait(delay, time.Since(outage))
		select {
		case <-ctx.Done():
			return
		case <-time.After(wait):
			slog.Info("reconnecting websocket...", "delay", wait.String())
		}
	}
}

// nextReconnectDelay resets the backoff after a connection stayed up long enough
// to count as healthy, so a brief outage after hours online does not wait a minute.
func nextReconnectDelay(current, connectedFor time.Duration) time.Duration {
	if connectedFor >= stableConnection {
		return minReconnectDelay
	}
	next := current * 2
	if next > maxReconnectDelay {
		next = maxReconnectDelay
	}
	return next
}

// Keep short outages within one normal heartbeat of the next retry. Sustained
// outages retain the original one-minute average to bound server load.
func reconnectWait(delay, outage time.Duration) time.Duration {
	if outage < 3*time.Minute {
		// Spread the first fleet-wide reconnect over several seconds. Keep
		// the minimum pause and the upper bound for sustained short outages.
		lower := min(delay, pingInterval) / 2
		upper := min(max(delay, 6*time.Second), pingInterval)
		return lower + time.Duration(rand.Int64N(int64(upper-lower)+1))
	}
	spread := int64(delay) / 5
	return delay + time.Duration(rand.Int64N(2*spread+1)) - time.Duration(spread)
}

func (c *Client) connectAndListen(ctx context.Context) (time.Duration, error) {
	if err := c.httpClient.RefreshToken(ctx, true); err != nil {
		return 0, err
	}
	wsURL := c.buildWSURL()
	slog.Info("connecting websocket", "url", wsURL)

	header := http.Header{}
	if token := c.httpClient.AgentToken(); token != "" {
		header.Set("Authorization", "Bearer "+token)
	}
	if c.MigrationSession != "" {
		header.Set("X-EasyShell-Migration", c.MigrationSession)
	}

	// Gorilla's DialContext sets deadlines but a stalled HTTP upgrade may not see cancellation.
	dialer := *websocket.DefaultDialer
	var stopClose func() bool
	dialer.NetDialContext = func(dialCtx context.Context, network, addr string) (net.Conn, error) {
		socket, err := (&net.Dialer{}).DialContext(dialCtx, network, addr)
		if err == nil {
			stopClose = context.AfterFunc(ctx, func() { _ = socket.Close() })
		}
		return socket, err
	}
	conn, _, err := dialer.DialContext(ctx, wsURL, header)
	if stopClose != nil {
		defer stopClose()
	}
	if err != nil {
		return 0, fmt.Errorf("dial: %w", err)
	}
	connectedAt := time.Now()

	// One writer owns every data frame. Callers only enqueue; the read path and
	// ping control frames never wait for a slow socket write.
	writeCh := make(chan outbound, 256)
	writerDone := make(chan struct{})
	c.mu.Lock()
	c.conn = conn
	c.writeCh = writeCh
	c.writerDone = writerDone
	c.mu.Unlock()
	go writeLoop(conn, writeCh, writerDone)
	defer func() {
		c.mu.Lock()
		if c.writeCh == writeCh {
			c.writeCh = nil
			c.writerDone = nil
		}
		c.mu.Unlock()
		close(writerDone)
	}()

	conn.SetReadLimit(maxMessageBytes)
	slog.Info("websocket connected")

	defer c.close()

	// Reset the read deadline on every pong so a half-open connection is detected.
	conn.SetPongHandler(func(appData string) error {
		_ = conn.SetReadDeadline(time.Now().Add(readDeadline))
		slog.Debug("pong received")
		return nil
	})
	_ = conn.SetReadDeadline(time.Now().Add(readDeadline))

	// Start ping goroutine to keep connection alive. pingDone is closed when the
	// read loop below returns, which is the only reliable signal that this
	// connection is over: without it a flapping connection strands one goroutine
	// per attempt, spinning on an empty ticker until the process shuts down.
	pingDone := make(chan struct{})
	defer close(pingDone)
	go pingLoop(ctx, conn, pingDone, pingInterval)

	for {
		select {
		case <-ctx.Done():
			return time.Since(connectedAt), nil
		default:
			_, message, err := conn.ReadMessage()
			if err != nil {
				return time.Since(connectedAt), fmt.Errorf("read: %w", err)
			}
			c.handleMessage(ctx, message)
		}
	}
}

// pingLoop heartbeats one connection every interval until its read loop
// finishes (done), the context is cancelled, or a write fails. conn is the
// connection owned by the caller, so a loop belonging to a dead connection can
// never ping its successor. WriteControl is the one writer that is safe to run
// concurrently with sendJSON, so the heartbeat needs no lock.
func pingLoop(ctx context.Context, conn *websocket.Conn, done <-chan struct{}, interval time.Duration) {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-done:
			return
		case <-ctx.Done():
			return
		case <-ticker.C:
			if err := conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(pingWriteTimeout)); err != nil {
				slog.Warn("ping send failed", "error", err)
				_ = conn.Close()
				return
			}
			slog.Debug("ping sent")
		}
	}
}

func (c *Client) handleMessage(ctx context.Context, data []byte) {
	var msg map[string]interface{}
	if err := json.Unmarshal(data, &msg); err != nil {
		slog.Error("failed to parse message", "error", err)
		return
	}

	msgType, _ := msg["type"].(string)
	switch msgType {
	case "cancel":
		var cancelMsg struct {
			JobID string `json:"jobId"`
		}
		if err := json.Unmarshal(data, &cancelMsg); err != nil || cancelMsg.JobID == "" {
			slog.Warn("failed to parse cancel message", "error", err)
			return
		}
		c.cancelMu.Lock()
		cancel := c.jobCancels[cancelMsg.JobID]
		c.cancelMu.Unlock()
		if cancel != nil {
			cancel()
			slog.Info("job cancellation requested", "job_id", cancelMsg.JobID)
		}
	case "execute":
		var execMsg ExecuteMessage
		if err := json.Unmarshal(data, &execMsg); err != nil {
			slog.Error("failed to parse execute message", "error", err)
			return
		}
		select {
		case c.jobs <- struct{}{}:
			if !c.beginJob() {
				<-c.jobs
				slog.Warn("agent is shutting down, rejecting job", "job_id", execMsg.JobID)
				c.reportResult(ctx, localFailure(execMsg.JobID, "agent is shutting down"))
				return
			}
			go func() {
				defer func() {
					<-c.jobs
					c.jobsWG.Done()
				}()
				c.executeJob(ctx, execMsg)
			}()
		default:
			// Never let the server exhaust the agent with concurrent jobs.
			slog.Warn("too many concurrent jobs, rejecting", "job_id", execMsg.JobID)
			// Report synchronously with a fixed deadline rather than spawning an
			// unbounded goroutine for every rejected execute frame.
			c.reportResult(ctx, localFailure(execMsg.JobID, "agent is busy: too many concurrent jobs"))
		}
	case "terminal_open", "terminal_input", "terminal_resize", "terminal_close":
		c.handleTerminalMessage(data, msg)
	case "file_download":
		c.handleDownloadMessage(data)
	case "file_list", "file_upload_start", "file_upload_chunk", "file_mkdir", "file_delete", "file_rename":
		c.handleFileMessage(data)
	case "host_action":
		c.handleHostAction(ctx, data)
	default:
		slog.Warn("unknown message type", "type", msgType)
	}
}

func (c *Client) handleHostAction(ctx context.Context, data []byte) {
	var msg HostActionMessage
	if err := json.Unmarshal(data, &msg); err != nil {
		slog.Error("failed to parse host action message", "error", err)
		return
	}
	c.mu.Lock()
	handler := c.hostActions
	c.mu.Unlock()
	if handler == nil {
		slog.Warn("host action received but the agent has no executor", "action", msg.Action)
		return
	}
	handler.Handle(ctx, msg.ActionID, msg.Action, msg.DelaySeconds, func(result hostaction.Result) error {
		return c.sendJSON(HostActionResultMessage{
			Type:     "host_action_result",
			ActionID: result.ActionID,
			Status:   result.Status,
			Detail:   result.Detail,
		})
	})
}

func localFailure(jobID, detail string) ResultMessage {
	return ResultMessage{Type: "result", JobID: jobID, Status: 3, ExitCode: -1,
		Output: detail, OutputCoverage: client.OutputMissing}
}

func (c *Client) executeJob(ctx context.Context, msg ExecuteMessage) {
	defer func() {
		if r := recover(); r != nil {
			slog.Error("PANIC in executeJob - recovered", "job_id", msg.JobID, "panic", r)
			c.reportResult(ctx, localFailure(msg.JobID, fmt.Sprintf("agent panic: %v", r)))
		}
	}()

	slog.Info("executing job", "job_id", msg.JobID, "task_id", msg.TaskID, "timeout", msg.Timeout, "script_length", len(msg.Script))

	timeout := time.Duration(msg.Timeout) * time.Second
	if timeout == 0 {
		timeout = 10 * time.Minute
	}
	jobCtx, cancelJob := context.WithCancel(ctx)
	defer cancelJob()
	c.cancelMu.Lock()
	if c.jobCancels == nil {
		c.jobCancels = make(map[string]context.CancelFunc)
	}
	c.jobCancels[msg.JobID] = cancelJob
	c.cancelMu.Unlock()
	defer func() {
		c.cancelMu.Lock()
		delete(c.jobCancels, msg.JobID)
		c.cancelMu.Unlock()
	}()
	execCtx, cancel := context.WithTimeout(jobCtx, timeout)
	defer cancel()

	var output jobOutput
	batcher := newLogBatcher(
		func(batch string) error {
			return c.sendJSON(LogMessage{Type: "log", JobID: msg.JobID, Log: batch})
		},
		func(batch string) {
			_ = c.httpClient.ReportJobLog(msg.JobID, batch)
		},
	)
	defer batcher.close()

	onLog := func(line string) {
		output.appendLine(line)
		batcher.add(line)
	}

	slog.Info("starting script execution", "job_id", msg.JobID)
	exitCode, capture, err := c.executor.ExecuteWithCallback(execCtx, msg.Script, onLog)
	batcher.close()
	slog.Info("script execution completed", "job_id", msg.JobID, "exit_code", exitCode, "error", err)

	result := output.terminalResult(msg.JobID, exitCode, capture, err, execCtx.Err())
	slog.Info("sending job result", "job_id", msg.JobID, "status", result.Status, "output_length", len(result.Output), "output_coverage", result.OutputCoverage, "result_payload_present", result.ResultPayload != "")
	c.reportResult(ctx, result)
}

func (o *jobOutput) terminalResult(jobID string, exitCode int, capture executor.Capture, err, ctxErr error) ResultMessage {
	const statusSuccess = 2
	const statusFailed = 3
	const statusTimeout = 4

	fullOutput, truncated := o.result()

	status := statusSuccess
	cancelled := ctxErr == context.Canceled
	if ctxErr == context.DeadlineExceeded {
		status = statusTimeout
	} else if cancelled || err != nil || exitCode != 0 {
		status = statusFailed
	}
	result := ResultMessage{Type: "result", JobID: jobID, Status: status, ExitCode: exitCode,
		Output: fullOutput, ResultPayload: o.resultPayload()}
	// Decide coverage before adding diagnostics. A normal nonzero exit can
	// still have fully captured output; an exit code alone is not output.
	switch {
	case truncated || capture.Truncated:
		result.OutputCoverage = client.OutputTruncated
		result.Output = resultOutputTruncated
		return result
	case capture.Failed || err != nil || strings.TrimSpace(fullOutput) == "":
		result.OutputCoverage = client.OutputMissing
	case ctxErr != nil || exitCode < 0 || !utf8.ValidString(fullOutput):
		result.OutputCoverage = client.OutputTruncated
	default:
		result.OutputCoverage = client.OutputComplete
	}
	var detail string
	switch {
	case cancelled:
		detail = "[AGENT] execution cancelled by server"
	case err != nil:
		detail = err.Error()
	case exitCode != 0:
		detail = fmt.Sprintf("exit code: %d", exitCode)
	}
	if detail != "" {
		if result.Output != "" {
			result.Output += "\n"
		}
		result.Output += detail
	}
	return result
}

// maxResultBytes stays below the server's 1,000,000-character safeOutput limit so JSON
// escaping still fits. When exceeded, the terminal result is replaced by one notice; the
// streamed log (server keeps its tail) remains the way to inspect the full output.
const maxResultBytes = 900 * 1024

const resultOutputTruncated = "[AGENT] Output exceeded limit; see streamed log"

type jobOutput struct {
	mu        sync.Mutex
	lines     []string
	size      int
	truncated bool
	tail      []string
	tailSize  int
}

func (o *jobOutput) appendLine(line string) {
	o.mu.Lock()
	defer o.mu.Unlock()
	// The security result must survive the terminal-output cap, so take the raw
	// line into the bounded tail before the truncation check below.
	o.appendTailLocked(line)
	if o.truncated {
		return
	}
	added := len(line)
	if len(o.lines) > 0 {
		added++
	}
	if o.size+added > maxResultBytes {
		o.truncated = true
		o.lines = nil
		o.size = 0
		return
	}
	o.lines = append(o.lines, line)
	o.size += added
}

// appendTailLocked keeps the last maxResultTailBytes of raw lines. A single
// overlong line cannot contain a valid 64 KiB frame and is discarded.
func (o *jobOutput) appendTailLocked(line string) {
	if len(line) > maxResultTailBytes {
		o.tail = nil
		o.tailSize = 0
		return
	}
	added := len(line)
	if len(o.tail) > 0 {
		added++
	}
	o.tail = append(o.tail, line)
	o.tailSize += added
	for o.tailSize > maxResultTailBytes && len(o.tail) > 1 {
		removed := len(o.tail[0])
		if len(o.tail) > 1 {
			removed++
		}
		o.tail = o.tail[1:]
		o.tailSize -= removed
	}
}

func (o *jobOutput) result() (string, bool) {
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.truncated {
		return "", true
	}
	return strings.Join(o.lines, "\n"), false
}

// resultPayload returns the validated H2 frame stored in the raw tail, or ""
// when the frame is missing, duplicated, malformed, conflicting or oversized.
func (o *jobOutput) resultPayload() string {
	o.mu.Lock()
	defer o.mu.Unlock()
	return extractResultPayload(o.tail)
}

// A successful WS write is not a server acknowledgement. After reconnect an old job's
// result may reach a different connection and be rejected there. Always also submit the
// same evidence over authenticated HTTP, whose server validator checks the frozen
// generation and original attempt auth kind. Never change the job ID or execute again.
func (c *Client) reportResult(ctx context.Context, result ResultMessage) {
	if err := c.sendJSON(result); err != nil {
		slog.Debug("ws result write failed; reporting original job via HTTP", "job_id", result.JobID)
	}
	// Execution cancellation must not discard already-produced terminal evidence, while
	// the separate report deadline prevents a shutdown or failed server waiting forever.
	reportCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), resultReportDeadline)
	defer cancel()
	err := reportResultHTTP(reportCtx, result, c.AgentID, c.httpClient.ReportJobResultContext, 250*time.Millisecond)
	if err != nil {
		slog.Warn("job result remains unconfirmed; inspect original job, do not execute again", "job_id", result.JobID)
	}
}

func reportResultHTTP(ctx context.Context, result ResultMessage, agentID string,
	submit func(context.Context, *client.JobResultRequest) error, retryDelay time.Duration) error {
	request := client.JobResultRequest{JobID: result.JobID, AgentID: agentID,
		Status: result.Status, ExitCode: result.ExitCode, Output: result.Output,
		OutputCoverage: result.OutputCoverage, ResultPayload: result.ResultPayload}
	var err error
	for attempt := 0; attempt < resultReportAttempts; attempt++ {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		// Each submission carries the identical terminal evidence, even after a lost HTTP
		// response. HTTP 200 is receipt only: current server may silently reject evidence.
		copy := request
		err = submit(ctx, &copy)
		if err == nil {
			return nil
		}
		if attempt+1 < resultReportAttempts {
			timer := time.NewTimer(retryDelay)
			select {
			case <-ctx.Done():
				timer.Stop()
				return ctx.Err()
			case <-timer.C:
			}
		}
	}
	return err
}

func (c *Client) sendJSON(v interface{}) error {
	data, err := json.Marshal(v)
	if err != nil {
		return err
	}
	c.mu.Lock()
	writeCh := c.writeCh
	writerDone := c.writerDone
	conn := c.conn
	c.mu.Unlock()
	if writeCh == nil {
		// Direct construction (tests and bootstrapping) has no writer goroutine.
		if conn == nil {
			return fmt.Errorf("no connection")
		}
		if err := conn.SetWriteDeadline(time.Now().Add(pingWriteTimeout)); err != nil {
			return err
		}
		return conn.WriteMessage(websocket.TextMessage, data)
	}
	select {
	case writeCh <- outbound{data: data}:
		return nil
	case <-writerDone:
		return fmt.Errorf("connection closed")
	case <-time.After(pingWriteTimeout):
		return fmt.Errorf("write queue timeout")
	}
}

func writeLoop(conn *websocket.Conn, writeCh <-chan outbound, done <-chan struct{}) {
	for {
		select {
		case out := <-writeCh:
			err := conn.SetWriteDeadline(time.Now().Add(pingWriteTimeout))
			if err == nil {
				err = conn.WriteMessage(websocket.TextMessage, out.data)
			}
			if out.done != nil {
				out.done <- err
			}
			if err != nil {
				slog.Debug("websocket write failed", "error", err)
				_ = conn.Close()
				return
			}
		case <-done:
			return
		}
	}
}

func (c *Client) handleTerminalMessage(data []byte, msg map[string]interface{}) {
	sessionID, _ := msg["sessionId"].(string)
	msgType, _ := msg["type"].(string)

	err := c.termManager.HandleMessage(data, func(output []byte) {
		payload := map[string]interface{}{
			"type":      "terminal_output",
			"sessionId": sessionID,
			"data":      string(output),
		}
		if sendErr := c.sendJSON(payload); sendErr != nil {
			slog.Debug("failed to send terminal output", "error", sendErr)
		}
	})
	if err != nil {
		slog.Error("terminal message error", "error", err)
		errPayload := map[string]interface{}{
			"type":      "terminal_error",
			"sessionId": sessionID,
			"data":      err.Error(),
		}
		_ = c.sendJSON(errPayload)
		return
	}

	if msgType == "terminal_open" {
		readyPayload := map[string]interface{}{
			"type":      "terminal_ready",
			"sessionId": sessionID,
		}
		if sendErr := c.sendJSON(readyPayload); sendErr != nil {
			slog.Error("failed to send terminal_ready", "error", sendErr)
		}
	}
}

func (c *Client) handleDownloadMessage(data []byte) {
	select {
	case c.downloads <- struct{}{}:
		go func() {
			defer func() { <-c.downloads }()
			c.handleFileMessage(data)
		}()
	default:
		var req struct {
			RequestID string `json:"requestId"`
		}
		_ = json.Unmarshal(data, &req)
		_ = c.sendJSON(map[string]interface{}{
			"type":      "file_result",
			"requestId": req.RequestID,
			"success":   false,
			"error":     "too many concurrent downloads",
		})
	}
}

func (c *Client) handleFileMessage(data []byte) {
	c.fileHandler.HandleMessage(data, func(resp interface{}) {
		if err := c.sendJSON(resp); err != nil {
			slog.Error("failed to send file response", "error", err)
		}
	})
}

func (c *Client) close() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.conn != nil {
		c.termManager.CloseAll()
		_ = c.conn.Close()
		c.conn = nil
	}
}

func (c *Client) buildWSURL() string {
	endpoint := c.ServerURL
	endpoint = strings.Replace(endpoint, "https://", "wss://", 1)
	endpoint = strings.Replace(endpoint, "http://", "ws://", 1)
	// The agent id ends up in the request path, so it has to be escaped: an id containing
	// "/" or ".." would otherwise change which endpoint is addressed.
	return endpoint + "/ws/agent/" + url.PathEscape(c.AgentID)
}
