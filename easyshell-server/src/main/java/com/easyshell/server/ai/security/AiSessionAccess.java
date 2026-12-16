package com.easyshell.server.ai.security;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceQualification.ResourceState;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Session bindings are authoritative in storage; Lite users share historical access. */
@Component
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class AiSessionAccess {
    private final AiChatSessionRepository sessions;
    private final LiteUserAccess users;
    private final ResourceAgentService resources;
    private final HostSecurityScanRepository scans;

    /** Compatibility for historical-access/P1 tests; resource chat remains closed without domain. */
    public AiSessionAccess(AiChatSessionRepository sessions, LiteUserAccess users) {
        this(sessions, users, null);
    }

    public AiSessionAccess(AiChatSessionRepository sessions, LiteUserAccess users, ResourceAgentService resources) {
        this(sessions, users, resources, null);
    }

    /** New messages must use an independent transcript, even after the scan released its active key. */
    public void requireOrdinaryTurn(String sessionId) {
        if (isInvestigation(sessionId)) {
            throw new ChatAdmissionRejection(409, "INVESTIGATION_SESSION_PROTECTED");
        }
    }

    public boolean isInvestigation(String sessionId) {
        return scans != null && sessionId != null && !sessionId.isBlank() && scans.investigationSession(sessionId) != 0;
    }

    /** Only the bound actor's outbox may append a delayed report, after the scan has settled. */
    public boolean investigationFinished(String sessionId, Long actor) {
        var scan = scans.findFirstByAiSessionIdOrderByIdDesc(sessionId)
                .orElseThrow(() -> new BusinessException(409, "SCAN_RUN_BINDING_CONFLICT"));
        if (!actor.equals(scan.getActorUserId())) throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        users.requireActive(actor);
        return scan.getStatus().terminal() && scan.getActiveSessionId() == null;
    }

    /** Called inside the writer's transaction, after locking the root and before any cleanup.
     * A tree may include archived descendants or sessions attributed to another actor. */
    public void requireDeletableTree(String root) {
        if (scans == null) return;
        var seen = new HashSet<String>();
        var level = List.of(root);
        while (!level.isEmpty()) {
            seen.addAll(level);
            level = sessions.lockChildren(level).stream().map(AiChatSession::getId)
                    .filter(id -> !seen.contains(id)).toList();
        }
        seen.forEach(this::requireOrdinaryTurn);
    }

    /** Only the scheduler can open its pending turn. Its callback must still bind the actual run. */
    public Long requireScheduledStart(String sessionId, Long actor) {
        return scans.findByActiveSessionId(sessionId)
                .filter(scan -> scan.getScanType() == HostSecurityScanType.SCHEDULED
                        && scan.getStatus() == HostSecurityScanStatus.PENDING && scan.getAiRunId() == null
                        && actor.equals(scan.getActorUserId()) && sessionId.equals(scan.getAiSessionId()))
                .orElseThrow(() -> new ChatAdmissionRejection(409, "SCAN_RUN_BINDING_CONFLICT")).getId();
    }

    public void requireInvestigationRun(Long scanId, String sessionId, String runId, Long actor) {
        scans.findByActiveSessionId(sessionId)
                .filter(scan -> scanId.equals(scan.getId()) && actor.equals(scan.getActorUserId())
                        && currentRun(scan, sessionId, runId))
                .orElseThrow(() -> new BusinessException(409, "SCAN_RUN_BINDING_CONFLICT"));
    }

    /** Match scan stop's lock order: investigation, decision card, continuation, attempt.
     * A null result means neither the transcript nor the run belongs to an investigation. */
    public String lockDecisionTurn(String sessionId, String runId, Long actor) {
        if (scans == null) return null;
        var bound = runId == null || runId.isBlank() ? List.<HostSecurityScan>of() : scans.findAllByAiRunId(runId);
        if (bound.isEmpty() && !isInvestigation(sessionId)) return null;
        if (bound.size() != 1) throw new BusinessException(409, "SCAN_CONTINUATION_CONFLICT");
        HostSecurityScan scan;
        try {
            scan = scans.lockById(bound.get(0).getId())
                    .orElseThrow(() -> new BusinessException(409, "SCAN_CONTINUATION_CONFLICT"));
        } catch (OptimisticLockingFailureException changed) {
            throw new BusinessException(409, "SCAN_CONTINUATION_CONFLICT");
        }
        if (!Objects.equals(scan.getActorUserId(), actor)) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (!canContinue(scan, sessionId, runId) || scan.getAiTurnId() == null || scan.getAiTurnId().isBlank()) {
            throw new BusinessException(409, "SCAN_CONTINUATION_CONFLICT");
        }
        return scan.getAiTurnId();
    }

    private static boolean canContinue(HostSecurityScan scan, String sessionId, String runId) {
        return sessionId != null && sessionId.equals(scan.getAiSessionId()) && sessionId.equals(scan.getActiveSessionId())
                && runId != null && !runId.isBlank() && runId.equals(scan.getAiRunId()) && scan.getFinishedAt() == null
                && (scan.getStatus() == HostSecurityScanStatus.WAITING || scan.getStatus() == HostSecurityScanStatus.RUNNING);
    }

    /** A claimed answer continues its suspended attempt; it cannot start a different scan or retry a failure. */
    public void requireContinuation(String sessionId, Long actor, String suspendedRun) {
        if (!isInvestigation(sessionId)) return;
        scans.findByActiveSessionId(sessionId)
                .filter(scan -> actor.equals(scan.getActorUserId()) && canContinue(scan, sessionId, suspendedRun))
                .orElseThrow(() -> new BusinessException(409, "SCAN_CONTINUATION_CONFLICT"));
    }

    private static boolean currentRun(HostSecurityScan scan, String sessionId, String runId) {
        return sessionId.equals(scan.getAiSessionId()) && sessionId.equals(scan.getActiveSessionId())
                && runId.equals(scan.getAiRunId()) && scan.getStatus() == HostSecurityScanStatus.RUNNING;
    }

    public ChatAdmission requireChatContext(String sessionId, String requestedBinding,
                                             List<String> targetAgentIds, Long userId, String sourceIp) {
        users.requireActive(userId);
        validateRequestedBinding(requestedBinding);
        if (sessionId == null || sessionId.isBlank()) {
            if (requestedBinding != null) throw unavailable();
            return new ChatAdmission.GlobalChat(null);
        }
        AiChatSession session = load(sessionId);
        requireUserWritable(session);
        requireLegacyWritable(session);
        if (requestedBinding != null && !requestedBinding.equals(session.getResourceAgentId())) {
            throw new BusinessException(409, "Session resource binding cannot be changed");
        }
        if (session.getResourceAgentId() == null) return new ChatAdmission.GlobalChat(session);
        if (targetAgentIds != null) {
            throw new BusinessException(400, "Bound chat does not accept targetAgentIds");
        }
        if (resources == null) throw unavailable();
        var identity = resources.readForUserId(session.getResourceAgentId(), userId, sourceIp);
        if (!session.getResourceAgentId().equals(identity.id())
                || identity.qualification().resourceState() != ResourceState.ACTIVE
                || !identity.qualification().conversationAvailable() || identity.scope().isEmpty()) {
            throw unavailable();
        }
        var scope = identity.scope().orElseThrow();
        if (!identity.id().equals(scope.resourceAgentId()) || identity.resourceType() != scope.resourceType()
                || !Objects.equals(identity.resourceId(), scope.resourceId())
                || identity.resourceGeneration() != scope.resourceGeneration()
                || !Objects.equals(userId, scope.userId()) || !Objects.equals(sourceIp, scope.sourceIp())) {
            throw unavailable();
        }
        return new ChatAdmission.BoundChat(session,
                new AiToolContext(userId, sourceIp, session.getId(), new AiToolContext.Resource(scope)));
    }

    /** Recheck the original scope; never adopt a fresh, potentially larger resource resolution. */
    public ChatAdmission revalidateChatContext(ChatAdmission admitted, Long userId, String sourceIp) {
        users.requireActive(userId);
        if (admitted == null) throw unavailable();
        if (admitted instanceof ChatAdmission.GlobalChat global) {
            if (global.session() == null) return new ChatAdmission.GlobalChat(null);
            return new ChatAdmission.GlobalChat(requireRunnable(global.session().getId(), userId));
        }
        var bound = (ChatAdmission.BoundChat) admitted;
        var context = bound.context();
        if (!Objects.equals(userId, context.userId()) || !Objects.equals(sourceIp, context.sourceIp())) {
            throw unavailable();
        }
        var frozen = ((AiToolContext.Resource) context.scope()).value();
        AiChatSession session = load(context.sessionId());
        requireUserWritable(session);
        requireLegacyWritable(session);
        if (!Objects.equals(session.getResourceAgentId(), frozen.resourceAgentId())) throw unavailable();
        if (resources == null) throw unavailable();
        var identity = resources.readForUserId(frozen.resourceAgentId(), userId, sourceIp);
        if (!Objects.equals(identity.id(), frozen.resourceAgentId())
                || identity.resourceType() != frozen.resourceType()
                || !Objects.equals(identity.resourceId(), frozen.resourceId())
                || identity.resourceGeneration() != frozen.resourceGeneration()
                || identity.qualification().resourceState() != ResourceState.ACTIVE
                || !identity.qualification().conversationAvailable()) throw unavailable();
        var current = resources.revalidateReadScope(frozen);
        if (!frozen.equals(current)) throw unavailable();
        return new ChatAdmission.BoundChat(session, context);
    }

    private void validateRequestedBinding(String requestedBinding) {
        if (requestedBinding != null && (requestedBinding.isBlank() || requestedBinding.length() > 64)) {
            throw new BusinessException(400, "Invalid resourceAgentId");
        }
    }

    public AiChatSession requireReadable(String sessionId, Long userId) {
        users.requireActive(userId);
        return load(sessionId);
    }

    /** Explicit stop needs an active account and the stored target, even for archived/bound children.
     * Cancellation removes work; it must not depend on current execution qualification. */
    public AiChatSession requireCancellation(String sessionId, Long userId) {
        return requireCancellation(sessionId, null, userId);
    }

    public AiChatSession requireCancellation(String sessionId, String runId, Long userId) {
        var session = requireReadable(sessionId, userId);
        if (!sessionId.equals(session.getId())) throw new BusinessException(409, "SESSION_BINDING_CONFLICT");
        if (scans == null) return session;
        // Check both directions: a run registered under another transcript cannot borrow that
        // transcript's cancellation policy, nor can a stale session pointer authorize a new run.
        var current = scans.findByActiveSessionId(sessionId)
                .or(() -> scans.findFirstByAiSessionIdOrderByIdDesc(sessionId)).orElse(null);
        var bound = runId == null ? List.<HostSecurityScan>of() : scans.findAllByAiRunId(runId);
        if (current == null && bound.isEmpty()) return session;
        if ((current != null && !userId.equals(current.getActorUserId()))
                || bound.stream().anyMatch(scan -> !userId.equals(scan.getActorUserId()))) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (current == null || !sessionId.equals(current.getAiSessionId())) {
            throw new BusinessException(409, "SCAN_RUN_BINDING_CONFLICT");
        }
        if (runId != null && (bound.size() != 1 || !current.getId().equals(bound.get(0).getId())
                || !currentRun(current, sessionId, runId) || !currentRun(bound.get(0), sessionId, runId))) {
            throw new BusinessException(409, "SCAN_RUN_BINDING_CONFLICT");
        }
        return session;
    }

    /** User message/plan/edit admission; never use this guard for explicit stop or cancel. */
    public AiChatSession requireRunnable(String sessionId, Long userId) {
        AiChatSession session = requireReadable(sessionId, userId);
        requireUserWritable(session);
        requireLegacyWritable(session);
        requireUnbound(session);
        return session;
    }

    public AiChatSession requireChat(String sessionId, String requestedBinding, Long userId) {
        users.requireActive(userId);
        validateRequestedBinding(requestedBinding);
        if (sessionId == null || sessionId.isBlank()) {
            if (requestedBinding != null) throw unavailable();
            return null;
        }
        AiChatSession session = load(sessionId);
        requireUserWritable(session);
        if (requestedBinding != null && !requestedBinding.equals(session.getResourceAgentId())) {
            throw new BusinessException(409, "Session resource binding cannot be changed");
        }
        requireUnbound(session);
        return session;
    }

    /** Background work must re-read the binding, independently of its trigger or actor. */
    public AiChatSession requireBackgroundRunnable(String sessionId) {
        AiChatSession session = load(sessionId);
        requireUnbound(session);
        return session;
    }

    private AiChatSession load(String sessionId) {
        return sessions.findById(sessionId)
                .orElseThrow(() -> new BusinessException(404, "Session not found"));
    }

    private void requireUnbound(AiChatSession session) {
        requireLegacyWritable(session);
        if (session.getResourceAgentId() != null) throw unavailable();
    }

    /** User admission only: delegated children remain readable and writable by trusted internal producers. */
    public static void requireUserWritable(AiChatSession session) {
        if (session.getParentSessionId() != null) {
            throw new ChatAdmissionRejection(409, "Child session is read-only");
        }
    }

    public static boolean isLegacyWritable(AiChatSession session) {
        return session != null
                && session.getArchivedAt() == null;
    }

    public static void requireLegacyWritable(AiChatSession session) {
        if (!isLegacyWritable(session)) throw new ChatAdmissionRejection(409, "Legacy session operation unavailable");
    }

    private BusinessException unavailable() {
        return new ChatAdmissionRejection(409, "Resource agent conversation is not available");
    }
}
