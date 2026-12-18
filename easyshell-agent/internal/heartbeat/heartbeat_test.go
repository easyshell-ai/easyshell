package heartbeat

import (
	"context"
	"encoding/json"
	"testing"
	"testing/synctest"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/collector"
)

func TestLiveIntervalControlsTheNextSample(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		s := NewService(nil, "fixture", 120)
		var samples []time.Time
		go s.run(ctx, func() { samples = append(samples, time.Now()) })
		synctest.Wait()
		for i, interval := range []time.Duration{30 * time.Second, 60 * time.Second, 120 * time.Second} {
			s.UpdateInterval(interval)
			synctest.Wait()
			time.Sleep(interval / 2)
			s.UpdateInterval(interval)
			time.Sleep(interval / 2)
			synctest.Wait()
			if len(samples) != i+2 || samples[i+1].Sub(samples[i]) != interval {
				t.Fatalf("interval=%v samples=%v", interval, samples)
			}
		}
	})
}

func TestHeartbeatSampleIdentityAndExplicitZeroValidity(t *testing.T) {
	start := time.Now()
	metrics := collector.Metrics{CPU: collector.Percentage{Valid: true}}
	request := heartbeatRequest("host", metrics)
	if request.SampleID == "" || request.SampleID == heartbeatRequest("host", metrics).SampleID {
		t.Fatal("distinct collections require distinct sample IDs")
	}
	at, err := time.Parse(time.RFC3339Nano, request.SampledAt)
	if err != nil || at.Before(start) || at.After(time.Now()) {
		t.Fatalf("unexpected sample time %q", request.SampledAt)
	}
	data, err := json.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	var wire map[string]any
	if err := json.Unmarshal(data, &wire); err != nil {
		t.Fatal(err)
	}
	if wire["cpuValid"] != true || wire["memValid"] != false || wire["diskValid"] != false ||
		wire["cpuUsage"] != 0.0 || wire["sampleId"] != request.SampleID || wire["sampledAt"] != request.SampledAt {
		t.Fatalf("missing sample quality: %s", data)
	}
}
