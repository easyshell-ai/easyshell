//go:build !unix

package executor

import "os/exec"

// Windows builds are not shipped by this agent; keep cross-compilation working.
func configureProcess(cmd *exec.Cmd) {}

func killProcessGroup(cmd *exec.Cmd) error {
	if cmd.Process == nil {
		return nil
	}
	return cmd.Process.Kill()
}
