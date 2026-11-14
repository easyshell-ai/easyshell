package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.entity.AiTeamCall;
import com.easyshell.server.ai.team.entity.AiTeamModelInput;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.Objects;
import java.util.Optional;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.require;

/** Uses the schema owner's actual entity. No Spring registration or independent transactions. */
public final class JpaRuntimeInputStore implements RuntimeInputStore {
    private final EntityManager em;
    public JpaRuntimeInputStore(EntityManager em) { this.em = Objects.requireNonNull(em); }

    @Override public void insert(InputSnapshot s) {
        transaction();
        require(!TransactionSynchronizationManager.isCurrentTransactionReadOnly(), "RUNTIME_WRITE_TRANSACTION_REQUIRED");
        // Flush prerequisite Work/source/reception/session writes BEFORE queueing snapshot INSERT.
        // Hibernate may otherwise execute inserts before dirty updates needed by the DB insert guard.
        // Same transaction only: a later failure still rolls all prerequisite writes back.
        em.flush();
        var row = new AiTeamModelInput();
        row.setBudgetMode(s.budgetMode()); row.setInputCountStatus(s.inputCountStatus());
        row.setId(s.id()); row.setSessionId(s.sessionId()); row.setTopicId(s.topicId()); row.setWorkItemId(s.workItemId());
        row.setSourceMessageId(s.sourceMessageId()); row.setMessageCutoffSeq(s.messageCutoffSeq());
        row.setSpeakerParticipantId(s.speakerParticipantId()); row.setSpeakerAgentIdentityId(s.speakerAgentIdentityId());
        row.setTemplateRef(s.templateRef()); row.setTemplateVersion(s.templateVersion());
        row.setConfigSchemaVersion(s.configSchemaVersion()); row.setConfigJson(s.configJson());
        row.setInputSchemaVersion(s.inputSchemaVersion()); row.setInputJson(s.inputJson());
        row.setInputDigest(s.inputDigest()); row.setConfigDigest(s.configDigest()); row.setTokenCounter(s.tokenCounter());
        row.setInputTokenCount(s.inputTokenCount()); row.setMaxInputTokens(s.maxInputTokens());
        row.setMaxOutputTokens(s.maxOutputTokens()); row.setTimeoutMillis(s.timeoutMillis()); row.setCreatedAt(s.createdAt());
        em.persist(row); // no merge/update or separate commit; FK/UNIQUE participate in caller rollback.
    }
    @Override public Optional<InputSnapshot> findByWork(WorkRef work) {
        transaction();
        return em.createQuery("select i from AiTeamModelInput i where i.sessionId = :session and i.topicId = :topic "
                        + "and i.workItemId = :work and i.modelPhase = :phase", AiTeamModelInput.class)
                .setParameter("session", work.sessionId()).setParameter("topic", work.topicId())
                .setParameter("work", work.workItemId()).setParameter("phase", com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase.SINGLE)
                .setMaxResults(2).getResultStream()
                .reduce((a, b) -> { throw TeamRuntimePolicy.failure("INPUT_INTEGRITY_ERROR"); }).map(JpaRuntimeInputStore::snapshot);
    }
    @Override public Optional<InputSnapshot> findById(String id) {
        transaction(); return Optional.ofNullable(em.find(AiTeamModelInput.class, id)).map(JpaRuntimeInputStore::snapshot);
    }
    @Override public Optional<String> boundInputId(CallRef ref) {
        transaction();
        var row = em.find(AiTeamCall.class, ref.callId());
        if (row == null) return Optional.empty();
        require(ref.run().runId().equals(row.getRunId()) && ref.run().work().sessionId().equals(row.getSessionId())
                && ref.run().work().topicId().equals(row.getTopicId()) && ref.run().work().workItemId().equals(row.getWorkItemId()),
                "RELATION_MISMATCH");
        return Optional.ofNullable(row.getModelInputId());
    }
    static InputSnapshot snapshot(AiTeamModelInput s) {
        return new InputSnapshot(s.getId(), s.getSessionId(), s.getTopicId(), s.getWorkItemId(), s.getSourceMessageId(),
                s.getMessageCutoffSeq(), s.getSpeakerParticipantId(), s.getSpeakerAgentIdentityId(), s.getTemplateRef(),
                s.getTemplateVersion(), s.getConfigSchemaVersion(), s.getConfigJson(), s.getInputSchemaVersion(), s.getInputJson(),
                s.getInputDigest(), s.getConfigDigest(), s.getTokenCounter(), s.getInputTokenCount(), s.getMaxInputTokens(),
                s.getMaxOutputTokens(), s.getTimeoutMillis(), s.getCreatedAt(), s.getBudgetMode(), s.getInputCountStatus());
    }
    private static void transaction() {
        require(TransactionSynchronizationManager.isActualTransactionActive(), "RUNTIME_TRANSACTION_REQUIRED");
    }
}
