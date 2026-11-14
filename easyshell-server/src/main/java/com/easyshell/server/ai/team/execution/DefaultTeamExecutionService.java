package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.model.TeamBudgetMode;
import com.easyshell.server.ai.team.model.InputCountStatus;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.service.TeamFailure;
import com.easyshell.server.ai.team.service.TeamTranscriptAppender;
import com.easyshell.server.ai.team.service.TeamAdmissionContext;
import com.easyshell.server.ai.team.execution.contract.*;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;

import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionDependencies.*;

/**
 * Root MODEL lifecycle, deliberately NOT a Spring bean until admission/input/event bridges land.
 * Pessimistic session-first locks serialize CAS checks even across servers; no provider work here.
 */
public final class DefaultTeamExecutionService implements TeamExecutionService {
    private final EntityManager em;
    private final AiChatSessionRepository sessions;
    private final AiTeamWorkItemRepository works;
    private final AiTeamRunRepository runs;
    private final AiTeamCallRepository calls;
    private final LiteUserAccess users;
    private final Admission admission;
    private final ModelInputs inputs;
    private final LifecycleEvents events;
    private final TeamTranscriptAppender transcript;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate joining;
    private boolean boundEnabled;
    private InitialStateCapture initialCapture;
    private ModelScopeCodec scopeCodec;
    private ResourceScopeVerifier resourceVerifier;

    /** Explicit required-bound dependencies; legacy construction leaves bound admission closed. */
    public DefaultTeamExecutionService(EntityManager em, AiChatSessionRepository sessions,
            AiTeamWorkItemRepository works, AiTeamRunRepository runs, AiTeamCallRepository calls,
            LiteUserAccess users, Admission admission, ModelInputs inputs, LifecycleEvents events,
            TeamTranscriptAppender transcript, ObjectMapper json, Clock clock, PlatformTransactionManager manager,
            InitialStateCapture initialCapture, ModelScopeCodec scopeCodec, ResourceScopeVerifier resourceVerifier) {
        this(em,sessions,works,runs,calls,users,admission,inputs,events,transcript,json,clock,manager);
        this.initialCapture=Objects.requireNonNull(initialCapture); this.scopeCodec=Objects.requireNonNull(scopeCodec);
        this.resourceVerifier=Objects.requireNonNull(resourceVerifier);
        this.boundEnabled=true;
    }

    public DefaultTeamExecutionService(EntityManager em, AiChatSessionRepository sessions,
            AiTeamWorkItemRepository works, AiTeamRunRepository runs, AiTeamCallRepository calls,
            LiteUserAccess users, Admission admission, ModelInputs inputs, LifecycleEvents events,
            TeamTranscriptAppender transcript, ObjectMapper json, Clock clock, PlatformTransactionManager manager) {
        this.em = em; this.sessions = sessions; this.works = works; this.runs = runs; this.calls = calls;
        this.users = users; this.admission = Objects.requireNonNull(admission);
        this.inputs = Objects.requireNonNull(inputs); this.events = Objects.requireNonNull(events);
        this.transcript = transcript; this.json = json; this.clock = clock;
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        joining = new TransactionTemplate(manager);
        joining.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
    }

    @Override public WorkView admitWork(AdmitWork c) {
        return joining.execute(status -> {
            // Preserve the caller's USER append/reception mutations before current-read refresh.
            em.flush();
            var pair = lockTopic(c.sessionId(), c.topicId());
            check(pair.session.getRuntimeMode() != null, "RUNTIME_MODE_REQUIRED");
            boolean consulting = pair.session.getRuntimeMode() == RuntimeMode.CONSULTATION_V1;
            eligible(pair, Long.parseLong(c.initiator().userId()));
            check(pair.topic.getRevision() == c.expectedTopicRevision(), "REVISION_CONFLICT");
            // Deterministic key supplies source dedup without inventing an unmapped source column.
            String id = UUID.nameUUIDFromBytes(("team-root:" + c.sessionId() + ":" + c.receptionOperationId())
                    .getBytes(StandardCharsets.UTF_8)).toString();
            var existing = works.findBySessionIdAndIdForUpdate(c.sessionId(), id);
            if (existing.isPresent()) {
                var prior = existing.get();
                check(c.topicId().equals(prior.getTopicId()) && prior.getBudgetMode() == c.budgetMode()
                        && Objects.equals(prior.getInitiatorUserId(), Long.parseLong(c.initiator().userId())), "RELATION_MISMATCH");
                return view(prior);
            }
            AiChatMessage message = em.find(AiChatMessage.class, Long.parseLong(c.sourceMessageId()));
            var reception = em.find(AiTeamReceptionOperation.class, c.receptionOperationId(), LockModeType.PESSIMISTIC_WRITE);
            long user = Long.parseLong(c.initiator().userId());
            check(message != null && reception != null && c.sessionId().equals(message.getSessionId())
                    && c.topicId().equals(message.getTopicId()) && message.getProvenanceType() == ProvenanceType.USER_SUBMISSION
                    && c.receptionOperationId().equals(message.getReceptionOperationId())
                    && Objects.equals(message.getSenderUserId(), user)
                    && c.sessionId().equals(reception.getSessionId())
                    && Objects.equals(reception.getRequesterUserId(), user)
                    && reception.getOperationType() == OperationType.SEND_MESSAGE
                    && reception.getStatus() == ReceptionStatus.ACCEPTED, "RELATION_MISMATCH");
            check(reception.getApplyDeadlineAt().isAfter(now()), "DEADLINE_EXCEEDED");
            // Execution shape comes only from the locked immutable session mode. The central
            // admission authority still clamps tokens/deadline/calls; never raise caller limits.
            check(!consulting || c.requestedLimits().maxModelCalls() >= 4, "BUDGET_EXHAUSTED");
            BudgetLimits requested = consulting
                    ? new BudgetLimits(4, c.requestedLimits().maxTokens(), c.requestedLimits().deadlineAt())
                    : c.requestedLimits();
            BudgetLimits limits = admission.clamp(requested);
            check(!limits.deadlineAt().isAfter(c.requestedLimits().deadlineAt())
                    && limits.maxModelCalls() <= c.requestedLimits().maxModelCalls()
                    && limits.maxTokens() <= c.requestedLimits().maxTokens()
                    && limits.deadlineAt().isAfter(clock.instant()), "BUDGET_EXHAUSTED");
            check(!consulting || limits.maxModelCalls() == 4, "BUDGET_EXHAUSTED");
            var w = new AiTeamWorkItem();
            w.setBudgetMode(c.budgetMode());
            w.setId(id); w.setSessionId(c.sessionId()); w.setTopicId(c.topicId()); w.setRootWorkItemId(id);
            if (consulting) {
                w.setExecutionPlan(ExecutionPlan.ONE_ROUND_TWO_EXPERTS);
                w.setCollaborationStage(CollaborationStage.PLANNING);
                w.setMaxDepth(1); w.setMaxRounds(1); w.setMaxChildren(2L);
            }
            w.setRecipientParticipantId(pair.topic.getCoordinatorParticipantId());
            w.setCoordinatorParticipantId(pair.topic.getCoordinatorParticipantId());
            w.setExecutionOwnerId(pair.topic.getCoordinatorParticipantId()); w.setInitiatorUserId(user);
            w.setState(ExecutionState.QUEUED); w.setScopeSnapshotId(uuid()); w.setScopeSchemaVersion(1);
            w.setScopeCapturedAt(now());
            // Digest is of the explicit scope document, excluding its own digest field.
            String scope = encode(Map.of("schemaVersion", 1, "capability", "MODEL_ONLY_NO_RESOURCES",
                    "sessionId", c.sessionId(), "initiator", c.initiator(), "hosts", List.of(),
                    "toolsAllowed", false, "resourceDiscoveryAllowed", false));
            w.setScopeSnapshotJson(scope); w.setScopeDigest(digest(scope));
            w.setBudgetJson(c.budgetMode()==TeamBudgetMode.ACTUAL_USAGE
                    ? actualBudget(limits, consulting) : consulting ? encode(Map.of("maxModelCalls", 4, "maxCalls", 6,
                    "maxTokens", limits.maxTokens(), "deadlineAt", limits.deadlineAt(),
                    "maxDepth", 1, "maxRounds", 1, "maxChildren", 2)) : encode(limits));
            w.setMaxModelCalls(limits.maxModelCalls());
            w.setMaxCalls(consulting ? 6L : limits.maxModelCalls()); w.setMaxTokens(limits.maxTokens());
            w.setDeadlineAt(local(limits.deadlineAt())); w.setCreatedAt(now()); w.setUpdatedAt(now());
            w=works.saveAndFlush(w); events.append(w, null, null);
            return view(w);
        });
    }

    @Override public AdmittedRoot admitWork(AdmitWork c, TeamAdmissionContext context) {
        Objects.requireNonNull(context);
        return joining.execute(status -> {
            check(initialCapture!=null && scopeCodec!=null, "BOUND_CAPTURE_UNAVAILABLE");
            if(context instanceof TeamAdmissionContext.Global) {
                WorkView work=admitWork(c);
                var row=works.findBySessionIdAndId(c.sessionId(),work.ref().workItemId()).orElseThrow(()->fail("WORK_ITEM_NOT_FOUND"));
                var document=VerifiedScopeDocument.verify(row.getScopeSnapshotJson(),new ModelScopeCodec.Expected(
                        row.getScopeSnapshotId(),row.getScopeSchemaVersion(),row.getScopeDigest(),instant(row.getScopeCapturedAt()),
                        c.sessionId(),c.initiator(),null),scopeCodec);
                check(document.scope() instanceof NoResourceScope,"RELATION_MISMATCH");
                return new AdmittedRoot(work,new InitialState.Global((NoResourceScope)document.scope(),document));
            }
            check(resourceVerifier!=null,"BOUND_VERIFIER_UNAVAILABLE");
            em.flush(); var pair=lockTopic(c.sessionId(),c.topicId());
            var pre=((TeamAdmissionContext.Bound)context).preacquiredScope();
            long user=Long.parseLong(c.initiator().userId());
            admission.requireEnabled(); users.requireActive(user);
            check(pair.session.getRuntimeMode()==RuntimeMode.CONSULTATION_V1 && pair.session.getTeamEnabledAt()!=null
                    && pair.session.getTeamSchemaVersion()!=null && pair.session.getArchivedAt()==null
                    && pair.topic.getState()==TopicState.OPEN && pair.topic.getRevision()==c.expectedTopicRevision()
                    && Objects.equals(pair.session.getResourceAgentId(),pre.resourceAgentId())
                    && pre.userId()==user && Objects.equals(pre.sourceIp(),c.initiator().sourceIp()),"BOUND_ADMISSION_INELIGIBLE");
            Speaker speaker=admission.requireCoordinator(pair.session,pair.topic,user);
            check(speaker!=null && speaker.participantId().equals(pair.topic.getCoordinatorParticipantId()),"COORDINATOR_INELIGIBLE");
            var reception=em.find(AiTeamReceptionOperation.class,c.receptionOperationId(),LockModeType.PESSIMISTIC_WRITE);
            var message=em.find(AiChatMessage.class,Long.parseLong(c.sourceMessageId()));
            check(reception!=null && message!=null && reception.getStatus()==ReceptionStatus.ACCEPTED
                    && reception.getOperationType()==OperationType.SEND_MESSAGE && reception.getApplyDeadlineAt().isAfter(now())
                    && Objects.equals(reception.getRequesterUserId(),user) && c.sessionId().equals(reception.getSessionId())
                    && c.sessionId().equals(message.getSessionId()) && c.topicId().equals(message.getTopicId())
                    && message.getKind()==MessageKind.TEXT && message.getProvenanceType()==ProvenanceType.USER_SUBMISSION
                    && message.getSenderKind()==ActorKind.USER && Objects.equals(message.getSenderUserId(),user)
                    && Objects.equals(message.getInitiatorUserId(),user) && c.receptionOperationId().equals(message.getReceptionOperationId())
                    && message.getMessageSeq()!=null && Objects.equals(message.getMessageSeq(),pair.session.getLastMessageSeq()),"RELATION_MISMATCH");
            String id=UUID.nameUUIDFromBytes(("team-root:"+c.sessionId()+":"+c.receptionOperationId()).getBytes(StandardCharsets.UTF_8)).toString();
            // Same-key reception replay is handled upstream; never recollect under an existing root.
            check(works.findBySessionIdAndId(c.sessionId(),id).isEmpty(),"WORK_ALREADY_ADMITTED");
            var ref=new WorkRef(c.sessionId(),c.topicId(),id);
            InitialState state=initialCapture.captureInitialState(new AdmissionSource(ref,c.receptionOperationId(),message.getId(),message.getMessageSeq(),c.initiator()),context);
            check(state instanceof InitialState.Bound,"BOUND_CAPTURE_REQUIRED");
            var scope=((InitialState.Bound)state).scope();
            var capture=((InitialState.Bound)state).capture();
            var frozen=capture.scope();
            check(frozen.root().equals(ref) && frozen.work().equals(ref) && frozen.parentSnapshotId()==null
                    && frozen.authorizationScope().equals(pre)
                    && frozen.snapshotId().equals(scope.snapshotId()) && frozen.capabilityDigest().equals(scope.digest())
                    && frozen.capturedAt().equals(scope.capturedAt())
                    && capture.sourceMessageId()==message.getId() && capture.sourceMessageSeq()==message.getMessageSeq()
                    && capture.asCaptureRef().equals(scope.capture()),"BOUND_CAPTURE_MISMATCH");
            var document=VerifiedScopeDocument.verify(state.scopeDocument().json(),new ModelScopeCodec.Expected(scope.snapshotId(),2,
                    scope.digest(),scope.capturedAt(),c.sessionId(),c.initiator(),pre.resourceAgentId()),scopeCodec);
            check(scope.equals(document.scope()) && scope.bindingResourceAgentId().equals(pre.resourceAgentId())
                    && scope.resourceType()==pre.resourceType() && scope.resourceId().equals(pre.resourceId())
                    && scope.resourceGeneration()==pre.resourceGeneration() && scope.membershipRevision()==pre.membershipRevision()
                    && scope.hosts().equals(pre.hosts()),"BOUND_CAPTURE_MISMATCH");
            var proof=resourceVerifier.lockAndVerify(scope,ResourceScopeVerifier.Purpose.WORK_ADMISSION);
            check(proof!=null && scope.equals(proof.verifiedScope()),"BOUND_SCOPE_STALE");
            check(c.requestedLimits().maxModelCalls()>=4,"BUDGET_EXHAUSTED");
            var limits=admission.clamp(new BudgetLimits(4,c.requestedLimits().maxTokens(),c.requestedLimits().deadlineAt()));
            check(limits.maxModelCalls()==4 && limits.maxTokens()<=c.requestedLimits().maxTokens()
                    && !limits.deadlineAt().isAfter(c.requestedLimits().deadlineAt()) && limits.deadlineAt().isAfter(clock.instant()),"BUDGET_EXHAUSTED");
            var w=new AiTeamWorkItem(); w.setId(id); w.setSessionId(c.sessionId()); w.setTopicId(c.topicId()); w.setRootWorkItemId(id);
            w.setBudgetMode(c.budgetMode());
            w.setExecutionPlan(ExecutionPlan.ONE_ROUND_TWO_EXPERTS); w.setCollaborationStage(CollaborationStage.PLANNING);
            w.setRecipientParticipantId(speaker.participantId()); w.setCoordinatorParticipantId(speaker.participantId());
            w.setExecutionOwnerId(speaker.participantId()); w.setInitiatorUserId(user); w.setState(ExecutionState.QUEUED);
            w.setBindingResourceAgentId(pre.resourceAgentId()); w.setScopeSnapshotId(scope.snapshotId()); w.setScopeSchemaVersion(2);
            w.setScopeMembershipRevision(scope.membershipRevision());
            w.setScopeDigest(scope.digest()); w.setScopeCapturedAt(local(scope.capturedAt())); w.setScopeSnapshotJson(document.json());
            w.setMaxModelCalls(4L); w.setMaxCalls(6L); w.setMaxDepth(1); w.setMaxRounds(1); w.setMaxChildren(2L);
            w.setMaxTokens(limits.maxTokens()); w.setDeadlineAt(local(limits.deadlineAt()));
            w.setBudgetJson(c.budgetMode()==TeamBudgetMode.ACTUAL_USAGE ? actualBudget(limits,true)
                    : encode(Map.of("maxModelCalls",4,"maxCalls",6,"maxTokens",limits.maxTokens(),"deadlineAt",limits.deadlineAt(),"maxDepth",1,"maxRounds",1,"maxChildren",2)));
            w.setCreatedAt(now()); w.setUpdatedAt(now()); w=works.saveAndFlush(w); events.append(w,null,null);
            return new AdmittedRoot(view(w),state);
        });
    }

    @Override public Optional<Lease> claim(Claim c) {
        return inTx(() -> {
            var locked = lockWork(c.work(), ResourceScopeVerifier.Purpose.CLAIM); var w = locked.work;
            if (w.getRevision() != c.expectedWorkRevision() || w.getState() != ExecutionState.QUEUED) return Optional.empty();
            eligible(locked.pair, w.getInitiatorUserId()); deadline(w);
            check(w.getActiveRunId() == null, "INVALID_TRANSITION");
            var r = new AiTeamRun(); r.setId(uuid()); r.setSessionId(w.getSessionId()); r.setTopicId(w.getTopicId());
            r.setWorkItemId(w.getId()); r.setAttempt(1); r.setState(ExecutionState.RUNNING);
            r.setCreatedAt(now()); r.setStartedAt(now()); r=runs.saveAndFlush(r);
            w.setActiveRunId(r.getId()); w.setState(ExecutionState.RUNNING);
            w.setLeaseOwnerId(c.workerId()); w.setLeaseExpiresAt(leaseExpiry(c.leaseDuration(), w));
            w.setFenceToken(Math.incrementExact(w.getFenceToken())); bump(w);
            events.append(w, r, null); return Optional.of(lease(w));
        });
    }

    @Override public Lease renew(Renew c) {
        return inTx(() -> {
            var locked = lockWork(c.lease().run().work(), ResourceScopeVerifier.Purpose.CLAIM); var w = locked.work;
            requireLease(w, c.lease()); eligible(locked.pair, w.getInitiatorUserId()); deadline(w);
            lockRun(w, c.lease().run()); w.setLeaseExpiresAt(leaseExpiry(c.leaseDuration(), w)); bump(w);
            return lease(w);
        });
    }

    @Override public ModelPermit admitCall(AdmitCall c) {
        return inTx(() -> {
            var locked = lockWork(c.lease().run().work(), ResourceScopeVerifier.Purpose.MODEL_ADMISSION); var w = locked.work;
            requireLease(w, c.lease()); Speaker speaker = eligible(locked.pair, w.getInitiatorUserId()); deadline(w);
            var r = lockRun(w, c.lease().run());
            check(calls.findBySessionIdAndRunIdOrderByCreatedAtAscIdAsc(w.getSessionId(), r.getId()).isEmpty(), "INVALID_TRANSITION");
            check(w.getBudgetMode() == c.budgetMode(), "RELATION_MISMATCH");
            check(w.getCallsAdmittedTotal() < w.getMaxCalls() && w.getCallsAdmittedTotal() < w.getMaxModelCalls()
                    && (w.getBudgetMode() == TeamBudgetMode.ACTUAL_USAGE
                        || c.reservedTokens() <= Math.subtractExact(Math.subtractExact(w.getMaxTokens(), w.getConsumedTokens()), w.getReservedTokens())), "BUDGET_EXHAUSTED");
            check(speaker.participantId().equals(w.getExecutionOwnerId()), "COORDINATOR_INELIGIBLE");
            var call = new AiTeamCall(); call.setId(uuid()); call.setSessionId(w.getSessionId()); call.setTopicId(w.getTopicId());
            call.setBudgetMode(w.getBudgetMode());
            call.setWorkItemId(w.getId()); call.setRunId(r.getId()); call.setCallKind(CallKind.MODEL);
            call.setStatus(CallStatus.RUNNING); call.setScopeSnapshotId(w.getScopeSnapshotId()); call.setAdmissionFence(w.getFenceToken());
            call.setSpeakerParticipantId(speaker.participantId()); call.setSpeakerAgentIdentityId(speaker.agentIdentityId());
            call.setRequesterParticipantId(speaker.participantId()); call.setRequestDigest(c.inputDigest());
            call.setReservationId(uuid()); call.setReservedModelCalls(1L); call.setReservedTokens(c.reservedTokens());
            call.setSettlementState(SettlementState.RESERVED); call.setCreatedAt(now()); call.setStartedAt(now());
            call.setUsageStatus(UsageStatus.UNKNOWN);
            w.setCallsAdmittedTotal(Math.incrementExact(w.getCallsAdmittedTotal()));
            w.setReservedModelCalls(Math.incrementExact(w.getReservedModelCalls()));
            w.setReservedTokens(Math.addExact(w.getReservedTokens(), c.reservedTokens()));
            w.setBudgetRevision(Math.incrementExact(w.getBudgetRevision())); bump(w);
            CallRef ref = new CallRef(new RunRef(c.lease().run().work(), r.getId()), call.getId());
            // Snapshot must be persisted/validated in this transaction BEFORE first Call INSERT.
            String snapshotId = inputs.bind(ref, c.modelConfigurationRef(), c.inputRef(), c.inputDigest(), c.reservedTokens(), c.maxOutputTokens());
            required(snapshotId);
            var snapshot = em.find(AiTeamModelInput.class, snapshotId);
            check(snapshot != null && w.getSessionId().equals(snapshot.getSessionId())
                    && w.getTopicId().equals(snapshot.getTopicId()) && w.getId().equals(snapshot.getWorkItemId())
                    && speaker.participantId().equals(snapshot.getSpeakerParticipantId())
                    && speaker.agentIdentityId().equals(snapshot.getSpeakerAgentIdentityId())
                    && c.inputDigest().equals(snapshot.getInputDigest())
                    && snapshot.getMaxOutputTokens() == c.maxOutputTokens()
                    && validInputBudget(w, snapshot, c.reservedTokens()), "RELATION_MISMATCH");
            call.setModelInputId(snapshotId);
            call=calls.saveAndFlush(call);
            events.append(w, r, call);
            ModelScope scope = verifiedScope(w);
            return new ModelPermit(ref, speaker, scope, lease(w), call.getRevision(),
                    new Reservation(call.getReservationId(), c.reservedTokens(), w.getBudgetMode()), c.modelConfigurationRef(), c.inputRef(),
                    c.inputDigest(), c.maxOutputTokens(), instant(w.getDeadlineAt()), ModelPhase.SINGLE, null, null, 0, w.getBudgetMode());
        });
    }

    @Override public WorkView commitResult(CommitResult c) {
        return inTx(() -> {
            var locked = lockWork(c.call().run().work(), ResourceScopeVerifier.Purpose.RESULT_COMMIT); var w = locked.work;
            requireLease(w, c.lease()); eligible(locked.pair, w.getInitiatorUserId());
            var r = lockRun(w, c.call().run()); var call = lockCall(w, r, c.call().callId());
            check(call.getRevision() == c.expectedCallRevision() && call.getStatus() == CallStatus.RUNNING
                    && call.getAdmissionFence() == c.lease().fence() && call.getSettlementState() == SettlementState.RESERVED, "LEASE_LOST");
            String failureReason = modelFailureReason(c.result());
            if (failureReason != null) call.setErrorReason(failureReason);
            if (c.result() instanceof Uncertain) {
                unknown(w, r, call);
                call.setFinishedAt(now());
            } else {
                boolean answered = c.result() instanceof Answer || c.result() instanceof AnswerUnknownUsage;
                if (c.result() instanceof AnswerUnknownUsage) {
                    consumeModelCall(w, call);
                    call.setUsageStatus(UsageStatus.UNKNOWN);
                    call.setUsageJson(encode(Map.of("status", "UNKNOWN")));
                } else if (c.result() instanceof NotSentFailure) {
                    // Consume admission quota even though no provider request occurred.
                    consumeModelCall(w, call);
                    w.setReservedTokens(Math.subtractExact(w.getReservedTokens(), call.getReservedTokens()));
                    w.setBudgetRevision(Math.incrementExact(w.getBudgetRevision()));
                    call.setSettlementState(SettlementState.SETTLED);
                    call.setUsageStatus(UsageStatus.NOT_SENT);
                    call.setUsageJson(encode(Map.of("status", "NOT_SENT")));
                } else {
                    Usage usage = c.result() instanceof Answer a ? a.usage() : ((KnownFailure)c.result()).usage();
                    settle(w, call, usage);
                }
                call.setStatus(answered ? CallStatus.SUCCEEDED : CallStatus.FAILED);
                call.setFinishedAt(now());
                // Appender validates SUCCEEDED at the locked pre-bump Call revision.
                // Keep Work/Run RUNNING until the unique call message has been appended.
                calls.saveAndFlush(call);
                if (answered) {
                    String content = c.result() instanceof Answer a ? a.content() : ((AnswerUnknownUsage)c.result()).content();
                    var result = transcript.append(new TeamTranscriptAppender.MessageAppend(
                            new TeamTranscriptAppender.Target(w.getSessionId(), w.getTopicId()),
                            new TeamTranscriptAppender.AgentResult(content),
                            new TeamTranscriptAppender.AgentRun(w.getId(), r.getId(), call.getId(), call.getAdmissionFence(), call.getRevision(), c.lease().ownerId()),
                            List.of(), null));
                    call.setResultRefJson(encode(Map.of("messageId", result.messageId())));
                }
                finish(w, r, answered ? ExecutionOutcome.COMPLETED : ExecutionOutcome.FAILED);
            }
            call.setRevision(Math.incrementExact(call.getRevision()));
            bump(w); events.append(w, r, call); return view(w);
        });
    }

    @Override public WorkView reconcileUsage(ReconcileUsage c) {
        return inTx(() -> {
            var locked = lockWork(c.call().run().work()); var w = locked.work;
            // Historical accounting remains possible after archive, disablement or lease expiry.
            var r = runs.findBySessionIdAndIdForUpdate(w.getSessionId(), c.call().run().runId())
                    .orElseThrow(() -> fail("RUN_NOT_FOUND"));
            check(w.getId().equals(r.getWorkItemId()) && w.getTopicId().equals(r.getTopicId()), "RELATION_MISMATCH");
            var call = lockCall(w, r, c.call().callId());
            check(call.getRevision() == c.expectedCallRevision() && call.getUsageRevision() == c.expectedUsageRevision()
                    && call.getStatus() == CallStatus.SUCCEEDED && call.getSettlementState() == SettlementState.RESERVED
                    && call.getUsageStatus() == UsageStatus.UNKNOWN && call.getSettlementRevision() > 0
                    && call.getSettledModelCalls() == 1L && call.getSettledTokens() == 0L, "REVISION_CONFLICT");
            settleTokens(w, call, c.usage());
            call.setRevision(Math.incrementExact(call.getRevision())); bump(w);
            events.append(w, r, call); return view(w);
        });
    }

    @Override public WorkView expireOrCancel(ExpireOrCancel c) {
        return inTx(() -> {
            var locked = lockWork(c.work()); var w = locked.work;
            LifecycleActor actor;
            if (c.authority() instanceof UserCancellation u) {
                long actorUserId = Long.parseLong(u.initiator().userId());
                users.requireActive(actorUserId);
                actor = new UserLifecycleActor(actorUserId);
            } else {
                actor = new SystemLifecycleActor();
            }
            check(w.getRevision() == c.expectedWorkRevision(), "REVISION_CONFLICT");
            if (w.getState() == ExecutionState.FINISHED) return view(w);
            if (c.reason() == StopReason.LEASE_EXPIRED) check(w.getLeaseExpiresAt() != null && !w.getLeaseExpiresAt().isAfter(now()), "INVALID_TRANSITION");
            if (c.reason() == StopReason.DEADLINE_EXCEEDED) check(!w.getDeadlineAt().isAfter(now()), "INVALID_TRANSITION");
            if (c.reason() == StopReason.ARCHIVED) check(locked.pair.session.getArchivedAt() != null, "INVALID_TRANSITION");
            AiTeamRun r = w.getActiveRunId() == null ? null : lockRun(w, new RunRef(c.work(), w.getActiveRunId()));
            AiTeamCall unresolved = null;
            if (r != null) {
                for (var candidate : calls.findBySessionIdAndRunIdOrderByCreatedAtAscIdAsc(w.getSessionId(), r.getId())) {
                    var call = lockCall(w, r, candidate.getId());
                    if (call.getStatus() == CallStatus.RUNNING || call.getStatus() == CallStatus.UNKNOWN) {
                        check(unresolved == null, "INVALID_TRANSITION"); unresolved = call;
                        unknown(w, r, call); call.setRevision(Math.incrementExact(call.getRevision())); call.setFinishedAt(now());
                    }
                }
            }
            if (unresolved == null) finish(w, r, c.reason() == StopReason.CANCEL_REQUESTED || c.reason() == StopReason.ARCHIVED
                    ? ExecutionOutcome.CANCELLED : ExecutionOutcome.FAILED);
            w.setFenceToken(Math.incrementExact(w.getFenceToken())); bump(w);
            events.append(w, r, unresolved, actor); return view(w);
        });
    }

    private record Pair(AiChatSession session, AiTeamTopic topic) {}
    private record Locked(Pair pair, AiTeamWorkItem work) {}
    private Pair lockTopic(String sessionId, String topicId) {
        var s = sessions.findByIdForUpdate(sessionId).orElseThrow(() -> fail("SESSION_NOT_FOUND"));
        // Refresh is essential when joining a request transaction that already loaded these rows.
        em.refresh(s, LockModeType.PESSIMISTIC_WRITE);
        var t = em.find(AiTeamTopic.class, topicId, LockModeType.PESSIMISTIC_WRITE);
        check(t != null && sessionId.equals(t.getSessionId()), "TOPIC_NOT_FOUND");
        em.refresh(t, LockModeType.PESSIMISTIC_WRITE); return new Pair(s, t);
    }
    private Locked lockWork(WorkRef ref) { return lockWork(ref, null); }
    private Locked lockWork(WorkRef ref, ResourceScopeVerifier.Purpose purpose) {
        Pair pair = lockTopic(ref.sessionId(), ref.topicId());
        var pre = works.findBySessionIdAndId(ref.sessionId(), ref.workItemId()).orElseThrow(() -> fail("WORK_ITEM_NOT_FOUND"));
        check(ref.topicId().equals(pre.getTopicId()) && pre.getId().equals(pre.getRootWorkItemId())
                && pre.getParentWorkItemId() == null, "RELATION_MISMATCH");
        if (pre.getBindingResourceAgentId() != null) {
            check(scopeCodec != null && resourceVerifier != null, "BOUND_VERIFIER_UNAVAILABLE");
            var preScope = (BoundReadScope) verifiedScope(pre);
            if (purpose != null) {
                var preProof = resourceVerifier.lockAndVerify(preScope, purpose);
                check(preProof != null && preScope.equals(preProof.verifiedScope()), "BOUND_SCOPE_STALE");
            }
        }
        var w = works.findBySessionIdAndIdForUpdate(ref.sessionId(), ref.workItemId()).orElseThrow(() -> fail("WORK_ITEM_NOT_FOUND"));
        check(ref.topicId().equals(w.getTopicId()) && w.getId().equals(w.getRootWorkItemId())
                && w.getParentWorkItemId() == null, "RELATION_MISMATCH");
        if (w.getBindingResourceAgentId() == null) {
            check(w.getScopeSchemaVersion() == 1, "RELATION_MISMATCH");
            verifiedScope(w);
        } else {
            check(boundEnabled && w.getExecutionPlan() == ExecutionPlan.ONE_ROUND_TWO_EXPERTS && w.getScopeSchemaVersion() == 2
                    && w.getCollaborationStage() != CollaborationStage.NONE
                    && scopeCodec != null && resourceVerifier != null, "BOUND_VERIFIER_UNAVAILABLE");
            check(pair.session.getResourceAgentId().equals(w.getBindingResourceAgentId()), "RELATION_MISMATCH");
            BoundReadScope scope = (BoundReadScope) verifiedScope(w);
            check(scope.equals((BoundReadScope) verifiedScope(pre)), "BOUND_SCOPE_STALE");
        }
        return new Locked(pair, w);
    }
    private ModelScope verifiedScope(AiTeamWorkItem w) {
        if (scopeCodec == null) check(w.getBindingResourceAgentId() == null
                && Integer.valueOf(1).equals(w.getScopeSchemaVersion()), "BOUND_CAPTURE_UNAVAILABLE");
        Initiator actor = decodeInitiator(w);
        String binding = w.getBindingResourceAgentId();
        var expected = new ModelScopeCodec.Expected(w.getScopeSnapshotId(), w.getScopeSchemaVersion(), w.getScopeDigest(),
                instant(w.getScopeCapturedAt()), w.getSessionId(), actor, binding);
        ModelScopeCodec codec = scopeCodec != null ? scopeCodec
                : new com.easyshell.server.ai.team.runtime.facts.RuntimeBoundModelScopeCodec(json);
        var document = VerifiedScopeDocument.verify(w.getScopeSnapshotJson(), expected, codec);
        if (document.scope() instanceof BoundReadScope bound) {
            check(Objects.equals(bound.membershipRevision(), w.getScopeMembershipRevision()), "BOUND_SCOPE_MISMATCH");
        }
        return document.scope();
    }
    private Speaker eligible(Pair p, long user) {
        admission.requireEnabled(); users.requireActive(user);
        check(p.session.getResourceAgentId() == null, "GLOBAL_TEAM_REQUIRED");
        check(p.session.getTeamEnabledAt() != null && p.session.getTeamSchemaVersion() != null, "TEAM_NOT_ENABLED");
        check(p.session.getArchivedAt() == null && p.topic.getState() == TopicState.OPEN, "TOPIC_NOT_OPEN");
        Speaker speaker = admission.requireCoordinator(p.session, p.topic, user);
        check(speaker != null && p.topic.getCoordinatorParticipantId().equals(speaker.participantId()), "COORDINATOR_INELIGIBLE");
        var participant = em.find(AiTeamParticipant.class, speaker.participantId());
        check(participant != null && p.session.getId().equals(participant.getSessionId())
                && participant.getKind() == ParticipantKind.AGENT && participant.getState() == ParticipantState.ACTIVE
                && participant.getAgentIdentityKind() == IdentityKind.PROFESSIONAL && participant.getResourceAgentId() == null
                && speaker.agentIdentityId().equals(participant.getAgentIdentityId()), "COORDINATOR_INELIGIBLE");
        var identity = em.find(AiTeamIdentity.class, speaker.agentIdentityId());
        check(identity != null && identity.getKind() == IdentityKind.PROFESSIONAL
                && identity.getState() == IdentityState.ACTIVE && identity.getResourceAgentId() == null, "COORDINATOR_INELIGIBLE");
        return speaker;
    }
    private AiTeamRun lockRun(AiTeamWorkItem w, RunRef ref) {
        check(Objects.equals(w.getActiveRunId(), ref.runId()), "RELATION_MISMATCH");
        var r = runs.findBySessionIdAndIdForUpdate(w.getSessionId(), ref.runId()).orElseThrow(() -> fail("RUN_NOT_FOUND"));
        check(w.getId().equals(r.getWorkItemId()) && w.getTopicId().equals(r.getTopicId()) && r.getState() == ExecutionState.RUNNING, "RELATION_MISMATCH");
        return r;
    }
    private AiTeamCall lockCall(AiTeamWorkItem w, AiTeamRun r, String id) {
        var c = calls.findBySessionIdAndIdForUpdate(w.getSessionId(), id).orElseThrow(() -> fail("CALL_NOT_FOUND"));
        check(w.getId().equals(c.getWorkItemId()) && w.getTopicId().equals(c.getTopicId()) && r.getId().equals(c.getRunId())
                && c.getCallKind() == CallKind.MODEL && c.getBudgetMode() == w.getBudgetMode()
                && w.getScopeSnapshotId().equals(c.getScopeSnapshotId()), "RELATION_MISMATCH");
        return c;
    }
    private void requireLease(AiTeamWorkItem w, Lease l) {
        check(w.getState() == ExecutionState.RUNNING && Objects.equals(w.getActiveRunId(), l.run().runId())
                && Objects.equals(w.getLeaseOwnerId(), l.ownerId()) && w.getFenceToken() == l.fence()
                && w.getRevision() == l.workRevision() && w.getLeaseExpiresAt() != null
                && w.getLeaseExpiresAt().isAfter(now()), "LEASE_LOST");
    }
    /** Persist only application-owned codes; provider reason strings are never trusted. */
    static String modelFailureReason(ModelResult result) {
        if (result instanceof KnownFailure failure) {
            return switch (failure.reasonCode()) {
                case "MODEL_TRUNCATED", "MODEL_EMPTY_RESPONSE" -> failure.reasonCode();
                default -> "MODEL_FAILED";
            };
        }
        if (result instanceof NotSentFailure) return "MODEL_NOT_SENT";
        if (result instanceof Uncertain) return "MODEL_OUTCOME_UNKNOWN";
        return null;
    }

    private void settle(AiTeamWorkItem w, AiTeamCall c, Usage usage) {
        check(c.getSettlementState() == SettlementState.RESERVED, "INVALID_TRANSITION");
        consumeModelCall(w, c);
        settleTokens(w, c, usage);
    }
    private void consumeModelCall(AiTeamWorkItem w, AiTeamCall c) {
        check(c.getSettledModelCalls() == 0L, "INVALID_TRANSITION");
        w.setReservedModelCalls(Math.subtractExact(w.getReservedModelCalls(), c.getReservedModelCalls()));
        w.setConsumedModelCalls(Math.incrementExact(w.getConsumedModelCalls()));
        w.setBudgetRevision(Math.incrementExact(w.getBudgetRevision()));
        c.setSettledModelCalls(1L);
        c.setSettlementRevision(Math.incrementExact(c.getSettlementRevision()));
    }
    private void settleTokens(AiTeamWorkItem w, AiTeamCall c, Usage usage) {
        check(c.getSettlementState() == SettlementState.RESERVED && c.getSettledModelCalls() == 1L, "INVALID_TRANSITION");
        long tokens = Math.addExact(usage.inputTokens(), usage.outputTokens());
        boolean overReservation = w.getBudgetMode() == TeamBudgetMode.STRICT && tokens > c.getReservedTokens();
        w.setReservedTokens(Math.subtractExact(w.getReservedTokens(), c.getReservedTokens()));
        w.setConsumedTokens(Math.addExact(w.getConsumedTokens(), tokens));
        w.setBudgetRevision(Math.incrementExact(w.getBudgetRevision()));
        c.setSettlementState(SettlementState.SETTLED); c.setSettledTokens(tokens);
        c.setUsageStatus(UsageStatus.REPORTED);
        if (overReservation && c.getErrorReason() == null) c.setErrorReason("USAGE_EXCEEDS_RESERVATION");
        c.setSettlementRevision(Math.incrementExact(c.getSettlementRevision())); c.setUsageRevision(Math.incrementExact(c.getUsageRevision()));
        c.setUsageJson(encode(Map.of("status", "REPORTED", "inputTokens", usage.inputTokens(), "outputTokens", usage.outputTokens())));
    }
    private void unknown(AiTeamWorkItem w, AiTeamRun r, AiTeamCall c) {
        c.setStatus(CallStatus.UNKNOWN); c.setErrorReason("MODEL_OUTCOME_UNKNOWN");
        c.setUsageStatus(UsageStatus.UNKNOWN);
        r.setPendingRefsJson(encode(Map.of("unresolvedCallIds", List.of(c.getId())))); finish(w, r, ExecutionOutcome.UNKNOWN);
    }
    static boolean validInputBudget(AiTeamWorkItem work, AiTeamModelInput input, long reservedTokens) {
        if (work.getBudgetMode() == null || input.getBudgetMode() != work.getBudgetMode()) return false;
        if (work.getBudgetMode() == TeamBudgetMode.ACTUAL_USAGE) {
            return reservedTokens == 0 && input.getInputCountStatus() == InputCountStatus.UNKNOWN
                    && input.getTokenCounter() == null && input.getInputTokenCount() == null && input.getMaxInputTokens() == null;
        }
        return input.getInputCountStatus() == InputCountStatus.COUNTED && input.getInputTokenCount() != null
                && Math.addExact(input.getInputTokenCount(), input.getMaxOutputTokens()) <= reservedTokens;
    }
    private String actualBudget(BudgetLimits limits, boolean consulting) {
        var budget = new LinkedHashMap<String,Object>();
        budget.put("budgetMode", TeamBudgetMode.ACTUAL_USAGE);
        budget.put("configuredMaxTokens", limits.maxTokens());
        budget.put("tokenLimitEnforced", false);
        budget.put("maxModelCalls", limits.maxModelCalls());
        budget.put("maxCalls", consulting ? 6 : limits.maxModelCalls());
        budget.put("deadlineAt", limits.deadlineAt());
        if (consulting) { budget.put("maxDepth",1); budget.put("maxRounds",1); budget.put("maxChildren",2); }
        return encode(budget);
    }
    private void finish(AiTeamWorkItem w, AiTeamRun r, ExecutionOutcome outcome) {
        w.setState(ExecutionState.FINISHED); w.setOutcome(outcome); w.setLeaseOwnerId(null); w.setLeaseExpiresAt(null);
        if (r != null) { r.setState(ExecutionState.FINISHED); r.setOutcome(outcome); r.setFinishedAt(now()); r.setRevision(Math.incrementExact(r.getRevision())); }
    }
    private WorkView view(AiTeamWorkItem w) {
        List<String> pending = w.getActiveRunId() == null ? List.of() : calls.findBySessionIdAndRunIdOrderByCreatedAtAscIdAsc(w.getSessionId(), w.getActiveRunId())
                .stream().filter(c -> c.getStatus() == CallStatus.UNKNOWN || c.getStatus() == CallStatus.RUNNING).map(AiTeamCall::getId).toList();
        return new WorkView(new WorkRef(w.getSessionId(), w.getTopicId(), w.getId()), w.getState(), w.getOutcome(), w.getRevision(), w.getActiveRunId(), pending);
    }
    private Lease lease(AiTeamWorkItem w) { return new Lease(new RunRef(new WorkRef(w.getSessionId(), w.getTopicId(), w.getId()), w.getActiveRunId()),
            w.getLeaseOwnerId(), w.getFenceToken(), w.getRevision(), instant(w.getLeaseExpiresAt())); }
    private Initiator decodeInitiator(AiTeamWorkItem w) {
        try {
            var document = json.readTree(w.getScopeSnapshotJson());
            if (w.getBindingResourceAgentId() == null) return json.treeToValue(document.get("initiator"), Initiator.class);
            var auth = document.path("snapshot").path("authorizationScope");
            return new Initiator(Long.toString(w.getInitiatorUserId()), auth.path("sourceIp").textValue());
        } catch (RuntimeException | JsonProcessingException e) { throw fail("RELATION_MISMATCH"); }
    }
    private LocalDateTime leaseExpiry(Duration duration, AiTeamWorkItem w) {
        check(duration.compareTo(Duration.ofMinutes(5)) <= 0, "INVALID_LEASE_DURATION");
        var expiry = now().plus(duration); return expiry.isBefore(w.getDeadlineAt()) ? expiry : w.getDeadlineAt();
    }
    private void deadline(AiTeamWorkItem w) { check(w.getDeadlineAt().isAfter(now()), "DEADLINE_EXCEEDED"); }
    private void bump(AiTeamWorkItem w) { w.setRevision(Math.incrementExact(w.getRevision())); w.setUpdatedAt(now()); }
    private LocalDateTime now() { return local(clock.instant()); }
    private static LocalDateTime local(Instant i) { return LocalDateTime.ofInstant(i, ZoneOffset.UTC); }
    private static Instant instant(LocalDateTime t) { return t.toInstant(ZoneOffset.UTC); }
    private <T> T inTx(Supplier<T> action) {
        // Reject before acquiring locks or suspending caller: REQUIRES_NEW can self-deadlock,
        // or commit execution independently from an outer business transaction that later fails.
        check(!TransactionSynchronizationManager.isActualTransactionActive(), "AMBIENT_TRANSACTION_FORBIDDEN");
        return tx.execute(status -> action.get());
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); } catch (JsonProcessingException e) { throw fail("INVALID_EXECUTION_DATA"); }
    }
    private static String uuid() { return UUID.randomUUID().toString(); }
    private static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static void check(boolean value, String reason) { if (!value) throw fail(reason); }
    private static TeamFailure fail(String reason) { return new TeamFailure(409, reason); }
}
