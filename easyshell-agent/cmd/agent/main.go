package main

import (
	"context"
	"flag"
	"fmt"
	"log/slog"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/collector"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/config"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/executor"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/fileserver"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/heartbeat"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/identity"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/ws"
)

// Release builds may override this using -X main.version; direct builds keep the same candidate version.
var version = "1.2.1-lite-rc.2"

func main() {
	configPath := flag.String("config", "configs/agent.yaml", "path to config file")
	showVersion := flag.Bool("version", false, "show version")
	flag.Parse()

	if *showVersion {
		fmt.Printf("easyshell-agent %s\n", version)
		os.Exit(0)
	}

	cfg, err := config.Load(*configPath)
	if err != nil {
		slog.Error("failed to load config", "path", *configPath, "error", err)
		os.Exit(1)
	}

	setupLogger(cfg.Log.Level)
	warnIfWorldReadableConfig(*configPath)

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

	httpClient := client.NewHTTPClient(cfg.Server.URL, cfg.Server.RegistrationSecret)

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
	}

	if cfg.Agent.AuthMode == "bound" {
		if err := ensureFileRoot(cfg.Agent.File.Root); err != nil {
			slog.Error("unsafe file root", "error", err)
			os.Exit(1)
		}
		err = identity.PrepareDirectory(cfg.Agent.IdentityDir)
		if err == nil {
			err = identity.ValidateDirectorySeparation(cfg.Agent.IdentityDir, cfg.Agent.File.Root)
		}
		if err == nil {
			httpClient, err = client.NewBoundWithIdentityOrigin(cfg.Server.URL, cfg.Agent.IdentityServerURL, cfg.Agent.IdentityDir, agentID, cfg.Agent.Generation)
		}
		if err == nil {
			err = httpClient.StartBound(context.Background(), cfg.Agent.EnrollmentFile, regReq)
		}
	} else {
		err = httpClient.Register(regReq)
	}
	if err != nil {
		slog.Error("failed to register agent", "error", err)
		os.Exit(1)
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	hbService := heartbeat.NewService(httpClient, agentID, cfg.Heartbeat.Interval)
	go hbService.Start(ctx)

	exec := executor.New()

	// Initialize file server handler
	fileCfg := cfg.Agent.File
	if err := ensureFileRoot(fileCfg.Root); err != nil {
		slog.Error("refusing to start: unsafe or unavailable file root", "error", err)
		os.Exit(1)
	}
	secCfg, err := fileserver.NewSecurityConfig(&fileCfg)
	if err != nil {
		slog.Error("refusing to start: unsafe file server configuration", "error", err)
		os.Exit(1)
	}
	fileHandler := fileserver.NewHandler(secCfg)
	fileHandler.CleanupStaleTempFiles()
	fileHandler.StartUploadReaper(ctx)

	wsClient := ws.NewClient(cfg.Server.URL, agentID, httpClient, exec, fileHandler)
	go wsClient.Start(ctx)

	go pollConfig(ctx, httpClient, agentID, hbService)

	slog.Info("easyshell-agent is running", "agent_id", agentID)

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)

	sig := <-sigCh
	slog.Info("received signal, shutting down", "signal", sig)
	cancel()

	slog.Info("easyshell-agent stopped")
}

func ensureFileRoot(root string) error {
	if root == "" {
		root = config.DefaultFileRoot
	}
	root = filepath.Clean(root)
	if root == "/" {
		return fmt.Errorf("file root must not be /")
	}
	if err := os.MkdirAll(root, 0700); err != nil {
		return err
	}
	info, err := os.Lstat(root)
	if err != nil {
		return err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return fmt.Errorf("file root is not a directory")
	}
	if err := os.Chmod(root, 0700); err != nil {
		return err
	}
	if stat, ok := info.Sys().(*syscall.Stat_t); ok && stat.Uid != 0 {
		return fmt.Errorf("file root is not root-owned")
	}
	return nil
}

func pollConfig(ctx context.Context, httpClient *client.HTTPClient, agentID string, hbService *heartbeat.Service) {
	// Poll once immediately on startup
	applyRemoteConfig(httpClient, agentID, hbService)

	ticker := time.NewTicker(10 * time.Second)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			applyRemoteConfig(httpClient, agentID, hbService)
		}
	}
}

func applyRemoteConfig(httpClient *client.HTTPClient, agentID string, hbService *heartbeat.Service) {
	cfgMap, err := httpClient.GetConfig(agentID)
	if err != nil {
		slog.Warn("failed to poll config", "error", err)
		return
	}

	if v, ok := cfgMap["agent.heartbeat.interval"]; ok {
		if seconds, err := strconv.Atoi(v); err == nil && seconds > 0 {
			hbService.UpdateInterval(time.Duration(seconds) * time.Second)
			slog.Info("applied remote config", "heartbeat_interval", seconds)
		}
	}
	// NOTE: agent.metrics.interval is deliberately NOT applied to the heartbeat service.
	// Doing so made the heartbeat oscillate between the two configured intervals; metrics
	// are collected together with the heartbeat on the agent side.
	if v, ok := cfgMap["agent.metrics.interval"]; ok {
		slog.Debug("remote metrics interval ignored (metrics ride on the heartbeat)", "metrics_interval", v)
	}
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

func setupLogger(level string) {
	var logLevel slog.Level
	switch level {
	case "debug":
		logLevel = slog.LevelDebug
	case "warn":
		logLevel = slog.LevelWarn
	case "error":
		logLevel = slog.LevelError
	default:
		logLevel = slog.LevelInfo
	}

	handler := slog.NewTextHandler(os.Stdout, &slog.HandlerOptions{Level: logLevel})
	slog.SetDefault(slog.New(handler))
}
