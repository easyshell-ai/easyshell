package com.easyshell.server.service.classification;

import com.easyshell.server.common.time.ScheduleCalendar.Overlap;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class RuleModels {
    private RuleModels() {}

    public enum RuleStatus { ENABLED, PAUSED, NEEDS_ATTENTION }
    public enum BatchStatus { QUEUED, SYNCING, APPLYING, APPLIED, FAILED, SUPERSEDED, CANCELLED }
    public enum Trigger { PUBLISH, SCHEDULE, MANUAL, RETRY }
    public enum Frequency { DAILY, WEEKLY }
    public enum Execution { KEEP, TAKE_OVER }
    public enum Operator { ALL, ANY }
    public enum ConditionType {
        UBUNTU, MYSQL_SYSTEM_PACKAGE, MYSQL_SYSTEMD_RUNNING, MYSQL_DOCKER_RUNNING, TAG, SHELL,
        OPERATING_SYSTEM, CPU_CORES, RAM_TOTAL, DISK_TOTAL, SOFTWARE_TAG
    }
    public enum ShellComparison { EQUALS, NOT_EQUALS, CONTAINS, NOT_CONTAINS }
    public enum NumericComparison { AT_LEAST, AT_MOST, EQUALS }
    public enum Impact { ADD, REMOVE, RETAIN, UNKNOWN }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RuleNode(Operator operator, List<RuleNode> conditions, ConditionType type, Long tagId,
                           ShellCondition shell, FactCondition fact) {
        public RuleNode(Operator operator, List<RuleNode> conditions, ConditionType type, Long tagId, ShellCondition shell) {
            this(operator, conditions, type, tagId, shell, null);
        }

        public RuleNode(Operator operator, List<RuleNode> conditions, ConditionType type, Long tagId) {
            this(operator, conditions, type, tagId, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FactCondition(String text, NumericComparison comparison, BigDecimal amount) {}
    public record ShellCondition(String script, String scriptName, ShellComparison comparison, String expected) {}
    public record ShellTest(String requestId, String agentId, long generation, ShellCondition shell) {}
    public record ShellTestResult(String id, boolean pending, String output, Evidence evidence) {}
    public record TemplateDraft(String name, RuleNode rule) {}
    public record SavedTemplate(String id, String name, RuleNode rule) {}

    public record Schedule(Frequency frequency, String time, Integer dayOfWeek, String zone,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Overlap overlapPolicy) {
        public Schedule(Frequency frequency, String time, Integer dayOfWeek, String zone) {
            this(frequency, time, dayOfWeek, zone, null);
        }
    }

    public record DraftField(String key, Long id, String label, String type, List<String> options,
                             Boolean required, Integer sortOrder) {}

    public record Draft(String name, String description, RuleNode rule, Schedule schedule,
                        Map<String, Object> autoAddFieldValues, Long baseRuleVersion, Execution execution,
                        List<DraftField> customFields) {}

    public record Current(long clusterId, long ruleVersion, long executorId, RuleStatus status,
                          String reason, long pauseEpoch, Instant nextRefreshAt) {}

    public record Version(long clusterId, long ruleVersion, String name, String description, RuleNode rule,
                          Schedule schedule, Map<String, Object> autoAddFieldValues, long createdBy,
                          Instant createdAt, boolean storedFactsOnly) {
        public Version(long clusterId, long ruleVersion, String name, String description, RuleNode rule,
                       Schedule schedule, Map<String, Object> autoAddFieldValues, long createdBy, Instant createdAt) {
            this(clusterId, ruleVersion, name, description, rule, schedule, autoAddFieldValues, createdBy, createdAt, false);
        }
    }

    public record Summary(String type, RuleStatus status, Schedule schedule, Instant nextRefreshAt, String reason) {}

    public record Counts(int add, int remove, int retain, int unknown) {}

    public record Evidence(Decision decision, String reason, String source, Instant observedAt) {}

    public record HostResult(String agentId, String hostname, long generation, boolean member, boolean fixed,
                             Decision decision, Impact impact, String reason, String source, Instant observedAt) {}

    public record Target(long batchId, String agentId, long generation, String hostname, Long runId,
                         boolean memberBefore, boolean pinned, Decision decision, Impact impact, String reason,
                         String source, Instant observedAt, String evidenceJson) {}

    public record Batch(long id, long clusterId, long ruleVersion, long pauseEpoch, long executorId, Trigger trigger,
                        BatchStatus status, String reason, Instant queuedAt, Instant scheduledFor, Long retryOfBatchId,
                        Long requestedBy, String leaseToken, Instant leaseUntil, Instant deadlineAt, Instant finishedAt,
                        Long membershipRevision, Counts counts) {}

    public record BatchView(long id, long ruleVersion, Trigger trigger, BatchStatus status, String reason,
                            Instant queuedAt, Instant finishedAt, Counts counts, Long retryOfBatchId,
                            Long membershipRevision) {
        public static BatchView from(Batch batch) {
            if (batch == null) return null;
            return new BatchView(batch.id(), batch.ruleVersion(), batch.trigger(), batch.status(), batch.reason(),
                    batch.queuedAt(), batch.finishedAt(), batch.status() == BatchStatus.APPLIED ? batch.counts() : null,
                    batch.retryOfBatchId(), batch.membershipRevision());
        }
    }

    public record Overview(long clusterId, String name, String description, RuleNode rule, long ruleVersion,
                           long executorId, RuleStatus status, String reason, Schedule schedule,
                           Map<String, Object> autoAddFieldValues, long membershipRevision, Instant nextRefreshAt,
                           BatchView activeBatch, BatchView latestSuccessfulBatch, List<String> pinnedAgentIds) {}

    public record Reference(String type, String id, String name) {}
    public record TaskReferences(boolean complete, List<Reference> items) {}

    public record Published(long clusterId, long ruleVersion, long batchId) {}
    public record Confirm(String previewId, com.easyshell.server.model.dto.InventoryAppearance appearance) {}
    public record BatchId(long batchId) {}
    public record PinRequest(Long expectedGeneration, Map<String, Object> customFieldValues) {}

    public record Preview(String previewId, Instant expiresAt, Instant evaluatedAt, Counts counts,
                          long membershipRevision, Instant nextRefreshAt, TaskReferences taskReferences) {}

    public record StoredPreview(Long clusterId, long actorId, Draft draft, String fingerprint, String scopeFingerprint,
                                Preview view, Published result, boolean aiOnly) {}

    /** AI reads never carry member IDs, custom field values, or any fragment of a Shell rule. */
    public record AiRule(long clusterId, String name, String description, long ruleVersion, long executorId,
                         RuleStatus status, Schedule schedule, int visibleMembers, boolean hasShell, RuleNode rule) {}

    public record AiPreview(Preview preview, Draft draft, long executorId, String currentName) {}

    public record AiDeletion(long actorId, AiRule rule, long membershipRevision, long pauseEpoch,
                             TaskReferences taskReferences) {}

    public record Page<T>(List<T> items, int page, int size, long total) {}
}
