package config

import (
	"fmt"
	"os"
	"path/filepath"
	"testing"
)

func TestHeartbeatIntervalBoundsWithLegacyMetricsSection(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.yaml")
	for _, seconds := range []int{-1, 0, 1, 30, 86400, 86401} {
		data := fmt.Sprintf("heartbeat:\n  interval: %d\nmetrics:\n  interval: 60\n", seconds)
		if err := os.WriteFile(path, []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
		cfg, err := Load(path)
		if seconds < 1 || seconds > 86400 {
			if err == nil {
				t.Fatalf("invalid heartbeat interval accepted: %d", seconds)
			}
		} else if err != nil || cfg.Heartbeat.Interval != seconds {
			t.Fatalf("heartbeat interval %d not retained: %v", seconds, err)
		}
	}
}

func TestAuthModeExplicitAndLegacyDefault(t *testing.T) {
	for _, tc := range []struct {
		name, data, mode string
		fail             bool
	}{
		{"legacy", "server:\n  url: http://localhost\n", "legacy", false},
		{"bound", "agent:\n  auth-mode: bound\n  id: ag_one\n  generation: 1\n  identity-dir: /private/identity\n  enrollment-token-file: /private/token\n", "bound", false},
		{"missing-generation", "agent:\n  auth-mode: bound\n  id: ag_one\n  identity-dir: /private/identity\n", "", true},
		{"typo", "agent:\n  auth-mode: boud\n", "", true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "config.yaml")
			if err := os.WriteFile(path, []byte(tc.data), 0600); err != nil {
				t.Fatal(err)
			}
			cfg, err := Load(path)
			if tc.fail {
				if err == nil {
					t.Fatal("unsafe config accepted")
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			if cfg.Agent.AuthMode != tc.mode {
				t.Fatal(cfg.Agent.AuthMode)
			}
		})
	}
}

func TestLegacyTokenPathsDefaultAndExplicit(t *testing.T) {
	write := func(t *testing.T, data string) *Config {
		t.Helper()
		path := filepath.Join(t.TempDir(), "config.yaml")
		if err := os.WriteFile(path, []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
		cfg, err := Load(path)
		if err != nil {
			t.Fatal(err)
		}
		return cfg
	}

	t.Run("defaults", func(t *testing.T) {
		cfg := write(t, "server:\n  url: http://localhost\n")
		if cfg.Agent.TokenFile != DefaultTokenFile {
			t.Fatalf("token file = %q, want %q", cfg.Agent.TokenFile, DefaultTokenFile)
		}
		if cfg.Agent.BootstrapTokenFile != DefaultBootstrapTokenFile {
			t.Fatalf("bootstrap token file = %q, want %q", cfg.Agent.BootstrapTokenFile, DefaultBootstrapTokenFile)
		}
		if cfg.Agent.EnrollmentFile != DefaultEnrollmentTokenFile {
			t.Fatalf("enrollment file = %q, want %q", cfg.Agent.EnrollmentFile, DefaultEnrollmentTokenFile)
		}
		if cfg.Agent.AllowInsecureHTTP {
			t.Fatal("allow-insecure-http must default to false")
		}
		if cfg.Agent.AuthMode != "legacy" {
			t.Fatalf("auth mode = %q", cfg.Agent.AuthMode)
		}
	})

	t.Run("explicit", func(t *testing.T) {
		cfg := write(t, "agent:\n"+
			"  token-file: /run/easyshell/token\n"+
			"  bootstrap-token-file: /run/easyshell/bootstrap\n"+
			"  enrollment-token-file: /run/easyshell/enrollment\n"+
			"  allow-insecure-http: true\n")
		if cfg.Agent.TokenFile != "/run/easyshell/token" ||
			cfg.Agent.BootstrapTokenFile != "/run/easyshell/bootstrap" ||
			cfg.Agent.EnrollmentFile != "/run/easyshell/enrollment" {
			t.Fatalf("explicit paths not preserved: %+v", cfg.Agent)
		}
		if !cfg.Agent.AllowInsecureHTTP {
			t.Fatal("allow-insecure-http was not parsed")
		}
	})

	t.Run("bound-still-requires-identity", func(t *testing.T) {
		path := filepath.Join(t.TempDir(), "config.yaml")
		if err := os.WriteFile(path, []byte("agent:\n  auth-mode: bound\n  id: ag_one\n  generation: 1\n  identity-dir: /private/identity\n  allow-insecure-http: true\n"), 0600); err != nil {
			t.Fatal(err)
		}
		cfg, err := Load(path)
		if err != nil {
			t.Fatal(err)
		}
		if !cfg.Agent.AllowInsecureHTTP {
			t.Fatal("bound allow-insecure-http was not parsed")
		}
	})
}
