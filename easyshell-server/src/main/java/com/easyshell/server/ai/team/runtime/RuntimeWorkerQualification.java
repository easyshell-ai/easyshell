package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpertSlot;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import com.easyshell.server.ai.team.worker.DefaultTeamWorkerCandidates.Qualification;
import java.util.Objects;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;

/** Read-only scheduling hints. Exposes no Admission interface and delegates all seat/catalog authority. */
public final class RuntimeWorkerQualification implements Qualification {
    private final TeamRuntimePolicy single;
    private final RuntimeConsultationExecutionPolicy consultation;
    public RuntimeWorkerQualification(TeamRuntimePolicy single, RuntimeConsultationExecutionPolicy consultation) {
        this.single = Objects.requireNonNull(single); this.consultation = Objects.requireNonNull(consultation);
    }
    @Override public boolean enabled() { return single.enabled(); }
    @Override public boolean eligible(AiChatSession session, AiTeamTopic topic, long actor) {
        return single.eligible(session, topic, actor);
    }
    @Override public boolean consultationEligible(AiChatSession session, AiTeamTopic topic, AiTeamWorkItem work, long actor) {
        if (!enabled()) return false;
        try {
            if (session == null || topic == null || work == null || session.getRuntimeMode() != RuntimeMode.CONSULTATION_V1
                    || !session.getId().equals(topic.getSessionId()) || !session.getId().equals(work.getSessionId())
                    || !topic.getId().equals(work.getTopicId()) || !Objects.equals(work.getInitiatorUserId(), actor)
                    || work.getExecutionPlan() != ExecutionPlan.ONE_ROUND_TWO_EXPERTS) return false;
            var root = new WorkRef(work.getSessionId(), work.getTopicId(), work.getRootWorkItemId());
            consultation.requireEligibleHint(root, actor);
            if (work.getParentWorkItemId() != null) {
                if (!work.getRootWorkItemId().equals(work.getParentWorkItemId()) || !Integer.valueOf(1).equals(work.getDepth())) return false;
                var slot = Integer.valueOf(1).equals(work.getChildSlot()) ? ExpertSlot.RESOURCE
                        : Integer.valueOf(2).equals(work.getChildSlot()) ? ExpertSlot.SAFETY : null;
                if (slot == null) return false;
                var speaker = consultation.expertHint(root, slot);
                return speaker.participantId().equals(work.getRecipientParticipantId())
                        && speaker.participantId().equals(work.getExecutionOwnerId());
            }
            return work.getId().equals(work.getRootWorkItemId()) && Integer.valueOf(0).equals(work.getDepth())
                    && topic.getCoordinatorParticipantId().equals(work.getRecipientParticipantId())
                    && topic.getCoordinatorParticipantId().equals(work.getExecutionOwnerId());
        } catch (RuntimeException unavailable) { return false; }
    }
}
