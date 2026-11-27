// Package hostaction validates and executes at-most-once host lifecycle
// actions requested over the authenticated agent WebSocket.
package hostaction

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"os/exec"
	"regexp"
	"runtime"
	"strings"
	"sync"
	"time"
)

const (
	ActionRestartAgent = "RESTART_AGENT"
	ActionRebootHost   = "REBOOT_HOST"
	ActionShutdownHost = "SHUTDOWN_HOST"

	StatusAccepted = "ACCEPTED"
	StatusFailed   = "FAILED"

	defaultSeenLimit = 256
	minDelay         = time.Second
	maxDelay         = 5 * time.Minute
	commandTimeout   = 30 * time.Second
)

// A server action ID is a canonical UUID (Java UUID.toString). Accept upper or
// lower case hex but nothing else, so an ID cannot smuggle control characters
// into logs or the result frame.
var actionIDPattern = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

// Result is the payload of a host_action_result frame.
type Result struct {
	ActionID string `json:"actionId"`
	Status   string `json:"status"`
	Detail   string `json:"detail,omitempty"`
}

// Handler validates, acknowledges and executes host actions. The zero value is
// not usable; use New.
type Handler struct {
	mu      sync.Mutex
	seen    map[string]struct{}
	order   []string
	maxSeen int

	goos             string
	euid             int
	systemdAvailable func() bool
	resolveSystemctl func() (string, error)
	run              func(context.Context, string, ...string) error
	sleep            func(time.Duration)
	exit             func(int)
}

// New returns a production handler with a bounded action-ID memory.
func New(maxSeen int) *Handler {
	if maxSeen <= 0 {
		maxSeen = defaultSeenLimit
	}
	return &Handler{
		seen:             make(map[string]struct{}),
		maxSeen:          maxSeen,
		goos:             runtime.GOOS,
		euid:             os.Geteuid(),
		systemdAvailable: systemdLooksAvailable,
		resolveSystemctl: findSystemctl,
		run: func(ctx context.Context, name string, args ...string) error {
			return exec.CommandContext(ctx, name, args...).Run()
		},
		sleep: time.Sleep,
		exit:  os.Exit,
	}
}

// Handle consumes one host_action frame. report is called synchronously with
// ACCEPTED before any action is scheduled. Invalid, unsupported, duplicate and
// non-root/non-systemd requests never execute.
func (h *Handler) Handle(_ context.Context, actionID, action string, delaySeconds int, report func(Result) error) {
	if report == nil {
		report = func(Result) error { return nil }
	}
	actionID = strings.TrimSpace(actionID)

	if !actionIDPattern.MatchString(actionID) {
		slog.Warn("rejected host action with an invalid action ID")
		_ = report(Result{ActionID: truncateID(actionID), Status: StatusFailed, Detail: "invalid action ID"})
		return
	}
	if !allowedAction(action) {
		slog.Warn("rejected unsupported host action", "action_id", actionID, "action", action)
		_ = report(Result{ActionID: actionID, Status: StatusFailed, Detail: "unsupported action"})
		return
	}

	systemctl, err := h.validateHost(action)
	if err != nil {
		slog.Warn("rejected unsupported host action", "action_id", actionID, "action", action, "error", err)
		_ = report(Result{ActionID: actionID, Status: StatusFailed, Detail: err.Error()})
		return
	}

	if !h.remember(actionID) {
		slog.Warn("ignored duplicate host action", "action_id", actionID, "action", action)
		return
	}

	if err := report(Result{ActionID: actionID, Status: StatusAccepted, Detail: "systemd"}); err != nil {
		// The server may mark the action UNKNOWN after a lost acknowledgement,
		// but the request was accepted once and must not be silently dropped.
		slog.Warn("host action acknowledgement failed; executing anyway", "action_id", actionID, "action", action, "error", err)
	}

	delay := actionDelay(delaySeconds)
	go h.act(actionID, action, systemctl, delay, report)
}

func allowedAction(action string) bool {
	switch action {
	case ActionRestartAgent, ActionRebootHost, ActionShutdownHost:
		return true
	default:
		return false
	}
}

// validateHost enforces Linux + root + systemd. Reboot/shutdown additionally
// resolve an absolute systemctl path before the action is acknowledged.
func (h *Handler) validateHost(action string) (string, error) {
	if h.goos != "linux" {
		return "", errors.New("unsupported: host is not Linux")
	}
	if h.euid != 0 {
		return "", errors.New("unsupported: agent is not root")
	}
	if h.systemdAvailable == nil || !h.systemdAvailable() {
		return "", errors.New("unsupported: systemd is not running")
	}
	if action == ActionRestartAgent {
		return "", nil
	}
	if h.resolveSystemctl == nil {
		return "", errors.New("unsupported: systemctl is unavailable")
	}
	path, err := h.resolveSystemctl()
	if err != nil || path == "" {
		return "", errors.New("unsupported: systemctl is unavailable")
	}
	return path, nil
}

// remember records an action ID before execution. The map is bounded so a long
// lived agent cannot grow without limit. A duplicate is never executed twice
// while it remains in this window.
func (h *Handler) remember(actionID string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if _, exists := h.seen[actionID]; exists {
		return false
	}
	h.seen[actionID] = struct{}{}
	h.order = append(h.order, actionID)
	if len(h.order) > h.maxSeen {
		oldest := h.order[0]
		h.order = h.order[1:]
		delete(h.seen, oldest)
	}
	return true
}

func (h *Handler) act(actionID, action, systemctl string, delay time.Duration, report func(Result) error) {
	if h.sleep != nil {
		h.sleep(delay)
	}
	switch action {
	case ActionRestartAgent:
		slog.Info("restarting agent on host action")
		if h.exit != nil {
			h.exit(1)
		}
	case ActionRebootHost, ActionShutdownHost:
		subcommand := "reboot"
		if action == ActionShutdownHost {
			subcommand = "poweroff"
		}
		ctx, cancel := context.WithTimeout(context.Background(), commandTimeout)
		defer cancel()
		if h.run == nil {
			slog.Error("host power command runner is unavailable", "action", action)
			return
		}
		if err := h.run(ctx, systemctl, subcommand); err != nil {
			// At-most-once: never retry automatically, and never report success.
			slog.Error("host power command failed", "action", action, "error", err)
			if report != nil {
				_ = report(Result{ActionID: actionID, Status: StatusFailed, Detail: "host power command failed"})
			}
		}
	}
}

func actionDelay(delaySeconds int) time.Duration {
	if delaySeconds <= 0 {
		return minDelay
	}
	delay := time.Duration(delaySeconds) * time.Second
	if delay < minDelay {
		return minDelay
	}
	if delay > maxDelay {
		return maxDelay
	}
	return delay
}

func truncateID(id string) string {
	if len(id) > 64 {
		return id[:64]
	}
	return id
}

// systemdLooksAvailable distinguishes a real systemd PID 1 environment from a
// container that merely happens to ship the systemctl binary.
func systemdLooksAvailable() bool {
	info, err := os.Stat("/run/systemd/system")
	return err == nil && info.IsDir()
}

// findSystemctl prefers fixed absolute paths before consulting PATH.
func findSystemctl() (string, error) {
	for _, path := range []string{"/usr/bin/systemctl", "/bin/systemctl"} {
		if info, err := os.Stat(path); err == nil && !info.IsDir() {
			return path, nil
		}
	}
	path, err := exec.LookPath("systemctl")
	if err != nil {
		return "", fmt.Errorf("systemctl not found")
	}
	return path, nil
}
