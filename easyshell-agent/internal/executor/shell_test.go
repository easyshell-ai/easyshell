package executor

import (
	"context"
	"io"
	"strings"
	"testing"
	"testing/iotest"
	"time"
)

func TestStreamLinesRejectsOverlongLineAndKeepsReading(t *testing.T) {
	input := "first\r\n" + strings.Repeat("x", maxLineBytes+10) + "\n" + "\nlast"
	var lines []string
	capture := streamLines(strings.NewReader(input), func(line string) {
		lines = append(lines, line)
	})
	if !capture.Truncated || capture.Failed {
		t.Fatalf("capture = %+v", capture)
	}
	if len(lines) != 4 {
		t.Fatalf("lines = %d, first = %q", len(lines), firstLine(lines))
	}
	if lines[0] != "first" {
		t.Fatalf("CRLF line = %q", lines[0])
	}
	if !strings.HasPrefix(lines[1], LineTruncatedMarker) {
		t.Fatalf("overlong line marker = %q", lines[1])
	}
	if strings.Contains(lines[1], "xxxx") {
		t.Fatalf("overlong line leaked content: %q", lines[1])
	}
	if lines[2] != "" || lines[3] != "last" {
		t.Fatalf("lines after overlong line = %#v", lines[2:])
	}
}

func TestStreamLinesDistinguishesReadFailureFromEOF(t *testing.T) {
	for _, end := range []error{io.EOF, io.ErrClosedPipe} {
		var lines []string
		input := io.MultiReader(strings.NewReader(LineTruncatedMarker+"\npartial"), iotest.ErrReader(end))
		capture := streamLines(input, func(line string) { lines = append(lines, line) })
		if capture.Truncated || capture.Failed != (end != io.EOF) {
			t.Fatalf("end=%v capture=%+v", end, capture)
		}
		if end == io.EOF && (len(lines) != 2 || lines[1] != "partial") || end != io.EOF && len(lines) != 1 {
			t.Fatalf("end=%v lines=%q", end, lines)
		}
	}
}

func firstLine(lines []string) string {
	if len(lines) == 0 {
		return ""
	}
	return lines[0]
}

func TestExecuteWithCallbackHandlesOverlongLine(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	start := time.Now()
	var lines []string
	exitCode, capture, err := New().ExecuteWithCallback(ctx,
		"head -c 3000000 /dev/zero | tr '\\0' 'a'; echo; echo done",
		func(line string) { lines = append(lines, line) })
	if err != nil || exitCode != 0 || !capture.Truncated {
		t.Fatalf("exit=%d capture=%+v err=%v", exitCode, capture, err)
	}
	if elapsed := time.Since(start); elapsed > 5*time.Second {
		t.Fatalf("overlong line stalled the reader for %s", elapsed)
	}
	if len(lines) != 2 || !strings.HasPrefix(lines[0], LineTruncatedMarker) || lines[1] != "done" {
		t.Fatalf("unexpected lines: marker=%v count=%d", len(lines) > 0 && strings.HasPrefix(lines[0], LineTruncatedMarker), len(lines))
	}
}

func TestExecuteWithCallbackNeverTruncatesInsidePrivateKeyBlock(t *testing.T) {
	var lines []string
	exitCode, _, err := New().ExecuteWithCallback(context.Background(),
		"echo '-----BEGIN PRIVATE KEY-----'; head -c 2000000 /dev/zero | tr '\\0' 'A'; echo; echo '-----END PRIVATE KEY-----'; echo done",
		func(line string) { lines = append(lines, line) })
	if err != nil || exitCode != 0 {
		t.Fatalf("exit=%d err=%v", exitCode, err)
	}
	var markers int
	for _, line := range lines {
		if strings.HasPrefix(line, LineTruncatedMarker) {
			markers++
		}
		if strings.Contains(line, strings.Repeat("A", 64)) {
			t.Fatalf("private-key body leaked or was truncated: %d-byte line", len(line))
		}
	}
	if markers != 1 {
		t.Fatalf("truncation markers = %d", markers)
	}
	if lines[len(lines)-1] != "done" {
		t.Fatalf("last line = %q", lines[len(lines)-1])
	}
}

func TestExecuteWithCallbackReturnsAfterTimeoutKillsProcessGroup(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	start := time.Now()
	_, _, err := New().ExecuteWithCallback(ctx, "sleep 30 & wait", func(string) {})
	if err != nil {
		t.Fatalf("ExecuteWithCallback() error = %v", err)
	}
	if elapsed := time.Since(start); elapsed > 3*time.Second {
		t.Fatalf("timeout took %s; process group was not reaped", elapsed)
	}
}

func TestExecuteWithCallbackStreamsOutput(t *testing.T) {
	var lines []string
	exitCode, capture, err := New().ExecuteWithCallback(context.Background(), "printf 'one\\ntwo\\n'", func(line string) {
		lines = append(lines, line)
	})
	if err != nil || exitCode != 0 || capture.Failed || capture.Truncated {
		t.Fatalf("exit=%d capture=%+v err=%v", exitCode, capture, err)
	}
	if len(lines) != 2 || lines[0] != "one" || lines[1] != "two" {
		t.Fatalf("lines = %#v", lines)
	}
}
