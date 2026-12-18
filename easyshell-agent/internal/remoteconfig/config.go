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

// StartupInterval is the longest safe period before the first configuration poll succeeds.
const StartupInterval = 30 * time.Second

// Snapshot is one applied version. Metrics are collected once per heartbeat.
type Snapshot struct {
	Interval  time.Duration
	LogLevel  slog.Level
	Hash      string
	AppliedAt string
}

// Applier publishes immutable snapshots to the logger and heartbeat. Only
// writers serialize; a slow poll never stalls either reader.
type Applier struct {
	pollMu  sync.Mutex
	current atomic.Pointer[Snapshot]
	changed chan struct{}
}

func New(intervalSeconds int, initialLogLevel string) *Applier {
	a := &Applier{changed: make(chan struct{}, 1)}
	level, _ := parseLogLevel(initialLogLevel)
	// An unversioned local setting cannot establish a longer server deadline. A
	// successful poll will publish the configured interval, even if it matches YAML.
	interval := min(time.Duration(intervalSeconds)*time.Second, StartupInterval)
	a.current.Store(&Snapshot{Interval: interval, LogLevel: level})
	return a
}

// Level implements slog.Leveler directly against the published version.
func (a *Applier) Level() slog.Level { return a.current.Load().LogLevel }

func (a *Applier) Snapshot() Snapshot { return *a.current.Load() }

func (a *Applier) IntervalChanged() <-chan struct{} { return a.changed }

// Run polls immediately, then every 10 seconds until ctx is cancelled.
func (a *Applier) Run(ctx context.Context, c *client.HTTPClient, agentID string) {
	a.Poll(ctx, c, agentID)
	ticker := time.NewTicker(pollInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			a.Poll(ctx, c, agentID)
		}
	}
}

// Poll fetches config v2 and falls back to the legacy endpoint when an older
// server does not implement it.
func (a *Applier) Poll(ctx context.Context, c *client.HTTPClient, agentID string) {
	a.pollMu.Lock()
	defer a.pollMu.Unlock()
	cfg, err := c.GetConfigV2(ctx)
	if err == nil {
		if cfg.Hash != "" && cfg.Hash != a.current.Load().Hash {
			a.apply(cfg.Values, cfg.Hash)
		}
		return
	}
	// A transient failure must not replace a known per-host override with global defaults.
	if a.current.Load().Hash != "" || !errors.Is(err, client.ErrConfigV2Unsupported) {
		slog.Warn("versioned agent config unavailable; retaining current settings")
		return
	}

	values, err := c.GetConfig(ctx, agentID)
	if err != nil {
		slog.Warn("failed to poll config", "error", err)
		return
	}
	a.apply(values, "")
}

func (a *Applier) apply(values map[string]string, hash string) {
	previous := a.Snapshot()
	next := previous
	raw, hasInterval := values["agent.heartbeat.interval"]
	if hasInterval {
		seconds, err := strconv.Atoi(strings.TrimSpace(raw))
		if err != nil || seconds < 1 || seconds > 3600 {
			return
		}
		next.Interval = time.Duration(seconds) * time.Second
	}
	if value, ok := values["agent.log.level"]; ok {
		level, valid := parseLogLevel(value)
		if !valid {
			return
		}
		next.LogLevel = level
	} else if !hasInterval {
		return
	}
	if hash != "" {
		next.Hash = hash
		next.AppliedAt = time.Now().UTC().Format(time.RFC3339)
	}
	if next == previous {
		return
	}
	a.current.Store(&next)
	if next.Interval != previous.Interval {
		select {
		case a.changed <- struct{}{}:
		default:
		}
	}
	if hash != "" {
		slog.Info("applied remote config", "hash", hash)
	}
}

func parseLogLevel(value string) (slog.Level, bool) {
	switch strings.ToLower(strings.TrimSpace(value)) {
	case "debug":
		return slog.LevelDebug, true
	case "info", "":
		return slog.LevelInfo, true
	case "warn", "warning":
		return slog.LevelWarn, true
	case "error":
		return slog.LevelError, true
	default:
		return slog.LevelInfo, false
	}
}
