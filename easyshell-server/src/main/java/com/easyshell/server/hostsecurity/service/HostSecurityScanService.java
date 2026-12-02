package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.agent.AgentExecutionResolver;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.ChatTurnService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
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
import com.easyshell.server.service.AgentRuntimeService;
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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;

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
    static final int MAX_TARGETS = 50;
    private static final int MAX_OBJECTIVE = 2000;
    private static final int MAX_SCOPE = 2000;
    public static final String MANUAL_START_KEY_PREFIX = "security-scan-start:";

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
    private AiChatSubmissionService chatSubmissions;
    private AiChatService chatService;
    private AiChatRuns chatRuns;
    private ChatNotificationService chatNotifications;
    private ChatTurnService chatTurns;
    private AiChatContinuationService continuations;
    private com.easyshell.server.service.DispatchConfirmationService confirmations;
    private AgentExecutionResolver agentResolver;
    private AgentRuntimeService agentRuntime;
    private AgentConnectionProbe agentConnections;
    private JdbcTemplate jdbc;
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

    @Autowired(required = false)
    public void setConfirmations(
            @Lazy com.easyshell.server.service.DispatchConfirmationService confirmations) {
        this.confirmations = confirmations;
    }

    @Autowired
    public void setAgentResolver(AgentExecutionResolver agentResolver) {
        this.agentResolver = agentResolver;
    }

    /** Read-only mode preflight; the dispatch fence remains the authorization boundary. */
    @Autowired(required = false)
    public void setAgentRuntime(AgentRuntimeService agentRuntime) {
        this.agentRuntime = agentRuntime;
    }

    /** Live BOUND WebSocket preflight; dispatch still revalidates under the identity fence. */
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

    public HostSecurityScan create(HostSecurityScanCreateRequest request, String idempotencyKey,
                                   ActiveUser actor, String clientIp) {
        if (actor == null || actor.id() == null || actor.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (request == null) throw new BusinessException(400, "Scan request is required");
        String sessionId = required(request.getAiSessionId(), "aiSessionId", 64);
        requireOwnedSession(sessionId, actor.id());
        String objective = required(request.getObjective(), "objective", MAX_OBJECTIVE);
        String scope = optional(request.getScope(), "scope", MAX_SCOPE);
        List<String> agentIds = normalizeTargets(request.getTargetAgentIds());

        String keyDigest = submissionDigest(idempotencyKey);
        Map<String, Object> requestSnapshot = new LinkedHashMap<>();
        requestSnapshot.put("schemaVersion", 1);
        requestSnapshot.put("objective", objective);
        requestSnapshot.put("scope", scope);
        requestSnapshot.put("targetAgentIds", agentIds);
        String requestedAgentKey = blankToNull(request.getAgentKey());
        if (requestedAgentKey != null) requestSnapshot.put("agentKey", requestedAgentKey);
        String requestJson = HostSecurityJson.toJson(json, requestSnapshot);
        String requestDigest = HostSecurityJson.sha256(requestJson);

        var idempotent = scans.findByActorUserIdAndSubmissionKeyDigest(actor.id(), keyDigest);
        if (idempotent.isPresent()) {
            return replay(idempotent.get(), requestDigest);
        }
        var sessionConflict = scans.findByActiveSessionId(sessionId);
        if (sessionConflict.isPresent()) {
            throw new BusinessException(409, "SESSION_ALREADY_SCANNING");
        }

        requireBoundTargets(agentIds);
        requireConnectedBoundTargets(agentIds);
        Map<String, Agent> agentMap = loadAgents(agentIds);
        List<HostSecurityScanAdmissionWriter.TargetGeneration> frozen = new ArrayList<>();
        List<Map<String, Object>> targetSnapshots = new ArrayList<>();
        for (String agentId : agentIds) {
            OptionalLong generation = identities.activeGeneration(agentId);
            if (generation.isEmpty()) {
                throw new BusinessException(400, "TARGET_NOT_ACTIVE: " + agentId);
            }
            frozen.add(new HostSecurityScanAdmissionWriter.TargetGeneration(agentId, generation.getAsLong()));
            Map<String, Object> target = new LinkedHashMap<>();
            target.put("agentId", agentId);
            target.put("generation", generation.getAsLong());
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
        if (agentResolver != null) {
            if ("default".equals(requestedAgentKey)) throw new BusinessException(400, "INVALID_INVESTIGATION_AGENT");
            var slot = agentResolver.primary(requestedAgentKey);
            if (!slot.canBePrimary()) throw new BusinessException(409, "INVESTIGATION_AGENT_UNAVAILABLE");
            definition.put("agentKey", slot.key());
            definition.put("agentDisplayName", slot.displayName());
        }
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
            return writer.admit(scan, frozen, actor.username(), clientIp);
        } catch (DataIntegrityViolationException race) {
            var existing = scans.findByActorUserIdAndSubmissionKeyDigest(actor.id(), keyDigest);
            if (existing.isPresent()) return replay(existing.get(), requestDigest);
            if (scans.findByActiveSessionId(sessionId).isPresent()) {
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
            return reconcileStartedManual(scan.getId(), actor.id(), scan.getAiRunId(), clientIp);
        }

        String startKey = manualStartKey(scan.getId());
        if (chatSubmissions != null) {
            AiChatSubmissionService.Result prior = lookupSubmissionQuietly(actor.id(), startKey);
            if (prior != null) {
                if ("ASSOCIATED".equals(prior.status()) && prior.runId() != null) {
                    return reconcileStartedManual(scan.getId(), actor.id(), prior.runId(), clientIp);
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
            return reconcileStartedManual(scan.getId(), actor.id(), activeRunId, clientIp);
        }

        SessionEvidence evidence = inspectSessionEvidence(scan.getId(), scan.getAiSessionId());
        if (evidence.hasWaitingContinuation()) {
            return inTx(() -> markWaiting(scan.getId(), evidence.latestRunId(), clientIp));
        }
        if (evidence.latestRunId() != null && evidence.latestRunStatus() != null) {
            return reconcileHistoricalSessionRun(scan.getId(), evidence, clientIp);
        }
        if (evidence.messageCount() > 0 || evidence.observationCount() > 0) {
            throw new BusinessException(409,
                    "SCAN_SESSION_ALREADY_HAS_ACTIVITY: 该调查会话已有历史记录，请打开详情或对话核对，不自动重复启动");
        }

        List<HostSecurityScanTarget> frozenTargets = targets.findByScanId(scan.getId());
        if (frozenTargets == null || frozenTargets.isEmpty()) {
            throw new BusinessException(400, "SCAN_HAS_NO_TARGETS");
        }
        List<String> targetAgentIds = new ArrayList<>();
        for (HostSecurityScanTarget target : frozenTargets) {
            String agentId = target.getId().getAgentId();
            OptionalLong currentGen = identities.activeGeneration(agentId);
            if (currentGen.isEmpty()) {
                throw new BusinessException(409, "TARGET_NOT_ACTIVE: " + agentId);
            }
            if (currentGen.getAsLong() != target.getId().getGeneration()) {
                throw new BusinessException(409, "TARGET_GENERATION_CHANGED: " + agentId);
            }
            targetAgentIds.add(agentId);
        }
        requireBoundTargets(targetAgentIds);
        requireConnectedBoundTargets(targetAgentIds);

        if (chatSubmissions == null) {
            throw new BusinessException(503, "AI_SUBMISSION_UNAVAILABLE");
        }

        AiChatRequest chatReq = buildManualChatRequest(scan, targetAgentIds);
        AiChatSubmissionService.Result submitted = chatSubmissions.submit(
                chatReq, actor.id(), startKey, clientIp);
        if ("ASSOCIATED".equals(submitted.status()) && submitted.runId() != null) {
            return reconcileStartedManual(scan.getId(), actor.id(), submitted.runId(), clientIp);
        }
        audit.log(actor.id(), actor.username(), "SECURITY_SCAN_START_UNKNOWN",
                "host_security_scan", String.valueOf(scan.getId()),
                "reason=submission_unknown", clientIp, "unknown");
        return scans.findById(scan.getId()).orElse(scan);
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
        if (scan.getStatus() != null && scan.getStatus().terminal()) {
            return scan;
        }

        String runId = chatRuns == null ? null : chatRuns.activeRunId(scan.getAiSessionId());
        if (runId == null) runId = blankToNull(scan.getAiRunId());
        cancelWaitingRisk(scan.getAiSessionId(), actor);

        boolean stopSignalled = false;
        if (runId != null && chatService != null) {
            try {
                chatService.stopRun(runId, actor.id());
                stopSignalled = true;
            } catch (RuntimeException unavailable) {
                log.debug("Chat run stop skipped or already ended scan={} run={} class={}",
                        scanId, runId, unavailable.getClass().getSimpleName());
            }
        }

        String stillActive = chatRuns == null ? null : chatRuns.activeRunId(scan.getAiSessionId());
        audit.logSync(actor.id(), actor.username(), "SECURITY_SCAN_STOP",
                "host_security_scan", String.valueOf(scanId),
                "run=" + (runId == null ? "none" : runId)
                        + ";signalled=" + stopSignalled
                        + ";runStillActive=" + (stillActive != null),
                clientIp, "success");

        HostSecurityScan refreshed = scans.findById(scanId).orElse(scan);
        if (refreshed.getStatus() != null && refreshed.getStatus().terminal()) {
            return refreshed;
        }
        if (stillActive == null) {
            String finalRunId = runId;
            return inTx(() -> closeScan(scanId, HostSecurityScanStatus.CANCELLED, finalRunId,
                    "user-stop", clientIp));
        }
        return refreshed;
    }

    private String runStatus(String runId, String sessionId) {
        if (jdbc == null || runId == null || runId.isBlank()) return null;
        try {
            return jdbc.query("SELECT status FROM ai_chat_run_snapshot WHERE run_id=? AND session_id=?",
                    (rs, n) -> rs.getString(1), runId, sessionId).stream().findFirst().orElse(null);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private Long turnUserId(String turnId) {
        if (jdbc == null || turnId == null || turnId.isBlank()) return null;
        try {
            return jdbc.query("SELECT user_id FROM ai_chat_turn WHERE id=?",
                    (rs, n) -> rs.getLong(1), turnId).stream().findFirst().orElse(null);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** A user stop must also release a pending risk card; otherwise auto-approval could dispatch it later. */
    private void cancelWaitingRisk(String sessionId, ActiveUser actor) {
        if (sessionId == null || sessionId.isBlank()) return;
        if (continuations != null) {
            try {
                AiChatContinuationService.Row active = continuations.findActiveBySession(sessionId);
                if (active != null && "RISK_CONFIRMATION".equals(active.waitKind())
                        && active.waitRef() != null && confirmations != null) {
                    try {
                        confirmations.reject(active.waitRef(), actor.id());
                    } catch (RuntimeException alreadyDecided) {
                        // A human/auto decision may have won the race; the run stop still applies.
                    }
                }
                continuations.cancelActiveBySession(sessionId);
            } catch (RuntimeException unavailable) {
                log.debug("Waiting risk cancellation skipped session={} class={}", sessionId,
                        unavailable.getClass().getSimpleName());
            }
        }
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
                                             Long scheduledTaskId, String occurrenceId,
                                             String occurrenceKey, String requestSnapshotJson,
                                             String definitionSnapshotJson,
                                             List<HostSecurityScanAdmissionWriter.TargetGeneration> frozenTargets,
                                             String clientIp) {
        if (actorUserId == null || actorUserId <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (scheduledTaskId == null || scheduledTaskId <= 0) {
            throw new BusinessException(400, "scheduledTaskId is required");
        }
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
        requireBoundTargets(frozenTargets.stream()
                .map(HostSecurityScanAdmissionWriter.TargetGeneration::agentId).toList());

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
                    writer.admit(scan, frozenTargets, actorName, clientIp), true);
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

    /** Scheduler starts the existing chat run after admission; this only moves scan/target state. */
    @Transactional
    public HostSecurityScan markScheduledRunning(Long scanId, Long actorUserId, String clientIp) {
        return markScheduledRunning(scanId, actorUserId, null, clientIp);
    }

    @Transactional
    public HostSecurityScan markScheduledRunning(Long scanId, Long actorUserId, String runId, String clientIp) {
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!Objects.equals(scan.getActorUserId(), actorUserId)) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (runId != null && !runId.isBlank()) {
            scan.setAiRunId(runId.trim());
            String turnId = turnIdForRun(runId);
            if (turnId != null) scan.setAiTurnId(turnId);
        }
        if (scan.getStatus() != null && scan.getStatus().terminal()) {
            scans.save(scan);
            return scan;
        }
        if (scan.getStatus() == HostSecurityScanStatus.WAITING) {
            scans.save(scan);
            return scan;
        }
        boolean alreadyRunning = scan.getStatus() == HostSecurityScanStatus.RUNNING;
        markRunning(scan, actorUserId, clientIp);
        if (alreadyRunning && runId != null && !runId.isBlank()) {
            scans.save(scan);
        }
        setTargetState(scan.getId(), HostSecurityScanTargetState.RUNNING);
        return scan;
    }

    /**
     * A user message in the investigation conversation restarts its most recent failed manual
     * scan. This is only a rebinding: no new scan, prompt, or dispatch is created here, and the
     * ordinary turn projection closes the scan again when the new turn reaches a terminal state.
     */
    @Transactional
    public Optional<HostSecurityScan> resumeFromSession(String sessionId, String runId,
                                                        String turnId, String clientIp) {
        if (sessionId == null || sessionId.isBlank()) return Optional.empty();
        if (runId == null || runId.isBlank()) return Optional.empty();
        Optional<HostSecurityScan> latest = scans
                .findFirstByAiSessionIdAndScanTypeOrderByIdDesc(sessionId, HostSecurityScanType.MANUAL);
        if (latest.isEmpty()) return Optional.empty();
        HostSecurityScan scan = latest.get();
        if (scan.getStatus() != HostSecurityScanStatus.FAILED) return Optional.empty();
        if (scan.getOccurrenceId() != null || scan.getActiveScheduleKey() != null) return Optional.empty();
        // A failure before any run was admitted is an UNKNOWN legacy row and must never retry.
        if (scan.getAiRunId() == null || scan.getAiRunId().isBlank()) return Optional.empty();
        if (scans.findByActiveSessionId(sessionId).isPresent()) return Optional.empty();
        if (turnId != null && !turnId.isBlank() && turnId.equals(scan.getAiTurnId())) return Optional.empty();
        // UNKNOWN/INTERRUPTED failures may already have executed host work; they are never retried.
        String failedRunStatus = runStatus(scan.getAiRunId(), sessionId);
        if (failedRunStatus != null && !"FAILED".equals(failedRunStatus)) return Optional.empty();
        Long turnUserId = turnUserId(turnId);
        if (turnUserId != null && !turnUserId.equals(scan.getActorUserId())) return Optional.empty();
        for (HostSecurityScanTarget target : targets.findByScanId(scan.getId())) {
            OptionalLong current = identities.activeGeneration(target.getId().getAgentId());
            if (current.isEmpty() || current.getAsLong() != target.getId().getGeneration()) {
                return Optional.empty();
            }
        }

        HostSecurityScanStatus before = scan.getStatus();
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        scan.setActiveSessionId(sessionId);
        scan.setAiRunId(runId.trim());
        if (turnId != null && !turnId.isBlank()) scan.setAiTurnId(turnId.trim());
        scan.setFinishedAt(null);
        if (scan.getStartedAt() == null) scan.setStartedAt(LocalDateTime.now());
        scans.saveAndFlush(scan);

        List<HostSecurityScanTarget> scanTargets = targets.findByScanId(scan.getId());
        for (HostSecurityScanTarget target : scanTargets == null ? List.<HostSecurityScanTarget>of() : scanTargets) {
            if (target.getState() != HostSecurityScanTargetState.COMPLETED) {
                target.setState(HostSecurityScanTargetState.RUNNING);
            }
        }
        if (scanTargets != null && !scanTargets.isEmpty()) targets.saveAll(scanTargets);
        audit.log(scan.getActorUserId(), actorName(scan.getActorUserId()),
                "SECURITY_SCAN_RESUME", "host_security_scan", String.valueOf(scan.getId()),
                "from=" + before + ";run=" + runId.trim(), clientIp, "success");
        return Optional.of(scan);
    }

    /** A resumed turn is executing again; only a scan already bound to this turn may move. */
    @Transactional
    public HostSecurityScan markTurnRunning(Long scanId, String runId, String turnId, String clientIp) {
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (scan.getStatus() != null && scan.getStatus().terminal()) return scan;
        if (runId != null && !runId.isBlank()) scan.setAiRunId(runId.trim());
        if (turnId != null && !turnId.isBlank()) scan.setAiTurnId(turnId.trim());
        if (scan.getStatus() == HostSecurityScanStatus.RUNNING) {
            scans.save(scan);
            return scan;
        }
        HostSecurityScanStatus before = scan.getStatus();
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        if (scan.getStartedAt() == null) scan.setStartedAt(LocalDateTime.now());
        scans.saveAndFlush(scan);
        setTargetState(scan.getId(), HostSecurityScanTargetState.RUNNING);
        audit.log(scan.getActorUserId(), actorName(scan.getActorUserId()),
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
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (scan.getStatus() != null && scan.getStatus().terminal()) return scan;
        if (scan.getStatus() == HostSecurityScanStatus.WAITING) return scan;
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
        if (status == null || !status.terminal()) {
            throw new BusinessException(400, "Only a terminal status may close a scan");
        }
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (scan.getStatus() != null && scan.getStatus().terminal()) return scan;

        // A completed run without any assistant text is not a completed investigation.
        // Only downgrade when the snapshot is available; an unavailable snapshot must not
        // turn a real completion into a failure after a restart.
        if (status == HostSecurityScanStatus.COMPLETED && runId != null && !runId.isBlank()
                && chatRuns != null) {
            try {
                AiChatRuns.Snapshot snapshot = chatRuns.snapshot(runId);
                if (snapshot != null && (snapshot.content() == null || snapshot.content().isBlank())) {
                    status = HostSecurityScanStatus.FAILED;
                    reason = "completion-without-summary";
                }
            } catch (RuntimeException unavailable) {
                log.debug("Cannot verify investigation summary scan={} run={} class={}",
                        scanId, runId, unavailable.getClass().getSimpleName());
            }
        }
        // Completion is per frozen target, not per session: one successful host must not make
        // every target look complete. A target is covered by its own successful check job or
        // by a finding recorded against that target.
        if (status == HostSecurityScanStatus.COMPLETED) {
            Coverage coverage = completionCoverage(scan);
            if (coverage != null) {
                if (coverage.covered() == 0) {
                    status = HostSecurityScanStatus.FAILED;
                    reason = "completion-without-target-evidence";
                } else if (coverage.covered() < coverage.total()) {
                    status = HostSecurityScanStatus.PARTIAL;
                    reason = "completion-partial-targets:" + coverage.covered() + "/" + coverage.total();
                }
            }
        }

        HostSecurityScanStatus before = scan.getStatus();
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
        // Never rewrite targets that really completed; only close the remaining ones.
        List<HostSecurityScanTarget> scanTargets = targets.findByScanId(scan.getId());
        if (scanTargets == null) scanTargets = List.of();
        for (HostSecurityScanTarget target : scanTargets) {
            if (target.getState() != HostSecurityScanTargetState.COMPLETED) target.setState(targetState);
        }
        targets.saveAll(scanTargets);
        targets.flush();
        // A terminal run must not leave a risk card that backend auto-approval could dispatch later.
        cancelWaitingRisk(scan.getAiSessionId(),
                new ActiveUser(scan.getActorUserId(), actorName(scan.getActorUserId())));
        audit.log(scan.getActorUserId(), actorName(scan.getActorUserId()),
                "SECURITY_SCAN_FINISH", "host_security_scan", String.valueOf(scan.getId()),
                "from=" + before + ";to=" + status + ";targets=" + targetState
                        + (reason == null || reason.isBlank() ? "" : ";reason=" + bounded(reason)),
                clientIp, "success");
        publishTerminal(scan, status, reason);
        publishInAppTerminal(scan, status, reason);
        return scan;
    }

    /**
     * Only scheduled scans emit policy-routed external lifecycle notifications. SCAN_COMPLETED is
     * an internal fact in the policy contract; FAILED/PARTIAL/WAITING_EXPIRED are routable.
     */
    private void publishTerminal(HostSecurityScan scan, HostSecurityScanStatus status, String reason) {
        if (events == null || scan.getScanType() != HostSecurityScanType.SCHEDULED) return;
        String eventType = switch (status) {
            case COMPLETED -> HostSecurityNotificationEvent.SCAN_COMPLETED;
            case FAILED -> HostSecurityNotificationEvent.SCAN_FAILED;
            case PARTIAL -> HostSecurityNotificationEvent.SCAN_PARTIAL;
            default -> null;
        };
        if (eventType == null) return;
        boolean waitingExpired = status == HostSecurityScanStatus.PARTIAL
                && reason != null && reason.startsWith("waiting-expired:");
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
    private void publishInAppTerminal(HostSecurityScan scan, HostSecurityScanStatus status, String reason) {
        if (chatNotifications == null || status == HostSecurityScanStatus.CANCELLED) return;
        boolean waitingExpired = status == HostSecurityScanStatus.PARTIAL
                && reason != null && reason.startsWith("waiting-expired:");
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

    private HostSecurityScan reconcileHistoricalSessionRun(Long scanId, SessionEvidence evidence, String clientIp) {
        HostSecurityScanStatus mapped = switch (evidence.latestRunStatus()) {
            case "COMPLETED" -> HostSecurityScanStatus.COMPLETED;
            case "CANCELLED" -> HostSecurityScanStatus.CANCELLED;
            case "WAITING_INPUT" -> HostSecurityScanStatus.WAITING;
            default -> HostSecurityScanStatus.FAILED;
        };
        if (mapped == HostSecurityScanStatus.WAITING) {
            return inTx(() -> markWaiting(scanId, evidence.latestRunId(), clientIp));
        }
        return inTx(() -> closeScan(scanId, mapped, evidence.latestRunId(),
                "reconciled-run:" + evidence.latestRunStatus(), clientIp));
    }

    private AiChatSubmissionService.Result lookupSubmissionQuietly(Long userId, String key) {
        try {
            return chatSubmissions.lookup(userId, key);
        } catch (BusinessException missing) {
            if (missing.getCode() == 404) return null;
            throw missing;
        }
    }

    private record SessionEvidence(boolean hasWaitingContinuation, String latestRunId,
                                   String latestRunStatus, int messageCount, long observationCount) {
    }

    private SessionEvidence inspectSessionEvidence(Long scanId, String sessionId) {
        long obsCount = observations == null ? 0L : observations.countByScanId(scanId);
        if (jdbc == null) {
            int msgCount = sessions.findById(sessionId)
                    .map(s -> s.getMessageCount() == null ? 0 : s.getMessageCount()).orElse(0);
            return new SessionEvidence(false, null, null, msgCount, obsCount);
        }
        boolean waitingCont = Boolean.TRUE.equals(jdbc.query(
                "SELECT 1 FROM ai_chat_continuation WHERE session_id=? AND state IN ('WAITING','READY','RESUMING') LIMIT 1",
                (java.sql.ResultSet rs) -> Boolean.valueOf(rs.next()), sessionId));
        String[] latestRun = jdbc.query(
                "SELECT run_id, status FROM ai_chat_run_snapshot WHERE session_id=? ORDER BY run_order DESC LIMIT 1",
                rs -> rs.next() ? new String[]{rs.getString(1), rs.getString(2)} : null, sessionId);
        Integer msgCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ai_chat_message WHERE session_id=?", Integer.class, sessionId);
        return new SessionEvidence(waitingCont,
                latestRun == null ? null : latestRun[0],
                latestRun == null ? null : latestRun[1],
                msgCount == null ? 0 : msgCount,
                obsCount);
    }

    private AiChatRequest buildManualChatRequest(HostSecurityScan scan, List<String> targetAgentIds) {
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
                .append("填写明确的定级理由（severityRationale）、影响与成立条件（attackScenario）；证据不足时置信度设为 NEEDS_REVIEW 并说明缺失依据，不要凭关键词武断定为高危。\n")
                .append("2. 对需要验证或修复的风险，优先通过 saveSecurityFindingScript（或 verification/remediation 结构化脚本字段）保存可审阅的验证脚本（VERIFY）与修复方案（REMEDIATE），不要直接执行修复操作。\n")
                .append("3. 若检查范围内未发现需登记的风险，如实总结已检查项与未覆盖限制后结束调查。");

        AiChatRequest chat = new AiChatRequest();
        chat.setSessionId(scan.getAiSessionId());
        chat.setMessage(msg.toString());
        chat.setTargetAgentIds(targetAgentIds);
        chat.setExecutionMode(ChatExecutionMode.BUILD);
        chat.setEnableTools(true);
        JsonNode definition = HostSecurityJson.readTree(json, scan.getDefinitionSnapshotJson());
        String agentKey = definition == null ? null : blankToNull(definition.path("agentKey").asText(null));
        if (agentKey != null && agentResolver != null && !agentResolver.primary(agentKey).canBePrimary()) {
            throw new BusinessException(409, "INVESTIGATION_AGENT_UNAVAILABLE");
        }
        chat.setAgentKey(agentKey);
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

    private record Coverage(int covered, int total) { }

    /**
     * Per-target evidence: a successful job owned by this investigation chat for that exact
     * Agent, or a finding recorded against that Agent and frozen generation. Evidence query
     * failure returns null so a restart never turns a real completion into a false failure.
     */
    private Coverage completionCoverage(HostSecurityScan scan) {
        if (jdbc == null || scan.getAiSessionId() == null || scan.getAiSessionId().isBlank()
                || scan.getStartedAt() == null) return null;
        try {
            List<HostSecurityScanTarget> frozen = targets.findByScanId(scan.getId());
            if (frozen == null || frozen.isEmpty()) return null;
            Set<String> coveredAgents = new LinkedHashSet<>();
            List<String> findingAgents = jdbc.query(
                    "SELECT DISTINCT f.agent_id FROM host_security_observation o "
                            + "JOIN host_security_finding f ON f.id=o.finding_id "
                            + "JOIN host_security_scan_target t ON t.scan_id=o.scan_id "
                            + "AND t.agent_id=f.agent_id AND t.generation=f.generation "
                            + "WHERE o.scan_id=?",
                    (rs, row) -> rs.getString(1), scan.getId());
            coveredAgents.addAll(findingAgents);
            for (HostSecurityScanTarget target : frozen) {
                String agentId = target.getId().getAgentId();
                if (coveredAgents.contains(agentId)) continue;
                Long checks = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM job j JOIN task t ON t.id=j.task_id "
                                + "JOIN task_target_snapshot_item s ON s.task_id=t.id "
                                + "AND s.agent_id=j.agent_id AND s.generation=j.target_generation "
                                + "WHERE j.status=2 AND j.agent_id=? AND j.target_generation=? "
                                + "AND j.created_at>=? AND t.provenance_json LIKE ?",
                        Long.class, agentId, target.getId().getGeneration(),
                        java.sql.Timestamp.valueOf(scan.getStartedAt()),
                        "%\"sessionId\":\"" + scan.getAiSessionId() + "\"%");
                if (checks != null && checks > 0) coveredAgents.add(agentId);
            }
            return new Coverage(coveredAgents.size(), frozen.size());
        } catch (RuntimeException unavailable) {
            log.debug("Cannot evaluate investigation coverage scan={} class={}",
                    scan.getId(), unavailable.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Security investigations use selected-host/resource-bound dispatch, which the Agent
     * transport accepts only for bound identities. Reject legacy targets before a scan row or
     * chat run exists so users get an actionable mode error instead of a misleading
     * "not connected" failure during tool execution.
     */
    private void requireConnectedBoundTargets(List<String> agentIds) {
        if (agentConnections == null || agentIds == null) return;
        for (String agentId : agentIds) {
            if (!agentConnections.isBoundConnected(agentId)) {
                throw new BusinessException(409, "TARGET_NOT_CONNECTED: " + agentId);
            }
        }
    }

    private void requireBoundTargets(List<String> agentIds) {
        if (agentRuntime == null || agentIds == null) return;
        for (String agentId : agentIds) {
            if (!"bound".equals(agentRuntime.mode(agentId))) {
                throw new BusinessException(409, "TARGET_REQUIRES_BOUND: " + agentId);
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
        scanTargets.forEach(target -> target.setState(state));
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
     * First finding write or explicit run start moves the investigation to RUNNING. Repeated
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
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!Objects.equals(scan.getActorUserId(), actor.id())) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (scan.getStatus() != null && scan.getStatus().terminal()) {
            throw new BusinessException(409, "SCAN_ALREADY_FINISHED");
        }
        if (scan.getStatus() == HostSecurityScanStatus.RUNNING
                || scan.getStatus() == HostSecurityScanStatus.WAITING) {
            throw new BusinessException(409, "SCAN_ACTIVE_STOP_FIRST");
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
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
