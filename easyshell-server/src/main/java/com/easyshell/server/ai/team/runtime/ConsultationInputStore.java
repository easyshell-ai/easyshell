package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import java.util.Optional;
import com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase;
import com.easyshell.server.ai.team.entity.TeamTypes.MissingReason;

/** V8 owner implements phase-aware durable storage. No in-memory or SINGLE-table fallback. */
public interface ConsultationInputStore {
    record SlotBinding(String childWorkItemId, String consultationCallId, String expertCallId,
                       Long replyMessageId, MissingReason missingReason) {}
    record PhaseInput(ModelPhase phase, String rootInputId, String consultationCallId,
                      String sourcePlanningCallId, String sourceDecisionDigest,
                      SlotBinding slot1, SlotBinding slot2, RuntimeInputStore.InputSnapshot snapshot) {}
    /** MANDATORY, immutable INSERT, UNIQUE(work,phase), complete same-session/source/speaker FK chain. */
    void insert(PhaseInput input);
    Optional<PhaseInput> find(WorkRef work, ModelPhase phase);
    Optional<WorkRef> findRootWork(String planningInputId, String sessionId, String topicId);
}
