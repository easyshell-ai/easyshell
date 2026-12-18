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

func TestReconnectWaitBoundsRecoveryAndRetainsLongOutageBackoff(t *testing.T) {
	for i := 0; i < 100; i++ {
		for _, delay := range []time.Duration{minReconnectDelay, 16 * time.Second, maxReconnectDelay} {
			got := reconnectWait(delay, 2*time.Minute)
			if got < min(delay, pingInterval)/2 || got > min(max(delay, 6*time.Second), pingInterval) {
				t.Fatalf("short outage retry %s outside bounds for %s", got, delay)
			}
		}
		got := reconnectWait(maxReconnectDelay, 3*time.Minute)
		if got < 48*time.Second || got > 72*time.Second {
			t.Fatalf("sustained outage retry %s outside original jitter range", got)
		}
	}
}
