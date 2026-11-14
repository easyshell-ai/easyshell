package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamConsultationContract.ExpertSlot;
import com.easyshell.server.ai.team.execution.TeamConsultationPorts.RootAdmissionRef;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import jakarta.persistence.EntityManager;
import jakarta.persistence.FlushModeType;
import org.springframework.transaction.annotation.Transactional;
import java.util.Objects;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;

/** Read-only historical C0/Q projection, never reconstructs original admission fence from live root. */
@Transactional(readOnly = true)
public class DefaultTeamExpertCommitContext implements TeamExpertCommitContext {
    private final EntityManager em;
    public DefaultTeamExpertCommitContext(EntityManager em) { this.em = Objects.requireNonNull(em); }
    @Override public Evidence load(ModelPermit permit) {
        if (permit.phase() != ModelPhase.EXPERT) throw new IllegalArgumentException("EXPERT_PHASE_REQUIRED");
        var rows = em.createQuery("select w.rootWorkItemId,w.childSlot,q.id,p.runId,q.rootAdmissionFence,q.rootCancellationGeneration"
                        + " from AiTeamWorkItem w,AiTeamCall m,AiTeamCall q,AiTeamCall p where w.id=:work"
                        + " and w.sessionId=:session and w.topicId=:topic and m.id=:call and m.workItemId=w.id"
                        + " and m.sessionId=w.sessionId and m.topicId=w.topicId and m.runId=:run and m.modelPhase=:expert"
                        + " and q.id=m.parentCallId and q.workItemId=w.id and q.sessionId=w.sessionId and q.topicId=w.topicId"
                        + " and q.callKind=:consultation and p.id=:planning and p.id=w.sourcePlanningCallId"
                        + " and p.workItemId=w.rootWorkItemId and p.sessionId=w.sessionId and p.topicId=w.topicId"
                        + " and p.modelPhase=:planningPhase and p.decisionDigest=:digest"
                        + " and q.rootAdmissionFence=p.admissionFence and q.rootCancellationGeneration=:generation", Object[].class)
                .setParameter("work", permit.call().run().work().workItemId())
                .setParameter("session", permit.call().run().work().sessionId())
                .setParameter("topic", permit.call().run().work().topicId()).setParameter("call", permit.call().callId())
                .setParameter("run", permit.call().run().runId()).setParameter("expert", ModelPhase.EXPERT)
                .setParameter("consultation", CallKind.CONSULTATION).setParameter("planning", permit.sourcePlanningCallId())
                .setParameter("planningPhase", ModelPhase.PLANNING).setParameter("digest", permit.sourceDecisionDigest())
                .setParameter("generation", permit.rootCancellationGeneration()).setMaxResults(2)
                .setFlushMode(FlushModeType.COMMIT).getResultList();
        if (rows.size()!=1) throw new IllegalStateException("EXPERT_ADMISSION_EVIDENCE_UNAVAILABLE");
        var row=rows.get(0);
        var root=new WorkRef(permit.call().run().work().sessionId(),permit.call().run().work().topicId(),(String)row[0]);
        int slot=(Integer)row[1];
        if(slot!=1 && slot!=2) throw new IllegalStateException("INVALID_EXPERT_SLOT");
        return new Evidence(root,slot==1?ExpertSlot.RESOURCE:ExpertSlot.SAFETY,(String)row[2],
                new RootAdmissionRef(new RunRef(root,(String)row[3]),(Long)row[4],(Long)row[5]));
    }
}
