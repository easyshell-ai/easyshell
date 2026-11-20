package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.vo.PendingApprovalVO;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One read projection for the chat page: approvals, questions and personal work state. */
@Service
public class AiChatSnapshotService {
    static final int MAX_SCOPE_SESSIONS = 1000;

    private final AiChatSessionRepository sessions;
    private final AiChatQuestionService questions;
    private final ChatWorkStateService work;
    private final AiExecutionService executions;

    public record Snapshot(List<PendingApprovalVO> approvals,
                           List<AiChatQuestionService.QuestionView> questions,
                           List<AiChatQuestionService.QuestionView> history,
                           List<ChatWorkStateService.WorkView> workStates) {}

    public AiChatSnapshotService(AiChatSessionRepository sessions, AiChatQuestionService questions,
                                 ChatWorkStateService work, AiExecutionService executions) {
        this.sessions = sessions;
        this.questions = questions;
        this.work = work;
        this.executions = executions;
    }

    public Snapshot snapshot(String sessionId, Long userId) {
        Set<String> scope = sessionScope(sessionId);
        return new Snapshot(
                executions.getPendingApprovalsForSessions(scope),
                questions.list(sessionId, userId, true),
                questions.history(sessionId, userId, true),
                work.list(userId));
    }

    /** The session and every descendant; the visited set also contains parent cycles. */
    Set<String> sessionScope(String sessionId) {
        Map<String, List<String>> children = new HashMap<>();
        for (var session : sessions.findAll()) {
            if (session.getParentSessionId() != null) {
                children.computeIfAbsent(session.getParentSessionId(), ignored -> new ArrayList<>())
                        .add(session.getId());
            }
        }
        var scope = new LinkedHashSet<String>();
        var pending = new ArrayDeque<String>();
        pending.add(sessionId);
        while (!pending.isEmpty()) {
            String next = pending.removeFirst();
            if (!scope.add(next)) continue;
            if (scope.size() > MAX_SCOPE_SESSIONS) {
                throw new BusinessException(400, "CHAT_SNAPSHOT_SCOPE_TOO_LARGE");
            }
            pending.addAll(children.getOrDefault(next, List.of()));
        }
        return scope;
    }
}
