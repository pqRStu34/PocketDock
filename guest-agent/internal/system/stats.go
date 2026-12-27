package system

import (
	"bufio"
	"os"
	"runtime"
	"strconv"
	"strings"
	"syscall"
)

type Stats struct {
	CPUPercent     float64 `json:"cpuPercent"`
	MemUsedBytes   uint64  `json:"memUsedBytes"`
	MemTotalBytes  uint64  `json:"memTotalBytes"`
	DiskUsedBytes  uint64  `json:"diskUsedBytes"`
	DiskTotalBytes uint64  `json:"diskTotalBytes"`
	KernelVersion  string  `json:"kernelVersion"`
	Arch           string  `json:"arch"`
	NumCPU         int     `json:"numCpu"`
}

func Collect(diskPath string) Stats {
	if diskPath == "" {
		diskPath = "/"
	}
	memUsed, memTotal := readMemInfo("/proc/meminfo")
	diskUsed, diskTotal := readDiskUsage(diskPath)
	return Stats{
		CPUPercent:     readCPUSample("/proc/stat"),
		MemUsedBytes:   memUsed,
		MemTotalBytes:  memTotal,
		DiskUsedBytes:  diskUsed,
		DiskTotalBytes: diskTotal,
		KernelVersion:  readKernelVersion("/proc/version"),
		Arch:           runtime.GOARCH,
		NumCPU:         runtime.NumCPU(),
	}
}

func readMemInfo(path string) (used, total uint64) {
	f, err := os.Open(path)
	if err != nil {
		return 0, 0
	}
	defer f.Close()

	var memTotalKB, memAvailKB uint64
	scanner := bufio.NewScanner(f)
	for scanner.Scan() {
		line := scanner.Text()
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		v, err := strconv.ParseUint(fields[1], 10, 64)
		if err != nil {
			continue
		}
		switch fields[0] {
		case "MemTotal:":
			memTotalKB = v
		case "MemAvailable:":
			memAvailKB = v
		}
	}
	if memTotalKB == 0 {
		return 0, 0
	}
	total = memTotalKB * 1024
	if memAvailKB <= memTotalKB {
		used = (memTotalKB - memAvailKB) * 1024
	}
	return used, total
}

func readDiskUsage(path string) (used, total uint64) {
	var st syscall.Statfs_t
	if err := syscall.Statfs(path, &st); err != nil {
		return 0, 0
	}
	bsize := uint64(st.Bsize)
	total = st.Blocks * bsize
	free := st.Bavail * bsize
	if free <= total {
		used = total - free
	}
	return used, total
}

func readKernelVersion(path string) string {
	b, err := os.ReadFile(path)
	if err != nil {
		return "unknown"
	}
	fields := strings.Fields(string(b))
	if len(fields) >= 3 {
		return fields[2]
	}
	return strings.TrimSpace(string(b))
}

func readCPUSample(path string) float64 {
	b, err := os.ReadFile(path)
	if err != nil {
		return 0
	}
	lines := strings.Split(string(b), "\n")
	if len(lines) == 0 {
		return 0
	}
	fields := strings.Fields(lines[0])
	if len(fields) < 5 || fields[0] != "cpu" {
		return 0
	}
	var total, idle uint64
	for i := 1; i < len(fields); i++ {
		v, err := strconv.ParseUint(fields[i], 10, 64)
		if err != nil {
			continue
		}
		total += v
		if i == 4 || i == 5 { // idle + iowait
			idle += v
		}
	}
	if total == 0 {
		return 0
	}
	return float64(total-idle) * 100.0 / float64(total)
}
