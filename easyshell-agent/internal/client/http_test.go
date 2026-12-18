package client

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

// Separate httptest servers use different ports on the same hostname: net/http's
// default header policy can forward credentials between these distinct origins.
func TestCredentialRequestsRejectRedirects(t *testing.T) {
	for _, status := range []int{301, 302, 303, 307, 308} {
		for _, sameOrigin := range []bool{false, true} {
			for _, operation := range []string{"register", "heartbeat", "pending", "config", "config-v2"} {
				t.Run(fmt.Sprintf("%d/sameOrigin=%t/%s", status, sameOrigin, operation), func(t *testing.T) {
					var destinationRequests atomic.Int32
					var forwardedCredentials atomic.Int32
					var sourceRequests atomic.Int32
					var sourceCredentials atomic.Bool
					const secret = "synthetic-register-secret"
					const token = "synthetic-agent-token"
					endpoint := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
						destinationRequests.Add(1)
						if r.Header.Get("X-Agent-Register-Secret") != "" || r.Header.Get("Authorization") != "" {
							forwardedCredentials.Add(1)
						}
						w.Header().Set("Content-Type", "application/json")
						fmt.Fprint(w, `{"code":200,"data":{}}`)
					})
					destination := httptest.NewServer(endpoint)
					defer destination.Close()
					source := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
						if r.URL.Path == "/redirect-target" {
							endpoint.ServeHTTP(w, r)
							return
						}
						sourceRequests.Add(1)
						expected := r.Header.Get("Authorization") == "Bearer "+token
						if operation == "register" {
							expected = expected && r.Header.Get("X-Agent-Register-Secret") == secret
						}
						sourceCredentials.Store(expected)
						location := destination.URL + "/redirect-target"
						if sameOrigin {
							location = "/redirect-target"
						}
						w.Header().Set("Location", location)
						w.WriteHeader(status)
					}))
					defer source.Close()
					c := NewHTTPClient(source.URL, secret)
					c.SetAgentToken(token)
					var err error
					switch operation {
					case "register":
						err = c.Register(&RegisterRequest{AgentID: "synthetic-agent"})
					case "heartbeat":
						err = c.SendHeartbeat(&HeartbeatRequest{AgentID: "synthetic-agent"})
					case "pending":
						_, err = c.GetPendingJobs("synthetic-agent")
					case "config":
						_, err = c.GetConfig(t.Context(), "synthetic-agent")
					case "config-v2":
						_, err = c.GetConfigV2(t.Context())
					}
					if err == nil || !strings.Contains(err.Error(), "redirects are disabled") {
						t.Fatalf("expected redirect rejection, got %v", err)
					}
					if sourceRequests.Load() != 1 || !sourceCredentials.Load() {
						t.Fatal("test did not exercise a credential-bearing source request")
					}
					if destinationRequests.Load() != 0 || forwardedCredentials.Load() != 0 {
						t.Fatal("redirect destination was contacted or received credentials")
					}
					if strings.Contains(err.Error(), secret) || strings.Contains(err.Error(), token) {
						t.Fatal("redirect error exposed synthetic credentials")
					}
				})
			}
		}
	}
}
