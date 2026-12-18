package heartbeat

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"

	"github.com/easyshell-org/easyshell/easyshell-agent/internal/client"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/collector"
	"github.com/easyshell-org/easyshell/easyshell-agent/internal/remoteconfig"
)

type testSettings struct {
	interval time.Duration
	changed  chan struct{}
}

func (s *testSettings) Snapshot() remoteconfig.Snapshot {
	return remoteconfig.Snapshot{Interval: s.interval}
}

func (s *testSettings) IntervalChanged() <-chan struct{} { return s.changed }

func TestLiveIntervalControlsTheNextSample(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		settings := &testSettings{120 * time.Second, make(chan struct{}, 1)}
		s := NewService(nil, "fixture", settings, nil)
		start := time.Now()
		type sample struct{ at, interval int }
		var samples []sample
		go s.run(ctx, func(cfg remoteconfig.Snapshot) {
			samples = append(samples, sample{int(time.Since(start).Seconds()), int(cfg.Interval.Seconds())})
		})
		update := func(seconds int) {
			synctest.Wait()
			settings.interval = time.Duration(seconds) * time.Second
			settings.changed <- struct{}{}
			synctest.Wait()
		}
		update(30)
		time.Sleep(40 * time.Second)
		update(60)
		time.Sleep(20 * time.Second)
		update(60)
		time.Sleep(50 * time.Second)
		update(120)
		time.Sleep(120 * time.Second)
		synctest.Wait()
		want := []sample{{0, 120}, {30, 30}, {40, 60}, {100, 60}, {110, 120}, {230, 120}}
		if !slices.Equal(samples, want) {
			t.Fatalf("samples = %v, want %v", samples, want)
		}
	})
}

func TestPollDuringHeartbeatReportsWholeVersions(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	reports := make(chan client.RuntimeInfo, 2)
	hash := strings.Repeat("f", 64)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/v1/agent/config/v2":
			fmt.Fprintf(w, `{"code":200,"data":{"hash":%q,"values":{"agent.heartbeat.interval":"120","agent.log.level":"debug"}}}`, hash)
		case "/api/v1/agent/heartbeat":
			var req client.HeartbeatRequest
			if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Runtime == nil {
				t.Errorf("missing runtime: %v", err)
				return
			}
			reports <- *req.Runtime
			fmt.Fprint(w, `{"code":200}`)
		default:
			t.Errorf("unexpected route: %s", r.URL.Path)
		}
	}))
	defer server.Close()
	c := client.NewHTTPClient(server.URL, "")
	a := remoteconfig.New(30, "warn")
	building, resume := make(chan struct{}), make(chan struct{})
	var first sync.Once
	s := NewService(c, "ag", a, func() *client.RuntimeInfo {
		first.Do(func() {
			close(building)
			select {
			case <-resume:
			case <-ctx.Done():
			}
		})
		return &client.RuntimeInfo{}
	})
	done := make(chan struct{})
	go func() {
		defer close(done)
		s.Start(ctx)
	}()
	select {
	case <-building:
	case <-ctx.Done():
		t.Fatal("heartbeat did not start")
	}
	a.Poll(ctx, c, "ag")
	close(resume)
	if a.Snapshot().AppliedAt == "" {
		t.Fatal("missing application timestamp")
	}
	for _, want := range []client.RuntimeInfo{
		{HeartbeatInterval: 30, MetricsInterval: 30, LogLevel: "warn"},
		{HeartbeatInterval: 120, MetricsInterval: 120, LogLevel: "debug", ConfigHash: hash, ConfigAppliedAt: a.Snapshot().AppliedAt},
	} {
		select {
		case got := <-reports:
			if got.HeartbeatInterval != want.HeartbeatInterval || got.MetricsInterval != want.MetricsInterval ||
				got.LogLevel != want.LogLevel || got.ConfigHash != want.ConfigHash || got.ConfigAppliedAt != want.ConfigAppliedAt {
				t.Fatalf("runtime = %+v, want %+v", got, want)
			}
		case <-ctx.Done():
			t.Fatal("missing prompt report")
		}
	}
	cancel()
	<-done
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
