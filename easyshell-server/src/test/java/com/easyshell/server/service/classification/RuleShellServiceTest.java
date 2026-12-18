package com.easyshell.server.service.classification;

import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static com.easyshell.server.service.classification.RuleModels.*;
import static org.assertj.core.api.Assertions.assertThat;

class RuleShellServiceTest {
    private static final Instant START = Instant.parse("2026-12-08T10:02:00Z");
    private static final Instant RECEIVED = START.plusSeconds(2);
    private static final Instant DEADLINE = START.plusSeconds(35);
    private static final String SCRIPT = "echo ready";

    @Test
    void completeOutputUsesCaseSensitiveComparisonsWithSurroundingWhitespaceRemoved() {
        assertDecision(ShellComparison.EQUALS, "ready", "  ready\n", Decision.MATCH);
        assertDecision(ShellComparison.NOT_EQUALS, "ready", "  ready\n", Decision.MISS);
        assertDecision(ShellComparison.EQUALS, "Ready", "ready", Decision.MISS);
        assertDecision(ShellComparison.CONTAINS, "ready", "service ready\n", Decision.MATCH);
        assertDecision(ShellComparison.NOT_CONTAINS, "ready", "service down", Decision.MATCH);
        assertDecision(ShellComparison.EQUALS, "", "", Decision.MATCH);
        assertDecision(ShellComparison.EQUALS, "***", "***", Decision.MATCH);
        assertDecision(ShellComparison.CONTAINS, "***", "safe ***", Decision.MATCH);
        assertDecision(ShellComparison.NOT_CONTAINS, "ready", "[AGENT] Output exceeded limit", Decision.MATCH);
        assertDecision(ShellComparison.EQUALS, "[SYSTEM] Output exceeded limit", "[SYSTEM] Output exceeded limit", Decision.MATCH);
    }

    @Test
    void incompleteFailedOrLateRunsCannotMatchNegativeConditions() {
        var check = new ShellCondition(SCRIPT, null, ShellComparison.NOT_CONTAINS, "ready");
        for (var run : new RuleShellService.Run[] {
                run(2, 0, null, RECEIVED, SCRIPT),
                run(2, 0, "x".repeat(8193), RECEIVED, SCRIPT),
                run(2, 1, "not there", RECEIVED, SCRIPT),
                run(2, 0, " ", DEADLINE.plusSeconds(1), SCRIPT),
                run(2, 0, " ", RECEIVED, "echo different"),
                run(3, 1, "not there", RECEIVED, SCRIPT)
        }) {
            var result = RuleShellService.result(run, check, DEADLINE.plusSeconds(2));
            assertThat(result.evidence().decision()).isEqualTo(Decision.UNKNOWN);
            assertThat(result.output()).isNull();
        }
    }

    @Test
    void everyComparisonRequiresExplicitCompleteCoverage() {
        for (String coverage : new String[]{null, "MISSING", "TRUNCATED", "complete", "COMPLETE ", "UNKNOWN"}) {
            var run = new RuleShellService.Run("test", 1, "digest", null, DEADLINE, START, RECEIVED,
                    2, 0, coverage, "ordinary", SCRIPT);
            for (var comparison : ShellComparison.values()) {
                var check = new ShellCondition(SCRIPT, null, comparison, "ready");
                var result = RuleShellService.result(run, check, RECEIVED);
                assertThat(result.evidence().decision()).isEqualTo(Decision.UNKNOWN);
                assertThat(result.evidence().reason()).isEqualTo("SHELL_OUTPUT_UNAVAILABLE");
                assertThat(result.output()).isNull();
                assertThat(result.pending()).isFalse();
            }
        }
    }

    private static void assertDecision(ShellComparison comparison, String expected, String output, Decision decision) {
        var result = RuleShellService.result(run(2, 0, output, RECEIVED, SCRIPT),
                new ShellCondition(SCRIPT, null, comparison, expected), RECEIVED.plusSeconds(1));
        assertThat(result.evidence().decision()).isEqualTo(decision);
    }

    private static RuleShellService.Run run(int status, int exit, String output, Instant received, String script) {
        return new RuleShellService.Run("test", 1, "digest", null, DEADLINE, START, received, status, exit,
                "COMPLETE", output, script);
    }
}
