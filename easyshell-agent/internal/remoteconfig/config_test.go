package remoteconfig

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
)

func TestPollConfigV2AppliesLiveValuesAndTracksState(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/agent/config/v2" {
			t.Errorf("unexpected path %s", r.URL.Path)
		}
		if r.Header.Get("Authorization") != "Bearer agent-token" {
			t.Error("missing agent authorization")
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprint(w, `{"code":200,"data":{"hash":"sha256:abc","values":{"agent.heartbeat.interval":"45","agent.log.level":"debug","agent.unknown.key":"ignored"},"serverUrl":"https://example.test","mode":"legacy"}}`)
	}))
	defer server.Close()

	httpClient := client.NewHTTPClient(server.URL, "")
	httpClient.SetAgentToken("agent-token")
	applier := New(30, "info")
	logger := slog.New(slog.NewTextHandler(io.Discard, &slog.HandlerOptions{Level: applier}))
	if logger.Enabled(t.Context(), slog.LevelDebug) {
		t.Fatal("initial logger level is not info")
	}

	before := time.Now().Add(-time.Second)
	applier.Poll(t.Context(), httpClient, "ag_test")

	got := applier.Snapshot()
	if got.Interval != 45*time.Second || got.Hash != "sha256:abc" || got.LogLevel != slog.LevelDebug || !logger.Enabled(t.Context(), slog.LevelDebug) {
		t.Fatalf("applied settings = %+v", got)
	}
	parsed, err := time.Parse(time.RFC3339, got.AppliedAt)
	if err != nil || parsed.Before(before) || parsed.After(time.Now().Add(time.Second)) {
		t.Fatalf("appliedAt = %q, %v", got.AppliedAt, err)
	}
	select {
	case <-applier.IntervalChanged():
	default:
		t.Fatal("interval change not announced")
	}
	applier.Poll(t.Context(), httpClient, "ag_test")
	if applier.Snapshot() != got || len(applier.IntervalChanged()) != 0 {
		t.Fatal("identical version changed the snapshot or woke the scheduler")
	}
}

func TestPollFallsBackToLegacyConfig(t *testing.T) {
	var legacyCalls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/api/v1/agent/config/v2":
			w.WriteHeader(http.StatusNotFound)
			_, _ = fmt.Fprint(w, `{"code":404,"errorCode":"NOT_FOUND"}`)
		case "/api/v1/agent/config":
			legacyCalls.Add(1)
			if r.URL.Query().Get("agentId") != "ag test" {
				t.Errorf("agentId query = %q", r.URL.Query().Get("agentId"))
			}
			_, _ = fmt.Fprint(w, `{"code":200,"data":{"agent.heartbeat.interval":"20"}}`)
		default:
			t.Errorf("unexpected path %s", r.URL.Path)
		}
	}))
	defer server.Close()

	httpClient := client.NewHTTPClient(server.URL, "")
	httpClient.SetAgentToken("agent-token")
	applier := New(30, "warning")
	applier.Poll(t.Context(), httpClient, "ag test")

	want := Snapshot{Interval: 20 * time.Second, LogLevel: slog.LevelWarn}
	if got := applier.Snapshot(); legacyCalls.Load() != 1 || got != want {
		t.Fatalf("legacy calls=%d settings=%+v", legacyCalls.Load(), got)
	}
}

func TestPollDoesNotAmplifyConfigFailures(t *testing.T) {
	for _, tc := range []struct {
		name   string
		status int
		body   string
	}{
		{"auth", 401, `{"code":401}`},
		{"denied", 403, `{"code":403}`},
		{"missing-agent", 404, `{"code":404,"errorCode":"AGENT_NOT_FOUND"}`},
		{"ambiguous", 404, `{"code":404}`},
		{"wrong-code", 404, `{"code":403,"errorCode":"NOT_FOUND"}`},
		{"wrong-status", 503, `{"code":404,"errorCode":"NOT_FOUND"}`},
		{"proxy", 404, `<html></html>`},
		{"rate-limit", 429, `{"code":429}`},
		{"unavailable", 503, `{"code":503}`},
		{"gateway-timeout", 504, `{"code":504}`},
		{"damaged", 200, `{`},
		{"logical-error", 200, `{"code":403}`},
		{"disconnect", 0, ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var calls atomic.Int32
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				calls.Add(1)
				if r.URL.Path != "/api/v1/agent/config/v2" {
					fmt.Fprint(w, `{"code":200,"data":{"agent.heartbeat.interval":"5"}}`)
					return
				}
				if tc.status == 0 {
					panic(http.ErrAbortHandler)
				}
				w.WriteHeader(tc.status)
				fmt.Fprint(w, tc.body)
			}))
			defer server.Close()
			c := client.NewHTTPClient(server.URL, "")
			c.SetAgentToken("fixture")
			applier := New(30, "info")
			before := applier.Snapshot()
			applier.Poll(t.Context(), c, "ag")
			if calls.Load() != 1 || applier.Snapshot() != before {
				t.Fatalf("requests=%d settings=%+v", calls.Load(), applier.Snapshot())
			}
		})
	}
}

func TestPollClientDeadlineRetainsSettings(t *testing.T) {
	var calls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.URL.Path != "/api/v1/agent/config/v2" {
			t.Error("unexpected fallback after client deadline")
			return
		}
		select {
		case <-r.Context().Done():
		case <-time.After(2 * time.Second):
			t.Error("server did not observe client cancellation")
		}
	}))
	defer server.Close()
	a := New(45, "debug")
	before := a.Snapshot()
	ctx, cancel := context.WithTimeout(t.Context(), 250*time.Millisecond)
	defer cancel()
	a.Poll(ctx, client.NewHTTPClient(server.URL, ""), "ag")
	if !errors.Is(ctx.Err(), context.DeadlineExceeded) || calls.Load() != 1 || a.Snapshot() != before {
		t.Fatalf("deadline=%v calls=%d settings=%+v", ctx.Err(), calls.Load(), a.Snapshot())
	}
}

func TestPollKeepsVersionedOverridesAcrossMissingRoute(t *testing.T) {
	var calls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if calls.Add(1) == 1 {
			fmt.Fprint(w, `{"code":200,"data":{"hash":"v2","values":{"agent.heartbeat.interval":"45"}}}`)
			return
		}
		w.WriteHeader(http.StatusNotFound)
		fmt.Fprint(w, `{"code":404,"errorCode":"NOT_FOUND"}`)
	}))
	defer server.Close()
	c := client.NewHTTPClient(server.URL, "")
	c.SetAgentToken("fixture")
	a := New(30, "info")
	a.Poll(t.Context(), c, "ag")
	a.Poll(t.Context(), c, "ag")
	if got := a.Snapshot(); calls.Load() != 2 || got.Hash != "v2" || got.Interval != 45*time.Second {
		t.Fatal("lost versioned config or attempted a downgrade")
	}
}

func TestPollIgnoresInvalidValues(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprint(w, `{"code":200,"data":{"hash":"h1","values":{"agent.heartbeat.interval":"0","agent.log.level":"loud"}}}`)
	}))
	defer server.Close()

	httpClient := client.NewHTTPClient(server.URL, "")
	httpClient.SetAgentToken("agent-token")
	applier := New(30, "info")
	before := applier.Snapshot()
	applier.Poll(t.Context(), httpClient, "ag")
	if got := applier.Snapshot(); got != before {
		t.Fatalf("invalid settings applied: %+v", got)
	}
}

func TestLegacyFailureCannotOverrideLiveSettings(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/v1/agent/config/v2" {
			w.WriteHeader(http.StatusNotFound)
			fmt.Fprint(w, `{"code":404,"errorCode":"NOT_FOUND"}`)
			return
		}
		w.WriteHeader(http.StatusServiceUnavailable)
		fmt.Fprint(w, `{"code":200,"data":{"agent.heartbeat.interval":"5"}}`)
	}))
	defer server.Close()
	c := client.NewHTTPClient(server.URL, "")
	c.SetAgentToken("fixture")
	a := New(30, "info")
	before := a.Snapshot()
	a.Poll(t.Context(), c, "ag")
	if a.Snapshot() != before {
		t.Fatal("applied settings from unsuccessful legacy response")
	}
}

func TestFailedApplicationRetainsPreviousVersionAndCadence(t *testing.T) {
	var calls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if calls.Add(1) == 1 {
			fmt.Fprint(w, `{"code":200,"data":{"hash":"previous","values":{"agent.heartbeat.interval":"45","agent.log.level":"DEBUG"}}}`)
			return
		}
		fmt.Fprint(w, `{"code":200,"data":{"hash":"next","values":{"agent.heartbeat.interval":"5","agent.log.level":"loud"}}}`)
	}))
	defer server.Close()
	c := client.NewHTTPClient(server.URL, "")
	c.SetAgentToken("fixture")
	a := New(30, "info")
	a.Poll(t.Context(), c, "ag")
	previous := a.Snapshot()
	a.Poll(t.Context(), c, "ag")
	if previous.Hash != "previous" || previous.Interval != 45*time.Second || a.Snapshot() != previous || a.Level() != slog.LevelDebug {
		t.Fatal("failed application changed the effective settings or acknowledged the rejected version")
	}
}
