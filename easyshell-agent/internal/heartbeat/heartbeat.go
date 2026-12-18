package heartbeat

import (
	"context"
	"crypto/rand"
	"log/slog"
	"sync"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/collector"
)

type Service struct {
	client          *client.HTTPClient
	agentID         string
	interval        time.Duration
	changed         chan struct{}
	mu              sync.RWMutex
	runtimeProvider func(time.Duration) *client.RuntimeInfo
}

func NewService(c *client.HTTPClient, agentID string, intervalSec int) *Service {
	return &Service{
		client:   c,
		agentID:  agentID,
		interval: time.Duration(intervalSec) * time.Second,
		changed:  make(chan struct{}, 1),
	}
}

// SetRuntimeProvider installs the optional runtime snapshot builder. Keeping it a
// setter preserves the existing constructor contract used by tests and embedders.
func (s *Service) SetRuntimeProvider(provider func(time.Duration) *client.RuntimeInfo) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.runtimeProvider = provider
}

func (s *Service) UpdateInterval(newInterval time.Duration) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if newInterval != s.interval && newInterval >= 1*time.Second {
		slog.Info("heartbeat interval updated", "old", s.interval, "new", newInterval)
		s.interval = newInterval
		select {
		case s.changed <- struct{}{}:
		default:
		}
	}
}

func (s *Service) getInterval() time.Duration {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.interval
}

func (s *Service) Start(ctx context.Context) {
	slog.Info("heartbeat service starting", "interval", s.getInterval())
	s.run(ctx, s.sendHeartbeat)
}

func (s *Service) run(ctx context.Context, send func()) {
	send()

	ticker := time.NewTicker(s.getInterval())
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			slog.Info("heartbeat service stopped")
			return
		case <-s.changed:
			ticker.Reset(s.getInterval())
		case <-ticker.C:
			send()
			ticker.Reset(s.getInterval())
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

func (s *Service) sendHeartbeat() {
	req := heartbeatRequest(s.agentID, collector.CollectMetrics())

	s.mu.RLock()
	provider := s.runtimeProvider
	interval := s.interval
	s.mu.RUnlock()

	if provider != nil {
		req.Runtime = provider(interval)
	}

	if err := s.client.SendHeartbeat(req); err != nil {
		slog.Error("heartbeat failed", "error", err)
	}
}
