package com.easyshell.server.ai.ops;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public final class AiOpsModels {
    private AiOpsModels() {}

    public record PlanInput(String name, String objective, String targetType, List<String> targetIds,
                            List<Long> probeIds, Boolean enabled, Boolean notifyCompleted, List<String> notifyChannels,
                            String provider, String model, List<NetworkBinding> networkProbes, List<String> networkTargets,
                            Boolean autoConfigure, List<String> autoApproveLevels, String reasoningEffort,
                            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> incidentScriptLevels) {
        public PlanInput(String name, String objective, String targetType, List<String> targetIds,
                         List<Long> probeIds, Boolean enabled, Boolean notifyCompleted, List<String> notifyChannels,
                         String provider, String model, List<NetworkBinding> networkProbes, List<String> networkTargets,
                         Boolean autoConfigure, List<String> autoApproveLevels, String reasoningEffort) {
            this(name, objective, targetType, targetIds, probeIds, enabled, notifyCompleted, notifyChannels,
                    provider, model, networkProbes, networkTargets, autoConfigure, autoApproveLevels, reasoningEffort, null);
        }

        public PlanInput(String name, String objective, String targetType, List<String> targetIds,
                         List<Long> probeIds, Boolean enabled, Boolean notifyCompleted, List<String> notifyChannels,
                         String provider, String model, List<NetworkBinding> networkProbes, List<String> networkTargets,
                         Boolean autoConfigure, List<String> autoApproveLevels) {
            this(name, objective, targetType, targetIds, probeIds, enabled, notifyCompleted, notifyChannels,
                    provider, model, networkProbes, networkTargets, autoConfigure, autoApproveLevels, null);
        }

        public PlanInput(String name, String objective, String targetType, List<String> targetIds,
                         List<Long> probeIds, Boolean enabled, Boolean notifyCompleted, List<String> notifyChannels,
                         String provider, String model, List<NetworkBinding> networkProbes, List<String> networkTargets,
                         Boolean autoConfigure) {
            this(name, objective, targetType, targetIds, probeIds, enabled, notifyCompleted, notifyChannels,
                    provider, model, networkProbes, networkTargets, autoConfigure, null);
        }

        PlanInput withApprovals(List<String> levels) {
            return withApprovals(levels, levels);
        }

        PlanInput withApprovals(List<String> levels, List<String> scripts) {
            return new PlanInput(name, objective, targetType, targetIds, probeIds, enabled, notifyCompleted,
                    notifyChannels, provider, model, networkProbes, networkTargets, autoConfigure, levels, reasoningEffort, scripts);
        }

        List<String> scriptLevels() {
            return incidentScriptLevels == null ? List.of() : incidentScriptLevels;
        }

        List<String> approvalLevels() {
            return autoApproveLevels == null ? List.of() : autoApproveLevels;
        }

        public PlanInput(String name, String objective, String targetType, List<String> targetIds,
                         List<Long> probeIds, Boolean enabled, Boolean notifyCompleted, List<String> notifyChannels,
                         String provider, String model, List<NetworkBinding> networkProbes, List<String> networkTargets) {
            this(name, objective, targetType, targetIds, probeIds, enabled, notifyCompleted, notifyChannels,
                    provider, model, networkProbes, networkTargets, null);
        }

        public PlanInput(String name, String objective, String targetType, List<String> targetIds,
                         List<Long> probeIds, Boolean enabled, Boolean notifyCompleted, List<String> notifyChannels,
                         String provider, String model, List<NetworkBinding> networkProbes) {
            this(name, objective, targetType, targetIds, probeIds, enabled, notifyCompleted, notifyChannels,
                    provider, model, networkProbes, null);
        }

        boolean usesAutomaticSetup() { return !Boolean.FALSE.equals(autoConfigure); }

        PlanInput withEnabled(boolean value) {
            return new PlanInput(name, objective, targetType, targetIds, probeIds, value, notifyCompleted,
                    notifyChannels, provider, model, networkProbes, networkTargets, autoConfigure, autoApproveLevels,
                    reasoningEffort, incidentScriptLevels);
        }
    }

    public record PlanRevision(long id, long version, long wakeVersion, long approvalRevision) {}
    public record PlanSwitch(Boolean enabled, List<PlanRevision> plans) {}

    public record NetworkBinding(Long probeId, String agentId) {}

    public record Plan(long id, long actorId, long version, String name, String objective, String targetType,
                       List<String> targetIds, List<Long> probeIds, boolean enabled, boolean notifyCompleted,
                       List<String> notifyChannels, String provider, String model, List<NetworkBinding> networkProbes,
                       List<String> networkTargets,
                       boolean deleted, String initializationSessionId, String status, String lastError,
                       Start configuration, LocalDateTime createdAt, LocalDateTime updatedAt, boolean autoConfigure,
                       List<String> autoApproveLevels, long firingIncidents, String reasoningEffort,
                       boolean wakeEnabled, long wakeVersion, long approvalRevision, Long submittedVersion,
                       List<String> incidentScriptLevels, @JsonInclude(JsonInclude.Include.NON_NULL) IncidentSummary latestIncident) {}

    /** Monitoring counts instances at plan.version; the original setup belongs to plan.submittedVersion. */
    public record PlanSubmission(@JsonUnwrapped Plan plan, @JsonInclude(JsonInclude.Include.ALWAYS) Monitoring monitoring) {}

    public record Monitoring(long activeRules, long sampledRules) {}

    public record ApprovalSettings(long version, List<String> levels, Long approvalRevision, List<String> incidentScriptLevels) {
        public ApprovalSettings(long version, List<String> levels, Long approvalRevision) {
            this(version, levels, approvalRevision, levels);
        }
    }
    public record IncidentSummary(long id, long planId, String sessionId, LocalDateTime startedAt, String status,
                                  String investigationStatus, String repairStatus, LocalDateTime verificationDeadline,
                                   LocalDateTime observedAt, double value, String unit, String comparator, double threshold,
                                   String followUpStatus, boolean sessionDeleted) {}
    public record IncidentPolicy(String sessionId, long planId, ApprovalSettings approvals, IncidentSummary incident,
                                 boolean planDeleted) {}

    public record PlanMonitor(long probeId, String name, String kind, String target, boolean enabled, boolean owned,
                              int intervalSeconds, String alertJson, String configJson,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Boolean triggerEligible) {
        PlanMonitor withTriggerEligibility(Boolean eligible) {
            return new PlanMonitor(probeId, name, kind, target, enabled, owned, intervalSeconds, alertJson, configJson, eligible);
        }
    }

    public record NativeMonitorInput(String name, String kind, String target, String metric, String comparator,
                                     Double threshold, Integer intervalSeconds, Integer timeoutSeconds, String reason) {
        @JsonAnySetter
        public void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("Unsupported native monitor field: " + name);
        }
    }

    public record NativeMonitor(PlanMonitor monitor, long probeVersion, boolean locked, boolean retired,
                                MonitorSample sample, boolean trialPassed, List<NativeMonitorChange> changes) {}

    public record MonitorSample(long probeId, long probeVersion, long runId, String status, boolean trusted,
                                LocalDateTime observedAt, String errorCode, JsonNode metrics) {}

    public record NativeMonitorChange(long version, long probeVersion, String action, long actorId,
                                      String sourceSessionId, String reason, NativeMonitorInput definition,
                                      MonitorSample trial, LocalDateTime changedAt) {}

    public record NativeTrial(long probeId, long probeVersion, String status) {}

    public record Start(String sessionId, String runId, String status, String error) {}

    public record ConfigurationSession(long planId, String planName, boolean planDeleted, String objective,
                                       Start configuration, ApprovalSettings approvals) {}

    public record RuleInput(String name, String collector, String comparator, Double threshold, Integer intervalSeconds,
                            Integer timeoutSeconds, Boolean enabled, String reason, String agentId, Long relatedRuleId,
                            String scriptContent, String metricUnit) {
        public RuleInput(String name, String collector, String comparator, Double threshold, Integer intervalSeconds,
                         Integer timeoutSeconds, Boolean enabled, String reason, String agentId, Long relatedRuleId) {
            this(name, collector, comparator, threshold, intervalSeconds, timeoutSeconds, enabled, reason, agentId,
                    relatedRuleId, null, null);
        }

        public RuleInput(String name, String collector, String comparator, Double threshold, Integer intervalSeconds,
                         Integer timeoutSeconds, Boolean enabled, String reason, String agentId) {
            this(name, collector, comparator, threshold, intervalSeconds, timeoutSeconds, enabled, reason, agentId, null);
        }
    }

    public record Rule(long id, long planId, long version, String name, String collector, String unit, String comparator,
                       double threshold, int intervalSeconds, int timeoutSeconds, boolean enabled, boolean locked,
                       boolean deleted, String agentId, Long relatedRuleId, List<Change> changes, List<Instance> instances,
                       String scriptContent, String approvalStatus, CollectorTrial collectorTrial,
                       long activeInstanceCount) {}

    public enum CollectorTrialStatus { TRIAL_REQUIRED, PENDING, RUNNING, PASSED, FAILED, UNKNOWN, SCOPE_CHANGED }

    public record CollectorTrial(CollectorTrialStatus status, String errorCode) {}

    public record Change(long version, String action, long actorId, String sourceSessionId, String reason,
                         LocalDateTime changedAt, RuleInput definition, String unit) {}

    public record Instance(String agentId, long generation, long probeId, long ruleVersion, String status) {}

    public record RunRule(String agentId) {}
    public record LockRule(Boolean locked) {}
    public record RollbackRule(Long version, String reason) {}
    public record EnableRule(Boolean enabled, String reason) {}
    public record Trial(long probeId, String agentId, long generation, String status) {}

    public record Evidence(long probeId, long probeVersion, long runId, String kind, String target,
                           String observationAgentId, Long observationGeneration, LocalDateTime observedAt,
                           String metric, double value, String unit, String comparator, double threshold,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Passive passive) {
        public Evidence(long probeId, long probeVersion, long runId, String kind, String target,
                        String observationAgentId, Long observationGeneration, LocalDateTime observedAt,
                        String metric, double value, String unit, String comparator, double threshold) {
            this(probeId, probeVersion, runId, kind, target, observationAgentId, observationGeneration,
                    observedAt, metric, value, unit, comparator, threshold, null);
        }

        /** Only the subscribed measurement and its provenance, never a heartbeat or an execution binding. */
        public record Member(String agentId, long generation, String sampleId, LocalDateTime sampledAt,
                             @JsonInclude(JsonInclude.Include.NON_NULL) LocalDateTime receivedAt, double value) {
            public Member(String agentId, long generation, String sampleId, LocalDateTime sampledAt, double value) {
                this(agentId, generation, sampleId, sampledAt, null, value);
            }
        }
        public record Passive(String aggregation, Long clusterId, String scope, int expected, int covered,
                              List<Member> members) {}
    }

    public record Trend(LocalDateTime from, LocalDateTime to, long samples, double min, double max, double latest,
                        long durationSeconds) {}

    public record RelatedEvidence(long ruleId, String status, Evidence latest, Evidence recovery) {}

    public record IncidentPage(List<Incident> items, Map<String, Long> counts, int page) {}

    public record Incident(long id, long planId, Long ruleId, long probeId, String status, String target,
                           String hostId, String agentId, Long generation, String observationAgentId,
                           Long observationGeneration, String sessionId, String previousSessionId, Start start,
                           Evidence trigger, Evidence latest, Evidence recovery, Trend trend, LocalDateTime startedAt,
                           LocalDateTime updatedAt, LocalDateTime recoveredAt, List<RelatedEvidence> relatedEvidence,
                           String repairStatus, Long subscriptionId, Long subscriptionVersion, Long bindingRevision,
                           Long triggerId, Long triggerVersion, Long triggerEpisode, Long wakeVersion,
                           List<String> availableSessionIds, IncidentSummary progress) {
        public Incident(long id, long planId, Long ruleId, long probeId, String status, String target,
                        String hostId, String agentId, Long generation, String observationAgentId,
                        Long observationGeneration, String sessionId, String previousSessionId, Start start,
                        Evidence trigger, Evidence latest, Evidence recovery, Trend trend, LocalDateTime startedAt,
                        LocalDateTime updatedAt, LocalDateTime recoveredAt, List<RelatedEvidence> relatedEvidence,
                        String repairStatus) {
            this(id, planId, ruleId, probeId, status, target, hostId, agentId, generation, observationAgentId,
                    observationGeneration, sessionId, previousSessionId, start, trigger, latest, recovery, trend,
                    startedAt, updatedAt, recoveredAt, relatedEvidence, repairStatus, null, null, null, null, null, null, null, null, null);
        }
    }
}
