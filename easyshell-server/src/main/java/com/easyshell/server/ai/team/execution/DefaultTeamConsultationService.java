package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.model.TeamBudgetMode;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.execution.contract.VerifiedScopeDocument;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.team.service.TeamFailure;
import com.easyshell.server.ai.team.service.TeamTranscriptAppender;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;

import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionDependencies.*;
import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;

/** V8 transaction state machine. No bean until required runtime/transcript ports are registered. */
public final class DefaultTeamConsultationService implements TeamConsultationService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DefaultTeamConsultationService.class);
    private final EntityManager em;
    private final AiChatSessionRepository sessions;
    private final AiTeamWorkItemRepository works;
    private final AiTeamRunRepository runs;
    private final AiTeamCallRepository calls;
    private final AiTeamModelInputRepository inputs;
    private final TeamConsultationPorts.Policy policy;
    private final TeamConsultationPorts.Inputs inputWriter;
    private final TeamConsultationPorts.Transcript consultationTranscript;
    private final TeamTranscriptAppender transcript;
    private final LifecycleEvents events;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TeamCoordinatorDecisionParser decisions = new TeamCoordinatorDecisionParser();
    private final ModelScopeCodec scopeCodec;
    private final ResourceScopeVerifier resourceVerifier;

    public DefaultTeamConsultationService(EntityManager em, AiChatSessionRepository sessions,
            AiTeamWorkItemRepository works, AiTeamRunRepository runs, AiTeamCallRepository calls,
            AiTeamModelInputRepository inputs, TeamConsultationPorts.Policy policy,
            TeamConsultationPorts.Inputs inputWriter, TeamConsultationPorts.Transcript consultationTranscript,
            TeamTranscriptAppender transcript, LifecycleEvents events, LiteUserAccess users,
            ObjectMapper json, Clock clock, PlatformTransactionManager manager,
            ModelScopeCodec scopeCodec, ResourceScopeVerifier resourceVerifier) {
        this.em=em; this.sessions=sessions; this.works=works; this.runs=runs; this.calls=calls; this.inputs=inputs;
        this.policy=Objects.requireNonNull(policy); this.inputWriter=Objects.requireNonNull(inputWriter);
        this.consultationTranscript=Objects.requireNonNull(consultationTranscript); this.transcript=transcript;
        this.events=events; this.users=users; this.json=json; this.clock=clock;
        this.scopeCodec=Objects.requireNonNull(scopeCodec); this.resourceVerifier=Objects.requireNonNull(resourceVerifier);
        tx=new TransactionTemplate(manager); tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public DefaultTeamConsultationService(EntityManager em, AiChatSessionRepository sessions,
            AiTeamWorkItemRepository works, AiTeamRunRepository runs, AiTeamCallRepository calls,
            AiTeamModelInputRepository inputs, TeamConsultationPorts.Policy policy,
            TeamConsultationPorts.Inputs inputWriter, TeamConsultationPorts.Transcript consultationTranscript,
            TeamTranscriptAppender transcript, LifecycleEvents events, LiteUserAccess users,
            ObjectMapper json, Clock clock, PlatformTransactionManager manager) {
        this(em,sessions,works,runs,calls,inputs,policy,inputWriter,consultationTranscript,transcript,events,users,json,clock,manager,
                new com.easyshell.server.ai.team.runtime.facts.RuntimeBoundModelScopeCodec(json),
                (scope,purpose) -> { throw failure("BOUND_VERIFIER_UNAVAILABLE"); });
    }

    @Override public DecisionResult commitCoordinatorOutcome(CommitCoordinatorOutcome c) {
        ModelResult result=c.modelResult();
        if(result instanceof Answer || result instanceof AnswerUnknownUsage) {
            String raw=result instanceof Answer a?a.content():((AnswerUnknownUsage)result).content();
            ParsedDecision parsed;
            try { parsed=decisions.parse(raw); }
            catch(IllegalArgumentException invalid) { return failPlanning(c,"INVALID_COORDINATOR_DECISION"); }
            DecisionUsage usage=result instanceof Answer a?new ReportedUsage(a.usage()):new UnknownUsage();
            return commitCoordinatorDecision(new CommitCoordinatorDecision(c.initialCall(),c.lease(),
                    c.expectedCallRevision(),c.expectedRootRevision(),c.source(),parsed,usage));
        }
        return failPlanning(c,DefaultTeamExecutionService.modelFailureReason(result));
    }

    private DecisionResult failPlanning(CommitCoordinatorOutcome c,String reason) {
        return fresh(() -> {
            AiTeamWorkItem root=lockRoot(c.initialCall().run().work(),ResourceScopeVerifier.Purpose.RESULT_COMMIT); eligible(root); requireLease(root,c.lease());
            check(root.getRevision()==c.expectedRootRevision() && root.getCollaborationStage()==CollaborationStage.PLANNING,"REVISION_CONFLICT");
            AiTeamRun run=lockRun(root,c.initialCall().run().runId()); AiTeamCall call=lockCall(root,run,c.initialCall().callId());
            check(call.getStatus()==CallStatus.RUNNING && call.getModelPhase()==ModelPhase.PLANNING
                    && call.getRevision()==c.expectedCallRevision() && call.getAdmissionFence()==c.lease().fence(),"LEASE_LOST");
            check(Objects.equals(source(root,ModelPhase.PLANNING,c.source()).getId(),call.getModelInputId()),"RELATION_MISMATCH");
            ModelResult result=c.modelResult();
            if(result instanceof Uncertain) {
                call.setStatus(CallStatus.UNKNOWN); finish(root,run,ExecutionOutcome.UNKNOWN);
            } else {
                if(result instanceof Answer a) settleModel(root,root,call,new ReportedUsage(a.usage()));
                else if(result instanceof KnownFailure f) settleModel(root,root,call,new ReportedUsage(f.usage()));
                else if(result instanceof NotSentFailure) settleNotSent(root,root,call);
                else settleModel(root,root,call,new UnknownUsage());
                // Invalid content is a definitive failure; unknown usage retains token reservation.
                call.setStatus(CallStatus.FAILED); finish(root,run,ExecutionOutcome.FAILED);
            }
            call.setErrorReason(reason); call.setFinishedAt(now()); root.setCollaborationStage(CollaborationStage.FINISHED);
            bump(call); bump(root); events.append(root,run,call);
            return new PlanningFailureResult(view(root),reason);
        });
    }

    @Override public DecisionResult commitCoordinatorDecision(CommitCoordinatorDecision c) {
        return fresh(() -> {
            AiTeamWorkItem root=lockRoot(c.initialCall().run().work(),ResourceScopeVerifier.Purpose.RESULT_COMMIT);
            AiTeamRun run=lockRun(root,c.initialCall().run().runId());
            AiTeamCall call=lockCall(root,run,c.initialCall().callId());
            String digest=decisions.digest(c.decision().decision());
            check(digest.equals(c.decision().decisionDigest()),"DECISION_DIGEST_MISMATCH");
            if(call.getDecisionDigest()!=null) {
                check(digest.equals(call.getDecisionDigest()),"DECISION_CONFLICT");
                return persistedDecision(root,run,call,c.decision().decision());
            }
            eligible(root); requireLease(root,c.lease()); check(root.getRevision()==c.expectedRootRevision(),"REVISION_CONFLICT");
            check(root.getCollaborationStage()==CollaborationStage.PLANNING && call.getModelPhase()==ModelPhase.PLANNING
                    && call.getStatus()==CallStatus.RUNNING && call.getRevision()==c.expectedCallRevision()
                    && call.getAdmissionFence()==root.getFenceToken(),"INVALID_PLANNING_CALL");
            AiTeamModelInput base=source(root,ModelPhase.PLANNING,c.source());
            check(Objects.equals(call.getModelInputId(),base.getId()),"RELATION_MISMATCH");
            // All decisions are persisted once, using this parser's canonical version/digest.
            call.setDecisionSchemaVersion(1); call.setDecisionDigest(digest);
            call.setDecisionJson(decisionJson(c.decision().decision()));
            settleModel(root,root,call,c.usage()); call.setStatus(CallStatus.SUCCEEDED); call.setFinishedAt(now());
            calls.saveAndFlush(call);
            if(c.decision().decision() instanceof Direct direct) {
                var message=transcript.append(new TeamTranscriptAppender.MessageAppend(
                        new TeamTranscriptAppender.Target(root.getSessionId(),root.getTopicId()),
                        new TeamTranscriptAppender.AgentResult(direct.answer()),
                        new TeamTranscriptAppender.AgentRun(root.getId(),run.getId(),call.getId(),call.getAdmissionFence(),
                                call.getRevision(),c.lease().ownerId()),List.of(),null));
                call.setResultRefJson(encode(Map.of("messageId",message.messageId())));
                finish(root,run,ExecutionOutcome.COMPLETED); root.setCollaborationStage(CollaborationStage.FINISHED);
                bump(root); bump(call); events.append(root,run,call);
                return new DirectResult(view(root),message.messageId(),digest);
            }
            Consult decision=(Consult)c.decision().decision();
            TeamConsultationPorts.Envelopes envelope;
            try { envelope=policy.envelopes(ref(root)); }
            catch(TeamFailure failure) {
                if(!"BUDGET_EXHAUSTED".equals(failure.getMessage())) throw failure;
                return failPlanningBudget(root,run,call);
            }
            if(envelope==null || (root.getBudgetMode()==TeamBudgetMode.ACTUAL_USAGE
                    ? envelope.resourceTokens()!=0 || envelope.safetyTokens()!=0 || envelope.summaryTokens()!=0
                    : envelope.resourceTokens()<=0 || envelope.safetyTokens()<=0 || envelope.summaryTokens()<=0)) {
                return failPlanningBudget(root,run,call);
            }
            long resourceTokens=envelope.resourceTokens();
            long safetyTokens=envelope.safetyTokens();
            long summaryTokens=envelope.summaryTokens();
            long tokenTotal;
            try { tokenTotal=Math.addExact(Math.addExact(resourceTokens,safetyTokens),summaryTokens); }
            catch(ArithmeticException invalid) { return failPlanningBudget(root,run,call); }
            if((root.getBudgetMode()==TeamBudgetMode.STRICT && (call.getSettledTokens()>call.getReservedTokens() || tokenTotal>remaining(root)))
                    || root.getMaxModelCalls()<4 || root.getMaxCalls()<6
                    || root.getCallsAdmittedTotal()!=1 || root.getChildrenAdmittedTotal()!=0) {
                return failPlanningBudget(root,run,call);
            }
            call.setResultRefJson(encode(Map.of("summaryReservedTokens",summaryTokens)));
            // Reserve exactly two child envelopes and C3 before creating either child.
            root.setReservedModelCalls(Math.addExact(root.getReservedModelCalls(),3));
            root.setReservedTokens(Math.addExact(root.getReservedTokens(),tokenTotal));
            root.setChildrenAdmittedTotal(2L); root.setRoundsStartedTotal(1);
            root.setBudgetRevision(Math.incrementExact(root.getBudgetRevision()));
            SlotRefs resource=createSlot(root,run,call,base,ExpertSlot.RESOURCE,decision.resourceQuestion(),resourceTokens,c.lease());
            SlotRefs safety=createSlot(root,run,call,base,ExpertSlot.SAFETY,decision.safetyQuestion(),safetyTokens,c.lease());
            finishRun(run,ExecutionOutcome.COMPLETED);
            root.setState(ExecutionState.WAITING_CHILDREN); root.setCollaborationStage(CollaborationStage.CONSULTING);
            root.setActiveRunId(null); clearLease(root); bump(root); bump(call);
            events.append(root,run,call);
            return new ConsultationBatch(view(root),digest,resource,safety);
        });
    }

    private PlanningFailureResult failPlanningBudget(AiTeamWorkItem root,AiTeamRun run,AiTeamCall call) {
        call.setResultRefJson(encode(Map.of("planningFailure","BUDGET_EXHAUSTED")));
        finish(root,run,ExecutionOutcome.FAILED); bump(root); bump(call); events.append(root,run,call);
        return new PlanningFailureResult(view(root),"BUDGET_EXHAUSTED");
    }

    private SlotRefs createSlot(AiTeamWorkItem root,AiTeamRun planningRun,AiTeamCall planning,
            AiTeamModelInput base,ExpertSlot slot,String question,long tokens,Lease originalRootLease) {
        Speaker expert=policy.expert(ref(root),slot);
        AiTeamWorkItem child=new AiTeamWorkItem();
        child.setBudgetMode(root.getBudgetMode());
        child.setId(id()); child.setSessionId(root.getSessionId()); child.setTopicId(root.getTopicId());
        child.setExecutionPlan(ExecutionPlan.ONE_ROUND_TWO_EXPERTS); child.setCollaborationStage(CollaborationStage.CONSULTING);
        child.setParentWorkItemId(root.getId()); child.setRootWorkItemId(root.getId()); child.setChildSlot(slot.childSlot());
        child.setDepth(1); child.setConsultationRound(1); child.setRecipientParticipantId(expert.participantId());
        child.setCoordinatorParticipantId(root.getCoordinatorParticipantId()); child.setExecutionOwnerId(expert.participantId());
        child.setInitiatorUserId(root.getInitiatorUserId()); child.setState(ExecutionState.QUEUED);
        child.setRootCancellationGeneration(root.getCancellationGeneration()); child.setSourcePlanningCallId(planning.getId());
        child.setSourceDecisionDigest(planning.getDecisionDigest()); child.setParentReservationId(id());
        child.setParentReservedModelCalls(1L); child.setParentReservedTokens(tokens);
        child.setParentSettlementState(SettlementState.RESERVED); child.setParentSettlementRevision(0L);
         child.setScopeSnapshotId(id()); child.setScopeSchemaVersion(root.getScopeSchemaVersion());
         child.setScopeDigest(root.getScopeDigest()); child.setScopeCapturedAt(root.getScopeCapturedAt());
         child.setBindingResourceAgentId(root.getBindingResourceAgentId());
         child.setParentScopeSnapshotId(root.getScopeSnapshotId());
         if (root.getBindingResourceAgentId() == null) child.setScopeSnapshotJson(root.getScopeSnapshotJson());
         else {
             String inherited = scopeCodec.inheritBound(root.getScopeSnapshotJson(), scopeExpected(root),
                     new WorkRef(root.getSessionId(), root.getTopicId(), child.getId()), child.getScopeSnapshotId());
             child.setScopeSnapshotJson(inherited);
             child.setScopeMembershipRevision(root.getScopeMembershipRevision());
         }
        child.setBudgetJson(child.getBudgetMode()==TeamBudgetMode.ACTUAL_USAGE
                ? encode(Map.of("budgetMode",TeamBudgetMode.ACTUAL_USAGE,"maxModelCalls",1,"tokenLimitEnforced",false))
                : encode(Map.of("maxModelCalls",1,"maxTokens",tokens))); child.setMaxModelCalls(1L);
        child.setMaxCalls(2L); child.setMaxTokens(tokens); child.setDeadlineAt(root.getDeadlineAt());
        child.setCreatedAt(now()); child.setUpdatedAt(now()); child=works.saveAndFlush(child);
        AiTeamRun run=newRun(child,ExecutionState.QUEUED,1); child.setActiveRunId(run.getId());
        // Hibernate flushes entity INSERTs before UPDATEs. The Q INSERT trigger must already
        // observe this child's prebuilt active Run, so persist the pointer in a separate flush.
        em.flush();
        AiTeamCall q=new AiTeamCall(); q.setId(id()); q.setSessionId(child.getSessionId()); q.setTopicId(child.getTopicId());
        q.setBudgetMode(child.getBudgetMode());
        q.setWorkItemId(child.getId()); q.setRunId(run.getId()); q.setCallKind(CallKind.CONSULTATION); q.setModelPhase(null);
        q.setParentCallId(planning.getId()); q.setRequesterWorkItemId(root.getId());
        q.setRecipientParticipantId(expert.participantId()); q.setRequesterParticipantId(root.getExecutionOwnerId());
        q.setSpeakerParticipantId(root.getExecutionOwnerId()); q.setSpeakerAgentIdentityId(planning.getSpeakerAgentIdentityId());
        q.setScopeSnapshotId(child.getScopeSnapshotId()); q.setAdmissionFence(root.getFenceToken());
        q.setRootAdmissionFence(root.getFenceToken()); q.setRootCancellationGeneration(root.getCancellationGeneration());
        q.setRequestDigest(decisions.digest(new Consult(slot==ExpertSlot.RESOURCE?question:"unused",slot==ExpertSlot.SAFETY?question:"unused")));
        q.setStatus(CallStatus.RUNNING); q.setReservationId(id()); q.setReservedModelCalls(0L); q.setReservedTokens(0L);
        q.setSettlementState(SettlementState.RESERVED); q.setUsageStatus(UsageStatus.UNKNOWN);
        q.setCreatedAt(now()); q.setStartedAt(now()); q=calls.saveAndFlush(q);
        child.setCallsAdmittedTotal(Math.incrementExact(child.getCallsAdmittedTotal()));
        root.setCallsAdmittedTotal(Math.incrementExact(root.getCallsAdmittedTotal()));
        String request=consultationTranscript.appendRequest(new TeamConsultationPorts.ConsultationMessage(
                ref(root),ref(child),new CallRef(new RunRef(ref(child),run.getId()),q.getId()),
                0L,slot,question,originalRootLease,child.getRootCancellationGeneration()));
        String inputId=inputWriter.createExpertInput(new TeamConsultationPorts.ExpertInput(ref(root),ref(child),slot,expert,
                q.getId(),request,question,planning.getDecisionDigest(),
                new StageSource(ModelPhase.PLANNING,base.getId(),null,null),
                new CallRef(new RunRef(ref(root),planningRun.getId()),planning.getId())));
        AiTeamModelInput input=source(child,ModelPhase.EXPERT,new StageSource(ModelPhase.EXPERT,inputId,planning.getId(),planning.getDecisionDigest()));
        check(Objects.equals(input.getConsultationCallId(),q.getId()) && Objects.equals(input.getBaseInputId(),base.getId()),"RELATION_MISMATCH");
        events.append(child,run,q);
        return new SlotRefs(slot,ref(child),run.getId(),q.getId(),request,inputId);
    }

    @Override public Optional<Lease> claim(Claim c) {
        return fresh(() -> {
            // Probe only selects the root lock key; authoritative data is reread after root lock.
            AiTeamWorkItem probe=works.findBySessionIdAndId(c.work().sessionId(),c.work().workItemId()).orElseThrow(()->failure("WORK_ITEM_NOT_FOUND"));
            WorkRef rootRef=new WorkRef(c.work().sessionId(),c.work().topicId(),probe.getRootWorkItemId());
            AiTeamWorkItem root=lockRoot(rootRef,ResourceScopeVerifier.Purpose.CLAIM); AiTeamWorkItem work=root;
            if(!root.getId().equals(probe.getId())) work=lockChild(root,probe.getId());
            if(work.getRevision()!=c.expectedWorkRevision() || work.getState()!=ExecutionState.QUEUED) return Optional.empty();
            eligible(root); check(root.getState()!=ExecutionState.FINISHED && root.getState()!=ExecutionState.CANCELLING,"TREE_CANCELLED");
            AiTeamRun run;
            if(work!=root) {
                check(root.getState()==ExecutionState.WAITING_CHILDREN
                        && root.getCollaborationStage()==CollaborationStage.CONSULTING,"INVALID_MODEL_STAGE");
                check(work.getRootCancellationGeneration().equals(root.getCancellationGeneration()),"TREE_CANCELLED");
                run=lockRun(work,work.getActiveRunId()); check(run.getState()==ExecutionState.QUEUED,"INVALID_TRANSITION");
                source(work,ModelPhase.EXPERT,null);
            } else {
                check(work.getActiveRunId()==null,"INVALID_TRANSITION");
                ModelPhase phase=work.getCollaborationStage()==CollaborationStage.SUMMARIZING?ModelPhase.SUMMARY:ModelPhase.PLANNING;
                source(work,phase,null); run=newRun(work,ExecutionState.QUEUED,phase==ModelPhase.SUMMARY?2:1); work.setActiveRunId(run.getId());
            }
            check(!c.leaseDuration().isNegative() && !c.leaseDuration().isZero() && c.leaseDuration().compareTo(Duration.ofMinutes(5))<=0,"INVALID_LEASE_DURATION");
            run.setState(ExecutionState.RUNNING); run.setStartedAt(now()); run.setRevision(Math.incrementExact(run.getRevision()));
            work.setState(ExecutionState.RUNNING); work.setLeaseOwnerId(c.workerId());
            LocalDateTime expiry=now().plus(c.leaseDuration()); work.setLeaseExpiresAt(expiry.isBefore(root.getDeadlineAt())?expiry:root.getDeadlineAt());
            work.setFenceToken(Math.incrementExact(work.getFenceToken())); bump(work); events.append(work,run,null);
            return Optional.of(lease(work));
        });
    }

    @Override public Lease claimExpert(Claim c,long generation,StageSource source) {
        return claimInternal(c,generation,source).orElseThrow(()->failure("REVISION_CONFLICT"));
    }

    private Optional<Lease> claimInternal(Claim c,long generation,StageSource expected) {
        return fresh(() -> {
            var probe=works.findBySessionIdAndId(c.work().sessionId(),c.work().workItemId()).orElseThrow(()->failure("WORK_ITEM_NOT_FOUND"));
            var root=lockRoot(new WorkRef(c.work().sessionId(),c.work().topicId(),probe.getRootWorkItemId()),ResourceScopeVerifier.Purpose.CLAIM);
            var child=lockChild(root,c.work().workItemId()); eligible(root);
            check(root.getCancellationGeneration()==generation && root.getState()==ExecutionState.WAITING_CHILDREN
                    && root.getCollaborationStage()==CollaborationStage.CONSULTING,"TREE_CANCELLED");
            source(child,ModelPhase.EXPERT,expected);
            if(child.getRevision()!=c.expectedWorkRevision() || child.getState()!=ExecutionState.QUEUED) return Optional.empty();
            var run=lockRun(child,child.getActiveRunId()); check(run.getState()==ExecutionState.QUEUED,"INVALID_TRANSITION");
            activate(child,run,c.workerId(),c.leaseDuration()); events.append(child,run,null); return Optional.of(lease(child));
        });
    }

    @Override public Lease renew(Renew c) {
        return fresh(() -> {
            var pair=lockExecutionWork(c.lease().run().work(),ResourceScopeVerifier.Purpose.CLAIM); var root=pair.get(0); var work=pair.get(1);
            eligible(root); requireLease(work,c.lease()); lockRun(work,c.lease().run().runId()); deadline(root);
            check(!c.leaseDuration().isNegative() && !c.leaseDuration().isZero()
                    && c.leaseDuration().compareTo(Duration.ofMinutes(5))<=0,"INVALID_LEASE_DURATION");
            var expires=now().plus(c.leaseDuration()); work.setLeaseExpiresAt(expires.isBefore(root.getDeadlineAt())?expires:root.getDeadlineAt());
            bump(work); return lease(work);
        });
    }

    @Override public WorkView failUnadmitted(Lease lease, PreparationFailure reason) {
        Objects.requireNonNull(reason);
        return fresh(() -> {
            var pair=lockExecutionWork(lease.run().work(),ResourceScopeVerifier.Purpose.RESULT_COMMIT);
            var root=pair.get(0); var work=pair.get(1);
            eligible(root); requireLease(work,lease);
            var run=lockRun(work,lease.run().runId());
            check(run.getState()==ExecutionState.RUNNING,"INVALID_TRANSITION");
            check(em.createQuery("select count(c) from AiTeamCall c where c.sessionId=:s and c.runId=:r and c.callKind=:k",Long.class)
                    .setParameter("s",work.getSessionId()).setParameter("r",run.getId())
                    .setParameter("k",CallKind.MODEL).getSingleResult()==0,"PHASE_ALREADY_ADMITTED");
            AiTeamCall q=null;
            if(work!=root) {
                check(root.getState()==ExecutionState.WAITING_CHILDREN && root.getCollaborationStage()==CollaborationStage.CONSULTING
                        && Objects.equals(work.getRootCancellationGeneration(),root.getCancellationGeneration()),"TREE_CANCELLED");
                q=lockCall(work,run,consultation(work).getId());
                check(q.getStatus()==CallStatus.RUNNING,"INVALID_CONSULTATION_CALL");
                q.setStatus(CallStatus.FAILED); q.setErrorReason(reason.name());
                q.setSettlementState(SettlementState.SETTLED); q.setSettlementRevision(Math.incrementExact(q.getSettlementRevision()));
                q.setFinishedAt(now()); bump(q); releaseUnadmittedChild(root,work);
            } else if(root.getCollaborationStage()==CollaborationStage.SUMMARIZING) {
                root.setReservedTokens(Math.subtractExact(root.getReservedTokens(),summaryReservation(root)));
                root.setReservedModelCalls(Math.subtractExact(root.getReservedModelCalls(),1));
                root.setBudgetRevision(Math.incrementExact(root.getBudgetRevision()));
            } else check(root.getCollaborationStage()==CollaborationStage.PLANNING,"INVALID_MODEL_STAGE");
            finish(work,run,ExecutionOutcome.FAILED); bump(work);
            if(work!=root) bump(root);
            events.append(work,run,q); if(work!=root) events.append(root,null,null);
            return view(work);
        });
    }

    @Override public ModelPermit admitCall(AdmitCall c) {
        ModelPermit permit=fresh(() -> {
            var pair=lockExecutionWork(c.lease().run().work(),ResourceScopeVerifier.Purpose.MODEL_ADMISSION); var root=pair.get(0); var work=pair.get(1);
            eligible(root); requireLease(work,c.lease()); var run=lockRun(work,c.lease().run().runId());
            check(run.getState()==ExecutionState.RUNNING,"INVALID_TRANSITION");
            deadline(work);
            ModelPhase phase=work!=root?ModelPhase.EXPERT:root.getCollaborationStage()==CollaborationStage.PLANNING?ModelPhase.PLANNING:ModelPhase.SUMMARY;
            check(work==root
                    ? (phase==ModelPhase.PLANNING && root.getCollaborationStage()==CollaborationStage.PLANNING)
                        || (phase==ModelPhase.SUMMARY && root.getCollaborationStage()==CollaborationStage.SUMMARIZING)
                    : root.getState()==ExecutionState.WAITING_CHILDREN
                        && root.getCollaborationStage()==CollaborationStage.CONSULTING
                         && Objects.equals(work.getRootCancellationGeneration(),root.getCancellationGeneration()),"INVALID_MODEL_STAGE");
            var input=source(work,phase,null);
            check(c.budgetMode()==work.getBudgetMode(),"RELATION_MISMATCH");
            check(input.getId().equals(c.inputRef()) && input.getInputDigest().equals(c.inputDigest())
                    && input.getMaxOutputTokens()==c.maxOutputTokens()
                    && DefaultTeamExecutionService.validInputBudget(work,input,c.reservedTokens()),"RELATION_MISMATCH");
            check(em.createQuery("select count(c) from AiTeamCall c where c.workItemId=:w and c.callKind=:k and c.modelPhase=:p",Long.class)
                    .setParameter("w",work.getId()).setParameter("k",CallKind.MODEL).setParameter("p",phase).getSingleResult()==0,"PHASE_ALREADY_ADMITTED");
            long envelope=phase==ModelPhase.EXPERT?work.getParentReservedTokens():phase==ModelPhase.SUMMARY?summaryReservation(root):c.reservedTokens();
            boolean budgetRejected=(root.getBudgetMode()==TeamBudgetMode.STRICT && (hasOverReservation(root) || c.reservedTokens()>envelope))
                    || Math.addExact(root.getReservedModelCalls(),root.getConsumedModelCalls())>root.getMaxModelCalls()
                    || root.getCallsAdmittedTotal()>=root.getMaxCalls()
                    || (phase==ModelPhase.PLANNING && (Math.addExact(root.getReservedModelCalls(),root.getConsumedModelCalls())>=root.getMaxModelCalls()
                            || (root.getBudgetMode()==TeamBudgetMode.STRICT && c.reservedTokens()>remaining(root))))
                    || (work!=root && work.getCallsAdmittedTotal()>=work.getMaxCalls());
            if(budgetRejected) {
                check(em.createQuery("select count(c) from AiTeamCall c where c.sessionId=:s and c.runId=:r and c.callKind=:k",Long.class)
                        .setParameter("s",work.getSessionId()).setParameter("r",run.getId())
                        .setParameter("k",CallKind.MODEL).getSingleResult()==0,"PHASE_ALREADY_ADMITTED");
                rejectOverBudgetAdmission(root,work,run,phase);
                return null;
            }
            if(phase==ModelPhase.PLANNING) {
                root.setReservedModelCalls(Math.incrementExact(root.getReservedModelCalls()));
                root.setReservedTokens(Math.addExact(root.getReservedTokens(),c.reservedTokens()));
            } else {
                // Transfer precommitted envelope to the concrete Call; unused envelope is released once.
                root.setReservedTokens(Math.subtractExact(root.getReservedTokens(),Math.subtractExact(envelope,c.reservedTokens())));
                if(work!=root) { work.setReservedModelCalls(1L); work.setReservedTokens(c.reservedTokens()); }
            }
            root.setCallsAdmittedTotal(Math.incrementExact(root.getCallsAdmittedTotal())); root.setBudgetRevision(Math.incrementExact(root.getBudgetRevision()));
            if(work!=root) {
                work.setCallsAdmittedTotal(Math.incrementExact(work.getCallsAdmittedTotal()));
                check(work.getRootCancellationGeneration().equals(root.getCancellationGeneration()),"TREE_CANCELLED");
            }
            var call=new AiTeamCall(); call.setId(id()); call.setSessionId(work.getSessionId()); call.setTopicId(work.getTopicId());
            call.setBudgetMode(work.getBudgetMode());
            call.setWorkItemId(work.getId()); call.setRunId(run.getId()); call.setCallKind(CallKind.MODEL); call.setModelPhase(phase);
            call.setStatus(CallStatus.RUNNING); call.setScopeSnapshotId(work.getScopeSnapshotId()); call.setModelInputId(input.getId());
            call.setAdmissionFence(work.getFenceToken());
            // V8 reserves root authority columns for CONSULTATION. MODEL is fenced via work/root.
            call.setRootCancellationGeneration(null);
            call.setSpeakerParticipantId(input.getSpeakerParticipantId()); call.setSpeakerAgentIdentityId(input.getSpeakerAgentIdentityId());
            call.setRequesterParticipantId(work.getExecutionOwnerId()); call.setRequestDigest(input.getInputDigest());
            call.setReservationId(id()); call.setReservedModelCalls(1L); call.setReservedTokens(c.reservedTokens());
            call.setSettlementState(SettlementState.RESERVED); call.setUsageStatus(UsageStatus.UNKNOWN); call.setCreatedAt(now()); call.setStartedAt(now());
            if(phase==ModelPhase.EXPERT) { var q=consultation(work); call.setParentCallId(q.getId()); }
            bump(work); if(work!=root) bump(root); call=calls.saveAndFlush(call); events.append(work,run,call);
            return new ModelPermit(new CallRef(new RunRef(ref(work),run.getId()),call.getId()),
                    new Speaker(call.getSpeakerParticipantId(),call.getSpeakerAgentIdentityId()),
                    verifiedScope(work),
                    lease(work),call.getRevision(),new Reservation(call.getReservationId(),call.getReservedTokens(),work.getBudgetMode()),c.modelConfigurationRef(),input.getId(),input.getInputDigest(),
                    input.getMaxOutputTokens(),root.getDeadlineAt().toInstant(ZoneOffset.UTC),phase,input.getSourcePlanningCallId(),input.getSourceDecisionDigest(),root.getCancellationGeneration(),work.getBudgetMode());
        });
        if(permit==null) throw failure("BUDGET_EXHAUSTED");
        return permit;
    }

    private void rejectOverBudgetAdmission(AiTeamWorkItem root,AiTeamWorkItem work,AiTeamRun run,ModelPhase phase) {
        if(phase==ModelPhase.EXPERT) {
            var q=lockCall(work,run,consultation(work).getId());
            check(q.getStatus()==CallStatus.RUNNING,"INVALID_CONSULTATION_CALL");
            q.setStatus(CallStatus.FAILED); q.setErrorReason("BUDGET_EXHAUSTED");
            q.setSettlementState(SettlementState.SETTLED); q.setSettlementRevision(Math.incrementExact(q.getSettlementRevision()));
            q.setFinishedAt(now()); bump(q);
            releaseUnadmittedChild(root,work);
            finish(work,run,ExecutionOutcome.FAILED); bump(work); bump(root);
            events.append(work,run,q); events.append(root,null,null);
        } else if(phase==ModelPhase.SUMMARY) {
            root.setReservedTokens(Math.subtractExact(root.getReservedTokens(),summaryReservation(root)));
            root.setReservedModelCalls(Math.subtractExact(root.getReservedModelCalls(),1));
            root.setBudgetRevision(Math.incrementExact(root.getBudgetRevision()));
            finish(root,run,ExecutionOutcome.FAILED); bump(root); events.append(root,run,null);
        } else { check(phase==ModelPhase.PLANNING,"INVALID_MODEL_STAGE");
            finish(root,run,ExecutionOutcome.FAILED); bump(root); events.append(root,run,null); }
    }

    @Override public WorkView commitSummaryResult(CommitResult c) {
        return fresh(() -> {
            var root=lockRoot(c.call().run().work(),ResourceScopeVerifier.Purpose.RESULT_COMMIT); eligible(root); requireLease(root,c.lease());
            var fixedChildren=children(root);
            var run=lockRun(root,c.call().run().runId()); var call=lockCall(root,run,c.call().callId());
            check(root.getCollaborationStage()==CollaborationStage.SUMMARIZING && call.getModelPhase()==ModelPhase.SUMMARY
                    && call.getStatus()==CallStatus.RUNNING && call.getRevision()==c.expectedCallRevision()
                    && call.getAdmissionFence()==c.lease().fence(),"LEASE_LOST");
            var result=c.result(); boolean answered=result instanceof Answer || result instanceof AnswerUnknownUsage;
            String failureReason=DefaultTeamExecutionService.modelFailureReason(result);
            if(failureReason!=null) call.setErrorReason(failureReason);
            if(result instanceof Uncertain) { call.setStatus(CallStatus.UNKNOWN); call.setFinishedAt(now()); finish(root,run,ExecutionOutcome.UNKNOWN); }
            else {
                if(result instanceof Answer a) settleModel(root,root,call,new ReportedUsage(a.usage()));
                else if(result instanceof KnownFailure f) settleModel(root,root,call,new ReportedUsage(f.usage()));
                else if(result instanceof NotSentFailure) settleNotSent(root,root,call);
                else settleModel(root,root,call,new UnknownUsage());
                call.setStatus(answered?CallStatus.SUCCEEDED:CallStatus.FAILED); call.setFinishedAt(now()); calls.saveAndFlush(call);
                if(answered) {
                    String content=result instanceof Answer a?a.content():((AnswerUnknownUsage)result).content();
                    var message=transcript.append(new TeamTranscriptAppender.MessageAppend(new TeamTranscriptAppender.Target(root.getSessionId(),root.getTopicId()),
                            new TeamTranscriptAppender.AgentResult(content),new TeamTranscriptAppender.AgentRun(root.getId(),run.getId(),call.getId(),call.getAdmissionFence(),c.expectedCallRevision(),c.lease().ownerId()),List.of(),null));
                    call.setResultRefJson(encode(Map.of("messageId",message.messageId())));
                }
                boolean partial=fixedChildren.stream().anyMatch(w->w.getOutcome()!=ExecutionOutcome.COMPLETED);
                finish(root,run,answered?(partial?ExecutionOutcome.PARTIAL:ExecutionOutcome.COMPLETED):ExecutionOutcome.FAILED);
            }
            root.setCollaborationStage(CollaborationStage.FINISHED); bump(call); bump(root); events.append(root,run,call); return view(root);
        });
    }

    private List<AiTeamWorkItem> lockExecutionWork(WorkRef ref,ResourceScopeVerifier.Purpose purpose) {
        var probe=works.findBySessionIdAndId(ref.sessionId(),ref.workItemId()).orElseThrow(()->failure("WORK_ITEM_NOT_FOUND"));
        var root=lockRoot(new WorkRef(ref.sessionId(),ref.topicId(),probe.getRootWorkItemId()),purpose);
        var work=root.getId().equals(ref.workItemId())?root:lockChild(root,ref.workItemId());
        check(root.getState()!=ExecutionState.FINISHED && root.getState()!=ExecutionState.CANCELLING,"TREE_CANCELLED");
        return List.of(root,work);
    }

    private ModelScope verifiedScope(AiTeamWorkItem work) {
        return VerifiedScopeDocument.verify(work.getScopeSnapshotJson(),scopeExpected(work),scopeCodec).scope();
    }
    private void activate(AiTeamWorkItem work,AiTeamRun run,String worker,Duration duration) {
        check(duration.compareTo(Duration.ofMinutes(5))<=0 && !duration.isZero() && !duration.isNegative(),"INVALID_LEASE_DURATION");
        run.setState(ExecutionState.RUNNING); run.setStartedAt(now()); run.setRevision(Math.incrementExact(run.getRevision()));
        work.setState(ExecutionState.RUNNING); work.setLeaseOwnerId(worker); var expires=now().plus(duration);
        work.setLeaseExpiresAt(expires.isBefore(work.getDeadlineAt())?expires:work.getDeadlineAt());
        work.setFenceToken(Math.incrementExact(work.getFenceToken())); bump(work);
    }

    @Override public WorkView commitExpertResult(CommitExpertResult c) {
        try { return fresh(() -> {
            AiTeamWorkItem root=lockRoot(c.root(),ResourceScopeVerifier.Purpose.RESULT_COMMIT); eligible(root);
            check(root.getState()==ExecutionState.WAITING_CHILDREN && root.getCollaborationStage()==CollaborationStage.CONSULTING
                    && root.getCancellationGeneration()==c.rootGeneration(),"TREE_CANCELLED");
            AiTeamWorkItem child=lockChild(root,c.modelResult().call().run().work().workItemId());
            check(child.getChildSlot()==c.slot().childSlot(),"RELATION_MISMATCH"); requireLease(child,c.modelResult().lease());
            AiTeamRun run=lockRun(child,c.modelResult().call().run().runId());
            // Q is locked before the MODEL call by stable ID to preserve cross-worker ordering.
            AiTeamCall q=lockCall(child,run,c.consultationCallId());
            AiTeamCall model=lockCall(child,run,c.modelResult().call().callId());
            check(run.getState()==ExecutionState.RUNNING && Objects.equals(child.getActiveRunId(),run.getId()),"INVALID_TRANSITION");
            check(q.getCallKind()==CallKind.CONSULTATION && q.getStatus()==CallStatus.RUNNING
                    && q.getRootCancellationGeneration()==c.rootGeneration() && model.getModelPhase()==ModelPhase.EXPERT
                    && model.getStatus()==CallStatus.RUNNING && model.getRevision()==c.modelResult().expectedCallRevision()
                    && model.getAdmissionFence()==child.getFenceToken(),"INVALID_EXPERT_CALL");
            check(Objects.equals(q.getRootAdmissionFence(),c.rootAdmission().fence())
                    && Objects.equals(q.getRootCancellationGeneration(),c.rootAdmission().cancellationGeneration()),"ROOT_ADMISSION_MISMATCH");
            AiTeamCall sourcePlanning=calls.findBySessionIdAndId(root.getSessionId(),child.getSourcePlanningCallId())
                    .orElseThrow(()->failure("CALL_NOT_FOUND"));
            check(sourcePlanning.getRunId().equals(c.rootAdmission().planningRun().runId())
                    && sourcePlanning.getWorkItemId().equals(root.getId())
                    && sourcePlanning.getAdmissionFence()==c.rootAdmission().fence(),"ROOT_ADMISSION_MISMATCH");
            AiTeamModelInput input=source(child,ModelPhase.EXPERT,c.source());
            check(Objects.equals(input.getId(),model.getModelInputId()) && Objects.equals(input.getConsultationCallId(),q.getId()),"RELATION_MISMATCH");
            ModelResult result=c.modelResult().result(); boolean answered=result instanceof Answer || result instanceof AnswerUnknownUsage;
            String failureReason=DefaultTeamExecutionService.modelFailureReason(result);
            if(failureReason!=null) { model.setErrorReason(failureReason); q.setErrorReason(failureReason); }
            if(result instanceof Uncertain) {
                model.setStatus(CallStatus.UNKNOWN); model.setFinishedAt(now());
                q.setStatus(CallStatus.UNKNOWN); q.setFinishedAt(now());
                finish(child,run,ExecutionOutcome.UNKNOWN);
            } else {
                if(result instanceof Answer a) settleModel(root,child,model,new ReportedUsage(a.usage()));
                else if(result instanceof AnswerUnknownUsage) settleModel(root,child,model,new UnknownUsage());
                else if(result instanceof KnownFailure f) settleModel(root,child,model,new ReportedUsage(f.usage()));
                else settleNotSent(root,child,model);
                model.setStatus(answered?CallStatus.SUCCEEDED:CallStatus.FAILED); model.setFinishedAt(now()); calls.saveAndFlush(model);
                if(answered) {
                    String content=result instanceof Answer a?a.content():((AnswerUnknownUsage)result).content();
                    String request=requestMessage(q);
                    String reply=consultationTranscript.appendReply(new TeamConsultationPorts.ConsultationReply(c.modelResult().call(),q.getId(),request,content,
                            c.modelResult().expectedCallRevision(),c.rootAdmission(),c.modelResult().lease()));
                    model.setResultRefJson(encode(Map.of("messageId",reply))); q.setResultRefJson(encode(Map.of("replyMessageId",reply)));
                }
                q.setStatus(answered?CallStatus.SUCCEEDED:CallStatus.FAILED); q.setSettlementState(SettlementState.SETTLED);
                q.setSettlementRevision(Math.incrementExact(q.getSettlementRevision())); q.setFinishedAt(now());
                finish(child,run,answered?ExecutionOutcome.COMPLETED:ExecutionOutcome.FAILED);
                if(model.getSettlementState()==SettlementState.SETTLED) settleChildEnvelope(root,child);
            }
            bump(model); bump(q); bump(child); bump(root); events.append(child,run,model); events.append(root,null,null);
            return view(child);
        }); } catch (RuntimeException failure) {
            LOG.warn("TEAM_EXPERT_COMMIT_FAILED category={} type={}", safeFailure(failure), failure.getClass().getSimpleName());
            throw failure;
        }
    }

    private static String safeFailure(RuntimeException failure) {
        if (!(failure instanceof TeamFailure)) return "OTHER";
        return switch (failure.getMessage()) {
            case "BUDGET_EXHAUSTED", "LEASE_LOST", "REVISION_CONFLICT", "TREE_CANCELLED",
                    "RELATION_MISMATCH", "INVALID_EXPERT_CALL", "ROOT_ADMISSION_MISMATCH" -> failure.getMessage();
            default -> "OTHER";
        };
    }

    @Override public AdvanceResult advanceRoot(AdvanceRoot c) {
        return fresh(() -> {
            AiTeamWorkItem root=lockRoot(c.root(),ResourceScopeVerifier.Purpose.MODEL_ADMISSION);
            List<AiTeamWorkItem> children=children(root); check(children.size()==2,"INVALID_EXPERT_SLOTS");
            AiTeamCall planning=planning(root,children);
            check(c.initialDecisionDigest().equals(planning.getDecisionDigest()),"DECISION_CONFLICT");
            var existing=inputs.findBySessionIdAndWorkItemIdAndModelPhase(root.getSessionId(),root.getId(),ModelPhase.SUMMARY);
            check(root.getCancellationGeneration()==c.expectedRootGeneration(),"TREE_CANCELLED");
            if(existing.isPresent()) return new AdvanceResult(AdvanceStatus.ALREADY_ADVANCED,view(root),
                    new StageSource(ModelPhase.SUMMARY,existing.get().getId(),planning.getId(),planning.getDecisionDigest()),evidence(children));
            eligible(root); check(root.getRevision()==c.expectedRootRevision() && root.getCancellationGeneration()==c.expectedRootGeneration()
                    && root.getState()==ExecutionState.WAITING_CHILDREN && root.getCollaborationStage()==CollaborationStage.CONSULTING
                    && root.getActiveRunId()==null && root.getLeaseOwnerId()==null && root.getLeaseExpiresAt()==null,"REVISION_CONFLICT");
            if(children.stream().anyMatch(w->w.getState()!=ExecutionState.FINISHED))
                return new AdvanceResult(AdvanceStatus.WAITING,view(root),null,List.of());
            List<ExpertEvidence> evidence=evidence(children);
            var base=inputs.findBySessionIdAndWorkItemIdAndModelPhase(root.getSessionId(),root.getId(),ModelPhase.PLANNING).orElseThrow(()->failure("INPUT_NOT_FOUND"));
            // Capture while still WAITING_CHILDREN/CONSULTING at the original command revision.
            // Input guard must reject creating a new summary after DIRECT/FINISHED or QUEUED.
            String summary=inputWriter.createSummaryInput(new TeamConsultationPorts.SummaryInput(ref(root),planning.getDecisionDigest(),
                    evidence.get(0),evidence.get(1),new StageSource(ModelPhase.PLANNING,base.getId(),null,null),
                    new CallRef(new RunRef(c.root(),planning.getRunId()),planning.getId()),
                    new TeamConsultationPorts.RootAdvanceGuard(c.root(),c.expectedRootRevision(),c.expectedRootGeneration())));
            StageSource source=new StageSource(ModelPhase.SUMMARY,summary,planning.getId(),planning.getDecisionDigest()); source(root,ModelPhase.SUMMARY,source);
            root.setState(ExecutionState.QUEUED); root.setCollaborationStage(CollaborationStage.SUMMARIZING);
            root.setActiveRunId(null); clearLease(root); bump(root); events.append(root,null,null);
            return new AdvanceResult(AdvanceStatus.SUMMARY_QUEUED,view(root),source,evidence);
        });
    }

    @Override public WorkView cancelTree(CancelTree c) {
        return fresh(() -> {
            users.requireActive(Long.parseLong(c.authority().initiator().userId()));
            AiTeamWorkItem root=lockRoot(c.root());
            check(root.getRevision()==c.expectedRootRevision() && root.getCancellationGeneration()==c.expectedRootGeneration(),"REVISION_CONFLICT");
            if(root.getState()==ExecutionState.FINISHED) return view(root);
            return terminateTree(root,new UserLifecycleActor(Long.parseLong(c.authority().initiator().userId())),ExecutionOutcome.CANCELLED);
        });
    }

    @Override public WorkView expireOrCancel(SystemExpiration c) {
        return fresh(() -> {
            var root=lockRoot(c.root());
            check(root.getRevision()==c.expectedRootRevision()
                    && root.getCancellationGeneration()==c.expectedCancellationGeneration(),"REVISION_CONFLICT");
            if(root.getState()==ExecutionState.FINISHED) return view(root);
            // Lock all children before any run/call. Never accept an old, renewed lease as proof.
            var lockedChildren=children(root);
            if(c.reason()==ExpirationReason.DEADLINE_EXCEEDED) check(!root.getDeadlineAt().isAfter(now()),"EXPIRATION_NOT_PROVEN");
            else {
                Lease proof=c.expiredLease();
                check(proof.run().work().sessionId().equals(root.getSessionId())
                        && proof.run().work().topicId().equals(root.getTopicId()),"RELATION_MISMATCH");
                var target=root.getId().equals(proof.run().work().workItemId())?root:lockedChildren.stream()
                        .filter(w->w.getId().equals(proof.run().work().workItemId())).findFirst().orElseThrow(()->failure("RELATION_MISMATCH"));
                check(target.getState()==ExecutionState.RUNNING && Objects.equals(target.getActiveRunId(),proof.run().runId())
                        && Objects.equals(target.getLeaseOwnerId(),proof.ownerId()) && target.getFenceToken()==proof.fence()
                        && target.getRevision()==proof.workRevision() && target.getLeaseExpiresAt()!=null
                        && target.getLeaseExpiresAt().toInstant(ZoneOffset.UTC).equals(proof.expiresAt())
                        && !target.getLeaseExpiresAt().isAfter(now()),"EXPIRATION_NOT_PROVEN");
                check(lockRun(target,proof.run().runId()).getState()==ExecutionState.RUNNING,"EXPIRATION_NOT_PROVEN");
            }
            return terminateTree(root,new SystemLifecycleActor(),ExecutionOutcome.FAILED);
        });
    }

    @Override public WorkView reconcileUsage(ReconcileConsultationUsage c) {
        return fresh(() -> {
            var ref=c.modelCall();
            var probe=works.findBySessionIdAndId(ref.run().work().sessionId(),ref.run().work().workItemId())
                    .orElseThrow(()->failure("WORK_ITEM_NOT_FOUND"));
            var root=lockRoot(new WorkRef(ref.run().work().sessionId(),ref.run().work().topicId(),probe.getRootWorkItemId()));
            // Accounting survives cancellation: historical parent relation, not current cancel baseline.
            var work=root;
            if(!root.getId().equals(probe.getId())) {
                work=works.findBySessionIdAndIdForUpdate(root.getSessionId(),probe.getId()).orElseThrow(()->failure("WORK_ITEM_NOT_FOUND"));
                check(root.getId().equals(work.getParentWorkItemId()) && root.getId().equals(work.getRootWorkItemId())
                        && root.getTopicId().equals(work.getTopicId()),"RELATION_MISMATCH");
            }
            var run=lockRun(work,ref.run().runId()); var call=lockCall(work,run,ref.callId());
            check(call.getCallKind()==CallKind.MODEL && call.getModelPhase()!=ModelPhase.SINGLE
                    && (call.getStatus()==CallStatus.SUCCEEDED || call.getStatus()==CallStatus.FAILED)
                    && call.getSettlementState()==SettlementState.RESERVED && call.getUsageStatus()==UsageStatus.UNKNOWN
                    && call.getSettledModelCalls()==1L && call.getSettledTokens()==0L
                    && call.getRevision()==c.expectedCallRevision() && call.getUsageRevision()==c.expectedUsageRevision()
                    && call.getSettlementRevision()==c.expectedSettlementRevision(),"REVISION_CONFLICT");
            long tokens=Math.addExact(c.usage().inputTokens(),c.usage().outputTokens());
            for(var owner:root==work?List.of(root):List.of(root,work)) {
                check(owner.getReservedTokens()>=call.getReservedTokens(),"INVALID_SETTLEMENT");
                owner.setReservedTokens(Math.subtractExact(owner.getReservedTokens(),call.getReservedTokens()));
                owner.setConsumedTokens(Math.addExact(owner.getConsumedTokens(),tokens));
                owner.setBudgetRevision(Math.incrementExact(owner.getBudgetRevision())); bump(owner);
            }
            call.setSettledTokens(tokens); call.setUsageStatus(UsageStatus.REPORTED); call.setUsageJson(encode(c.usage()));
            markOverReservation(work,call,tokens);
            call.setSettlementState(SettlementState.SETTLED); call.setSettlementRevision(Math.incrementExact(call.getSettlementRevision()));
            call.setUsageRevision(Math.incrementExact(call.getUsageRevision())); bump(call);
            if(work!=root) settleChildEnvelope(root,work);
            events.append(work,run,call,new SystemLifecycleActor());
            if(work!=root) events.append(root,null,null,new SystemLifecycleActor());
            return view(work);
        });
    }

    private WorkView terminateTree(AiTeamWorkItem root,LifecycleActor actor,ExecutionOutcome knownOutcome) {
            var children=children(root);
            long summaryEnvelope=0;
            boolean releaseSummary=false;
            if(root.getCollaborationStage()==CollaborationStage.CONSULTING
                    || root.getCollaborationStage()==CollaborationStage.SUMMARIZING) {
                // The reservation belongs to the planning decision until an actual SUMMARY Call
                // consumes it, including both queued and claimed-but-not-admitted C3 windows.
                long admitted=em.createQuery("select count(c) from AiTeamCall c where c.sessionId=:s and c.workItemId=:w and c.callKind=:k and c.modelPhase=:p",Long.class)
                        .setParameter("s",root.getSessionId()).setParameter("w",root.getId())
                        .setParameter("k",CallKind.MODEL).setParameter("p",ModelPhase.SUMMARY).getSingleResult();
                if(admitted==0) { summaryEnvelope=summaryReservation(root); releaseSummary=true; }
            }
            List<AiTeamWorkItem> tree=new ArrayList<>(); tree.add(root); tree.addAll(children);
            Map<String,AiTeamRun> activeRuns=new HashMap<>();
            Map<String,List<AiTeamCall>> activeCalls=new HashMap<>();
            boolean treeUncertain=children.stream().anyMatch(w->w.getOutcome()==ExecutionOutcome.UNKNOWN);
            // Capture the entire tree's provider uncertainty BEFORE assigning any terminal outcome
            // or publishing an event. Q itself is never provider-submission evidence.
            for(var work:tree) {
                if(work.getState()==ExecutionState.FINISHED || work.getActiveRunId()==null) continue;
                var run=lockRun(work,work.getActiveRunId()); activeRuns.put(work.getId(),run);
                List<AiTeamCall> locked=new ArrayList<>();
                for(var candidate:calls.findBySessionIdAndRunIdOrderByCreatedAtAscIdAsc(work.getSessionId(),run.getId())) {
                    var call=lockCall(work,run,candidate.getId()); locked.add(call);
                    if(call.getCallKind()==CallKind.MODEL && (call.getStatus()==CallStatus.RUNNING || call.getStatus()==CallStatus.UNKNOWN)) treeUncertain=true;
                }
                activeCalls.put(work.getId(),locked);
            }
            root.setCancellationGeneration(Math.incrementExact(root.getCancellationGeneration()));
            List<AiTeamWorkItem> changed=new ArrayList<>();
            Map<String,List<AiTeamCall>> changedCalls=new HashMap<>();
            if(releaseSummary) {
                root.setReservedTokens(Math.subtractExact(root.getReservedTokens(),summaryEnvelope));
                root.setReservedModelCalls(Math.subtractExact(root.getReservedModelCalls(),1));
                root.setBudgetRevision(Math.incrementExact(root.getBudgetRevision()));
            }
            for(var work:tree) {
                if(work.getState()==ExecutionState.FINISHED) continue;
                changed.add(work);
                work.setFenceToken(Math.incrementExact(work.getFenceToken()));
                AiTeamRun run=activeRuns.get(work.getId());
                boolean uncertain=false;
                boolean modelAdmitted=false;
                if(run!=null) {
                    var current=activeCalls.get(work.getId());
                    // Q is a relationship, never evidence of provider submission.
                    for(var candidate:current) {
                        var call=candidate;
                        if(call.getCallKind()!=CallKind.MODEL) continue;
                        modelAdmitted=true;
                        if(call.getStatus()==CallStatus.RUNNING || call.getStatus()==CallStatus.UNKNOWN) {
                            if(call.getStatus()==CallStatus.RUNNING) {
                                call.setStatus(CallStatus.UNKNOWN); call.setFinishedAt(now()); bump(call);
                                changedCalls.computeIfAbsent(work.getId(),ignored->new ArrayList<>()).add(call);
                            }
                            uncertain=true;
                        }
                    }
                    for(var candidate:current) {
                        var q=candidate;
                        if(q.getCallKind()==CallKind.CONSULTATION && (q.getStatus()==CallStatus.RUNNING || q.getStatus()==CallStatus.QUEUED)) {
                            q.setStatus(CallStatus.CANCELLED); q.setSettlementState(SettlementState.SETTLED);
                            q.setErrorReason(knownOutcome==ExecutionOutcome.CANCELLED?"CANCEL_REQUESTED":"DEADLINE_EXCEEDED");
                            q.setSettlementRevision(Math.incrementExact(q.getSettlementRevision())); q.setFinishedAt(now()); bump(q);
                            changedCalls.computeIfAbsent(work.getId(),ignored->new ArrayList<>()).add(q);
                        }
                    }
                }
                if(work!=root && !modelAdmitted) releaseUnadmittedChild(root,work);
                finish(work,run,work==root?(treeUncertain?ExecutionOutcome.UNKNOWN:knownOutcome)
                        :uncertain?ExecutionOutcome.UNKNOWN:ExecutionOutcome.CANCELLED);
                work.setCollaborationStage(CollaborationStage.FINISHED); bump(work);
            }
            // All final ledger facts and budget releases precede the authoritative event snapshots.
            for(var work:changed) {
                var callChanges=changedCalls.getOrDefault(work.getId(),List.of());
                // Existing bridge includes work/run snapshots with each call.changed. Emit a
                // work-only snapshot only when this work had no Call transition to publish.
                if(callChanges.isEmpty()) events.append(work,activeRuns.get(work.getId()),null,actor);
                else for(var call:callChanges) events.append(work,activeRuns.get(work.getId()),call,actor);
            }
            return view(root);
    }

    private DecisionResult persistedDecision(AiTeamWorkItem root,AiTeamRun run,AiTeamCall call,Decision decision) {
        if(decision instanceof Direct) return new DirectResult(view(root),jsonField(call.getResultRefJson(),"messageId"),call.getDecisionDigest());
        if("BUDGET_EXHAUSTED".equals(optionalJsonField(call.getResultRefJson(),"planningFailure")))
            return new PlanningFailureResult(view(root),"BUDGET_EXHAUSTED");
        var children=children(root); check(children.size()==2,"INVALID_EXPERT_SLOTS");
        return new ConsultationBatch(view(root),call.getDecisionDigest(),slotRefs(children.get(0),ExpertSlot.RESOURCE),slotRefs(children.get(1),ExpertSlot.SAFETY));
    }
    private SlotRefs slotRefs(AiTeamWorkItem child,ExpertSlot slot) {
        var q=consultation(child); var input=source(child,ModelPhase.EXPERT,null);
        return new SlotRefs(slot,ref(child),q.getRunId(),q.getId(),requestMessage(q),input.getId());
    }
    private AiTeamCall consultation(AiTeamWorkItem child) {
        var result=em.createQuery("select c from AiTeamCall c where c.sessionId=:s and c.workItemId=:w and c.callKind=:kind",AiTeamCall.class)
                .setParameter("s",child.getSessionId()).setParameter("w",child.getId()).setParameter("kind",CallKind.CONSULTATION).setMaxResults(2).getResultList();
        check(result.size()==1,"INVALID_CONSULTATION_CALL"); return result.get(0);
    }
    private List<ExpertEvidence> evidence(List<AiTeamWorkItem> children) {
        List<ExpertEvidence> result=new ArrayList<>();
        for(var child:children) {
            var q=consultation(child); String reply=null; MissingReason missing=null;
            if(q.getStatus()==CallStatus.SUCCEEDED) reply=jsonField(q.getResultRefJson(),"replyMessageId");
            else if(child.getOutcome()==ExecutionOutcome.UNKNOWN) missing=MissingReason.REMOTE_UNKNOWN;
            else if(child.getOutcome()==ExecutionOutcome.CANCELLED) missing=MissingReason.CANCELLED;
            else missing=MissingReason.FAILED;
            result.add(new ExpertEvidence(child.getChildSlot()==1?ExpertSlot.RESOURCE:ExpertSlot.SAFETY,q.getId(),reply,missing));
        }
        return result;
    }
    private AiTeamCall planning(AiTeamWorkItem root,List<AiTeamWorkItem> children) {
        check(children.get(0).getSourcePlanningCallId().equals(children.get(1).getSourcePlanningCallId()),"RELATION_MISMATCH");
        var call=calls.findBySessionIdAndIdForUpdate(root.getSessionId(),children.get(0).getSourcePlanningCallId()).orElseThrow(()->failure("CALL_NOT_FOUND"));
        check(call.getWorkItemId().equals(root.getId()) && call.getModelPhase()==ModelPhase.PLANNING,"RELATION_MISMATCH"); return call;
    }
    private AiTeamWorkItem lockRoot(WorkRef r) { return lockRoot(r,null); }
    private AiTeamWorkItem lockRoot(WorkRef r,ResourceScopeVerifier.Purpose purpose) {
        var session=sessions.findByIdForUpdate(r.sessionId()).orElseThrow(()->failure("SESSION_NOT_FOUND"));
        var topic=em.find(AiTeamTopic.class,r.topicId(),LockModeType.PESSIMISTIC_WRITE);
        check(session.getRuntimeMode()==RuntimeMode.CONSULTATION_V1
                && topic!=null && r.sessionId().equals(topic.getSessionId()),"CONSULTATION_UNAVAILABLE");
        var probe=works.findBySessionIdAndId(r.sessionId(),r.workItemId()).orElseThrow(()->failure("WORK_ITEM_NOT_FOUND"));
        var rootProbe=probe.getParentWorkItemId()==null?probe:
                works.findBySessionIdAndId(r.sessionId(),probe.getRootWorkItemId()).orElseThrow(()->failure("WORK_ITEM_NOT_FOUND"));
        if (rootProbe.getBindingResourceAgentId()!=null) {
            var scope=(BoundReadScope)VerifiedScopeDocument.verify(rootProbe.getScopeSnapshotJson(),scopeExpected(rootProbe),scopeCodec).scope();
            if (purpose!=null) {
                var proof=resourceVerifier.lockAndVerify(scope,purpose);
                check(proof!=null && scope.equals(proof.verifiedScope()),"BOUND_SCOPE_STALE");
            }
        }
        var root=works.findBySessionIdAndIdForUpdate(r.sessionId(),rootProbe.getId()).orElseThrow(()->failure("WORK_ITEM_NOT_FOUND"));
        check(root.getId().equals(root.getRootWorkItemId()) && root.getParentWorkItemId()==null
                && root.getTopicId().equals(r.topicId()) && root.getExecutionPlan()==ExecutionPlan.ONE_ROUND_TWO_EXPERTS,"RELATION_MISMATCH");
        if (root.getBindingResourceAgentId() != null) {
            var scope=(BoundReadScope)VerifiedScopeDocument.verify(root.getScopeSnapshotJson(),scopeExpected(root),scopeCodec).scope();
            check(Objects.equals(session.getResourceAgentId(), root.getBindingResourceAgentId())
                    && Objects.equals(root.getInitiatorUserId(), Long.valueOf(scope.initiator().userId()))
                    && Objects.equals(root.getScopeMembershipRevision(), scope.membershipRevision()),"BOUND_SCOPE_RELATION_MISMATCH");
        } else check(session.getResourceAgentId()==null,"CONSULTATION_UNAVAILABLE");
        return root;
    }
    private ModelScopeCodec.Expected scopeExpected(AiTeamWorkItem work) {
        try {
            var node=json.readTree(work.getScopeSnapshotJson());
            Initiator initiator;
            if (work.getBindingResourceAgentId()==null) {
                initiator=json.treeToValue(node.get("initiator"),Initiator.class);
            } else {
                var auth=node.path("snapshot").path("authorizationScope");
                initiator=new Initiator(Long.toString(auth.path("userId").longValue()),auth.path("sourceIp").textValue());
            }
            return new ModelScopeCodec.Expected(work.getScopeSnapshotId(),work.getScopeSchemaVersion(),work.getScopeDigest(),
                    work.getScopeCapturedAt().toInstant(ZoneOffset.UTC),work.getSessionId(),initiator,work.getBindingResourceAgentId());
        } catch(Exception invalid) { throw failure("RELATION_MISMATCH"); }
    }
    private AiTeamWorkItem lockChild(AiTeamWorkItem root,String id) {
        var child=works.findBySessionIdAndIdForUpdate(root.getSessionId(),id).orElseThrow(()->failure("WORK_ITEM_NOT_FOUND"));
        check(root.getId().equals(child.getParentWorkItemId()) && root.getId().equals(child.getRootWorkItemId())
                && root.getTopicId().equals(child.getTopicId()) && child.getBudgetMode()==root.getBudgetMode(),"RELATION_MISMATCH");
        if(root.getBindingResourceAgentId()==null) check(Integer.valueOf(1).equals(child.getScopeSchemaVersion())
                && Objects.equals(root.getScopeDigest(),child.getScopeDigest())
                && root.getScopeDigest()!=null && Objects.equals(root.getScopeSnapshotId(),child.getParentScopeSnapshotId())
                && root.getScopeSnapshotId()!=null,"BOUND_SCOPE_RELATION_MISMATCH");
        else {
            var parent=VerifiedScopeDocument.verify(root.getScopeSnapshotJson(),scopeExpected(root),scopeCodec).scope();
            var inherited=VerifiedScopeDocument.verify(child.getScopeSnapshotJson(),scopeExpected(child),scopeCodec).scope();
            check(Integer.valueOf(2).equals(child.getScopeSchemaVersion())
                    && Objects.equals(child.getBindingResourceAgentId(),root.getBindingResourceAgentId())
                    && Objects.equals(child.getScopeMembershipRevision(),root.getScopeMembershipRevision())
                    && Objects.equals(child.getParentScopeSnapshotId(),root.getScopeSnapshotId())
                    && Objects.equals(child.getScopeDigest(),root.getScopeDigest())
                    && Objects.equals(child.getScopeCapturedAt(),root.getScopeCapturedAt())
                    && Objects.equals(child.getInitiatorUserId(),root.getInitiatorUserId())
                    && inherited instanceof BoundReadScope && parent instanceof BoundReadScope
                    && ((BoundReadScope)inherited).capture().equals(((BoundReadScope)parent).capture())
                    && ((BoundReadScope)inherited).hosts().equals(((BoundReadScope)parent).hosts()),"BOUND_SCOPE_RELATION_MISMATCH");
        }
        return child;
    }
    private List<AiTeamWorkItem> children(AiTeamWorkItem root) {
        var rows=em.createQuery("select w from AiTeamWorkItem w where w.sessionId=:s and w.parentWorkItemId=:p order by w.id",AiTeamWorkItem.class)
                .setParameter("s",root.getSessionId()).setParameter("p",root.getId()).setMaxResults(3).getResultList();
        List<AiTeamWorkItem> locked=new ArrayList<>(); for(var row:rows) locked.add(lockChild(root,row.getId()));
        locked.sort(Comparator.comparing(AiTeamWorkItem::getChildSlot)); return locked;
    }
    private AiTeamRun lockRun(AiTeamWorkItem w,String id) {
        var r=runs.findBySessionIdAndIdForUpdate(w.getSessionId(),id).orElseThrow(()->failure("RUN_NOT_FOUND"));
        check(w.getId().equals(r.getWorkItemId()) && w.getTopicId().equals(r.getTopicId()),"RELATION_MISMATCH"); return r;
    }
    private AiTeamCall lockCall(AiTeamWorkItem w,AiTeamRun r,String id) {
        var c=calls.findBySessionIdAndIdForUpdate(w.getSessionId(),id).orElseThrow(()->failure("CALL_NOT_FOUND"));
        check(w.getId().equals(c.getWorkItemId()) && r.getId().equals(c.getRunId()) && w.getTopicId().equals(c.getTopicId())
                && c.getBudgetMode()==w.getBudgetMode(),"RELATION_MISMATCH"); return c;
    }
    private AiTeamModelInput source(AiTeamWorkItem w,ModelPhase phase,StageSource expected) {
        var input=inputs.findBySessionIdAndWorkItemIdAndModelPhase(w.getSessionId(),w.getId(),phase).orElseThrow(()->failure("INPUT_NOT_FOUND"));
        check(input.getBudgetMode()==w.getBudgetMode(),"RELATION_MISMATCH");
        if(expected!=null) check(input.getId().equals(expected.inputSnapshotId()) && phase==expected.phase()
                && Objects.equals(input.getSourcePlanningCallId(),expected.sourcePlanningCallId())
                && Objects.equals(input.getSourceDecisionDigest(),expected.sourceDecisionDigest()),"RELATION_MISMATCH");
        return input;
    }
    private void eligible(AiTeamWorkItem root) {
        policy.requireEligible(ref(root),root.getInitiatorUserId()); users.requireActive(root.getInitiatorUserId());
        var session=em.find(AiChatSession.class,root.getSessionId()); var topic=em.find(AiTeamTopic.class,root.getTopicId());
        check(session!=null && session.getArchivedAt()==null && topic!=null && topic.getState()==TopicState.OPEN,"CONSULTATION_UNAVAILABLE");
        check(root.getDeadlineAt().isAfter(now()),"DEADLINE_EXCEEDED");
    }
    private void deadline(AiTeamWorkItem work) { check(work.getDeadlineAt().isAfter(now()),"DEADLINE_EXCEEDED"); }
    private void requireLease(AiTeamWorkItem w,Lease lease) {
        check(w.getState()==ExecutionState.RUNNING && Objects.equals(w.getActiveRunId(),lease.run().runId())
                && Objects.equals(w.getLeaseOwnerId(),lease.ownerId()) && w.getFenceToken()==lease.fence()
                && w.getRevision()==lease.workRevision() && w.getLeaseExpiresAt()!=null && w.getLeaseExpiresAt().isAfter(now()),"LEASE_LOST");
    }
    private void settleModel(AiTeamWorkItem root,AiTeamWorkItem work,AiTeamCall call,DecisionUsage usage) {
        check(call.getSettlementState()==SettlementState.RESERVED && call.getSettledModelCalls()==0,"INVALID_SETTLEMENT");
        for(var w:root==work?List.of(root):List.of(root,work)) {
            w.setReservedModelCalls(Math.subtractExact(w.getReservedModelCalls(),1));
            w.setConsumedModelCalls(Math.incrementExact(w.getConsumedModelCalls())); w.setBudgetRevision(Math.incrementExact(w.getBudgetRevision()));
        }
        call.setSettledModelCalls(1L); call.setSettlementRevision(Math.incrementExact(call.getSettlementRevision()));
        if(usage instanceof ReportedUsage reported) {
            long tokens=Math.addExact(reported.usage().inputTokens(),reported.usage().outputTokens());
            for(var w:root==work?List.of(root):List.of(root,work)) {
                w.setReservedTokens(Math.subtractExact(w.getReservedTokens(),call.getReservedTokens()));
                w.setConsumedTokens(Math.addExact(w.getConsumedTokens(),tokens));
            }
            call.setSettledTokens(tokens); call.setUsageStatus(UsageStatus.REPORTED); call.setUsageJson(encode(reported.usage()));
            markOverReservation(work,call,tokens);
            call.setUsageRevision(Math.incrementExact(call.getUsageRevision())); call.setSettlementState(SettlementState.SETTLED);
        } else { call.setUsageStatus(UsageStatus.UNKNOWN); call.setUsageJson(encode(Map.of("status","UNKNOWN"))); }
    }
    private void markOverReservation(AiTeamWorkItem work,AiTeamCall call,long tokens) {
        if(work.getBudgetMode()==TeamBudgetMode.STRICT && tokens>call.getReservedTokens() && call.getErrorReason()==null) call.setErrorReason("USAGE_EXCEEDS_RESERVATION");
    }
    private boolean hasOverReservation(AiTeamWorkItem root) {
        return em.createQuery("select count(c) from AiTeamCall c, AiTeamWorkItem w where c.sessionId=:s and w.sessionId=:s and c.workItemId=w.id and w.rootWorkItemId=:root and c.callKind=:kind and c.settledTokens>c.reservedTokens",Long.class)
                .setParameter("s",root.getSessionId()).setParameter("root",root.getId())
                .setParameter("kind",CallKind.MODEL).getSingleResult()>0;
    }
    private void settleNotSent(AiTeamWorkItem root,AiTeamWorkItem child,AiTeamCall call) {
        settleModel(root,child,call,new UnknownUsage());
        for(var w:root==child?List.of(root):List.of(root,child)) w.setReservedTokens(Math.subtractExact(w.getReservedTokens(),call.getReservedTokens()));
        call.setUsageStatus(UsageStatus.NOT_SENT); call.setUsageJson(encode(Map.of("status","NOT_SENT"))); call.setSettlementState(SettlementState.SETTLED);
    }
    private void settleChildEnvelope(AiTeamWorkItem root,AiTeamWorkItem child) {
        if(child.getReservedTokens()==0 && child.getReservedModelCalls()==0 && child.getParentSettlementState()==SettlementState.RESERVED) {
            child.setParentSettlementState(SettlementState.SETTLED); child.setParentSettlementRevision(Math.incrementExact(child.getParentSettlementRevision()));
        }
    }
    private void releaseUnadmittedChild(AiTeamWorkItem root,AiTeamWorkItem child) {
        check(child.getParentSettlementState()==SettlementState.RESERVED && child.getParentSettlementRevision()==0L,"INVALID_SETTLEMENT");
        root.setReservedTokens(Math.subtractExact(root.getReservedTokens(),child.getParentReservedTokens()));
        root.setReservedModelCalls(Math.subtractExact(root.getReservedModelCalls(),child.getParentReservedModelCalls()));
        root.setBudgetRevision(Math.incrementExact(root.getBudgetRevision()));
        child.setParentSettlementState(SettlementState.SETTLED); child.setParentSettlementRevision(1L);
    }
    private AiTeamRun newRun(AiTeamWorkItem w,ExecutionState state,int attempt) {
        var r=new AiTeamRun(); r.setId(id()); r.setSessionId(w.getSessionId()); r.setTopicId(w.getTopicId()); r.setWorkItemId(w.getId());
        r.setAttempt(attempt); r.setState(state); r.setCreatedAt(now()); return runs.saveAndFlush(r);
    }
    private String requestMessage(AiTeamCall q) {
        var ids=em.createQuery("select m.id from AiChatMessage m where m.sessionId=:s and m.consultationCallId=:q and m.kind=:kind",Long.class)
                .setParameter("s",q.getSessionId()).setParameter("q",q.getId()).setParameter("kind",MessageKind.CONSULTATION_REQUEST).setMaxResults(2).getResultList();
        check(ids.size()==1,"CONSULTATION_REQUEST_NOT_FOUND"); return ids.get(0).toString();
    }
    private void finish(AiTeamWorkItem w,AiTeamRun r,ExecutionOutcome outcome) {
        w.setState(ExecutionState.FINISHED); w.setOutcome(outcome);
        w.setCollaborationStage(CollaborationStage.FINISHED);
        clearLease(w); if(r!=null) finishRun(r,outcome);
    }
    private void finishRun(AiTeamRun r,ExecutionOutcome outcome) { r.setState(ExecutionState.FINISHED); r.setOutcome(outcome); r.setFinishedAt(now()); r.setRevision(Math.incrementExact(r.getRevision())); }
    private void clearLease(AiTeamWorkItem w) { w.setLeaseOwnerId(null); w.setLeaseExpiresAt(null); }
    private WorkView view(AiTeamWorkItem w) {
        var pending=em.createQuery("select c.id from AiTeamCall c where c.sessionId=:s and c.workItemId=:w and c.status=:status",String.class)
                .setParameter("s",w.getSessionId()).setParameter("w",w.getId()).setParameter("status",CallStatus.UNKNOWN)
                .setMaxResults(5).getResultList();
        return new WorkView(ref(w),w.getState(),w.getOutcome(),w.getRevision(),w.getActiveRunId(),pending);
    }
    private WorkRef ref(AiTeamWorkItem w) { return new WorkRef(w.getSessionId(),w.getTopicId(),w.getId()); }
    private Lease lease(AiTeamWorkItem w) { return new Lease(new RunRef(ref(w),w.getActiveRunId()),w.getLeaseOwnerId(),w.getFenceToken(),w.getRevision(),w.getLeaseExpiresAt().toInstant(ZoneOffset.UTC)); }
    private long remaining(AiTeamWorkItem w) { return Math.subtractExact(Math.subtractExact(w.getMaxTokens(),w.getConsumedTokens()),w.getReservedTokens()); }
    private long summaryReservation(AiTeamWorkItem root) {
        var planning=em.createQuery("select c from AiTeamCall c where c.sessionId=:s and c.workItemId=:w and c.modelPhase=:p",AiTeamCall.class)
                .setParameter("s",root.getSessionId()).setParameter("w",root.getId()).setParameter("p",ModelPhase.PLANNING).setMaxResults(2).getResultList();
        check(planning.size()==1,"INVALID_PLANNING_CALL");
        try { long reserved=json.readTree(planning.get(0).getResultRefJson()).path("summaryReservedTokens").longValue();
            check(root.getBudgetMode()==TeamBudgetMode.ACTUAL_USAGE?reserved==0:reserved>0,"INVALID_RESERVATION"); return reserved;
        } catch(Exception invalid) { throw failure("INVALID_RESERVATION"); }
    }
    private LocalDateTime now() {
        // Persisted datetime(6) and returned lease evidence must use the same precision.
        return LocalDateTime.ofInstant(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS),ZoneOffset.UTC);
    }
    private void bump(AiTeamWorkItem w) { w.setRevision(Math.incrementExact(w.getRevision())); w.setUpdatedAt(now()); }
    private void bump(AiTeamCall c) { c.setRevision(Math.incrementExact(c.getRevision())); }
    private String encode(Object value) { try{return json.writeValueAsString(value);}catch(Exception e){throw failure("INVALID_EXECUTION_DATA");} }
    private String decisionJson(Decision d) { return d instanceof Direct direct?encode(Map.of("type","DIRECT","answer",direct.answer()))
            :encode(Map.of("type","CONSULT","resourceQuestion",((Consult)d).resourceQuestion(),"safetyQuestion",((Consult)d).safetyQuestion())); }
    private String jsonField(String value,String key) { try{String field=json.readTree(value).path(key).textValue(); required(field); return field;}catch(Exception e){throw failure("RELATION_MISMATCH");} }
    private String optionalJsonField(String value,String key) {
        if(value==null) return null;
        try { return json.readTree(value).path(key).textValue(); } catch(Exception e) { throw failure("RELATION_MISMATCH"); }
    }
    private <T>T fresh(Supplier<T> body) { check(!TransactionSynchronizationManager.isActualTransactionActive(),"AMBIENT_TRANSACTION_FORBIDDEN"); return tx.execute(status->body.get()); }
    private static String id(){return UUID.randomUUID().toString();}
    private static void check(boolean condition,String reason){if(!condition)throw failure(reason);}
    private static TeamFailure failure(String reason){return new TeamFailure(409,reason);}
}
