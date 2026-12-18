package executor

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/exec"
	"sync"
	"time"
)

// maxLineBytes is the largest single output line the agent forwards. Anything
// longer is discarded as a whole while the pipe keeps draining, so one huge
// line can never stop the reader and stall the script on a full pipe.
const maxLineBytes = 1024 * 1024

// pipeDrainGrace bounds how long readers wait for a grandchild that inherited
// an output pipe after the script itself exited.
const pipeDrainGrace = 5 * time.Second

// LineTruncatedMarker is for display only. Capture state travels separately.
const LineTruncatedMarker = "[AGENT] output line exceeded 1 MiB; line discarded"

type LogCallback func(line string)

// Capture describes the output pipes independently of the process exit code.
type Capture struct {
	Truncated bool
	Failed    bool
}

type Executor struct {
	mu      sync.Mutex
	running map[*exec.Cmd]struct{}
}

func New() *Executor {
	return &Executor{running: make(map[*exec.Cmd]struct{})}
}

func (e *Executor) track(cmd *exec.Cmd) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.running == nil {
		e.running = make(map[*exec.Cmd]struct{})
	}
	e.running[cmd] = struct{}{}
}

func (e *Executor) untrack(cmd *exec.Cmd) {
	e.mu.Lock()
	defer e.mu.Unlock()
	delete(e.running, cmd)
}

// KillAll terminates every script's process group. Shutdown calls it only
// after cancellation has had its grace period; normal job cancellation already
// kills the group through configureProcess. It returns how many groups were
// signalled.
func (e *Executor) KillAll() int {
	e.mu.Lock()
	defer e.mu.Unlock()
	killed := 0
	for cmd := range e.running {
		if killProcessGroup(cmd) == nil {
			killed++
		}
	}
	return killed
}

// streamLines forwards newline-delimited output without Scanner's 1 MiB token
// limit. A line longer than maxLineBytes becomes one stable marker line; the
// remainder of that line is read and dropped so the writer never blocks.
func streamLines(r io.Reader, onLog LogCallback) Capture {
	var capture Capture
	reader := bufio.NewReaderSize(r, 64*1024)
	line := make([]byte, 0, 4096)
	overflow := false
	lineBytes := 0
	emit := func() {
		if overflow {
			capture.Truncated = true
			if onLog != nil {
				onLog(fmt.Sprintf("%s (%d bytes)", LineTruncatedMarker, lineBytes))
			}
		} else if onLog != nil {
			onLog(string(line))
		}
		line = line[:0]
		overflow = false
		lineBytes = 0
	}
	for {
		chunk, err := reader.ReadSlice('\n')
		complete := err == nil
		if complete {
			chunk = chunk[:len(chunk)-1]
		}
		lineBytes += len(chunk)
		if !overflow {
			if len(line)+len(chunk) > maxLineBytes {
				// Drop the whole line, not a prefix: a prefix could end inside
				// a private-key block after the server-side fragment limit.
				overflow = true
				line = line[:0]
			} else {
				line = append(line, chunk...)
			}
		}
		if complete {
			// Match bufio.ScanLines: a CR immediately before LF is not data.
			if len(line) > 0 && line[len(line)-1] == '\r' {
				line = line[:len(line)-1]
			}
			emit()
			continue
		}
		if errors.Is(err, bufio.ErrBufferFull) {
			continue
		}
		// Only EOF proves an unterminated line is complete. A forced close
		// during pipe drain must not expose a fragment as a complete line.
		if !errors.Is(err, io.EOF) {
			capture.Failed = true
			return capture
		}
		if len(line) > 0 || overflow {
			if len(line) > 0 && line[len(line)-1] == '\r' {
				line = line[:len(line)-1]
			}
			emit()
		}
		return capture
	}
}

func (e *Executor) ExecuteWithCallback(ctx context.Context, script string, onLog LogCallback) (int, Capture, error) {
	slog.Info("executing script with callback", "length", len(script))

	cmd := exec.CommandContext(ctx, "/bin/sh", "-c", script)
	configureProcess(cmd)

	// Explicit pipes instead of StdoutPipe: cmd.Wait closes the pipes it
	// creates, which can discard buffered output still being read. With plain
	// files Wait only reaps the process, so readers always drain to EOF.
	stdoutR, stdoutW, err := os.Pipe()
	if err != nil {
		return -1, Capture{Failed: true}, err
	}
	stderrR, stderrW, err := os.Pipe()
	if err != nil {
		_ = stdoutR.Close()
		_ = stdoutW.Close()
		return -1, Capture{Failed: true}, err
	}
	cmd.Stdout = stdoutW
	cmd.Stderr = stderrW
	if err := cmd.Start(); err != nil {
		_ = stdoutR.Close()
		_ = stdoutW.Close()
		_ = stderrR.Close()
		_ = stderrW.Close()
		return -1, Capture{Failed: true}, err
	}
	e.track(cmd)
	defer e.untrack(cmd)
	// The child owns the write ends now. Keeping ours open would hide EOF.
	_ = stdoutW.Close()
	_ = stderrW.Close()
	defer func() {
		_ = stdoutR.Close()
		_ = stderrR.Close()
	}()

	streams := make(chan Capture, 2)
	go func() { streams <- streamLines(stdoutR, onLog) }()
	go func() { streams <- streamLines(stderrR, onLog) }()

	// Wait only reaps the script. Readers finish when every write end closes;
	// a grandchild that inherited one is bounded by pipeDrainGrace, matching
	// the AGT-01 cleanup bound instead of hanging the agent forever.
	err = cmd.Wait()
	capture := Capture{Failed: onLog == nil}
	deadline := time.After(pipeDrainGrace)
	for range 2 {
		var stream Capture
		select {
		case stream = <-streams:
		case <-deadline:
			capture.Failed = true
			_ = stdoutR.Close()
			_ = stderrR.Close()
			stream = <-streams
		}
		capture.Failed = capture.Failed || stream.Failed
		capture.Truncated = capture.Truncated || stream.Truncated
	}
	if err != nil {
		if exitErr, ok := err.(*exec.ExitError); ok {
			return exitErr.ExitCode(), capture, nil
		}
		return -1, capture, err
	}

	return 0, capture, nil
}
