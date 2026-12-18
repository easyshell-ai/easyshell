package ws

import (
	"context"
	"errors"
	"strings"
	"testing"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/executor"
)

func TestJobOutputKeepsSmallResults(t *testing.T) {
	var output jobOutput
	output.appendLine("first")
	output.appendLine("second")
	got, truncated := output.result()
	if truncated {
		t.Fatal("small output must not be truncated")
	}
	if got != "first\nsecond" {
		t.Fatalf("output = %q", got)
	}
}

func TestJobOutputDropsAccumulationAfterLimit(t *testing.T) {
	var output jobOutput
	line := strings.Repeat("x", 32*1024)
	for i := 0; i < 100; i++ {
		output.appendLine(line)
	}
	got, truncated := output.result()
	if !truncated {
		t.Fatal("5MB output must be marked as truncated")
	}
	if got != "" {
		t.Fatalf("truncated result must not expose partial output, got %d bytes", len(got))
	}
	result := output.terminalResult("j", 0, executor.Capture{}, nil, nil)
	if result.OutputCoverage != client.OutputTruncated || result.Output != resultOutputTruncated {
		t.Fatalf("terminal result = %+v", result)
	}
}

func TestJobOutputRejectsWholeResultAfterOverlongLine(t *testing.T) {
	var output jobOutput
	output.appendLine("before")
	output.appendLine(executor.LineTruncatedMarker + " (2097152 bytes)")
	output.appendLine("after")
	result := output.terminalResult("j", 0, executor.Capture{Truncated: true}, nil, nil)
	if result.OutputCoverage != client.OutputTruncated || result.Output != resultOutputTruncated {
		t.Fatalf("overlong line = %+v", result)
	}
	literal := output.terminalResult("j", 0, executor.Capture{}, nil, nil)
	if literal.OutputCoverage != client.OutputComplete || !strings.Contains(literal.Output, "after") {
		t.Fatalf("literal marker changed coverage: %+v", literal)
	}
}

func TestTerminalCoverageUsesCapturedOutputBeforeDiagnostics(t *testing.T) {
	for _, tc := range []struct {
		name, text  string
		exit        int
		capture     executor.Capture
		err, ctxErr error
		want        client.OutputCoverage
	}{
		{name: "empty", want: client.OutputMissing},
		{name: "exit only", text: " \t", exit: 2, want: client.OutputMissing},
		{name: "nonzero", text: "data", exit: 2, want: client.OutputComplete},
		{name: "start error", exit: -1, err: errors.New("start failed"), want: client.OutputMissing},
		{name: "pipe failure", text: "data", capture: executor.Capture{Failed: true}, want: client.OutputMissing},
		{name: "cancelled", exit: -1, ctxErr: context.Canceled, want: client.OutputMissing},
		{name: "timeout", text: "data", ctxErr: context.DeadlineExceeded, want: client.OutputTruncated},
		{name: "invalid UTF-8", text: "data\xff", want: client.OutputTruncated},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var output jobOutput
			output.appendLine(tc.text)
			result := output.terminalResult("j", tc.exit, tc.capture, tc.err, tc.ctxErr)
			if result.OutputCoverage != tc.want {
				t.Fatalf("result=%+v want coverage=%s", result, tc.want)
			}
		})
	}
	if result := localFailure("j", "diagnostic"); result.OutputCoverage != client.OutputMissing {
		t.Fatalf("local failure=%+v", result)
	}
}
