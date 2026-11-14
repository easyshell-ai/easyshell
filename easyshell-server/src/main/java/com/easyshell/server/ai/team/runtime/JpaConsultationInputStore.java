package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.entity.AiTeamModelInput;
import com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.Objects;
import java.util.Optional;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.require;

/** V8 entity mapping. Immutable phase-specific inserts, no latest-input guessing. */
public final class JpaConsultationInputStore implements ConsultationInputStore {
    private final EntityManager em;
    public JpaConsultationInputStore(EntityManager em) { this.em = Objects.requireNonNull(em); }
    @Override public void insert(PhaseInput input) {
        transaction(); require(!TransactionSynchronizationManager.isCurrentTransactionReadOnly(), "RUNTIME_WRITE_TRANSACTION_REQUIRED");
        require(input.phase() != ModelPhase.SINGLE, "CONSULTATION_PHASE_REQUIRED");
        em.flush();
        var s = input.snapshot(); var row = new AiTeamModelInput();
        row.setBudgetMode(s.budgetMode()); row.setInputCountStatus(s.inputCountStatus());
        row.setId(s.id()); row.setSessionId(s.sessionId()); row.setTopicId(s.topicId()); row.setWorkItemId(s.workItemId());
        row.setSourceMessageId(s.sourceMessageId()); row.setMessageCutoffSeq(s.messageCutoffSeq());
        row.setSpeakerParticipantId(s.speakerParticipantId()); row.setSpeakerAgentIdentityId(s.speakerAgentIdentityId());
        row.setTemplateRef(s.templateRef()); row.setTemplateVersion(s.templateVersion()); row.setConfigSchemaVersion(s.configSchemaVersion());
        row.setConfigJson(s.configJson()); row.setInputSchemaVersion(s.inputSchemaVersion()); row.setInputJson(s.inputJson());
        row.setInputDigest(s.inputDigest()); row.setConfigDigest(s.configDigest()); row.setTokenCounter(s.tokenCounter());
        row.setInputTokenCount(s.inputTokenCount()); row.setMaxInputTokens(s.maxInputTokens()); row.setMaxOutputTokens(s.maxOutputTokens());
        row.setTimeoutMillis(s.timeoutMillis()); row.setCreatedAt(s.createdAt()); row.setModelPhase(input.phase());
        row.setBaseInputId(input.rootInputId()); row.setConsultationCallId(input.consultationCallId());
        row.setSourcePlanningCallId(input.sourcePlanningCallId()); row.setSourceDecisionDigest(input.sourceDecisionDigest());
        if (input.slot1() != null) {
            var b = input.slot1(); row.setSlot1ChildWorkItemId(b.childWorkItemId()); row.setSlot1ConsultationCallId(b.consultationCallId());
            row.setSlot1ExpertCallId(b.expertCallId()); row.setSlot1ReplyMessageId(b.replyMessageId()); row.setSlot1MissingReason(b.missingReason());
        }
        if (input.slot2() != null) {
            var b = input.slot2(); row.setSlot2ChildWorkItemId(b.childWorkItemId()); row.setSlot2ConsultationCallId(b.consultationCallId());
            row.setSlot2ExpertCallId(b.expertCallId()); row.setSlot2ReplyMessageId(b.replyMessageId()); row.setSlot2MissingReason(b.missingReason());
        }
        em.persist(row);
    }
    @Override public Optional<PhaseInput> find(WorkRef work, ModelPhase phase) {
        transaction();
        var rows = em.createQuery("select i from AiTeamModelInput i where i.sessionId = :session and i.topicId = :topic "
                        + "and i.workItemId = :work and i.modelPhase = :phase", AiTeamModelInput.class)
                .setParameter("session", work.sessionId()).setParameter("topic", work.topicId())
                .setParameter("work", work.workItemId()).setParameter("phase", phase).setMaxResults(2).getResultList();
        require(rows.size() <= 1, "INPUT_INTEGRITY_ERROR");
        return rows.stream().findFirst().map(row -> new PhaseInput(row.getModelPhase(), row.getBaseInputId(), row.getConsultationCallId(),
                row.getSourcePlanningCallId(), row.getSourceDecisionDigest(),
                row.getSlot1ChildWorkItemId() == null ? null : new SlotBinding(row.getSlot1ChildWorkItemId(), row.getSlot1ConsultationCallId(),
                        row.getSlot1ExpertCallId(), row.getSlot1ReplyMessageId(), row.getSlot1MissingReason()),
                row.getSlot2ChildWorkItemId() == null ? null : new SlotBinding(row.getSlot2ChildWorkItemId(), row.getSlot2ConsultationCallId(),
                        row.getSlot2ExpertCallId(), row.getSlot2ReplyMessageId(), row.getSlot2MissingReason()), JpaRuntimeInputStore.snapshot(row)));
    }
    private static void transaction() {
        require(TransactionSynchronizationManager.isActualTransactionActive(), "RUNTIME_TRANSACTION_REQUIRED");
    }
    @Override public Optional<WorkRef> findRootWork(String id, String sessionId, String topicId) {
        transaction(); var row = em.find(AiTeamModelInput.class, id);
        return Optional.ofNullable(row).filter(r -> r.getModelPhase() == ModelPhase.PLANNING
                && sessionId.equals(r.getSessionId()) && topicId.equals(r.getTopicId()))
                .map(r -> new WorkRef(r.getSessionId(), r.getTopicId(), r.getWorkItemId()));
    }
}
