package client

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Opt-in only: the Java test owns the real loopback server and private fixture.
// Never print requests, credentials, key material, response bodies or fixture data.
func TestJavaLoopbackBoundIntegration(t *testing.T) {
	path := os.Getenv("EASYSHELL_JAVA_BOUND_FIXTURE")
	if path == "" {
		t.Skip("requires Java-owned loopback integration fixture")
	}
	var f struct {
		Server         string `json:"server"`
		APIServer      string `json:"apiServer"`
		Dir            string `json:"dir"`
		AgentID        string `json:"agentId"`
		Generation     int64  `json:"generation"`
		EnrollmentFile string `json:"enrollmentFile"`
		LegacyFile     string `json:"legacyFile"`
		Phase          string `json:"phase"`
	}
	b, err := os.ReadFile(path)
	if err != nil || json.Unmarshal(b, &f) != nil {
		t.Fatal("cannot read private Java fixture")
	}
	if !strings.HasPrefix(f.Server, "http://127.0.0.1:") || !strings.HasPrefix(f.APIServer, "http://127.0.0.1:") || f.Server == f.APIServer {
		t.Fatal("fixture must use literal loopback HTTP")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Second)
	defer cancel()
	c, err := NewBoundWithIdentityOrigin(f.APIServer, f.Server, f.Dir, f.AgentID, f.Generation)
	if err != nil {
		t.Fatal("cannot load bound identity")
	}
	metadata := &RegisterRequest{Hostname: "go-loopback-host", IP: "192.0.2.73", OS: "linux", Arch: "amd64", Kernel: "integration", CPUModel: "fixture-cpu", CPUCores: 2, MemTotal: 4096, AgentVersion: "bound-integration"}
	enrollment := f.EnrollmentFile
	if f.Phase == "restart" {
		enrollment = "" // A new OS process must recover with its persisted key only.
	}
	if err := c.StartBound(ctx, enrollment, metadata); err != nil {
		// Classify only fixed production error strings; never emit arbitrary errors.
		category := "other"
		for _, known := range []string{"bound authenticate: malformed credential", "bound authenticate: invalid credential identity or expiry", "bound authenticate: invalid payload", "bound challenge: invalid payload", "bound challenge: invalid or expired challenge", "bound bind: invalid or rejected response", "bound authenticate: invalid or rejected response"} {
			if err.Error() == known {
				category = known
				break
			}
		}
		t.Fatal("real Java bind/challenge/proof failed: " + category)
	}
	if _, err := c.GetConfig(ctx, f.AgentID); err != nil {
		t.Fatal("BOUND bearer rejected by real authenticated endpoint")
	}
	if err := c.SendHeartbeat(&HeartbeatRequest{AgentID: f.AgentID, CPUUsage: 12.5, MemUsage: 23.5, DiskUsage: 34.5}); err != nil {
		t.Fatal("BOUND heartbeat rejected by main API endpoint")
	}
	// Check the actual dedicated connector rejects business traffic, even with
	// the valid bearer. Do not repoint the pinned production client's ServerURL.
	for _, route := range []struct{ method, path, body string }{
		{http.MethodGet, "/api/v1/agent/config", ""},
		{http.MethodPost, "/api/v1/agent/heartbeat", `{}`},
	} {
		request, err := http.NewRequestWithContext(ctx, route.method, f.Server+route.path, bytes.NewBufferString(route.body))
		if err != nil {
			t.Fatal("cannot construct private connector rejection check")
		}
		request.Header.Set("Authorization", "Bearer "+c.AgentToken())
		request.Header.Set("Content-Type", "application/json")
		response, err := c.httpClient.Do(request)
		if err != nil {
			t.Fatal("private connector rejection transport failed")
		}
		response.Body.Close()
		if response.StatusCode != http.StatusForbidden {
			t.Fatal("private identity connector accepted business traffic")
		}
	}
	if err := c.RefreshToken(ctx, true); err != nil {
		t.Fatal("proof renewal failed")
	}
	parts := strings.Split(c.AgentToken(), ".")
	if len(parts) != 3 {
		t.Fatal("missing signed JWT")
	}
	payload, err := base64.RawURLEncoding.DecodeString(parts[1])
	var claims struct {
		Subject    string `json:"sub"`
		Type       string `json:"type"`
		Generation int64  `json:"host_generation"`
	}
	if err != nil || json.Unmarshal(payload, &claims) != nil || claims.Subject != f.AgentID || claims.Type != "bound-agent" || claims.Generation != f.Generation {
		t.Fatal("JWT identity/type/generation mismatch")
	}
	if os.WriteFile(filepath.Join(f.Dir, "issued.jwt"), []byte(c.AgentToken()), 0600) != nil {
		t.Fatal("cannot save private JWT for Java signature verification")
	}
	if c.Register(metadata) == nil {
		t.Fatal("BOUND client permitted legacy registration")
	}
	legacyBytes, err := os.ReadFile(f.LegacyFile)
	if err != nil {
		t.Fatal("cannot read private legacy fixture")
	}
	legacy := NewHTTPClient(f.APIServer, "")
	legacy.SetAgentToken(string(legacyBytes))
	if _, err := legacy.GetConfig(ctx, f.AgentID); err == nil {
		t.Fatal("server permitted legacy bearer after binding")
	}
	if f.Phase == "restart" {
		return
	}
	nonce, err := c.challenge(ctx)
	if err != nil {
		t.Fatal("cannot obtain negative-case challenge")
	}
	input := fmt.Sprintf("easyshell-agent-proof-v1\n%s\n%d\n%s", f.AgentID, f.Generation, nonce)
	_, wrongKey, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal("cannot generate wrong-key fixture")
	}
	proof := map[string]any{"agentId": f.AgentID, "generation": f.Generation, "challenge": nonce,
		"signature": base64.StdEncoding.EncodeToString(ed25519.Sign(wrongKey, []byte(input)))}
	if c.boundPost(ctx, "authenticate", proof, nil) == nil {
		t.Fatal("wrong key accepted")
	}
	proof["signature"] = base64.StdEncoding.EncodeToString(ed25519.Sign(c.bound.id.PrivateKey, []byte(input)))
	proof["generation"] = f.Generation + 1
	if c.boundPost(ctx, "authenticate", proof, nil) == nil {
		t.Fatal("wrong generation accepted")
	}
	proof["generation"] = f.Generation
	if c.boundPost(ctx, "authenticate", proof, nil) != nil {
		t.Fatal("invalid proof attempts consumed valid challenge")
	}
	if c.boundPost(ctx, "authenticate", proof, nil) == nil {
		t.Fatal("proof replay accepted")
	}
}
