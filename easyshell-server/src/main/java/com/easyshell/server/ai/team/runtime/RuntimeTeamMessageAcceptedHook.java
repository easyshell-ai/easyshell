package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.team.entity.AiTeamTopic;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode;
import com.easyshell.server.ai.team.execution.TeamExecutionService;
import com.easyshell.server.ai.team.execution.TeamExecutionCommands.AdmitWork;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.ai.team.service.TeamMessageAcceptedHook;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;

/** Atomic USER append -> Work admission -> immutable freeze. No enqueue/model/provider work. */
public final class RuntimeTeamMessageAcceptedHook implements TeamMessageAcceptedHook {
    /** Main supplies atomic bounded DB backlog admission under its common lock order. */
    @FunctionalInterface public interface BacklogAdmission {
        void requireCapacity(String sessionId, long actualUserId);
    }
    private final EntityManager em;
    private final TeamRuntimePolicy policy;
    private final TeamExecutionService execution;
    private final TeamRuntimeInputs inputs;
    private final BacklogAdmission backlog;
    private final Clock clock;
    private final TransactionTemplate mandatory;
    private final ConsultationRuntimePolicy consultation;
    private final ConsultationRuntimeInputs consultationInputs;
    public RuntimeTeamMessageAcceptedHook(EntityManager em, TeamRuntimePolicy policy, TeamExecutionService execution,
            TeamRuntimeInputs inputs, BacklogAdmission backlog, Clock clock, PlatformTransactionManager transactions) {
        this(em, policy, execution, inputs, backlog, clock, transactions, new ConsultationRuntimePolicy(policy), null);
    }
    public RuntimeTeamMessageAcceptedHook(EntityManager em, TeamRuntimePolicy policy, TeamExecutionService execution,
            TeamRuntimeInputs inputs, BacklogAdmission backlog, Clock clock, PlatformTransactionManager transactions,
            ConsultationRuntimePolicy consultation, ConsultationRuntimeInputs consultationInputs) {
        this.em = Objects.requireNonNull(em); this.policy = Objects.requireNonNull(policy);
        this.execution = Objects.requireNonNull(execution); this.inputs = Objects.requireNonNull(inputs);
        this.backlog = Objects.requireNonNull(backlog); this.clock = Objects.requireNonNull(clock);
        this.consultation = Objects.requireNonNull(consultation); this.consultationInputs = consultationInputs;
        mandatory = new TransactionTemplate(Objects.requireNonNull(transactions));
        mandatory.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
    }
    @Override public AcceptedWork admitAndFreeze(AcceptedMessage source) {
        return mandatory.execute(status -> admitAndFreezeInTransaction(source));
    }
    private AcceptedWork admitAndFreezeInTransaction(AcceptedMessage source) {
        require(TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly(), "RUNTIME_WRITE_TRANSACTION_REQUIRED");
        policy.requireEnabled();
        long messageId = positive(source.sourceMessageId()), cutoff = positive(source.messageCutoffSeq());
        var message = em.find(AiChatMessage.class, messageId);
        require(message != null && source.sessionId().equals(message.getSessionId())
                && source.topicId().equals(message.getTopicId()) && Objects.equals(message.getMessageSeq(), cutoff)
                && Objects.equals(message.getSenderUserId(), source.actualUserId())
                && source.receptionOperationId().equals(message.getReceptionOperationId()), "INVALID_SOURCE_MESSAGE");
        var session = em.find(AiChatSession.class, source.sessionId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        require(session != null && session.getRuntimeMode() != null, "SESSION_NOT_FOUND");
        var topic = em.find(AiTeamTopic.class, source.topicId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        require(topic != null && source.sessionId().equals(topic.getSessionId()), "TOPIC_NOT_FOUND");
        boolean consulting = session.getRuntimeMode() == RuntimeMode.CONSULTATION_V1;
        if (consulting) {
            consultation.requireEnabled(); require(consultationInputs != null, "CONSULTATION_INPUTS_UNAVAILABLE");
        }
        policy.requireAdmissionContext(session, source.actualUserId(), source.trustedSourceIp(), source.context());
        backlog.requireCapacity(source.sessionId(), source.actualUserId());
        var requested = new BudgetLimits(consulting ? 4 : 1, policy.options().maxRootTokens(),
                clock.instant().plus(policy.options().rootTimeout()));
        var limits = consulting ? new ConsultationAwareAdmission(policy, consultation, clock).clamp(requested) : policy.clamp(requested);
        var command = new AdmitWork(source.sessionId(), source.topicId(), source.sourceMessageId(),
                source.receptionOperationId(), topic.getRevision(), new Initiator(Long.toString(source.actualUserId()), source.trustedSourceIp()), limits, policy.options().budgetMode());
        if (source.context() instanceof com.easyshell.server.ai.team.service.TeamAdmissionContext.Bound) {
            require(consulting && consultationInputs != null, "BOUND_READ_DISABLED");
            var admitted = execution.admitWork(command, source.context());
            require(admitted.initialState() instanceof com.easyshell.server.ai.team.execution.contract.InitialState.Bound, "BOUND_CAPTURE_REQUIRED");
            var captured = ((com.easyshell.server.ai.team.execution.contract.InitialState.Bound) admitted.initialState()).capture();
            consultationInputs.capturePlanning(admitted.work().ref(), messageId, captured);
            return new AcceptedWork(List.of(admitted.work().ref().workItemId()));
        }
        require(session.getResourceAgentId() == null, "BOUND_CAPTURE_REQUIRED");
        var work = execution.admitWork(command);
        if (consulting) consultationInputs.capturePlanning(work.ref(), messageId);
        else inputs.capture(work.ref(), messageId);
        return new AcceptedWork(List.of(work.ref().workItemId()));
    }
    private static long positive(String value) {
        try { long number = Long.parseLong(value); require(number > 0, "INVALID_SOURCE_MESSAGE"); return number; }
        catch (NumberFormatException invalid) { throw failure("INVALID_SOURCE_MESSAGE"); }
    }
}
