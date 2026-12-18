package ws

import (
	"context"
	"net/http"
	"net/http/httptest"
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
	go func() {
		_, err := c.connectAndListen(ctx)
		done <- err
	}()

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

func TestCancelledUpgradeIsNotAStableConnection(t *testing.T) {
	started := make(chan struct{})
	release := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		close(started)
		<-release
	}))
	defer server.Close()
	defer close(release)
	c := NewClient(server.URL, "fixture", client.NewHTTPClient(server.URL, ""), executor.New(), nil)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	result := make(chan time.Duration, 1)
	go func() {
		d, _ := c.connectAndListen(ctx)
		result <- d
	}()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("upgrade did not start")
	}
	cancel()
	select {
	case d := <-result:
		if d != 0 {
			t.Fatalf("failed handshake counted as uptime: %v", d)
		}
	case <-time.After(time.Second):
		t.Fatal("cancellation did not interrupt stalled upgrade")
	}
}
