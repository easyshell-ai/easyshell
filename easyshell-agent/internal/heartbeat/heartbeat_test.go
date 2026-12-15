package heartbeat

import (
	"encoding/json"
	"testing"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/collector"
)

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
