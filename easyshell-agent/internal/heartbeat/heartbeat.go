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

func (s *Service) run(ctx context.Context, send func(remoteconfig.Snapshot) error) {
	current := s.settings.Snapshot()
	slog.Info("heartbeat service starting", "interval", current.Interval)
	confirmed := remoteconfig.StartupInterval
	var lastConfirmed time.Time
	retrying := false
	report := func(applied remoteconfig.Snapshot) time.Duration {
		// Retry with a fresh sample of the latest version. The retry deadline
		// is separate from the applied interval advertised in the report.
		current = applied
		started := time.Now()
		if err := send(current); err != nil {
			slog.Error("heartbeat failed", "error", err)
			delay := min(current.Interval, confirmed, remoteconfig.StartupInterval)
			// A failed change must not consume the remaining old heartbeat window.
			// Only shorten the first retry, even if the outage continues past it.
			if !retrying && !lastConfirmed.IsZero() {
				delay = min(delay, max(time.Second, time.Until(lastConfirmed.Add(confirmed))))
			}
			retrying = true
			return delay
		}
		retrying = false
		lastConfirmed = started
		confirmed = current.Interval
		return current.Interval
	}
	timer := time.NewTimer(report(current))
	defer timer.Stop()

	for {
		select {
		case <-ctx.Done():
			slog.Info("heartbeat service stopped")
			return
		case <-s.settings.IntervalChanged():
			next := s.settings.Snapshot()
			// While retrying, read the latest version at the existing deadline.
			// Repeated changes must neither trigger bursts nor postpone a retry.
			if retrying || next.Interval == current.Interval {
				continue
			}
			if next.Interval > current.Interval {
				timer.Reset(report(next))
			} else {
				current = next
				timer.Reset(current.Interval)
			}
		case <-timer.C:
			timer.Reset(report(s.settings.Snapshot()))
		}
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

func (s *Service) sendHeartbeat(applied remoteconfig.Snapshot) error {
	req := heartbeatRequest(s.agentID, collector.CollectMetrics())
	req.Runtime = s.runtimeProvider()
	req.Runtime.HeartbeatInterval = int(applied.Interval / time.Second)
	req.Runtime.MetricsInterval = req.Runtime.HeartbeatInterval
	req.Runtime.LogLevel = strings.ToLower(applied.LogLevel.String())
	req.Runtime.ConfigHash = applied.Hash
	req.Runtime.ConfigAppliedAt = applied.AppliedAt
	return s.client.SendHeartbeat(req)
}
