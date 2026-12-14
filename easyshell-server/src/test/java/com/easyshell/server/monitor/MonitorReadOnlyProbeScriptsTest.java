package com.easyshell.server.monitor;

import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts.DOCKER_BUILD_CACHE_RECLAIMABLE_GIB;
import static com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts.DISK_ROOT_AVAILABLE_GIB;
import static com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts.LOAD_AVERAGE_1M;
import static com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts.SWAP_USED_PERCENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

class MonitorReadOnlyProbeScriptsTest {
    private static final String DOCKER_SUMMARY = """
            Images:32.1GB (100%)
            Containers:0B
            Local Volumes:20.79kB (0%)
            """;

    @TempDir Path bin;

    @Test
    void reportsReclaimableBuildCacheAloneInGibibytes() throws Exception {
        assertThat(MonitorReadOnlyProbeScripts.unit(DOCKER_BUILD_CACHE_RECLAIMABLE_GIB)).isEqualTo("GiB");
        Result value = dockerSample(DOCKER_SUMMARY + "Build Cache:34.36GB\n");
        assertThat(value.exitCode()).isZero();
        assertThat(Double.parseDouble(value.output())).isCloseTo(32.0, offset(0.001));
        assertThat(dockerSample(DOCKER_SUMMARY + "Build Cache:0B\n")).isEqualTo(new Result(0, "0"));
        assertThat(Double.parseDouble(dockerSample(DOCKER_SUMMARY + "Build Cache:106.4 MB (10%)\n").output()))
                .isCloseTo(0.0991, offset(0.0001));
    }

    @Test
    void incompleteAndUnparseableDockerReportsDoNotBecomeZero() throws Exception {
        assertThat(dockerSample(DOCKER_SUMMARY)).isEqualTo(new Result(1, ""));
        assertThat(dockerSample("Build Cache:34.36GB\n")).isEqualTo(new Result(1, ""));
        assertThat(dockerSample(DOCKER_SUMMARY + "Build Cache:N/A\n")).isEqualTo(new Result(1, ""));
    }

    @Test
    void readsTheOneMinuteLoadAndDoesNotTurnMissingSwapIntoAZeroSample() throws Exception {
        assertThat(procSample(LOAD_AVERAGE_1M, "/proc/loadavg", "2.45 1.05 0.33 1/100 42\n"))
                .isEqualTo(new Result(0, "2.45"));
        assertThat(procSample(SWAP_USED_PERCENT, "/proc/meminfo", "SwapTotal: 4096 kB\nSwapFree: 3072 kB\n"))
                .isEqualTo(new Result(0, "25.000000"));
        assertThat(procSample(SWAP_USED_PERCENT, "/proc/meminfo", "SwapTotal: 0 kB\nSwapFree: 0 kB\n"))
                .isEqualTo(new Result(1, ""));
        assertThat(procSample(SWAP_USED_PERCENT, "/proc/meminfo", "SwapTotal: 4096 kB\n"))
                .isEqualTo(new Result(1, ""));
    }

    @Test
    void reportsRootSpaceFromTheAvailableColumnInGibibytes() throws Exception {
        Path df = bin.resolve("df");
        Files.writeString(df, """
                #!/bin/sh
                [ "$1" = -Pk ] && [ "$2" = / ] || exit 1
                printf '%s' "$MONITOR_TEST_REPORT"
                """);
        assertThat(df.toFile().setExecutable(true)).isTrue();
        var process = new ProcessBuilder("/bin/sh", "-c", MonitorReadOnlyProbeScripts.script(DISK_ROOT_AVAILABLE_GIB));
        process.environment().put("PATH", bin + ":" + process.environment().get("PATH"));
        process.environment().put("MONITOR_TEST_REPORT", "Filesystem 1024-blocks Used Available Capacity Mounted on\n"
                + "/dev/demo 33554432 12582912 18874368 40% /\n");
        assertThat(sample(process)).isEqualTo(new Result(0, "18.000000"));
    }

    private Result procSample(String collector, String path, String input) throws Exception {
        Path fixture = Files.writeString(bin.resolve("sample"), input);
        String script = MonitorReadOnlyProbeScripts.script(collector).replace(path, "\"$MONITOR_TEST_SAMPLE\"");
        ProcessBuilder process = new ProcessBuilder("/bin/sh", "-c", script);
        process.environment().put("MONITOR_TEST_SAMPLE", fixture.toString());
        return sample(process);
    }

    private Result dockerSample(String report) throws Exception {
        Path docker = bin.resolve("docker");
        Files.writeString(docker, """
                #!/bin/sh
                [ "$1" = --host ] && [ "$2" = unix:///var/run/docker.sock ] || exit 1
                [ "$3" = system ] && [ "$4" = df ] && [ "$5" = --format ] || exit 1
                printf '%s' "$MONITOR_TEST_REPORT"
                """);
        assertThat(docker.toFile().setExecutable(true)).isTrue();
        ProcessBuilder process = new ProcessBuilder("/bin/sh", "-c",
                MonitorReadOnlyProbeScripts.script(DOCKER_BUILD_CACHE_RECLAIMABLE_GIB)).redirectErrorStream(true);
        process.environment().put("PATH", bin + ":" + process.environment().get("PATH"));
        process.environment().put("MONITOR_TEST_REPORT", report);
        return sample(process);
    }

    private Result sample(ProcessBuilder process) throws Exception {
        process.environment().put("LC_ALL", "C");
        Process running = process.start();
        try {
            assertThat(running.waitFor(5, TimeUnit.SECONDS)).isTrue();
            return new Result(running.exitValue(),
                    new String(running.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip());
        } finally {
            if (running.isAlive()) running.destroyForcibly();
        }
    }

    private record Result(int exitCode, String output) { }
}
