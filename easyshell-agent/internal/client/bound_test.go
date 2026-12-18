//go:build linux

package client

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/identity"
)

func TestBoundLifecycleRealSignatures(t *testing.T) {
	var key ed25519.PublicKey
	var challenge string
	var binds, proofs, serial int
	reject := false
	token := strings.Repeat("a", 43)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Agent-Register-Secret") != "" {
			t.Error("shared secret sent")
		}
		if reject {
			http.Error(w, token, 403)
			return
		}
		var body map[string]any
		if json.NewDecoder(r.Body).Decode(&body) != nil {
			t.Error("bad request")
		}
		if body["agentId"] != "ag_test" || body["generation"] != float64(7) {
			http.Error(w, "wrong identity", 403)
			return
		}
		ok := func(data any) { json.NewEncoder(w).Encode(map[string]any{"code": 200, "data": data}) }
		switch r.URL.Path {
		case "/api/v1/agent/identity/bind":
			if key != nil {
				http.Error(w, "rebind", 409)
				return
			}
			spki, _ := base64.StdEncoding.DecodeString(body["publicKey"].(string))
			parsed, err := x509.ParsePKIXPublicKey(spki)
			if err != nil || len(spki) != 44 {
				t.Fatal("noncanonical SPKI")
			}
			pub := parsed.(ed25519.PublicKey)
			sig, _ := base64.StdEncoding.DecodeString(body["signature"].(string))
			digest := sha256.Sum256([]byte(token))
			input := fmt.Sprintf("easyshell-agent-bind-v1\nag_test\n7\n%x\n%s", digest, body["publicKey"])
			if body["enrollmentToken"] != token || !ed25519.Verify(pub, []byte(input), sig) {
				http.Error(w, "invalid bind", 403)
				return
			}
			key = pub
			binds++
			ok(nil)
		case "/api/v1/agent/identity/challenge":
			if key == nil {
				http.Error(w, "not enrolled", 403)
				return
			}
			serial++
			// Exactly 32 random-looking bytes, deterministically unique per request.
			h := sha256.Sum256([]byte(fmt.Sprint(serial)))
			challenge = base64.RawURLEncoding.EncodeToString(h[:])
			ok(map[string]any{"challenge": challenge, "expiresAt": time.Now().Add(time.Minute)})
		case "/api/v1/agent/identity/authenticate":
			sig, _ := base64.StdEncoding.DecodeString(body["signature"].(string))
			input := "easyshell-agent-proof-v1\nag_test\n7\n" + challenge
			if challenge == "" || body["challenge"] != challenge || !ed25519.Verify(key, []byte(input), sig) {
				http.Error(w, "invalid/replayed proof", 403)
				return
			}
			challenge = ""
			proofs++
			if m, ok := body["metadata"].(map[string]any); ok {
				if _, exists := m["installationProof"]; exists {
					t.Error("legacy metadata leaked")
				}
				if _, exists := m["agentId"]; exists {
					t.Error("nested agent id")
				}
			}
			claims, _ := json.Marshal(map[string]any{"sub": "ag_test", "host_generation": 7, "type": "bound-agent", "exp": time.Now().Add(time.Hour).Unix()})
			ok(map[string]any{"agentToken": "e30." + base64.RawURLEncoding.EncodeToString(claims) + ".sig"})
		default:
			t.Errorf("unexpected endpoint %s", r.URL.Path)
			http.Error(w, "legacy forbidden", 403)
		}
	}))
	defer server.Close()
	var businessCalls int
	var boundBearer string
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/api/v1/agent/identity/") {
			t.Error("identity sent to business connector")
			http.Error(w, "wrong connector", 403)
			return
		}
		if r.Header.Get("Authorization") != boundBearer || r.Header.Get("X-Agent-Register-Secret") != "" || r.Header.Get("X-Agent-Bootstrap-Token") != "" {
			t.Error("business request must use only the bound credential")
		}
		businessCalls++
		if r.URL.Path == "/api/v1/agent/config/v2" {
			w.WriteHeader(http.StatusNotFound)
			fmt.Fprint(w, `{"code":404,"errorCode":"NOT_FOUND"}`)
			return
		}
		json.NewEncoder(w).Encode(map[string]any{"code": 200, "data": map[string]string{}})
	}))
	defer api.Close()
	dir := filepath.Join(t.TempDir(), "identity")
	file := filepath.Join(t.TempDir(), "enrollment")
	if err := os.WriteFile(file, []byte(token+"\n"), 0600); err != nil {
		t.Fatal(err)
	}
	c, err := NewBoundWithIdentityOrigin(api.URL, server.URL, dir, "ag_test", 7)
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	if err = c.StartBound(ctx, file, &RegisterRequest{Hostname: "host", IP: "127.0.0.1"}); err != nil {
		t.Fatal(err)
	}
	if _, err = os.Stat(file); !os.IsNotExist(err) {
		t.Fatalf("successful bind/proof left the enrollment token file behind: %v", err)
	}
	if binds != 1 || proofs != 1 {
		t.Fatalf("binds=%d proofs=%d", binds, proofs)
	}
	if c.ServerURL != api.URL {
		t.Fatal("business origin overwritten")
	}
	boundBearer = "Bearer " + c.AgentToken()
	if !strings.HasPrefix(boundBearer, "Bearer e30.") {
		t.Fatal("missing bound credential")
	}
	if _, err = c.GetConfigV2(ctx); !errors.Is(err, ErrConfigV2Unsupported) {
		t.Fatalf("missing versioned route: %v", err)
	}
	if _, err = c.GetConfig(ctx, "ag_test"); err != nil {
		t.Fatal(err)
	}
	if err = c.SendHeartbeat(&HeartbeatRequest{AgentID: "ag_test"}); err != nil {
		t.Fatal(err)
	}
	if businessCalls != 3 {
		t.Fatalf("business requests=%d", businessCalls)
	}
	// Reusing an already consumed proof, even with a valid signature, is refused.
	h := sha256.Sum256([]byte(fmt.Sprint(serial)))
	used := base64.RawURLEncoding.EncodeToString(h[:])
	sig := base64.StdEncoding.EncodeToString(ed25519.Sign(c.bound.id.PrivateKey, []byte("easyshell-agent-proof-v1\nag_test\n7\n"+used)))
	if err = c.boundPost(ctx, "authenticate", map[string]any{"agentId": "ag_test", "generation": 7, "challenge": used, "signature": sig}, nil); err == nil {
		t.Fatal("proof replay accepted")
	}
	fresh, err := c.challenge(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err = c.boundPost(ctx, "authenticate", map[string]any{"agentId": "ag_test", "generation": 8, "challenge": fresh, "signature": sig}, nil); err == nil {
		t.Fatal("wrong generation accepted")
	}
	if err = c.boundPost(ctx, "authenticate", map[string]any{"agentId": "ag_test", "generation": 7, "challenge": fresh, "signature": sig}, nil); err == nil {
		t.Fatal("wrong proof accepted")
	}
	if err = c.Register(&RegisterRequest{}); err == nil {
		t.Fatal("legacy allowed")
	}
	if err = c.RefreshToken(ctx, false); err != nil || proofs != 1 {
		t.Fatal("unnecessary refresh", err)
	}
	c.bound.expires = time.Now()
	if err = c.RefreshToken(ctx, false); err != nil || proofs != 2 {
		t.Fatal("expiry refresh", err)
	}
	if err = c.RefreshToken(ctx, true); err != nil || proofs != 3 {
		t.Fatal("WS refresh", err)
	}
	c2, err := NewBoundWithIdentityOrigin(api.URL, server.URL, dir, "ag_test", 7)
	if err != nil {
		t.Fatal(err)
	}
	if err = c2.StartBound(ctx, file, nil); err != nil || binds != 1 {
		t.Fatal("restart rebound", err)
	}
	if _, err = NewBoundWithIdentityOrigin(api.URL, server.URL, dir, "ag_test", 8); err == nil {
		t.Fatal("generation change accepted")
	}
	if _, err = NewBoundWithIdentityOrigin(server.URL, server.URL, dir, "ag_test", 7); err == nil {
		t.Fatal("server change accepted")
	}
	if _, err = NewBoundWithIdentityOrigin(api.URL, api.URL, dir, "ag_test", 7); err == nil {
		t.Fatal("identity origin change accepted")
	}
	reject = true
	if err = c2.RefreshToken(ctx, true); err == nil || strings.Contains(err.Error(), token) || c2.AgentToken() != "" {
		t.Fatal("reject leaked or retained credential", err)
	}
	if err = c2.StartBound(ctx, file, nil); err == nil || binds != 1 {
		t.Fatal("enrolled reject rebound", err)
	}
	if err = os.Remove(filepath.Join(dir, "identity.json")); err != nil {
		t.Fatal(err)
	}
	if _, err = NewBoundWithIdentityOrigin(api.URL, server.URL, dir, "ag_test", 7); err == nil {
		t.Fatal("missing key recreated")
	}
}

func TestBoundOriginsCompatibilityAndSafety(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "identity")
	if _, err := identity.LoadBound(dir, "ag", "https://example.com", 1); err != nil {
		t.Fatal(err)
	}
	before, err := os.ReadFile(filepath.Join(dir, "ownership.json"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err = NewBoundWithIdentityOrigin("https://EXAMPLE.com:443/", "", dir, "ag", 1); err != nil {
		t.Fatal("same-origin legacy ownership rejected", err)
	}
	if _, err = NewBoundWithIdentityOrigin("https://example.com", "https://identity.example.com", dir, "ag", 1); err == nil {
		t.Fatal("existing pin silently migrated")
	}
	after, err := os.ReadFile(filepath.Join(dir, "ownership.json"))
	if err != nil || string(before) != string(after) {
		t.Fatal("ownership rewritten", err)
	}
	for _, origins := range [][2]string{
		{"http://public.example.com", "https://identity.example.com"},
		{"https://example.com", "http://identity.example.com"},
		{"https://example.com", "https://identity.example.com/path"},
	} {
		fresh := filepath.Join(t.TempDir(), "identity")
		if _, err := NewBoundWithIdentityOrigin(origins[0], origins[1], fresh, "ag", 1); err == nil {
			t.Fatal("unsafe origin accepted", origins)
		}
		if _, err := os.Stat(fresh); !os.IsNotExist(err) {
			t.Fatal("unsafe origin created identity before validation")
		}
	}
}

func TestBoundUnsafeDirectoryAndToken(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "identity")
	if err := os.Mkdir(dir, 0755); err != nil {
		t.Fatal(err)
	}
	// The runner's umask may have removed the unsafe bits under test.
	if err := os.Chmod(dir, 0755); err != nil {
		t.Fatal(err)
	}
	if _, err := NewBoundHTTPClient("http://localhost", dir, "ag", 1); err == nil {
		t.Fatal("unsafe dir accepted")
	}
	file := filepath.Join(t.TempDir(), "token")
	if err := os.WriteFile(file, []byte(strings.Repeat("a", 43)), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(file, 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := identity.ReadEnrollmentFile(file); err == nil {
		t.Fatal("world readable token accepted")
	}
	if err := os.Chmod(file, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := identity.ReadEnrollmentFile(file); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(t.TempDir(), "link")
	if err := os.Symlink(file, link); err != nil {
		t.Fatal(err)
	}
	if _, err := identity.ReadEnrollmentFile(link); err == nil {
		t.Fatal("symlink token accepted")
	}
}

func TestBoundServerOriginPolicy(t *testing.T) {
	for _, tc := range []struct{ input, want string }{
		{"https://EXAMPLE.com:443/", "https://example.com"},
		{"https://example.com:08443", "https://example.com:8443"},
		{"http://127.0.0.1:80/", "http://127.0.0.1"},
		{"http://[::1]:8080", "http://[::1]:8080"},
		{"http://example.com", ""},
		{"http://170.1.2.3:8080", ""},
		{"http://localhost", ""},
		{"http://localhost.example.com", ""},
		{"http://127.0.0.1.example.com", ""},
		{"http://127.1", ""},
		{"http://2130706433", ""},
		{"http://127.0.0.2", ""},
		{"http://[::ffff:127.0.0.1]", ""},
		{"http://[::1%25lo]", ""},
		{"https://user:secret@example.com", ""},
		{"https://example.com/path", ""},
		{"https://example.com//", ""},
		{"https://example.com/%2f", ""},
		{"https://example.com?", ""},
		{"https://example.com?secret=token", ""},
		{"https://example.com#", ""},
		{"https://example.com#secret", ""},
		{"https://example.com:", ""},
		{"https://example.com:0", ""},
		{"https://example.com:65536", ""},
		{"ftp://example.com", ""},
	} {
		t.Run(tc.input, func(t *testing.T) {
			got, err := boundServerOrigin(tc.input)
			if tc.want == "" {
				if err == nil {
					t.Fatalf("unsafe origin accepted: %s", got)
				}
				return
			}
			if err != nil || got != tc.want {
				t.Fatalf("got %q, %v; want %q", got, err, tc.want)
			}
		})
	}
}

func TestBoundRedirectNeverForwardsSecretBody(t *testing.T) {
	for _, status := range []int{301, 302, 303, 307, 308} {
		t.Run(fmt.Sprint(status), func(t *testing.T) {
			var forwarded int
			target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { forwarded++; t.Error("secret request followed redirect") }))
			defer target.Close()
			for _, sameOrigin := range []bool{false, true} {
				source := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					if r.URL.Path == "/leak" {
						forwarded++
						t.Error("same-origin redirect followed")
						return
					}
					location := target.URL + "/leak"
					if sameOrigin {
						location = "/leak"
					}
					w.Header().Set("Location", location)
					w.WriteHeader(status)
				}))
				c, err := NewBoundHTTPClient(source.URL, filepath.Join(t.TempDir(), "identity"), "ag", 1)
				if err != nil {
					t.Fatal(err)
				}
				if err = c.boundPost(context.Background(), "bind", map[string]string{"enrollmentToken": "never-forward-this"}, nil); err == nil {
					t.Fatal("redirect accepted")
				}
				source.Close()
			}
			if forwarded != 0 {
				t.Fatal("redirect forwarded")
			}
		})
	}
}

func TestBoundHTTPSCertificateVerificationRequired(t *testing.T) {
	s := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { t.Error("untrusted TLS received enrollment") }))
	defer s.Close()
	c, err := NewBoundHTTPClient(s.URL, filepath.Join(t.TempDir(), "identity"), "ag", 1)
	if err != nil {
		t.Fatal(err)
	}
	if err = c.boundPost(context.Background(), "bind", map[string]string{"enrollmentToken": "secret"}, nil); err == nil {
		t.Fatal("untrusted certificate accepted")
	}
}

func TestBoundPublicHTTPRequiresExplicitOptIn(t *testing.T) {
	if _, err := boundServerOrigin("http://public.example.com:8080"); err == nil {
		t.Fatal("public HTTP accepted without allow-insecure-http")
	}
	got, err := boundServerOrigin("http://public.example.com:8080", true)
	if err != nil || got != "http://public.example.com:8080" {
		t.Fatalf("opted-in public HTTP = %q, %v", got, err)
	}
	// HTTPS and loopback HTTP keep working under the default policy.
	if got, err := boundServerOrigin("https://example.com", false); err != nil || got != "https://example.com" {
		t.Fatalf("HTTPS default policy = %q, %v", got, err)
	}
	if got, err := boundServerOrigin("http://127.0.0.1:8080", false); err != nil || got != "http://127.0.0.1:8080" {
		t.Fatalf("loopback HTTP default policy = %q, %v", got, err)
	}
	// The opt-in never relaxes userinfo/path/query validation.
	for _, unsafe := range []string{
		"http://user:secret@public.example.com",
		"http://public.example.com/path",
		"http://public.example.com?token=x",
	} {
		if _, err := boundServerOrigin(unsafe, true); err == nil {
			t.Fatalf("unsafe opted-in origin accepted: %s", unsafe)
		}
	}

	dir := filepath.Join(t.TempDir(), "identity")
	if _, err := NewBoundWithIdentityOrigin("http://public.example.com", "", dir, "ag_test", 1); err == nil {
		t.Fatal("bound client accepted public HTTP without opt-in")
	}
	if _, err := os.Stat(dir); !os.IsNotExist(err) {
		t.Fatal("rejected origin created identity material")
	}
	if _, err := NewBoundWithIdentityOrigin("http://public.example.com", "", dir, "ag_test", 1, true); err != nil {
		t.Fatalf("opted-in bound client rejected public HTTP: %v", err)
	}
}

func TestBoundEnrollmentTokenSurvivesFailedProof(t *testing.T) {
	var bound bool
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ok := func(data any) { json.NewEncoder(w).Encode(map[string]any{"code": 200, "data": data}) }
		switch r.URL.Path {
		case "/api/v1/agent/identity/challenge":
			if !bound {
				http.Error(w, "not enrolled", 403)
				return
			}
			ok(map[string]any{"challenge": strings.Repeat("a", 43), "expiresAt": time.Now().Add(time.Minute)})
		case "/api/v1/agent/identity/bind":
			bound = true
			ok(nil)
		case "/api/v1/agent/identity/authenticate":
			http.Error(w, "temporary failure", 500)
		default:
			http.Error(w, "unexpected", 404)
		}
	}))
	defer server.Close()

	dir := filepath.Join(t.TempDir(), "identity")
	tokenFile := filepath.Join(t.TempDir(), "enrollment")
	if err := os.WriteFile(tokenFile, []byte(strings.Repeat("b", 43)), 0600); err != nil {
		t.Fatal(err)
	}
	c, err := NewBoundWithIdentityOrigin(server.URL, "", dir, "ag_test", 1)
	if err != nil {
		t.Fatal(err)
	}
	if err := c.StartBound(context.Background(), tokenFile, nil); err == nil {
		t.Fatal("failed proof accepted")
	}
	if _, err := os.Stat(tokenFile); err != nil {
		t.Fatalf("enrollment token was removed after an ambiguous failure: %v", err)
	}
}

func TestProofMetadataOmitsEmptyInstallationProof(t *testing.T) {
	meta := proofMetadata(&RegisterRequest{Hostname: "host", IP: "127.0.0.1"})
	if _, exists := meta["installationProof"]; exists {
		t.Fatal("empty installation proof must be omitted")
	}
}

func TestProofMetadataCarriesManagedInstallationProof(t *testing.T) {
	proof := strings.Repeat("a", 64)
	meta := proofMetadata(&RegisterRequest{Hostname: "host", IP: "127.0.0.1", InstallationProof: proof})
	if meta["installationProof"] != proof {
		t.Fatal("managed installation proof was not carried in proof metadata")
	}
}
