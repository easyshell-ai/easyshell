package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/config"
)

const existingConfig = `# Existing host policy
server:
  url: http://old.example.test
agent:
  id: ag_test
  auth-mode: bound
  identity-dir: /opt/easyshell/identity
  identity-server-url: http://old.example.test
  generation: 4
  allow-insecure-http: true
  file:
    root: /srv/files
    readonly: true
heartbeat:
  interval: 19
extra:
  custom-option: keep
`

func lifecycleFixture(t *testing.T) (string, string) {
	t.Helper()
	root := t.TempDir()
	path, stage := filepath.Join(root, "agent.yaml"), filepath.Join(root, "stage")
	if err := os.WriteFile(path, []byte(existingConfig), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(stage, 0700); err != nil {
		t.Fatal(err)
	}
	return path, stage
}

func TestExistingLifecyclePreservesLocalPolicy(t *testing.T) {
	path, stage := lifecycleFixture(t)
	if err := stageLifecycle(path, stage, "ag_test", "bound", "bound", "REINSTALL", 4, false); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(stage, "agent.yaml")); !os.IsNotExist(err) {
		t.Fatalf("reinstall staged a config replacement: %v", err)
	}
	if err := stageLifecycle(path, stage, "other", "bound", "bound", "REINSTALL", 4, false); err == nil {
		t.Fatal("accepted a mismatched local identity")
	}
	if err := stageLifecycle(path, stage, "ag_test", "bound", "bound", "REBIND", 5, false); err != nil {
		t.Fatal(err)
	}
	staged := filepath.Join(stage, "agent.yaml")
	cfg, err := config.Load(staged)
	if err != nil || cfg.Agent.Generation != 5 || cfg.Agent.IdentityServerURL != "http://old.example.test" || !cfg.Agent.AllowInsecureHTTP ||
		cfg.Agent.File.Root != "/srv/files" || !cfg.Agent.File.ReadOnly || cfg.Heartbeat.Interval != 19 {
		t.Fatalf("recovery altered unrelated policy: %v", err)
	}
	data, err := os.ReadFile(staged)
	if err != nil || !strings.Contains(string(data), "# Existing host policy") || !strings.Contains(string(data), "custom-option: keep") {
		t.Fatalf("recovery lost existing YAML: %v", err)
	}
}

func TestMigrationPreservesPolicyAndStagesBoundOrigin(t *testing.T) {
	path, stage := lifecycleFixture(t)
	id := "01234567-0123-0123-0123-0123456789ab"
	if err := stageMigration(path, stage, "https://next.example.test", id, "bound", false); err != nil {
		t.Fatal(err)
	}
	cfg, err := config.Load(filepath.Join(stage, "agent.yaml"))
	if err != nil || cfg.Agent.Generation != 4 || cfg.Server.URL != "https://next.example.test" ||
		cfg.Agent.IdentityServerURL != "https://next.example.test" || !cfg.Agent.AllowInsecureHTTP || !cfg.Agent.File.ReadOnly {
		t.Fatalf("unexpected staged migration config: %v", err)
	}
	if err := stageMigration(path, stage, "http://next.example.test", id, "bound", false); err == nil {
		t.Fatal("accepted plaintext migration without authorization")
	}
	withoutOptIn := strings.Replace(existingConfig, "allow-insecure-http: true", "allow-insecure-http: false", 1)
	if err := os.WriteFile(path, []byte(withoutOptIn), 0600); err != nil {
		t.Fatal(err)
	}
	if err := stageMigration(path, stage, "http://next.example.test", id, "bound", true); err == nil {
		t.Fatal("server permission silently overrode local plaintext policy")
	}
}

func TestReconnectProofRequiresPrivateRegularFile(t *testing.T) {
	path, _ := lifecycleFixture(t)
	marker := filepath.Join(filepath.Dir(path), ".lifecycle-reconnect")
	proof := strings.Repeat("a", 64)
	if err := os.WriteFile(marker, []byte(proof+"\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if got := localReconnectProof(path); got != proof {
		t.Fatal("private proof not loaded")
	}
	if err := os.Chmod(marker, 0644); err != nil {
		t.Fatal(err)
	}
	if localReconnectProof(path) != "" {
		t.Fatal("insecure proof accepted")
	}
}
