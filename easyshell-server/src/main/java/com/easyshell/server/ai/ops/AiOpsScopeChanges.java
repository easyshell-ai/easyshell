package com.easyshell.server.ai.ops;

import com.easyshell.server.service.ClusterMembershipService.MembershipChanged;
import com.easyshell.server.service.HostIdentityService.IdentityChanged;
import com.easyshell.server.service.UserSessionsRevokedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

/** Release cluster, identity and user locks before taking plan locks. Never dirty a plan from a heartbeat. */
@Component
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
class AiOpsScopeChanges {
    private final AiOpsStore store;

    // Targets live in definition_json, including empty clusters with no instances to reverse-lookup.
    // Quoted tokens are only hints: a false positive costs a reconcile, never grants access.
    @TransactionalEventListener
    public void membership(MembershipChanged change) {
        store.jdbc.update("""
                UPDATE ai_ops_plan SET reconciled_at=NULL
                WHERE enabled=TRUE AND deleted=FALSE AND LOCATE('"cluster"',definition_json)>0
                    AND LOCATE(?,definition_json)>0
                """, store.json(Long.toString(change.clusterId())));
    }

    @TransactionalEventListener
    public void identity(IdentityChanged change) {
        store.jdbc.update("""
                UPDATE ai_ops_plan SET reconciled_at=NULL
                WHERE enabled=TRUE AND deleted=FALSE AND (
                    (LOCATE('"agent"',definition_json)>0 AND LOCATE(?,definition_json)>0)
                    OR (LOCATE('"cluster"',definition_json)>0 AND EXISTS (
                        SELECT 1 FROM cluster_agent c WHERE c.agent_id=?
                            AND LOCATE(CONCAT('"',c.cluster_id,'"'),ai_ops_plan.definition_json)>0)))
                """, store.json(change.agentId()), change.agentId());
    }

    @TransactionalEventListener
    public void account(UserSessionsRevokedEvent change) {
        store.jdbc.update("""
                UPDATE ai_ops_plan SET reconciled_at=NULL WHERE actor_id=? AND enabled=TRUE AND deleted=FALSE
                """, change.userId());
    }
}
