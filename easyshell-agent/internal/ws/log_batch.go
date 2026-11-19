package ws

import (
	"strings"
	"sync"
	"time"
)

const (
	logBatchInterval = 100 * time.Millisecond
	logBatchBytes    = 32 * 1024
	logFallbackGap   = 200 * time.Millisecond
)

// logBatcher coalesces job output lines before they cross the websocket. The
// server appends the whole field, so a batch keeps ordering without changing
// the protocol.
type logBatcher struct {
	addCh    chan string
	done     chan struct{}
	once     sync.Once
	send     func(string) error
	fallback func(string)
}

func newLogBatcher(send func(string) error, fallback func(string)) *logBatcher {
	b := &logBatcher{
		addCh:    make(chan string, 65536),
		done:     make(chan struct{}),
		send:     send,
		fallback: fallback,
	}
	go b.run()
	return b
}

func (b *logBatcher) add(line string) {
	select {
	case b.addCh <- line:
	default:
		// The terminal result still carries the capped output; blocking the
		// script to deliver a log line is worse than dropping it here.
	}
}

func (b *logBatcher) close() {
	b.once.Do(func() {
		close(b.addCh)
		<-b.done
	})
}

func (b *logBatcher) run() {
	ticker := time.NewTicker(logBatchInterval)
	defer ticker.Stop()
	var lines []string
	size := 0
	lastFallback := time.Time{}
	flush := func() {
		if len(lines) == 0 {
			return
		}
		text := strings.Join(lines, "\n")
		lines = nil
		size = 0
		if err := b.send(text); err == nil || b.fallback == nil {
			return
		}
		if time.Since(lastFallback) < logFallbackGap {
			return
		}
		lastFallback = time.Now()
		b.fallback(text)
	}
	defer flush()
	for {
		select {
		case line, ok := <-b.addCh:
			if !ok {
				flush()
				close(b.done)
				return
			}
			lines = append(lines, line)
			size += len(line) + 1
			if size >= logBatchBytes {
				flush()
			}
		case <-ticker.C:
			flush()
		}
	}
}
