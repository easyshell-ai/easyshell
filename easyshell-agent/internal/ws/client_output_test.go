package ws

import (
	"strings"
	"testing"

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
}

func TestJobOutputRejectsWholeResultAfterOverlongLine(t *testing.T) {
	var output jobOutput
	output.appendLine("before")
	output.appendLine(executor.LineTruncatedMarker + " (2097152 bytes)")
	output.appendLine("after")
	got, truncated := output.result()
	if !truncated {
		t.Fatal("overlong line must reject the whole result")
	}
	if got != "" {
		t.Fatalf("rejected result exposed partial output: %q", got)
	}
}
