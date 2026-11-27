package hostaction

import (
	"context"
	"errors"
	"strings"
	"sync"
	"testing"
	"time"
)

const (
	rebootActionID   = "11111111-1111-4111-8111-111111111111"
	shutdownActionID = "22222222-2222-4222-8222-222222222222"
	restartActionID  = "33333333-3333-4333-8333-333333333333"
)

func testHandler(t *testing.T) *Handler {
	t.Helper()
	h := New(16)
	h.goos = "linux"
	h.euid = 0
	h.systemdAvailable = func() bool { return true }
	h.resolveSystemctl = func() (string, error) { return "/usr/bin/systemctl", nil }
	h.sleep = func(time.Duration) {}
	return h
}

func TestHostActionAcknowledgesBeforeExecutingAndDeduplicates(t *testing.T) {
	for _, tc := range []struct {
		name, action, actionID, wantSubcommand string
	}{
		{"reboot", ActionRebootHost, rebootActionID, "reboot"},
		{"shutdown", ActionShutdownHost, shutdownActionID, "poweroff"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			h := testHandler(t)
			var mu sync.Mutex
			var events []string
			ran := make(chan struct{})
			h.run = func(_ context.Context, name string, args ...string) error {
				mu.Lock()
				events = append(events, "run:"+name+" "+strings.Join(args, " "))
				mu.Unlock()
				close(ran)
				return nil
			}
			report := func(result Result) error {
				mu.Lock()
				events = append(events, "report:"+result.Status)
				mu.Unlock()
				return nil
			}

			h.Handle(context.Background(), tc.actionID, tc.action, 1, report)
			select {
			case <-ran:
			case <-time.After(2 * time.Second):
				t.Fatal("host action did not execute")
			}

			// A duplicate in the dedupe window is ignored entirely.
			h.Handle(context.Background(), tc.actionID, tc.action, 1, report)

			mu.Lock()
			defer mu.Unlock()
			if len(events) != 2 {
				t.Fatalf("events = %v", events)
			}
			if events[0] != "report:"+StatusAccepted {
				t.Fatalf("ack did not precede execution: %v", events)
			}
			want := "run:/usr/bin/systemctl " + tc.wantSubcommand
			if events[1] != want {
				t.Fatalf("command = %q, want %q", events[1], want)
			}
		})
	}
}

func TestRestartAgentAcknowledgesThenExits(t *testing.T) {
	h := testHandler(t)
	exits := make(chan int, 1)
	h.exit = func(code int) { exits <- code }
	var mu sync.Mutex
	var events []string
	report := func(result Result) error {
		mu.Lock()
		events = append(events, result.Status)
		mu.Unlock()
		return nil
	}

	h.Handle(context.Background(), restartActionID, ActionRestartAgent, 1, report)
	select {
	case code := <-exits:
		if code != 1 {
			t.Fatalf("exit code = %d", code)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("restart action did not exit")
	}
	mu.Lock()
	defer mu.Unlock()
	if len(events) != 1 || events[0] != StatusAccepted {
		t.Fatalf("events = %v", events)
	}
}

func TestHostActionRejectsUnsupportedRequests(t *testing.T) {
	for _, tc := range []struct {
		name   string
		mutate func(*Handler)
		action string
		id     string
	}{
		{"bad-action", func(*Handler) {}, "DELETE_EVERYTHING", rebootActionID},
		{"bad-id", func(*Handler) {}, ActionRebootHost, "not-a-uuid"},
		{"empty-id", func(*Handler) {}, ActionRebootHost, ""},
		{"not-linux", func(h *Handler) { h.goos = "darwin" }, ActionRebootHost, rebootActionID},
		{"not-root", func(h *Handler) { h.euid = 1000 }, ActionRebootHost, rebootActionID},
		{"no-systemd", func(h *Handler) { h.systemdAvailable = func() bool { return false } }, ActionRebootHost, rebootActionID},
		{"no-systemctl", func(h *Handler) {
			h.resolveSystemctl = func() (string, error) { return "", errors.New("missing") }
		}, ActionShutdownHost, shutdownActionID},
		{"restart-no-systemd", func(h *Handler) { h.systemdAvailable = func() bool { return false } }, ActionRestartAgent, restartActionID},
	} {
		t.Run(tc.name, func(t *testing.T) {
			h := testHandler(t)
			tc.mutate(h)
			ran := false
			h.run = func(context.Context, string, ...string) error { ran = true; return nil }
			h.exit = func(int) { ran = true }
			var status string
			var detail string
			h.Handle(context.Background(), tc.id, tc.action, 1, func(result Result) error {
				status = result.Status
				detail = result.Detail
				return nil
			})
			time.Sleep(20 * time.Millisecond)
			if ran {
				t.Fatal("unsupported request executed")
			}
			if status != StatusFailed || detail == "" {
				t.Fatalf("result status=%q detail=%q", status, detail)
			}
		})
	}
}

func TestActionIDMemoryIsBounded(t *testing.T) {
	h := New(2)
	if !h.remember("a") || !h.remember("b") {
		t.Fatal("new action IDs rejected")
	}
	if h.remember("a") {
		t.Fatal("duplicate accepted")
	}
	if !h.remember("c") {
		t.Fatal("new ID rejected after capacity")
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.seen) != 2 || len(h.order) != 2 {
		t.Fatalf("seen=%d order=%d", len(h.seen), len(h.order))
	}
	if _, ok := h.seen["a"]; ok {
		t.Fatal("oldest ID was not evicted")
	}
}

func TestActionDelayBounds(t *testing.T) {
	if got := actionDelay(0); got != time.Second {
		t.Fatalf("zero delay = %s", got)
	}
	if got := actionDelay(-5); got != time.Second {
		t.Fatalf("negative delay = %s", got)
	}
	if got := actionDelay(1); got != time.Second {
		t.Fatalf("one second delay = %s", got)
	}
	if got := actionDelay(100000); got != maxDelay {
		t.Fatalf("oversized delay = %s", got)
	}
}
