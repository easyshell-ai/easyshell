//go:build !unix

package executor

import "os/exec"

// Windows builds are not shipped by this agent; keep cross-compilation working.
func configureProcess(cmd *exec.Cmd) {}
