package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.runtime.*;
import com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpertSlot;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import org.junit.jupiter.api.Test;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeWorkerQualificationTest {
    @Test void actualAdapterDelegatesRosterAuthorityAndRejectsWrongExpertRecipient() {
        var single=mock(TeamRuntimePolicy.class);
        var policy=mock(RuntimeConsultationExecutionPolicy.class);
        when(single.enabled()).thenReturn(true);
        var adapter=new RuntimeWorkerQualification(single,policy);
        var session=new AiChatSession(); session.setId("s"); session.setRuntimeMode(RuntimeMode.CONSULTATION_V1);
        var topic=new AiTeamTopic(); topic.setId("t"); topic.setSessionId("s");
        var child=new AiTeamWorkItem(); child.setId("child"); child.setSessionId("s");child.setTopicId("t");
        child.setRootWorkItemId("root");child.setParentWorkItemId("root");child.setDepth(1);child.setChildSlot(1);
        child.setExecutionPlan(ExecutionPlan.ONE_ROUND_TWO_EXPERTS);child.setInitiatorUserId(1L);
        child.setRecipientParticipantId("expert");child.setExecutionOwnerId("expert");
        var root=new WorkRef("s","t","root");
        when(policy.expertHint(root,ExpertSlot.RESOURCE)).thenReturn(new Speaker("expert","identity"));
        assertTrue(adapter.consultationEligible(session,topic,child,1));
        verify(policy).requireEligibleHint(root,1);
        verify(policy,never()).requireEligible(any(),anyLong());
        verify(policy,never()).expert(any(),any());
        child.setRecipientParticipantId("coordinator");
        assertFalse(adapter.consultationEligible(session,topic,child,1));
        doThrow(new IllegalStateException("roster unavailable")).when(policy).requireEligibleHint(root,1);
        child.setRecipientParticipantId("expert");
        assertFalse(adapter.consultationEligible(session,topic,child,1));
    }
}
