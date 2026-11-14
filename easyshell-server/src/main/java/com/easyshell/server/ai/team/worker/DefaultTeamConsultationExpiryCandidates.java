package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamConsultationContract.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import jakarta.persistence.EntityManager;
import jakarta.persistence.FlushModeType;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;

/** Read-only system proofs; no policy admission or USER authority. At most limit rows across two queries. */
@Transactional(readOnly = true)
public class DefaultTeamConsultationExpiryCandidates implements TeamConsultationExpiryCandidates {
    private final EntityManager em;
    private final Clock clock;
    private final BooleanSupplier enabled;
    public DefaultTeamConsultationExpiryCandidates(EntityManager em, Clock clock, BooleanSupplier enabled) {
        this.em=Objects.requireNonNull(em); this.clock=Objects.requireNonNull(clock); this.enabled=Objects.requireNonNull(enabled);
    }
    private static final String ROOT = " r.parentWorkItemId is null and r.rootWorkItemId=r.id and r.depth=0"
            + " and r.executionPlan=:consultPlan and r.state<>:finished"
            + " and s.id=r.sessionId and t.id=r.topicId and t.sessionId=s.id"
            + " and " + TeamCandidateShape.binding("s", "r");
    @Override public List<SystemExpiration> expired(int limit) {
        if(limit<1 || limit>100) throw new IllegalArgumentException("INVALID_EXPIRY_LIMIT");
        if(!enabled.getAsBoolean()) return List.of();
        var now=LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
        var result=new ArrayList<SystemExpiration>();
        var deadlines=em.createQuery("select r.sessionId,r.topicId,r.id,r.revision,r.cancellationGeneration"
                         + " from AiTeamWorkItem r,AiChatSession s,AiTeamTopic t where"+ROOT+" and r.deadlineAt<=:now order by r.deadlineAt,r.id",Object[].class)
                .setParameter("consultPlan",ExecutionPlan.ONE_ROUND_TWO_EXPERTS).setParameter("finished",ExecutionState.FINISHED)
                .setParameter("now",now).setMaxResults(limit).setFlushMode(FlushModeType.COMMIT).getResultList();
        for(var row:deadlines) result.add(new SystemExpiration(ref(row,0),(Long)row[3],(Long)row[4],ExpirationReason.DEADLINE_EXCEEDED,null));
        if(result.size()==limit) return List.copyOf(result);
        var leases=em.createQuery("select r.sessionId,r.topicId,r.id,r.revision,r.cancellationGeneration,"
                        + " w.id,w.activeRunId,w.leaseOwnerId,w.fenceToken,w.revision,w.leaseExpiresAt"
                         + " from AiTeamWorkItem r,AiChatSession s,AiTeamTopic t,AiTeamWorkItem w,AiTeamRun run where"+ROOT
                        + " and r.deadlineAt>:now and w.rootWorkItemId=r.id and w.sessionId=r.sessionId and w.topicId=r.topicId"
                         + " and (w.id=r.id or (w.parentWorkItemId=r.id and w.depth=1"
                         + " and w.childSlot in (1,2) and w.executionPlan=:consultPlan"
                         + " and w.rootCancellationGeneration=r.cancellationGeneration and "
                         + TeamCandidateShape.sameBinding("r", "w") + "))"
                         + " and w.state=:running and w.leaseExpiresAt<=:now"
                        + " and w.leaseOwnerId is not null and run.id=w.activeRunId and run.workItemId=w.id"
                        + " and run.sessionId=w.sessionId and run.topicId=w.topicId and run.state=:running"
                        + " order by w.leaseExpiresAt,r.id,w.id",Object[].class)
                .setParameter("consultPlan",ExecutionPlan.ONE_ROUND_TWO_EXPERTS).setParameter("finished",ExecutionState.FINISHED)
                .setParameter("running",ExecutionState.RUNNING).setParameter("now",now)
                .setMaxResults(limit-result.size()).setFlushMode(FlushModeType.COMMIT).getResultList();
        for(var row:leases) {
            var root=ref(row,0);
            var target=new WorkRef(root.sessionId(),root.topicId(),(String)row[5]);
            var lease=new Lease(new RunRef(target,(String)row[6]),(String)row[7],(Long)row[8],(Long)row[9],
                    ((LocalDateTime)row[10]).toInstant(ZoneOffset.UTC));
            result.add(new SystemExpiration(root,(Long)row[3],(Long)row[4],ExpirationReason.LEASE_EXPIRED,lease));
        }
        return List.copyOf(result);
    }
    private static WorkRef ref(Object[] row,int start) {
        return new WorkRef((String)row[start],(String)row[start+1],(String)row[start+2]);
    }
}
