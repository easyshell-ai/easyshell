// Package remoteconfig polls the server's versioned agent configuration and
// applies the live-changeable keys. It tracks the applied hash and time so the
// heartbeat can report configuration state.
package remoteconfig

import (
	"context"
	"log/slog"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
)

const pollInterval = 10 * time.Second

// HeartbeatUpdater is the subset of the heartbeat service this package needs.
type HeartbeatUpdater interface {
	UpdateInterval(time.Duration)
}

// Applier owns the polling loop and the applied configuration snapshot.
type Applier struct {
	client      *client.HTTPClient
	agentID     string
	heartbeat   HeartbeatUpdater
	setLogLevel func(string) bool

	mu        sync.RWMutex
	hash      string
	appliedAt time.Time
	logLevel  atomic.Value // string
}

// New builds an Applier. setLogLevel applies a validated level to the live
// logger and reports whether the value was understood. initialLogLevel is
// reported until the server supplies a valid level.
func New(c *client.HTTPClient, agentID string, heartbeat HeartbeatUpdater, setLogLevel func(string) bool, initialLogLevel string) *Applier {
	a := &Applier{
		client:      c,
		agentID:     agentID,
		heartbeat:   heartbeat,
		setLogLevel: setLogLevel,
	}
	level, ok := normalizeLogLevel(initialLogLevel)
	if !ok {
		level = "info"
	}
	a.logLevel.Store(level)
	return a
}

// Run polls immediately, then every 10 seconds until ctx is cancelled.
func (a *Applier) Run(ctx context.Context) {
	a.Poll()
	ticker := time.NewTicker(pollInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			a.Poll()
		}
	}
}

// Poll fetches config v2 and falls back to the legacy endpoint when an older
// server does not implement it.
func (a *Applier) Poll() {
	cfg, err := a.client.GetConfigV2()
	if err == nil {
		a.applyValues(cfg.Values)
		a.markApplied(cfg.Hash)
		return
	}
	slog.Debug("config v2 unavailable; falling back to legacy agent config", "error", err)

	values, err := a.client.GetConfig(a.agentID)
	if err != nil {
		slog.Warn("failed to poll config", "error", err)
		return
	}
	a.applyValues(values)
}

func (a *Applier) applyValues(values map[string]string) {
	if value, ok := values["agent.heartbeat.interval"]; ok && a.heartbeat != nil {
		if seconds, err := strconv.Atoi(strings.TrimSpace(value)); err == nil && seconds >= 1 && seconds <= 86400 {
			a.heartbeat.UpdateInterval(time.Duration(seconds) * time.Second)
		} else {
			slog.Warn("ignoring invalid remote heartbeat interval", "value", value)
		}
	}
	if value, ok := values["agent.log.level"]; ok {
		if level, valid := normalizeLogLevel(value); valid {
			if a.setLogLevel == nil || a.setLogLevel(level) {
				a.logLevel.Store(level)
			}
		} else {
			slog.Warn("ignoring invalid remote log level", "value", value)
		}
	}
	// agent.metrics.interval is deliberately not applied: metrics ride on the
	// heartbeat, and two independent intervals made heartbeats oscillate.
}

func (a *Applier) markApplied(hash string) {
	if hash == "" {
		return
	}
	a.mu.Lock()
	if a.hash == hash {
		a.mu.Unlock()
		return
	}
	a.hash = hash
	a.appliedAt = time.Now().UTC()
	a.mu.Unlock()
	// Never log configuration values: an override could contain operator data.
	slog.Info("applied remote config", "hash", hash)
}

// State returns the applied configuration hash and RFC3339 application time.
func (a *Applier) State() (hash, appliedAt string) {
	a.mu.RLock()
	defer a.mu.RUnlock()
	if a.hash == "" {
		return "", ""
	}
	return a.hash, a.appliedAt.Format(time.RFC3339)
}

// LogLevel returns the currently applied level.
func (a *Applier) LogLevel() string {
	if level, ok := a.logLevel.Load().(string); ok && level != "" {
		return level
	}
	return "info"
}

func normalizeLogLevel(value string) (string, bool) {
	switch strings.ToLower(strings.TrimSpace(value)) {
	case "debug":
		return "debug", true
	case "info", "":
		return "info", true
	case "warn", "warning":
		return "warn", true
	case "error":
		return "error", true
	default:
		return "", false
	}
}
