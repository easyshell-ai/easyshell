//go:build unix

package executor

import (
	"os/exec"
	"syscall"
	"time"
)

// configureProcess puts the script in its own process group so timeout/cancel
// reaps background children too, and bounds pipe shutdown after the command exits.
func configureProcess(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		if cmd.Process == nil {
			return nil
		}
		return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
	}
	cmd.WaitDelay = 5 * time.Second
}
