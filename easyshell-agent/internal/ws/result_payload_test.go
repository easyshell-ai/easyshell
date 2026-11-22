package ws

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/executor"
)

func frame(code int, result, summary, evidence string) string {
	return fmt.Sprintf(`H2_RESULT {"schemaVersion":1,"resultCode":%d,"result":%q,"summary":%q,"evidence":%s}`,
		code, result, summary, evidence)
}

func TestExtractResultPayloadAcceptsOnlyOneValidFrame(t *testing.T) {
	valid := frame(0, "ISSUE_PRESENT", "found", `{"path":"/tmp/x"}`)
	tests := []struct {
		name  string
		lines []string
		want  bool
	}{
		{"present", []string{"log", valid}, true},
		{"not found", []string{frame(1, "ISSUE_NOT_FOUND", "absent", `{}`)}, true},
		{"inconclusive", []string{frame(2, "INCONCLUSIVE", "unknown", `{"reason":"denied"}`)}, true},
		{"no frame", []string{"plain", "log"}, false},
		{"duplicate identical", []string{valid, valid}, false},
		{"conflicting frames", []string{valid, frame(1, "ISSUE_NOT_FOUND", "absent", `{}`)}, false},
		{"malformed frame", []string{`H2_RESULT {"schemaVersion":1`}, false},
		{"malformed plus valid", []string{`H2_RESULT {broken}`, valid}, false},
		{"prefix requires separator", []string{`H2_RESULT{"schemaVersion":1}`}, false},
		{"wrong schema", []string{`H2_RESULT {"schemaVersion":2,"resultCode":0,"result":"ISSUE_PRESENT","summary":"x","evidence":{}}`}, false},
		{"schemas are not floats", []string{`H2_RESULT {"schemaVersion":1.0,"resultCode":0,"result":"ISSUE_PRESENT","summary":"x","evidence":{}}`}, false},
		{"code result mismatch", []string{frame(1, "ISSUE_PRESENT", "x", `{}`)}, false},
		{"unknown field", []string{`H2_RESULT {"schemaVersion":1,"resultCode":0,"result":"ISSUE_PRESENT","summary":"x","evidence":{},"extra":1}`}, false},
		{"missing evidence", []string{`H2_RESULT {"schemaVersion":1,"resultCode":0,"result":"ISSUE_PRESENT","summary":"x"}`}, false},
		{"evidence not object", []string{frame(0, "ISSUE_PRESENT", "x", `[]`)}, false},
		{"duplicate key", []string{`H2_RESULT {"schemaVersion":1,"schemaVersion":1,"resultCode":0,"result":"ISSUE_PRESENT","summary":"x","evidence":{}}`}, false},
		{"duplicate evidence key", []string{frame(0, "ISSUE_PRESENT", "x", `{"a":1,"a":2}`)}, false},
		{"leading whitespace", []string{" " + valid}, false},
		{"trailing log after frame", []string{valid, "late log"}, true},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			got := extractResultPayload(test.lines)
			if (got != "") != test.want {
				t.Fatalf("payload=%q want present=%v", got, test.want)
			}
			if test.want {
				var parsed map[string]any
				if err := json.Unmarshal([]byte(got), &parsed); err != nil {
					t.Fatalf("canonical payload is not JSON: %v", err)
				}
				if parsed["schemaVersion"] != float64(1) {
					t.Fatalf("schemaVersion changed: %+v", parsed)
				}
			}
		})
	}
}

func TestExtractResultPayloadBoundsSummaryAndTotalSize(t *testing.T) {
	if got := extractResultPayload([]string{frame(0, "ISSUE_PRESENT", strings.Repeat("x", 2000), `{}`)}); got == "" {
		t.Fatal("2000-character summary must be accepted")
	}
	if got := extractResultPayload([]string{frame(0, "ISSUE_PRESENT", strings.Repeat("x", 2001), `{}`)}); got != "" {
		t.Fatal("2001-character summary must be rejected")
	}
	oversize := frame(0, "ISSUE_PRESENT", "x", `{"blob":"`+strings.Repeat("a", maxResultPayloadBytes)+`"}`)
	if got := extractResultPayload([]string{oversize}); got != "" {
		t.Fatal("oversized payload must be rejected")
	}
}

func TestExtractResultPayloadRejectsDeepEvidence(t *testing.T) {
	deep := strings.Repeat(`{"a":`, maxResultJSONDepth+2) + `0` + strings.Repeat(`}`, maxResultJSONDepth+2)
	if got := extractResultPayload([]string{frame(0, "ISSUE_PRESENT", "x", deep)}); got != "" {
		t.Fatal("deep evidence must be rejected")
	}
}

func TestResultPayloadSurvivesTerminalOutputTruncation(t *testing.T) {
	var output jobOutput
	line := strings.Repeat("x", 32*1024)
	for i := 0; i < 40; i++ {
		output.appendLine(line)
	}
	output.appendLine(frame(0, "ISSUE_PRESENT", "still found", `{}`))
	text, truncated := output.result()
	if !truncated || text != "" {
		t.Fatalf("expected truncated empty output, got truncated=%v len=%d", truncated, len(text))
	}
	if payload := output.resultPayload(); payload == "" {
		t.Fatal("result payload must survive output truncation")
	}
}

func TestResultPayloadFrameFallsOutOfBoundedTail(t *testing.T) {
	var output jobOutput
	output.appendLine(frame(0, "ISSUE_PRESENT", "found", `{}`))
	for i := 0; i < 12; i++ {
		output.appendLine(strings.Repeat("y", 32*1024))
	}
	if payload := output.resultPayload(); payload != "" {
		t.Fatalf("frame no longer in bounded tail must not be used: %q", payload)
	}
}

func TestExecuteJobReportsPayloadOnWsAndHTTPShape(t *testing.T) {
	results := make(chan client.JobResultRequest, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v1/agent/jobs/result":
			var request client.JobResultRequest
			if err := json.NewDecoder(r.Body).Decode(&request); err != nil {
				t.Errorf("decode result: %v", err)
			}
			results <- request
		case "/api/v1/agent/jobs/log":
		default:
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"code":200,"data":null}`))
	}))
	defer server.Close()

	c := &Client{AgentID: "host", httpClient: client.NewHTTPClient(server.URL, ""), executor: executor.New()}
	script := "printf '%s\\n' '" + frame(1, "ISSUE_NOT_FOUND", "no marker", `{"checked":"/tmp/x"}`) + "'"
	c.executeJob(context.Background(), ExecuteMessage{JobID: "job-normal", Script: script, Timeout: 10})

	select {
	case request := <-results:
		if request.Status != 2 || request.ExitCode != 0 {
			t.Fatalf("status/exit changed: %+v", request)
		}
		if request.ResultPayload == "" {
			t.Fatal("HTTP result payload missing")
		}
		if request.Output == "" || strings.Contains(request.Output, `"schemaVersion"`) == false {
			t.Fatalf("output semantics changed: %q", request.Output)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("result not reported")
	}
}

func TestExecuteJobKeepsNonZeroStatusAndPayload(t *testing.T) {
	results := make(chan client.JobResultRequest, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/v1/agent/jobs/result" {
			var request client.JobResultRequest
			_ = json.NewDecoder(r.Body).Decode(&request)
			results <- request
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"code":200,"data":null}`))
	}))
	defer server.Close()

	c := &Client{AgentID: "host", httpClient: client.NewHTTPClient(server.URL, ""), executor: executor.New()}
	script := "printf '%s\\n' '" + frame(0, "ISSUE_PRESENT", "still present", `{}`) + "'; exit 2"
	c.executeJob(context.Background(), ExecuteMessage{JobID: "job-nonzero", Script: script, Timeout: 10})

	select {
	case request := <-results:
		if request.Status != 3 || request.ExitCode != 2 {
			t.Fatalf("status/exit changed: %+v", request)
		}
		if request.ResultPayload == "" {
			t.Fatal("payload missing on non-zero exit")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("result not reported")
	}
}

func TestExecuteJobTimeoutKeepsStatusAndOnlyCompletePayload(t *testing.T) {
	results := make(chan client.JobResultRequest, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/v1/agent/jobs/result" {
			var request client.JobResultRequest
			_ = json.NewDecoder(r.Body).Decode(&request)
			results <- request
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"code":200,"data":null}`))
	}))
	defer server.Close()

	c := &Client{AgentID: "host", httpClient: client.NewHTTPClient(server.URL, ""), executor: executor.New()}
	script := "printf '%s\\n' '" + frame(2, "INCONCLUSIVE", "timed out after check started", `{}`) + "'; sleep 30"
	c.executeJob(context.Background(), ExecuteMessage{JobID: "job-timeout", Script: script, Timeout: 1})

	select {
	case request := <-results:
		if request.Status != 4 {
			t.Fatalf("timeout status changed: %+v", request)
		}
		if request.ResultPayload == "" {
			t.Fatal("complete frame printed before timeout must be kept")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("result not reported")
	}
}

func TestExecuteJobTimeoutWithoutFrameHasNoPayload(t *testing.T) {
	results := make(chan client.JobResultRequest, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/v1/agent/jobs/result" {
			var request client.JobResultRequest
			_ = json.NewDecoder(r.Body).Decode(&request)
			results <- request
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"code":200,"data":null}`))
	}))
	defer server.Close()

	c := &Client{AgentID: "host", httpClient: client.NewHTTPClient(server.URL, ""), executor: executor.New()}
	c.executeJob(context.Background(), ExecuteMessage{JobID: "job-timeout-empty", Script: "sleep 30", Timeout: 1})

	select {
	case request := <-results:
		if request.Status != 4 || request.ResultPayload != "" {
			t.Fatalf("expected timeout without payload: %+v", request)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("result not reported")
	}
}
