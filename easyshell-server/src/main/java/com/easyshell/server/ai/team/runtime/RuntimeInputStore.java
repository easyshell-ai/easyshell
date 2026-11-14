package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import java.time.LocalDateTime;
import java.util.Optional;

/** Schema owner's durable port. No in-memory production implementation is permitted. */
public interface RuntimeInputStore {
    /** MANDATORY: same USER append/admitWork transaction. INSERT only, UNIQUE(workItemId). */
    void insert(InputSnapshot snapshot);
    Optional<InputSnapshot> findByWork(WorkRef work);
    Optional<InputSnapshot> findById(String id);

    /** Read actual Call.modelInputId; must not infer binding from UNIQUE(workItemId). */
    Optional<String> boundInputId(CallRef call);

    /** Exact proposed AiTeamModelInput columns. inputTokenCount is a safe upper bound, NOT provider usage. */
    record InputSnapshot(String id, String sessionId, String topicId, String workItemId,
            Long sourceMessageId, Long messageCutoffSeq, String speakerParticipantId,
            String speakerAgentIdentityId, String templateRef, String templateVersion,
            Integer configSchemaVersion, String configJson, Integer inputSchemaVersion, String inputJson,
            String inputDigest, String configDigest, String tokenCounter, Long inputTokenCount,
            Long maxInputTokens, Long maxOutputTokens, Long timeoutMillis, LocalDateTime createdAt) {
        public WorkRef work() { return new WorkRef(sessionId, topicId, workItemId); }
        public String configurationRef() { return id + ":" + configDigest; }
        public long reservedTokens() { return Math.addExact(inputTokenCount, maxOutputTokens); }
    }
}
