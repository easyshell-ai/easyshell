package com.easyshell.server.ai.tool;

import com.easyshell.server.common.time.ScheduleCalendar.Overlap;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.classification.RuleService;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.DayOfWeek;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.easyshell.server.service.classification.RuleModels.*;

@Component
public class RuleClusterTool {
    public static final String CREATE_RULE_CLUSTER = "CREATE_RULE_CLUSTER";
    public static final String UPDATE_RULE_CLUSTER = "UPDATE_RULE_CLUSTER";
    public static final String DELETE_RULE_CLUSTER = "DELETE_RULE_CLUSTER";

    private static final String RULE_INPUT = """
            JSON rule tree, e.g. {"operator":"ALL","conditions":[{"type":"UBUNTU"}]}.
            Nest ALL (and) / ANY (or) groups; leaves may be UBUNTU, MYSQL_SYSTEM_PACKAGE, or TAG
            (with a positive tagId). Do not supply Shell or other condition types.
            """;
    private static final String CONTROL_CHARACTERS = "[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]";
    private final RuleService rules;
    private final PlatformOperationGate gate;
    private final SensitiveDataFilter filter;
    private final ObjectMapper json;
    private final AuditLogService audit;

    public RuleClusterTool(RuleService rules, PlatformOperationGate gate, SensitiveDataFilter filter,
                           ObjectMapper json, AuditLogService audit) {
        this.rules = rules;
        this.gate = gate;
        this.filter = filter;
        this.json = json.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
        this.audit = audit;
    }

    /** Only the primary interactive Chat path supplies the run for these callbacks. */
    public ToolCallback[] callbacks(AiToolContext context, OrchestrationRun run) {
        if (!(context.scope() instanceof AiToolContext.Global) || run == null || !run.hasEventEmitter()
                || !run.matchesInteractiveToolContext(context)) {
            return new ToolCallback[0];
        }
        return ToolCallbacks.from(new Bound(context, run));
    }

    public final class Bound {
        private final AiToolContext context;
        private final OrchestrationRun run;

        private Bound(AiToolContext context, OrchestrationRun run) {
            this.context = context;
            this.run = run;
        }

        @Tool(description = "List rule clusters (one page) with rule version, schedule, executor, and visible member count.")
        public String listRuleClusters(@ToolParam(description = "1-based page; defaults to 1", required = false) Integer page) {
            return invoke(false, () -> formatRead(rules.listForAi(context.userId(), page == null ? 1 : page, 20)));
        }

        @Tool(description = "Get one rule cluster. Shell condition contents are never available here.")
        public String getRuleCluster(@ToolParam(description = "Rule cluster ID") long clusterId) {
            return invoke(false, () -> formatRead(rules.getForAi(clusterId, context.userId())));
        }

        @Tool(description = "Preview creation of an observational rule cluster and request human approval. "
                + "Publishes only on approval. Supports Ubuntu, MySQL system package, and existing tag conditions.")
        public String requestCreateRuleCluster(
                @ToolParam(description = "New cluster name (at most 128 characters)") String name,
                @ToolParam(description = "Cluster description (at most 512 characters)", required = false) String description,
                @ToolParam(description = RULE_INPUT) String ruleJson,
                @ToolParam(description = "DAILY or WEEKLY") Frequency frequency,
                @ToolParam(description = "Local time in HH:mm format") String time,
                @ToolParam(description = "IANA time zone, e.g. UTC or Asia/Shanghai") String zone,
                @ToolParam(description = "Weekly only: Monday=1 through Sunday=7", required = false) Integer dayOfWeek,
                @ToolParam(description = "Repeated local times: FIRST (default) or BOTH. Gaps are skipped.",
                        required = false) Overlap overlapPolicy) {
            return invoke(true, () -> previewAndRequest(null, null, name, description, ruleJson,
                    new Schedule(frequency, time, dayOfWeek, zone, overlapPolicy)));
        }

        @Tool(description = "Preview the complete replacement rule and schedule for an existing observational rule cluster "
                + "and request human approval. Read the current cluster first. Use the manual editor for unsupported "
                + "conditions, paused rules, or a different execution account.")
        public String requestUpdateRuleCluster(
                @ToolParam(description = "Rule cluster ID") long clusterId,
                @ToolParam(description = "Current rule version from getRuleCluster") long ruleVersion,
                @ToolParam(description = "Cluster name to publish") String name,
                @ToolParam(description = "New description; omit to keep the current description, empty to clear it",
                        required = false) String description,
                @ToolParam(description = RULE_INPUT) String ruleJson,
                @ToolParam(description = "DAILY or WEEKLY") Frequency frequency,
                @ToolParam(description = "Local time in HH:mm format") String time,
                @ToolParam(description = "IANA time zone. Omit to retain the existing region.", required = false) String zone,
                @ToolParam(description = "Weekly only: Monday=1 through Sunday=7", required = false) Integer dayOfWeek,
                @ToolParam(description = "Repeated local times: FIRST or BOTH. Omit to retain existing policy.",
                        required = false) Overlap overlapPolicy) {
            return invoke(true, () -> previewAndRequest(clusterId, ruleVersion, name, description, ruleJson,
                    new Schedule(frequency, time, dayOfWeek, zone, overlapPolicy)));
        }

        @Tool(description = "Request human approval to delete an observational rule cluster and its grouping. "
                + "Does not delete hosts. Read the current cluster first; Shell rules use the manual controls.")
        public String requestDeleteRuleCluster(
                @ToolParam(description = "Rule cluster ID") long clusterId,
                @ToolParam(description = "Current rule version from getRuleCluster") long ruleVersion) {
            return invoke(true, () -> {
                AiDeletion approved = rules.previewDeletionForAi(clusterId, context.userId(), ruleVersion);
                AiRule current = approved.rule();
                Instant expires = gate.newConfirmationDeadline();
                var intent = presentation(DELETE_RULE_CLUSTER, clusterId, ruleVersion, current.rule(), current.schedule(),
                        current.executorId(), expires, new Counts(0, current.visibleMembers(), 0, 0),
                        approved.taskReferences().complete(), current.description());
                return gate.requestUntil(run, context.userId(), intent,
                        displayText(current.name()), Map.of("visibleMemberCount", current.visibleMembers()), expires, () -> {
                            rules.deleteForAi(context.userId(), approved, expires);
                            recordSuccess(DELETE_RULE_CLUSTER, clusterId, ruleVersion);
                            return "Deleted rule cluster " + clusterId + ". Hosts were not deleted.";
                        });
            });
        }

        private String previewAndRequest(Long clusterId, Long ruleVersion, String name, String description,
                                         String ruleJson, Schedule schedule) {
            requireDisplayable(name);
            requireDisplayable(description);
            AiPreview approved = rules.previewForAi(clusterId, context.userId(), name, description,
                    readRule(ruleJson), schedule, ruleVersion);
            Preview preview = approved.preview();
            Draft draft = approved.draft();
            Instant expires = gate.newConfirmationDeadline();
            if (preview.expiresAt().isBefore(expires)) expires = preview.expiresAt();
            Instant deadline = expires;
            boolean create = clusterId == null;
            String action = create ? CREATE_RULE_CLUSTER : UPDATE_RULE_CLUSTER;
            var intent = presentation(action, clusterId, ruleVersion, draft.rule(), draft.schedule(),
                    approved.executorId(), deadline, preview.counts(), preview.taskReferences().complete(),
                    draft.description());
            String target = displayText(draft.name().trim());
            if (!create && !draft.name().trim().equals(approved.currentName())) {
                target = displayText(approved.currentName()) + " → " + target;
            }
            return gate.requestUntil(run, context.userId(), intent,
                    target, Map.of(), deadline, () -> {
                        Published result = rules.publishForAi(clusterId, context.userId(), preview.previewId(), deadline);
                        if (result == null || result.clusterId() <= 0 || result.batchId() <= 0
                                || (!create && (result.clusterId() != clusterId || ruleVersion == null))
                                || result.ruleVersion() != (create ? 1L : Math.addExact(ruleVersion, 1L))) {
                            return "RULE_PUBLICATION_UNCERTAIN";
                        }
                        // The committed publication includes a batch ID, not an evaluation result.
                        var invocation = ServerToolInvocation.current();
                        String tool = create ? "requestCreateRuleCluster" : "requestUpdateRuleCluster";
                        if (invocation != null && context.equals(invocation.context()) && tool.equals(invocation.toolName())
                                && !TransactionSynchronizationManager.isActualTransactionActive()) {
                            ServerToolInvocation.report(ToolOutcome.Status.SUCCEEDED, "RULE_CLUSTER_PUBLISHED");
                        }
                        recordSuccess(action, result.clusterId(), result.ruleVersion());
                        return "Published rule cluster " + result.clusterId() + " (version " + result.ruleVersion()
                                + "). Its initial membership evaluation is queued.";
                    });
        }

        private String invoke(boolean write, Supplier<String> operation) {
            if (OrchestrationRun.current() != run || run.isCancelled()
                    || !run.matchesInteractiveToolContext(context)) {
                return "Rule cluster tools require their active interactive Chat run.";
            }
            if (write) {
                if (context.executionMode() != ChatExecutionMode.BUILD) return "Rule cluster changes require BUILD mode.";
                String blocked = gate.blockedReason(run);
                if (blocked != null) return blocked;
            }
            try {
                return operation.get();
            } catch (BusinessException rejected) {
                if ("RULE_FIELDS_INVALID".equals(rejected.getErrorCode())) {
                    return "Use the manual rule editor to review this cluster's automatic field defaults.";
                }
                return "Rule cluster operation refused: " + rejected.getMessage();
            } catch (RuntimeException failure) {
                return "Rule cluster operation could not be completed. Check the current cluster state before retrying.";
            }
        }

        private void recordSuccess(String action, long clusterId, long ruleVersion) {
            audit.log(context.userId(), "AI", "AI_PLATFORM_" + action, "cluster", Long.toString(clusterId),
                    "ruleVersion=" + ruleVersion, context.sourceIp(), "success");
        }
    }

    private RuleNode readRule(String input) {
        if (input == null || input.length() > 8192) throw new BusinessException(400, "Invalid rule JSON");
        try {
            return json.readValue(input, RuleNode.class);
        } catch (JsonProcessingException invalid) {
            throw new BusinessException(400, "Invalid rule JSON");
        }
    }

    private String formatRead(Object value) {
        return filter.filter(valueAsJson(value));
    }

    private String valueAsJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Unable to encode rule metadata", invalid);
        }
    }

    private Map<String, Object> presentation(String action, Long clusterId, Long ruleVersion, RuleNode rule,
                                             Schedule schedule, long executor, Instant expires, Counts counts,
                                             boolean referencesComplete, String description) {
        var intent = new LinkedHashMap<String, Object>();
        intent.put("action", action);
        if (clusterId != null) {
            intent.put("clusterId", clusterId);
            intent.put("ruleVersion", ruleVersion);
        }
        intent.put("ruleConditions", List.of(conditions(rule)));
        intent.put("schedule", (schedule.frequency() == Frequency.DAILY
                ? "Daily at " + schedule.time() + " (" + schedule.zone() + ")"
                : "Weekly on " + DayOfWeek.of(schedule.dayOfWeek()) + " at " + schedule.time() + " (" + schedule.zone() + ")")
                + (schedule.overlapPolicy() == Overlap.BOTH ? " · both repeated times" : ""));
        intent.put("executorId", executor);
        intent.put("expiresAt", expires.toString());
        intent.put("ruleCounts", Map.of("add", counts.add(), "remove", counts.remove(),
                "retain", counts.retain(), "unknown", counts.unknown()));
        intent.put("taskReferencesComplete", referencesComplete);
        intent.put("description", description == null ? "" : displayText(description));
        return Map.copyOf(intent);
    }

    private static String conditions(RuleNode node) {
        if (node.operator() != null) {
            String join = node.operator() == Operator.ALL ? " AND " : " OR ";
            return node.conditions().stream().map(RuleClusterTool::conditions).collect(Collectors.joining(join, "(", ")"));
        }
        return switch (node.type()) {
            case UBUNTU -> "Ubuntu";
            case MYSQL_SYSTEM_PACKAGE -> "MySQL system package";
            case TAG -> "Tag #" + node.tagId();
            default -> throw new IllegalStateException("Unsupported rule condition in approval");
        };
    }

    private void requireDisplayable(String value) {
        if (value != null && !value.equals(displayText(value))) {
            throw new BusinessException(400, "Use plain text without secrets or control characters in the name and description");
        }
    }

    private String displayText(String value) {
        return filter.filter(value.replaceAll(CONTROL_CHARACTERS, " "));
    }
}
