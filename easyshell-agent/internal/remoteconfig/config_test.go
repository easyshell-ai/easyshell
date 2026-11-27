package remoteconfig

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
)

type fakeHeartbeat struct {
	mu       sync.Mutex
	interval time.Duration
}

func (f *fakeHeartbeat) UpdateInterval(interval time.Duration) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.interval = interval
}

func (f *fakeHeartbeat) value() time.Duration {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.interval
}

func TestPollConfigV2AppliesLiveValuesAndTracksState(t *testing.T) {
	var sawAuth string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/agent/config/v2" {
			t.Errorf("unexpected path %s", r.URL.Path)
		}
		sawAuth = r.Header.Get("Authorization")
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprint(w, `{"code":200,"data":{"hash":"sha256:abc","values":{"agent.heartbeat.interval":"45","agent.log.level":"debug","agent.unknown.key":"ignored"},"serverUrl":"https://example.test","mode":"legacy"}}`)
	}))
	defer server.Close()

	httpClient := client.NewHTTPClient(server.URL, "")
	httpClient.SetAgentToken("agent-token")
	hb := &fakeHeartbeat{interval: 30 * time.Second}
	var appliedLevel string
	applier := New(httpClient, "ag_test", hb, func(level string) bool {
		appliedLevel = level
		return true
	}, "info")

	before := time.Now().Add(-time.Second)
	applier.Poll()

	if sawAuth != "Bearer agent-token" {
		t.Fatalf("authorization = %q", sawAuth)
	}
	if hb.value() != 45*time.Second {
		t.Fatalf("heartbeat interval = %s", hb.value())
	}
	if appliedLevel != "debug" || applier.LogLevel() != "debug" {
		t.Fatalf("log level applied=%q state=%q", appliedLevel, applier.LogLevel())
	}
	hash, appliedAt := applier.State()
	if hash != "sha256:abc" || appliedAt == "" {
		t.Fatalf("state hash=%q appliedAt=%q", hash, appliedAt)
	}
	parsed, err := time.Parse(time.RFC3339, appliedAt)
	if err != nil || parsed.Before(before) || parsed.After(time.Now().Add(time.Second)) {
		t.Fatalf("appliedAt = %q, %v", appliedAt, err)
	}
}

func TestPollFallsBackToLegacyConfig(t *testing.T) {
	var legacyCalls int
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/api/v1/agent/config/v2":
			w.WriteHeader(http.StatusNotFound)
			_, _ = fmt.Fprint(w, `{"code":404,"message":"not found"}`)
		case "/api/v1/agent/config":
			legacyCalls++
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
	hb := &fakeHeartbeat{interval: 30 * time.Second}
	applier := New(httpClient, "ag test", hb, func(string) bool { return true }, "info")
	applier.Poll()

	if legacyCalls != 1 {
		t.Fatalf("legacy calls = %d", legacyCalls)
	}
	if hb.value() != 20*time.Second {
		t.Fatalf("heartbeat interval = %s", hb.value())
	}
	if hash, appliedAt := applier.State(); hash != "" || appliedAt != "" {
		t.Fatalf("legacy response must not invent a hash: %q %q", hash, appliedAt)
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
	hb := &fakeHeartbeat{interval: 30 * time.Second}
	called := false
	applier := New(httpClient, "ag", hb, func(string) bool { called = true; return true }, "info")
	applier.Poll()

	if hb.value() != 30*time.Second {
		t.Fatalf("invalid interval applied: %s", hb.value())
	}
	if called || applier.LogLevel() != "info" {
		t.Fatalf("invalid log level applied: called=%t level=%q", called, applier.LogLevel())
	}
	if hash, _ := applier.State(); hash != "h1" {
		t.Fatalf("hash = %q", hash)
	}
}
