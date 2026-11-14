package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.AiTeamTopic;
import com.easyshell.server.ai.team.entity.AiTeamWorkItem;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.Lease;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.StopReason;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import jakarta.persistence.EntityManager;
import jakarta.persistence.FlushModeType;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.ArrayList;
import java.util.Objects;

/** Read-only projections, deliberately not a bean. No locks, writes, model calls or dispatch authority. */
@Transactional(readOnly = true)
public class DefaultTeamWorkerCandidates implements TeamWorkerCandidates {
    private static final int SCAN_WINDOW = 100;
    /** Main bridges central execution qualification without invoking locked Admission callbacks.
     * These methods MUST be read-only: no writes, locks, remote calls, audit mutations or admission.
     * eligible checks active initiator and active professional coordinator/template in this session/topic.
     * It returns a scheduling hint, never an execution capability. Exceptions fail closed.
     */
    public interface Qualification {
        boolean enabled();
        boolean eligible(AiChatSession session, AiTeamTopic topic, long initiatorUserId);
        /** Runtime owner bridges RuntimeConsultationExecutionPolicy read-only checks, including all
         * three controlled registrations/configs and this work's recipient/slot. Missing bridge denies.
         */
        default boolean consultationEligible(AiChatSession session, AiTeamTopic topic,
                                             AiTeamWorkItem work, long initiatorUserId) { return false; }
    }

    private final EntityManager em;
    private final Clock clock;
    private final Qualification qualification;
    private LocalDateTime cursorCreatedAt;
    private String cursorId;

    public DefaultTeamWorkerCandidates(EntityManager em, Clock clock, Qualification qualification) {
        this.em = Objects.requireNonNull(em);
        this.clock = Objects.requireNonNull(clock);
        this.qualification = Objects.requireNonNull(qualification);
    }

    private static final String ROOT = " w.parentWorkItemId is null and w.rootWorkItemId = w.id"
            + " and w.depth = 0";
    private static final String GLOBAL = " s.id = w.sessionId and t.id = w.topicId and t.sessionId = s.id"
            + " and s.teamEnabledAt is not null and s.teamSchemaVersion is not null";
    // Explicit persisted identity branches only. Bound eligibility remains central policy, not this hint.
    private static final String BINDING = TeamCandidateShape.binding("s", "w");
    private static final String B3_CHILD = " (w.parentWorkItemId = w.rootWorkItemId and w.depth = 1"
            + " and w.executionPlan = :consultPlan"
            + " and exists (select root.id from AiTeamWorkItem root where root.id = w.rootWorkItemId"
            + " and root.sessionId = w.sessionId and root.topicId = w.topicId"
            + " and root.state = :waitingChildren and root.cancellationGeneration = w.rootCancellationGeneration"
            + " and root.parentWorkItemId is null and root.rootWorkItemId=root.id and root.depth=0"
            + " and root.executionPlan=:consultPlan and " + TeamCandidateShape.sameBinding("root", "w") + ")"
            + " and exists (select childRun.id from AiTeamRun childRun where childRun.id = w.activeRunId"
            + " and childRun.workItemId = w.id and childRun.sessionId = w.sessionId"
            + " and childRun.topicId = w.topicId and childRun.state = :candidateRunState))";
    private static final String BASIC_QUALIFICATION = " and exists (select u.id from User u"
            + " where u.id = w.initiatorUserId and u.status = 1)"
            + " and exists (select p.id from AiTeamParticipant p, AiTeamIdentity i"
            + " where p.id = t.coordinatorParticipantId and p.sessionId = s.id"
            + " and p.kind = :agent and p.state = :activeParticipant and p.agentIdentityKind = :professional"
            + " and p.resourceAgentId is null and p.templateRef is not null"
            + " and i.id = p.agentIdentityId and i.kind = :professional and i.state = :activeIdentity"
            + " and i.resourceAgentId is null)";
    private static String seat(String key) {
        return " exists (select p.id from AiTeamParticipant p,AiTeamIdentity i where p.sessionId=s.id"
                + " and p.agentIdentityId=i.id and p.kind=:agent and p.state=:activeParticipant"
                + " and p.agentIdentityKind=:professional and p.resourceAgentId is null"
                + " and i.kind=:professional and i.state=:activeIdentity and i.resourceAgentId is null"
                + " and i.registrationKey='team." + key + ".model-only.v1'"
                + " and i.id='professional-" + key + "-model-only-v1' and p.templateRef=i.registrationKey"
                + " and i.templateRef=i.registrationKey"
                + (key.equals("coordinator") ? " and p.id=t.coordinatorParticipantId" : "") + ")";
    }

    @Override public synchronized List<Queued> queued(int limit) {
        bounded(limit);
        if (!qualification.enabled()) return List.of();
        var query = em.createQuery("select w.sessionId, w.topicId, w.id, w.revision, s, t, w.initiatorUserId, w.executionPlan, w, w.createdAt"
                        + " from AiTeamWorkItem w, AiChatSession s, AiTeamTopic t where ((" + ROOT
                        + " and w.activeRunId is null) or " + B3_CHILD + ") and" + GLOBAL
                        + " and " + BINDING + " and w.state = :queued and w.outcome is null"
                        + " and (w.executionPlan = :singlePlan or (s.runtimeMode = :consultMode"
                        + " and " + seat("coordinator") + " and " + seat("operations") + " and " + seat("security")
                        + " and ((w.parentWorkItemId is null and w.recipientParticipantId=t.coordinatorParticipantId)"
                        + " or (w.parentWorkItemId is not null and exists (select recipient.id from AiTeamParticipant recipient,"
                        + " AiTeamIdentity ri where recipient.id=w.recipientParticipantId and recipient.sessionId=s.id"
                        + " and recipient.state=:activeParticipant and ri.id=recipient.agentIdentityId"
                        + " and ((w.childSlot=1 and ri.registrationKey='team.operations.model-only.v1')"
                        + " or (w.childSlot=2 and ri.registrationKey='team.security.model-only.v1')))))"
                        + " and ((w.parentWorkItemId is null and w.collaborationStage in (:planningStage,:summaryStage))"
                        + " or (w.parentWorkItemId is not null and w.collaborationStage=:consultingStage))))"
                        + " and s.archivedAt is null and t.state = :open and w.deadlineAt > :now"
                        + BASIC_QUALIFICATION
                        + (cursorCreatedAt == null ? "" : " and (w.createdAt > :cursorCreatedAt"
                        + " or (w.createdAt = :cursorCreatedAt and w.id > :cursorId))")
                        + " order by w.createdAt asc, w.id asc", Object[].class)
                .setParameter("queued", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionState.QUEUED)
                .setParameter("candidateRunState", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionState.QUEUED)
                .setParameter("consultPlan", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.ONE_ROUND_TWO_EXPERTS)
                .setParameter("singlePlan", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.SINGLE_MODEL)
                .setParameter("consultMode", com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode.CONSULTATION_V1)
                .setParameter("planningStage", com.easyshell.server.ai.team.entity.TeamTypes.CollaborationStage.PLANNING)
                .setParameter("summaryStage", com.easyshell.server.ai.team.entity.TeamTypes.CollaborationStage.SUMMARIZING)
                .setParameter("consultingStage", com.easyshell.server.ai.team.entity.TeamTypes.CollaborationStage.CONSULTING)
                .setParameter("waitingChildren", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionState.WAITING_CHILDREN)
                .setParameter("open", com.easyshell.server.ai.team.entity.TeamTypes.TopicState.OPEN)
                .setParameter("agent", com.easyshell.server.ai.team.entity.TeamTypes.ParticipantKind.AGENT)
                .setParameter("activeParticipant", com.easyshell.server.ai.team.entity.TeamTypes.ParticipantState.ACTIVE)
                .setParameter("professional", com.easyshell.server.ai.team.entity.TeamTypes.IdentityKind.PROFESSIONAL)
                .setParameter("activeIdentity", com.easyshell.server.ai.team.entity.TeamTypes.IdentityState.ACTIVE)
                .setParameter("now", now()).setMaxResults(SCAN_WINDOW).setFlushMode(FlushModeType.COMMIT);
        if (cursorCreatedAt != null) {
            query.setParameter("cursorCreatedAt", cursorCreatedAt).setParameter("cursorId", cursorId);
        }
        var rows = query.getResultList();
        var selected = new ArrayList<Queued>();
        int scanned = 0;
        for (var row : rows) {
            if (scanned == SCAN_WINDOW || selected.size() == limit) break;
            scanned++;
            cursorCreatedAt = (LocalDateTime) row[9];
            cursorId = (String) row[2];
            if (qualified((AiChatSession) row[4], (AiTeamTopic) row[5],
                    (AiTeamWorkItem) row[8], (Long) row[6], row[7])) {
                selected.add(new Queued(ref(row), (Long) row[3],
                        row[7] == com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.ONE_ROUND_TWO_EXPERTS));
            }
        }
        // A short, fully consumed page reaches the end; include newly inserted earlier rows next time.
        if (scanned == rows.size() && scanned < SCAN_WINDOW) {
            cursorCreatedAt = null;
            cursorId = null;
        }
        return List.copyOf(selected);
    }

    @Override public List<Expired> expired(int limit) {
        bounded(limit);
        if (!qualification.enabled()) return List.of();
        var observedAt = now();
        var rows = em.createQuery("select w.sessionId, w.topicId, w.id, w.revision, s.archivedAt,"
                        + " w.deadlineAt, w.leaseExpiresAt from AiTeamWorkItem w, AiChatSession s, AiTeamTopic t"
                        + " where" + ROOT + " and" + GLOBAL + " and w.state <> :finished"
                        + " and w.executionPlan=:singlePlan"
                        + " and s.resourceAgentId is null and w.bindingResourceAgentId is null"
                        + " and (s.archivedAt is not null or w.deadlineAt <= :now or w.leaseExpiresAt <= :now)"
                        + " order by case when s.archivedAt is not null then s.archivedAt"
                        + " when w.leaseExpiresAt is not null and w.leaseExpiresAt < w.deadlineAt"
                        + " then w.leaseExpiresAt else w.deadlineAt end asc, w.id asc", Object[].class)
                .setParameter("finished", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionState.FINISHED)
                .setParameter("singlePlan", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.SINGLE_MODEL)
                .setParameter("now", observedAt).setMaxResults(limit).setFlushMode(FlushModeType.COMMIT).getResultList();
        return rows.stream().map(row -> new Expired(ref(row), (Long) row[3], row[4] != null ? StopReason.ARCHIVED
                : !((LocalDateTime) row[5]).isAfter(observedAt) ? StopReason.DEADLINE_EXCEEDED
                : StopReason.LEASE_EXPIRED)).toList();
    }

    @Override public Observation observe(Lease lease) {
        Objects.requireNonNull(lease);
        if (!qualification.enabled()) return Observation.STOPPED;
        var rows = em.createQuery("select s, t, w.initiatorUserId, w from AiTeamWorkItem w, AiChatSession s,"
                        + " AiTeamTopic t, AiTeamRun r where " + BINDING + " and" + GLOBAL
                        + " and w.id = :work and w.sessionId = :session and w.topicId = :topic"
                         + " and ((" + ROOT + ") or " + B3_CHILD + ")"
                         + " and w.state = :running and w.outcome is null and w.activeRunId = :run"
                        + " and r.id = :run and r.sessionId = s.id and r.topicId = t.id"
                        + " and r.workItemId = w.id and r.state = :running and r.outcome is null"
                        + " and w.leaseOwnerId = :owner and w.fenceToken = :fence and w.revision = :revision"
                        + " and w.leaseExpiresAt > :now and w.deadlineAt > :now"
                        + " and s.archivedAt is null and t.state = :open", Object[].class)
                .setParameter("work", lease.run().work().workItemId()).setParameter("session", lease.run().work().sessionId())
                .setParameter("topic", lease.run().work().topicId()).setParameter("run", lease.run().runId())
                .setParameter("owner", lease.ownerId()).setParameter("fence", lease.fence())
                .setParameter("revision", lease.workRevision())
                .setParameter("running", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionState.RUNNING)
                .setParameter("candidateRunState", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionState.RUNNING)
                .setParameter("consultPlan", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.ONE_ROUND_TWO_EXPERTS)
                .setParameter("waitingChildren", com.easyshell.server.ai.team.entity.TeamTypes.ExecutionState.WAITING_CHILDREN)
                .setParameter("open", com.easyshell.server.ai.team.entity.TeamTypes.TopicState.OPEN)
                .setParameter("now", now()).setMaxResults(1).setFlushMode(FlushModeType.COMMIT).getResultList();
        if (rows.isEmpty()) return Observation.STOPPED;
        var row = rows.get(0);
        var work = (AiTeamWorkItem) row[3];
        return qualified((AiChatSession)row[0],(AiTeamTopic)row[1],work,(Long)row[2],work.getExecutionPlan())
                ? Observation.CURRENT : Observation.STOPPED;
    }

    private boolean qualified(AiChatSession session,AiTeamTopic topic,AiTeamWorkItem work,long actor,Object plan) {
        try {
            if(plan==com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.SINGLE_MODEL)
                return qualification.eligible(session,topic,actor);
            // The bound-aware adapter owns both global and bound B3 checks. Applying the old global-only
            // coordinator policy first would incorrectly reject every legitimate bound candidate.
            return qualification.consultationEligible(session,topic,work,actor);
        } catch (RuntimeException unavailable) {
            return false; // An unavailable head must not hide later eligible work in the scan window.
        }
    }

    private static WorkRef ref(Object[] row) { return new WorkRef((String) row[0], (String) row[1], (String) row[2]); }
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    private static void bounded(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("INVALID_CANDIDATE_LIMIT");
    }
}
