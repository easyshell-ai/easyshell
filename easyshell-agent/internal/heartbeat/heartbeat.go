package heartbeat

import (
	"context"
	"crypto/rand"
	"log/slog"
	"strings"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/collector"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/remoteconfig"
)

type Settings interface {
	Snapshot() remoteconfig.Snapshot
	IntervalChanged() <-chan struct{}
}

type Service struct {
	client          *client.HTTPClient
	agentID         string
	settings        Settings
	runtimeProvider func() *client.RuntimeInfo
}

func NewService(c *client.HTTPClient, agentID string, settings Settings, runtimeProvider func() *client.RuntimeInfo) *Service {
	return &Service{
		client:          c,
		agentID:         agentID,
		settings:        settings,
		runtimeProvider: runtimeProvider,
	}
}

func (s *Service) Start(ctx context.Context) {
	s.run(ctx, s.sendHeartbeat)
}

func (s *Service) run(ctx context.Context, send func(remoteconfig.Snapshot)) {
	current := s.settings.Snapshot()
	slog.Info("heartbeat service starting", "interval", current.Interval)
	send(current)
	timer := time.NewTimer(current.Interval)
	defer timer.Stop()

	for {
		select {
		case <-ctx.Done():
			slog.Info("heartbeat service stopped")
			return
		case <-s.settings.IntervalChanged():
			next := s.settings.Snapshot()
			if next.Interval == current.Interval {
				continue
			}
			// Advertise a longer cadence before the server's old deadline.
			if next.Interval > current.Interval {
				send(next)
			}
			current = next
		case <-timer.C:
			current = s.settings.Snapshot()
			send(current)
		}
		timer.Reset(current.Interval)
	}
}

func heartbeatRequest(agentID string, sample collector.Metrics) *client.HeartbeatRequest {
	return &client.HeartbeatRequest{
		SampleQuality: &client.SampleQuality{
			SampleID:  rand.Text(),
			SampledAt: time.Now().UTC().Format(time.RFC3339Nano),
			CPUValid:  sample.CPU.Valid,
			MemValid:  sample.Memory.Valid,
			DiskValid: sample.Disk.Valid,
		},
		AgentID:   agentID,
		CPUUsage:  sample.CPU.Value,
		MemUsage:  sample.Memory.Value,
		DiskUsage: sample.Disk.Value,
	}
}

func (s *Service) sendHeartbeat(applied remoteconfig.Snapshot) {
	req := heartbeatRequest(s.agentID, collector.CollectMetrics())
	req.Runtime = s.runtimeProvider()
	req.Runtime.HeartbeatInterval = int(applied.Interval / time.Second)
	req.Runtime.MetricsInterval = req.Runtime.HeartbeatInterval
	req.Runtime.LogLevel = strings.ToLower(applied.LogLevel.String())
	req.Runtime.ConfigHash = applied.Hash
	req.Runtime.ConfigAppliedAt = applied.AppliedAt

	if err := s.client.SendHeartbeat(req); err != nil {
		slog.Error("heartbeat failed", "error", err)
	}
}
