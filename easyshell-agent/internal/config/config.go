package config

import (
	"fmt"
	"os"
	"path/filepath"

	"gopkg.in/yaml.v3"
)

type Config struct {
	Server    ServerConfig    `yaml:"server"`
	Agent     AgentConfig     `yaml:"agent"`
	Heartbeat HeartbeatConfig `yaml:"heartbeat"`
	Log       LogConfig       `yaml:"log"`
}

type ServerConfig struct {
	URL string `yaml:"url"`
	// RegistrationSecret is the shared secret used to obtain the agent's first token.
	// It can also be supplied through the AGENT_REGISTER_SECRET environment variable.
	RegistrationSecret string `yaml:"registration-secret"`
}

type AgentConfig struct {
	AuthMode          string `yaml:"auth-mode"`
	IdentityDir       string `yaml:"identity-dir"`
	IdentityServerURL string `yaml:"identity-server-url"`
	Generation        int64  `yaml:"generation"`
	// EnrollmentFile is the one-time bound enrollment token. It is removed after
	// a successful bind and proof.
	EnrollmentFile string `yaml:"enrollment-token-file"`
	// TokenFile persists the legacy agent JWT so a restart does not need the
	// one-time bootstrap token again.
	TokenFile string `yaml:"token-file"`
	// BootstrapTokenFile is the one-time legacy registration token. It is sent
	// only in the X-Agent-Bootstrap-Token header and removed after registration.
	BootstrapTokenFile string `yaml:"bootstrap-token-file"`
	// AllowInsecureHTTP permits bound mode to use a public plaintext HTTP server
	// origin. It is false by default; loopback HTTP remains allowed regardless.
	AllowInsecureHTTP bool       `yaml:"allow-insecure-http"`
	ID                string     `yaml:"id"`
	InstallationProof string     `yaml:"installation-proof"`
	MigrationSession  string     `yaml:"migration-session,omitempty"`
	File              FileConfig `yaml:"file"`
}

type FileConfig struct {
	Enabled  bool   `yaml:"enabled"`
	Root     string `yaml:"root"`
	ReadOnly bool   `yaml:"readonly"`
	// AllowSystemRoot must be set to true to keep using "/" (or another system
	// directory) as the file root. Without it the agent refuses to start.
	AllowSystemRoot bool     `yaml:"allow-system-root"`
	MaxSizeMB       int      `yaml:"max-size-mb"`
	MaxListEntries  int      `yaml:"max-list-entries"`
	Blacklist       []string `yaml:"blacklist"`
	Whitelist       []string `yaml:"whitelist"`
}

type HeartbeatConfig struct {
	Interval int `yaml:"interval"`
}

type LogConfig struct {
	Level string `yaml:"level"`
}

// DefaultFileRoot is used when no file section is configured: a dedicated directory
// instead of the whole filesystem.
const DefaultFileRoot = "/var/lib/easyshell"

const (
	// DefaultStateDir holds private agent state on installed hosts.
	DefaultStateDir = "/opt/easyshell/state"
	// DefaultTokenFile persists the legacy agent JWT (0600).
	DefaultTokenFile = DefaultStateDir + "/agent-token"
	// DefaultBootstrapTokenFile holds the one-time legacy registration token (0600).
	DefaultBootstrapTokenFile = DefaultStateDir + "/bootstrap-token"
	// DefaultEnrollmentTokenFile holds the one-time bound enrollment token (0600).
	DefaultEnrollmentTokenFile = DefaultStateDir + "/enrollment-token"
)

// systemRoots are directories that need the explicit allow-system-root opt-in.
var systemRoots = map[string]bool{
	"/": true, "/etc": true, "/root": true, "/home": true,
	"/var": true, "/usr": true, "/opt": true, "/boot": true,
}

// IsSystemRoot reports whether path is a system directory that requires an explicit
// agent.file.allow-system-root opt-in.
func IsSystemRoot(path string) bool {
	return systemRoots[filepath.Clean(path)]
}

func Load(path string) (*Config, error) {
	cfg := &Config{
		Server: ServerConfig{URL: "http://localhost:8080"},
		Agent: AgentConfig{
			File: FileConfig{
				Enabled:        true,
				Root:           DefaultFileRoot,
				ReadOnly:       false,
				MaxSizeMB:      500,
				MaxListEntries: 1000,
			},
		},
		Heartbeat: HeartbeatConfig{Interval: 30},
		Log:       LogConfig{Level: "info"},
	}

	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}

	if err := yaml.Unmarshal(data, cfg); err != nil {
		return nil, err
	}
	if cfg.Heartbeat.Interval < 1 || cfg.Heartbeat.Interval > 86400 {
		return nil, fmt.Errorf("heartbeat.interval must be between 1 and 86400 seconds")
	}

	if cfg.Server.RegistrationSecret == "" {
		cfg.Server.RegistrationSecret = os.Getenv("AGENT_REGISTER_SECRET")
	}

	if cfg.Agent.File.Root == "" {
		cfg.Agent.File.Root = DefaultFileRoot
	}
	if cfg.Agent.File.MaxSizeMB <= 0 {
		cfg.Agent.File.MaxSizeMB = 500
	}
	if cfg.Agent.File.MaxListEntries <= 0 {
		cfg.Agent.File.MaxListEntries = 1000
	}
	if cfg.Agent.AuthMode == "" {
		cfg.Agent.AuthMode = "legacy"
	}
	if cfg.Agent.AuthMode != "legacy" && cfg.Agent.AuthMode != "bound" {
		return nil, fmt.Errorf("agent.auth-mode must be legacy or bound")
	}
	if cfg.Agent.TokenFile == "" {
		cfg.Agent.TokenFile = DefaultTokenFile
	}
	if cfg.Agent.BootstrapTokenFile == "" {
		cfg.Agent.BootstrapTokenFile = DefaultBootstrapTokenFile
	}
	if cfg.Agent.EnrollmentFile == "" {
		cfg.Agent.EnrollmentFile = DefaultEnrollmentTokenFile
	}
	if cfg.Agent.AuthMode == "bound" && (cfg.Agent.ID == "" || cfg.Agent.IdentityDir == "" || cfg.Agent.Generation <= 0) {
		return nil, fmt.Errorf("bound mode requires explicit agent.id, identity-dir and positive generation")
	}

	return cfg, nil
}

// WarnAboutFileRoot reports configuration that weakens the file server: a system root
// without an explicit opt-in, or a world readable config file.
func (c *Config) WarnAboutFileRoot() string {
	switch c.Agent.File.Root {
	case "/", "/etc", "/root", "/home", "/var", "/usr", "/opt":
		if !c.Agent.File.AllowSystemRoot {
			return "agent.file.root is set to the system directory " + c.Agent.File.Root +
				" without agent.file.allow-system-root: true — the agent will refuse to start"
		}
		return "agent.file.root is the system directory " + c.Agent.File.Root +
			" (explicitly allowed); every path is still checked against the blacklist and symlink rules"
	default:
		return ""
	}
}
