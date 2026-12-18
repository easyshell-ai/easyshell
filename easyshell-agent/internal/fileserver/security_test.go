package fileserver

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/config"
)

func TestFileFailureUsesOnlyTypedCauses(t *testing.T) {
	for _, test := range []struct {
		cause error
		code  string
	}{
		{fs.ErrNotExist, "FILE_NOT_FOUND"},
		{fs.ErrPermission, "ACCESS_DENIED"},
		{ErrAccessDenied, "ACCESS_DENIED"},
		{ErrReadOnly, "ACCESS_DENIED"},
		{ErrSymlinkTraversal, "FILE_UNSAFE_PATH"},
		{ErrPathTraversal, "FILE_UNSAFE_PATH"},
		{ErrUnsafePath, "FILE_UNSAFE_PATH"},
		{ErrFileTooLarge, "FILE_OPERATION_FAILED"},
		{errors.New("access denied: no such file"), "FILE_OPERATION_FAILED"},
	} {
		cause := &fs.PathError{Op: "open", Path: "/private/sandbox", Err: test.cause}
		result := fileFailure("r", fmt.Errorf("access denied: %w", cause))
		if result.ErrorCode != test.code || result.Success || result.Error == "" || strings.Contains(result.Error, "/") {
			t.Errorf("cause %v: got %+v, expected %s", test.cause, result, test.code)
		}
	}
}

func TestFileFailureWireContract(t *testing.T) {
	root := t.TempDir()
	config := newConfig(t, root, false)
	config.ReadOnly = true
	h := NewHandler(config)
	for _, test := range []struct{ operation, path, code string }{
		{"file_list", "access denied", "FILE_NOT_FOUND"},
		{"file_download", "missing", "FILE_NOT_FOUND"},
		{"file_download", ".env", "ACCESS_DENIED"},
		{"file_list", "../private", "FILE_UNSAFE_PATH"},
		{"file_mkdir", "new", "ACCESS_DENIED"},
		{"file_delete", "old", "ACCESS_DENIED"},
		{"file_upload_start", "out", "ACCESS_DENIED"},
		{"file_unknown", "private", "FILE_OPERATION_FAILED"},
	} {
		collector := &resultCollector{}
		h.HandleMessage(mustJSON(t, map[string]interface{}{
			"type": test.operation, "requestId": "r", "path": test.path,
		}), collector.send)
		data, err := json.Marshal(collector.last(t))
		if err != nil {
			t.Fatal(err)
		}
		var wire map[string]interface{}
		if err := json.Unmarshal(data, &wire); err != nil {
			t.Fatal(err)
		}
		legacy, _ := wire["error"].(string)
		if wire["type"] != "file_result" || wire["requestId"] != "r" || wire["success"] != false ||
			wire["errorCode"] != test.code || legacy == "" || strings.Contains(string(data), root) {
			t.Errorf("%s: got %s, expected %s", test.operation, data, test.code)
		}
	}
}

func newConfig(t *testing.T, root string, allowSystemRoot bool) *SecurityConfig {
	t.Helper()
	cfg := &config.FileConfig{
		Enabled:         true,
		Root:            root,
		ReadOnly:        false,
		AllowSystemRoot: allowSystemRoot,
		MaxSizeMB:       10,
		MaxListEntries:  100,
	}
	sc, err := NewSecurityConfig(cfg)
	if err != nil {
		t.Fatalf("NewSecurityConfig: %v", err)
	}
	return sc
}

func TestNewSecurityConfig_RefusesSystemRootWithoutOptIn(t *testing.T) {
	_, err := NewSecurityConfig(&config.FileConfig{Root: "/", MaxSizeMB: 10})
	if err == nil {
		t.Fatal("expected the agent to refuse root=/ without an explicit opt-in")
	}

	if _, err := NewSecurityConfig(&config.FileConfig{Root: "/", AllowSystemRoot: true, MaxSizeMB: 10}); err != nil {
		t.Fatalf("explicit opt-in should be accepted: %v", err)
	}
}

func TestValidatePath_TraversalStaysInsideRoot(t *testing.T) {
	root := t.TempDir()
	sc := newConfig(t, root, false)

	// With a restricted root every request is re-rooted, so "../../.." cannot leave it.
	for _, path := range []string{
		"/../../etc/passwd",
		"/../../../etc/shadow",
		"/tmp/../../etc/passwd",
	} {
		resolved, err := sc.ValidatePath(path)
		if err != nil {
			continue // rejected outright, also fine
		}
		if !strings.HasPrefix(resolved, root) {
			t.Errorf("path %q escaped the root: %s", path, resolved)
		}
	}
}

func TestValidatePath_SystemRootStillBlocksSensitivePaths(t *testing.T) {
	if os.Geteuid() != 0 {
		t.Skip("needs root to read /etc/shadow")
	}
	sc := newConfig(t, "/", true)

	for _, path := range []string{
		"/etc/shadow",
		"/etc/ssh/ssh_host_rsa_key",
		"/root/.ssh/id_rsa",
		"/proc/self/environ",
		"/sys/kernel",
		"/dev/mem",
	} {
		if _, err := sc.ValidatePath(path); err == nil {
			t.Errorf("expected %q to be blocked even with root=/", path)
		}
	}
}

func TestValidatePath_SystemRootAllowsOrdinaryPaths(t *testing.T) {
	sc := newConfig(t, "/", true)
	resolved, err := sc.ValidatePath("/etc/hostname")
	if err != nil {
		t.Fatalf("expected an ordinary path to be allowed: %v", err)
	}
	if resolved != "/etc/hostname" {
		t.Fatalf("unexpected resolved path: %s", resolved)
	}
}

func TestValidatePath_DefaultBlacklistProtectsEasyShellPrivateState(t *testing.T) {
	sc := newConfig(t, "/", true)
	for _, path := range []string{
		"/opt/easyshell/configs",
		"/opt/easyshell/configs/agent.yaml",
		"/opt/easyshell/state",
		"/opt/easyshell/state/agent-token",
		"/opt/easyshell/state/bootstrap-token",
		"/opt/easyshell/state/enrollment-token",
		"/opt/easyshell/identity",
		"/opt/easyshell/identity/identity.json",
		"/opt/easyshell/identity/ownership.json",
		"/opt/easyshell/backups/20261127T000000Z/agent.yaml",
		"/opt/easyshell.pre-takeover-44444444-4444-4444-4444-444444444444/configs/agent.yaml",
		"/opt/easyshell.uninstalled-44444444-4444-4444-4444-444444444444/configs/agent.yaml",
	} {
		if _, err := sc.ValidatePath(path); err == nil {
			t.Errorf("expected %q to be blocked even with root=/", path)
		}
	}

	// An unrelated /opt path must remain readable in the system-root mode.
	if _, err := sc.ValidatePath("/opt/other/readme.txt"); err != nil {
		t.Fatalf("ordinary /opt path blocked: %v", err)
	}
}

func TestValidatePath_SymlinkEscape(t *testing.T) {
	root := t.TempDir()
	sc := newConfig(t, root, false)

	outside := t.TempDir()
	secret := filepath.Join(outside, "secret.txt")
	if err := os.WriteFile(secret, []byte("top secret"), 0o600); err != nil {
		t.Fatal(err)
	}

	link := filepath.Join(root, "escape")
	if err := os.Symlink(outside, link); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}

	// Direct path through the symlinked directory must be rejected.
	if _, err := sc.ValidatePath("/escape/secret.txt"); err == nil {
		t.Error("expected symlinked directory access to be rejected")
	}

	// The literal symlink itself must be rejected as well.
	if _, err := sc.ValidatePath("/escape"); err == nil {
		t.Error("expected the symlink itself to be rejected")
	}
}

func TestValidatePath_BlacklistAppliesToResolvedPath(t *testing.T) {
	root := t.TempDir()
	sc := newConfig(t, root, false)

	// A symlink pointing straight at /etc/shadow: the literal path is inside the root and
	// not blacklisted, only the resolved path is.
	link := filepath.Join(root, "shadow-link")
	if err := os.Symlink("/etc/shadow", link); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}

	_, err := sc.ValidatePath("/shadow-link")
	if err == nil {
		t.Fatal("expected /etc/shadow to be blocked through a symlink")
	}
	if !errors.Is(err, ErrAccessDenied) && !errors.Is(err, ErrSymlinkTraversal) {
		t.Fatalf("unexpected error: %v", err)
	}
}

func TestValidatePath_PseudoFilesystems(t *testing.T) {
	// Only reachable when the agent is explicitly configured with a system root.
	sc := newConfig(t, "/", true)

	for _, path := range []string{"/proc/self/environ", "/sys/kernel", "/dev/mem"} {
		if _, err := sc.ValidatePath(path); err == nil {
			t.Errorf("expected %q to be blocked", path)
		}
	}
}

func TestValidatePath_InsideRoot(t *testing.T) {
	root := t.TempDir()
	sc := newConfig(t, root, false)

	if err := os.WriteFile(filepath.Join(root, "hello.txt"), []byte("hi"), 0o600); err != nil {
		t.Fatal(err)
	}
	resolved, err := sc.ValidatePath("/hello.txt")
	if err != nil {
		t.Fatalf("expected a normal file to be allowed: %v", err)
	}
	if resolved != filepath.Join(root, "hello.txt") {
		t.Fatalf("unexpected resolved path: %s", resolved)
	}
}

func TestValidateWriteTarget_SymlinkedParent(t *testing.T) {
	root := t.TempDir()
	sc := newConfig(t, root, false)

	outside := t.TempDir()
	link := filepath.Join(root, "out")
	if err := os.Symlink(outside, link); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}

	// Uploading a brand new file through a symlinked directory must be refused even though
	// the destination itself does not exist yet.
	if _, err := sc.ValidateWriteTarget("/out/newfile.txt"); err == nil {
		t.Fatal("expected an upload through a symlinked parent to be rejected")
	}
}

func TestValidateWriteTarget_NonExistentInsideRoot(t *testing.T) {
	root := t.TempDir()
	sc := newConfig(t, root, false)

	resolved, err := sc.ValidateWriteTarget("/sub/dir/file.txt")
	if err != nil {
		t.Fatalf("expected a new path inside the root to be allowed: %v", err)
	}
	if !strings.HasPrefix(resolved, root) {
		t.Fatalf("resolved path escaped the root: %s", resolved)
	}
}

func TestValidateWrite_ReadOnly(t *testing.T) {
	root := t.TempDir()
	cfg := &config.FileConfig{Enabled: true, Root: root, ReadOnly: true, MaxSizeMB: 10}
	sc, err := NewSecurityConfig(cfg)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := sc.ValidateWrite("/anything"); err == nil {
		t.Fatal("expected writes to be rejected in read-only mode")
	}
}

func TestValidateFileSize(t *testing.T) {
	root := t.TempDir()
	sc := newConfig(t, root, false)

	if err := sc.ValidateFileSize(1024); err != nil {
		t.Fatalf("small file should be allowed: %v", err)
	}
	if err := sc.ValidateFileSize(int64(sc.MaxFileSize) + 1); err == nil {
		t.Fatal("expected oversized upload to be rejected")
	}
}

func TestIsProtectedPath(t *testing.T) {
	protected := []string{"/", "/etc", "/etc/nginx", "/usr/local/bin", "/var/lib", "/var/lib/easyshell"}
	for _, path := range protected {
		if !isProtectedPath(path, "/opt/easyshell-data") {
			t.Errorf("expected %q to be protected", path)
		}
	}

	unprotected := []string{"/etc2", "/etcy/nginx", "/opt/easyshell-data/file.txt"}
	for _, path := range unprotected {
		if isProtectedPath(path, "/opt/easyshell-data") {
			t.Errorf("expected %q not to be protected", path)
		}
	}

	// With a system root the protected directories themselves are off limits, but their
	// contents stay manageable (the file manager keeps working across the filesystem).
	if !isProtectedPath("/etc", "/") {
		t.Error("expected /etc itself to be protected when the root is /")
	}
	if isProtectedPath("/etc/nginx/nginx.conf", "/") {
		t.Error("expected paths inside /etc to stay manageable when the root is /")
	}
}
