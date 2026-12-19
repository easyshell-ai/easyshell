package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ScopedToolOutput;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.FindingScriptRef;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingCommand;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityReference;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptVersionCreateRequest;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptVersionVO;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingUpsertResult;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.hostsecurity.service.HostSecurityScriptService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostAclService;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Read/write access to the security register and pinned finding scripts from a top-level chat run.
 *
 * <p>A delegated child session never receives this origin. Read tools are available to any
 * top-level chat session; finding writes require an active scan bound to that session; script
 * version pinning ({@code saveSecurityFindingScript}) is available to top-level BUILD sessions so
 * the AI can supply verification/remediation scripts for user preview without ever executing them.</p>
 */
@Slf4j
@Component
public class HostSecurityFindingTool {
    private static final int MAX_PAGE_SIZE = 50;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_DESCRIPTION = 4_000;
    private static final int MAX_ATTACK_SCENARIO = 2_000;
    private static final int MAX_SEVERITY_RATIONALE = 2_000;
    private static final int MAX_EVIDENCE_SUMMARY = 1_000;
    private static final int MAX_EVENT_REASON = 1_000;
    private static final int MAX_REFERENCE_TEXT = 500;
    private static final int MAX_OBSERVATIONS = 5;
    private static final int MAX_STATE_EVENTS = 10;

    private static final Map<String, Set<String>> READ_ARGUMENTS = Map.of(
            "listSecurityFindings", Set.of("severity", "status", "host", "keyword", "page", "size"),
            "getSecurityFinding", Set.of("id"));

    public static Set<String> ordinaryReadNames() { return READ_ARGUMENTS.keySet(); }

    private static final Map<String, Set<String>> WRITE_ARGUMENTS = Map.of(
            "createOrUpdateSecurityFinding", Set.of("title", "description", "severity", "type",
                    "confidence", "agentId", "location", "attackScenario", "severityRationale",
                    "evidenceSummary", "evidenceTaskId", "jobId", "findingKey", "findingId",
                    "verification", "remediation", "references"));

    private static final Map<String, Set<String>> SCRIPT_ARGUMENTS = Map.of(
            "saveSecurityFindingScript", Set.of("findingId", "kind", "coverage", "content",
                    "purpose", "preconditions", "impact", "resultContract"));

    private static final Map<String, Set<String>> REVISION_ARGUMENTS = Map.of(
            "reviseInvestigationFinding", Set.of("findingId", "expectedVersion", "title", "description",
                    "severityRationale", "severity", "confidence", "type", "attackScenario", "reason"));

    private static final Map<String, Set<String>> SUMMARY_ARGUMENTS = Map.of(
            "summarizeSecurityInvestigation", Set.of("summary", "reason", "expectedVersion"),
            "getInvestigationSummary", Set.of());

    private final HostSecurityFindingService findings;
    private final HostSecurityQueryService queries;
    private final HostSecurityScanRepository scans;
    private final HostSecurityFindingRepository findingRepository;
    private final HostSecurityObservationRepository observations;
    private final HostSecurityStateEventRepository stateEvents;
    private final AiChatSessionRepository sessions;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    private final ScopedToolOutput output;

    private HostSecurityScriptService scriptService;
    private HostAclService hostAccess;
    private JdbcTemplate jdbc;

    public HostSecurityFindingTool(HostSecurityFindingService findings,
                                   HostSecurityQueryService queries,
                                   HostSecurityScanRepository scans,
                                   HostSecurityFindingRepository findingRepository,
                                   HostSecurityObservationRepository observations,
                                   HostSecurityStateEventRepository stateEvents,
                                   AiChatSessionRepository sessions,
                                   LiteUserAccess users,
                                   SensitiveDataFilter sensitive,
                                   ObjectMapper json) {
        this.findings = findings;
        this.queries = queries;
        this.scans = scans;
        this.findingRepository = findingRepository;
        this.observations = observations;
        this.stateEvents = stateEvents;
        this.sessions = sessions;
        this.users = users;
        this.json = Objects.requireNonNull(json).copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.output = new ScopedToolOutput(json, sensitive);
    }

    @Autowired(required = false)
    public void setScriptService(HostSecurityScriptService scriptService) {
        this.scriptService = scriptService;
    }

    @Autowired
    public void setGenerationAccess(HostAclService hostAccess, JdbcTemplate jdbc) {
        this.hostAccess = hostAccess;
        this.jdbc = jdbc;
    }

    public ToolCallback[] readCallbacks(AiToolContext context) {
        if (!topLevel(context)) return new ToolCallback[0];
        var reads = ToolCallbacks.from(new Read(context));
        if (context.links().generation() != null) {
            reads = Arrays.stream(reads).filter(tool -> "getSecurityFinding".equals(tool.getToolDefinition().name()))
                    .toArray(ToolCallback[]::new);
        }
        return checked(context, reads, READ_ARGUMENTS);
    }

    public ToolCallback[] writeCallbacks(AiToolContext context) {
        if (context == null || context.executionMode() != ChatExecutionMode.BUILD || !topLevel(context)) {
            return new ToolCallback[0];
        }
        return investigationCallbacks(context);
    }

    /** Same scan and top-level checks in both modes. Keep the scheduled conclusion exception separate. */
    public void registerCatalog(CapabilityRegistry catalog, AiToolContext context) {
        if (!topLevel(context)) return;
        if (context.links().generation() != null) {
            catalog.register(Origin.SECURITY_WRITE, scriptCallbacks(context));
            return;
        }
        var plan = context.executionMode() == ChatExecutionMode.PLAN;
        for (var callback : investigationCallbacks(context)) {
            var name = callback.getToolDefinition().name();
            var origin = switch (name) {
                case "getInvestigationSummary" -> Origin.SECURITY_READ;
                case "summarizeSecurityInvestigation" -> plan && planningScan(context).isPresent()
                        ? Origin.SECURITY_PLAN_SUMMARY : Origin.SECURITY_WRITE;
                default -> Origin.SECURITY_WRITE;
            };
            catalog.register(origin, callback);
        }
        if (scriptService != null) catalog.register(Origin.SECURITY_WRITE,
                checked(context, ToolCallbacks.from(new ScriptWrite(context)), SCRIPT_ARGUMENTS));
    }

    private ToolCallback[] investigationCallbacks(AiToolContext context) {
        var scan = boundScan(context).orElse(null);
        if (scan == null) return new ToolCallback[0];
        var callbacks = new ArrayList<ToolCallback>();
        callbacks.addAll(Arrays.asList(summaryCallbacks(context)));
        callbacks.addAll(Arrays.asList(scan.getStatus().terminal()
                ? checked(context, ToolCallbacks.from(new Revise(context)), REVISION_ARGUMENTS)
                : checked(context, ToolCallbacks.from(new Write(context)), WRITE_ARGUMENTS)));
        return callbacks.toArray(ToolCallback[]::new);
    }

    /** PLAN may submit the conclusion of its own active scheduled assessment only. */
    public ToolCallback[] planningSummaryCallbacks(AiToolContext context) {
        if (context == null || context.executionMode() != ChatExecutionMode.PLAN || !topLevel(context)
                || planningScan(context).isEmpty()) {
            return new ToolCallback[0];
        }
        return summaryCallbacks(context);
    }

    private ToolCallback[] summaryCallbacks(AiToolContext context) {
        return checked(context, ToolCallbacks.from(new Summary(context)), SUMMARY_ARGUMENTS);
    }

    private Optional<HostSecurityScan> planningScan(AiToolContext context) {
        return boundScan(context).filter(scan -> !scan.getStatus().terminal()
                && HostSecurityScanService.isPlanningOnly(scan, json));
    }

    private final class Summary {
        private final AiToolContext context;

        private Summary(AiToolContext context) { this.context = context; }

        @Tool(description = "Read the current investigation summary and version for this chat session.")
        public String getInvestigationSummary() {
            requireTopLevelUser(context);
            var scan = boundScan(context).orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
            var view = new LinkedHashMap<String, Object>();
            view.put("scanId", scan.getId());
            view.put("status", scan.getStatus());
            view.put("version", scan.getVersion());
            view.put("summary", scan.getAiSummary());
            return output.encode(view);
        }

        @Tool(description = "Save the investigation conclusion: checked scope, key findings, coverage gaps and recommendations. Call after checks finish. For requested follow-up edits, read the current summary first with getInvestigationSummary and pass its version and a reason.")
        public String summarizeSecurityInvestigation(String summary, String reason,
                @ToolParam(required = false) Long expectedVersion) {
            var scan = investigation();
            var saved = findings.saveInvestigationSummary(scan.getId(), context.sessionId(), context.userId(),
                    expectedVersion, summary, reason, currentToolCallId(), context.executionMode() == ChatExecutionMode.PLAN);
            return output.encode(Map.of("scanId", saved.getId(), "version", saved.getVersion()));
        }

        private HostSecurityScan investigation() {
            requireTopLevelUser(context);
            return (context.executionMode() == ChatExecutionMode.PLAN ? planningScan(context) : boundScan(context))
                    .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        }
    }

    private final class Revise {
        private final AiToolContext context;

        private Revise(AiToolContext context) { this.context = context; }

        @Tool(description = "Revise an existing finding from this completed investigation when the user asks. Read it first, use its current version, and explain the evidence and reason for each change. This records the before and after values. It cannot change the frozen target or execute anything on the host.")
        public String reviseInvestigationFinding(Long findingId, Long expectedVersion,
                @ToolParam(required = false) String title, @ToolParam(required = false) String description,
                @ToolParam(required = false) String severityRationale,
                @ToolParam(description = "HIGH, MEDIUM or LOW", required = false) String severity,
                @ToolParam(description = "CONFIRMED, LIKELY or NEEDS_REVIEW", required = false) String confidence,
                @ToolParam(required = false) String type, @ToolParam(required = false) String attackScenario, String reason) {
            requireTopLevelUser(context);
            var scan = boundScan(context).filter(row -> row.getStatus().terminal())
                    .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
            var finding = findings.reviseFromInvestigation(scan.getId(), context.sessionId(), context.userId(), findingId,
                    expectedVersion, title, description, severityRationale,
                    severity == null ? null : severity(severity), confidence == null ? null : confidence(confidence),
                    null,
                    type == null ? null : findingType(type), attackScenario, reason, currentToolCallId());
            return output.encode(Map.of("findingId", finding.getId(), "version", finding.getVersion()));
        }
    }

    /**
     * Pinned script version creation for existing findings. Available in any top-level BUILD
     * session when {@link HostSecurityScriptService} is wired; never executes scripts.
     */
    public ToolCallback[] scriptCallbacks(AiToolContext context) {
        if (scriptService == null || context == null || context.executionMode() != ChatExecutionMode.BUILD) {
            return new ToolCallback[0];
        }
        if (!topLevel(context)) return new ToolCallback[0];
        return checked(context, ToolCallbacks.from(new ScriptWrite(context)), SCRIPT_ARGUMENTS);
    }

    private ToolCallback[] checked(AiToolContext context, ToolCallback[] callbacks, Map<String, Set<String>> arguments) {
        var ref = context.links().generation();
        var caller = ref == null ? null : OrchestrationRun.current();
        return Arrays.stream(callbacks).map(callback -> new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return callback.getToolDefinition();
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return callback.getToolMetadata();
            }

            @Override
            public String call(String input) {
                var name = callback.getToolDefinition().name();
                var invocation = ServerToolInvocation.current();
                if (ref != null) {
                    if (caller == null || caller != OrchestrationRun.current() || caller.isDelegated()
                            || caller.isCancelled() || caller.isFailed() || caller.isWaitingInput() || caller.isStoppedByUser()
                            || Thread.currentThread().isInterrupted()
                            || caller.runId() == null || caller.runId().isBlank() || !caller.matchesInteractiveToolContext(context)
                            || invocation == null || invocation.id().isBlank() || !name.equals(invocation.toolName())
                            || !context.equals(invocation.context())) throw generationDenied();
                } else if (invocation != null && invocation.context() != null
                        && invocation.context().links().generation() != null) {
                    throw generationDenied();
                }
                var args = validateArguments(name, input, arguments);
                if (ref != null) requireGenerationArguments(ref, name, args);
                return callback.call(input);
            }
        }).toArray(ToolCallback[]::new);
    }

    private static BusinessException generationDenied() {
        ServerToolInvocation.report(ToolOutcome.Status.REJECTED, "FINDING_GENERATION_SCOPE_UNAVAILABLE");
        return BusinessException.coded(403, "FINDING_GENERATION_SCOPE_UNAVAILABLE");
    }

    /** Reject coercions before the framework can truncate fractional IDs or convert strings. */
    private static void requireGenerationArguments(FindingScriptRef ref, String name, JsonNode args) {
        if (args == null) throw generationDenied();
        var id = switch (name) {
            case "getSecurityFinding" -> args.path("id");
            case "saveSecurityFindingScript" -> {
                if (!ref.kind().name().equals(args.path("kind").textValue())) throw generationDenied();
                yield args.path("findingId");
            }
            default -> throw generationDenied();
        };
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() != ref.findingId()) throw generationDenied();
    }

    private JsonNode validateArguments(String name, String input, Map<String, Set<String>> arguments) {
        if (input == null || input.isBlank()) return null;
        try {
            JsonNode args = json.readTree(input);
            if (args == null || !args.isObject()) throw new IllegalArgumentException();
            Set<String> allowed = arguments.getOrDefault(name, Set.of());
            var fields = args.fieldNames();
            while (fields.hasNext()) {
                if (!allowed.contains(fields.next())) throw new IllegalArgumentException();
            }
            return args;
        } catch (Exception invalid) {
            throw new BusinessException(400, "Invalid security tool arguments");
        }
    }

    private boolean topLevel(AiToolContext context) {
        if (context == null || context.userId() == null || context.userId() <= 0
                || context.sessionId() == null || context.sessionId().isBlank()) {
            return false;
        }
        Optional<AiChatSession> session = sessions.findById(context.sessionId());
        var ref = context.links().generation();
        if (ref != null && (ref.actorId() != context.userId() || context.executionMode() != ChatExecutionMode.BUILD
                || !(context.scope() instanceof AiToolContext.Global) || jdbc == null || hostAccess == null
                || session.isEmpty() || !context.sessionId().equals(session.get().getId())
                || session.get().getArchivedAt() != null || session.get().getResourceAgentId() != null
                || session.get().getWorkspaceClusterId() != null || session.get().getReviewIncidentRef() != null)) return false;
        return session.isPresent()
                && session.get().getParentSessionId() == null
                && Objects.equals(context.userId(), session.get().getUserId());
    }

    private User requireTopLevelUser(AiToolContext context) {
        if (!topLevel(context)) {
            throw new BusinessException(403, "SECURITY_TOOL_DELEGATED_SESSION_DENIED");
        }
        var user = users.requireActive(context.userId());
        if (context.links().generation() != null && !context.userId().equals(user.getId())) throw generationDenied();
        return user;
    }

    /** Recheck the original binding both at registration and when a retained callback runs. */
    private Optional<HostSecurityScan> boundScan(AiToolContext context) {
        var expected = context.links().scan();
        if (expected == null || expected.actorId() != context.userId()) return Optional.empty();
        var rows = scans.sessionBindings(context.sessionId());
        if (rows.size() != 1) return Optional.empty();
        var scan = rows.get(0);
        if (!context.sessionId().equals(scan.getAiSessionId()) || !expected.matches(scan)) return Optional.empty();
        var status = scan.getStatus();
        if (status == HostSecurityScanStatus.RUNNING || status == HostSecurityScanStatus.WAITING) {
            return context.sessionId().equals(scan.getActiveSessionId()) && scan.getFinishedAt() == null
                    ? Optional.of(scan) : Optional.empty();
        }
        return status != null && status.terminal() && scan.getActiveSessionId() == null
                ? Optional.of(scan) : Optional.empty();
    }

    /** A retained callback may replay its original scan but must never adopt a replacement. */
    private HostSecurityScan requireOriginalScan(AiToolContext context) {
        requireTopLevelUser(context);
        return boundScan(context)
                .orElseThrow(() -> new BusinessException(409,
                        "NO_ACTIVE_SECURITY_SCAN: 先发起安全扫描"));
    }

    private static HostSecuritySeverity severity(String value) {
        return enumValue(HostSecuritySeverity.class, value, "severity");
    }

    private static HostSecurityFindingType findingType(String value) {
        return enumValue(HostSecurityFindingType.class, value, "type");
    }

    private static HostSecurityConfidence confidence(String value) {
        if (value == null || value.isBlank()) return HostSecurityConfidence.NEEDS_REVIEW;
        return enumValue(HostSecurityConfidence.class, value, "confidence");
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(400, field + " is required");
        }
        try {
            return Enum.valueOf(type, value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "Unsupported " + field);
        }
    }

    private static String bounded(String value, int max) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    private static String currentToolCallId() {
        try {
            return ServerToolInvocation.currentId();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private void tryAutoPinScript(Long findingId, HostSecurityScriptKind kind,
                                  Map<String, Object> material, AiToolContext context, HostSecurityScan scan) {
        if (scriptService == null || findingId == null || material == null || material.isEmpty()) {
            return;
        }
        Object rawContent = material.get("content");
        if (rawContent == null) rawContent = material.get("script");
        if (!(rawContent instanceof String content) || content.isBlank()) {
            return;
        }
        try {
            User user = users.requireActive(context.userId());
            ActiveUser actor = new ActiveUser(user.getId(), user.getUsername());
            HostSecurityScriptVersionCreateRequest req = new HostSecurityScriptVersionCreateRequest();
            req.setKind(kind);
            req.setContent(content);
            Object cov = material.get("coverage");
            HostSecurityScriptCoverage coverage = HostSecurityScriptCoverage.FINDING;
            if (cov instanceof String cs && "SYMPTOM".equalsIgnoreCase(cs.trim())) {
                coverage = HostSecurityScriptCoverage.SYMPTOM;
            }
            req.setCoverage(coverage);
            if (material.get("purpose") instanceof String s) req.setPurpose(s);
            else if (material.get("action") instanceof String s) req.setPurpose(s);
            if (material.get("preconditions") instanceof String s) req.setPreconditions(s);
            if (material.get("impact") instanceof String s) req.setImpact(s);
            if (material.get("resultContract") instanceof Map<?, ?> rc) {
                Map<String, Object> copy = new LinkedHashMap<>();
                rc.forEach((k, v) -> {
                    if (k != null) copy.put(String.valueOf(k), v);
                });
                req.setResultContract(copy);
            }
            scriptService.createVersion(findingId, req, actor, context.sourceIp(), scan, currentToolCallId());
        } catch (RuntimeException failure) {
            log.debug("Auto-pin script version skipped finding={} kind={} reason={}",
                    findingId, kind, failure.getMessage());
        }
    }

    private final class Read {
        private final AiToolContext context;

        private Read(AiToolContext context) {
            this.context = context;
        }

        @Tool(description = "List host security findings from the shared register. Read-only; returns only bounded summary fields and never task logs or scripts.")
        public String listSecurityFindings(
                @ToolParam(description = "Severity filter: HIGH, MEDIUM or LOW", required = false) String severity,
                @ToolParam(description = "Disposition filter such as OPEN, RESOLVED, ACCEPTED or FALSE_POSITIVE", required = false) String status,
                @ToolParam(description = "Host filter matching agent id, hostname or IP", required = false) String host,
                @ToolParam(description = "Keyword matched against title, asset and location", required = false) String keyword,
                @ToolParam(description = "Zero-based page number", required = false) Integer page,
                @ToolParam(description = "Page size, capped at 50", required = false) Integer size) {
            requireTopLevelUser(context);
            int safePage = page == null ? 0 : Math.max(page, 0);
            int safeSize = size == null ? DEFAULT_PAGE_SIZE : Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
            HostSecurityFindingPageVO result = queries.findings(
                    severity, status, host, keyword, null, safePage, safeSize);
            return output.encode(result);
        }

        @Tool(description = "Read one host security finding with bounded description, AI rating rationale, references and recent observation summaries. Never returns script bodies or full task output.")
        public String getSecurityFinding(
                @ToolParam(description = "Numeric finding id") Long id) {
            requireTopLevelUser(context);
            if (id == null || id <= 0) throw new BusinessException(400, "id is required");
            var ref = context.links().generation();
            if (ref != null) {
                if (ref.findingId() != id) throw generationDenied();
                context.links().requireCurrent(jdbc, context.sessionId());
            }
            HostSecurityFinding finding = findingRepository.findById(id)
                    .orElseThrow(() -> new BusinessException(404, "FINDING_NOT_FOUND"));
            if (ref != null && (!id.equals(finding.getId()) || !ref.agentId().equals(finding.getAgentId())
                    || !Objects.equals(ref.generation(), finding.getGeneration())
                    || !hostAccess.isActiveGeneration(context.userId(), ref.agentId(), ref.generation()))) {
                throw generationDenied();
            }
            List<HostSecurityObservation> latest =
                    observations.findTop5ByFindingIdOrderByReceivedAtDescIdDesc(finding.getId());
            List<HostSecurityStateEvent> latestEvents =
                    stateEvents.findTop10ByFindingIdOrderByCreatedAtDescIdAsc(finding.getId());

            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", finding.getId());
            view.put("agentId", finding.getAgentId());
            view.put("generation", finding.getGeneration());
            view.put("assetKey", finding.getAssetKey());
            view.put("location", finding.getLocation());
            view.put("severity", finding.getSeverity());
            view.put("type", finding.getType());
            view.put("confidence", finding.getConfidence());
            view.put("disposition", finding.getDisposition());
            view.put("title", finding.getTitle());
            view.put("description", bounded(finding.getDescription(), MAX_DESCRIPTION));
            view.put("attackScenario", bounded(finding.getAttackScenario(), MAX_ATTACK_SCENARIO));
            view.put("severityRationale", bounded(finding.getSeverityRationale(), MAX_SEVERITY_RATIONALE));
            view.put("hasVerification", hasJson(finding.getVerificationJson()));
            view.put("hasRemediation", hasJson(finding.getRemediationJson()));
            view.put("references", references(finding.getReferencesJson()));
            view.put("firstSeenAt", StorageTime.iso(finding.getFirstSeenAt()));
            view.put("lastSeenAt", StorageTime.iso(finding.getLastSeenAt()));
            view.put("resolvedAt", StorageTime.iso(finding.getResolvedAt()));
            view.put("acceptedUntil", StorageTime.iso(finding.getAcceptedUntil()));
            view.put("version", finding.getVersion());
            view.put("observations", observationViews(latest));
            view.put("stateEvents", stateEventViews(latestEvents));
            return output.encode(view);
        }

        private boolean hasJson(String value) {
            return value != null && !value.isBlank();
        }

        private List<Map<String, Object>> references(String referencesJson) {
            if (!hasJson(referencesJson)) return List.of();
            try {
                JsonNode node = json.readTree(referencesJson);
                if (node == null || !node.isArray()) return List.of();
                List<Map<String, Object>> result = new ArrayList<>();
                int count = 0;
                for (JsonNode item : node) {
                    if (count++ >= 10) break;
                    if (!item.isObject()) continue;
                    Map<String, Object> reference = new LinkedHashMap<>();
                    reference.put("label", bounded(text(item, "label"), MAX_REFERENCE_TEXT));
                    reference.put("url", bounded(text(item, "url"), MAX_REFERENCE_TEXT));
                    reference.put("note", bounded(text(item, "note"), MAX_REFERENCE_TEXT));
                    result.add(reference);
                }
                return result;
            } catch (Exception invalid) {
                return List.of();
            }
        }

        private String text(JsonNode node, String field) {
            JsonNode value = node.get(field);
            return value == null || value.isNull() ? null : value.asText();
        }

        private List<Map<String, Object>> observationViews(List<HostSecurityObservation> latest) {
            if (latest == null || latest.isEmpty()) return List.of();
            List<Map<String, Object>> result = new ArrayList<>();
            int count = 0;
            for (HostSecurityObservation observation : latest) {
                if (count++ >= MAX_OBSERVATIONS) break;
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("id", observation.getId());
                view.put("scanId", observation.getScanId());
                view.put("source", observation.getSource());
                view.put("taskId", observation.getTaskId());
                view.put("jobId", observation.getJobId());
                view.put("evidenceSummary", bounded(observation.getEvidenceSummary(), MAX_EVIDENCE_SUMMARY));
                view.put("observedAt", StorageTime.iso(observation.getObservedAt()));
                view.put("receivedAt", StorageTime.iso(observation.getReceivedAt()));
                view.put("late", observation.isLate());
                view.put("findingRevision", observation.getFindingRevision());
                view.put("resultCode", observation.getResultCode());
                result.add(view);
            }
            return result;
        }

        private List<Map<String, Object>> stateEventViews(List<HostSecurityStateEvent> latest) {
            if (latest == null || latest.isEmpty()) return List.of();
            List<Map<String, Object>> result = new ArrayList<>();
            int count = 0;
            for (HostSecurityStateEvent event : latest) {
                if (count++ >= MAX_STATE_EVENTS) break;
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("id", event.getId());
                view.put("fromDisposition", event.getFromDisposition());
                view.put("toDisposition", event.getToDisposition());
                view.put("actorUserId", event.getActorUserId());
                view.put("source", event.getSource());
                view.put("reason", bounded(event.getReason(), MAX_EVENT_REASON));
                view.put("expectedVersion", event.getExpectedVersion());
                view.put("createdAt", StorageTime.iso(event.getCreatedAt()));
                result.add(view);
            }
            return result;
        }
    }

    private final class Write {
        private final AiToolContext context;

        private Write(AiToolContext context) {
            this.context = context;
        }

        @Tool(description = "Record a finding from a successful scoped job in this investigation. Reuse an existing findingId for any known issue, including older findings. Otherwise provide a stable findingKey identifying the issue, independent of title or classification. Use the investigation summary for notes without job evidence. Never executes scripts or sets a human disposition.")
        public String createOrUpdateSecurityFinding(
                @ToolParam(description = "Finding title, at most 255 characters") String title,
                @ToolParam(description = "What was observed and why it matters") String description,
                @ToolParam(description = "Severity: HIGH, MEDIUM or LOW") String severity,
                @ToolParam(description = "Type: VULNERABILITY, CONFIGURATION, SUSPICIOUS_BEHAVIOR, EXPOSURE or INFORMATION") String type,
                @ToolParam(description = "Confidence: CONFIRMED, LIKELY or NEEDS_REVIEW", required = false) String confidence,
                @ToolParam(description = "Exact host agent id from the frozen scan targets") String agentId,
                @ToolParam(description = "Service, port, path or process location", required = false) String location,
                @ToolParam(description = "Concrete attack scenario, preconditions and business impact", required = false) String attackScenario,
                @ToolParam(description = "Why this severity was chosen (effective config, reachability, auth factors, missing evidence)", required = false) String severityRationale,
                @ToolParam(description = "Bounded evidence summary; never paste full logs or secrets") String evidenceSummary,
                @ToolParam(description = "Completed scoped task id from this investigation that produced the evidence") String evidenceTaskId,
                @ToolParam(description = "Job id returned for this target by getTaskOutput; if omitted the server must find exactly one matching job", required = false) String jobId,
                @ToolParam(description = "Stable issue key for a new finding, 2–191 lowercase ASCII characters using letters, digits, dot, underscore, colon, slash or hyphen", required = false) String findingKey,
                @ToolParam(description = "Known finding id for the same installation, instead of findingKey", required = false) Long findingId,
                @ToolParam(description = "Optional verification plan/material (may include content/script, coverage=FINDING|SYMPTOM, purpose, preconditions, impact); stored for user review, never executed", required = false) Map<String, Object> verification,
                @ToolParam(description = "Optional remediation plan/material (may include content/script, purpose, preconditions, impact); stored for user review, never executed", required = false) Map<String, Object> remediation,
                @ToolParam(description = "Optional external references", required = false) List<HostSecurityReference> references) {
            HostSecurityScan scan = requireOriginalScan(context);
            HostSecuritySeverity parsedSeverity = severity(severity);
            HostSecurityFindingType parsedType = findingType(type);
            HostSecurityConfidence parsedConfidence = confidence(confidence);
            if (evidenceTaskId == null || evidenceTaskId.isBlank()) {
                throw new BusinessException(400, "EVIDENCE_TASK_REQUIRED");
            }

            HostSecurityFindingCommand command = new HostSecurityFindingCommand(
                    context.userId(),
                    scan.getId(),
                    agentId,
                    title,
                    description,
                    parsedSeverity,
                    parsedType,
                    parsedConfidence,
                    null,
                    location,
                    attackScenario,
                    severityRationale,
                    references,
                    verification,
                    remediation,
                    evidenceTaskId,
                    jobId,
                    evidenceSummary,
                    currentToolCallId(),
                    null,
                    HostSecurityObservationSource.AI,
                    findingKey,
                    findingId);
            HostSecurityFindingUpsertResult result = findings.createOrUpdate(command);
            Long savedId = result.finding().getId();
            if (!result.replayed()) {
                tryAutoPinScript(savedId, HostSecurityScriptKind.VERIFY, verification, context, scan);
                tryAutoPinScript(savedId, HostSecurityScriptKind.REMEDIATE, remediation, context, scan);
            }

            Map<String, Object> view = new LinkedHashMap<>();
            view.put("findingId", savedId);
            view.put("created", result.created());
            view.put("replayed", result.replayed());
            view.put("observationId", result.observationId());
            view.put("disposition", result.finding().getDisposition());
            view.put("severity", result.finding().getSeverity());
            view.put("version", result.finding().getVersion());
            return output.encode(view);
        }
    }

    private final class ScriptWrite {
        private final AiToolContext context;

        private ScriptWrite(AiToolContext context) {
            this.context = context;
        }

        @Tool(description = "Save an immutable, SHA-256-pinned VERIFY or REMEDIATE shell script version on an existing host security finding for human review. VERIFY can be previewed and executed in the UI; REMEDIATE is never executed by the platform and is pasted into a terminal for the user to run manually. For VERIFY scripts, print exactly one stdout line beginning with H2_RESULT followed by strict JSON: {\"schemaVersion\":1,\"resultCode\":0,\"result\":\"ISSUE_PRESENT\",\"summary\":\"...\",\"evidence\":{}}. resultCode/result pairs are 0=ISSUE_PRESENT (issue still present), 1=ISSUE_NOT_FOUND, 2=INCONCLUSIVE. Plain JSON, files and EASYSHELL_RESULT_PATH are ignored. This tool ONLY stores the script version and NEVER executes it.")
        public String saveSecurityFindingScript(
                @ToolParam(description = "Existing numeric finding id") Long findingId,
                @ToolParam(description = "Script kind: VERIFY or REMEDIATE") String kind,
                @ToolParam(description = "Claimed scope: FINDING or SYMPTOM. A result never confirms resolution without manual review.") String coverage,
                @ToolParam(description = "Shell script content to pin for user review") String content,
                @ToolParam(description = "Plain-language purpose shown to the user", required = false) String purpose,
                @ToolParam(description = "Plain-language preconditions before running", required = false) String preconditions,
                @ToolParam(description = "Plain-language impact and rollback limitations", required = false) String impact,
                @ToolParam(description = "Optional map describing outcomes 0, 1, 2", required = false) Map<String, Object> resultContract) {
            User user = requireTopLevelUser(context);
            if (findingId == null || findingId <= 0) {
                throw new BusinessException(400, "findingId is required");
            }
            HostSecurityScriptKind parsedKind = enumValue(HostSecurityScriptKind.class, kind, "kind");
            HostSecurityScriptCoverage parsedCoverage = coverage == null || coverage.isBlank()
                    ? HostSecurityScriptCoverage.FINDING
                    : enumValue(HostSecurityScriptCoverage.class, coverage, "coverage");

            HostSecurityScriptVersionCreateRequest req = new HostSecurityScriptVersionCreateRequest();
            req.setKind(parsedKind);
            req.setCoverage(parsedCoverage);
            req.setContent(content);
            req.setPurpose(purpose);
            req.setPreconditions(preconditions);
            req.setImpact(impact);
            req.setResultContract(resultContract);

            var actor = new ActiveUser(user.getId(), user.getUsername());
            var ref = context.links().generation();
            if (ref != null) {
                if (ref.findingId() != findingId || parsedKind != ref.kind()) throw generationDenied();
                return receipt(scriptService.createGeneratedVersion(ref, req, actor, context.sourceIp(),
                        context.sessionId(), OrchestrationRun.current().runId(), ServerToolInvocation.currentId()));
            }
            var investigation = boundScan(context);
            if (investigation.isEmpty() && (context.links().investigation()
                    || scans.investigationSession(context.sessionId()) != 0)) {
                throw new BusinessException(409, "SCAN_RUN_BINDING_CONFLICT");
            }
            if (investigation.isPresent() && !observations.existsByScanIdAndFindingId(investigation.get().getId(), findingId)) {
                throw new BusinessException(404, "FINDING_NOT_FOUND");
            }
            HostSecurityScriptVersionVO saved = investigation.isPresent()
                    ? scriptService.createVersion(findingId, req, actor, context.sourceIp(), investigation.get(), currentToolCallId())
                    : scriptService.createVersion(findingId, req, actor, context.sourceIp());
            return receipt(saved);
        }

        private String receipt(HostSecurityScriptVersionVO saved) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("versionId", saved.id());
            view.put("findingId", saved.findingId());
            view.put("kind", saved.kind());
            view.put("version", saved.version());
            view.put("sha256", saved.sha256());
            view.put("coverage", saved.coverage());
            view.put("active", saved.active());
            view.put("executed", false);
            return output.encode(view);
        }
    }
}
