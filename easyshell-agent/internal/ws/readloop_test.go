package ws

import (
	"context"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/executor"
)

func TestConnectAndListenReturnsWhenContextCancelled(t *testing.T) {
	srv := wsTestServer(t, func(conn *websocket.Conn) {
		readUntilError(conn)
	})
	c := NewClient(srv.URL, "agent", client.NewHTTPClient(srv.URL, ""), executor.New(), nil)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	done := make(chan error, 1)
	go func() { done <- c.connectAndListen(ctx) }()

	deadline := time.Now().Add(2 * time.Second)
	for {
		c.mu.Lock()
		connected := c.conn != nil
		c.mu.Unlock()
		if connected {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("websocket did not connect")
		}
		time.Sleep(10 * time.Millisecond)
	}

	cancel()
	select {
	case <-done:
	case <-time.After(time.Second):
		t.Fatal("connectAndListen did not return within 1s of cancellation")
	}
}
