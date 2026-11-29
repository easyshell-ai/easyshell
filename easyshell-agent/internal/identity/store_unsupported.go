//go:build !linux

package identity

import (
	"crypto/ed25519"
	"errors"
)

type Identity struct {
	AgentID    string             `json:"agent_id"`
	PrivateKey ed25519.PrivateKey `json:"private_key"`
}

// LoadOrCreate fails closed on platforms without this storage implementation.
func LoadOrCreate(dir, agentID string) (*Identity, error) {
	return nil, errors.New("identity: secure storage unsupported on this platform")
}

func LoadBound(dir, agentID, server string, generation int64) (*Identity, error) {
	return nil, errors.New("identity: secure storage unsupported on this platform")
}

func LoadBoundOrigins(dir, agentID, server, identityServer string, generation int64) (*Identity, error) {
	return nil, errors.New("identity: secure storage unsupported on this platform")
}

func ReadEnrollmentFile(path string) ([]byte, error) {
	return nil, errors.New("identity: secure storage unsupported on this platform")
}

func IsEnrolled(dir string) (bool, error) { return false, errors.New("identity: unsupported platform") }
func MarkEnrolled(dir string) error       { return errors.New("identity: unsupported platform") }

func PrepareDirectory(dir string) error { return errors.New("identity: unsupported platform") }
