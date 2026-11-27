package client

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync"
	"testing"
)

func writeRegistrationResponse(w http.ResponseWriter, status, code int, data string) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	if data == "" {
		_, _ = fmt.Fprintf(w, `{"code":%d,"message":"synthetic"}`, code)
		return
	}
	_, _ = fmt.Fprintf(w, `{"code":%d,"message":"synthetic","data":%s}`, code, data)
}

func TestRegisterRetriesOnceWithoutRejectedBearer(t *testing.T) {
	dir := t.TempDir()
	tokenPath := filepath.Join(dir, "agent-token")
	bootstrapPath := filepath.Join(dir, "bootstrap-token")
	if err := os.WriteFile(tokenPath, []byte("expired-token"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(bootstrapPath, []byte("one-time-bootstrap"), 0600); err != nil {
		t.Fatal(err)
	}

	var mu sync.Mutex
	var attempts []struct {
		authorization string
		bootstrap     string
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		attempts = append(attempts, struct {
			authorization string
			bootstrap     string
		}{r.Header.Get("Authorization"), r.Header.Get("X-Agent-Bootstrap-Token")})
		attempt := len(attempts)
		mu.Unlock()
		if attempt == 1 {
			writeRegistrationResponse(w, http.StatusUnauthorized, 401, "")
			return
		}
		writeRegistrationResponse(w, http.StatusOK, 200, `{"agentToken":"fresh-token"}`)
	}))
	defer server.Close()

	c := NewHTTPClient(server.URL, "")
	c.SetTokenFile(tokenPath)
	c.SetBootstrapTokenFile(bootstrapPath)
	if err := c.LoadPersistedToken(); err != nil {
		t.Fatal(err)
	}
	if err := c.Register(&RegisterRequest{AgentID: "ag_test"}); err != nil {
		t.Fatal(err)
	}
	if c.AgentToken() != "fresh-token" {
		t.Fatalf("token = %q", c.AgentToken())
	}

	mu.Lock()
	defer mu.Unlock()
	if len(attempts) != 2 {
		t.Fatalf("attempts = %d, want 2", len(attempts))
	}
	if attempts[0].authorization != "Bearer expired-token" || attempts[0].bootstrap != "one-time-bootstrap" {
		t.Fatalf("first attempt headers = %+v", attempts[0])
	}
	if attempts[1].authorization != "" || attempts[1].bootstrap != "one-time-bootstrap" {
		t.Fatalf("retry headers = %+v", attempts[1])
	}

	saved, err := LoadAgentToken(tokenPath)
	if err != nil || saved != "fresh-token" {
		t.Fatalf("persisted token = %q, %v", saved, err)
	}
	info, err := os.Stat(tokenPath)
	if err != nil || info.Mode().Perm() != 0600 {
		t.Fatalf("persisted token permissions: %v, %v", info, err)
	}
	if _, err := os.Stat(bootstrapPath); !os.IsNotExist(err) {
		t.Fatalf("bootstrap token file still exists: %v", err)
	}
}

func TestRegisterRetriesEnvelope401EvenWithHTTP200(t *testing.T) {
	var calls int
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		if calls == 1 {
			if r.Header.Get("Authorization") != "Bearer expired" {
				t.Errorf("missing rejected bearer: %q", r.Header.Get("Authorization"))
			}
			writeRegistrationResponse(w, http.StatusOK, 401, "")
			return
		}
		if r.Header.Get("Authorization") != "" {
			t.Errorf("retry kept the rejected bearer: %q", r.Header.Get("Authorization"))
		}
		writeRegistrationResponse(w, http.StatusOK, 200, `{"agentToken":"fresh"}`)
	}))
	defer server.Close()

	dir := t.TempDir()
	bootstrapPath := filepath.Join(dir, "bootstrap")
	if err := os.WriteFile(bootstrapPath, []byte("bootstrap"), 0600); err != nil {
		t.Fatal(err)
	}
	c := NewHTTPClient(server.URL, "")
	c.SetTokenFile(filepath.Join(dir, "token"))
	c.SetBootstrapTokenFile(bootstrapPath)
	c.SetAgentToken("expired")
	if err := c.Register(&RegisterRequest{AgentID: "ag_test"}); err != nil {
		t.Fatal(err)
	}
	if calls != 2 || c.AgentToken() != "fresh" {
		t.Fatalf("calls=%d token=%q", calls, c.AgentToken())
	}
}

func TestRegisterDoesNotRetryOtherFailures(t *testing.T) {
	for _, tc := range []struct {
		name   string
		status int
	}{
		{"server-error", http.StatusInternalServerError},
		{"bad-request", http.StatusUnprocessableEntity},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var calls int
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				calls++
				if r.Header.Get("X-Agent-Bootstrap-Token") != "bootstrap" {
					t.Error("bootstrap header missing")
				}
				if r.Header.Get("Authorization") != "Bearer expired" {
					t.Errorf("authorization = %q", r.Header.Get("Authorization"))
				}
				writeRegistrationResponse(w, tc.status, tc.status, "")
			}))
			defer server.Close()

			dir := t.TempDir()
			bootstrapPath := filepath.Join(dir, "bootstrap")
			if err := os.WriteFile(bootstrapPath, []byte("bootstrap"), 0600); err != nil {
				t.Fatal(err)
			}
			c := NewHTTPClient(server.URL, "")
			c.SetTokenFile(filepath.Join(dir, "token"))
			c.SetBootstrapTokenFile(bootstrapPath)
			c.SetAgentToken("expired")
			if err := c.Register(&RegisterRequest{AgentID: "ag_test"}); err == nil {
				t.Fatal("non-auth failure unexpectedly retried/succeeded")
			}
			if calls != 1 {
				t.Fatalf("calls = %d, want 1", calls)
			}
			if _, err := os.Stat(bootstrapPath); err != nil {
				t.Fatalf("bootstrap token must survive a non-auth failure: %v", err)
			}
		})
	}
}

func TestRegister401WithoutBootstrapDoesNotRetry(t *testing.T) {
	var calls int
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		writeRegistrationResponse(w, http.StatusUnauthorized, 401, "")
	}))
	defer server.Close()
	c := NewHTTPClient(server.URL, "")
	c.SetTokenFile(filepath.Join(t.TempDir(), "token"))
	c.SetAgentToken("expired")
	if err := c.Register(&RegisterRequest{AgentID: "ag_test"}); err == nil {
		t.Fatal("expected registration failure")
	}
	if calls != 1 {
		t.Fatalf("calls = %d, want 1", calls)
	}
}

func TestRegisterBootstrapHeaderAndPersistence(t *testing.T) {
	var sawBootstrap string
	var sawAuthorization string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sawBootstrap = r.Header.Get("X-Agent-Bootstrap-Token")
		sawAuthorization = r.Header.Get("Authorization")
		writeRegistrationResponse(w, http.StatusOK, 200, `{"agentToken":"first-token"}`)
	}))
	defer server.Close()

	dir := t.TempDir()
	tokenPath := filepath.Join(dir, "agent-token")
	bootstrapPath := filepath.Join(dir, "bootstrap-token")
	if err := os.WriteFile(bootstrapPath, []byte("bootstrap-value"), 0600); err != nil {
		t.Fatal(err)
	}
	c := NewHTTPClient(server.URL, "")
	c.SetTokenFile(tokenPath)
	c.SetBootstrapTokenFile(bootstrapPath)
	if err := c.Register(&RegisterRequest{AgentID: "ag_test"}); err != nil {
		t.Fatal(err)
	}
	if sawBootstrap != "bootstrap-value" || sawAuthorization != "" {
		t.Fatalf("headers bootstrap=%q authorization=%q", sawBootstrap, sawAuthorization)
	}
	if _, err := os.Stat(bootstrapPath); !os.IsNotExist(err) {
		t.Fatalf("bootstrap token not removed: %v", err)
	}
	saved, err := LoadAgentToken(tokenPath)
	if err != nil || saved != "first-token" {
		t.Fatalf("saved token = %q, %v", saved, err)
	}
}

func TestHeartbeatUsesPersistedBearer(t *testing.T) {
	dir := t.TempDir()
	tokenPath := filepath.Join(dir, "agent-token")
	if err := os.WriteFile(tokenPath, []byte("persisted-token"), 0600); err != nil {
		t.Fatal(err)
	}
	var authorization string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		authorization = r.Header.Get("Authorization")
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprint(w, `{"code":200,"data":null}`)
	}))
	defer server.Close()

	c := NewHTTPClient(server.URL, "")
	c.SetTokenFile(tokenPath)
	if err := c.LoadPersistedToken(); err != nil {
		t.Fatal(err)
	}
	if err := c.SendHeartbeat(&HeartbeatRequest{AgentID: "ag_test"}); err != nil {
		t.Fatal(err)
	}
	if authorization != "Bearer persisted-token" {
		t.Fatalf("authorization = %q", authorization)
	}
}
