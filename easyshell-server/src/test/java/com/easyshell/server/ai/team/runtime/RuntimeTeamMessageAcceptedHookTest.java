package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.execution.TeamExecutionService;
import com.easyshell.server.ai.team.service.TeamMessageAcceptedHook.AcceptedMessage;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.time.Clock;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeTeamMessageAcceptedHookTest {
    @AfterEach void clear() { TransactionSynchronizationManager.clear(); }
    @Test void hookCannotAdmitOutsideSendTransaction() {
        var em = mock(EntityManager.class);
        var policy = mock(TeamRuntimePolicy.class);
        var execution = mock(TeamExecutionService.class);
        var inputs = mock(TeamRuntimeInputs.class);
        var backlog = mock(RuntimeTeamMessageAcceptedHook.BacklogAdmission.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var hook = new RuntimeTeamMessageAcceptedHook(em, policy, execution, inputs, backlog, Clock.systemUTC(), manager);
        assertThrows(RuntimeException.class, () -> hook.admitAndFreeze(new AcceptedMessage("s", "t", "r", "1", "1", 7)));
        verifyNoInteractions(em, policy, execution, inputs, backlog);
    }
    @Test void wrongMessageCannotReachBacklogOrExecution() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        var em = mock(EntityManager.class);
        var execution = mock(TeamExecutionService.class);
        var inputs = mock(TeamRuntimeInputs.class);
        var backlog = mock(RuntimeTeamMessageAcceptedHook.BacklogAdmission.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var hook = new RuntimeTeamMessageAcceptedHook(em, mock(TeamRuntimePolicy.class), execution, inputs, backlog, Clock.systemUTC(), manager);
        assertThrows(RuntimeException.class, () -> hook.admitAndFreeze(new AcceptedMessage("s", "t", "r", "1", "1", 7)));
        verifyNoInteractions(execution, inputs, backlog);
    }
    @Test void rejectedContextCannotReachBacklogOrExecution() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        var em = mock(EntityManager.class); var policy = mock(TeamRuntimePolicy.class);
        var execution = mock(TeamExecutionService.class); var inputs = mock(TeamRuntimeInputs.class);
        var backlog = mock(RuntimeTeamMessageAcceptedHook.BacklogAdmission.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var message = new com.easyshell.server.ai.model.entity.AiChatMessage();
        message.setSessionId("s"); message.setTopicId("t"); message.setMessageSeq(1L);
        message.setSenderUserId(7L); message.setReceptionOperationId("r");
        when(em.find(com.easyshell.server.ai.model.entity.AiChatMessage.class, 1L)).thenReturn(message);
        var session = new com.easyshell.server.ai.model.entity.AiChatSession(); session.setId("s");
        session.setRuntimeMode(com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode.ROOT_ONLY);
        var topic = new com.easyshell.server.ai.team.entity.AiTeamTopic(); topic.setId("t"); topic.setSessionId("s");
        when(em.find(com.easyshell.server.ai.model.entity.AiChatSession.class, "s", jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)).thenReturn(session);
        when(em.find(com.easyshell.server.ai.team.entity.AiTeamTopic.class, "t", jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)).thenReturn(topic);
        doThrow(new IllegalStateException("rejected context")).when(policy).requireAdmissionContext(eq(session), eq(7L), anyString(), any());
        var hook = new RuntimeTeamMessageAcceptedHook(em, policy, execution, inputs, backlog, Clock.systemUTC(), manager);
        assertThrows(RuntimeException.class, () -> hook.admitAndFreeze(new AcceptedMessage("s", "t", "r", "1", "1", 7)));
        verify(policy).requireAdmissionContext(eq(session), eq(7L), anyString(), any());
        verifyNoInteractions(execution, inputs, backlog);
    }
}
