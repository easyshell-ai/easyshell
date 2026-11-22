package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ScopedToolOutput;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingCommand;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityReference;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingUpsertResult;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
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
 * Read/write access to the H-1 security register from a chat run.
 *
 * <p>A delegated child session never receives this origin. Read tools are available to any
 * top-level chat session; the write tool is only registered when that session has an active
 * scan. The model cannot supply actor, scan, generation or observation source: those come from
 * the trusted {@link AiToolContext}, the scan row and the frozen scan target.</p>
 */
@Component
public class HostSecurityFindingTool {
    private static final int MAX_PAGE_SIZE = 50;
    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_DESCRIPTION = 4_000;
    private static final int MAX_ATTACK_SCENARIO = 2_000;
    private static final int MAX_EVIDENCE_SUMMARY = 1_000;
    private static final int MAX_EVENT_REASON = 1_000;
    private static final int MAX_REFERENCE_TEXT = 500;
    private static final int MAX_OBSERVATIONS = 5;
    private static final int MAX_STATE_EVENTS = 10;

    private static final Map<String, Set<String>> READ_ARGUMENTS = Map.of(
            "listSecurityFindings", Set.of("severity", "status", "host", "keyword", "page", "size"),
            "getSecurityFinding", Set.of("id"));

    private static final Map<String, Set<String>> WRITE_ARGUMENTS = Map.of(
            "createOrUpdateSecurityFinding", Set.of("title", "description", "severity", "type",
                    "confidence", "agentId", "location", "evidenceSummary", "evidenceTaskId", "jobId",
                    "verification", "remediation", "references"));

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

    public ToolCallback[] readCallbacks(AiToolContext context) {
        if (!topLevel(context)) return new ToolCallback[0];
        return checked(ToolCallbacks.from(new Read(context)), READ_ARGUMENTS);
    }

    public ToolCallback[] writeCallbacks(AiToolContext context) {
        if (context.executionMode() != com.easyshell.server.ai.context.ChatExecutionMode.BUILD) {
            return new ToolCallback[0];
        }
        if (writableScan(context).isEmpty()) return new ToolCallback[0];
        return checked(ToolCallbacks.from(new Write(context)), WRITE_ARGUMENTS);
    }

    private ToolCallback[] checked(ToolCallback[] callbacks, Map<String, Set<String>> arguments) {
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
                validateArguments(callback.getToolDefinition().name(), input, arguments);
                return callback.call(input);
            }
        }).toArray(ToolCallback[]::new);
    }

    private void validateArguments(String name, String input, Map<String, Set<String>> arguments) {
        try {
            JsonNode args = json.readTree(input);
            if (args == null || !args.isObject()) throw new IllegalArgumentException();
            Set<String> allowed = arguments.getOrDefault(name, Set.of());
            var fields = args.fieldNames();
            while (fields.hasNext()) {
                if (!allowed.contains(fields.next())) throw new IllegalArgumentException();
            }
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
        return session.isPresent()
                && session.get().getParentSessionId() == null
                && Objects.equals(context.userId(), session.get().getUserId());
    }

    private void requireTopLevel(AiToolContext context) {
        if (!topLevel(context)) {
            throw new BusinessException(403, "SECURITY_TOOL_DELEGATED_SESSION_DENIED");
        }
        users.requireActive(context.userId());
    }

    /** Registration predicate: only an active scan bound to this top-level session gets writes. */
    private Optional<HostSecurityScan> writableScan(AiToolContext context) {
        if (!topLevel(context)) return Optional.empty();
        return scans.findByActiveSessionId(context.sessionId())
                .filter(scan -> scan.getStatus() == null || !scan.getStatus().terminal())
                .filter(scan -> Objects.equals(context.userId(), scan.getActorUserId()));
    }

    /** The write call resolves the scan again; the model never supplies a scan id. */
    private HostSecurityScan requireActiveScan(AiToolContext context) {
        requireTopLevel(context);
        HostSecurityScan scan = scans.findByActiveSessionId(context.sessionId())
                .filter(candidate -> candidate.getStatus() == null || !candidate.getStatus().terminal())
                .orElseThrow(() -> new BusinessException(409,
                        "NO_ACTIVE_SECURITY_SCAN: 先发起安全扫描"));
        if (!Objects.equals(context.userId(), scan.getActorUserId())) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        return scan;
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

    private final class Read {
        private final AiToolContext context;

        private Read(AiToolContext context) {
            this.context = context;
        }

        @Tool(description = "List host security findings from the shared register. Read-only; returns only bounded summary fields and never task logs or scripts.")
        public String listSecurityFindings(
                @ToolParam(description = "Severity filter: HIGH, MEDIUM or LOW", required = false) String severity,
                @ToolParam(description = "Disposition filter such as OPEN, RESOLVED, ACCEPTED or FALSE_POSITIVE", required = false) String status,
                @ToolParam(description = "Exact host agent id filter", required = false) String host,
                @ToolParam(description = "Keyword matched against title, asset and location", required = false) String keyword,
                @ToolParam(description = "Zero-based page index", required = false) Integer page,
                @ToolParam(description = "Page size, 1 to 50", required = false) Integer size) {
            requireTopLevel(context);
            int safePage = page == null ? 0 : Math.max(page, 0);
            int safeSize = size == null ? DEFAULT_PAGE_SIZE : Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
            return output.encode(queries.findings(severity, status, host, keyword, null, safePage, safeSize));
        }

        @Tool(description = "Read one host security finding with bounded description, evidence summaries and the newest observations/state events. Full task logs and verification/remediation scripts are never returned.")
        public String getSecurityFinding(@ToolParam(description = "Finding id") Long id) {
            requireTopLevel(context);
            if (id == null || id <= 0) throw new BusinessException(400, "id is required");
            HostSecurityFinding finding = findingRepository.findById(id)
                    .orElseThrow(() -> new BusinessException(404, "FINDING_NOT_FOUND"));

            List<HostSecurityObservation> latest = observations
                    .findTop5ByFindingIdOrderByReceivedAtDescIdDesc(id);
            List<HostSecurityStateEvent> latestEvents = stateEvents
                    .findTop10ByFindingIdOrderByCreatedAtDescIdAsc(id);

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
            view.put("hasVerification", hasJson(finding.getVerificationJson()));
            view.put("hasRemediation", hasJson(finding.getRemediationJson()));
            view.put("references", references(finding.getReferencesJson()));
            view.put("firstSeenAt", finding.getFirstSeenAt());
            view.put("lastSeenAt", finding.getLastSeenAt());
            view.put("resolvedAt", finding.getResolvedAt());
            view.put("acceptedUntil", finding.getAcceptedUntil());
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
                view.put("observedAt", observation.getObservedAt());
                view.put("receivedAt", observation.getReceivedAt());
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
                view.put("createdAt", event.getCreatedAt());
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

        @Tool(description = "Create or update a finding in the security register of the active scan bound to this chat session. Server injects actor, scan, host generation and source. Provide evidenceTaskId whenever the observation came from a Shell task; it may be omitted only for a LOW+INFORMATION reminder without a script. This tool never generates or executes scripts.")
        public String createOrUpdateSecurityFinding(
                @ToolParam(description = "Finding title, at most 255 characters") String title,
                @ToolParam(description = "What was observed and why it matters") String description,
                @ToolParam(description = "Severity: HIGH, MEDIUM or LOW") String severity,
                @ToolParam(description = "Type: VULNERABILITY, CONFIGURATION, SUSPICIOUS_BEHAVIOR, EXPOSURE or INFORMATION") String type,
                @ToolParam(description = "Confidence: CONFIRMED, LIKELY or NEEDS_REVIEW", required = false) String confidence,
                @ToolParam(description = "Exact host agent id from the frozen scan targets") String agentId,
                @ToolParam(description = "Service, port, path or process location", required = false) String location,
                @ToolParam(description = "Bounded evidence summary; never paste full logs or secrets") String evidenceSummary,
                @ToolParam(description = "Completed task id that produced the evidence", required = false) String evidenceTaskId,
                @ToolParam(description = "Job id inside the evidence task", required = false) String jobId,
                @ToolParam(description = "Optional verification description as structured data; stored, never executed", required = false) Map<String, Object> verification,
                @ToolParam(description = "Optional remediation description as structured data; stored, never executed", required = false) Map<String, Object> remediation,
                @ToolParam(description = "Optional external references", required = false) List<HostSecurityReference> references) {
            HostSecurityScan scan = requireActiveScan(context);
            HostSecuritySeverity parsedSeverity = severity(severity);
            HostSecurityFindingType parsedType = findingType(type);
            HostSecurityConfidence parsedConfidence = confidence(confidence);
            boolean noTask = evidenceTaskId == null || evidenceTaskId.isBlank();
            if (noTask && !(parsedSeverity == HostSecuritySeverity.LOW
                    && parsedType == HostSecurityFindingType.INFORMATION)) {
                throw new BusinessException(400,
                        "EVIDENCE_TASK_REQUIRED: only LOW+INFORMATION reminders may omit evidenceTaskId");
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
                    null,
                    references,
                    verification,
                    remediation,
                    evidenceTaskId,
                    jobId,
                    evidenceSummary,
                    currentToolCallId(),
                    null,
                    HostSecurityObservationSource.AI);
            HostSecurityFindingUpsertResult result = findings.createOrUpdate(command);

            Map<String, Object> view = new LinkedHashMap<>();
            view.put("findingId", result.finding().getId());
            view.put("created", result.created());
            view.put("observationId", result.observationId());
            view.put("disposition", result.finding().getDisposition());
            view.put("severity", result.finding().getSeverity());
            view.put("version", result.finding().getVersion());
            return output.encode(view);
        }
    }
}
