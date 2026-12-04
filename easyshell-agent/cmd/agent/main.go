package main

import (
	"context"
	"flag"
	"fmt"
	"log/slog"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/collector"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/config"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/executor"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/fileserver"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/heartbeat"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/hostaction"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/identity"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/remoteconfig"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/ws"
)

// Release builds may override these using -X main.version/buildCommit/buildTime.
var (
	version     = "2.0.5"
	buildCommit = "unknown"
	buildTime   = "unknown"
)

const protocolVersion = 2

var (
	logLevelVar     = new(slog.LevelVar)
	appliedLogLevel atomic.Value // string
)

func main() {
	startedAt := time.Now()
	configPath := flag.String("config", "configs/agent.yaml", "path to config file")
	showVersion := flag.Bool("version", false, "show version")
	migrationURL := flag.String("stage-migration-url", "", "prepare a replacement local configuration for a confirmed address change")
	migrationSession := flag.String("migration-session", "", "address change session ID")
	migrationStage := flag.String("migration-stage", "", "private directory for staged migration files")
	migrationMode := flag.String("migration-mode", "", "expected authentication mode for this address change")
	migrationHTTP := flag.Bool("migration-allow-http", false, "allow plaintext HTTP for this address change")
	lifecycleOp := flag.String("stage-lifecycle", "", "prepare a confirmed change to an existing installation")
	lifecycleID := flag.String("lifecycle-agent-id", "", "expected installed agent ID")
	lifecycleFrom := flag.String("lifecycle-from-mode", "", "expected installed authentication mode")
	lifecycleGeneration := flag.Int64("lifecycle-generation", 0, "target bound identity generation")
	flag.Parse()

	if *showVersion {
		fmt.Printf("easyshell-agent %s\n", version)
		os.Exit(0)
	}
	if *lifecycleOp != "" {
		if err := stageLifecycle(*configPath, *migrationStage, *lifecycleID, *lifecycleFrom, *migrationMode,
			*lifecycleOp, *lifecycleGeneration, *migrationHTTP); err != nil {
			slog.Error("cannot stage lifecycle operation", "error", err)
			os.Exit(1)
		}
		return
	}
	if *migrationURL != "" {
		if err := stageMigration(*configPath, *migrationStage, *migrationURL, *migrationSession, *migrationMode, *migrationHTTP); err != nil {
			slog.Error("cannot stage address change", "error", err)
			os.Exit(1)
		}
		return
	}

	cfg, err := config.Load(*configPath)
	if err != nil {
		slog.Error("failed to load config", "path", *configPath, "error", err)
		os.Exit(1)
	}

	setupLogger(cfg.Log.Level)
	warnIfWorldReadableConfig(*configPath)

	// The registration phase must be interruptible too: a SIGTERM while bound
	// enrollment is waiting for the server should stop promptly instead of
	// leaving the process until the next network timeout.
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	if warning := cfg.WarnAboutFileRoot(); warning != "" {
		slog.Warn("file server configuration warning", "detail", warning)
	}

	agentID := cfg.Agent.ID
	if agentID == "" {
		hostname, _ := os.Hostname()
		agentID = "ag_" + sanitizeHostname(hostname)
		slog.Info("generated agent ID from hostname", "agent_id", agentID)
	}

	slog.Info("easyshell-agent starting",
		"version", version,
		"agent_id", agentID,
	)
	fileCfg := cfg.Agent.File
	if err := ensureFileRoot(fileCfg.Root, fileCfg.AllowSystemRoot); err != nil {
		slog.Error("refusing to start: unsafe or unavailable file root", "error", err)
		os.Exit(1)
	}
	secCfg, err := fileserver.NewSecurityConfig(&fileCfg)
	if err != nil {
		slog.Error("refusing to start: unsafe file server configuration", "error", err)
		os.Exit(1)
	}

	httpClient := client.NewHTTPClient(cfg.Server.URL, cfg.Server.RegistrationSecret)
	httpClient.SetTokenFile(cfg.Agent.TokenFile)
	httpClient.SetBootstrapTokenFile(cfg.Agent.BootstrapTokenFile)
	if cfg.Agent.AuthMode != "bound" {
		if err := httpClient.LoadPersistedToken(); err != nil {
			// Fail closed on an unsafe file, but keep running so a valid
			// bootstrap token can still register this start.
			slog.Warn("ignoring unusable persisted agent token", "path", cfg.Agent.TokenFile, "error", err)
		}
	}

	sysInfo, err := collector.Collect()
	if err != nil {
		slog.Error("failed to collect system info", "error", err)
		os.Exit(1)
	}

	regReq := &client.RegisterRequest{
		AgentID:           agentID,
		Hostname:          sysInfo.Hostname,
		IP:                sysInfo.IP,
		OS:                sysInfo.OS,
		Arch:              sysInfo.Arch,
		Kernel:            sysInfo.Kernel,
		CPUModel:          sysInfo.CPUModel,
		CPUCores:          sysInfo.CPUCores,
		MemTotal:          sysInfo.MemTotal,
		AgentVersion:      version,
		InstallationProof: cfg.Agent.InstallationProof,
		ReconnectProof:    localReconnectProof(*configPath),
	}

	if cfg.Agent.AuthMode == "bound" {
		err = identity.PrepareDirectory(cfg.Agent.IdentityDir)
		if err == nil {
			err = identity.ValidateDirectorySeparation(cfg.Agent.IdentityDir, cfg.Agent.File.Root)
		}
		if err == nil {
			httpClient, err = client.NewBoundWithIdentityOrigin(cfg.Server.URL, cfg.Agent.IdentityServerURL, cfg.Agent.IdentityDir, agentID, cfg.Agent.Generation, cfg.Agent.AllowInsecureHTTP)
		}
		if err == nil {
			err = httpClient.StartBound(ctx, cfg.Agent.EnrollmentFile, regReq)
		}
	} else {
		err = httpClient.Register(regReq)
	}
	if err != nil {
		slog.Error("failed to register agent", "error", err)
		os.Exit(1)
	}

	hbService := heartbeat.NewService(httpClient, agentID, cfg.Heartbeat.Interval)
	remoteCfg := remoteconfig.New(httpClient, agentID, hbService, applyLogLevel, currentLogLevel())
	hbService.SetRuntimeProvider(func(interval time.Duration) *client.RuntimeInfo {
		configHash, configAppliedAt := remoteCfg.State()
		return &client.RuntimeInfo{
			AgentVersion:       version,
			BuildCommit:        buildCommit,
			BuildTime:          buildTime,
			GoVersion:          runtime.Version(),
			ProtocolVersion:    protocolVersion,
			AuthMode:           cfg.Agent.AuthMode,
			ServerURL:          cfg.Server.URL,
			IdentityServerURL:  cfg.Agent.IdentityServerURL,
			HeartbeatInterval:  int(interval / time.Second),
			MetricsInterval:    cfg.Metrics.Interval,
			LogLevel:           remoteCfg.LogLevel(),
			FileRoot:           cfg.Agent.File.Root,
			FileReadOnly:       cfg.Agent.File.ReadOnly,
			FileMaxSizeMb:      cfg.Agent.File.MaxSizeMB,
			FileMaxListEntries: cfg.Agent.File.MaxListEntries,
			AllowSystemRoot:    cfg.Agent.File.AllowSystemRoot,
			ConfigHash:         configHash,
			ConfigAppliedAt:    configAppliedAt,
			UptimeSeconds:      int64(time.Since(startedAt).Seconds()),
			HostUptimeSeconds:  hostUptimeSeconds(),
			Capabilities:       runtimeCapabilities(),
		}
	})

	exec := executor.New()

	fileHandler := fileserver.NewHandler(secCfg)
	fileHandler.CleanupStaleTempFiles()
	fileHandler.StartUploadReaper(ctx)

	var background sync.WaitGroup
	background.Add(3)

	wsClient := ws.NewClient(cfg.Server.URL, agentID, httpClient, exec, fileHandler)
	wsClient.MigrationSession = cfg.Agent.MigrationSession
	wsClient.SetHostActionHandler(hostaction.New(0))
	go func() {
		defer background.Done()
		wsClient.Start(ctx)
	}()
	go func() {
		defer background.Done()
		hbService.Start(ctx)
	}()
	go func() {
		defer background.Done()
		remoteCfg.Run(ctx)
	}()

	slog.Info("easyshell-agent is running", "agent_id", agentID)

	<-ctx.Done()
	slog.Info("received signal, shutting down")
	stop() // cancel the context and restore default signal handling

	// AGT-11: running jobs hold the task's process group. Cancellation kills
	// the group through AGT-01 and executeJob reports the failure; give that
	// report time to reach the server, but never turn shutdown into a hang.
	shutdownDeadline := time.Now().Add(30 * time.Second)
	jobsCtx, cancelJobs := context.WithDeadline(context.Background(), shutdownDeadline.Add(-5*time.Second))
	jobsStopped := wsClient.Wait(jobsCtx)
	cancelJobs()
	if !jobsStopped {
		slog.Warn("running tasks did not stop before the shutdown grace period; killing task process groups")
		slog.Warn("task process groups killed during shutdown", "count", exec.KillAll())
		finalCtx, cancelFinal := context.WithDeadline(context.Background(), shutdownDeadline)
		jobsStopped = wsClient.Wait(finalCtx)
		cancelFinal()
	}

	backgroundDone := make(chan struct{})
	go func() {
		background.Wait()
		close(backgroundDone)
	}()
	select {
	case <-backgroundDone:
	case <-time.After(time.Until(shutdownDeadline)):
		slog.Warn("background services did not stop before the shutdown deadline")
	}
	if !jobsStopped {
		slog.Error("running task termination could not be confirmed before shutdown")
	}

	slog.Info("easyshell-agent stopped")
}

func ensureFileRoot(root string, allowSystemRoot bool) error {
	if root == "" {
		root = config.DefaultFileRoot
	}
	root = filepath.Clean(root)
	systemRoot := config.IsSystemRoot(root)
	if systemRoot && !allowSystemRoot {
		return fmt.Errorf("system file root %s requires agent.file.allow-system-root: true", root)
	}

	if !systemRoot {
		if err := os.MkdirAll(root, 0700); err != nil {
			return err
		}
	}
	info, err := os.Lstat(root)
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return fmt.Errorf("file root is not a directory")
	}
	// Never chmod a system directory: changing /, /etc or /var to 0700 would break
	// the host. Dedicated file roots remain private to the agent owner.
	if !systemRoot {
		if err := os.Chmod(root, 0700); err != nil {
			return err
		}
	}
	if stat, ok := info.Sys().(*syscall.Stat_t); ok && stat.Uid != 0 {
		return fmt.Errorf("file root is not root-owned")
	}
	return nil
}

// warnIfWorldReadableConfig flags a config file other users on the host can read. Once the
// agent stores a token next to the config, that file becomes sensitive too.
func warnIfWorldReadableConfig(path string) {
	info, err := os.Stat(path)
	if err != nil {
		return
	}
	if info.Mode().Perm()&0o077 != 0 {
		slog.Warn("config file is readable by other users", "path", path, "mode", fmt.Sprintf("%04o", info.Mode().Perm()))
	}
}

func sanitizeHostname(hostname string) string {
	hostname = strings.ToLower(hostname)
	hostname = strings.ReplaceAll(hostname, " ", "-")
	hostname = strings.ReplaceAll(hostname, ".", "-")
	return hostname
}

// runtimeCapabilities only advertises host lifecycle actions when this process can
// actually perform them (Linux root with systemd). The server gates the actions on
// this list, so an unsupported Agent must never claim the capability.
func runtimeCapabilities() []string {
	capabilities := []string{"terminal", "file", "metrics", "heartbeat", "config_v2"}
	if runtime.GOOS == "linux" && os.Geteuid() == 0 {
		if info, err := os.Stat("/run/systemd/system"); err == nil && info.IsDir() {
			capabilities = append(capabilities, "host_power", "restart_agent")
		}
	}
	return capabilities
}

func setupLogger(level string) {
	normalized, logLevel, ok := parseLogLevel(level)
	if !ok {
		normalized, logLevel = "info", slog.LevelInfo
	}
	logLevelVar.Set(logLevel)
	appliedLogLevel.Store(normalized)

	// LevelVar is shared with remote config, so a server override takes effect
	// immediately without rebuilding the handler.
	handler := slog.NewTextHandler(os.Stdout, &slog.HandlerOptions{Level: logLevelVar})
	slog.SetDefault(slog.New(handler))
}

// applyLogLevel changes the live logger level and reports whether the value is
// one of the supported levels.
func applyLogLevel(level string) bool {
	normalized, logLevel, ok := parseLogLevel(level)
	if !ok {
		return false
	}
	logLevelVar.Set(logLevel)
	appliedLogLevel.Store(normalized)
	return true
}

func currentLogLevel() string {
	if level, ok := appliedLogLevel.Load().(string); ok && level != "" {
		return level
	}
	return "info"
}

func parseLogLevel(level string) (string, slog.Level, bool) {
	switch strings.ToLower(strings.TrimSpace(level)) {
	case "debug":
		return "debug", slog.LevelDebug, true
	case "info", "":
		return "info", slog.LevelInfo, true
	case "warn", "warning":
		return "warn", slog.LevelWarn, true
	case "error":
		return "error", slog.LevelError, true
	default:
		return "", 0, false
	}
}

// hostUptimeSeconds is a reboot marker, not process uptime. It is reported as
// diagnostic evidence only; the server never uses it for authorization.
func hostUptimeSeconds() int64 {
	data, err := os.ReadFile("/proc/uptime")
	if err != nil {
		return 0
	}
	fields := strings.Fields(string(data))
	if len(fields) == 0 {
		return 0
	}
	seconds, err := strconv.ParseFloat(fields[0], 64)
	if err != nil || seconds < 0 {
		return 0
	}
	return int64(seconds)
}
