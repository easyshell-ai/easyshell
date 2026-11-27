package ws

import (
	"context"
	"encoding/json"
	"testing"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/hostaction"
)

func TestHostActionFrameProducesResultMessage(t *testing.T) {
	c := &Client{
		hostActions: hostaction.New(0),
		writeCh:     make(chan outbound, 1),
	}
	c.handleHostAction(context.Background(), []byte(`{"type":"host_action","actionId":"not-a-uuid","action":"REBOOT_HOST","delaySeconds":1}`))

	select {
	case out := <-c.writeCh:
		var result HostActionResultMessage
		if err := json.Unmarshal(out.data, &result); err != nil {
			t.Fatal(err)
		}
		if result.Type != "host_action_result" || result.ActionID != "not-a-uuid" || result.Status != hostaction.StatusFailed {
			t.Fatalf("unexpected result: %+v", result)
		}
	case <-time.After(time.Second):
		t.Fatal("no host_action_result frame")
	}
}
