package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.team.entity.*;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.easyshell.server.ai.team.service.TeamTranscriptAppender.*;

class TeamExecutionLifecycleEventsTest {
    @Test void bridgesInOrderWithLedgerReferencesOnly() {
        var transcript = mock(TeamTranscriptAppender.class); var bridge = new TeamExecutionLifecycleEvents(transcript);
        var w = new AiTeamWorkItem(); w.setId("w"); w.setSessionId("s");
        var r = new AiTeamRun(); r.setId("r"); var c = new AiTeamCall(); c.setId("c");
        bridge.append(w, r, c);
        var actor = new LedgerActor("w", "r", "c"); var order = inOrder(transcript);
        order.verify(transcript).appendEvent(new EventAppend("s", actor, new WorkItemChanged("w")));
        order.verify(transcript).appendEvent(new EventAppend("s", actor, new RunChanged("w", "r")));
        order.verify(transcript).appendEvent(new EventAppend("s", actor, new CallChanged("w", "r", "c")));
        verifyNoMoreInteractions(transcript);
        assertEquals(Propagation.MANDATORY, TeamExecutionLifecycleEvents.class.getAnnotation(Transactional.class).propagation());
    }

    @Test void bridgePropagatesAppenderFailureAndRejectsCallWithoutRun() {
        var transcript = mock(TeamTranscriptAppender.class); var bridge = new TeamExecutionLifecycleEvents(transcript);
        var w = new AiTeamWorkItem(); w.setId("w"); w.setSessionId("s");
        assertThrows(TeamFailure.class, () -> bridge.append(w, null, new AiTeamCall()));
        verifyNoInteractions(transcript);
        when(transcript.appendEvent(any())).thenThrow(new TeamFailure(409, "EVENT_REJECTED"));
        assertThrows(TeamFailure.class, () -> bridge.append(w, null, null));
    }

    @Test void preservesUserAndControlledSystemSources() {
        var transcript = mock(TeamTranscriptAppender.class); var bridge = new TeamExecutionLifecycleEvents(transcript);
        var w = new AiTeamWorkItem(); w.setId("w"); w.setSessionId("s"); w.setInitiatorUserId(1L);
        var ledger = new LedgerActor("w", null, null);
        bridge.append(w, null, null, new com.easyshell.server.ai.team.execution.TeamExecutionDependencies.UserLifecycleActor(2));
        verify(transcript).appendEvent(new EventAppend("s", new UserLifecycleActor(ledger, 2), new WorkItemChanged("w")));
        bridge.append(w, null, null, new com.easyshell.server.ai.team.execution.TeamExecutionDependencies.SystemLifecycleActor());
        verify(transcript).appendEvent(new EventAppend("s", new SystemLifecycleActor(ledger), new WorkItemChanged("w")));
    }
}
