package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamConsultationPorts;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;
import java.util.*;
import static com.easyshell.server.ai.team.service.TeamTranscriptAppender.*;

/**
 * No locks are acquired here: execution owns the session/root/child/ledger lock order.
 * Original caller lease and revision expectations are forwarded without substituting current values.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class TeamConsultationTranscript implements TeamConsultationPorts.Transcript {
    private final EntityManager em;
    private final TeamTranscriptAppender appender;
    public TeamConsultationTranscript(EntityManager em, TeamTranscriptAppender appender) { this.em = em; this.appender = appender; }

    @Override public String appendRequest(TeamConsultationPorts.ConsultationMessage c) {
        if (c != null && c.root() != null) {
            appender.verifyBoundWork(c.root().sessionId(), c.root().topicId(), c.root().workItemId());
        }
        if (c != null && c.child() != null) {
            appender.verifyBoundWork(c.child().sessionId(), c.child().topicId(), c.child().workItemId());
        }
        if (c == null || c.root() == null || c.child() == null || c.slot() == null || c.consultationCall() == null
                || c.rootLease() == null || c.expectedQRevision() < 0) throw invalid();
        var root = em.find(AiTeamWorkItem.class, c.root().workItemId());
        var child = em.find(AiTeamWorkItem.class, c.child().workItemId());
        var q = em.find(AiTeamCall.class, c.consultationCall().callId());
        if (root == null || child == null || q == null || !Objects.equals(child.getChildSlot(), c.slot().childSlot())
                || !c.root().sessionId().equals(c.child().sessionId()) || !c.root().topicId().equals(c.child().topicId())
                || !c.root().sessionId().equals(root.getSessionId()) || !c.root().topicId().equals(root.getTopicId())
                || !c.child().sessionId().equals(child.getSessionId()) || !c.child().topicId().equals(child.getTopicId())
                || !child.getId().equals(q.getWorkItemId()) || !c.consultationCall().run().work().equals(c.child())
                || !c.consultationCall().run().runId().equals(q.getRunId())
                || !c.rootLease().run().work().equals(c.root()) || !Objects.equals(root.getActiveRunId(), c.rootLease().run().runId())
                || !Objects.equals(root.getLeaseOwnerId(), c.rootLease().ownerId())
                || !Objects.equals(root.getRevision(), c.rootLease().workRevision())
                || !Objects.equals(root.getFenceToken(), c.rootLease().fence())
                || !Objects.equals(q.getRootAdmissionFence(), c.rootLease().fence())
                || !Objects.equals(q.getRevision(), c.expectedQRevision())
                || child.getSourcePlanningCallId() == null) throw invalid();
        var planning = em.find(AiTeamCall.class, child.getSourcePlanningCallId());
        if (planning == null || !planning.getRunId().equals(c.rootLease().run().runId())) throw invalid();
        return appender.append(new MessageAppend(new Target(c.root().sessionId(), c.root().topicId()), new ConsultationRequest(c.question()),
                new ConsultationRequestSource(new RootAdmission(root.getId(), c.rootLease().run().runId(), c.rootLease().fence(), c.rootCancellationGeneration()),
                        child.getId(), c.consultationCall().run().runId(), q.getId(), c.expectedQRevision(), c.rootLease().ownerId()), List.of(), null)).messageId();
    }

    @Override public String appendReply(TeamConsultationPorts.ConsultationReply c) {
        if (c == null || c.childLease() == null || c.modelCall() == null || c.consultationCallId() == null
                || c.requestMessageId() == null || c.rootAdmission() == null || c.expectedExpertCallRevision() < 0) throw invalid();
        appender.verifyBoundWork(c.rootAdmission().planningRun().work().sessionId(),
                c.rootAdmission().planningRun().work().topicId(), c.rootAdmission().planningRun().work().workItemId());
        appender.verifyBoundWork(c.modelCall().run().work().sessionId(),
                c.modelCall().run().work().topicId(), c.modelCall().run().work().workItemId());
        var rootRef = c.rootAdmission().planningRun().work();
        var childRef = c.modelCall().run().work();
        var q = em.find(AiTeamCall.class, c.consultationCallId());
        var e = em.find(AiTeamCall.class, c.modelCall().callId());
        if (q == null || e == null || !Objects.equals(e.getRevision(), c.expectedExpertCallRevision())) throw invalid();
        var child = em.find(AiTeamWorkItem.class, e.getWorkItemId());
        if (child == null || !c.modelCall().run().work().workItemId().equals(child.getId())
                || !c.modelCall().run().equals(c.childLease().run()) || !c.modelCall().run().runId().equals(e.getRunId())) throw invalid();
        var planning = em.find(AiTeamCall.class, child.getSourcePlanningCallId());
        if (planning == null || !c.rootAdmission().planningRun().runId().equals(planning.getRunId())
                || !c.rootAdmission().planningRun().work().workItemId().equals(child.getRootWorkItemId())
                || !c.rootAdmission().planningRun().work().sessionId().equals(child.getSessionId())
                || !c.rootAdmission().planningRun().work().topicId().equals(child.getTopicId())
                || !Objects.equals(planning.getAdmissionFence(), c.rootAdmission().fence())
                || !Objects.equals(q.getRootAdmissionFence(), c.rootAdmission().fence())
                || !Objects.equals(child.getLeaseOwnerId(), c.childLease().ownerId())
                || !Objects.equals(child.getRevision(), c.childLease().workRevision())
                || !Objects.equals(child.getFenceToken(), c.childLease().fence())) throw invalid();
        Long requestId;
        try { requestId = Long.valueOf(c.requestMessageId()); } catch (NumberFormatException failure) { throw invalid(); }
        var request = em.find(com.easyshell.server.ai.model.entity.AiChatMessage.class, requestId);
        if (request == null || !e.getSessionId().equals(request.getSessionId()) || !e.getTopicId().equals(request.getTopicId())
                || !q.getId().equals(request.getConsultationCallId()) || !q.getId().equals(request.getCallId())) throw invalid();
        return appender.append(new MessageAppend(new Target(c.modelCall().run().work().sessionId(), c.modelCall().run().work().topicId()),
                new ConsultationReply(c.content()), new ConsultationReplySource(new RootAdmission(child.getRootWorkItemId(), c.rootAdmission().planningRun().runId(),
                        c.rootAdmission().fence(), c.rootAdmission().cancellationGeneration()), child.getId(), e.getRunId(), q.getId(), e.getId(),
                        c.childLease().fence(), c.expectedExpertCallRevision(), c.childLease().ownerId()), List.of(), null)).messageId();
    }
    private static TeamFailure invalid() { return new TeamFailure(400, "INVALID_CONSULTATION_TRANSCRIPT"); }
}
