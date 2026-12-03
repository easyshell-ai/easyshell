package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/config"
	"gopkg.in/yaml.v3"
)

var migrationID = regexp.MustCompile(`^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$`)
var reconnectProof = regexp.MustCompile(`^[a-f0-9]{64}$`)

func localReconnectProof(configPath string) string {
	path := filepath.Join(filepath.Dir(configPath), ".lifecycle-reconnect")
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm() != 0600 || info.Size() > 65 {
		return ""
	}
	file, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer file.Close()
	opened, err := file.Stat()
	if err != nil || !os.SameFile(info, opened) {
		return ""
	}
	data, err := io.ReadAll(io.LimitReader(file, 66))
	proof := strings.TrimSuffix(string(data), "\n")
	if err != nil || !reconnectProof.MatchString(proof) {
		return ""
	}
	return proof
}

func stageMigration(configPath, dir, target, session, mode string, allowHTTP bool) error {
	endpoint, err := url.Parse(target)
	if err != nil || endpoint.Hostname() == "" || endpoint.User != nil || endpoint.RawQuery != "" || endpoint.Fragment != "" ||
		(endpoint.Path != "" && endpoint.Path != "/") || (endpoint.Scheme != "http" && endpoint.Scheme != "https") || !migrationID.MatchString(session) {
		return fmt.Errorf("invalid migration target or session")
	}
	info, err := os.Lstat(dir)
	if err != nil || !info.IsDir() || info.Mode().Perm() != 0700 {
		return fmt.Errorf("migration stage is not private")
	}
	cfg, err := config.Load(configPath)
	if err != nil {
		return fmt.Errorf("invalid existing configuration")
	}
	if cfg.Agent.AuthMode != mode {
		return fmt.Errorf("existing authentication mode does not match the migration")
	}
	data, err := os.ReadFile(configPath)
	if err != nil {
		return err
	}
	doc, err := lifecycleDocument(data)
	if err != nil {
		return err
	}
	server, err := configSection(doc, "server")
	if err != nil {
		return err
	}
	if err := setConfigField(server, "url", target); err != nil {
		return err
	}
	if cfg.Agent.AuthMode == "bound" {
		agent, err := configSection(doc, "agent")
		if err != nil {
			return err
		}
		// Match the bound client canonical form (including default ports and case).
		endpoint.Host = strings.ToLower(endpoint.Host)
		if (endpoint.Scheme == "https" && endpoint.Port() == "443") || (endpoint.Scheme == "http" && endpoint.Port() == "80") {
			endpoint.Host = strings.TrimSuffix(endpoint.Host, ":"+endpoint.Port())
		}
		endpoint.Path = ""
		canonical := endpoint.String()
		if cfg.Agent.Generation <= 0 || !filepath.IsAbs(cfg.Agent.IdentityDir) || filepath.Clean(cfg.Agent.IdentityDir) != cfg.Agent.IdentityDir {
			return fmt.Errorf("invalid existing bound identity")
		}
		if err := setConfigField(agent, "identity-server-url", canonical); err != nil {
			return err
		}
		if endpoint.Scheme == "http" {
			if !allowHTTP || !cfg.Agent.AllowInsecureHTTP {
				return fmt.Errorf("plaintext bound migration requires an existing explicit opt-in and server permission")
			}
		}
		ownership, err := json.Marshal(struct {
			Server     string `json:"server"`
			Generation int64  `json:"generation"`
		}{canonical, cfg.Agent.Generation})
		if err != nil {
			return err
		}
		if err := os.WriteFile(filepath.Join(dir, "ownership.json"), ownership, 0600); err != nil {
			return err
		}
		if err := os.WriteFile(filepath.Join(dir, "identity-dir"), []byte(cfg.Agent.IdentityDir), 0600); err != nil {
			return err
		}
	}
	staged, err := yaml.Marshal(doc)
	if err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(dir, "agent.yaml"), staged, 0600)
}

func stageLifecycle(configPath, dir, id, from, mode, operation string, generation int64, allowHTTP bool) error {
	info, err := os.Lstat(dir)
	if err != nil || !info.IsDir() || info.Mode().Perm() != 0700 {
		return fmt.Errorf("lifecycle stage is not private")
	}
	cfg, err := config.Load(configPath)
	if err != nil || cfg.Agent.ID == "" || cfg.Agent.ID != id || cfg.Agent.AuthMode != from {
		return fmt.Errorf("existing agent identity or mode does not match")
	}
	if operation == "MIGRATE_URL" {
		if mode != from || (mode == "bound" && cfg.Agent.Generation != generation) {
			return fmt.Errorf("existing migration identity does not match")
		}
		return nil // stageMigration owns the address and bound pin changes.
	}
	if operation == "VALIDATE_REINSTALL" {
		if from != mode || (mode == "bound" && cfg.Agent.Generation != generation) {
			return fmt.Errorf("existing reinstall identity does not match")
		}
		return nil
	}
	if operation != "REINSTALL" && operation != "REBIND" && operation != "SWITCH_MODE" {
		return fmt.Errorf("unsupported lifecycle operation")
	}
	if (from == mode) == (operation == "SWITCH_MODE") {
		return fmt.Errorf("unexpected authentication mode change")
	}
	if mode == "legacy" {
		if err := stagePrivatePath(dir, "bootstrap-path", cfg.Agent.BootstrapTokenFile); err != nil {
			return err
		}
	}
	if operation == "REINSTALL" || (operation == "REBIND" && mode == "legacy") {
		if mode == "bound" && cfg.Agent.Generation != generation {
			return fmt.Errorf("existing bound generation does not match")
		}
		return nil // No YAML fields change.
	}
	data, err := os.ReadFile(configPath)
	if err != nil {
		return err
	}
	doc, err := lifecycleDocument(data)
	if err != nil {
		return err
	}
	agent, err := configSection(doc, "agent")
	if err != nil {
		return err
	}
	if err := setConfigField(agent, "auth-mode", mode); err != nil {
		return err
	}
	if mode == "bound" {
		if generation <= 0 {
			return fmt.Errorf("invalid target generation")
		}
		if cfg.Agent.IdentityDir == "" {
			cfg.Agent.IdentityDir = "/opt/easyshell/identity"
		}
		if err := stagePrivatePath(dir, "identity-dir", cfg.Agent.IdentityDir); err != nil {
			return err
		}
		if err := stagePrivatePath(dir, "enrollment-path", cfg.Agent.EnrollmentFile); err != nil {
			return err
		}
		if err := setConfigField(agent, "generation", generation); err != nil {
			return err
		}
		if err := setConfigField(agent, "identity-dir", cfg.Agent.IdentityDir); err != nil {
			return err
		}
		if err := setConfigField(agent, "enrollment-token-file", cfg.Agent.EnrollmentFile); err != nil {
			return err
		}
		if operation == "SWITCH_MODE" {
			if err := setConfigField(agent, "identity-server-url", cfg.Server.URL); err != nil {
				return err
			}
			if strings.HasPrefix(cfg.Server.URL, "http://") && (!allowHTTP || !cfg.Agent.AllowInsecureHTTP) {
				return fmt.Errorf("plaintext bound mode requires an existing explicit opt-in and server permission")
			}
		}
	} else if mode != "legacy" {
		return fmt.Errorf("invalid target mode")
	}
	staged, err := yaml.Marshal(doc)
	if err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(dir, "agent.yaml"), staged, 0600)
}

func stagePrivatePath(dir, name, path string) error {
	// Unmanaged custom locations require an operator to update them independently.
	if filepath.Clean(path) != path || !strings.HasPrefix(path, "/opt/easyshell/") ||
		strings.ContainsAny(path, "\x00\r\n") {
		return fmt.Errorf("unsupported private agent path")
	}
	return os.WriteFile(filepath.Join(dir, name), []byte(path), 0600)
}

func lifecycleDocument(data []byte) (*yaml.Node, error) {
	var doc yaml.Node
	decoder := yaml.NewDecoder(strings.NewReader(string(data)))
	if err := decoder.Decode(&doc); err != nil || len(doc.Content) != 1 || doc.Content[0].Kind != yaml.MappingNode {
		return nil, fmt.Errorf("invalid existing YAML document")
	}
	if err := decoder.Decode(&yaml.Node{}); err != io.EOF {
		return nil, fmt.Errorf("expected one existing YAML document")
	}
	return &doc, nil
}

func configSection(doc *yaml.Node, name string) (*yaml.Node, error) {
	root := doc.Content[0]
	for i := 0; i < len(root.Content); i += 2 {
		if root.Content[i].Value == name {
			section := root.Content[i+1]
			if section.Kind != yaml.MappingNode || section.Anchor != "" {
				return nil, fmt.Errorf("cannot update shared or non-mapping %s section", name)
			}
			return section, nil
		}
	}
	section := &yaml.Node{Kind: yaml.MappingNode, Tag: "!!map"}
	root.Content = append(root.Content, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: name}, section)
	return section, nil
}

func setConfigField(section *yaml.Node, key string, value any) error {
	var replacement yaml.Node
	if err := replacement.Encode(value); err != nil {
		return err
	}
	for i := 0; i < len(section.Content); i += 2 {
		if section.Content[i].Value == key {
			original := section.Content[i+1]
			if original.Anchor != "" {
				return fmt.Errorf("cannot update shared value for %s", key)
			}
			replacement.HeadComment, replacement.LineComment, replacement.FootComment =
				original.HeadComment, original.LineComment, original.FootComment
			section.Content[i+1] = &replacement
			return nil
		}
	}
	section.Content = append(section.Content, &yaml.Node{Kind: yaml.ScalarNode, Tag: "!!str", Value: key}, &replacement)
	return nil
}
