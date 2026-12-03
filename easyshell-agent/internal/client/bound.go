package client

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/identity"
)

var noncePattern = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`)

type boundAuth struct {
	mu             sync.Mutex
	id             *identity.Identity
	generation     int64
	expires        time.Time
	dir            string
	enrolled       bool
	identityOrigin string
}

// NewBoundHTTPClient pins ownership before any secret crosses the network.
func NewBoundHTTPClient(server, dir, agentID string, generation int64) (*HTTPClient, error) {
	return NewBoundWithIdentityOrigin(server, "", dir, agentID, generation)
}

// NewBoundWithIdentityOrigin separates the private identity connector from the
// business origin. An empty identity origin defaults to the business origin.
// allowInsecureHTTP is an optional policy override: when true, bound mode may
// use a public plaintext HTTP origin. HTTPS and literal loopback HTTP are
// always allowed; the default remains false.
func NewBoundWithIdentityOrigin(server, identityServer, dir, agentID string, generation int64, allowInsecureHTTP ...bool) (*HTTPClient, error) {
	insecure := len(allowInsecureHTTP) > 0 && allowInsecureHTTP[0]
	server, err := boundServerOrigin(server, insecure)
	if err != nil {
		return nil, err
	}
	if identityServer == "" {
		identityServer = server
	}
	identityServer, err = boundServerOrigin(identityServer, insecure)
	if err != nil {
		return nil, err
	}
	if strings.ContainsAny(agentID, "\r\n") || len(agentID) == 0 || len(agentID) > 64 {
		return nil, fmt.Errorf("bound identity: invalid server or agent ID")
	}
	id, err := identity.LoadBoundOrigins(dir, agentID, server, identityServer, generation)
	if err != nil {
		return nil, err
	}
	c := NewHTTPClient(server, "")
	// Do not allow environment proxies to route a plaintext loopback enrollment
	// outside the host. HTTPS continues to use standard certificate verification.
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	c.httpClient.Transport = transport
	enrolled, err := identity.IsEnrolled(dir)
	if err != nil {
		return nil, err
	}
	c.bound = &boundAuth{id: id, generation: generation, dir: dir, enrolled: enrolled, identityOrigin: identityServer}
	return c, nil
}

// boundServerOrigin permits HTTPS or literal loopback HTTP for a local relay /
// authenticated SSH tunnel. A public plaintext HTTP origin is accepted only
// when allowInsecureHTTP is explicitly true; without it no DNS name (including
// localhost) is accepted for plaintext transport.
func boundServerOrigin(server string, allowInsecureHTTP ...bool) (string, error) {
	insecure := len(allowInsecureHTTP) > 0 && allowInsecureHTTP[0]
	invalid := func() (string, error) {
		return "", fmt.Errorf("bound identity: server must be an HTTPS origin or literal loopback HTTP origin")
	}
	u, err := url.Parse(server)
	if err != nil || u.Opaque != "" || u.Host == "" || u.User != nil || u.RawQuery != "" || u.ForceQuery || u.Fragment != "" || strings.Contains(server, "#") || (u.Path != "" && u.Path != "/") || u.RawPath != "" {
		return invalid()
	}
	host := strings.ToLower(u.Hostname())
	if host == "" || strings.ContainsAny(host, "%\\") || strings.HasSuffix(u.Host, ":") {
		return invalid()
	}
	if u.Scheme != "https" && u.Scheme != "http" {
		return invalid()
	}
	if u.Scheme == "http" && !insecure && host != "127.0.0.1" && host != "::1" {
		return invalid()
	}
	port := u.Port()
	if port != "" {
		n, err := strconv.Atoi(port)
		if err != nil || n < 1 || n > 65535 {
			return invalid()
		}
		port = strconv.Itoa(n)
		if (u.Scheme == "https" && port == "443") || (u.Scheme == "http" && port == "80") {
			port = ""
		}
	}
	if strings.Contains(host, ":") && net.ParseIP(host) == nil {
		return invalid()
	}
	if port != "" {
		host = net.JoinHostPort(host, port)
	} else if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	return u.Scheme + "://" + host, nil
}

// boundPost deliberately bypasses bearer refresh (no recursive auth) and never
// includes response bodies or transport URLs in errors: either can echo secrets.
func (c *HTTPClient) boundPost(ctx context.Context, action string, body any, out any) error {
	b, err := json.Marshal(body)
	if err != nil {
		return fmt.Errorf("bound %s: invalid request", action)
	}
	r, err := http.NewRequestWithContext(ctx, http.MethodPost, c.bound.identityOrigin+"/api/v1/agent/identity/"+action, bytes.NewReader(b))
	if err != nil {
		return fmt.Errorf("bound %s: invalid endpoint", action)
	}
	r.Header.Set("Content-Type", "application/json")
	resp, err := c.httpClient.Do(r)
	if err != nil {
		return fmt.Errorf("bound %s: transport failed", action)
	}
	defer resp.Body.Close()
	var envelope APIResponse
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("bound %s: server rejected (%d); human reauthorization may be required", action, resp.StatusCode)
	}
	if json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&envelope) != nil || envelope.Code != 200 {
		return fmt.Errorf("bound %s: invalid or rejected response", action)
	}
	if out != nil && json.Unmarshal(envelope.Data, out) != nil {
		return fmt.Errorf("bound %s: invalid payload", action)
	}
	return nil
}

func (c *HTTPClient) challenge(ctx context.Context) (string, error) {
	var result struct {
		Challenge string    `json:"challenge"`
		ExpiresAt time.Time `json:"expiresAt"`
	}
	err := c.boundPost(ctx, "challenge", map[string]any{"agentId": c.bound.id.AgentID, "generation": c.bound.generation}, &result)
	if err != nil {
		return "", err
	}
	if !noncePattern.MatchString(result.Challenge) || !result.ExpiresAt.After(time.Now()) {
		return "", fmt.Errorf("bound challenge: invalid or expired challenge")
	}
	return result.Challenge, nil
}

// StartBound first proves an existing key. A token file is only used for an
// explicit first enrollment; repeated starts do not consume or bind again.
func (c *HTTPClient) StartBound(ctx context.Context, enrollmentFile string, metadata *RegisterRequest) error {
	if c.bound == nil {
		return fmt.Errorf("bound identity not configured")
	}
	c.bound.mu.Lock()
	defer c.bound.mu.Unlock()
	challenge, err := c.challenge(ctx)
	if err != nil && enrollmentFile != "" && !c.bound.enrolled {
		b, e := identity.ReadEnrollmentFile(enrollmentFile)
		if e != nil {
			return e
		}
		token := strings.TrimSpace(string(b))
		if !noncePattern.MatchString(token) {
			return fmt.Errorf("bound enrollment: invalid token file")
		}
		spki, e := x509.MarshalPKIXPublicKey(c.bound.id.PrivateKey.Public())
		if e != nil {
			return fmt.Errorf("bound enrollment: invalid key")
		}
		pub := base64.StdEncoding.EncodeToString(spki)
		digest := sha256.Sum256([]byte(token))
		input := fmt.Sprintf("easyshell-agent-bind-v1\n%s\n%d\n%x\n%s", c.bound.id.AgentID, c.bound.generation, digest, pub)
		sig := base64.StdEncoding.EncodeToString(ed25519.Sign(c.bound.id.PrivateKey, []byte(input)))
		err = c.boundPost(ctx, "bind", map[string]any{"agentId": c.bound.id.AgentID, "generation": c.bound.generation, "enrollmentToken": token, "publicKey": pub, "signature": sig}, nil)
		if err != nil {
			return err
		}
		if err = identity.MarkEnrolled(c.bound.dir); err != nil {
			return err
		}
		c.bound.enrolled = true
		challenge, err = c.challenge(ctx)
	}
	if err != nil {
		return err
	}
	if err = c.prove(ctx, challenge, metadata); err != nil {
		// Keep the one-time enrollment file: a bind may already have succeeded
		// while the proof failed, and removing it would make the failure final.
		return err
	}
	if enrollmentFile != "" {
		if err := RemoveTokenFile(enrollmentFile); err != nil {
			slog.Warn("could not remove consumed enrollment token file", "error", err)
		}
	}
	return nil
}

// proofMetadata is deliberately optional: manual/legacy Bound Agents have no
// installation proof and must not send an empty string that fails validation.
func proofMetadata(metadata *RegisterRequest) map[string]any {
	meta := map[string]any{"hostname": metadata.Hostname, "ip": metadata.IP, "os": metadata.OS,
		"arch": metadata.Arch, "kernel": metadata.Kernel, "cpuModel": metadata.CPUModel,
		"cpuCores": metadata.CPUCores, "memTotal": metadata.MemTotal, "agentVersion": metadata.AgentVersion}
	if metadata.InstallationProof != "" {
		meta["installationProof"] = metadata.InstallationProof
	}
	if metadata.ReconnectProof != "" {
		meta["reconnectProof"] = metadata.ReconnectProof
	}
	return meta
}

func (c *HTTPClient) prove(ctx context.Context, challenge string, metadata *RegisterRequest) error {
	b := c.bound
	input := fmt.Sprintf("easyshell-agent-proof-v1\n%s\n%d\n%s", b.id.AgentID, b.generation, challenge)
	body := map[string]any{"agentId": b.id.AgentID, "generation": b.generation, "challenge": challenge, "signature": base64.StdEncoding.EncodeToString(ed25519.Sign(b.id.PrivateKey, []byte(input)))}
	if metadata != nil {
		body["metadata"] = proofMetadata(metadata)
	}
	var result struct {
		Token string `json:"agentToken"`
	}
	if err := c.boundPost(ctx, "authenticate", body, &result); err != nil {
		return err
	}
	// Exp is used solely to schedule refresh, never as a substitute for server
	// authorization. Reject absent/expired credentials rather than run unbound.
	parts := strings.Split(result.Token, ".")
	if len(parts) != 3 {
		return fmt.Errorf("bound authenticate: malformed credential")
	}
	payload, err := base64.RawURLEncoding.DecodeString(parts[1])
	var claims struct {
		Exp        int64  `json:"exp"`
		AgentID    string `json:"sub"`
		Generation int64  `json:"host_generation"`
		Type       string `json:"type"`
	}
	if err != nil || json.Unmarshal(payload, &claims) != nil || claims.Exp <= time.Now().Unix() || claims.AgentID != b.id.AgentID || claims.Generation != b.generation || claims.Type != "bound-agent" {
		return fmt.Errorf("bound authenticate: invalid credential identity or expiry")
	}
	b.expires = time.Unix(claims.Exp, 0)
	if err := identity.MarkEnrolled(b.dir); err != nil {
		return err
	}
	b.enrolled = true
	c.SetAgentToken(result.Token)
	return nil
}

// RefreshToken serializes rotation for concurrent HTTP/WS users. A refused
// proof clears the old credential and never falls back to shared registration.
func (c *HTTPClient) RefreshToken(ctx context.Context, force bool) error {
	if c.bound == nil {
		return nil
	}
	b := c.bound
	b.mu.Lock()
	defer b.mu.Unlock()
	if !force && time.Until(b.expires) > 30*time.Second {
		return nil
	}
	challenge, err := c.challenge(ctx)
	if err == nil {
		err = c.prove(ctx, challenge, nil)
	}
	if err != nil {
		c.SetAgentToken("")
	}
	return err
}
