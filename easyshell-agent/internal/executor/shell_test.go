package executor

import (
	"context"
	"testing"
	"time"
)

func TestExecuteWithCallbackReturnsAfterTimeoutKillsProcessGroup(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	start := time.Now()
	_, err := New().ExecuteWithCallback(ctx, "sleep 30 & wait", func(string) {})
	if err != nil {
		t.Fatalf("ExecuteWithCallback() error = %v", err)
	}
	if elapsed := time.Since(start); elapsed > 3*time.Second {
		t.Fatalf("timeout took %s; process group was not reaped", elapsed)
	}
}

func TestExecuteWithCallbackStreamsOutput(t *testing.T) {
	var lines []string
	exitCode, err := New().ExecuteWithCallback(context.Background(), "printf 'one\\ntwo\\n'", func(line string) {
		lines = append(lines, line)
	})
	if err != nil || exitCode != 0 {
		t.Fatalf("exit=%d err=%v", exitCode, err)
	}
	if len(lines) != 2 || lines[0] != "one" || lines[1] != "two" {
		t.Fatalf("lines = %#v", lines)
	}
}
