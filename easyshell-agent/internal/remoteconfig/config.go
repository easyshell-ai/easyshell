// Package remoteconfig polls the server's versioned agent configuration and
// applies the live-changeable keys. It tracks the applied hash and time so the
// heartbeat can report configuration state.
package remoteconfig

import (
	"context"
	"errors"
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
		if cfg.Hash != "" && a.applyValues(cfg.Values) {
			a.markApplied(cfg.Hash)
		}
		return
	}
	// A transient failure must not replace a known per-host override with global defaults.
	if hash, _ := a.State(); hash != "" || !errors.Is(err, client.ErrConfigV2Unsupported) {
		slog.Warn("versioned agent config unavailable; retaining current settings")
		return
	}

	values, err := a.client.GetConfig(a.agentID)
	if err != nil {
		slog.Warn("failed to poll config", "error", err)
		return
	}
	a.applyValues(values)
}

func (a *Applier) applyValues(values map[string]string) bool {
	// Validate before changing either setting. Metrics share the heartbeat cadence.
	raw, hasInterval := values["agent.heartbeat.interval"]
	seconds, err := strconv.Atoi(strings.TrimSpace(raw))
	if hasInterval && (err != nil || seconds < 1 || seconds > 3600 || a.heartbeat == nil) {
		return false
	}
	if value, ok := values["agent.log.level"]; ok {
		level, valid := normalizeLogLevel(value)
		if !valid || a.setLogLevel == nil || !a.setLogLevel(level) {
			return false
		}
		a.logLevel.Store(level)
	} else if !hasInterval {
		return false
	}
	if hasInterval {
		a.heartbeat.UpdateInterval(time.Duration(seconds) * time.Second)
	}
	return true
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
