package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamConsultationPorts;
import com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpertSlot;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import java.time.Instant;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.*;
import java.util.List;
import static com.easyshell.server.ai.team.service.TeamTranscriptAppender.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TeamConsultationTranscriptTest {
    @Test void nullReplyFailsBeforeAnyProofOrDatabaseAccess() {
        var em = mock(EntityManager.class);
        var append = mock(TeamTranscriptAppender.class);
        var bridge = new TeamConsultationTranscript(em, append);
        assertThrows(TeamFailure.class, () -> bridge.appendReply(null));
        verifyNoInteractions(em, append);
    }
    @Test void requestUsesOriginalCallerCredentialsAndRejectsStaleOwnerOrRevision() {
        var em = mock(EntityManager.class); var append = mock(TeamTranscriptAppender.class);
        var root = new AiTeamWorkItem(); root.setId("root"); root.setSessionId("s"); root.setTopicId("t"); root.setLeaseOwnerId("worker");
        root.setActiveRunId("c0-run"); root.setFenceToken(7L);
        var child = new AiTeamWorkItem(); child.setId("child"); child.setSessionId("s"); child.setTopicId("t");
        child.setChildSlot(1); child.setSourcePlanningCallId("c0");
        var q = new AiTeamCall(); q.setId("q"); q.setWorkItemId("child"); q.setRunId("child-run"); q.setRootAdmissionFence(7L); q.setRevision(3L);
        var c0 = new AiTeamCall(); c0.setRunId("c0-run");
        when(em.find(AiTeamWorkItem.class, "root")).thenReturn(root); when(em.find(AiTeamWorkItem.class, "child")).thenReturn(child);
        when(em.find(AiTeamCall.class, "q")).thenReturn(q); when(em.find(AiTeamCall.class, "c0")).thenReturn(c0);
        when(append.append(any())).thenReturn(new AppendResult("message", "1", new EventReceipt("event", "1")));
        var bridge = new TeamConsultationTranscript(em, append);
        var rootRef = new WorkRef("s", "t", "root"); var childRef = new WorkRef("s", "t", "child");
        var rootLease = new Lease(new RunRef(rootRef, "c0-run"), "worker", 7, 0, Instant.now().plusSeconds(60));
        var qRef = new CallRef(new RunRef(childRef, "child-run"), "q");
        assertEquals("message", bridge.appendRequest(new TeamConsultationPorts.ConsultationMessage(
                rootRef, childRef, qRef, 3, ExpertSlot.RESOURCE, "question", rootLease, 2)));
        var order = inOrder(append, em);
        order.verify(append).verifyBoundWork("s", "t", "root");
        order.verify(append).verifyBoundWork("s", "t", "child");
        order.verify(em).find(AiTeamWorkItem.class, "root");
        verify(append).append(new MessageAppend(new Target("s", "t"), new ConsultationRequest("question"),
                new ConsultationRequestSource(new RootAdmission("root", "c0-run", 7, 2), "child", "child-run", "q", 3, "worker"), List.of(), null));
        assertThrows(TeamFailure.class, () -> bridge.appendRequest(new TeamConsultationPorts.ConsultationMessage(
                rootRef, childRef, qRef, 2, ExpertSlot.RESOURCE, "question", rootLease, 2)));
        root.setRevision(1L);
        assertThrows(TeamFailure.class, () -> bridge.appendRequest(new TeamConsultationPorts.ConsultationMessage(
                rootRef, childRef, qRef, 3, ExpertSlot.RESOURCE, "question", rootLease, 2)));
        root.setRevision(0L);
        root.setLeaseOwnerId("replacement-worker");
        assertThrows(TeamFailure.class, () -> bridge.appendRequest(new TeamConsultationPorts.ConsultationMessage(
                rootRef, childRef, qRef, 3, ExpertSlot.RESOURCE, "question", rootLease, 2)));
        verify(append, times(4)).verifyBoundWork("s", "t", "root");
        verify(append, times(4)).verifyBoundWork("s", "t", "child");
        verifyNoMoreInteractions(append);
        verify(em, never()).persist(any());
        assertEquals(Propagation.MANDATORY, TeamConsultationTranscript.class.getAnnotation(Transactional.class).propagation());
    }

    @Test void replyRejectsStaleExpertRevisionOrLeaseOwnerBeforeAppender() {
        var em = mock(EntityManager.class); var append = mock(TeamTranscriptAppender.class);
        var q = new AiTeamCall(); q.setId("q");
        q.setRootAdmissionFence(7L);
        var e = new AiTeamCall(); e.setId("e"); e.setWorkItemId("child"); e.setRunId("erun"); e.setRevision(4L);
        var child = new AiTeamWorkItem(); child.setId("child"); child.setRootWorkItemId("root"); child.setSessionId("s"); child.setTopicId("t");
        child.setSourcePlanningCallId("c0"); child.setLeaseOwnerId("new-worker"); child.setFenceToken(8L);
        var c0 = new AiTeamCall(); c0.setRunId("c0run");
        c0.setAdmissionFence(7L);
        when(em.find(AiTeamCall.class, "q")).thenReturn(q); when(em.find(AiTeamCall.class, "e")).thenReturn(e);
        when(em.find(AiTeamCall.class, "c0")).thenReturn(c0); when(em.find(AiTeamWorkItem.class, "child")).thenReturn(child);
        var childRun = new RunRef(new WorkRef("s", "t", "child"), "erun");
        var call = new CallRef(childRun, "e");
        var admission = new TeamConsultationPorts.RootAdmissionRef(new RunRef(new WorkRef("s", "t", "root"), "c0run"), 7, 2);
        var lease = new Lease(childRun, "original-worker", 8, 0, Instant.now().plusSeconds(60));
        var bridge = new TeamConsultationTranscript(em, append);
        assertThrows(TeamFailure.class, () -> bridge.appendReply(new TeamConsultationPorts.ConsultationReply(
                call, "q", "1", "reply", 3, admission, lease)));
        var order = inOrder(append, em);
        order.verify(append).verifyBoundWork("s", "t", "root");
        order.verify(append).verifyBoundWork("s", "t", "child");
        order.verify(em).find(AiTeamCall.class, "q");
        assertThrows(TeamFailure.class, () -> bridge.appendReply(new TeamConsultationPorts.ConsultationReply(
                call, "q", "1", "reply", 4, admission, lease)));
        child.setLeaseOwnerId("original-worker");
        child.setRevision(1L);
        assertThrows(TeamFailure.class, () -> bridge.appendReply(new TeamConsultationPorts.ConsultationReply(
                call, "q", "1", "reply", 4, admission, lease)));
        child.setRevision(0L);
        c0.setAdmissionFence(6L);
        assertThrows(TeamFailure.class, () -> bridge.appendReply(new TeamConsultationPorts.ConsultationReply(
                call, "q", "1", "reply", 4, admission, lease)));
        verify(append, times(4)).verifyBoundWork("s", "t", "root");
        verify(append, times(4)).verifyBoundWork("s", "t", "child");
        verifyNoMoreInteractions(append);
        verify(em, never()).persist(any());
    }
}
