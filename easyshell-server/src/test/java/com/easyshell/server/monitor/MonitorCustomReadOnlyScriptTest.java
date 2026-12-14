package com.easyshell.server.monitor;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.monitor.service.MonitorCustomReadOnlyScript;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MonitorCustomReadOnlyScriptTest {
    private static final String LOAD = "awk 'NR == 1 { print ($2 - $3) * 2 + $1 / 5 }' /proc/loadavg";
    private static final String MEMORY = "awk '$1 == \"Active(file):\" { print $2 / 1024 }' /proc/meminfo";
    private static final String UPTIME = "awk 'NR == 1 { print $1 / 3600 }' /proc/uptime";

    @TempDir Path fixtures;

    @Test
    void admissionRequiresTheExactCompiledShellAndStillUsesTheAwkRiskPolicy() {
        String script = MonitorCustomReadOnlyScript.compile(LOAD);
        assertThat(script).startsWith("awk '").doesNotContain("\n");
        assertThat(MonitorCustomReadOnlyScript.compile(LOAD)).isEqualTo(script);
        assertThat(MonitorCustomReadOnlyScript.accepts(script)).isTrue();
        assertThat(MonitorCustomReadOnlyScript.accepts(LOAD)).isFalse();
        assertThat(MonitorCustomReadOnlyScript.accepts(script + "\n")).isFalse();
        assertThat(MonitorCustomReadOnlyScript.accepts(script.replace("f2 - f3", "f2 + f3"))).isFalse();
        assertThat(MonitorCustomReadOnlyScript.accepts(script.replace("($2 - $3)", "($2 + $3)"))).isFalse();
        assertThat(MonitorCustomReadOnlyScript.accepts(script.replace("/proc/loadavg #", "/proc/uptime #"))).isFalse();

        AgenticConfigService config = mock(AgenticConfigService.class);
        CommandRiskEngine risk = new CommandRiskEngine(config);
        for (String source : List.of(LOAD, MEMORY, UPTIME)) {
            assertThat(risk.assessScript(MonitorCustomReadOnlyScript.compile(source)).getOverallRisk())
                    .isEqualTo(RiskLevel.LOW);
        }
        when(config.getStringList("ai.risk.high-commands", List.of())).thenReturn(List.of("awk"));
        assertThat(risk.assessScript(script).getOverallRisk()).isEqualTo(RiskLevel.HIGH);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void executesCustomLoadMemoryAndUptimeMetricsInTheAgentShell() throws Exception {
        assertThat(sample(LOAD, "/proc/loadavg", "5.25 2.25 1.50 1/244 12345\n"))
                .isEqualTo(new Result(0, "2.55\n"));
        assertThat(sample(MEMORY, "/proc/meminfo", """
                MemTotal:       16384000 kB
                Active(anon):    1048576 kB
                Active(file):       1536 kB
                Inactive(file):     1024 kB
                """)).isEqualTo(new Result(0, "1.5\n"));
        assertThat(sample(UPTIME, "/proc/uptime", "7200.00 3600.88\n"))
                .isEqualTo(new Result(0, "2\n"));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void missingMalformedDuplicateOrUndefinedValuesAreNotMeasurements() throws Exception {
        assertNoSample(sample(LOAD, "/proc/loadavg", "5.25 2.25\n"));
        assertNoSample(sample(LOAD, "/proc/loadavg", "5.25 NaN 1.50 1/244 12345\n"));
        assertNoSample(sample(MEMORY, "/proc/meminfo", "Active(anon): 1024 kB\n"));
        assertNoSample(sample(MEMORY, "/proc/meminfo", "Active(file): 1024 kB\nActive(file): 2048 kB\n"));
        assertNoSample(sample(load("1 / ($2 - $2)"), "/proc/loadavg", "5.25 2.25 1.50\n"));
        assertNoSample(sample(load("$1 / (1 / ($2 - $2))"), "/proc/loadavg", "5.25 2.25 1.50\n"));
        String hugeProduct = "$1" + " * 100000000000".repeat(10);
        assertNoSample(sample(load(hugeProduct), "/proc/loadavg", "5.25 2.25 1.50\n"));
        assertThat(sample(MEMORY, "/proc/meminfo", "Active(file): 0 kB\n")).isEqualTo(new Result(0, "0\n"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "awk 'NR == 1 { print $1 }' /proc/cpuinfo",
            "awk 'NR == 1 { print $1 }' /proc/loadavg /proc/uptime",
            "awk -f collector.awk /proc/loadavg",
            "gawk 'NR == 1 { print $1 }' /proc/loadavg",
            "awk 'NR == 1 { print $1 }' /proc/loadavg > output",
            "awk 'NR == 1 { print $1 }' /proc/loadavg\nawk 'NR == 1 { print $1 }' /proc/uptime",
            "awk 'NR == 1 { print $1 }' /proc/loadavg\r",
            "awk 'NR == 1 { print $1 }' /proc/loadavg\0",
            "awk\t'NR == 1 { print $1 }' /proc/loadavg",
            "awk 'NR == 1 { print $１ }' /proc/loadavg",
            "awk 'NR == 1 { print system($1) }' /proc/loadavg",
            "awk 'NR == 1 { print getline }' /proc/loadavg",
            "awk 'NR == 1 { print $1; print $2 }' /proc/loadavg",
            "awk 'NR == 1 { print $1 }' /proc/loadavg | awk",
            "awk 'NR == 1 { print $0 }' /proc/loadavg",
            "awk 'NR == 1 { print $4 }' /proc/loadavg",
            "awk 'NR == 1 { print $3 }' /proc/uptime",
            "awk 'NR == 1 { print $2 }' /proc/meminfo",
            "awk '$1 == \"MemFree:\" { print $1 }' /proc/meminfo",
            "awk '$1 == \"MemFree:\" { print $2 }' /proc/loadavg"
    })
    void rejectsUnapprovedShellSyntaxAndSources(String input) {
        assertRejected(input);
    }

    @Test
    void arithmeticIsFullyParsedAndBoundedAtAdmission() {
        assertThat(MonitorCustomReadOnlyScript.accepts(MonitorCustomReadOnlyScript.compile(
                load("(".repeat(8) + "$1" + ")".repeat(8) + "+1".repeat(15))))).isTrue();
        for (String expression : List.of("1 + 2", "$1+nan", "$1+1e3", "$1+0001", "$1+1.2.3",
                "$1++", "$1 $2", "$1/(2+3", "$1+1000000000000", "$1" + "+1".repeat(16),
                "(".repeat(9) + "$1" + ")".repeat(9), "$1" + " ".repeat(256))) {
            assertRejected(load(expression));
        }
    }

    private void assertRejected(String input) {
        assertThat(MonitorCustomReadOnlyScript.accepts(input)).isFalse();
        assertThatIllegalArgumentException().isThrownBy(() -> MonitorCustomReadOnlyScript.compile(input));
    }

    private void assertNoSample(Result result) {
        assertThat(result.exitCode()).isNotZero();
        assertThat(result.stdout()).isEmpty();
    }

    private String load(String expression) {
        return "awk 'NR == 1 { print " + expression + " }' /proc/loadavg";
    }

    private Result sample(String source, String procPath, String data) throws Exception {
        Path fixture = Files.writeString(fixtures.resolve("sample"), data);
        String compiled = MonitorCustomReadOnlyScript.compile(source);
        assertThat(MonitorCustomReadOnlyScript.accepts(compiled)).isTrue();
        // Substitute only the fixed input operand; run the compiled AWK with real /bin/sh and AWK.
        String testScript = compiled.replace(" " + procPath + " #", " \"$MONITOR_TEST_SAMPLE\" #");
        assertThat(testScript).isNotEqualTo(compiled);
        ProcessBuilder process = new ProcessBuilder("/bin/sh", "-c", testScript);
        process.environment().put("MONITOR_TEST_SAMPLE", fixture.toString());
        process.environment().put("LC_ALL", "C");
        Process running = process.start();
        try {
            assertThat(running.waitFor(5, TimeUnit.SECONDS)).isTrue();
            return new Result(running.exitValue(), new String(running.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            if (running.isAlive()) running.destroyForcibly();
        }
    }

    private record Result(int exitCode, String stdout) { }
}
