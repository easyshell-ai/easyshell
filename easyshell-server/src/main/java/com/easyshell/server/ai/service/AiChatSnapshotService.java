package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.PendingApprovalVO;
import com.easyshell.server.ai.model.vo.AiChatSessionVO.OpsSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** One read projection for the chat page: approvals, questions and personal work state. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class AiChatSnapshotService {
    static final int MAX_SCOPE_SESSIONS = AiChatReadScope.MAX_SESSIONS;

    private final AiChatSessionRepository sessions;
    private final AiChatQuestionService questions;
    private final ChatWorkStateService work;
    private final AiExecutionService executions;
    private final ChatBusinessProjection business;

    public record Snapshot(List<PendingApprovalVO> approvals,
                           List<AiChatQuestionService.QuestionView> questions,
                           List<AiChatQuestionService.QuestionView> history,
                           @JsonInclude(JsonInclude.Include.NON_NULL) List<ChatWorkStateService.WorkView> workStates,
                           boolean securityInvestigation, OpsSession opsSession, boolean findingGeneration) {}

    public AiChatSnapshotService(AiChatSessionRepository sessions, AiChatQuestionService questions,
                                 ChatWorkStateService work, AiExecutionService executions,
                                 ChatBusinessProjection business) {
        this.sessions = sessions;
        this.questions = questions;
        this.work = work;
        this.executions = executions;
        this.business = business;
    }

    public Snapshot snapshot(String sessionId, Long userId) {
        return snapshot(sessionId, userId, true);
    }

    public Snapshot snapshot(String sessionId, Long userId, boolean includeWork) {
        var scope = sessionScope(sessionId, userId);
        var cards = questions.snapshot(scope);
        var links = business.read(sessionId);
        return new Snapshot(
                executions.getPendingApprovalsForSessions(scope.ids(), userId),
                cards.pending(), cards.history(),
                includeWork ? work.list(userId) : null,
                links.securityInvestigation(), links.opsSession(), links.findingGeneration());
    }

    public List<PendingApprovalVO> pendingApprovals(String sessionId, Long userId) {
        return executions.getPendingApprovalsForSessions(sessionScope(sessionId, userId).ids(), userId);
    }

    private AiChatReadScope sessionScope(String sessionId, Long userId) {
        return AiChatReadScope.tree(sessionId, userId, sessions::findActiveChildIds, "CHAT_SNAPSHOT_SCOPE_TOO_LARGE");
    }
}
