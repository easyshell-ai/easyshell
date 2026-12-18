package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.ai.ops.repair.AiOpsRepairStore.Attempt;
import com.easyshell.server.ai.ops.repair.AiOpsRepairStore.Authorization;

/** Historical display only. Neither today's plan settings nor a grant's current state proves who approved a task. */
record AiOpsRepairApproval(String status, String releaseBasis) {
    private record Confirmation(String id, String status, String risk, String dispatchedTask, boolean consumed) {}
    private record Audit(String action, String detail) {}

    static AiOpsRepairApproval read(AiOpsRepairStore store, Attempt attempt, Authorization grant) {
        boolean dispatched = attempt.dispatchedTask() != null;
        if (attempt.pendingTask() == null) {
            boolean reused = grant != null && grant.originId() != attempt.id() && grant.assetId() != null
                    && grant.assetId().equals(attempt.assetId());
            return new AiOpsRepairApproval(null, !dispatched ? null : reused ? "REUSE_AUTHORIZATION" : "UNKNOWN");
        }

        long actor = attempt.binding().actorId();
        var confirmation = store.one("""
                SELECT id,status,risk_level,dispatched_task_id,decided_by,decided_at,consumed_at
                  FROM dispatch_confirmation WHERE pending_task_id=? AND submitted_by=? AND source=?
                """, (rs, n) -> new Confirmation(rs.getString("id"), rs.getString("status"), rs.getString("risk_level"),
                rs.getString("dispatched_task_id"), rs.getLong("decided_by") == actor && rs.getTimestamp("decided_at") != null
                        && rs.getTimestamp("consumed_at") != null), attempt.pendingTask(), actor, AiOpsRepairService.SOURCE)
                .orElse(null);
        if (confirmation == null) return new AiOpsRepairApproval(null, dispatched ? "UNKNOWN" : null);
        return new AiOpsRepairApproval(confirmation.status(), dispatched ? basis(store, attempt, confirmation, grant) : null);
    }

    private static String basis(AiOpsRepairStore store, Attempt attempt, Confirmation confirmation, Authorization grant) {
        if (!confirmation.consumed() || confirmation.dispatchedTask() == null) return "UNKNOWN";
        if (!"approved".equals(confirmation.status()) || !attempt.dispatchedTask().equals(confirmation.dispatchedTask())) {
            return "AMBIGUOUS";
        }
        // DispatchConfirmationService commits the approval receipt and, only for a plan decision,
        // a second OPS_PLAN marker in the same transaction. Failed retries are separate audit events.
        var events = store.jdbc.query("""
                SELECT action,detail FROM audit_log
                 WHERE user_id=? AND resource_type='task' AND resource_id=? AND result='success'
                   AND action IN ('DISPATCH_CONFIRMATION_APPROVE','DISPATCH_CONFIRMATION_AUTO_APPROVE')
                 LIMIT 3
                """, (rs, n) -> new Audit(rs.getString("action"), rs.getString("detail")),
                attempt.binding().actorId(), attempt.pendingTask());
        String receipt = "confirmation=" + confirmation.id() + ", dispatchedTask=" + attempt.dispatchedTask()
                + ", decision=" + (attempt.authorizationId() == null ? "ONCE" : "ALWAYS");
        String marker = "risk=" + confirmation.risk() + ";mode=OPS_PLAN;source=" + AiOpsRepairService.SOURCE;
        boolean approved = false;
        boolean automatic = false;
        for (var event : events) {
            if ("DISPATCH_CONFIRMATION_APPROVE".equals(event.action())) {
                if (approved || !receipt.equals(event.detail())) return "AMBIGUOUS";
                approved = true;
            } else {
                if (automatic || !marker.equals(event.detail()) || attempt.authorizationId() != null) return "AMBIGUOUS";
                automatic = true;
            }
        }
        if (!approved) return "UNKNOWN";
        if (attempt.authorizationId() != null && (grant == null || grant.originId() != attempt.id())) return "AMBIGUOUS";
        return automatic ? "PLAN_AUTO_APPROVAL" : "PERSONAL_CONFIRMATION";
    }
}
