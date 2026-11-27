package main

import (
	"bytes"
	"encoding/json"
	"flag"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/ws"
)

// TestMain lets this test binary act as the real agent. The helper run starts
// main() in its own process so the test can send a real SIGTERM and observe the
// process group cleanup, which a same-process test cannot do.
func TestMain(m *testing.M) {
	if os.Getenv("EASYSHELL_AGENT_TEST_MAIN") == "1" {
		// The testing package parses its flags before TestMain runs; reset the
		// flag set so main() parses -config from the helper command line.
		flag.CommandLine = flag.NewFlagSet(os.Args[0], flag.ExitOnError)
		main()
		return
	}
	os.Exit(m.Run())
}

type reportedResult struct {
	JobID    string `json:"jobId"`
	Status   int    `json:"status"`
	ExitCode int    `json:"exitCode"`
	Output   string `json:"output"`
}

type shutdownStub struct {
	script string

	upgrader websocket.Upgrader
	sendOnce sync.Once
	results  chan reportedResult
}

func (s *shutdownStub) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	switch {
	case r.URL.Path == "/api/v1/agent/register":
		writeEnvelope(w, `{"agentToken":"test-token"}`)
	case r.URL.Path == "/api/v1/agent/config":
		writeEnvelope(w, `{}`)
	case r.URL.Path == "/api/v1/agent/heartbeat", r.URL.Path == "/api/v1/agent/jobs/log":
		writeEnvelope(w, `null`)
	case r.URL.Path == "/api/v1/agent/jobs/result":
		var result reportedResult
		if err := decodeJSON(r, &result); err != nil {
			http.Error(w, "bad result", http.StatusBadRequest)
			return
		}
		select {
		case s.results <- result:
		default:
		}
		writeEnvelope(w, `null`)
	case strings.HasPrefix(r.URL.Path, "/ws/agent/"):
		s.serveJobSocket(w, r)
	default:
		http.NotFound(w, r)
	}
}

func (s *shutdownStub) serveJobSocket(w http.ResponseWriter, r *http.Request) {
	conn, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer conn.Close()
	s.sendOnce.Do(func() {
		_ = conn.WriteJSON(ws.ExecuteMessage{
			Type:    "execute",
			JobID:   "job-shutdown",
			TaskID:  "task-shutdown",
			Script:  s.script,
			Timeout: 300,
		})
	})
	for {
		if _, _, err := conn.ReadMessage(); err != nil {
			return
		}
	}
}

func writeEnvelope(w http.ResponseWriter, data string) {
	w.Header().Set("Content-Type", "application/json")
	_, _ = fmt.Fprintf(w, `{"code":200,"message":"success","data":%s}`, data)
}

func decodeJSON(r *http.Request, target any) error {
	defer r.Body.Close()
	return json.NewDecoder(r.Body).Decode(target)
}

func TestEnsureFileRootAllowsSystemRootOnlyWithOptIn(t *testing.T) {
	if os.Geteuid() != 0 {
		t.Skip("agent requires a root-owned file root")
	}
	if err := ensureFileRoot("/", false); err == nil {
		t.Fatal("expected / to require allow-system-root")
	}
	if err := ensureFileRoot("/", true); err != nil {
		t.Fatalf("explicit system-root opt-in should be accepted: %v", err)
	}
}

func TestApplyLogLevelUpdatesLiveLevelVar(t *testing.T) {
	oldLevel := logLevelVar.Level()
	oldApplied := currentLogLevel()
	defer func() {
		logLevelVar.Set(oldLevel)
		appliedLogLevel.Store(oldApplied)
	}()

	setupLogger("info")
	if !applyLogLevel("DEBUG") {
		t.Fatal("debug level rejected")
	}
	if logLevelVar.Level() != slog.LevelDebug || currentLogLevel() != "debug" {
		t.Fatalf("level=%s applied=%q", logLevelVar.Level(), currentLogLevel())
	}
	if applyLogLevel("loud") {
		t.Fatal("invalid level accepted")
	}
	if logLevelVar.Level() != slog.LevelDebug || currentLogLevel() != "debug" {
		t.Fatal("invalid level changed the live logger")
	}
}

func TestSIGTERMStopsRunningTaskAndExitsWithin30Seconds(t *testing.T) {
	if os.Geteuid() != 0 {
		t.Skip("agent requires a root-owned file root")
	}
	pidFile := filepath.Join(t.TempDir(), "task.pid")
	script := "sleep 300 & echo $! > '" + pidFile + "'; wait"

	stub := &shutdownStub{
		script:  script,
		results: make(chan reportedResult, 4),
	}
	server := httptest.NewServer(stub)
	defer server.Close()

	root := filepath.Join(t.TempDir(), "files")
	configPath := filepath.Join(t.TempDir(), "agent.yaml")
	stateDir := t.TempDir()
	config := fmt.Sprintf("server:\n  url: %s\nagent:\n  id: ag_shutdown_test\n  token-file: %s\n  bootstrap-token-file: %s\n  file:\n    enabled: true\n    root: %s\nheartbeat:\n  interval: 60\nlog:\n  level: info\n",
		server.URL, filepath.Join(stateDir, "agent-token"), filepath.Join(stateDir, "bootstrap-token"), root)
	if err := os.WriteFile(configPath, []byte(config), 0600); err != nil {
		t.Fatal(err)
	}

	cmd := exec.Command(os.Args[0], "-config", configPath)
	cmd.Env = append(os.Environ(), "EASYSHELL_AGENT_TEST_MAIN=1")
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	waitCh := make(chan error, 1)
	go func() { waitCh <- cmd.Wait() }()
	defer func() {
		if cmd.ProcessState == nil {
			_ = cmd.Process.Kill()
			<-waitCh
		}
	}()

	pid := waitForTaskPID(t, pidFile, waitCh)
	start := time.Now()
	if err := cmd.Process.Signal(syscall.SIGTERM); err != nil {
		t.Fatalf("SIGTERM: %v", err)
	}

	var waitErr error
	select {
	case waitErr = <-waitCh:
	case <-time.After(30 * time.Second):
		_ = cmd.Process.Kill()
		<-waitCh
		t.Fatalf("agent did not exit within 30s after SIGTERM\nstdout:\n%s\nstderr:\n%s", stdout.String(), stderr.String())
	}
	if elapsed := time.Since(start); elapsed > 30*time.Second {
		t.Fatalf("shutdown took %s", elapsed)
	}
	if waitErr != nil {
		t.Fatalf("agent exit: %v\nstdout:\n%s\nstderr:\n%s", waitErr, stdout.String(), stderr.String())
	}

	select {
	case result := <-stub.results:
		if result.JobID != "job-shutdown" || result.Status != 3 {
			t.Fatalf("running task result = %+v, want failed status 3", result)
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("running task failure was not reported\nstdout:\n%s\nstderr:\n%s", stdout.String(), stderr.String())
	}

	waitForProcessGone(t, pid)
}

func waitForTaskPID(t *testing.T, pidFile string, waitCh <-chan error) int {
	t.Helper()
	deadline := time.Now().Add(15 * time.Second)
	for time.Now().Before(deadline) {
		select {
		case err := <-waitCh:
			t.Fatalf("agent exited before the task started: %v", err)
		default:
		}
		data, err := os.ReadFile(pidFile)
		if err == nil {
			pid, err := strconv.Atoi(strings.TrimSpace(string(data)))
			if err == nil && pid > 0 {
				return pid
			}
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("task did not start before timeout")
	return 0
}

func waitForProcessGone(t *testing.T, pid int) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if !processRunning(pid) {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("task process %d was left running after agent exit", pid)
}

func processRunning(pid int) bool {
	stat, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid))
	if err != nil {
		return false
	}
	// stat is "pid (comm) state ..."; comm may contain spaces or parentheses.
	end := bytes.LastIndexByte(stat, ')')
	if end < 0 || end+2 >= len(stat) {
		return false
	}
	fields := strings.Fields(string(stat[end+1:]))
	return len(fields) > 0 && fields[0] != "Z"
}
