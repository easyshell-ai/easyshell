package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.PendingApprovalVO;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** One read projection for the chat page: approvals, questions and personal work state. */
@Service
public class AiChatSnapshotService {
    static final int MAX_SCOPE_SESSIONS = 1000;

    private final AiChatSessionRepository sessions;
    private final AiChatQuestionService questions;
    private final ChatWorkStateService work;
    private final AiExecutionService executions;
    private final HostSecurityScanRepository securityScans;

    public record Snapshot(List<PendingApprovalVO> approvals,
                           List<AiChatQuestionService.QuestionView> questions,
                           List<AiChatQuestionService.QuestionView> history,
                           List<ChatWorkStateService.WorkView> workStates,
                           boolean securityInvestigation) {}

    public AiChatSnapshotService(AiChatSessionRepository sessions, AiChatQuestionService questions,
                                 ChatWorkStateService work, AiExecutionService executions,
                                 HostSecurityScanRepository securityScans) {
        this.sessions = sessions;
        this.questions = questions;
        this.work = work;
        this.executions = executions;
        this.securityScans = securityScans;
    }

    public Snapshot snapshot(String sessionId, Long userId) {
        Set<String> scope = sessionScope(sessionId, userId);
        return new Snapshot(
                executions.getPendingApprovalsForSessions(scope),
                questions.list(sessionId, userId, true),
                questions.history(sessionId, userId, true),
                work.list(userId),
                securityScans.existsByAiSessionIdIn(scope));
    }

    public List<PendingApprovalVO> pendingApprovals(String sessionId, Long userId) {
        return executions.getPendingApprovalsForSessions(sessionScope(sessionId, userId));
    }

    /** The session and its same-owner descendants; the visited set also contains parent cycles. */
    private Set<String> sessionScope(String sessionId, Long userId) {
        var scope = new LinkedHashSet<String>();
        scope.add(sessionId);
        List<String> parents = List.of(sessionId);
        while (!parents.isEmpty()) {
            int remaining = MAX_SCOPE_SESSIONS - scope.size();
            parents = sessions.findActiveChildIds(userId, parents, scope, PageRequest.of(0, remaining + 1));
            if (parents.size() > remaining) {
                throw new BusinessException(400, "CHAT_SNAPSHOT_SCOPE_TOO_LARGE");
            }
            scope.addAll(parents);
        }
        return scope;
    }
}
