package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpertSlot;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import org.junit.jupiter.api.Test;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeWorkerQualificationTest {
    @Test void delegatesThreeSeatAuthorityAndChecksChildSlotRecipientWithoutWrites() {
        var single = mock(TeamRuntimePolicy.class); when(single.enabled()).thenReturn(true);
        var central = mock(RuntimeConsultationExecutionPolicy.class);
        var adapter = new RuntimeWorkerQualification(single, central);
        var session = new AiChatSession(); session.setId("s"); session.setRuntimeMode(RuntimeMode.CONSULTATION_V1);
        var topic = new AiTeamTopic(); topic.setId("t"); topic.setSessionId("s");
        var child = new AiTeamWorkItem(); child.setId("child"); child.setSessionId("s"); child.setTopicId("t");
        child.setRootWorkItemId("root"); child.setParentWorkItemId("root"); child.setDepth(1); child.setChildSlot(1);
        child.setInitiatorUserId(7L); child.setExecutionPlan(ExecutionPlan.ONE_ROUND_TWO_EXPERTS);
        child.setRecipientParticipantId("resource"); child.setExecutionOwnerId("resource");
        var root = new WorkRef("s", "t", "root");
        when(central.expertHint(root, ExpertSlot.RESOURCE)).thenReturn(new Speaker("resource", "identity"));
        assertTrue(adapter.consultationEligible(session, topic, child, 7));
        verify(central).requireEligibleHint(root, 7);
        verify(central, never()).requireEligible(any(), anyLong());
        verify(central, never()).expert(any(), any());
        child.setRecipientParticipantId("safety"); assertFalse(adapter.consultationEligible(session, topic, child, 7));
        when(single.enabled()).thenReturn(false); clearInvocations(central);
        assertFalse(adapter.consultationEligible(session, topic, child, 7)); verifyNoInteractions(central);
    }
}
