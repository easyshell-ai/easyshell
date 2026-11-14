package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import java.time.LocalDateTime;
import java.util.Optional;
import com.easyshell.server.ai.team.model.TeamBudgetMode;
import com.easyshell.server.ai.team.model.InputCountStatus;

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
            Long maxInputTokens, Long maxOutputTokens, Long timeoutMillis, LocalDateTime createdAt,
            TeamBudgetMode budgetMode, InputCountStatus inputCountStatus) {
        /** Existing STRICT snapshots retain their constructor and digest representation. */
        public InputSnapshot(String id, String sessionId, String topicId, String workItemId,
                Long sourceMessageId, Long messageCutoffSeq, String speakerParticipantId,
                String speakerAgentIdentityId, String templateRef, String templateVersion,
                Integer configSchemaVersion, String configJson, Integer inputSchemaVersion, String inputJson,
                String inputDigest, String configDigest, String tokenCounter, Long inputTokenCount,
                Long maxInputTokens, Long maxOutputTokens, Long timeoutMillis, LocalDateTime createdAt) {
            this(id, sessionId, topicId, workItemId, sourceMessageId, messageCutoffSeq, speakerParticipantId,
                    speakerAgentIdentityId, templateRef, templateVersion, configSchemaVersion, configJson,
                    inputSchemaVersion, inputJson, inputDigest, configDigest, tokenCounter, inputTokenCount,
                    maxInputTokens, maxOutputTokens, timeoutMillis, createdAt, TeamBudgetMode.STRICT, InputCountStatus.COUNTED);
        }
        public InputSnapshot {
            java.util.Objects.requireNonNull(budgetMode);
            java.util.Objects.requireNonNull(inputCountStatus);
            if (budgetMode == TeamBudgetMode.ACTUAL_USAGE) {
                if (inputCountStatus != InputCountStatus.UNKNOWN || tokenCounter != null || inputTokenCount != null
                        || maxInputTokens != null) throw new IllegalArgumentException("INVALID_INPUT_COUNT");
            } else if (inputCountStatus != InputCountStatus.COUNTED || tokenCounter == null || tokenCounter.isBlank()
                    || inputTokenCount == null || inputTokenCount <= 0 || maxInputTokens == null || maxInputTokens < inputTokenCount) {
                throw new IllegalArgumentException("INVALID_INPUT_COUNT");
            }
        }
        public WorkRef work() { return new WorkRef(sessionId, topicId, workItemId); }
        public String configurationRef() { return id + ":" + configDigest; }
        public long reservedTokens() { return budgetMode == TeamBudgetMode.ACTUAL_USAGE ? 0 : Math.addExact(inputTokenCount, maxOutputTokens); }
    }
}
