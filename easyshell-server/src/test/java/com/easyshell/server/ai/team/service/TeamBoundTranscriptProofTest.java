package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import java.util.List;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.service.TeamTranscriptAppender.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TeamBoundTranscriptProofTest {
    @AfterEach void clear() { TransactionSynchronizationManager.setActualTransactionActive(false); }

    @Test void immutableProjectionAndStrictCodecPrecedeResourceProofAndNoRootEntityIsLoaded() {
        var f = new Fixture();
        f.appender.verifyBoundWork("s", "t", "root");
        var order = inOrder(f.em, f.codec, f.verifier);
        order.verify(f.em).find(AiChatSession.class, "s");
        order.verify(f.em).find(AiTeamTopic.class, "t");
        order.verify(f.em).createQuery(anyString(), eq(Object[].class));
        order.verify(f.codec).decodeAndVerify(eq(f.document), eq(f.expected));
        order.verify(f.verifier).lockAndVerify(f.scope, ResourceScopeVerifier.Purpose.RESULT_COMMIT);
        verify(f.em, never()).find(eq(AiTeamWorkItem.class), any());
        verify(f.em, never()).persist(any());
    }

    @ParameterizedTest @ValueSource(strings = {"codec-reject", "wrong-proof", "missing-proof", "wrong-binding", "wrong-work", "wrong-actor", "wrong-revision"})
    void invalidScopeNeverReachesLedgerOrWrites(String mismatch) {
        var f = new Fixture();
        switch (mismatch) {
            case "codec-reject" -> when(f.codec.decodeAndVerify(anyString(), any())).thenThrow(new IllegalArgumentException());
            case "wrong-proof" -> when(f.verifier.lockAndVerify(any(), any())).thenReturn(new ResourceScopeVerifier.Proof(
                    new BoundReadScope("other", 2, "digest", f.at, "s", f.scope.initiator(), "binding",
                            ResourceType.HOST, "host", 1, 0, List.of(), f.scope.capture())));
            case "missing-proof" -> when(f.verifier.lockAndVerify(any(), any())).thenReturn(null);
            case "wrong-binding" -> f.row[6] = "other-binding";
            case "wrong-work" -> f.row[0] = f.document.replace("\"workItemId\":\"root\"", "\"workItemId\":\"other\"");
            case "wrong-actor" -> f.row[5] = 2L;
            case "wrong-revision" -> f.row[9] = 1L;
            default -> fail();
        }
        assertThrows(TeamFailure.class, () -> f.appender.verifyBoundWork("s", "t", "root"));
        verify(f.em, never()).find(eq(AiTeamWorkItem.class), any());
        verify(f.em, never()).persist(any());
    }

    @Test void finalConsultationAndAgentPathsRequireProofBeforeRootLoadEvenWithoutBridge() {
        var f = new Fixture();
        when(f.verifier.lockAndVerify(any(), any())).thenReturn(null);
        assertThrows(TeamFailure.class, () -> f.appender.append(new MessageAppend(new Target("s", "t"),
                new ConsultationRequest("question"), new ConsultationRequestSource(new RootAdmission("root", "r", 1, 0),
                "child", "cr", "q", 0, "worker"), List.of(), null)));
        assertThrows(TeamFailure.class, () -> f.appender.append(new MessageAppend(new Target("s", "t"),
                new AgentResult("summary"), new AgentRun("root", "r", "c", 1, 0, "worker"), List.of(), null)));
        // The consultation path has no child projection and must fail before proof; the agent
        // result has a complete root projection and reaches the deliberately rejected proof.
        verify(f.verifier).lockAndVerify(f.scope, ResourceScopeVerifier.Purpose.RESULT_COMMIT);
        verify(f.em, never()).find(eq(AiTeamWorkItem.class), any());
        verify(f.em, never()).persist(any());
    }

    @Test void oldConstructorFailsClosedForBoundButGlobalUsesNoScopeInfrastructure() {
        var f = new Fixture();
        var legacy = new DefaultTeamTranscriptAppender(f.em, mock(LiteUserAccess.class), new SensitiveDataFilter(),
                new ObjectMapper(), new TeamFeaturePolicy(true, true));
        assertThrows(TeamFailure.class, () -> legacy.verifyBoundWork("s", "t", "root"));
        var global = new AiChatSession();
        global.setId("s"); global.setTeamEnabledAt(LocalDateTime.now());
        when(f.em.find(AiChatSession.class, "s")).thenReturn(global);
        assertDoesNotThrow(() -> legacy.verifyBoundWork("s", "t", "root"));
        verifyNoInteractions(f.codec, f.verifier);
    }

    private static class Fixture {
        final EntityManager em = mock(EntityManager.class);
        final ModelScopeCodec codec = mock(ModelScopeCodec.class);
        final ResourceScopeVerifier verifier = mock(ResourceScopeVerifier.class);
        final Instant at = Instant.parse("2026-11-14T00:00:00Z");
        final BoundReadScope scope = new BoundReadScope("snapshot", 2, "digest", at, "s", new Initiator("1", "127.0.0.1"),
                "binding", ResourceType.HOST, "host", 1, 0, List.of(),
                new BoundReadCaptureRef(1, "capture", "inventory-stats-cluster-v1", "digest", "facts"));
        final ModelScopeCodec.Expected expected = new ModelScopeCodec.Expected("snapshot", 2, "digest", at, "s", scope.initiator(), "binding");
        final String document = "{\"snapshot\":{\"work\":{\"sessionId\":\"s\",\"topicId\":\"t\",\"workItemId\":\"root\"},"
                + "\"root\":{\"sessionId\":\"s\",\"topicId\":\"t\",\"workItemId\":\"root\"},"
                + "\"parentSnapshotId\":null,\"authorizationScope\":{\"sourceIp\":\"127.0.0.1\"}}}";
        final Object[] row = {document, "snapshot", 2, "digest", LocalDateTime.ofInstant(at, ZoneOffset.UTC), 1L, "binding", "root", null, 0L};
        final AiChatSession session = new AiChatSession();
        final DefaultTeamTranscriptAppender appender;

        @SuppressWarnings("unchecked") Fixture() {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            session.setId("s"); session.setResourceAgentId("binding"); session.setTeamEnabledAt(LocalDateTime.now());
            when(em.find(AiChatSession.class, "s")).thenReturn(session);
            var topic = new AiTeamTopic(); topic.setId("t"); topic.setSessionId("s"); topic.setState(TopicState.OPEN);
            when(em.find(AiTeamTopic.class, "t")).thenReturn(topic);
            var query = mock(TypedQuery.class, RETURNS_SELF);
            when(em.createQuery(anyString(), eq(Object[].class))).thenReturn(query);
            when(query.getResultList()).thenReturn(java.util.Collections.singletonList(row));
            var probe = mock(TypedQuery.class, RETURNS_SELF);
            when(em.createQuery(anyString(), eq(String.class))).thenReturn(probe);
            when(probe.getResultList()).thenReturn(List.of("root"));
            when(codec.decodeAndVerify(document, expected)).thenReturn(scope);
            when(verifier.lockAndVerify(scope, ResourceScopeVerifier.Purpose.RESULT_COMMIT)).thenReturn(new ResourceScopeVerifier.Proof(scope));
            ObjectProvider<ResourceScopeVerifier> resources = mock(ObjectProvider.class);
            ObjectProvider<ModelScopeCodec> codecs = mock(ObjectProvider.class);
            ObjectProvider<UserSubmissionScopeVerifier> users = mock(ObjectProvider.class);
            when(resources.getIfAvailable()).thenReturn(verifier);
            when(codecs.getIfAvailable()).thenReturn(codec);
            appender = new DefaultTeamTranscriptAppender(em, mock(LiteUserAccess.class), new SensitiveDataFilter(),
                    new ObjectMapper(), new TeamFeaturePolicy(true, true), resources, users, codecs);
        }
    }
}
