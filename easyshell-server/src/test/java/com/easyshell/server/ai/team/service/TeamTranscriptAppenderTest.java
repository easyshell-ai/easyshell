package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.entity.TeamTypes.*;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.*;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.easyshell.server.ai.team.service.TeamTranscriptAppender.*;

class TeamTranscriptAppenderTest {
    EntityManager em = mock(EntityManager.class);
    LiteUserAccess users = mock(LiteUserAccess.class);
    DefaultTeamTranscriptAppender appender = new DefaultTeamTranscriptAppender(em, users, new SensitiveDataFilter(),
            new ObjectMapper(), new TeamFeaturePolicy(true));

    @AfterEach void clear() { TransactionSynchronizationManager.setActualTransactionActive(false); }

    @Test void requiresCallerTransactionAndDeclaresMandatoryPropagation() {
        assertEquals(Propagation.MANDATORY, DefaultTeamTranscriptAppender.class.getAnnotation(Transactional.class).propagation());
        assertThrows(TeamFailure.class, () -> appender.append(null));
        verifyNoInteractions(em);
    }

    @Test void mismatchedBodyAndProvenanceRejectBeforeDatabaseAccess() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertThrows(TeamFailure.class, () -> appender.append(new MessageAppend(new Target("s", "t"),
                new AgentResult("result"), new UserSubmission("reception"), List.of(), null)));
        assertThrows(TeamFailure.class, () -> appender.append(new MessageAppend(new Target("s", "t"),
                new UserText("user"), new AgentRun("w", "r", "c", 1, 0, "worker"), List.of(), null)));
        verifyNoInteractions(em);
    }

    @Test void consultationSourcesCannotBeMixedWithUserOrGenericAgentBodies() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        var root = new RootAdmission("root", "c0run", 1, 0);
        var source = new ConsultationRequestSource(root, "child", "run", "q", 0, "worker");
        assertThrows(TeamFailure.class, () -> appender.append(new MessageAppend(new Target("s", "t"),
                new UserText("forged consultation"), source, List.of(), null)));
        assertThrows(TeamFailure.class, () -> appender.append(new MessageAppend(new Target("s", "t"),
                new ConsultationReply("forged reply"), source, List.of(), null)));
        verifyNoInteractions(em);
    }

    @Test void staleAgentFenceRejectsWithoutMessagesOrReverseLocks() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        var s = new AiChatSession(); s.setId("s"); s.setTeamEnabledAt(LocalDateTime.now());
        var w = new AiTeamWorkItem(); w.setId("w"); w.setSessionId("s"); w.setTopicId("t");
        w.setRootWorkItemId("w"); w.setActiveRunId("r"); w.setState(ExecutionState.RUNNING);
        w.setScopeSnapshotId("scope"); w.setFenceToken(2L);
        w.setDepth(0); w.setConsultationRound(0); w.setLeaseOwnerId("worker");
        w.setLeaseExpiresAt(LocalDateTime.now().plusMinutes(1)); w.setDeadlineAt(LocalDateTime.now().plusMinutes(1));
        var r = new AiTeamRun(); r.setId("r"); r.setSessionId("s"); r.setTopicId("t"); r.setWorkItemId("w"); r.setState(ExecutionState.RUNNING);
        var c = new AiTeamCall(); c.setId("c"); c.setSessionId("s"); c.setTopicId("t"); c.setWorkItemId("w"); c.setRunId("r");
        c.setScopeSnapshotId("scope"); c.setStatus(CallStatus.SUCCEEDED); c.setCallKind(CallKind.MODEL);
        c.setSettlementState(SettlementState.SETTLED); c.setUsageStatus(UsageStatus.REPORTED); c.setAdmissionFence(1L);
        when(em.find(AiChatSession.class, "s")).thenReturn(s); when(em.find(AiTeamWorkItem.class, "w")).thenReturn(w);
        when(em.find(AiTeamRun.class, "r")).thenReturn(r); when(em.find(AiTeamCall.class, "c")).thenReturn(c);
        assertThrows(TeamFailure.class, () -> appender.append(new MessageAppend(new Target("s", "t"),
                new AgentResult("result"), new AgentRun("w", "r", "c", 1, 0, "worker"), List.of(), null)));
        var order = inOrder(em); order.verify(em).find(AiChatSession.class, "s");
        order.verify(em).find(AiTeamTopic.class, "t"); order.verify(em).find(AiTeamWorkItem.class, "w");
        order.verify(em).find(AiTeamRun.class, "r"); order.verify(em).find(AiTeamCall.class, "c");
        verify(em, never()).persist(any());
        // No find(..., LockModeType) or lock() call: appender never acquires session after a caller's ledger lock.
        verifyNoMoreInteractions(em);
    }
}
