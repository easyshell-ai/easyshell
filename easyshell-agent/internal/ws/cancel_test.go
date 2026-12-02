package ws

import (
	"context"
	"testing"
	"time"
)

func TestCancelMessageCancelsRegisteredJob(t *testing.T) {
	client := NewClient("http://example.test", "agent-1", nil, nil, nil)
	ctx, cancel := context.WithCancel(context.Background())
	client.jobCancels["job-1"] = cancel

	client.handleMessage(context.Background(), []byte(`{"type":"cancel","jobId":"job-1"}`))

	select {
	case <-ctx.Done():
	case <-time.After(time.Second):
		t.Fatal("cancel message did not cancel the registered job")
	}
}

func TestCancelMessageForUnknownJobIsIgnored(t *testing.T) {
	client := NewClient("http://example.test", "agent-1", nil, nil, nil)
	client.handleMessage(context.Background(), []byte(`{"type":"cancel","jobId":"missing"}`))
}
