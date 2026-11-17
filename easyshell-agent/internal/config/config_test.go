package config

import (
	"os"
	"path/filepath"
	"testing"
)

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
