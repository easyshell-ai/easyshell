package com.easyshell.server.ai.team.runtime.facts;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.easyshell.server.ai.tool.scope.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BoundFactsCollectorTest {
    @AfterEach void clear() { TransactionSynchronizationManager.clear(); }
    @Test @SuppressWarnings("unchecked") void capturesOnlyCurrentUserAndComputesStatsFromOneInventory() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        var em = mock(EntityManager.class); var resources = mock(BoundFactsPorts.Resources.class);
        var reader = mock(ScopedResourceReader.class); var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var session = new AiChatSession(); session.setId("s"); session.setRuntimeMode(RuntimeMode.CONSULTATION_V1);
        session.setResourceAgentId("resource"); session.setTeamEnabledAt(LocalDateTime.now()); session.setLastMessageSeq(5L);
        var topic = new AiTeamTopic(); topic.setId("t"); topic.setSessionId("s"); topic.setState(TopicState.OPEN);
        var message = new AiChatMessage(); message.setId(1L); message.setSessionId("s"); message.setTopicId("t");
        message.setMessageSeq(5L); message.setKind(MessageKind.TEXT); message.setSenderKind(ActorKind.USER);
        message.setProvenanceType(ProvenanceType.USER_SUBMISSION); message.setSenderUserId(7L); message.setInitiatorUserId(7L);
        message.setReceptionOperationId("reception"); message.setContent("current question");
        var reception = new AiTeamReceptionOperation(); reception.setSessionId("s"); reception.setRequesterUserId(7L);
        reception.setStatus(ReceptionStatus.ACCEPTED); reception.setOperationType(OperationType.SEND_MESSAGE);
        reception.setApplyDeadlineAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(1));
        when(em.find(AiChatSession.class, "s")).thenReturn(session); when(em.find(AiTeamTopic.class, "t")).thenReturn(topic);
        when(em.find(AiChatMessage.class, 1L)).thenReturn(message); when(em.find(AiTeamReceptionOperation.class, "reception")).thenReturn(reception);
        var scope = new ResourceScope("resource", ResourceType.HOST, "host", 1, 7L, "internal-source",
                List.of(new ResourceScope.HostTarget("host", 1)), 0);
        when(resources.resolveCurrentReadScopeInCurrentTransaction("resource", 7, "internal-source")).thenReturn(scope);
        when(resources.withCurrentScopeInCurrentTransaction(eq(scope), any())).thenAnswer(i ->
                ((Function<ResourceScope, Object>) i.getArgument(1)).apply(scope));
        when(reader.listHosts(any())).thenReturn(List.of(new ScopedResourceReader.HostView("host", 1, "hostname", "127.0.0.1",
                "linux", "amd64", 1, 10.0, 20.0, 30.0)));
        var json = new ObjectMapper();
        var collector = new DefaultBoundFactsCollector(em, resources, reader, new ScopedToolOutput(json, new SensitiveDataFilter()),
                json, Clock.systemUTC(), manager);
        var root = new WorkRef("s", "t", UUID.nameUUIDFromBytes("team-root:s:reception".getBytes(StandardCharsets.UTF_8)).toString());
        var captured = collector.capture(new BoundFactsCollector.Request(root, 7, "internal-source", "resource", 1, scope));
        assertEquals(10.0, captured.facts().stats().averageCpu()); assertEquals(1, captured.facts().stats().total());
        assertEquals("current question", captured.currentUserText()); assertEquals(5, captured.sourceMessageSeq());
        assertFalse(captured.filteredFactsJson().contains("internal-source"));
        verify(reader).listHosts(any()); verifyNoMoreInteractions(reader);
        verify(em, never()).createQuery(anyString(), eq(AiChatMessage.class));
        verify(resources, times(2)).requireExactReadScopeInCurrentTransaction(scope);
        verify(resources, never()).resolveCurrentReadScopeInCurrentTransaction(anyString(), anyLong(), any());
        assertEquals(captured.factsDigest(), captured.asCaptureRef().factsDigest());
        assertEquals(captured.scope().capabilityDigest(), captured.asCaptureRef().capabilityDigest());
        try {
            assertEquals(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(captured.filteredFactsJson().getBytes(StandardCharsets.UTF_8))), captured.factsDigest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        clearInvocations(reader);
        assertThrows(RuntimeException.class, () -> collector.capture(new BoundFactsCollector.Request(root, 7, "internal-source", "resource", 1, null)));
        verifyNoInteractions(reader);
    }
}
