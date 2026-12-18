package com.easyshell.server.ai.security;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceQualification.ResourceState;
import com.easyshell.server.ai.service.ChatLaunch;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/** Session bindings are authoritative in storage; Lite users share historical access. */
@Component
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class AiSessionAccess {
    private static final int TREE_BATCH = 500;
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

    /** A private business transcript cannot be reopened as an ordinary turn after settlement. */
    public void requireOrdinaryTurn(String sessionId) {
        if (scans == null || sessionId == null || sessionId.isBlank()) return;
        requireUnprotected(scans.protectedSession(sessionId));
    }

    private static void requireUnprotected(int owner) {
        if (owner == HostSecurityScanRepository.GENERATION_SESSION) {
            throw new ChatAdmissionRejection(409, "FINDING_GENERATION_PROTECTED");
        }
        if (owner != 0) throw new ChatAdmissionRejection(409, "INVESTIGATION_SESSION_PROTECTED");
    }

    public boolean isInvestigation(String sessionId) {
        return scans != null && sessionId != null && !sessionId.isBlank() && scans.investigationSession(sessionId) != 0;
    }

    /** Only the bound actor's outbox may append a delayed report, after the scan has settled. */
    public boolean investigationFinished(String sessionId, Long actor) {
        var scan = investigationOwner(sessionId);
        if (scan == null) throw scanConflict();
        if (!actor.equals(scan.getActorUserId())) throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        users.requireActive(actor);
        return scan.getStatus().terminal() && scan.getActiveSessionId() == null;
    }

    private HostSecurityScan investigationOwner(String sessionId) {
        var rows = scans.sessionBindings(sessionId);
        if (rows.isEmpty()) return null;
        var scan = rows.get(0);
        if (rows.size() != 1 || !sessionId.equals(scan.getAiSessionId())
                || scan.getActiveSessionId() != null && !sessionId.equals(scan.getActiveSessionId())) throw scanConflict();
        return scan;
    }

    /** Called inside the writer's transaction, after locking the root and before any cleanup.
     * A tree may include archived descendants or sessions attributed to another actor. */
    public void requireDeletableTree(String root) {
        if (scans == null) return;
        var seen = new LinkedHashSet<String>();
        seen.add(root);
        var level = List.of(root);
        while (!level.isEmpty()) {
            var next = new ArrayList<String>();
            for (int start = 0; start < level.size(); start += TREE_BATCH) {
                var parents = level.subList(start, Math.min(start + TREE_BATCH, level.size()));
                for (var child : sessions.lockChildren(parents)) {
                    if (seen.add(child.getId())) next.add(child.getId());
                }
            }
            level = next;
        }
        var locked = List.copyOf(seen);
        boolean generation = false;
        for (int start = 0; start < locked.size(); start += TREE_BATCH) {
            int owner = scans.protectedSessions(locked.subList(start, Math.min(start + TREE_BATCH, locked.size())));
            if (owner == HostSecurityScanRepository.GENERATION_SESSION) generation = true;
            else requireUnprotected(owner);
        }
        if (generation) requireUnprotected(HostSecurityScanRepository.GENERATION_SESSION);
        var children = locked.subList(1, locked.size());
        for (int start = 0; start < children.size(); start += TREE_BATCH) {
            if (sessions.findUnsettledChild(children.subList(start, Math.min(start + TREE_BATCH, children.size()))).isPresent()) {
                throw new BusinessException(409, "CHAT_CHILD_PENDING", "A delegated task or its report is still pending");
            }
        }
    }

    /** The business row must precede the transcript and submission locks, including on retry. */
    public void lockInvestigationStart(ChatLaunch.Investigation start) {
        var scan = scans.lockById(start.scanId()).orElseThrow(AiSessionAccess::scanConflict);
        var schedule = start.schedule();
        if (!Objects.equals(scan.getId(), start.scanId()) || !Objects.equals(scan.getActorUserId(), start.actorId())
                || !start.sessionId().equals(scan.getAiSessionId()) || scan.getScanType() != start.type()
                || !Objects.equals(scan.getScheduledTaskId(), schedule == null ? null : schedule.taskId())
                || !Objects.equals(scan.getOccurrenceId(), schedule == null ? null : schedule.occurrenceId())
                || !Objects.equals(scan.getActiveScheduleKey(), schedule == null ? null : "scheduled_task:" + schedule.taskId())) {
            throw scanConflict();
        }
        if (start.failedRunId() == null) {
            if (scan.getStatus() != HostSecurityScanStatus.PENDING || !start.sessionId().equals(scan.getActiveSessionId())
                    || scan.getFirstAiRunId() != null || scan.getFirstAiTurnId() != null
                    || scan.getAiRunId() != null || scan.getAiTurnId() != null
                    || scan.getStartedAt() != null || scan.getFinishedAt() != null) throw scanConflict();
        } else if (scan.getStatus() != HostSecurityScanStatus.FAILED || scan.getActiveSessionId() != null
                || !start.failedRunId().equals(scan.getAiRunId()) || scan.getAiTurnId() == null
                || scan.getFinishedAt() == null) throw scanConflict();
        sessions.findByIdForUpdate(start.sessionId()).filter(session -> start.sessionId().equals(session.getId())
                && Objects.equals(start.actorId(), session.getUserId()) && session.getArchivedAt() == null
                && session.getParentSessionId() == null && session.getResourceAgentId() == null
                && session.getWorkspaceClusterId() == null && session.getReviewIncidentRef() == null)
                .orElseThrow(AiSessionAccess::scanConflict);
    }

    private static ChatAdmissionRejection scanConflict() {
        return new ChatAdmissionRejection(409, "SCAN_RUN_BINDING_CONFLICT");
    }

    public HostSecurityScan requireInvestigationRun(Long scanId, String sessionId, String runId, Long actor) {
        var bound = scans.findByActiveSessionId(sessionId)
                .filter(scan -> scanId.equals(scan.getId()) && actor.equals(scan.getActorUserId())
                        && currentRun(scan, sessionId, runId) && scan.getFinishedAt() == null)
                .orElseThrow(() -> new BusinessException(409, "SCAN_RUN_BINDING_CONFLICT"));
        var owners = scans.findAllByAiRunId(runId);
        if (owners.size() != 1 || !scanId.equals(owners.get(0).getId())) throw scanConflict();
        return bound;
    }

    public void bindInvestigationTurn(ChatLaunch.Investigation start, HostSecurityScan scan, String turnId) {
        if (!Objects.equals(scan.getId(), start.scanId()) || !start.sessionId().equals(scan.getAiSessionId())
                || !Objects.equals(scan.getActorUserId(), start.actorId())
                || turnId == null || turnId.isBlank() || scan.getAiTurnId() != null) throw scanConflict();
        scan.setAiTurnId(turnId);
        if (start.failedRunId() == null) scan.recordFirstAttempt();
        scans.saveAndFlush(scan);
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
        if (scans == null) return;
        var owners = suspendedRun == null || suspendedRun.isBlank()
                ? List.<HostSecurityScan>of() : scans.findAllByAiRunId(suspendedRun);
        if (owners.isEmpty() && !isInvestigation(sessionId)) return;
        if (owners.size() != 1 || !actor.equals(owners.get(0).getActorUserId())
                || !canContinue(owners.get(0), sessionId, suspendedRun)) {
            throw new BusinessException(409, "SCAN_CONTINUATION_CONFLICT");
        }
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
        AiChatSession session = requireBoundSession(bound, userId, sourceIp);
        var frozen = ((AiToolContext.Resource) bound.context().scope()).value();
        var identity = resources.readForUserId(frozen.resourceAgentId(), userId, sourceIp);
        if (!Objects.equals(identity.id(), frozen.resourceAgentId())
                || identity.resourceType() != frozen.resourceType()
                || !Objects.equals(identity.resourceId(), frozen.resourceId())
                || identity.resourceGeneration() != frozen.resourceGeneration()
                || identity.qualification().resourceState() != ResourceState.ACTIVE
                || !identity.qualification().conversationAvailable()) throw unavailable();
        if (!frozen.equals(resources.revalidateReadScope(frozen))) throw unavailable();
        return new ChatAdmission.BoundChat(session, bound.context());
    }

    /** Run inside the session-locked admission transaction, without starting a second resource lookup transaction. */
    public void requireBoundAdmission(ChatAdmission.BoundChat bound, Long userId, String sourceIp) {
        requireBoundSession(bound, userId, sourceIp);
        var frozen = ((AiToolContext.Resource) bound.context().scope()).value();
        if (!frozen.equals(resources.requireConversationScopeInCurrentTransaction(frozen))) throw unavailable();
    }

    private AiChatSession requireBoundSession(ChatAdmission.BoundChat bound, Long userId, String sourceIp) {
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
        return session;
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

    /** Shared history has the same active-account rule for each source, including archived sessions. */
    public void requireReadableSources(List<String> distinctIds, Long userId) {
        users.requireActive(userId);
        for (int i = 0; i < distinctIds.size(); i += TREE_BATCH) {
            var batch = distinctIds.subList(i, Math.min(i + TREE_BATCH, distinctIds.size()));
            if (!new LinkedHashSet<>(sessions.existingIds(batch)).equals(new LinkedHashSet<>(batch))) {
                throw new BusinessException(404, "Session not found");
            }
        }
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
        var current = investigationOwner(sessionId);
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
