package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamConsultationContract.AdvanceRoot;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.WorkRef;
import jakarta.persistence.EntityManager;
import jakarta.persistence.FlushModeType;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.time.*;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;

/** Bounded read-only durable readiness hints, no bean. Transaction authority verifies fixed slots again. */
@Transactional(readOnly = true)
public class DefaultTeamRootAdvanceCandidates implements TeamRootAdvanceCandidates {
    private final EntityManager em;
    private final BooleanSupplier enabled;
    private final Clock clock;
    private LocalDateTime cursorUpdatedAt;
    private String cursorId;
    public DefaultTeamRootAdvanceCandidates(EntityManager em, BooleanSupplier enabled) {
        this(em, enabled, Clock.systemUTC());
    }
    public DefaultTeamRootAdvanceCandidates(EntityManager em, BooleanSupplier enabled, Clock clock) {
        this.em = Objects.requireNonNull(em); this.enabled = Objects.requireNonNull(enabled);
        this.clock = Objects.requireNonNull(clock);
    }
    @Override public synchronized List<AdvanceRoot> readyRoots(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("INVALID_ADVANCE_LIMIT");
        if (!enabled.getAsBoolean()) return List.of();
        var query = em.createQuery("select w.sessionId,w.topicId,w.id,w.revision,w.cancellationGeneration,p.decisionDigest,w.updatedAt"
                         + " from AiTeamWorkItem w, AiChatSession s, AiTeamTopic t, AiTeamCall p where s.id=w.sessionId"
                         + " and t.id=w.topicId and t.sessionId=s.id and t.state=:open"
                        + " and p.workItemId=w.id and p.sessionId=w.sessionId and p.topicId=w.topicId"
                        + " and p.modelPhase=:planning and p.status=:succeeded and p.decisionDigest is not null"
                         + " and s.archivedAt is null and s.teamEnabledAt is not null and s.teamSchemaVersion is not null"
                         + " and " + TeamCandidateShape.binding("s", "w")
                         + " and w.parentWorkItemId is null and w.rootWorkItemId=w.id and w.depth=0 and w.executionPlan=:consultPlan"
                        + " and w.state=:waiting and w.collaborationStage=:consulting and w.activeRunId is null"
                        + " and w.deadlineAt > :now"
                        + " and exists (select c.id from AiTeamWorkItem c where c.parentWorkItemId=w.id"
                        + " and c.sessionId=w.sessionId and c.topicId=w.topicId and c.childSlot=1 and c.state=:finished"
                         + " and c.rootWorkItemId=w.id and c.depth=1 and c.executionPlan=:consultPlan"
                         + " and " + TeamCandidateShape.sameBinding("w", "c")
                         + " and c.rootCancellationGeneration=w.cancellationGeneration)"
                        + " and exists (select c.id from AiTeamWorkItem c where c.parentWorkItemId=w.id"
                        + " and c.sessionId=w.sessionId and c.topicId=w.topicId and c.childSlot=2 and c.state=:finished"
                         + " and c.rootWorkItemId=w.id and c.depth=1 and c.executionPlan=:consultPlan"
                         + " and " + TeamCandidateShape.sameBinding("w", "c")
                         + " and c.rootCancellationGeneration=w.cancellationGeneration)"
                         + (cursorUpdatedAt == null ? "" : " and (w.updatedAt > :cursorUpdatedAt"
                         + " or (w.updatedAt = :cursorUpdatedAt and w.id > :cursorId))")
                         + " order by w.updatedAt asc,w.id asc", Object[].class)
                .setParameter("consultPlan", ExecutionPlan.ONE_ROUND_TWO_EXPERTS)
                .setParameter("open", TopicState.OPEN)
                .setParameter("planning", ModelPhase.PLANNING).setParameter("succeeded", CallStatus.SUCCEEDED)
                .setParameter("consulting", CollaborationStage.CONSULTING)
                .setParameter("now", LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC))
                .setParameter("waiting", ExecutionState.WAITING_CHILDREN).setParameter("finished", ExecutionState.FINISHED)
                 .setMaxResults(limit).setFlushMode(FlushModeType.COMMIT);
        if (cursorUpdatedAt != null) {
            query.setParameter("cursorUpdatedAt", cursorUpdatedAt).setParameter("cursorId", cursorId);
        }
        var rows = query.getResultList();
        if (rows.size() < limit) {
            cursorUpdatedAt = null;
            cursorId = null;
        } else {
            var last = rows.get(rows.size() - 1);
            cursorUpdatedAt = (LocalDateTime) last[6];
            cursorId = (String) last[2];
        }
        return rows.stream()
                .map(row -> new AdvanceRoot(new WorkRef((String) row[0], (String) row[1], (String) row[2]),
                        (Long) row[3], (Long) row[4], (String) row[5])).toList();
    }
}
