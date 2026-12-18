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
		go s.run(ctx, func(cfg remoteconfig.Snapshot) error {
			samples = append(samples, sample{int(time.Since(start).Seconds()), int(cfg.Interval.Seconds())})
			return nil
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

func TestFailedAdvertisementsRetryUntilAcknowledged(t *testing.T) {
	type sample struct{ at, interval int }
	for _, tc := range []struct {
		name    string
		initial int
		change  bool
		want    []sample
	}{
		{"startup", 3600, false, []sample{{0, 3600}, {30, 3600}, {60, 3600}, {3660, 3600}}},
		{"increase", 30, true, []sample{{0, 30}, {5, 3600}, {30, 3600}, {60, 3600}, {3660, 3600}}},
		{"short previous period", 10, true, []sample{{0, 10}, {5, 3600}, {10, 3600}, {20, 3600}, {3620, 3600}}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				ctx, cancel := context.WithCancel(t.Context())
				defer cancel()
				settings := &testSettings{time.Duration(tc.initial) * time.Second, make(chan struct{}, 1)}
				s := NewService(nil, "fixture", settings, nil)
				start := time.Now()
				var samples []sample
				failures := 2
				go s.run(ctx, func(cfg remoteconfig.Snapshot) error {
					samples = append(samples, sample{int(time.Since(start).Seconds()), int(cfg.Interval.Seconds())})
					if cfg.Interval == time.Hour && failures > 0 {
						failures--
						return context.DeadlineExceeded
					}
					return nil
				})
				if tc.change {
					time.Sleep(5 * time.Second)
					synctest.Wait()
					settings.interval = time.Hour
					settings.changed <- struct{}{}
				}
				time.Sleep(time.Hour + 2*time.Minute)
				synctest.Wait()
				if !slices.Equal(samples, tc.want) {
					t.Fatalf("samples = %v, want %v", samples, tc.want)
				}
			})
		})
	}
}

func TestSlowAdvertisementNearDeadlineRetriesBeforeOldOnlineWindowCloses(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		settings := &testSettings{30 * time.Second, make(chan struct{}, 1)}
		start := time.Now()
		var reports []time.Duration
		go NewService(nil, "fixture", settings, nil).run(ctx, func(remoteconfig.Snapshot) error {
			reports = append(reports, time.Since(start))
			if len(reports) == 2 {
				time.Sleep(10 * time.Second)
				return context.DeadlineExceeded
			}
			return nil
		})
		time.Sleep(29 * time.Second)
		synctest.Wait()
		settings.interval = 120 * time.Second
		settings.changed <- struct{}{}
		time.Sleep(31 * time.Second)
		synctest.Wait()
		if !slices.Equal(reports, []time.Duration{0, 29 * time.Second, 40 * time.Second}) {
			t.Fatalf("reports = %v", reports)
		}
	})
}

func TestRetryUsesLatestSettingsWithoutResettingDeadline(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		ctx, cancel := context.WithCancel(t.Context())
		defer cancel()
		settings := &testSettings{time.Hour, make(chan struct{}, 1)}
		s := NewService(nil, "fixture", settings, nil)
		start := time.Now()
		var reports []time.Duration
		go s.run(ctx, func(cfg remoteconfig.Snapshot) error {
			reports = append(reports, time.Since(start), cfg.Interval)
			if len(reports) == 2 {
				return context.DeadlineExceeded
			}
			return nil
		})
		for _, interval := range []time.Duration{time.Minute, 2 * time.Minute} {
			time.Sleep(10 * time.Second)
			synctest.Wait()
			settings.interval = interval
			settings.changed <- struct{}{}
		}
		time.Sleep(131 * time.Second)
		synctest.Wait()
		want := []time.Duration{0, time.Hour, 30 * time.Second, 2 * time.Minute, 150 * time.Second, 2 * time.Minute}
		if !slices.Equal(reports, want) {
			t.Fatalf("reports = %v, want %v", reports, want)
		}
	})
}

func TestHeartbeatRequiresApplicationSuccessAndCollectsFreshSamples(t *testing.T) {
	reports := make(chan client.HeartbeatRequest, 3)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req client.HeartbeatRequest
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			t.Errorf("decode heartbeat: %v", err)
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		reports <- req
		switch len(reports) {
		case 1:
			w.WriteHeader(http.StatusServiceUnavailable)
		case 2:
			fmt.Fprint(w, `{"code":503}`)
		default:
			fmt.Fprint(w, `{"code":200}`)
		}
	}))
	defer server.Close()
	s := NewService(client.NewHTTPClient(server.URL, ""), "ag", nil, func() *client.RuntimeInfo { return &client.RuntimeInfo{} })
	cfg := remoteconfig.Snapshot{Interval: time.Hour, Hash: strings.Repeat("a", 64)}
	for i := 1; i <= 3; i++ {
		if err := s.sendHeartbeat(cfg); (err == nil) != (i == 3) {
			t.Fatalf("attempt %d: unexpected result %v", i, err)
		}
	}
	close(reports)
	ids := map[string]bool{}
	for req := range reports {
		if req.SampleQuality == nil || req.SampleID == "" || ids[req.SampleID] {
			t.Fatalf("missing or reused sample: %+v", req.SampleQuality)
		}
		ids[req.SampleID] = true
		if req.Runtime == nil || req.Runtime.ConfigHash != cfg.Hash || req.Runtime.HeartbeatInterval != 3600 || req.Runtime.MetricsInterval != 3600 {
			t.Fatalf("wrong applied settings: %+v", req.Runtime)
		}
	}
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
	// The first successful poll must advertise even when YAML already requests 120 seconds.
	a := remoteconfig.New(120, "warn")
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
