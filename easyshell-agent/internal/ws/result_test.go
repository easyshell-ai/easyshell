package ws

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
	"github.com/gorilla/websocket"
)

func TestResultAlwaysUsesHTTPAfterSuccessfulWriteToReplacementConnection(t *testing.T) {
	wsResults := make(chan ResultMessage, 1)
	httpResults := make(chan client.JobResultRequest, 1)
	upgrader := websocket.Upgrader{}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/replacement" {
			conn, err := upgrader.Upgrade(w, r, nil)
			if err != nil {
				return
			}
			defer conn.Close()
			var result ResultMessage
			if conn.ReadJSON(&result) == nil {
				wsResults <- result
			}
			return // deliberately no result ACK, like the existing server
		}
		if r.URL.Path != "/api/v1/agent/jobs/result" || r.Header.Get("Authorization") != "Bearer installation-token" {
			t.Errorf("unexpected result request: %s", r.URL.Path)
			http.Error(w, "rejected", http.StatusForbidden)
			return
		}
		var result client.JobResultRequest
		if err := json.NewDecoder(r.Body).Decode(&result); err != nil {
			t.Error(err)
		}
		httpResults <- result
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"code":200,"data":null}`))
	}))
	defer server.Close()
	conn, _, err := websocket.DefaultDialer.Dial("ws"+strings.TrimPrefix(server.URL, "http")+"/replacement", nil)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	httpClient := client.NewHTTPClient(server.URL, "")
	httpClient.SetAgentToken("installation-token")
	c := &Client{AgentID: "original-host", httpClient: httpClient, conn: conn}
	result := ResultMessage{Type: "result", JobID: "original-job", Status: 2, ExitCode: 0, Output: "original evidence", OutputCoverage: client.OutputComplete}
	c.reportResult(context.Background(), result)
	select {
	case got := <-wsResults:
		if got != result {
			t.Fatalf("WS evidence changed: %+v", got)
		}
	case <-time.After(time.Second):
		t.Fatal("WS result missing")
	}
	select {
	case got := <-httpResults:
		if got.JobID != result.JobID || got.AgentID != c.AgentID || got.Status != result.Status || got.Output != result.Output || got.OutputCoverage != result.OutputCoverage {
			t.Fatalf("HTTP evidence changed: %+v", got)
		}
	case <-time.After(time.Second):
		t.Fatal("HTTP result missing after successful WS write")
	}
}

func TestResultCoverageOnBothWireFormats(t *testing.T) {
	for _, coverage := range []client.OutputCoverage{client.OutputComplete, client.OutputTruncated, client.OutputMissing} {
		check := func(frame any) {
			t.Helper()
			data, err := json.Marshal(frame)
			if err != nil {
				t.Fatal(err)
			}
			var fields map[string]any
			if err := json.Unmarshal(data, &fields); err != nil || fields["outputCoverage"] != string(coverage) {
				t.Fatalf("coverage=%s frame=%s err=%v", coverage, data, err)
			}
		}
		result := ResultMessage{Type: "result", JobID: "job", OutputCoverage: coverage}
		check(result)
		err := reportResultHTTP(context.Background(), result, "host", func(_ context.Context, request *client.JobResultRequest) error {
			check(request)
			return nil
		}, 0)
		if err != nil {
			t.Fatal(err)
		}
	}
}

func TestResultRetryIsBoundedAndNeverChangesOriginalEvidence(t *testing.T) {
	result := ResultMessage{JobID: "existing-job", Status: 3, ExitCode: 7, Output: "evidence", OutputCoverage: client.OutputTruncated}
	calls := 0
	err := reportResultHTTP(context.Background(), result, "host", func(_ context.Context, request *client.JobResultRequest) error {
		calls++
		if request.JobID != result.JobID || request.Output != result.Output || request.ExitCode != 7 || request.OutputCoverage != client.OutputTruncated {
			t.Fatalf("result changed on attempt %d: %+v", calls, request)
		}
		request.JobID = "mutated-by-test" // next retry must still use the original ID
		request.OutputCoverage = client.OutputComplete
		return errors.New("lost response")
	}, 0)
	if err == nil || calls != 3 {
		t.Fatalf("err=%v calls=%d", err, calls)
	}
}

func TestResultRetryStopsAfterReceiptOrDeadline(t *testing.T) {
	for _, success := range []bool{true, false} {
		ctx, cancel := context.WithCancel(context.Background())
		calls := 0
		err := reportResultHTTP(ctx, ResultMessage{JobID: "existing"}, "host", func(_ context.Context, _ *client.JobResultRequest) error {
			calls++
			if success {
				return nil
			}
			cancel()
			return errors.New("unavailable")
		}, time.Hour)
		cancel()
		if calls != 1 || (success && err != nil) || (!success && !errors.Is(err, context.Canceled)) {
			t.Fatalf("success=%v calls=%d err=%v", success, calls, err)
		}
	}
}
