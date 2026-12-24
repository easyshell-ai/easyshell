package fileserver

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strings"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/config"
)

var (
	ErrPathTraversal    = errors.New("path traversal detected")
	ErrAccessDenied     = errors.New("access denied by security rules")
	ErrSymlinkTraversal = errors.New("symlink traversal detected")
	ErrReadOnly         = errors.New("file system is read-only")
	ErrFileTooLarge     = errors.New("file exceeds maximum size")
	ErrUnsafePath       = errors.New("unsafe path")
)

var DefaultBlacklist = []string{
	`^/etc/shadow$`,
	`^/etc/gshadow$`,
	`^/etc/sudoers$`,
	`^/etc/sudoers\.d/`,
	`^/etc/ssh/ssh_host_`,
	`/\.ssh/id_`,
	`/\.ssh/authorized_keys$`,
	`/\.gnupg/`,
	`/\.aws/credentials$`,
	`/\.aws/config$`,
	`/\.kube/config$`,
	`/\.docker/config\.json$`,
	`/\.[a-z]*_history$`,
	`/\.env$`,
	`/\.env\.`,
	`/secrets?\.(ya?ml|json|toml|properties|conf)$`,
	`/credentials?\.(ya?ml|json|toml|properties|conf)$`,
	`/\.git/config$`,
	`/\.gitconfig$`,
	`/\.netrc$`,
	`/\.pgpass$`,
	`/private[_-]?key`,
	`\.pem$`,
	`\.key$`,
	// EasyShell's own private configuration, state and identity material.
	// These paths must stay unreadable through the file manager even when the
	// file root is "/": they contain the agent config, JWTs and bound keys.
	`^/opt/easyshell/configs(/|$)`,
	`^/opt/easyshell/state(/|$)`,
	`^/opt/easyshell/identity(/|$)`,
	`^/opt/easyshell/backups(/|$)`,
	// Takeover keeps the replaced installation under /opt until a later explicit
	// cleanup; its config carries the old registration secret and bound keys.
	`^/opt/easyshell\.pre-takeover-`,
	`^/opt/easyshell\.uninstalled-`,
	`^/opt/easyshell\.backups-`,
	`^/opt/easyshell/state/agent-token$`,
	`^/opt/easyshell/state/bootstrap-token$`,
	`^/opt/easyshell/state/enrollment-token$`,
	`^/opt/easyshell/.*(token|enrollment)`,
	// Pseudo filesystems: /proc/self/environ leaks the agent's environment (including
	// secrets) and device nodes can hang the reader.
	`^/proc/`,
	`^/sys/`,
	`^/dev/`,
}

// systemRoots are directories that must never be the file root without an explicit opt-in.
var systemRoots = map[string]bool{
	"/": true, "/etc": true, "/root": true, "/home": true,
	"/var": true, "/usr": true, "/opt": true, "/boot": true,
}

type SecurityConfig struct {
	Enabled         bool
	RootPath        string
	rootInfo        os.FileInfo
	SystemRoot      bool
	ReadOnly        bool
	MaxFileSize     int64
	MaxListEntries  int
	BlacklistRegexp []*regexp.Regexp
	WhitelistPaths  []string
}

func NewSecurityConfig(cfg *config.FileConfig) (*SecurityConfig, error) {
	root := cfg.Root
	if root == "" {
		root = config.DefaultFileRoot
	}
	root = filepath.Clean(root)
	if systemRoots[root] && !cfg.AllowSystemRoot {
		return nil, fmt.Errorf("%w: refusing to use %s as the file root without agent.file.allow-system-root: true", ErrUnsafePath, root)
	}

	sc := &SecurityConfig{
		Enabled:        cfg.Enabled,
		RootPath:       root,
		SystemRoot:     systemRoots[root],
		ReadOnly:       cfg.ReadOnly,
		MaxFileSize:    int64(cfg.MaxSizeMB) * 1024 * 1024,
		MaxListEntries: cfg.MaxListEntries,
		WhitelistPaths: cfg.Whitelist,
	}
	if sc.Enabled {
		info, err := os.Lstat(root)
		if err != nil {
			return nil, err
		}
		if !info.IsDir() {
			return nil, ErrUnsafePath
		}
		resolved, err := filepath.EvalSymlinks(root)
		if err != nil || resolved != root {
			return nil, ErrSymlinkTraversal
		}
		sc.rootInfo = info
	}

	for _, pattern := range DefaultBlacklist {
		if re, err := regexp.Compile(pattern); err == nil {
			sc.BlacklistRegexp = append(sc.BlacklistRegexp, re)
		}
	}
	for _, pattern := range cfg.Blacklist {
		if re, err := regexp.Compile(pattern); err == nil {
			sc.BlacklistRegexp = append(sc.BlacklistRegexp, re)
		}
	}

	return sc, nil
}

// isBlacklisted runs the blacklist against a path.
func (sc *SecurityConfig) isBlacklisted(path string) bool {
	for _, re := range sc.BlacklistRegexp {
		if re.MatchString(path) {
			return true
		}
	}
	return false
}

func (sc *SecurityConfig) withinRoot(path string) bool {
	root := sc.RootPath
	if root == "/" {
		return filepath.IsAbs(path)
	}
	return path == root || strings.HasPrefix(path, root+string(os.PathSeparator))
}

// resolveExisting walks up to the closest existing ancestor and returns its fully
// resolved (symlink-free) path plus the remaining components. Used for write targets
// that do not exist yet, where EvalSymlinks would otherwise fail and skip the checks.
func resolveExisting(path string) (string, []string, error) {
	remaining := []string{}
	current := path
	for {
		resolved, err := filepath.EvalSymlinks(current)
		if err == nil {
			return filepath.Clean(resolved), remaining, nil
		}
		if !os.IsNotExist(err) {
			return "", nil, err
		}
		parent := filepath.Dir(current)
		if parent == current {
			return "", nil, fmt.Errorf("no existing ancestor for %s", path)
		}
		remaining = append([]string{filepath.Base(current)}, remaining...)
		current = parent
	}
}

// Apply the same policy to the literal request and to any resolved destination.
func (sc *SecurityConfig) checkResolved(resolved string) error {
	if !sc.withinRoot(resolved) {
		return ErrSymlinkTraversal
	}
	if sc.isBlacklisted(resolved) {
		return ErrAccessDenied
	}
	if len(sc.WhitelistPaths) > 0 {
		allowed := false
		for _, w := range sc.WhitelistPaths {
			wClean := filepath.Clean(w)
			if resolved == wClean || strings.HasPrefix(resolved, wClean+string(os.PathSeparator)) {
				allowed = true
				break
			}
		}
		if !allowed {
			return ErrAccessDenied
		}
	}
	return nil
}

// A leading slash denotes the file manager's root, not the host's root.
func (sc *SecurityConfig) requestPath(requestedPath string) (string, error) {
	if requestedPath == "" || strings.ContainsRune(requestedPath, 0) {
		return "", ErrPathTraversal
	}
	local := filepath.Clean(strings.TrimLeft(requestedPath, string(filepath.Separator)))
	if !filepath.IsLocal(local) {
		return "", ErrPathTraversal
	}
	path := filepath.Join(sc.RootPath, local)
	if err := sc.checkResolved(path); err != nil {
		return "", err
	}
	return path, nil
}

func (sc *SecurityConfig) ValidatePath(requestedPath string) (string, error) {
	absPath, err := sc.requestPath(requestedPath)
	if err != nil {
		return "", err
	}

	if err := sc.rejectSymlinkComponents(absPath); err != nil {
		return "", err
	}
	return absPath, nil
}

// A missing suffix is valid during validation. Actual operations always pin
// their own directory handles, including when that suffix now exists.
func (sc *SecurityConfig) rejectSymlinkComponents(absPath string) error {
	if absPath == sc.RootPath {
		return nil
	}
	dir, _, err := sc.openParent(absPath)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	return dir.Close()
}

// ValidateWrite checks an existing entry for deletion or rename.
func (sc *SecurityConfig) ValidateWrite(requestedPath string) (string, error) {
	if sc.ReadOnly {
		return "", ErrReadOnly
	}
	return sc.ValidatePath(requestedPath)
}

// ValidateWriteTarget validates the destination of an upload/rename, including the case
// where the final component does not exist yet.
func (sc *SecurityConfig) ValidateWriteTarget(requestedPath string) (string, error) {
	if sc.ReadOnly {
		return "", ErrReadOnly
	}
	absPath, err := sc.requestPath(requestedPath)
	if err != nil {
		return "", err
	}

	resolved, remaining, err := resolveExisting(absPath)
	if err != nil {
		return "", err
	}
	// A protected system directory can itself be an alias. Resolving the
	// destination must not make the protected entry replaceable.
	if absPath != resolved && isProtectedPath(absPath, sc.RootPath) {
		return "", ErrAccessDenied
	}
	if err := sc.checkResolved(resolved); err != nil {
		return "", err
	}
	// Any not-yet-existing component must also pass the blacklist once joined.
	if len(remaining) > 0 {
		candidate := filepath.Join(append([]string{resolved}, remaining...)...)
		if err := sc.checkResolved(candidate); err != nil {
			return "", err
		}
		if err := sc.rejectSymlinkComponents(candidate); err != nil {
			return "", err
		}
		return candidate, nil
	}
	return resolved, nil
}

func (sc *SecurityConfig) ValidateFileSize(size int64) error {
	if size > sc.MaxFileSize {
		return fmt.Errorf("%w: %d > %d", ErrFileTooLarge, size, sc.MaxFileSize)
	}
	return nil
}
