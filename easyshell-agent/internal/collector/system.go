package collector

import (
	"net"
	"os"
	"runtime"

	"github.com/shirou/gopsutil/v4/cpu"
	"github.com/shirou/gopsutil/v4/disk"
	"github.com/shirou/gopsutil/v4/host"
	"github.com/shirou/gopsutil/v4/mem"
)

type SystemInfo struct {
	Hostname  string  `json:"hostname"`
	IP        string  `json:"ip"`
	OS        string  `json:"os"`
	Arch      string  `json:"arch"`
	Kernel    string  `json:"kernel"`
	CPUModel  string  `json:"cpuModel"`
	CPUCores  int     `json:"cpuCores"`
	MemTotal  uint64  `json:"memTotal"`
	CPUUsage  float64 `json:"cpuUsage"`
	MemUsage  float64 `json:"memUsage"`
	DiskUsage float64 `json:"diskUsage"`
}

func Collect() (*SystemInfo, error) {
	hostname, _ := os.Hostname()
	cpuCounts, _ := cpu.Counts(true)

	memStat, err := mem.VirtualMemory()
	if err != nil {
		return nil, err
	}

	diskStat, err := disk.Usage("/")
	if err != nil {
		return nil, err
	}

	cpuPercent, _ := cpu.Percent(0, false)
	var cpuUsage float64
	if len(cpuPercent) > 0 {
		cpuUsage = cpuPercent[0]
	}

	var cpuModel string
	cpuInfos, _ := cpu.Info()
	if len(cpuInfos) > 0 {
		cpuModel = cpuInfos[0].ModelName
	}

	kernel := getKernel()
	ip := getLocalIP()

	return &SystemInfo{
		Hostname:  hostname,
		IP:        ip,
		OS:        runtime.GOOS,
		Arch:      runtime.GOARCH,
		Kernel:    kernel,
		CPUModel:  cpuModel,
		CPUCores:  cpuCounts,
		MemTotal:  memStat.Total,
		CPUUsage:  cpuUsage,
		MemUsage:  memStat.UsedPercent,
		DiskUsage: diskStat.UsedPercent,
	}, nil
}

func getKernel() string {
	info, err := host.Info()
	if err != nil {
		return ""
	}
	return info.KernelVersion
}

func getLocalIP() string {
	// Use pure Go net package — works on all Linux distros without external commands
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return "127.0.0.1"
	}
	for _, addr := range addrs {
		if ipNet, ok := addr.(*net.IPNet); ok && !ipNet.IP.IsLoopback() && ipNet.IP.To4() != nil {
			return ipNet.IP.String()
		}
	}
	return "127.0.0.1"
}

type Percentage struct {
	Value float64
	Valid bool
}

type Metrics struct {
	CPU, Memory, Disk Percentage
}

func CollectMetrics() Metrics {
	percent, cpuErr := cpu.Percent(0, false)
	memory, memErr := mem.VirtualMemory()
	usage, diskErr := disk.Usage("/")
	return metrics(percent, cpuErr, memory, memErr, usage, diskErr)
}

func metrics(cpu []float64, cpuErr error, memory *mem.VirtualMemoryStat, memErr error, usage *disk.UsageStat, diskErr error) Metrics {
	var result Metrics
	if cpuErr == nil && len(cpu) == 1 {
		result.CPU = percentage(cpu[0])
	}
	if memErr == nil && memory != nil && memory.Total > 0 {
		result.Memory = percentage(memory.UsedPercent)
	}
	if diskErr == nil && usage != nil && usage.Total > 0 {
		result.Disk = percentage(usage.UsedPercent)
	}
	return result
}

func percentage(value float64) Percentage {
	// Also excludes NaN and infinities, which would prevent encoding the other metrics.
	if value >= 0 && value <= 100 {
		return Percentage{Value: value, Valid: true}
	}
	return Percentage{}
}
