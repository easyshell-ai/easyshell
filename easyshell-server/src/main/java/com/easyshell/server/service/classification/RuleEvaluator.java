package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Template;
import com.easyshell.server.service.facts.HostFactsView;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.easyshell.server.service.classification.RuleModels.*;

public final class RuleEvaluator {
    private static final int MAX_DEPTH = 5;
    private static final int MAX_NODES = 40;
    private static final Evidence UNAVAILABLE = new Evidence(Decision.UNKNOWN, "EVIDENCE_UNAVAILABLE", null, null);
    private static final BigDecimal BYTES_PER_GIB = BigDecimal.valueOf(1L << 30);
    private static final BigDecimal MAX_GIB = BigDecimal.valueOf(Long.MAX_VALUE).divideToIntegralValue(BYTES_PER_GIB);

    private RuleEvaluator() {}

    public static void validate(RuleNode rule) {
        if (rule == null || rule.operator() == null) throw invalidRule();
        validate(rule, 1, 0);
        if (shellChecks(rule).size() > 4) throw invalidRule();
    }

    private static int validate(RuleNode node, int depth, int visited) {
        if (node == null || depth > MAX_DEPTH || visited >= MAX_NODES) throw invalidRule();
        visited++;
        if (node.operator() != null) {
            if (node.conditions() == null || node.conditions().isEmpty() || node.type() != null
                    || node.tagId() != null || node.shell() != null || node.fact() != null) {
                throw invalidRule();
            }
            for (RuleNode child : node.conditions()) visited = validate(child, depth + 1, visited);
        } else if (node.conditions() != null || node.type() == null
                || (node.type() == ConditionType.TAG ? node.tagId() == null || node.tagId() <= 0 : node.tagId() != null)
                || (node.type() == ConditionType.SHELL ? !validShell(node.shell()) : node.shell() != null)
                || !validFact(node.type(), node.fact())) {
            throw invalidRule();
        }
        return visited;
    }

    public static Evidence evaluate(RuleNode node, String agentId, long generation, HostFactsView facts,
                                    Set<Long> hostTags, Instant now) {
        return evaluate(node, agentId, generation, facts, hostTags, null, now);
    }

    static Evidence evaluate(RuleNode node, String agentId, long generation, HostFactsView facts,
                             Set<Long> hostTags, Collection<String> tagNames, Instant now) {
        return evaluate(node, agentId, generation, facts, hostTags, tagNames, now,
                shell -> new Evidence(Decision.UNKNOWN, "SHELL_NO_RESULT", "SHELL", null));
    }

    static Evidence evaluate(RuleNode node, String agentId, long generation, HostFactsView facts, Set<Long> hostTags,
                             Collection<String> tagNames, Instant now, Function<ShellCondition, Evidence> shellEvidence) {
        if (node.operator() == null) {
            return switch (node.type()) {
                case UBUNTU -> template(Template.UBUNTU, agentId, generation, facts, now);
                case MYSQL_SYSTEM_PACKAGE -> template(Template.MYSQL_SYSTEM_PACKAGE, agentId, generation, facts, now);
                case MYSQL_SYSTEMD_RUNNING -> running("SERVICES", "mysqlServerRunning", "SYSTEMD",
                        "MYSQL_SYSTEMD", agentId, generation, facts, now);
                case MYSQL_DOCKER_RUNNING -> running("CONTAINERS", "mysqlRunning", "DOCKER",
                        "MYSQL_DOCKER", agentId, generation, facts, now);
                case TAG -> hostTags == null ? UNAVAILABLE : hostTags.contains(node.tagId())
                        ? new Evidence(Decision.MATCH, "TAG_PRESENT", "TAG", null)
                        : new Evidence(Decision.MISS, "TAG_ABSENT", "TAG", null);
                case SHELL -> shellEvidence.apply(node.shell());
                case OPERATING_SYSTEM -> fact("OS", "distributionId", agentId, generation, facts, now,
                        value -> contains(value, node.fact().text()));
                case CPU_CORES -> fact("CAPACITY", "cpuCores", agentId, generation, facts, now,
                        value -> compare(value, node.fact(), BigDecimal.ONE));
                case RAM_TOTAL -> fact("CAPACITY", "ramBytes", agentId, generation, facts, now,
                        value -> compare(value, node.fact(), BYTES_PER_GIB));
                case DISK_TOTAL -> fact("CAPACITY", "diskBytes", agentId, generation, facts, now,
                        value -> compare(value, node.fact(), BYTES_PER_GIB));
                case SOFTWARE_TAG -> tagNames == null ? UNAVAILABLE : compared(
                        tagNames.stream().anyMatch(name -> contains(name, node.fact().text())), "TAG", null);
            };
        }

        Decision decisive = node.operator() == Operator.ALL ? Decision.MISS : Decision.MATCH;
        Evidence unknown = null;
        Evidence other = UNAVAILABLE;
        for (RuleNode child : node.conditions()) {
            Evidence evidence = evaluate(child, agentId, generation, facts, hostTags, tagNames, now, shellEvidence);
            if (evidence.decision() == decisive) return evidence;
            if (evidence.decision() == Decision.UNKNOWN) {
                if (unknown == null) unknown = evidence;
            } else {
                other = evidence;
            }
        }
        return unknown == null ? other : unknown;
    }

    static boolean validShell(ShellCondition shell) {
        return shell != null && shell.script() != null && !shell.script().isBlank()
                && shell.script().length() <= 8192 && shell.script().indexOf('\0') < 0
                && (shell.scriptName() == null || shell.scriptName().length() <= 128)
                && shell.comparison() != null && shell.expected() != null && shell.expected().length() <= 1024
                && (shell.comparison() != ShellComparison.CONTAINS && shell.comparison() != ShellComparison.NOT_CONTAINS
                        || !shell.expected().isEmpty());
    }

    private static boolean validFact(ConditionType type, FactCondition fact) {
        return switch (type) {
            case OPERATING_SYSTEM, SOFTWARE_TAG -> fact != null && fact.text() != null && !fact.text().isBlank()
                    && fact.text().length() <= 64 && fact.text().chars().noneMatch(Character::isISOControl)
                    && fact.amount() == null && fact.comparison() == null;
            case CPU_CORES, RAM_TOTAL, DISK_TOTAL -> fact != null && fact.text() == null && fact.comparison() != null
                    && validAmount(type, fact.amount());
            default -> fact == null;
        };
    }

    private static boolean validAmount(ConditionType type, BigDecimal amount) {
        if (amount == null || amount.signum() <= 0 || amount.scale() < -10 || amount.scale() > 3) return false;
        return type == ConditionType.CPU_CORES
                ? amount.stripTrailingZeros().scale() <= 0 && amount.compareTo(BigDecimal.valueOf(1_048_576)) <= 0
                : amount.compareTo(MAX_GIB) <= 0;
    }

    static Set<ShellCondition> shellChecks(RuleNode rule) {
        Set<ShellCondition> checks = new LinkedHashSet<>();
        leaves(rule, node -> {
            if (node.type() == ConditionType.SHELL) checks.add(node.shell());
        });
        return checks;
    }

    public static Set<Long> tagIds(RuleNode rule) {
        Set<Long> tags = new HashSet<>();
        leaves(rule, node -> {
            if (node.type() == ConditionType.TAG) tags.add(node.tagId());
        });
        return tags;
    }

    public static Set<String> requiredSections(RuleNode rule) {
        Set<String> sections = new HashSet<>();
        leaves(rule, node -> {
            switch (node.type()) {
                case UBUNTU, OPERATING_SYSTEM -> sections.add("OS");
                case CPU_CORES, RAM_TOTAL, DISK_TOTAL -> sections.add("CAPACITY");
                case MYSQL_SYSTEM_PACKAGE -> sections.add("PACKAGES");
                case MYSQL_SYSTEMD_RUNNING -> sections.add("SERVICES");
                case MYSQL_DOCKER_RUNNING -> sections.add("CONTAINERS");
                case TAG, SOFTWARE_TAG, SHELL -> { }
            }
        });
        return sections;
    }

    static boolean readsTagNames(RuleNode rule) {
        return rule.operator() == null ? rule.type() == ConditionType.SOFTWARE_TAG
                : rule.conditions().stream().anyMatch(RuleEvaluator::readsTagNames);
    }

    private static void leaves(RuleNode node, Consumer<RuleNode> operation) {
        if (node.operator() == null) {
            operation.accept(node);
        } else {
            for (RuleNode child : node.conditions()) leaves(child, operation);
        }
    }

    private static Evidence template(Template template, String agentId, long generation, HostFactsView view, Instant now) {
        var evidence = PreviewEvidence.evaluate(template, agentId, generation, view, now);
        return new Evidence(evidence.decision(), evidence.reason().name(),
                evidence.source() == null ? null : evidence.source().name(), evidence.observedAt());
    }

    private static Evidence running(String code, String key, String source, String reason, String agentId,
                                    long generation, HostFactsView view, Instant now) {
        HostFactsView.Section section = section(code, agentId, generation, view);
        if (section == null) return UNAVAILABLE;
        if ("UNSUPPORTED".equals(section.state())) return new Evidence(Decision.UNKNOWN, "SOURCE_UNSUPPORTED", null, null);
        Instant observed = section.observedAt();
        if (observed == null || observed.isAfter(now)) return UNAVAILABLE;
        if ("STALE".equals(section.state())) return new Evidence(Decision.UNKNOWN, "EVIDENCE_STALE", source, observed);
        if (!"COMPLETE".equals(section.state()) || section.facts() == null) return UNAVAILABLE;
        String value = section.facts().get(key);
        if ("true".equals(value)) return new Evidence(Decision.MATCH, reason + "_RUNNING", source, observed);
        if ("false".equals(value)) return new Evidence(Decision.MISS, reason + "_NOT_RUNNING", source, observed);
        return UNAVAILABLE;
    }

    private static HostFactsView.Section section(String code, String agentId, long generation, HostFactsView view) {
        if (generation <= 0 || view == null || !agentId.equals(view.agentId()) || generation != view.generation()
                || view.sections() == null) return null;
        HostFactsView.Section section = null;
        for (var candidate : view.sections()) {
            if (candidate == null || !code.equals(candidate.code())) continue;
            if (section != null) return null;
            section = candidate;
        }
        return section;
    }

    private static Evidence fact(String source, String key, String agentId, long generation, HostFactsView view,
                                 Instant now, Function<String, Boolean> test) {
        var section = section(source, agentId, generation, view);
        if (section == null) return UNAVAILABLE;
        if ("UNSUPPORTED".equals(section.state())) return new Evidence(Decision.UNKNOWN, "SOURCE_UNSUPPORTED", null, null);
        var observed = section.observedAt();
        if (observed == null || observed.isAfter(now)) return UNAVAILABLE;
        if ("STALE".equals(section.state())) return new Evidence(Decision.UNKNOWN, "EVIDENCE_STALE", source, observed);
        if (!"COMPLETE".equals(section.state()) || section.facts() == null) return UNAVAILABLE;
        String value = section.facts().get(key);
        Boolean match = value == null || value.isBlank() ? null : test.apply(value);
        return match == null ? UNAVAILABLE : compared(match, source, observed);
    }

    private static Boolean compare(String value, FactCondition condition, BigDecimal scale) {
        long measured;
        try {
            measured = Long.parseLong(value);
        } catch (NumberFormatException invalid) {
            return null;
        }
        if (measured <= 0) return null;
        int order = BigDecimal.valueOf(measured).compareTo(condition.amount().multiply(scale));
        return switch (condition.comparison()) {
            case AT_LEAST -> order >= 0;
            case AT_MOST -> order <= 0;
            case EQUALS -> order == 0;
        };
    }

    private static boolean contains(String value, String search) {
        return value.toLowerCase(Locale.ROOT).contains(search.toLowerCase(Locale.ROOT));
    }

    private static Evidence compared(boolean match, String source, Instant observed) {
        return new Evidence(match ? Decision.MATCH : Decision.MISS,
                match ? "CONDITION_MATCHED" : "CONDITION_NOT_MATCHED", source, observed);
    }

    private static BusinessException invalidRule() {
        return new BusinessException(400, "Invalid rule conditions");
    }
}
