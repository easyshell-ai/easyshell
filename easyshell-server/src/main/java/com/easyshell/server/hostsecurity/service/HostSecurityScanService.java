package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.agent.AgentExecutionResolver;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.dto.AiModelSelection;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService;
import com.easyshell.server.ai.service.ChatLaunch;
import com.easyshell.server.ai.service.ChatModelAvailability;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.ChatTurnService;
import com.easyshell.server.ai.service.ProviderConnectionService;
import com.easyshell.server.ai.service.SessionTitleService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTargetId;
import com.easyshell.server.hostsecurity.model.HostSecurityLaunchState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanCreateRequest;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationEvent;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AgentConnectionProbe;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Scan admission, explicit manual start/stop, and terminal projection. Manual idempotency is
 * actor-scoped: the same Idempotency-Key and canonical request returns the same scan; a different
 * request under the same key is a conflict. Manual start uses a deterministic submission key per
 * scan id through {@link AiChatSubmissionService} after re-checking durable session/run facts so
 * historical unstarted scans (#11/#12) can be started safely once without ever re-dispatching an
 * UNKNOWN or already-submitted run.
 */
@Slf4j
@Service
public class HostSecurityScanService {
    public static final String SUMMARY_INSTRUCTION = "在结束调查前调用 summarizeSecurityInvestigation，提交简明结论、检查范围、主要发现、未覆盖范围和建议；不要把未验证的结论当成事实。";

    public static boolean isPlanningOnly(HostSecurityScan scan, ObjectMapper json) {
        if (scan.getScanType() != HostSecurityScanType.SCHEDULED) return false;
        JsonNode definition = HostSecurityJson.readTree(json, scan.getDefinitionSnapshotJson());
        return definition != null && "PLAN".equals(definition.path("securityPolicy").path("executionMode").asText());
    }
    static final int MAX_TARGETS = 50;
    private static final int MAX_OBJECTIVE = 2000;
    private static final int MAX_SCOPE = 2000;
    public static final String MANUAL_START_KEY_PREFIX = "security-scan-start:";
    private static final Set<String> ACTIVE_WAITS = Set.of(AiChatContinuationService.WAITING,
            AiChatContinuationService.READY, AiChatContinuationService.RESUMING);

    private final HostSecurityScanRepository scans;
    private final HostSecurityScanTargetRepository targets;
    private final HostIdentityService identities;
    private final HostSecurityScanAdmissionWriter writer;
    private final ObjectMapper json;
    private final LiteUserAccess users;
    private final AuditLogService audit;
    private final AiChatSessionRepository sessions;

    private ApplicationEventPublisher events;
    private AgentRepository agents;
    private HostSecurityObservationRepository observations;
    private AiChatSubmissionRepository submissionLedger;
    private AiChatSubmissionService chatSubmissions;
    private AiChatService chatService;
    private AiChatRuns chatRuns;
    private ChatNotificationService chatNotifications;
    private ChatTurnService chatTurns;
    private AiChatContinuationService continuations;
    private AiScheduleOccurrenceService occurrences;
    private com.easyshell.server.service.DispatchConfirmationService confirmations;
    private AgentExecutionResolver agentResolver;
    private ProviderConnectionService providers;
    private AgentConnectionProbe agentConnections;
    private JdbcTemplate jdbc;
    private HostSecurityEvidence scopedEvidence;

    @Autowired
    public void setScopedEvidence(HostSecurityEvidence scopedEvidence) {
        this.scopedEvidence = scopedEvidence;
    }
    private TransactionTemplate txTemplate;

    public HostSecurityScanService(HostSecurityScanRepository scans,
                                   HostSecurityScanTargetRepository targets,
                                   HostIdentityService identities,
                                   HostSecurityScanAdmissionWriter writer,
                                   ObjectMapper json,
                                   LiteUserAccess users,
                                   AuditLogService audit,
                                   AiChatSessionRepository sessions) {
        this.scans = scans;
        this.targets = targets;
        this.identities = identities;
        this.writer = writer;
        this.json = json;
        this.users = users;
        this.audit = audit;
        this.sessions = sessions;
    }

    /** Optional in unit tests; production publishes after-commit notification events. */
    @Autowired(required = false)
    public void setEvents(ApplicationEventPublisher events) {
        this.events = events;
    }

    @Autowired(required = false)
    public void setAgents(AgentRepository agents) {
        this.agents = agents;
    }

    @Autowired(required = false)
    public void setObservations(HostSecurityObservationRepository observations) {
        this.observations = observations;
    }

    @Autowired
    public void setSubmissionLedger(@Lazy AiChatSubmissionRepository submissionLedger) {
        this.submissionLedger = submissionLedger;
    }

    @Autowired(required = false)
    public void setChatSubmissions(@Lazy AiChatSubmissionService chatSubmissions) {
        this.chatSubmissions = chatSubmissions;
    }

    @Autowired(required = false)
    public void setChatService(@Lazy AiChatService chatService) {
        this.chatService = chatService;
    }

    @Autowired(required = false)
    public void setChatRuns(@Lazy AiChatRuns chatRuns) {
        this.chatRuns = chatRuns;
    }

    @Autowired(required = false)
    public void setChatNotifications(@Lazy ChatNotificationService chatNotifications) {
        this.chatNotifications = chatNotifications;
    }

    @Autowired(required = false)
    public void setChatTurns(@Lazy ChatTurnService chatTurns) {
        this.chatTurns = chatTurns;
    }

    @Autowired(required = false)
    public void setContinuations(@Lazy AiChatContinuationService continuations) {
        this.continuations = continuations;
    }

    @Autowired
    public void setOccurrences(AiScheduleOccurrenceService occurrences) {
        this.occurrences = occurrences;
    }

    @Autowired(required = false)
    public void setConfirmations(
            @Lazy com.easyshell.server.service.DispatchConfirmationService confirmations) {
        this.confirmations = confirmations;
    }

    @Autowired
    public void setAgentResolver(AgentExecutionResolver agentResolver) {
        this.agentResolver = agentResolver;
    }

    @Autowired
    public void setProviders(@Lazy ProviderConnectionService providers) {
        this.providers = providers;
    }

    /** Live socket preflight; dispatch still revalidates the credential and identity. */
    @Autowired(required = false)
    public void setAgentConnections(AgentConnectionProbe agentConnections) {
        this.agentConnections = agentConnections;
    }

    @Autowired(required = false)
    public void setJdbc(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        if (transactionManager != null) {
            this.txTemplate = new TransactionTemplate(transactionManager);
        }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public HostSecurityScan create(HostSecurityScanCreateRequest request, String idempotencyKey,
                                   ActiveUser actor, String clientIp) {
        return create(request, idempotencyKey, actor, clientIp, null, null);
    }

    /** Read the actor's manual receipt only. Never infer one from a similar session or retry its start. */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public HostSecurityScan submitted(String idempotencyKey, ActiveUser actor) {
        requireActor(actor);
        users.requireActive(actor.id());
        return admission(actor.id(), submissionDigest(idempotencyKey), null)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
    }

    private static void requireActor(ActiveUser actor) {
        if (actor == null || actor.id() == null || actor.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
    }

    /** Only an explicit-session request supplies an ID. Both POST modes require an exact digest. */
    private record ManualRequest(String sessionId, String digest) {}

    private Optional<HostSecurityScan> admission(Long actorId, String digest, ManualRequest request) {
        var found = scans.findByActorUserIdAndSubmissionKeyDigest(actorId, digest);
        if (found.isEmpty()) return found;
        var scan = found.get();
        if (scan.getId() == null || scan.getScanType() != HostSecurityScanType.MANUAL || scan.getScheduledTaskId() != null
                || scan.getOccurrenceId() != null || scan.getActiveScheduleKey() != null
                || !actorId.equals(scan.getActorUserId()) || blankToNull(scan.getAiSessionId()) == null
                || (scan.getActiveSessionId() != null && !scan.getAiSessionId().equals(scan.getActiveSessionId()))
                || !digest.equals(scan.getSubmissionKeyDigest())) {
            if (request == null) return Optional.empty();
            throw new BusinessException(409, "IDEMPOTENCY_CONFLICT");
        }
        if (request != null && (!request.digest().equals(scan.getRequestDigest())
                || request.sessionId() != null && !request.sessionId().equals(scan.getAiSessionId()))) {
            throw new BusinessException(409, "IDEMPOTENCY_CONFLICT");
        }
        var definition = HostSecurityJson.readTree(json, scan.getDefinitionSnapshotJson());
        if (definition != null && definition.has("targets")) {
            requireAdmittedTargets(definition, frozenGenerations(scan.getId(), targets.findByScanId(scan.getId())));
        }
        return found;
    }

    private static Map<String, Long> frozenGenerations(Long scanId, List<HostSecurityScanTarget> rows) {
        if (rows == null || rows.isEmpty() || rows.size() > MAX_TARGETS) {
            throw new BusinessException(409, "SCAN_TARGET_MISMATCH");
        }
        var frozen = new LinkedHashMap<String, Long>();
        for (var row : rows) {
            var id = row.getId();
            if (id == null || !scanId.equals(id.getScanId()) || id.getAgentId() == null || id.getAgentId().isBlank()
                    || id.getGeneration() == null || id.getGeneration() <= 0
                    || frozen.put(id.getAgentId(), id.getGeneration()) != null) {
                throw new BusinessException(409, "SCAN_TARGET_MISMATCH");
            }
        }
        return frozen;
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public HostSecurityScan create(HostSecurityScanCreateRequest request, String idempotencyKey,
                                   ActiveUser actor, String clientIp, String draftId, Long draftVersion) {
        requireActor(actor);
        users.requireActive(actor.id());
        if (request == null) throw new BusinessException(400, "Scan request is required");
        if (!request.isSessionSelectionValid()) throw new BusinessException(400, "INVALID_SCAN_SESSION");
        boolean createSession = Boolean.TRUE.equals(request.getCreateSession());
        String sessionId = createSession ? null : required(request.getAiSessionId(), "aiSessionId", 64);
        if (sessionId != null) requireOwnedSession(sessionId, actor.id());
        String sessionTitle = blankToNull(request.getSessionTitle());
        String objective = required(request.getObjective(), "objective", MAX_OBJECTIVE);
        String scope = optional(request.getScope(), "scope", MAX_SCOPE);
        List<String> agentIds = normalizeTargets(request.getTargetAgentIds());

        String keyDigest = submissionDigest(idempotencyKey);
        var selection = new AiModelSelection(request.getProvider(), request.getModel(), request.getReasoningEffort());
        var confirmation = new HostSecurityScanAdmissionWriter.Confirmation(
                idempotencyKey, draftId, draftVersion, request.getAutoApprove(),
                createSession ? Objects.requireNonNullElse(sessionTitle, SessionTitleService.DEFAULT_TITLE) : null,
                selection.provider() == null ? null : selection);
        Map<String, Object> requestSnapshot = new LinkedHashMap<>();
        requestSnapshot.put("schemaVersion", 1);
        requestSnapshot.put("objective", objective);
        requestSnapshot.put("scope", scope);
        requestSnapshot.put("targetAgentIds", agentIds);
        String requestedAgentKey = blankToNull(request.getAgentKey());
        if (requestedAgentKey != null) requestSnapshot.put("agentKey", requestedAgentKey);
        // Omit inherited settings so a retry of a pre-upgrade request retains its digest.
        selection.addOverridesTo(requestSnapshot);
        String requestJson = HostSecurityJson.toJson(json, requestSnapshot);
        // The original request snapshot is shared in scan details. Bind private choices to the
        // receipt only; an ordinary pre-upgrade request retains its exact original digest.
        String requestDigest;
        if (!createSession && draftId == null && confirmation.autoApprove() == null) {
            requestDigest = HostSecurityJson.sha256(requestJson);
        } else {
            var confirmed = new LinkedHashMap<>(requestSnapshot);
            if (createSession) {
                confirmed.put("createSession", true);
                if (sessionTitle != null) confirmed.put("sessionTitle", sessionTitle);
            } else {
                confirmed.put("aiSessionId", sessionId);
            }
            if (draftId != null) {
                confirmed.put("draftId", draftId);
                confirmed.put("draftVersion", draftVersion);
            }
            if (confirmation.autoApprove() != null) confirmed.put("autoApprove", confirmation.autoApprove());
            requestDigest = HostSecurityJson.sha256(HostSecurityJson.toJson(json, confirmed));
        }

        var submitted = new ManualRequest(sessionId, requestDigest);
        var idempotent = admission(actor.id(), keyDigest, submitted);
        if (idempotent.isPresent()) return idempotent.get();
        if (sessionId != null) {
            boolean reserved = scans.findByActiveSessionId(sessionId).isPresent();
            if (reserved || chatRuns != null && chatRuns.activeRunId(sessionId) != null) {
                // A concurrent admission can commit between the original key and session reads.
                var winner = admission(actor.id(), keyDigest, submitted);
                if (winner.isPresent()) return winner.get();
                throw new BusinessException(409, reserved ? "SESSION_ALREADY_SCANNING" : "SCAN_SESSION_ALREADY_HAS_ACTIVITY");
            }
        }

        if (selection.provider() != null) {
            if (!ChatModelAvailability.available(jdbc, selection.provider(), selection.model(), false)) {
                throw new BusinessException(400, "SCAN_MODEL_UNAVAILABLE");
            }
            providers.resolveRuntime(selection.provider(), selection.model());
        }
        requireConnectedTargets(agentIds);
        Map<String, Agent> agentMap = loadAgents(agentIds);
        Map<String, Long> active = identities.activeGenerations(agentIds);
        Map<String, Long> generations = new LinkedHashMap<>();
        List<Map<String, Object>> targetSnapshots = new ArrayList<>();
        for (String agentId : agentIds) {
            Long generation = active.get(agentId);
            if (generation == null) {
                throw new BusinessException(400, "TARGET_NOT_ACTIVE: " + agentId);
            }
            generations.put(agentId, generation);
            Map<String, Object> target = new LinkedHashMap<>();
            target.put("agentId", agentId);
            target.put("generation", generation);
            Agent agent = agentMap.get(agentId);
            if (agent != null) {
                String hostname = blankToNull(agent.getHostname());
                String ip = effectiveIp(agent);
                if (hostname != null) target.put("hostname", hostname);
                if (ip != null) target.put("ip", ip);
            }
            targetSnapshots.add(target);
        }
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("schemaVersion", 1);
        definition.put("scanType", HostSecurityScanType.MANUAL.name());
        definition.put("toolPolicy", "HOST_SECURITY_H1");
        definition.put("requiresAiSummary", true);
        if (agentResolver != null) {
            if ("default".equals(requestedAgentKey)) throw new BusinessException(400, "INVALID_INVESTIGATION_AGENT");
            var slot = agentResolver.primary(requestedAgentKey);
            if (!slot.canBePrimary()) throw new BusinessException(409, "INVESTIGATION_AGENT_UNAVAILABLE");
            definition.put("agentKey", slot.key());
            definition.put("agentDisplayName", slot.displayName());
        }
        selection.addOverridesTo(definition);
        definition.put("targets", targetSnapshots);
        String definitionJson = HostSecurityJson.toJson(json, definition);

        HostSecurityScan scan = new HostSecurityScan();
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setActorUserId(actor.id());
        scan.setAiSessionId(sessionId);
        scan.setActiveSessionId(sessionId);
        scan.setSubmissionKeyDigest(keyDigest);
        scan.setRequestDigest(requestDigest);
        scan.setStatus(HostSecurityScanStatus.PENDING);
        scan.setCoverage("NOT_STARTED");
        scan.setRequestSnapshotJson(requestJson);
        scan.setDefinitionSnapshotJson(definitionJson);

        try {
            return writer.admit(scan, Map.copyOf(generations), confirmation, actor.username(), clientIp);
        } catch (DataIntegrityViolationException | HostSecurityScanAdmissionWriter.SessionReserved race) {
            var existing = admission(actor.id(), keyDigest, submitted);
            if (existing.isPresent()) return existing.get();
            if (race instanceof HostSecurityScanAdmissionWriter.SessionReserved reservedSession) throw reservedSession;
            if (sessionId != null && scans.findByActiveSessionId(sessionId).isPresent()) {
                throw new BusinessException(409, "SESSION_ALREADY_SCANNING");
            }
            throw new BusinessException(409, "SCAN_ADMISSION_CONFLICT");
        }
    }

    /**
     * Explicit, idempotent start of a MANUAL investigation. Before submitting an AI run, the
     * server re-verifies the scan row, {@code ai_chat_submission}, active/finalized runs,
     * continuations, session messages and frozen target generations. An already-running or
     * finished scan returns its factual state; an UNKNOWN submission is never re-dispatched.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public HostSecurityScan start(Long scanId, ActiveUser actor, String clientIp) {
        requireActor(actor);
        users.requireActive(actor.id());
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!Objects.equals(scan.getActorUserId(), actor.id())) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (scan.getScanType() != HostSecurityScanType.MANUAL) {
            throw new BusinessException(400, "SCHEDULED_SCAN_MANAGED_BY_SCHEDULER");
        }
        if (scan.getStatus() != null && scan.getStatus().terminal()) {
            return scan;
        }
        if (scan.getStatus() == HostSecurityScanStatus.RUNNING
                || scan.getStatus() == HostSecurityScanStatus.WAITING) {
            return scan;
        }
        if (scan.getAiRunId() != null && !scan.getAiRunId().isBlank()) {
            requireKnownLaunch(scan);
            return reconcileStartedManual(scan.getId(), actor.id(), scan.getAiRunId(), clientIp);
        }

        String startKey = manualStartKey(scan.getId());
        if (chatSubmissions != null) {
            AiChatSubmissionService.Result prior = lookupSubmissionQuietly(actor.id(), startKey);
            if (prior != null) {
                if ("ASSOCIATED".equals(prior.status()) && prior.runId() != null) {
                    return requireBoundSubmission(scan, prior);
                }
                // UNKNOWN: submission may already have started; never re-dispatch.
                audit.log(actor.id(), actor.username(), "SECURITY_SCAN_START_UNKNOWN",
                        "host_security_scan", String.valueOf(scan.getId()),
                        "reason=prior_submission_unknown", clientIp, "unknown");
                return scans.findById(scan.getId()).orElse(scan);
            }
        }

        String activeRunId = chatRuns == null ? null : chatRuns.activeRunId(scan.getAiSessionId());
        if (activeRunId != null) {
            throw new BusinessException(409, "SCAN_SESSION_ALREADY_HAS_ACTIVITY");
        }

        SessionEvidence evidence = inspectSessionEvidence(scan.getId(), scan.getAiSessionId());
        if (evidence.hasWaitingContinuation() || evidence.hasRun()
                || evidence.messageCount() > 0 || evidence.observationCount() > 0) {
            throw new BusinessException(409,
                    "SCAN_SESSION_ALREADY_HAS_ACTIVITY: 该调查会话已有历史记录，请打开详情或对话核对，不自动重复启动");
        }
        // A partial legacy binding can survive even after its chat evidence has been pruned.
        requireKnownLaunch(scan);
        return submitManual(scan, actor, clientIp, startKey, null);
    }

    /** A retry is a separate actor command, fenced by the exact failed attempt it replaces. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public HostSecurityScan resume(Long scanId, String expectedRunId, ActiveUser actor, String clientIp) {
        requireActor(actor);
        users.requireActive(actor.id());
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        var scan = scans.findById(scanId).orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!actor.id().equals(scan.getActorUserId())) throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        requireFailedAttempt(scan, expectedRunId, null);
        if (chatRuns != null && chatRuns.activeRunId(scan.getAiSessionId()) != null) {
            throw new BusinessException(409, "SCAN_SESSION_ALREADY_HAS_ACTIVITY");
        }
        return submitManual(scan, actor, clientIp, retryKey(scanId, expectedRunId), expectedRunId);
    }

    static String retryKey(Long scanId, String failedRunId) {
        return "security-scan-resume:" + scanId + ":" + HostSecurityJson.sha256(failedRunId);
    }

    private HostSecurityScan submitManual(HostSecurityScan scan, ActiveUser actor, String clientIp, String startKey,
                                          String failedRunId) {
        Long scanId = scan.getId();
        List<HostSecurityScanTarget> frozenTargets = targets.findByScanId(scan.getId());
        if (frozenTargets == null || frozenTargets.isEmpty()) {
            throw new BusinessException(400, "SCAN_HAS_NO_TARGETS");
        }
        var frozen = frozenGenerations(scanId, frozenTargets);
        JsonNode definition = HostSecurityJson.readTree(json, scan.getDefinitionSnapshotJson());
        requireAdmittedTargets(definition, frozen);
        List<String> targetAgentIds = List.copyOf(frozen.keySet());
        Map<String, Long> active = identities.activeGenerations(targetAgentIds);
        for (String agentId : targetAgentIds) {
            Long currentGen = active.get(agentId);
            if (currentGen == null) {
                throw new BusinessException(409, "TARGET_NOT_ACTIVE: " + agentId);
            }
            if (!currentGen.equals(frozen.get(agentId))) {
                throw new BusinessException(409, "TARGET_GENERATION_CHANGED: " + agentId);
            }
        }
        requireConnectedTargets(targetAgentIds);

        if (chatSubmissions == null) {
            throw new BusinessException(503, "AI_SUBMISSION_UNAVAILABLE");
        }

        AiChatRequest chatReq = buildManualChatRequest(scan, targetAgentIds, definition);
        if (failedRunId != null) {
            chatReq.setMessage("继续上次失败的调查。先核对已有证据，不重复执行已完成或结果未知的任务。\n" + chatReq.getMessage());
        }
        var start = new ChatLaunch.Investigation(scanId, actor.id(), scan.getAiSessionId(), failedRunId, null);
        var submitted = chatSubmissions.submitInvestigation(
                chatReq, start, startKey, clientIp, (runId, sessionId) -> inTx(() -> failedRunId == null
                        ? bindInitialRun(scanId, actor.id(), sessionId, runId, clientIp, frozen)
                        : bindRetry(scan, actor, failedRunId, sessionId, runId, frozen, clientIp)));
        if ("ASSOCIATED".equals(submitted.status()) && submitted.runId() != null) {
            return requireBoundSubmission(scan, submitted);
        }
        audit.log(actor.id(), actor.username(), "SECURITY_SCAN_START_UNKNOWN",
                "host_security_scan", String.valueOf(scan.getId()),
                "reason=submission_unknown", clientIp, "unknown");
        if (failedRunId != null) throw new BusinessException(409, "SCAN_RESUME_OUTCOME_UNKNOWN");
        return scans.findById(scan.getId()).orElse(scan);
    }

    private HostSecurityScan requireBoundSubmission(HostSecurityScan scan, AiChatSubmissionService.Result submitted) {
        HostSecurityScan persisted = scans.findById(scan.getId()).orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!scan.getAiSessionId().equals(submitted.sessionId()) || !submitted.runId().equals(persisted.getAiRunId())) {
            // The submission may belong to another caller using the same key, or the pre-run
            // binding may have failed. Never adopt it after subscription could have begun.
            throw new BusinessException(409, "SCAN_SUBMISSION_NOT_BOUND");
        }
        return persisted;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public HostSecurityScan bindInitialRun(Long scanId, Long actorId, String sessionId, String runId, String clientIp,
                                          Map<String, Long> expected) {
        var scan = scans.lockById(scanId).orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (scan.getStatus() != HostSecurityScanStatus.PENDING || scan.getAiRunId() != null || scan.getAiTurnId() != null
                || scan.getFirstAiRunId() != null || scan.getFirstAiTurnId() != null
                || !Objects.equals(scan.getActorUserId(), actorId) || !Objects.equals(scan.getAiSessionId(), sessionId)
                || !Objects.equals(scan.getActiveSessionId(), sessionId) || runId == null || runId.isBlank()) {
            throw new BusinessException(409, "SCAN_RUN_BINDING_CONFLICT");
        }
        // Chat captures its scope after preflight. Refuse a replacement before the source can subscribe.
        if (!frozenGenerations(scanId, targets.findByScanId(scanId)).equals(expected)) {
            throw new BusinessException(409, "SCAN_TARGET_MISMATCH");
        }
        writer.lockGenerations(expected);
        scan.setAiRunId(runId);
        markRunning(scan, actorId, clientIp);
        setTargetState(scanId, HostSecurityScanTargetState.RUNNING);
        return scan;
    }

    /**
     * Requests cancellation of an active investigation through the existing chat cancellation
     * mechanism. Already-dispatched host shell jobs are not rolled back automatically; callers
     * receive the current scan state and in-flight count via {@link HostSecurityQueryService}.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public HostSecurityScan stop(Long scanId, ActiveUser actor, String clientIp) {
        if (actor == null || actor.id() == null || actor.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        users.requireActive(actor.id());
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!Objects.equals(scan.getActorUserId(), actor.id())) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (scan.getStatus() != null && scan.getStatus().terminal()) {
            return scan;
        }
        String scanTurnId = scan.getAiTurnId();
        while (true) {
            // Check every attempt, including a successor that won a continuation race.
            requireKnownLaunch(scan);
            String runId = blankToNull(scan.getAiRunId());
            // WAITING is published after quiescence. Its continuation, not the finished run,
            // owns the next action and must be retired in the scan close transaction.
            boolean running = runId != null && scan.getStatus() != HostSecurityScanStatus.WAITING;
            boolean signalled = false;
            if (running && chatService != null) {
                try {
                    chatService.stopRun(runId, actor.id());
                    signalled = true;
                } catch (RuntimeException unavailable) {
                    log.debug("Chat run stop skipped or already ended scan={} run={} class={}",
                            scanId, runId, unavailable.getClass().getSimpleName());
                }
            }
            boolean stillActive = running && chatRuns != null
                    && runId.equals(chatRuns.activeRunId(scan.getAiSessionId()));
            HostSecurityScan current = inTx(() -> {
                if (stillActive) {
                    var locked = scans.lockById(scanId)
                            .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
                    requireKnownLaunch(locked);
                    // A card may already exist while the run is draining, before WAITING_INPUT.
                    if (locked.getStatus() == HostSecurityScanStatus.RUNNING && runId.equals(locked.getAiRunId())) {
                        retireWait(locked, scanWait(locked), false);
                    }
                    if (locked.getStatus() != HostSecurityScanStatus.WAITING) return locked;
                }
                return closeScan(scanId, HostSecurityScanStatus.CANCELLED, runId, scanTurnId,
                        CloseCause.USER_STOP, "user-stop", clientIp);
            });
            if (!current.getStatus().terminal() && !Objects.equals(runId, current.getAiRunId())
                    && Objects.equals(scanTurnId, current.getAiTurnId())) {
                scan = current;
                continue;
            }
            audit.logSync(actor.id(), actor.username(), "SECURITY_SCAN_STOP",
                    "host_security_scan", String.valueOf(scanId),
                    "run=" + (runId == null ? "none" : runId) + ";signalled=" + signalled
                            + ";runStillActive=" + stillActive, clientIp, "success");
            return current;
        }
    }

    private ScanLaunchFacts launchFacts(HostSecurityScan scan) {
        long evidence = scan.getStatus() == HostSecurityScanStatus.PENDING && scan.getAiRunId() == null
                && observations != null ? observations.countByScanId(scan.getId()) : 0;
        return ScanLaunchFacts.resolve(scan, evidence, submissionLedger, chatRuns, jdbc);
    }

    private void requireKnownLaunch(HostSecurityScan scan) {
        if (launchFacts(scan).state() == HostSecurityLaunchState.UNKNOWN) {
            throw new BusinessException(409, "SCAN_SUBMISSION_NOT_BOUND");
        }
    }

    private AiChatContinuationService.Row scanWait(HostSecurityScan scan) {
        if (continuations == null || scan.getAiRunId() == null) return null;
        return continuations.findScanWait(scan.getAiSessionId(), scan.getActorUserId(), scan.getAiRunId());
    }

    /** Return the winning handoff/answer if this close lost the continuation race. */
    private AiChatContinuationService.Row retireWait(HostSecurityScan scan, AiChatContinuationService.Row wait,
                                                    boolean expired) {
        if (wait == null || wait.successorRunId() != null) return wait;
        if (!ACTIVE_WAITS.contains(wait.state())) return null;
        boolean changed = "RISK_CONFIRMATION".equals(wait.waitKind())
                ? confirmations.cancelScanApproval(wait.waitRef(), scan.getActorUserId(), scan.getAiSessionId(),
                        scan.getAiRunId(), expired)
                : continuations.finishScanWait(wait, expired);
        if (changed) return null;
        // A locking read sees the winner even at REPEATABLE READ.
        var winner = continuations.lockedByWaitRef(wait.waitRef());
        return winner != null && (winner.successorRunId() != null || ACTIVE_WAITS.contains(winner.state()))
                ? winner : null;
    }

    private void closeTurnAfterCommit(HostSecurityScan scan, String reason) {
        if (chatTurns == null || scan.getAiRunId() == null) return;
        String session = scan.getAiSessionId();
        String run = scan.getAiRunId();
        Runnable close = () -> chatTurns.markWaitClosed(session, run, "CANCELLED", reason);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { close.run(); }
            });
        } else close.run();
    }

    private String turnIdForRun(String runId) {
        if (runId == null || runId.isBlank() || chatTurns == null) return null;
        try {
            ChatTurnService.Turn turn = chatTurns.findByRun(runId);
            return turn == null ? null : turn.id();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    public static String manualStartKey(Long scanId) {
        return MANUAL_START_KEY_PREFIX + scanId;
    }

    public record ScheduledAdmission(HostSecurityScan scan, boolean created) { }

    /**
     * Scheduled admission uses the occurrence key as the idempotency key, freezes the target
     * generations resolved for that occurrence and reserves the schedule until a terminal event.
     */
    public ScheduledAdmission admitScheduled(Long actorUserId, String actorName, String sessionId,
                                             HostSecurityScanAdmissionWriter.ScheduleRef schedule, String occurrenceId,
                                             String occurrenceKey, String requestSnapshotJson,
                                             String definitionSnapshotJson,
                                             List<HostSecurityScanAdmissionWriter.TargetGeneration> frozenTargets,
                                             String clientIp) {
        if (actorUserId == null || actorUserId <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (schedule == null || schedule.id() <= 0 || schedule.version() < 1) {
            throw new BusinessException(400, "scheduledTaskId is required");
        }
        long scheduledTaskId = schedule.id();
        String stableKey = required(occurrenceKey, "occurrenceKey", 96);
        String session = required(sessionId, "aiSessionId", 64);
        String occurrence = required(occurrenceId, "occurrenceId", 64);
        if (requestSnapshotJson == null || definitionSnapshotJson == null) {
            throw new BusinessException(400, "Scan snapshots are required");
        }
        requireOwnedSession(session, actorUserId);
        String keyDigest = submissionDigest(stableKey);
        String requestDigest = HostSecurityJson.sha256(requestSnapshotJson);

        var idempotent = scans.findByActorUserIdAndSubmissionKeyDigest(actorUserId, keyDigest);
        if (idempotent.isPresent()) {
            return new ScheduledAdmission(replay(idempotent.get(), requestDigest), false);
        }
        if (scans.findByActiveSessionId(session).isPresent()) {
            throw new BusinessException(409, "SCAN_OVERLAP");
        }
        if (frozenTargets == null || frozenTargets.isEmpty()) {
            throw new BusinessException(400, "Scheduled scan requires at least one frozen target");
        }
        if (frozenTargets.size() > MAX_TARGETS) {
            throw new BusinessException(400, "At most 50 targets are allowed");
        }

        HostSecurityScan scan = new HostSecurityScan();
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setActorUserId(actorUserId);
        scan.setAiSessionId(session);
        scan.setActiveSessionId(session);
        scan.setSubmissionKeyDigest(keyDigest);
        scan.setRequestDigest(requestDigest);
        scan.setStatus(HostSecurityScanStatus.PENDING);
        scan.setCoverage("NOT_STARTED");
        scan.setRequestSnapshotJson(requestSnapshotJson);
        scan.setDefinitionSnapshotJson(definitionSnapshotJson);
        scan.setScheduledTaskId(scheduledTaskId);
        scan.setOccurrenceId(occurrence);
        scan.setActiveScheduleKey(scheduleKey(scheduledTaskId));

        try {
            return new ScheduledAdmission(
                    writer.admitScheduled(schedule, scan, frozenTargets, actorName, clientIp), true);
        } catch (DataIntegrityViolationException race) {
            var existing = scans.findByActorUserIdAndSubmissionKeyDigest(actorUserId, keyDigest);
            if (existing.isPresent()) {
                return new ScheduledAdmission(replay(existing.get(), requestDigest), false);
            }
            if (scans.findByActiveSessionId(session).isPresent()) {
                throw new BusinessException(409, "SCAN_OVERLAP");
            }
            throw new BusinessException(409, "SCAN_OVERLAP");
        }
    }

    private void requireFailedAttempt(HostSecurityScan scan, String expectedRun, String registeringRun) {
        if (!retryableAttempt(jdbc, scan, expectedRun, registeringRun)) {
            throw new BusinessException(409, "SCAN_NOT_RESUMABLE");
        }
    }

    static boolean retryableAttempt(JdbcTemplate jdbc, HostSecurityScan scan, String expectedRun, String registeringRun) {
        if (scan.getScanType() != HostSecurityScanType.MANUAL || scan.getScheduledTaskId() != null
                || scan.getOccurrenceId() != null || scan.getActiveScheduleKey() != null
                || scan.getStatus() != HostSecurityScanStatus.FAILED || scan.getFinishedAt() == null
                || scan.getActiveSessionId() != null || expectedRun == null || expectedRun.isBlank()
                || !expectedRun.equals(scan.getAiRunId()) || scan.getAiTurnId() == null || jdbc == null) {
            return false;
        }
        // FAILED at the scan level can also mean interrupted, unknown, or completed without
        // evidence. Only a confirmed failure of the latest owned turn and attempt is retryable.
        var failed = jdbc.queryForList("""
                SELECT r.run_id FROM ai_chat_run_snapshot r
                JOIN ai_chat_run_attempt a ON a.run_id=r.run_id AND a.session_id=r.session_id
                JOIN ai_chat_turn t ON t.id=a.turn_id AND t.session_id=a.session_id
                JOIN ai_chat_session s ON s.id=t.session_id AND s.user_id=t.user_id
                WHERE r.run_id=? AND r.session_id=? AND r.status='FAILED' AND r.finished=TRUE
                  AND a.status='FAILED' AND a.finished_at IS NOT NULL
                  AND (a.last_error IS NULL OR a.last_error='FAILED')
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_attempt b
                                  WHERE b.turn_id=a.turn_id AND b.attempt_no>a.attempt_no)
                  AND t.id=? AND t.user_id=? AND t.status='FAILED' AND t.active_run_id IS NULL
                  AND t.finished_at IS NOT NULL AND (t.last_error IS NULL OR t.last_error='FAILED')
                  AND s.archived_at IS NULL AND s.parent_session_id IS NULL AND s.resource_agent_id IS NULL
                  AND s.review_incident_ref IS NULL
                  AND NOT EXISTS (SELECT 1 FROM host_security_scan h
                                  WHERE h.active_session_id=s.id OR (h.ai_session_id=s.id AND h.id>?))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_continuation c WHERE c.session_id=s.id
                                  AND c.state IN ('WAITING','READY','RESUMING'))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_turn u WHERE u.session_id=s.id AND u.id<>t.id
                                  AND (u.finished_at IS NULL OR u.created_at>t.created_at
                                       OR (u.created_at=t.created_at AND u.id>t.id)))
                  AND NOT EXISTS (SELECT 1 FROM ai_chat_run_snapshot x WHERE x.session_id=s.id
                                  AND x.run_id<>? AND (x.run_order>r.run_order OR x.finished=FALSE))
                """, String.class, expectedRun, scan.getAiSessionId(), scan.getAiTurnId(), scan.getActorUserId(),
                scan.getId(), registeringRun == null ? "" : registeringRun);
        return failed.equals(List.of(expectedRun));
    }

    private HostSecurityScan bindRetry(HostSecurityScan previous, ActiveUser actor, String failedRun, String sessionId,
                                       String runId, Map<String, Long> frozen, String clientIp) {
        var scan = scans.lockById(previous.getId()).orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!actor.id().equals(scan.getActorUserId()) || !scan.getAiSessionId().equals(sessionId)
                || !Objects.equals(previous.getAiTurnId(), scan.getAiTurnId())
                || runId == null || runId.isBlank() || runId.equals(failedRun)) {
            throw new BusinessException(409, "SCAN_RUN_BINDING_CONFLICT");
        }
        users.requireActive(actor.id());
        requireFailedAttempt(scan, failedRun, runId);
        if (jdbc.queryForList("""
                SELECT r.run_id FROM ai_chat_run_snapshot r
                JOIN ai_chat_submission k ON k.run_id=r.run_id AND k.session_id=r.session_id
                WHERE r.run_id=? AND r.session_id=? AND r.status='RUNNING' AND r.finished=FALSE
                  AND k.user_id=? AND k.state='ASSOCIATED' AND k.key_digest=?
                """, String.class, runId, sessionId, actor.id(), submissionDigest(retryKey(scan.getId(), failedRun)))
                .size() != 1) {
            throw new BusinessException(409, "SCAN_RUN_BINDING_CONFLICT");
        }
        if (!frozen.equals(frozenGenerations(scan.getId(), targets.findByScanId(scan.getId())))) {
            throw new BusinessException(409, "SCAN_TARGET_MISMATCH");
        }
        writer.lockGenerations(frozen);
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        scan.setActiveSessionId(sessionId);
        scan.setAiRunId(runId);
        scan.setAiTurnId(null); // Only the exact newly registered run can attach its turn.
        scan.setFinishedAt(null);
        if (scan.getStartedAt() == null) scan.setStartedAt(LocalDateTime.now());
        scans.saveAndFlush(scan);
        setTargetState(scan.getId(), HostSecurityScanTargetState.RUNNING);
        audit.logSync(actor.id(), actor.username(),
                "SECURITY_SCAN_RESUME", "host_security_scan", String.valueOf(scan.getId()),
                "from=FAILED;previous=" + failedRun + ";run=" + runId, clientIp, "success");
        return scan;
    }

    /** A resumed turn is executing again; only a scan already bound to this turn may move. */
    @Transactional
    public HostSecurityScan markTurnRunning(Long scanId, String runId, String turnId, String clientIp) {
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.lockById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (scan.getStatus() != HostSecurityScanStatus.RUNNING && scan.getStatus() != HostSecurityScanStatus.WAITING) {
            return scan;
        }
        if (turnId == null || runId == null || (scan.getAiTurnId() == null
                ? !runId.equals(scan.getAiRunId()) : !turnId.equals(scan.getAiTurnId()))) return scan;
        boolean successor = !runId.equals(scan.getAiRunId());
        if (!successor && (scan.getStatus() == HostSecurityScanStatus.WAITING || scan.getAiTurnId() != null)) return scan;
        if (successor) {
            var handoff = continuations == null ? null
                    : continuations.findScanWait(scan.getAiSessionId(), scan.getActorUserId(), scan.getAiRunId());
            if (handoff != null && handoff.successorRunId() == null) {
                // A stop may have lost the handoff race after its repeatable-read snapshot.
                handoff = continuations.lockedByWaitRef(handoff.waitRef());
            }
            if (handoff == null || !runId.equals(handoff.successorRunId())) return scan;
        }
        if (successor && scan.getOccurrenceId() != null) {
            occurrences.resumedScan(scan, runId);
        }
        scan.setAiRunId(runId);
        scan.setAiTurnId(turnId);
        if (scan.getStatus() == HostSecurityScanStatus.RUNNING) {
            scans.saveAndFlush(scan);
            return scan;
        }
        HostSecurityScanStatus before = scan.getStatus();
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        if (scan.getStartedAt() == null) scan.setStartedAt(LocalDateTime.now());
        scans.saveAndFlush(scan);
        setTargetState(scan.getId(), HostSecurityScanTargetState.RUNNING);
        audit.logSync(scan.getActorUserId(), actorName(scan.getActorUserId()),
                "SECURITY_SCAN_START", "host_security_scan", String.valueOf(scan.getId()),
                "from=" + before + ";source=chat-turn", clientIp, "success");
        return scan;
    }

    /** A run that ended in WAITING_INPUT keeps the schedule occupied and the session bound. */
    @Transactional
    public HostSecurityScan markWaiting(Long scanId, String clientIp) {
        return markWaiting(scanId, null, clientIp);
    }

    @Transactional
    public HostSecurityScan markWaiting(Long scanId, String runId, String clientIp) {
        return markWaiting(scanId, runId, null, clientIp);
    }

    @Transactional
    public HostSecurityScan markWaiting(Long scanId, String runId, String turnId, String clientIp) {
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.lockById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (scan.getStatus() != null && scan.getStatus().terminal()) return scan;
        if (scan.getStatus() == HostSecurityScanStatus.WAITING) return scan;
        if (runId != null && !runId.equals(scan.getAiRunId())
                || turnId != null && scan.getAiTurnId() != null && !turnId.equals(scan.getAiTurnId())) return scan;
        if (scan.getOccurrenceId() != null) occurrences.waitingScan(scan);
        if (runId != null && !runId.isBlank()) {
            scan.setAiRunId(runId.trim());
        }
        if (turnId != null && !turnId.isBlank()) scan.setAiTurnId(turnId.trim());
        else if (runId != null && !runId.isBlank() && scan.getAiTurnId() == null) {
            String resolved = turnIdForRun(runId);
            if (resolved != null) scan.setAiTurnId(resolved);
        }
        HostSecurityScanStatus before = scan.getStatus();
        scan.setStatus(HostSecurityScanStatus.WAITING);
        if (scan.getStartedAt() == null) scan.setStartedAt(LocalDateTime.now());
        scans.saveAndFlush(scan);
        setTargetState(scan.getId(), HostSecurityScanTargetState.WAITING);
        audit.log(scan.getActorUserId(), actorName(scan.getActorUserId()),
                "SECURITY_SCAN_WAITING", "host_security_scan", String.valueOf(scan.getId()),
                "from=" + before, clientIp, "success");
        String dedupeRun = runId != null && !runId.isBlank() ? runId : "v" + scan.getVersion();
        notifyInAppAfterCommit(scan, "主机安全调查等待处理",
                "调查 #" + scan.getId() + " 需要你的确认或回答，点击打开调查详情处理。",
                "security:scan:" + scan.getId() + ":waiting:" + dedupeRun);
        return scan;
    }

    /** Backward-compatible entry point for scheduled terminal projection. */
    @Transactional
    public HostSecurityScan closeScheduled(Long scanId, HostSecurityScanStatus status,
                                           String reason, String clientIp) {
        return closeScan(scanId, status, null, reason, clientIp);
    }

    /**
     * Terminal run projection for both SCHEDULED and MANUAL scans. WAITING is not terminal;
     * terminal events alone clear the active session/schedule keys and record finished_at.
     */
    @Transactional
    public HostSecurityScan closeScan(Long scanId, HostSecurityScanStatus status,
                                      String runId, String reason, String clientIp) {
        return closeScan(scanId, status, runId, null, reason, clientIp);
    }

    @Transactional
    public HostSecurityScan closeScan(Long scanId, HostSecurityScanStatus status,
                                      String runId, String turnId, String reason, String clientIp) {
        return closeScan(scanId, status, runId, turnId, CloseCause.RESULT, reason, clientIp);
    }

    @Transactional
    public HostSecurityScan expireWait(Long scanId, String runId, String turnId, String code, String clientIp) {
        return closeScan(scanId, HostSecurityScanStatus.PARTIAL, runId, turnId, CloseCause.WAIT_EXPIRED, code, clientIp);
    }

    private enum CloseCause { RESULT, USER_STOP, WAIT_EXPIRED }

    private HostSecurityScan closeScan(Long scanId, HostSecurityScanStatus status, String runId, String turnId,
                                       CloseCause cause, String reason, String clientIp) {
        if (status == null || !status.terminal()) {
            throw new BusinessException(400, "Only a terminal status may close a scan");
        }
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.lockById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (scan.getStatus() != null && scan.getStatus().terminal()) return scan;
        boolean userStop = cause == CloseCause.USER_STOP;
        boolean expired = cause == CloseCause.WAIT_EXPIRED;
        // A claim can commit between the initial read and acquisition of the scan lock.
        if (userStop) requireKnownLaunch(scan);
        if (((runId != null || userStop || expired) && !Objects.equals(runId, scan.getAiRunId()))
                || (scan.getAiTurnId() != null && turnId != null && !scan.getAiTurnId().equals(turnId))) return scan;

        var wait = scanWait(scan);
        if (expired && wait != null && AiChatContinuationService.EXPIRED.equals(wait.state())) {
            // Reconciliation reports a generic expiry. Only the exact wait identifies what expired.
            reason = switch (wait.waitKind()) {
                case "QUESTION" -> "QUESTION_EXPIRED";
                case "RISK_CONFIRMATION" -> "CONFIRMATION_EXPIRED";
                default -> reason;
            };
        }
        var winner = retireWait(scan, wait, expired);
        if (winner != null) {
            if (expired) return scan;
            // Admission commits both the successor and its turn before publishing RUNNING.
            if (userStop && winner.successorRunId() != null) {
                return markTurnRunning(scanId, winner.successorRunId(), scan.getAiTurnId(), clientIp);
            }
            // A restart can lose RUNNING after admission. Only a terminal fact for the same
            // turn can close its committed successor; an old run event or poll cannot.
            if (winner.successorRunId() == null || turnId == null || !turnId.equals(scan.getAiTurnId())
                    || chatTurns == null) return scan;
            var attempts = chatTurns.attempts(turnId);
            if (attempts.isEmpty()) return scan;
            var last = attempts.get(attempts.size() - 1);
            if (!last.finished() || !winner.successorRunId().equals(last.runId())) return scan;
            runId = last.runId();
        }

        // A completed run without any assistant text is not a completed investigation.
        // Only downgrade when the snapshot is available; an unavailable snapshot must not
        // turn a real completion into a failure after a restart.
        if (status == HostSecurityScanStatus.COMPLETED && runId != null && !runId.isBlank()
                && chatRuns != null) {
            try {
                AiChatRuns.Snapshot snapshot = chatRuns.snapshot(runId);
                if (scan.getAiSummary() == null && snapshot != null && (snapshot.content() == null || snapshot.content().isBlank())) {
                    status = HostSecurityScanStatus.FAILED;
                    reason = "completion-without-summary";
                }
            } catch (RuntimeException unavailable) {
                log.debug("Cannot verify investigation summary scan={} run={} class={}",
                        scanId, runId, unavailable.getClass().getSimpleName());
            }
        }
        JsonNode definition = HostSecurityJson.readTree(json, scan.getDefinitionSnapshotJson());
        List<HostSecurityScanTarget> scanTargets = targets.findByScanId(scan.getId());
        if (scanTargets == null) scanTargets = List.of();
        boolean planningOnly = isPlanningOnly(scan, json);
        Set<HostSecurityScanTargetId> covered = planningOnly ? Set.of() : completionCoverage(scan, scanTargets);
        if (status == HostSecurityScanStatus.COMPLETED && planningOnly) {
            status = HostSecurityScanStatus.PARTIAL;
            reason = scan.getAiSummary() == null ? "completion-without-ai-summary" : "planning-only-no-host-checks";
        }
        if (status == HostSecurityScanStatus.COMPLETED) {
            if (covered.isEmpty()) {
                status = HostSecurityScanStatus.FAILED;
                reason = "completion-without-target-evidence";
            } else if (covered.size() < scanTargets.size()) {
                status = HostSecurityScanStatus.PARTIAL;
                reason = "completion-partial-targets:" + covered.size() + "/" + scanTargets.size();
            }
        }
        if (status == HostSecurityScanStatus.COMPLETED && definition != null
                && definition.path("requiresAiSummary").asBoolean() && scan.getAiSummary() == null) {
            status = HostSecurityScanStatus.PARTIAL;
            reason = "completion-without-ai-summary";
        }

        HostSecurityScanStatus before = scan.getStatus();
        if (scan.getOccurrenceId() != null) {
            if (expired) occurrences.waitingExpiredScan(scan, reason);
            else occurrences.finishScan(scan, status, runId == null ? scan.getAiRunId() : runId,
                    status == HostSecurityScanStatus.COMPLETED ? null : reason);
        }
        if (runId != null && !runId.isBlank()) {
            scan.setAiRunId(runId.trim());
        }
        if (turnId != null && !turnId.isBlank()) scan.setAiTurnId(turnId.trim());
        else if (runId != null && !runId.isBlank() && scan.getAiTurnId() == null) {
            String resolved = turnIdForRun(runId);
            if (resolved != null) scan.setAiTurnId(resolved);
        }
        scan.setStatus(status);
        scan.setActiveSessionId(null);
        scan.setActiveScheduleKey(null);
        if (scan.getStartedAt() == null) scan.setStartedAt(LocalDateTime.now());
        scan.setFinishedAt(LocalDateTime.now());
        scans.saveAndFlush(scan);
        HostSecurityScanTargetState targetState = switch (status) {
            case COMPLETED -> HostSecurityScanTargetState.COMPLETED;
            case PARTIAL -> HostSecurityScanTargetState.PARTIAL;
            case CANCELLED -> HostSecurityScanTargetState.CANCELLED;
            default -> HostSecurityScanTargetState.FAILED;
        };
        for (HostSecurityScanTarget target : scanTargets) {
            if (covered.contains(target.getId())) target.setState(HostSecurityScanTargetState.COMPLETED);
            else if (target.getState() != HostSecurityScanTargetState.COMPLETED) target.setState(targetState);
        }
        targets.saveAll(scanTargets);
        targets.flush();
        if (expired || userStop) {
            closeTurnAfterCommit(scan, expired ? "WAIT_EXPIRED" : "STOPPED_BY_USER");
        }
        audit.log(scan.getActorUserId(), actorName(scan.getActorUserId()),
                "SECURITY_SCAN_FINISH", "host_security_scan", String.valueOf(scan.getId()),
                "from=" + before + ";to=" + status + ";targets=" + targetState
                        + (reason == null || reason.isBlank() ? "" : ";reason=" + bounded(reason)),
                clientIp, "success");
        publishTerminal(scan, status, expired);
        publishInAppTerminal(scan, status, expired);
        return scan;
    }

    /**
     * Only scheduled scans emit policy-routed external lifecycle notifications. SCAN_COMPLETED is
     * an internal fact in the policy contract; FAILED/PARTIAL/WAITING_EXPIRED are routable.
     */
    private void publishTerminal(HostSecurityScan scan, HostSecurityScanStatus status, boolean waitingExpired) {
        if (events == null || scan.getScanType() != HostSecurityScanType.SCHEDULED) return;
        String eventType = switch (status) {
            case COMPLETED -> HostSecurityNotificationEvent.SCAN_COMPLETED;
            case FAILED -> HostSecurityNotificationEvent.SCAN_FAILED;
            case PARTIAL -> HostSecurityNotificationEvent.SCAN_PARTIAL;
            default -> null;
        };
        if (eventType == null) return;
        String suffix = waitingExpired ? "waiting-expired" : status.name().toLowerCase(Locale.ROOT);
        String eventId = "scan:" + scan.getId() + ":" + suffix;
        String summary = "扫描 #" + scan.getId() + " " + switch (status) {
            case COMPLETED -> "已完成";
            case FAILED -> "失败";
            case PARTIAL -> waitingExpired ? "等待确认过期，部分完成" : "部分完成";
            default -> status.name();
        };
        events.publishEvent(HostSecurityNotificationEvent.scan(eventId, eventId, scan.getId(),
                HostSecuritySeverity.HIGH, eventType, summary, scan.getActorUserId()));
    }

    /**
     * Minimum guaranteed in-app feedback (both manual and scheduled scans) via existing
     * {@link ChatNotificationService} without requiring external notification channels.
     */
    private void publishInAppTerminal(HostSecurityScan scan, HostSecurityScanStatus status, boolean waitingExpired) {
        if (chatNotifications == null || status == HostSecurityScanStatus.CANCELLED) return;
        String title = switch (status) {
            case COMPLETED -> "主机安全调查已完成";
            case PARTIAL -> "主机安全调查部分完成";
            case FAILED -> "主机安全调查未完成";
            default -> null;
        };
        if (title == null) return;
        long findingCount = observations == null ? 0L : observations.countDistinctFindingIdsByScanId(scan.getId());
        String body = switch (status) {
            case COMPLETED -> findingCount > 0
                    ? "调查 #" + scan.getId() + " 已完成，登记 " + findingCount + " 项风险，点击查看详情。"
                    : "调查 #" + scan.getId() + " 已完成，本次调查范围内未登记风险。";
            case PARTIAL -> waitingExpired
                    ? "调查 #" + scan.getId() + " 等待确认超时，已按部分完成归档。"
                    : "调查 #" + scan.getId() + " 部分完成，请打开详情查看未完成范围。";
            default -> "调查 #" + scan.getId() + " 执行失败，请打开详情核对原因。";
        };
        String suffix = waitingExpired ? "waiting-expired" : status.name().toLowerCase(Locale.ROOT);
        notifyInAppAfterCommit(scan, title, body, "security:scan:" + scan.getId() + ":" + suffix);
    }

    private void notifyInAppAfterCommit(HostSecurityScan scan, String title, String body, String dedupeKey) {
        if (chatNotifications == null || scan.getActorUserId() == null) return;
        Long actorId = scan.getActorUserId();
        String sessionId = scan.getAiSessionId();
        Long scanId = scan.getId();
        Runnable task = () -> {
            try {
                chatNotifications.securityScanLifecycle(actorId, sessionId, scanId, title, body, dedupeKey);
            } catch (RuntimeException ignored) {
                log.warn("In-app security lifecycle notification failed scan={}", scanId);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private HostSecurityScan reconcileStartedManual(Long scanId, Long actorUserId, String runId, String clientIp) {
        return inTx(() -> {
            HostSecurityScan current = scans.findById(scanId)
                    .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
            if (current.getAiRunId() != null && !current.getAiRunId().equals(runId)) return current;
            String turnId = null;
            if (runId != null && !runId.isBlank()) {
                current.setAiRunId(runId.trim());
                turnId = turnIdForRun(runId);
                if (turnId != null) current.setAiTurnId(turnId);
            }
            if (current.getStatus() != null && current.getStatus().terminal()) {
                scans.save(current);
                return current;
            }
            if (current.getStatus() == HostSecurityScanStatus.WAITING) {
                scans.save(current);
                return current;
            }
            // The run can finish before this booking write. Never leave a started scan RUNNING
            // because its terminal event arrived while the scan/run binding was still absent.
            String ended = finalizedRunStatus(runId);
            if (ended != null) {
                scans.saveAndFlush(current);
                if ("WAITING_INPUT".equals(ended)) {
                    return markWaiting(scanId, runId, turnId, clientIp);
                }
                HostSecurityScanStatus mapped = switch (ended) {
                    case "COMPLETED" -> HostSecurityScanStatus.COMPLETED;
                    case "CANCELLED" -> HostSecurityScanStatus.CANCELLED;
                    default -> HostSecurityScanStatus.FAILED;
                };
                return closeScan(scanId, mapped, runId, turnId, "reconciled-run:" + ended, clientIp);
            }
            boolean alreadyRunning = current.getStatus() == HostSecurityScanStatus.RUNNING;
            markRunning(current, actorUserId, clientIp);
            if (alreadyRunning && runId != null && !runId.isBlank()) {
                scans.save(current);
            }
            setTargetState(current.getId(), HostSecurityScanTargetState.RUNNING);
            return current;
        });
    }

    private String finalizedRunStatus(String runId) {
        if (chatRuns == null || runId == null || runId.isBlank()) return null;
        try {
            var snapshot = chatRuns.snapshot(runId);
            return snapshot != null && snapshot.finalized() ? snapshot.status() : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private AiChatSubmissionService.Result lookupSubmissionQuietly(Long userId, String key) {
        try {
            return chatSubmissions.lookup(userId, key);
        } catch (BusinessException missing) {
            if (missing.getCode() == 404) return null;
            throw missing;
        }
    }

    private record SessionEvidence(boolean hasWaitingContinuation, boolean hasRun,
                                   int messageCount, long observationCount) {
    }

    private SessionEvidence inspectSessionEvidence(Long scanId, String sessionId) {
        long obsCount = observations == null ? 0L : observations.countByScanId(scanId);
        if (jdbc == null) {
            int msgCount = sessions.findById(sessionId)
                    .map(s -> s.getMessageCount() == null ? 0 : s.getMessageCount()).orElse(0);
            return new SessionEvidence(false, false, msgCount, obsCount);
        }
        boolean waitingCont = Boolean.TRUE.equals(jdbc.query(
                "SELECT 1 FROM ai_chat_continuation WHERE session_id=? AND state IN ('WAITING','READY','RESUMING') LIMIT 1",
                (java.sql.ResultSet rs) -> Boolean.valueOf(rs.next()), sessionId));
        boolean hasRun = Boolean.TRUE.equals(jdbc.query(
                "SELECT 1 FROM ai_chat_run_snapshot WHERE session_id=? LIMIT 1",
                (java.sql.ResultSet rs) -> Boolean.valueOf(rs.next()), sessionId));
        Integer msgCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_chat_message WHERE session_id=?", Integer.class, sessionId);
        return new SessionEvidence(waitingCont, hasRun, msgCount == null ? 0 : msgCount, obsCount);
    }

    private static void requireAdmittedTargets(JsonNode definition, Map<String, Long> frozen) {
        // Legacy admissions can lack a target snapshot. A recorded one must agree with every persisted pair.
        if (definition == null || !definition.has("targets")) return;
        JsonNode admitted = definition.path("targets");
        if (!admitted.isArray() || admitted.size() != frozen.size()) {
            throw new BusinessException(409, "SCAN_TARGET_MISMATCH");
        }
        var remaining = new HashMap<>(frozen);
        for (var target : admitted) {
            var generation = target.path("generation");
            if (!generation.isIntegralNumber() || !generation.canConvertToLong()
                    || !remaining.remove(target.path("agentId").textValue(), generation.longValue())) {
                throw new BusinessException(409, "SCAN_TARGET_MISMATCH");
            }
        }
    }

    private AiChatRequest buildManualChatRequest(HostSecurityScan scan, List<String> targetAgentIds, JsonNode definition) {
        JsonNode reqNode = HostSecurityJson.readTree(json, scan.getRequestSnapshotJson());
        String objective = reqNode != null && reqNode.hasNonNull("objective")
                ? reqNode.get("objective").asText() : "对目标主机进行安全风险排查";
        String scope = reqNode != null && reqNode.hasNonNull("scope")
                ? reqNode.get("scope").asText() : null;

        Map<String, Agent> agentMap = loadAgents(targetAgentIds);
        List<String> targetLines = new ArrayList<>();
        for (String agentId : targetAgentIds) {
            Agent a = agentMap.get(agentId);
            if (a != null) {
                String name = blankToNull(a.getHostname());
                String ip = effectiveIp(a);
                targetLines.add((name != null ? name : agentId)
                        + (ip != null ? " (" + ip + ", id=" + agentId + ")" : " (id=" + agentId + ")"));
            } else {
                targetLines.add(agentId);
            }
        }

        StringBuilder msg = new StringBuilder();
        msg.append("请对以下目标服务器执行安全调查（仅调查，不主动修改或修复配置；所有检查命令仍遵守平台风控）：\n");
        msg.append("目标主机：").append(String.join("；", targetLines)).append("\n");
        msg.append("调查关注点：").append(objective.trim()).append("\n");
        if (scope != null && !scope.isBlank()) {
            msg.append("调查范围与限制：").append(scope.trim()).append("\n");
        }
        msg.append("\n执行要求：\n")
                .append("1. 基于实际主机检查证据通过 createOrUpdateSecurityFinding 登记发现的风险，")
                .append("填写定级理由（severityRationale）和成立条件（attackScenario）；证据不足时在总结中说明。已有风险复用 findingId，新风险使用不依赖标题的 findingKey。\n")
                .append("2. 对需要验证或修复的风险，优先通过 saveSecurityFindingScript（或 verification/remediation 结构化脚本字段）保存可审阅的验证脚本（VERIFY）与修复方案（REMEDIATE），不要直接执行修复操作。\n")
                .append("3. ").append(SUMMARY_INSTRUCTION);

        AiChatRequest chat = new AiChatRequest();
        chat.setSessionId(scan.getAiSessionId());
        chat.setMessage(msg.toString());
        chat.setTargetAgentIds(targetAgentIds);
        chat.setExecutionMode(ChatExecutionMode.BUILD);
        chat.setEnableTools(true);
        String agentKey = definition == null ? null : blankToNull(definition.path("agentKey").asText(null));
        if (agentKey != null && agentResolver != null && !agentResolver.primary(agentKey).canBePrimary()) {
            throw new BusinessException(409, "INVESTIGATION_AGENT_UNAVAILABLE");
        }
        chat.setAgentKey(agentKey);
        if (reqNode != null) {
            chat.setProvider(reqNode.path("provider").asText(null));
            chat.setModel(reqNode.path("model").asText(null));
            chat.setReasoningEffort(reqNode.path("reasoningEffort").asText(null));
        }
        return chat;
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        if (txTemplate != null) {
            return txTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    private Map<String, Agent> loadAgents(List<String> agentIds) {
        if (agents == null || agentIds == null || agentIds.isEmpty()) return Map.of();
        Map<String, Agent> map = new HashMap<>();
        for (Agent agent : agents.findAllById(agentIds)) {
            if (agent != null && agent.getId() != null) map.put(agent.getId(), agent);
        }
        return map;
    }

    private Set<HostSecurityScanTargetId> completionCoverage(HostSecurityScan scan, List<HostSecurityScanTarget> frozen) {
        if (scopedEvidence == null || frozen.isEmpty()) return Set.of();
        try {
            var targetIds = frozen.stream().map(HostSecurityScanTarget::getId).collect(Collectors.toSet());
            return scopedEvidence.evidence(scan, frozen).stream().map(HostSecurityEvidence.Evidence::target)
                    .filter(targetIds::contains).collect(Collectors.toUnmodifiableSet());
        } catch (RuntimeException unavailable) {
            log.debug("Cannot evaluate investigation coverage scan={} class={}",
                    scan.getId(), unavailable.getClass().getSimpleName());
            return Set.of();
        }
    }

    private void requireConnectedTargets(List<String> agentIds) {
        if (agentConnections == null || agentIds == null) return;
        for (String agentId : agentIds) {
            if (!agentConnections.isConnected(agentId)) {
                throw new BusinessException(409, "TARGET_NOT_CONNECTED: " + agentId);
            }
        }
    }

    public static String effectiveIp(Agent agent) {
        if (agent == null) return null;
        String ip = blankToNull(agent.getIp());
        if (ip != null) return ip;
        ip = blankToNull(agent.getReportedIp());
        if (ip != null) return ip;
        return blankToNull(agent.getConnectionIp());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private void setTargetState(Long scanId, HostSecurityScanTargetState state) {
        List<HostSecurityScanTarget> scanTargets = targets.findByScanId(scanId);
        if (scanTargets == null) scanTargets = List.of();
        scanTargets.stream().filter(target -> target.getState() != HostSecurityScanTargetState.COMPLETED)
                .forEach(target -> target.setState(state));
        targets.saveAll(scanTargets);
        targets.flush();
    }

    private String actorName(Long actorUserId) {
        try { return users.requireActive(actorUserId).getUsername(); }
        catch (RuntimeException unavailable) { return "account:" + actorUserId; }
    }

    private static String scheduleKey(Long scheduledTaskId) {
        return "scheduled_task:" + scheduledTaskId;
    }

    private static String bounded(String value) {
        return value.substring(0, Math.min(500, value.length()));
    }

    /**
     * An explicit run start moves the investigation to RUNNING. Repeated
     * calls are idempotent and do not duplicate the start audit.
     */
    @Transactional
    public HostSecurityScan markRunning(Long scanId, Long actorUserId, String clientIp) {
        if (actorUserId == null || actorUserId <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        return markRunning(scan, actorUserId, clientIp);
    }

    @Transactional
    public HostSecurityScan markRunning(HostSecurityScan scan, Long actorUserId, String clientIp) {
        if (actorUserId == null || actorUserId <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (scan == null) throw new BusinessException(404, "SCAN_NOT_FOUND");
        if (!Objects.equals(scan.getActorUserId(), actorUserId)) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (scan.getStatus() != null && scan.getStatus().terminal()) {
            throw new BusinessException(409, "SCAN_ALREADY_FINISHED");
        }
        if (scan.getStatus() == HostSecurityScanStatus.RUNNING) {
            return scan;
        }

        var actor = users.requireActive(actorUserId);
        HostSecurityScanStatus before = scan.getStatus();
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        if (scan.getStartedAt() == null) scan.setStartedAt(LocalDateTime.now());
        scans.save(scan);
        audit.logSync(actorUserId, actor.getUsername(), "SECURITY_SCAN_START",
                "host_security_scan", String.valueOf(scan.getId()), "from=" + before, clientIp, "success");
        return scan;
    }

    /**
     * User-driven investigation record archive/end. Only the admitted scan actor may finish it;
     * completing or cancelling releases the one-active-scan-per-session binding without deleting history.
     */
    @Transactional
    public HostSecurityScan finish(Long scanId, ActiveUser actor, HostSecurityScanStatus status, String clientIp) {
        if (actor == null || actor.id() == null || actor.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (status != HostSecurityScanStatus.COMPLETED && status != HostSecurityScanStatus.CANCELLED) {
            throw new BusinessException(400, "Only COMPLETED or CANCELLED may finish a scan");
        }
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.lockById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!Objects.equals(scan.getActorUserId(), actor.id())) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (scan.getStatus() != null && scan.getStatus().terminal()) {
            throw new BusinessException(409, "SCAN_ALREADY_FINISHED");
        }
        var launch = launchFacts(scan);
        if (!launch.canArchive()) {
            throw new BusinessException(409, launch.state() == HostSecurityLaunchState.UNKNOWN
                    ? "SCAN_SUBMISSION_NOT_BOUND" : "SCAN_ACTIVE_STOP_FIRST");
        }
        // Manual finish and automatic chat projection share one terminal path: summary and
        // per-target evidence validation live in closeScan, not in a second writer.
        return closeScan(scanId, status, scan.getAiRunId(), null, null, clientIp);
    }

    private void requireOwnedSession(String sessionId, Long actorUserId) {
        sessions.findById(sessionId)
                .filter(candidate -> Objects.equals(candidate.getUserId(), actorUserId))
                .orElseThrow(() -> new BusinessException(404, "SESSION_NOT_FOUND"));
    }

    private static HostSecurityScan replay(HostSecurityScan scan, String requestDigest) {
        if (!requestDigest.equals(scan.getRequestDigest())) {
            throw new BusinessException(409, "IDEMPOTENCY_CONFLICT");
        }
        return scan;
    }

    private static List<String> normalizeTargets(List<String> raw) {
        if (raw == null || raw.isEmpty()) throw new BusinessException(400, "targetAgentIds is required");
        var unique = new LinkedHashSet<String>();
        for (String value : raw) {
            String agentId = required(value, "targetAgentIds", 64);
            unique.add(agentId);
        }
        if (unique.isEmpty()) throw new BusinessException(400, "targetAgentIds is required");
        if (unique.size() > MAX_TARGETS) throw new BusinessException(400, "At most 50 targets are allowed");
        return List.copyOf(new TreeSet<>(unique));
    }

    private static String required(String value, String field, int max) {
        if (value == null || value.isBlank()) throw new BusinessException(400, field + " is required");
        String normalized = value.trim();
        if (normalized.length() > max) throw new BusinessException(400, field + " is too long");
        return normalized;
    }

    private static String optional(String value, String field, int max) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim();
        if (normalized.length() > max) throw new BusinessException(400, field + " is too long");
        return normalized;
    }

    private static String submissionDigest(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{16,128}")) {
            throw new BusinessException(400,
                    "A valid Idempotency-Key header is required (16-128 ASCII token characters)");
        }
        return HostSecurityJson.sha256(key);
    }
}
