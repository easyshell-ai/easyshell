package ws

import (
	"testing"
	"time"
)

func TestNextReconnectDelayResetsAfterStableConnection(t *testing.T) {
	if got := nextReconnectDelay(32*time.Second, 2*time.Minute); got != minReconnectDelay {
		t.Fatalf("stable connection should reset backoff to %s, got %s", minReconnectDelay, got)
	}
}

func TestNextReconnectDelayKeepsExponentialGrowthWhileUnstable(t *testing.T) {
	if got := nextReconnectDelay(8*time.Second, 20*time.Second); got != 16*time.Second {
		t.Fatalf("unstable connection should double to 16s, got %s", got)
	}
	if got := nextReconnectDelay(maxReconnectDelay, 10*time.Second); got != maxReconnectDelay {
		t.Fatalf("backoff must cap at %s, got %s", maxReconnectDelay, got)
	}
}

func TestJitterDelayStaysWithinTwentyPercent(t *testing.T) {
	base := 30 * time.Second
	for i := 0; i < 100; i++ {
		got := jitterDelay(base)
		if got < base*4/5 || got > base*6/5 {
			t.Fatalf("jitter %s outside ±20%% of %s", got, base)
		}
	}
}
