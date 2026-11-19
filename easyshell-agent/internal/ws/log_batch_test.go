package ws

import (
	"fmt"
	"strings"
	"testing"
)

func TestLogBatcherCoalescesAndPreservesOrder(t *testing.T) {
	var batches []string
	batcher := newLogBatcher(func(batch string) error {
		batches = append(batches, batch)
		return nil
	}, nil)
	for i := 0; i < 10000; i++ {
		batcher.add(fmt.Sprintf("line-%05d", i))
	}
	batcher.close()

	if len(batches) == 0 || len(batches) > 20 {
		t.Fatalf("expected 1..20 batches, got %d", len(batches))
	}
	lines := strings.Split(strings.Join(batches, "\n"), "\n")
	if len(lines) != 10000 {
		t.Fatalf("expected 10000 lines, got %d", len(lines))
	}
	for i, line := range lines {
		if want := fmt.Sprintf("line-%05d", i); line != want {
			t.Fatalf("line %d = %q, want %q", i, line, want)
		}
	}
}

func TestLogBatcherRateLimitsHTTPFallback(t *testing.T) {
	var fallbacks int
	batcher := newLogBatcher(func(string) error {
		return fmt.Errorf("socket unavailable")
	}, func(string) {
		fallbacks++
	})
	for i := 0; i < 10000; i++ {
		batcher.add(strings.Repeat("x", 10))
	}
	batcher.close()
	if fallbacks == 0 || fallbacks > 20 {
		t.Fatalf("expected a bounded number of fallbacks, got %d", fallbacks)
	}
}
