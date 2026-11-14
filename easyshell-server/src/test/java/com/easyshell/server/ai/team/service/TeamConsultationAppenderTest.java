package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.entity.TeamTypes.*;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import static com.easyshell.server.ai.team.service.TeamTranscriptAppender.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TeamConsultationAppenderTest {
    @AfterEach void clearTransaction() { TransactionSynchronizationManager.setActualTransactionActive(false); }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptsSchemaValidNullModelGenerationForReportedAndUnknownUsage(boolean unknownUsage) {
        var f = new Fixture();
        if (unknownUsage) {
            f.expert.setSettlementState(SettlementState.RESERVED); f.expert.setUsageStatus(UsageStatus.UNKNOWN);
            f.expert.setSettledModelCalls(1L); f.expert.setSettledTokens(0L);
            f.expert.setSettlementRevision(1L); f.expert.setUsageJson("{}");
        }
        var result = f.appender.append(f.reply(2, 7, 8));
        assertEquals("42", result.messageId());
        assertNull(f.expert.getRootCancellationGeneration());
        assertNull(f.expert.getRootAdmissionFence());
        var written = ArgumentCaptor.forClass(Object.class);
        verify(f.em, times(2)).persist(written.capture());
        var message = (AiChatMessage) written.getAllValues().get(0);
        assertEquals(MessageKind.CONSULTATION_REPLY, message.getKind());
        assertEquals("e", message.getCallId()); assertEquals("q", message.getConsultationCallId());
        assertEquals(41L, message.getReplyToMessageId());
        assertEquals("expert", message.getSenderParticipantId());
        assertInstanceOf(AiTeamEvent.class, written.getAllValues().get(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"root-generation", "child-generation", "q-generation", "admission-generation",
            "q-root-fence", "q-admission-fence", "q-planning-parent", "planning-fence", "admission-fence", "child-fence", "expert-fence",
            "admission-child-fence", "parent-q", "planning-root", "planning-run", "expert-run",
            "model-generation", "model-root-fence"})
    void rejectsStaleGenerationOrBrokenAdmissionIdentityBeforeWriting(String mismatch) {
        var f = new Fixture();
        long generation = 2, rootFence = 7, childFence = 8;
        switch (mismatch) {
            // Old child, Q and caller still agree; the persisted root has advanced.
            case "root-generation" -> f.root.setCancellationGeneration(3L);
            case "child-generation" -> f.child.setRootCancellationGeneration(1L);
            case "q-generation" -> f.q.setRootCancellationGeneration(1L);
            case "admission-generation" -> generation = 1;
            case "q-root-fence" -> f.q.setRootAdmissionFence(6L);
            case "q-admission-fence" -> f.q.setAdmissionFence(6L);
            case "q-planning-parent" -> f.q.setParentCallId("other-planning");
            case "planning-fence" -> f.planning.setAdmissionFence(6L);
            case "admission-fence" -> rootFence = 6;
            case "child-fence" -> f.child.setFenceToken(9L);
            case "expert-fence" -> f.expert.setAdmissionFence(9L);
            case "admission-child-fence" -> childFence = 9;
            case "parent-q" -> f.expert.setParentCallId("other-q");
            case "planning-root" -> f.planning.setWorkItemId("other-root");
            case "planning-run" -> f.planning.setRunId("other-run");
            case "expert-run" -> f.expert.setRunId("other-run");
            case "model-generation" -> f.expert.setRootCancellationGeneration(2L);
            case "model-root-fence" -> f.expert.setRootAdmissionFence(7L);
            default -> fail("Unknown mismatch: " + mismatch);
        }
        var command = f.reply(generation, rootFence, childFence);
        assertThrows(TeamFailure.class, () -> f.appender.append(command));
        verify(f.em, never()).persist(any()); verify(f.em, never()).flush();
        assertEquals(0L, f.session.getLastMessageSeq());
    }

    private static class Fixture {
        final EntityManager em = mock(EntityManager.class);
        final LiteUserAccess users = mock(LiteUserAccess.class);
        final DefaultTeamTranscriptAppender appender = new DefaultTeamTranscriptAppender(em, users,
                new SensitiveDataFilter(), new ObjectMapper(), new TeamFeaturePolicy(true));
        final AiChatSession session = new AiChatSession();
        final AiTeamWorkItem root = new AiTeamWorkItem(), child = new AiTeamWorkItem();
        final AiTeamCall q = call("q", "child", "child-run"), expert = call("e", "child", "child-run"),
                planning = call("planning", "root", "root-run");

        @SuppressWarnings("unchecked") Fixture() {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            var future = LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5);
            session.setId("s"); session.setTeamEnabledAt(future.minusMinutes(10)); session.setRuntimeMode(RuntimeMode.CONSULTATION_V1);
            when(em.find(AiChatSession.class, "s")).thenReturn(session);
            var topic = new AiTeamTopic(); topic.setId("t"); topic.setSessionId("s"); topic.setState(TopicState.OPEN);
            when(em.find(AiTeamTopic.class, "t")).thenReturn(topic);
            root.setId("root"); child.setId("child");
            for (var w : List.of(root, child)) {
                w.setSessionId("s"); w.setTopicId("t"); w.setRootWorkItemId("root");
                w.setInitiatorUserId(1L); w.setDeadlineAt(future);
                when(em.find(AiTeamWorkItem.class, w.getId())).thenReturn(w);
            }
            root.setCancellationGeneration(2L); root.setState(ExecutionState.WAITING_CHILDREN);
            root.setScopeSnapshotId("root-scope"); root.setCoordinatorParticipantId("coordinator");
            child.setParentWorkItemId("root"); child.setRootCancellationGeneration(2L);
            child.setParentScopeSnapshotId("root-scope"); child.setScopeSnapshotId("child-scope");
            child.setRecipientParticipantId("expert"); child.setState(ExecutionState.RUNNING); child.setActiveRunId("child-run");
            child.setSourcePlanningCallId("planning"); child.setSourceDecisionDigest("decision");
            child.setFenceToken(8L); child.setLeaseOwnerId("worker"); child.setLeaseExpiresAt(future);
            for (var id : List.of("root-run", "child-run")) {
                var run = new AiTeamRun(); run.setId(id); run.setSessionId("s"); run.setTopicId("t");
                run.setWorkItemId(id.equals("root-run") ? "root" : "child");
                run.setState(id.equals("root-run") ? ExecutionState.FINISHED : ExecutionState.RUNNING);
                when(em.find(AiTeamRun.class, id)).thenReturn(run);
            }
            q.setCallKind(CallKind.CONSULTATION); q.setRequesterWorkItemId("root");
            q.setScopeSnapshotId("child-scope"); q.setRecipientParticipantId("expert");
            q.setSpeakerParticipantId("coordinator"); q.setRequesterParticipantId("coordinator");
            q.setRootCancellationGeneration(2L); q.setRootAdmissionFence(7L); q.setStatus(CallStatus.RUNNING);
            q.setAdmissionFence(7L); q.setParentCallId("planning");
            planning.setCallKind(CallKind.MODEL); planning.setModelPhase(ModelPhase.PLANNING);
            planning.setStatus(CallStatus.SUCCEEDED); planning.setDecisionDigest("decision"); planning.setAdmissionFence(7L);
            expert.setCallKind(CallKind.MODEL); expert.setModelPhase(ModelPhase.EXPERT); expert.setStatus(CallStatus.SUCCEEDED);
            expert.setSettlementState(SettlementState.SETTLED); expert.setUsageStatus(UsageStatus.REPORTED);
            expert.setScopeSnapshotId("child-scope"); expert.setAdmissionFence(8L); expert.setRevision(4L);
            expert.setParentCallId("q"); expert.setSpeakerParticipantId("expert");
            expert.setSpeakerAgentIdentityId("professional-operations-model-only-v1");
            for (var call : List.of(q, expert, planning)) when(em.find(AiTeamCall.class, call.getId())).thenReturn(call);
            var identity = new AiTeamIdentity(); identity.setId(expert.getSpeakerAgentIdentityId());
            identity.setKind(IdentityKind.PROFESSIONAL); identity.setState(IdentityState.ACTIVE);
            identity.setRegistrationKey("team.operations.model-only.v1"); identity.setTemplateRef(identity.getRegistrationKey());
            var participant = new AiTeamParticipant(); participant.setId("expert"); participant.setSessionId("s");
            participant.setState(ParticipantState.ACTIVE); participant.setKind(ParticipantKind.AGENT);
            participant.setAgentIdentityId(identity.getId()); participant.setTemplateRef(identity.getTemplateRef());
            participant.setDisplayNameSnapshot("Expert");
            when(em.find(AiTeamParticipant.class, "expert")).thenReturn(participant);
            when(em.find(AiTeamIdentity.class, identity.getId())).thenReturn(identity);
            var duplicates = mock(TypedQuery.class, RETURNS_SELF);
            when(em.createQuery(anyString(), eq(Long.class))).thenReturn(duplicates);
            when(duplicates.getResultList()).thenReturn(List.of());
            var requests = mock(TypedQuery.class, RETURNS_SELF);
            when(em.createQuery(anyString(), eq(AiChatMessage.class))).thenReturn(requests);
            var request = new AiChatMessage(); request.setId(41L); request.setConsultationCallId("q");
            when(requests.getResultList()).thenReturn(List.of(request));
            doAnswer(invocation -> {
                if (invocation.getArgument(0) instanceof AiChatMessage message) message.setId(42L);
                return null;
            }).when(em).persist(any());
        }

        MessageAppend reply(long generation, long rootFence, long childFence) {
            return new MessageAppend(new Target("s", "t"), new ConsultationReply("expert answer"),
                    new ConsultationReplySource(new RootAdmission("root", "root-run", rootFence, generation),
                            "child", "child-run", "q", "e", childFence, 4, "worker"), List.of(), null);
        }

        private static AiTeamCall call(String id, String work, String run) {
            var call = new AiTeamCall(); call.setId(id); call.setSessionId("s"); call.setTopicId("t");
            call.setWorkItemId(work); call.setRunId(run); return call;
        }
    }
}
