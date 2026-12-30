package com.easyshell.server.ai.ops;

import com.easyshell.server.monitor.service.MonitorProbeService.Summary;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;
import java.util.List;

/** The monitor list deliberately has no entity or raw execution payload in its object graph. */
public final class MonitorViews {
    private MonitorViews() {}

    public record Page(List<Row> items, long total, int page, int size, Summary summary, List<PlanChoice> plans) {}
    public record Children(List<RuleView> items, long total, int page, int size) {}
    public record PlanTriggers(PlanChoice plan, List<Row> items) {}
    public record PlanChoice(long id, String name, boolean enabled, boolean wakeEnabled, long wakeVersion) {}

    public record Row(ProbeSummary probe, List<TrendBucket> points, List<RuleView> rules, long ruleCount,
                      long planCount, String status, @JsonInclude(JsonInclude.Include.NON_NULL) String targetName,
                      boolean firing, boolean shellAllowed, LocalDateTime sampleAt, boolean trusted,
                      boolean canEdit, boolean canRun, boolean canRetire, boolean canAddRule,
                      @JsonInclude(JsonInclude.Include.NON_NULL) Integer expected,
                      @JsonInclude(JsonInclude.Include.NON_NULL) Integer covered,
                      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<TrendBucket> ruleReadings) {}

    public record ProbeSummary(long id, String name, String kind, boolean enabled, String target,
                               int intervalSeconds, int timeoutSeconds, LocalDateTime lastRunAt, String lastStatus,
                               String alertState, boolean managed, long version, long collectionRevision,
                               String resultContractJson, String targetAgentId, Long targetGeneration,
                               boolean retentionEnabled, int retentionDays,
                               @JsonInclude(JsonInclude.Include.NON_NULL) String aggregation) {}

    public record TrendBucket(String metricKey, double value, String unit, LocalDateTime recordedAt) {}

    public record RuleView(@JsonInclude(JsonInclude.Include.ALWAYS) Long id, long version,
                           @JsonInclude(JsonInclude.Include.ALWAYS) Long legacyRuleId, String source, String name,
                           String metric, String unit, String comparator, double threshold, int consecutive,
                           Double recoveryThreshold, int recoveryConsecutive, boolean enabled, boolean firing,
                           boolean eligible, String reason, LocalDateTime lastFiredAt,
                           List<SubscriptionView> subscriptions, boolean canEdit, boolean recovering,
                           Long legacyProbeId, Integer windowSeconds) {}

    public record SubscriptionView(@JsonInclude(JsonInclude.Include.ALWAYS) Long id, long version,
                                   Long planId, String planName, String destination, boolean enabled,
                                   boolean eligible, String reason, Long incidentId, boolean canEdit) {}
}
