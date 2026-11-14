package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.service.TeamTranscriptAppender;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.time.*;
import java.util.*;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

class TeamConsultationCancellationTest {
    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false","true,false","false,true","true,true"})
    void consultationRelationIsCancelledWhileOnlySentModelBecomesUnknown(boolean sent,boolean system) {
        var em=mock(EntityManager.class); var sessions=mock(AiChatSessionRepository.class);
        var works=mock(AiTeamWorkItemRepository.class); var runs=mock(AiTeamRunRepository.class); var calls=mock(AiTeamCallRepository.class);
        var manager=mock(PlatformTransactionManager.class); when(manager.getTransaction(any())).thenAnswer(i->new SimpleTransactionStatus());
        var session=new AiChatSession(); session.setRuntimeMode(RuntimeMode.CONSULTATION_V1);
        var topic=new AiTeamTopic(); topic.setSessionId("s");
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(session));
        when(em.find(eq(AiTeamTopic.class),eq("t"),any(LockModeType.class))).thenReturn(topic);
        var root=work("root"); root.setRootWorkItemId("root"); root.setState(ExecutionState.WAITING_CHILDREN);
        root.setScopeSnapshotId("root-scope"); root.setScopeSchemaVersion(1); root.setScopeDigest("digest");
        root.setReservedModelCalls(3L); root.setReservedTokens(300L);
        root.setDeadlineAt(LocalDateTime.of(2000,1,1,0,0));
        var child=work("child"); child.setParentWorkItemId("root"); child.setRootWorkItemId("root"); child.setChildSlot(1);
        child.setScopeSchemaVersion(1); child.setScopeDigest("digest"); child.setParentScopeSnapshotId("root-scope");
        child.setRootCancellationGeneration(0L); child.setActiveRunId("run"); child.setState(sent?ExecutionState.RUNNING:ExecutionState.QUEUED);
        child.setParentReservationId("reservation"); child.setParentReservedTokens(100L); child.setParentReservedModelCalls(1L);
        child.setParentSettlementState(SettlementState.RESERVED); child.setParentSettlementRevision(0L);
        when(works.findBySessionIdAndId("s","root")).thenReturn(Optional.of(root));
        when(works.findBySessionIdAndIdForUpdate("s","root")).thenReturn(Optional.of(root));
        when(works.findBySessionIdAndIdForUpdate("s","child")).thenReturn(Optional.of(child));
        var run=new AiTeamRun(); run.setId("run"); run.setWorkItemId("child"); run.setTopicId("t"); run.setState(sent?ExecutionState.RUNNING:ExecutionState.QUEUED);
        when(runs.findBySessionIdAndIdForUpdate("s","run")).thenReturn(Optional.of(run));
        var q=new AiTeamCall(); q.setId("q"); q.setWorkItemId("child"); q.setRunId("run"); q.setTopicId("t");
        q.setCallKind(CallKind.CONSULTATION); q.setStatus(CallStatus.RUNNING); q.setSettlementState(SettlementState.RESERVED);
        var e=new AiTeamCall(); e.setId("e"); e.setWorkItemId("child"); e.setRunId("run"); e.setTopicId("t");
        e.setCallKind(CallKind.MODEL); e.setStatus(CallStatus.RUNNING); e.setSettlementState(SettlementState.RESERVED);
        when(calls.findBySessionIdAndRunIdOrderByCreatedAtAscIdAsc("s","run")).thenReturn(sent?List.of(q,e):List.of(q));
        when(calls.findBySessionIdAndIdForUpdate("s","q")).thenReturn(Optional.of(q));
        when(calls.findBySessionIdAndIdForUpdate("s","e")).thenReturn(Optional.of(e));
        var plan=new AiTeamCall(); plan.setResultRefJson("{\"summaryReservedTokens\":100}");
        @SuppressWarnings("unchecked") TypedQuery<AiTeamWorkItem> children=mock(TypedQuery.class);
        when(em.createQuery(startsWith("select w from"),eq(AiTeamWorkItem.class))).thenReturn(children);
        when(children.setParameter(anyString(),any())).thenReturn(children); when(children.setMaxResults(anyInt())).thenReturn(children);
        when(children.getResultList()).thenReturn(List.of(child));
        @SuppressWarnings("unchecked") TypedQuery<AiTeamCall> planning=mock(TypedQuery.class);
        when(em.createQuery(startsWith("select c from"),eq(AiTeamCall.class))).thenReturn(planning);
        when(planning.setParameter(anyString(),any())).thenReturn(planning); when(planning.setMaxResults(anyInt())).thenReturn(planning);
        when(planning.getResultList()).thenReturn(List.of(plan));
        @SuppressWarnings("unchecked") TypedQuery<Long> summaryCount=mock(TypedQuery.class);
        when(em.createQuery(startsWith("select count(c)"),eq(Long.class))).thenReturn(summaryCount);
        when(summaryCount.setParameter(anyString(),any())).thenReturn(summaryCount);
        when(summaryCount.getSingleResult()).thenReturn(0L);
        @SuppressWarnings("unchecked") TypedQuery<String> pending=mock(TypedQuery.class);
        when(em.createQuery(anyString(),eq(String.class))).thenReturn(pending); when(pending.setParameter(anyString(),any())).thenReturn(pending);
        when(pending.setMaxResults(anyInt())).thenReturn(pending); when(pending.getResultList()).thenReturn(List.of());
        var events=mock(TeamExecutionDependencies.LifecycleEvents.class);
        TeamExecutionDependencies.LifecycleActor actor=system?new TeamExecutionDependencies.SystemLifecycleActor():new TeamExecutionDependencies.UserLifecycleActor(2);
        doAnswer(invocation->{
            assertEquals(ExecutionState.FINISHED,root.getState());
            assertEquals(sent?ExecutionOutcome.UNKNOWN:system?ExecutionOutcome.FAILED:ExecutionOutcome.CANCELLED,root.getOutcome());
            assertEquals(sent?200L:100L,root.getReservedTokens());
            assertEquals(ExecutionState.FINISHED,run.getState());
            return null;
        }).when(events).append(any(),nullable(AiTeamRun.class),nullable(AiTeamCall.class),eq(actor));
        var service=new DefaultTeamConsultationService(em,sessions,works,runs,calls,mock(AiTeamModelInputRepository.class),
                mock(TeamConsultationPorts.Policy.class),mock(TeamConsultationPorts.Inputs.class),mock(TeamConsultationPorts.Transcript.class),
                mock(TeamTranscriptAppender.class),events,mock(LiteUserAccess.class),
                new ObjectMapper(),Clock.systemUTC(),manager);
        if(system) service.expireOrCancel(new SystemExpiration(new WorkRef("s","t","root"),0,0,ExpirationReason.DEADLINE_EXCEEDED,null));
        else service.cancelTree(new CancelTree(new WorkRef("s","t","root"),0,0,new UserCancellation(new Initiator("2","127.0.0.1"))));
        assertEquals(CallStatus.CANCELLED,q.getStatus()); assertEquals(SettlementState.SETTLED,q.getSettlementState());
        assertEquals(1L,q.getSettlementRevision()); assertEquals(CollaborationStage.FINISHED,child.getCollaborationStage());
        assertEquals(sent?ExecutionOutcome.UNKNOWN:ExecutionOutcome.CANCELLED,child.getOutcome());
        assertEquals(sent?200L:100L,root.getReservedTokens());
        assertEquals(sent?2L:1L,root.getReservedModelCalls());
        if(sent) { assertEquals(CallStatus.UNKNOWN,e.getStatus()); assertEquals(SettlementState.RESERVED,e.getSettlementState()); }
        else assertEquals(SettlementState.SETTLED,child.getParentSettlementState());
        verify(events,times(1)).append(child,run,q,actor);
        if(sent) verify(events,times(1)).append(child,run,e,actor);
        else verify(events,never()).append(child,run,e,actor);
        verify(events,never()).append(child,run,null,actor);
        clearInvocations(events);
        if(system) service.expireOrCancel(new SystemExpiration(new WorkRef("s","t","root"),root.getRevision(),root.getCancellationGeneration(),ExpirationReason.DEADLINE_EXCEEDED,null));
        else service.cancelTree(new CancelTree(new WorkRef("s","t","root"),root.getRevision(),root.getCancellationGeneration(),new UserCancellation(new Initiator("2","127.0.0.1"))));
        verifyNoInteractions(events);
    }
    private static AiTeamWorkItem work(String id) {
        var w=new AiTeamWorkItem(); w.setId(id); w.setSessionId("s"); w.setTopicId("t");
        w.setExecutionPlan(ExecutionPlan.ONE_ROUND_TWO_EXPERTS); w.setCollaborationStage(CollaborationStage.CONSULTING); return w;
    }
}
