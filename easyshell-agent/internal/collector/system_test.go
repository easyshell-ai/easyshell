package collector

import (
	"errors"
	"math"
	"testing"

	"github.com/shirou/gopsutil/v4/disk"
	"github.com/shirou/gopsutil/v4/mem"
)

func TestMetricsValidateEachCollectorIndependently(t *testing.T) {
	failed := errors.New("read failed")
	memory := &mem.VirtualMemoryStat{Total: 4096, UsedPercent: 62.5}
	usage := &disk.UsageStat{Total: 1024, UsedPercent: 100}
	got := metrics([]float64{0}, nil, memory, failed, usage, nil)
	if got != (Metrics{CPU: Percentage{0, true}, Disk: Percentage{100, true}}) {
		t.Fatalf("real zero or partial failure lost: %+v", got)
	}
	got = metrics([]float64{20}, failed, memory, nil, usage, failed)
	if got != (Metrics{Memory: Percentage{62.5, true}}) {
		t.Fatalf("failed reads leaked values: %+v", got)
	}
	for _, cpu := range [][]float64{nil, {}, {-1}, {101}, {math.NaN()}, {math.Inf(1)}} {
		got = metrics(cpu, nil, &mem.VirtualMemoryStat{}, nil, nil, nil)
		if got != (Metrics{}) {
			t.Fatalf("invalid values should be missing: %+v", got)
		}
	}
}
