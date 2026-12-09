package com.easyshell.server.service.classification;

import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import com.easyshell.server.service.facts.HostFactsView;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.easyshell.server.service.classification.RuleModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RuleEvaluatorTest {
    private static final Instant NOW = Instant.parse("2026-12-08T08:00:00Z");

    @Test
    void evaluatesFiveConditionsAndDoesNotUseV1SystemdAsRunningEvidence() {
        HostFactsView old = proof(Map.of("mysqlUnitState", "running"), true, "COMPLETE");
        assertThat(evaluate(leaf(ConditionType.UBUNTU), old, Set.of())).isEqualTo(Decision.MATCH);
        assertThat(evaluate(leaf(ConditionType.MYSQL_SYSTEM_PACKAGE), old, Set.of())).isEqualTo(Decision.MATCH);
        assertThat(evaluate(leaf(ConditionType.MYSQL_SYSTEMD_RUNNING), old, Set.of())).isEqualTo(Decision.UNKNOWN);
        assertThat(evaluate(leaf(ConditionType.MYSQL_DOCKER_RUNNING), old, Set.of())).isEqualTo(Decision.MATCH);
        HostFactsView verified = proof(Map.of("mysqlServerRunning", "false"), true, "COMPLETE");
        assertThat(evaluate(leaf(ConditionType.MYSQL_SYSTEMD_RUNNING), verified, Set.of())).isEqualTo(Decision.MISS);
        assertThat(evaluate(leaf(ConditionType.MYSQL_DOCKER_RUNNING),
                proof(Map.of(), false, "PARTIAL"), Set.of())).isEqualTo(Decision.UNKNOWN);
        assertThat(evaluate(new RuleNode(null, null, ConditionType.TAG, 1L), verified, Set.of(1L)))
                .isEqualTo(Decision.MATCH);
    }

    @Test
    void evaluatesNamedTagsAndEachCapacityOnlyFromAvailableEvidence() {
        Instant observed = NOW.minusSeconds(1);
        var view = new HostFactsView("host", 1, null, List.of(
                new HostFactsView.Section("OS", "COMPLETE", observed, observed, null, Map.of("distributionId", "debian")),
                new HostFactsView.Section("CAPACITY", "COMPLETE", observed, observed, null,
                        Map.of("cpuCores", "8", "ramBytes", "9126805504", "diskBytes", "0"))));
        var os = fact(ConditionType.OPERATING_SYSTEM, new FactCondition("Debian", null, null));
        var cpu = fact(ConditionType.CPU_CORES, new FactCondition(null, NumericComparison.AT_LEAST, BigDecimal.valueOf(8)));
        var ram = fact(ConditionType.RAM_TOTAL, new FactCondition(null, NumericComparison.EQUALS, new BigDecimal("8.5")));
        var disk = fact(ConditionType.DISK_TOTAL, new FactCondition(null, NumericComparison.AT_MOST, BigDecimal.TEN));
        var tag = fact(ConditionType.SOFTWARE_TAG, new FactCondition("postGREsql", null, null));
        for (var condition : List.of(os, cpu, ram, disk, tag)) {
            RuleEvaluator.validate(new RuleNode(Operator.ALL, List.of(condition), null, null));
        }
        assertThat(evaluate(os, view, Set.of())).isEqualTo(Decision.MATCH);
        assertThat(evaluate(cpu, view, Set.of())).isEqualTo(Decision.MATCH);
        assertThat(evaluate(ram, view, Set.of())).isEqualTo(Decision.MATCH);
        assertThat(evaluate(disk, view, Set.of())).isEqualTo(Decision.UNKNOWN);
        assertThat(evaluate(disk, proof(Map.of(), false, "COMPLETE"), Set.of())).isEqualTo(Decision.UNKNOWN);
        assertThat(RuleEvaluator.evaluate(tag, "host", 1, null, Set.of(), Set.of("PostgreSQL installed"), NOW).decision())
                .isEqualTo(Decision.MATCH);
        assertThat(RuleEvaluator.evaluate(tag, "host", 1, null, Set.of(), Set.of(), NOW).decision())
                .isEqualTo(Decision.MISS);
        assertThat(evaluate(tag, view, Set.of())).isEqualTo(Decision.UNKNOWN);
        assertThat(evaluate(cpu, new HostFactsView("host", 2, null, view.sections()), Set.of())).isEqualTo(Decision.UNKNOWN);
        assertThat(evaluate(cpu, new HostFactsView("host", 1, null, List.of(new HostFactsView.Section(
                "CAPACITY", "STALE", observed, observed, null, Map.of("cpuCores", "8")))), Set.of())).isEqualTo(Decision.UNKNOWN);
        var invalid = fact(ConditionType.CPU_CORES, new FactCondition(null, NumericComparison.EQUALS, new BigDecimal("1.5")));
        assertThatThrownBy(() -> RuleEvaluator.validate(new RuleNode(Operator.ALL, List.of(invalid), null, null)))
                .hasMessage("Invalid rule conditions");
    }

    @Test
    void allAndAnyLetOnlyDecisiveEvidenceDominateUnknown() {
        HostFactsView unavailable = proof(Map.of(), false, "UNSUPPORTED");
        var unknown = leaf(ConditionType.MYSQL_SYSTEMD_RUNNING);
        var tag = new RuleNode(null, null, ConditionType.TAG, 1L);
        var all = new RuleNode(Operator.ALL, List.of(unknown, tag), null, null);
        var any = new RuleNode(Operator.ANY, List.of(unknown, tag), null, null);
        assertThat(evaluate(all, unavailable, Set.of(1L))).isEqualTo(Decision.UNKNOWN);
        assertThat(evaluate(all, unavailable, Set.of())).isEqualTo(Decision.MISS);
        assertThat(evaluate(any, unavailable, Set.of(1L))).isEqualTo(Decision.MATCH);
        assertThat(evaluate(any, unavailable, Set.of())).isEqualTo(Decision.UNKNOWN);
        assertThat(RuleEvaluator.requiredSections(all)).containsExactly("SERVICES");
        assertThat(RuleEvaluator.tagIds(all)).containsExactly(1L);
    }

    @Test
    void usesOneWallClockSlotEvenAcrossDstAndIsoSunday() {
        Schedule daily = new Schedule(Frequency.DAILY, "02:30", null, "Europe/Berlin");
        assertThat(RuleSchedule.nextAfter(daily, Instant.parse("2026-03-29T00:00:00Z")))
                .isEqualTo(Instant.parse("2026-03-30T00:30:00Z"));
        assertThat(RuleSchedule.nextAfter(daily, Instant.parse("2026-10-24T22:00:00Z")))
                .isEqualTo(Instant.parse("2026-10-25T00:30:00Z"));
        assertThat(RuleSchedule.nextAfter(daily, Instant.parse("2026-10-25T01:10:00Z")))
                .isEqualTo(Instant.parse("2026-10-26T01:30:00Z"));
        assertThat(RuleSchedule.nextAfter(new Schedule(Frequency.WEEKLY, "02:30", 7, "UTC"), NOW))
                .isEqualTo(Instant.parse("2026-12-13T02:30:00Z"));
    }

    private static Decision evaluate(RuleNode rule, HostFactsView facts, Set<Long> tags) {
        return RuleEvaluator.evaluate(rule, "host", 1, facts, tags, NOW).decision();
    }

    private static RuleNode leaf(ConditionType condition) {
        return new RuleNode(null, null, condition, null);
    }

    private static RuleNode fact(ConditionType condition, FactCondition fact) {
        return new RuleNode(null, null, condition, null, null, fact);
    }

    private static HostFactsView proof(Map<String, String> service, boolean running, String containerState) {
        Instant observed = NOW.minusSeconds(1);
        return new HostFactsView("host", 1, null, List.of(
                new HostFactsView.Section("OS", "COMPLETE", observed, observed, null, Map.of("distributionId", "ubuntu")),
                new HostFactsView.Section("PACKAGES", "COMPLETE", observed, observed, null, Map.of("mysqlServerInstalled", "true")),
                new HostFactsView.Section("SERVICES", "COMPLETE", observed, observed, null, service),
                new HostFactsView.Section("CONTAINERS", containerState, observed, observed, null,
                        Map.of("mysqlRunning", Boolean.toString(running)))));
    }
}
