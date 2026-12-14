package com.easyshell.server.monitor.service;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Linux collectors with fixed commands and a single numeric result. */
public final class MonitorReadOnlyProbeScripts {
    public static final String DISK_ROOT_PERCENT = "DISK_ROOT_PERCENT";
    public static final String INODE_ROOT_PERCENT = "INODE_ROOT_PERCENT";
    public static final String MEMORY_USED_PERCENT = "MEMORY_USED_PERCENT";
    public static final String DOCKER_DATA_PERCENT = "DOCKER_DATA_PERCENT";
    public static final String DOCKER_BUILD_CACHE_RECLAIMABLE_GIB = "DOCKER_BUILD_CACHE_RECLAIMABLE_GIB";
    public static final String LOAD_AVERAGE_1M = "LOAD_AVERAGE_1M";
    public static final String SWAP_USED_PERCENT = "SWAP_USED_PERCENT";
    public static final String DISK_ROOT_AVAILABLE_GIB = "DISK_ROOT_AVAILABLE_GIB";

    private static final String FILESYSTEM_PERCENT =
            " | awk 'NR == 2 && $5 ~ /^[0-9]+%$/ { sub(/%$/, \"\", $5); print $5 }'\n";
    // Use the monitored host's socket, independent of the Agent's configured Docker context.
    // Docker's summary uses SI sizes; require a complete report and convert bytes to GiB.
    private static final String DOCKER_BUILD_CACHE =
            "docker --host unix:///var/run/docker.sock system df --format '{{.Type}}:{{.Reclaimable}}' | awk -F: '"
            + "BEGIN { units[\"B\"]=1; units[\"kB\"]=1e3; units[\"KB\"]=1e3; units[\"MB\"]=1e6; "
            + "units[\"GB\"]=1e9; units[\"TB\"]=1e12; units[\"PB\"]=1e15; units[\"EB\"]=1e18 } "
            + "$1 == \"Images\" { images++ } $1 == \"Containers\" { containers++ } "
            + "$1 == \"Local Volumes\" { volumes++ } $1 == \"Build Cache\" { cache=$2; seen++ } "
            + "END { if (images * containers * volumes * seen != 1) exit 1; "
            + "sub(/^[[:space:]]*/, \"\", cache); sub(/[[:space:]]*\\([0-9]+%\\)$/, \"\", cache); "
            + "if (!match(cache, /^[0-9]+([.][0-9]+)?([eE][+-]?[0-9]+)?[[:space:]]*/)) exit 1; "
            + "number=substr(cache, 1, RLENGTH)+0; unit=substr(cache, RLENGTH+1); "
            + "if (!(unit in units)) exit 1; printf \"%.9g\\n\", number * units[unit] / 1073741824 }'\n";
    private static final Map<String, Collector> COLLECTORS = Map.of(
            DISK_ROOT_PERCENT, new Collector("df -P /" + FILESYSTEM_PERCENT, "%"),
            INODE_ROOT_PERCENT, new Collector("df -Pi /" + FILESYSTEM_PERCENT, "%"),
            MEMORY_USED_PERCENT, new Collector("""
                    awk '$1 == "MemTotal:" { total = $2 } $1 == "MemAvailable:" { available = $2; seen = 1 } END { if (total && seen) printf "%.6f\\n", (total - available) * 100 / total }' /proc/meminfo
                    """, "%"),
            DOCKER_DATA_PERCENT, new Collector("df -P /var/lib/docker" + FILESYSTEM_PERCENT, "%"),
            DOCKER_BUILD_CACHE_RECLAIMABLE_GIB, new Collector(DOCKER_BUILD_CACHE, "GiB"),
            LOAD_AVERAGE_1M, new Collector("""
                    awk 'NR == 1 && $1 ~ /^[0-9]+([.][0-9]+)?$/ { print $1; valid = 1 } END { if (!valid) exit 1 }' /proc/loadavg
                    """, "load"),
            SWAP_USED_PERCENT, new Collector("""
                    awk '$1 == "SwapTotal:" { total = $2 } $1 == "SwapFree:" { free = $2; seen = 1 } END { if (0 < total && seen && 0 <= free && free <= total) printf "%.6f\\n", (total - free) * 100 / total; else exit 1 }' /proc/meminfo
                    """, "%"),
            DISK_ROOT_AVAILABLE_GIB, new Collector("""
                    df -Pk / | awk 'NR == 2 && $4 ~ /^[0-9]+$/ { printf "%.6f\\n", $4 / 1048576; valid = 1 } END { if (!valid) exit 1 }'
                    """, "GiB"));

    private MonitorReadOnlyProbeScripts() { }

    public static String script(String collector) {
        return collector(collector).script();
    }

    public static String unit(String collector) {
        return collector(collector).unit();
    }

    public record Definition(String id, String unit) {}

    public static List<Definition> available() {
        return COLLECTORS.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(entry -> new Definition(entry.getKey(), entry.getValue().unit())).toList();
    }

    private static Collector collector(String id) {
        Collector collector = id == null ? null : COLLECTORS.get(id);
        if (collector == null) throw new IllegalArgumentException("Unknown monitor collector: " + id);
        return collector;
    }

    public static boolean contains(String script) {
        return findByScript(script).isPresent();
    }

    static Optional<String> unitForScript(String script) {
        return findByScript(script).map(Collector::unit);
    }

    private static Optional<Collector> findByScript(String script) {
        return COLLECTORS.values().stream().filter(collector -> collector.script().equals(script)).findFirst();
    }

    private record Collector(String script, String unit) { }
}
