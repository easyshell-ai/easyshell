package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamExecutionDependencies.ModelInputs;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.worker.TrustedRequestResolver;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.util.Objects;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;

/** B3 resolver wrapper. SINGLE delegates unchanged; all other phases use exact immutable phase inputs. */
public final class PhaseAwareRuntimeInputs implements ModelInputs, TrustedRequestResolver {
    private final EntityManager em;
    private final TeamRuntimeInputs single;
    private final ConsultationRuntimeInputs phases;
    private final ConsultationInputStore store;
    private final ConsultationRuntimePolicy policy;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate reads;
    private final TransactionTemplate boundReads;
    private final BoundReadFactsPolicy bound;
    public PhaseAwareRuntimeInputs(EntityManager em, TeamRuntimeInputs single, ConsultationRuntimeInputs phases,
            ConsultationInputStore store, ConsultationRuntimePolicy policy, LiteUserAccess users,
            ObjectMapper json, Clock clock, PlatformTransactionManager transactions) {
        this(em, single, phases, store, policy, users, json, clock, transactions, null);
    }
    public PhaseAwareRuntimeInputs(EntityManager em, TeamRuntimeInputs single, ConsultationRuntimeInputs phases,
            ConsultationInputStore store, ConsultationRuntimePolicy policy, LiteUserAccess users,
            ObjectMapper json, Clock clock, PlatformTransactionManager transactions, BoundReadFactsPolicy bound) {
        this.em = Objects.requireNonNull(em); this.single = Objects.requireNonNull(single);
        this.phases = Objects.requireNonNull(phases); this.store = Objects.requireNonNull(store);
        this.policy = Objects.requireNonNull(policy); this.users = Objects.requireNonNull(users);
        this.json = Objects.requireNonNull(json); this.clock = Objects.requireNonNull(clock);
        reads = new TransactionTemplate(Objects.requireNonNull(transactions)); reads.setReadOnly(true);
        this.bound = bound; boundReads = new TransactionTemplate(transactions);
        boundReads.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    @Override public Prepared prepare(Lease lease) {
        return (bound == null ? reads : boundReads).execute(status -> {
            var w = work(lease.run().work()); var phase = phase(w);
            if (phase == ModelPhase.SINGLE) return single.prepare(lease);
            lease(w, lease, true); var root = eligible(w);
            var input = snapshot(w, root, phase); var s = input.snapshot();
            long envelope = w.getBudgetMode() == TeamBudgetMode.ACTUAL_USAGE ? 0 : phase == ModelPhase.PLANNING ? available(w) : phase == ModelPhase.EXPERT
                    ? ConsultationReservations.expert(w)
                    : ConsultationReservations.summary(em.find(AiTeamCall.class, input.sourcePlanningCallId()), json);
            require(s.reservedTokens() <= envelope, "BUDGET_EXHAUSTED");
            // Children spend their already root-reserved envelope; do not subtract root reservations twice.
            require(w == root || w.getParentReservedTokens() != null && s.reservedTokens() <= w.getParentReservedTokens(),
                    "BUDGET_EXHAUSTED");
            return new Prepared(s.configurationRef(), s.id(), s.inputDigest(), s.reservedTokens(), s.maxOutputTokens(), s.budgetMode());
        });
    }
    @Override public String bind(CallRef call, String config, String inputId, String digest, long tokens, long output) {
        transaction(); var w = work(call.run().work()); var phase = phase(w);
        if (phase == ModelPhase.SINGLE) return single.bind(call, config, inputId, digest, tokens, output);
        var root = eligible(w); run(w, call.run());
        require(w.getState() == ExecutionState.RUNNING && call.run().runId().equals(w.getActiveRunId()), "LEASE_LOST");
        var s = snapshot(w, root, phase).snapshot();
        require(s.id().equals(inputId) && s.configurationRef().equals(config) && s.inputDigest().equals(digest)
                && s.reservedTokens() == tokens && s.maxOutputTokens() == output, "INPUT_BINDING_MISMATCH");
        return s.id();
    }
    @Override public TeamModelAdapter.Request resolve(ModelPermit permit) {
        require(permit.scope() instanceof NoResourceScope || bound != null, "BOUND_RUNTIME_NOT_WIRED");
        return (permit.scope() instanceof BoundReadScope ? boundReads : reads).execute(status -> {
            var w = work(permit.call().run().work()); var phase = phase(w);
            require(phase == permit.phase(), "MODEL_PHASE_MISMATCH");
            if (phase == ModelPhase.SINGLE) return single.resolve(permit);
            lease(w, permit.lease(), false); var root = eligible(w);
            var input = snapshot(w, root, phase); var s = input.snapshot();
            require(permit.budgetMode() == s.budgetMode() && permit.reservation().budgetMode() == s.budgetMode(), "INPUT_BINDING_MISMATCH");
            require(Objects.equals(root.getCancellationGeneration(), permit.rootCancellationGeneration())
                    && Objects.equals(input.sourcePlanningCallId(), permit.sourcePlanningCallId())
                    && Objects.equals(input.sourceDecisionDigest(), permit.sourceDecisionDigest()), "PHASE_SOURCE_MISMATCH");
            bind(permit.call(), permit.modelConfigurationRef(), permit.inputRef(), permit.inputDigest(),
                    permit.reservation().tokens(), permit.maxOutputTokens());
            var call = em.find(AiTeamCall.class, permit.call().callId());
            require(call != null && call.getModelPhase() == phase && call.getCallKind() == CallKind.MODEL
                    && call.getStatus() == CallStatus.RUNNING && call.getSettlementState() == SettlementState.RESERVED
                    && Objects.equals(call.getRevision(), permit.callRevision())
                    && Objects.equals(call.getAdmissionFence(), permit.lease().fence())
                    && w.getSessionId().equals(call.getSessionId()) && w.getTopicId().equals(call.getTopicId())
                    && w.getId().equals(call.getWorkItemId()) && permit.call().run().runId().equals(call.getRunId())
                    && s.id().equals(call.getModelInputId()) && s.inputDigest().equals(call.getRequestDigest())
                    && s.speakerParticipantId().equals(call.getSpeakerParticipantId())
                    && s.speakerAgentIdentityId().equals(call.getSpeakerAgentIdentityId())
                    && Objects.equals(call.getReservedTokens(), s.reservedTokens())
                    && Objects.equals(call.getReservationId(), permit.reservation().reservationId()), "INPUT_BINDING_MISMATCH");
            require(permit.speaker().equals(new Speaker(s.speakerParticipantId(), s.speakerAgentIdentityId()))
                    && w.getScopeSnapshotId().equals(permit.scope().snapshotId())
                    && w.getScopeDigest().equals(permit.scope().digest())
                    && Objects.equals(call.getScopeSnapshotId(), w.getScopeSnapshotId())
                    && w.getSessionId().equals(permit.scope().sessionId())
                    && Objects.equals(w.getScopeSchemaVersion(), permit.scope().schemaVersion())
                    && w.getScopeCapturedAt().toInstant(ZoneOffset.UTC).equals(permit.scope().capturedAt())
                    && (permit.scope() instanceof BoundReadScope ? bound.verifyDocument(w).equals(permit.scope())
                        : decode(w.getScopeSnapshotJson(), com.fasterxml.jackson.databind.JsonNode.class).path("initiator")
                            .equals(json.valueToTree(permit.scope().initiator())))
                    && w.getDeadlineAt().toInstant(ZoneOffset.UTC).equals(permit.deadlineAt()), "PERMIT_MISMATCH");
            var document = phases.document(input);
            var remaining = Duration.between(clock.instant(), permit.deadlineAt());
            require(!remaining.isNegative() && !remaining.isZero(), "DEADLINE_EXCEEDED");
            Duration cap = Duration.ofMillis(s.timeoutMillis());
            return new FixedModelRequest(s.configurationRef(), decode(s.configJson(), FixedModelConfiguration.class),
                    document.systemPrompt(), document.turns(), Math.toIntExact(s.maxOutputTokens()),
                    remaining.compareTo(cap) < 0 ? remaining : cap).toAdapterRequest();
        });
    }
    private ConsultationInputStore.PhaseInput snapshot(AiTeamWorkItem w, AiTeamWorkItem root, ModelPhase phase) {
        var input = phases.verified(ref(w), phase); var s = input.snapshot();
        require(s.budgetMode() == w.getBudgetMode() && w.getBudgetMode() == root.getBudgetMode(), "INPUT_BINDING_MISMATCH");
        if (w.getBindingResourceAgentId() != null) {
            require(bound != null, "BOUND_READ_DISABLED"); var proof = bound.verifyDocument(w); var facts = phases.boundEnvelope(input);
            require(proof.capture().equals(facts.captureRef()) && proof.capture().factsDigest().equals(facts.factsDigest()) && proof.capture().captureId().equals(facts.facts().captureId())
                    && proof.digest().equals(facts.facts().capabilityDigest()), "BOUND_FACTS_MISMATCH");
        } else require(Integer.valueOf(2).equals(s.inputSchemaVersion()), "INPUT_CONTEXT_VERSION_UNSUPPORTED");
        require(Objects.equals(s.speakerParticipantId(), w.getExecutionOwnerId())
                && Objects.equals(s.speakerParticipantId(), w.getRecipientParticipantId()), "COORDINATOR_INELIGIBLE");
        var p = em.find(AiTeamParticipant.class, s.speakerParticipantId());
        var identity = em.find(AiTeamIdentity.class, s.speakerAgentIdentityId());
        require(p != null && identity != null && p.getKind() == ParticipantKind.AGENT && p.getState() == ParticipantState.ACTIVE
                && p.getAgentIdentityKind() == IdentityKind.PROFESSIONAL && p.getResourceAgentId() == null
                && w.getSessionId().equals(p.getSessionId()) && identity.getId().equals(p.getAgentIdentityId())
                && identity.getKind() == IdentityKind.PROFESSIONAL && identity.getState() == IdentityState.ACTIVE
                && identity.getResourceAgentId() == null && s.templateRef().equals(p.getTemplateRef())
                && s.templateRef().equals(identity.getTemplateRef()) && s.templateRef().equals(identity.getRegistrationKey()), "EXPERT_IDENTITY_MISMATCH");
        var source = em.find(AiChatMessage.class, s.sourceMessageId());
        require(source != null && root.getSessionId().equals(source.getSessionId()) && root.getTopicId().equals(source.getTopicId())
                && source.getKind() == MessageKind.TEXT && source.getSenderKind() == ActorKind.USER
                && source.getProvenanceType() == ProvenanceType.USER_SUBMISSION
                && Objects.equals(source.getSenderUserId(), root.getInitiatorUserId())
                && Objects.equals(source.getInitiatorUserId(), root.getInitiatorUserId())
                && source.getMessageSeq() != null && (phase == ModelPhase.SUMMARY
                    ? source.getMessageSeq() <= s.messageCutoffSeq() : Objects.equals(source.getMessageSeq(), s.messageCutoffSeq())), "INVALID_SOURCE_MESSAGE");
        require(source.getReceptionOperationId() != null && java.util.UUID.nameUUIDFromBytes(("team-root:" + root.getSessionId() + ":"
                + source.getReceptionOperationId()).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().equals(root.getId()),
                "INVALID_SOURCE_MESSAGE");
        var reception = em.find(AiTeamReceptionOperation.class, source.getReceptionOperationId());
        require(reception != null && root.getSessionId().equals(reception.getSessionId())
                && Objects.equals(root.getInitiatorUserId(), reception.getRequesterUserId())
                && reception.getOperationType() == OperationType.SEND_MESSAGE
                && (reception.getStatus() == ReceptionStatus.APPLIED || reception.getStatus() == ReceptionStatus.ACCEPTED),
                "INVALID_SOURCE_MESSAGE");
        if (phase != ModelPhase.PLANNING) {
            var i0 = phases.verified(ref(root), ModelPhase.PLANNING);
            require(i0.snapshot().id().equals(input.rootInputId())
                    && i0.snapshot().sourceMessageId().equals(s.sourceMessageId())
                    && (phase == ModelPhase.SUMMARY ? i0.snapshot().messageCutoffSeq() <= s.messageCutoffSeq()
                        : i0.snapshot().messageCutoffSeq().equals(s.messageCutoffSeq())), "PLANNING_INPUT_MISMATCH");
            if (w.getBindingResourceAgentId() != null) {
                var original = phases.boundEnvelope(i0); var inherited = phases.boundEnvelope(input);
                require(original.captureRef().equals(inherited.captureRef()) && original.facts().equals(inherited.facts())
                        && original.filteredFactsJson().equals(inherited.filteredFactsJson())
                        && original.factsDigest().equals(inherited.factsDigest()), "BOUND_FACTS_MISMATCH");
            }
            var planning = em.find(AiTeamCall.class, input.sourcePlanningCallId());
            require(planning != null && planning.getCallKind() == CallKind.MODEL && planning.getModelPhase() == ModelPhase.PLANNING
                    && planning.getStatus() == CallStatus.SUCCEEDED && root.getId().equals(planning.getWorkItemId())
                    && root.getSessionId().equals(planning.getSessionId()) && root.getTopicId().equals(planning.getTopicId())
                    && i0.snapshot().id().equals(planning.getModelInputId())
                    && input.sourceDecisionDigest().equals(planning.getDecisionDigest()), "PHASE_SOURCE_MISMATCH");
            var parsed = new com.easyshell.server.ai.team.execution.TeamCoordinatorDecisionParser().parse(planning.getDecisionJson());
            require(parsed.decision() instanceof com.easyshell.server.ai.team.execution.TeamConsultationContract.Consult
                    && parsed.decisionDigest().equals(input.sourceDecisionDigest()), "PHASE_SOURCE_MISMATCH");
            if (phase == ModelPhase.EXPERT) require(Objects.equals(w.getSourcePlanningCallId(), input.sourcePlanningCallId())
                    && Objects.equals(w.getSourceDecisionDigest(), input.sourceDecisionDigest())
                    && input.consultationCallId() != null, "PHASE_SOURCE_MISMATCH");
            if (phase == ModelPhase.EXPERT) {
                var q = em.find(AiTeamCall.class, input.consultationCallId());
                require(q != null && q.getCallKind() == CallKind.CONSULTATION && w.getId().equals(q.getWorkItemId())
                        && root.getId().equals(q.getRequesterWorkItemId()) && w.getSessionId().equals(q.getSessionId())
                        && w.getTopicId().equals(q.getTopicId()) && s.speakerParticipantId().equals(q.getRecipientParticipantId())
                        && Objects.equals(q.getRootCancellationGeneration(), w.getRootCancellationGeneration())
                        && Objects.equals(q.getRootCancellationGeneration(), root.getCancellationGeneration())
                        && q.getRootAdmissionFence() != null && q.getRootAdmissionFence() > 0,
                        "CONSULTATION_CALL_MISMATCH");
                var expected = Integer.valueOf(1).equals(w.getChildSlot()) ? ProfessionalRegistration.operations()
                        : ProfessionalRegistration.security();
                require(expected.identityId().equals(s.speakerAgentIdentityId()), "EXPERT_IDENTITY_MISMATCH");
            } else {
                require(input.slot1() != null && input.slot2() != null
                        && !input.slot1().childWorkItemId().equals(input.slot2().childWorkItemId()), "EXPERT_SLOTS_INVALID");
                var document = phases.document(input);
                require(document.turns().size() == 1 && document.turns().get(0).role() == TeamModelAdapter.Role.USER,
                        "SUMMARY_CONTEXT_MISMATCH");
                var context = decode(document.turns().get(0).text(), ConsultationRuntimeInputs.SummaryContext.class);
                require(context.schemaVersion() == 1 && i0.snapshot().id().equals(context.rootInputId())
                        && phases.initialContext(i0).equals(context.i0()),
                        "SUMMARY_CONTEXT_MISMATCH");
                long evidenceCutoff = i0.snapshot().messageCutoffSeq();
                int position = 0;
                for (var slot : java.util.List.of(input.slot1(), input.slot2())) {
                    var frozen = position++ == 0 ? context.operations() : context.security();
                    require(frozen != null && frozen.expert() == (position == 1
                                ? ConsultationCaptureAuthority.Expert.OPERATIONS : ConsultationCaptureAuthority.Expert.SECURITY)
                            && frozen.child().sessionId().equals(root.getSessionId()) && frozen.child().topicId().equals(root.getTopicId())
                            && slot.childWorkItemId().equals(frozen.child().workItemId())
                            && slot.consultationCallId().equals(frozen.consultationCallId())
                            && slot.missingReason() == frozen.missingReason()
                            && Objects.equals(slot.replyMessageId(), frozen.reply() == null ? null : Long.valueOf(frozen.reply().messageId()))
                            && Objects.equals(slot.expertCallId(), frozen.reply() == null ? null : frozen.reply().callId()),
                            "SUMMARY_CONTEXT_MISMATCH");
                    if (slot.replyMessageId() == null) continue;
                    var reply = em.find(AiChatMessage.class, slot.replyMessageId());
                    require(reply != null && reply.getKind() == MessageKind.CONSULTATION_REPLY
                            && reply.getProvenanceType() == ProvenanceType.AGENT_RUN && reply.getSenderKind() == ActorKind.AGENT
                            && root.getSessionId().equals(reply.getSessionId()) && root.getTopicId().equals(reply.getTopicId())
                            && slot.childWorkItemId().equals(reply.getWorkItemId()) && slot.expertCallId().equals(reply.getCallId())
                            && reply.getMessageSeq() != null && reply.getMessageSeq() > i0.snapshot().messageCutoffSeq()
                            && reply.getMessageSeq() <= s.messageCutoffSeq()
                            && Objects.equals(reply.getRunId(), frozen.reply().runId())
                            && Objects.equals(reply.getSenderParticipantId(), frozen.participantId())
                            && Objects.equals(reply.getSenderAgentIdentityId(), frozen.identityId()), "EXPERT_REPLY_INVALID");
                    evidenceCutoff = Math.max(evidenceCutoff, reply.getMessageSeq());
                }
                var session = em.find(AiChatSession.class, root.getSessionId());
                require(s.messageCutoffSeq() == evidenceCutoff && session != null && session.getLastMessageSeq() >= evidenceCutoff,
                        "SUMMARY_CUTOFF_INVALID");
            }
        }
        return input;
    }
    private AiTeamWorkItem eligible(AiTeamWorkItem w) {
        policy.requireEnabled(); users.requireActive(w.getInitiatorUserId());
        var root = w.getParentWorkItemId() == null ? w : em.find(AiTeamWorkItem.class, w.getRootWorkItemId());
        require(root != null && root.getParentWorkItemId() == null && root.getId().equals(root.getRootWorkItemId())
                && root.getExecutionPlan() == ExecutionPlan.ONE_ROUND_TWO_EXPERTS
                && Objects.equals(root.getBindingResourceAgentId(), w.getBindingResourceAgentId())
                && root.getSessionId().equals(w.getSessionId()) && root.getTopicId().equals(w.getTopicId())
                && Objects.equals(root.getInitiatorUserId(), w.getInitiatorUserId())
                && root.getState() != ExecutionState.FINISHED && root.getState() != ExecutionState.CANCELLING
                && root.getOutcome() == null,
                "CONSULTATION_ROOT_REQUIRED");
        if (w != root) require(root.getId().equals(w.getParentWorkItemId()) && Integer.valueOf(1).equals(w.getDepth())
                && Objects.equals(root.getCancellationGeneration(), w.getRootCancellationGeneration())
                && root.getState() == ExecutionState.WAITING_CHILDREN && root.getCollaborationStage() == CollaborationStage.CONSULTING
                && Objects.equals(w.getParentScopeSnapshotId(), root.getScopeSnapshotId())
                && (Integer.valueOf(1).equals(w.getChildSlot()) || Integer.valueOf(2).equals(w.getChildSlot())), "ROOT_CANCELLED");
        var session = em.find(AiChatSession.class, w.getSessionId()); var topic = em.find(AiTeamTopic.class, w.getTopicId());
        require(session != null && session.getRuntimeMode() == RuntimeMode.CONSULTATION_V1
                && Objects.equals(session.getResourceAgentId(), w.getBindingResourceAgentId())
                && session.getTeamEnabledAt() != null && session.getArchivedAt() == null && topic != null
                && topic.getState() == TopicState.OPEN && session.getId().equals(topic.getSessionId()), "CONSULTATION_SESSION_REQUIRED");
        require(root.getDeadlineAt().toInstant(ZoneOffset.UTC).isAfter(clock.instant()), "DEADLINE_EXCEEDED");
        if (w.getBindingResourceAgentId() != null) {
            require(bound != null, "BOUND_READ_DISABLED");
            var rootScope = bound.verifyDocument(root); var own = bound.verifyDocument(w);
            require(rootScope.capture().equals(own.capture()) && rootScope.hosts().equals(own.hosts())
                    && rootScope.digest().equals(own.digest()) && rootScope.initiator().equals(own.initiator())
                    && rootScope.bindingResourceAgentId().equals(own.bindingResourceAgentId())
                    && rootScope.resourceType() == own.resourceType() && rootScope.resourceId().equals(own.resourceId())
                    && rootScope.resourceGeneration() == own.resourceGeneration()
                    && Objects.equals(rootScope.membershipRevision(), own.membershipRevision())
                    && rootScope.capturedAt().equals(own.capturedAt()), "BOUND_SCOPE_NOT_FULLY_INHERITED");
            return root;
        }
        require(Integer.valueOf(1).equals(w.getScopeSchemaVersion()) && w.getScopeSnapshotId() != null && w.getScopeDigest() != null,
                "INVALID_MODEL_SCOPE");
        var scope = decode(w.getScopeSnapshotJson(), com.fasterxml.jackson.databind.JsonNode.class);
        require(scope != null && scope.path("schemaVersion").asInt(-1) == 1
                && "MODEL_ONLY_NO_RESOURCES".equals(scope.path("capability").asText())
                && w.getSessionId().equals(scope.path("sessionId").asText())
                && scope.path("hosts").isArray() && scope.path("hosts").isEmpty()
                && scope.path("toolsAllowed").isBoolean() && !scope.path("toolsAllowed").asBoolean()
                && scope.path("resourceDiscoveryAllowed").isBoolean() && !scope.path("resourceDiscoveryAllowed").asBoolean()
                && Long.toString(w.getInitiatorUserId()).equals(scope.path("initiator").path("userId").asText()), "INVALID_MODEL_SCOPE");
        return root;
    }
    private AiTeamWorkItem work(WorkRef ref) {
        transaction();
        if (bound != null && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            // Same accepted order as state admission: session -> topic -> resource -> work.
            var session = em.find(AiChatSession.class, ref.sessionId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            if (session != null && session.getResourceAgentId() != null) {
                em.find(AiTeamTopic.class, ref.topicId(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
                var projection = em.find(AiTeamWorkItem.class, ref.workItemId());
                require(projection != null, "RELATION_MISMATCH"); bound.verifyDocument(projection);
            }
        }
        var w = em.find(AiTeamWorkItem.class, ref.workItemId());
        require(w != null && ref.sessionId().equals(w.getSessionId()) && ref.topicId().equals(w.getTopicId())
                && Long.valueOf(0).equals(w.getMaxToolCalls())
                && w.getDeadlineAt() != null && w.getDeadlineAt().toInstant(ZoneOffset.UTC).isAfter(clock.instant()), "RELATION_MISMATCH"); return w;
    }
    /** Deterministic persisted stage, not whichever snapshot happens to be newest. */
    static ModelPhase phase(AiTeamWorkItem w) {
        if (w.getParentWorkItemId() != null) {
            require(Integer.valueOf(1).equals(w.getDepth()), "EXPERT_CHILD_REQUIRED"); return ModelPhase.EXPERT;
        }
        if (w.getExecutionPlan() == ExecutionPlan.SINGLE_MODEL) return ModelPhase.SINGLE;
        require(w.getExecutionPlan() == ExecutionPlan.ONE_ROUND_TWO_EXPERTS, "MODEL_PHASE_MISMATCH");
        if (w.getCollaborationStage() == CollaborationStage.PLANNING) return ModelPhase.PLANNING;
        if (w.getCollaborationStage() == CollaborationStage.SUMMARIZING) return ModelPhase.SUMMARY;
        throw failure("MODEL_PHASE_NOT_RUNNABLE");
    }
    private void lease(AiTeamWorkItem w, Lease lease, boolean revision) {
        run(w, lease.run());
        require(w.getState() == ExecutionState.RUNNING && Objects.equals(w.getFenceToken(), lease.fence())
                && Objects.equals(w.getLeaseOwnerId(), lease.ownerId()) && (!revision || Objects.equals(w.getRevision(), lease.workRevision()))
                && w.getLeaseExpiresAt() != null && w.getLeaseExpiresAt().toInstant(ZoneOffset.UTC).isAfter(clock.instant()), "LEASE_LOST");
    }
    private void run(AiTeamWorkItem w, RunRef ref) {
        var r = em.find(AiTeamRun.class, ref.runId());
        require(r != null && r.getState() == ExecutionState.RUNNING && ref(w).equals(ref.work())
                && w.getId().equals(r.getWorkItemId()) && w.getSessionId().equals(r.getSessionId()) && w.getTopicId().equals(r.getTopicId())
                && ref.runId().equals(w.getActiveRunId()), "RELATION_MISMATCH");
    }
    private static WorkRef ref(AiTeamWorkItem w) { return new WorkRef(w.getSessionId(), w.getTopicId(), w.getId()); }
    private static long available(AiTeamWorkItem w) {
        return Math.subtractExact(Math.subtractExact(w.getMaxTokens(), w.getConsumedTokens()), w.getReservedTokens());
    }
    private static void transaction() { require(TransactionSynchronizationManager.isActualTransactionActive(), "RUNTIME_TRANSACTION_REQUIRED"); }
    private <T> T decode(String value, Class<T> type) {
        try { return json.readValue(value, type); } catch (Exception invalid) { throw failure("INVALID_SNAPSHOT_ENCODING"); }
    }
}
