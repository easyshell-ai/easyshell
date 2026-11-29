package db.support;

/** Frozen predecessor shape for V23 preflight only, not the final workspace schema.
 * Contains no runtime dependency on historical SQL or migration classes. */
public final class LegacyTeamWorkShape {
    private LegacyTeamWorkShape() {}

    private static String singleWorkCheck() {
        return "(parent_work_item_id IS NULL AND parent_scope_snapshot_id IS NULL\n   AND root_work_item_id=id AND depth=0 AND consultation_round=0 AND max_depth=0 AND max_rounds=0\n   AND max_children=0 AND children_admitted_total=0 AND rounds_started_total=0\n   AND scope_schema_version=1 AND budget_schema_version=1 AND revision>=0 AND budget_revision>=0 AND fence_token>=0\n   AND max_model_calls>0 AND max_calls>0 AND max_calls<=max_model_calls AND max_tokens>0\n   AND max_tool_calls=0 AND reserved_tool_calls=0 AND consumed_tool_calls=0\n   AND calls_admitted_total>=0 AND calls_admitted_total<=max_calls\n   AND reserved_model_calls>=0 AND consumed_model_calls>=0 AND reserved_model_calls<=max_model_calls-consumed_model_calls\n   AND reserved_tokens>=0 AND consumed_tokens>=0\n   AND ((lease_owner_id IS NULL AND lease_expires_at IS NULL) OR (lease_owner_id IS NOT NULL AND lease_expires_at IS NOT NULL AND fence_token>0))\n   AND ((state='FINISHED' AND outcome IS NOT NULL AND outcome IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN'))\n     OR (state IN ('QUEUED','RUNNING','WAITING_USER','PAUSED','CANCELLING') AND outcome IS NULL))\n   AND (state IN ('QUEUED','FINISHED') OR active_run_id IS NOT NULL))";
    }

    private static String consultationWorkCheck() {
        String old = singleWorkCheck();
        String common = "revision>=0 AND budget_revision>=0 AND fence_token>=0 AND cancellation_generation>=0 AND scope_schema_version=1 AND budget_schema_version=1 "
                + "AND binding_resource_agent_id IS NULL AND max_tool_calls=0 AND reserved_tool_calls=0 AND consumed_tool_calls=0 "
                + "AND max_tokens>0 AND reserved_tokens>=0 AND consumed_tokens>=0 AND reserved_model_calls>=0 AND consumed_model_calls>=0 AND reserved_model_calls<=max_model_calls-consumed_model_calls "
                + "AND calls_admitted_total>=0 AND calls_admitted_total<=max_calls AND children_admitted_total>=0 AND children_admitted_total<=max_children AND rounds_started_total>=0 AND rounds_started_total<=max_rounds "
                + "AND ((state='FINISHED' AND outcome IS NOT NULL AND outcome IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN') AND collaboration_stage='FINISHED') OR (state IN ('QUEUED','RUNNING','WAITING_CHILDREN','PAUSED','CANCELLING') AND outcome IS NULL AND collaboration_stage IN ('PLANNING','CONSULTING','SUMMARIZING'))) "
                + "AND ((lease_owner_id IS NULL AND lease_expires_at IS NULL) OR (lease_owner_id IS NOT NULL AND lease_expires_at IS NOT NULL AND fence_token>0)) "
                + "AND (state<>'RUNNING' OR (active_run_id IS NOT NULL AND lease_owner_id IS NOT NULL AND lease_expires_at IS NOT NULL)) "
                + "AND (state<>'WAITING_CHILDREN' OR (collaboration_stage='CONSULTING' AND active_run_id IS NULL AND lease_owner_id IS NULL AND lease_expires_at IS NULL))";
        String empty = "child_slot IS NULL AND root_cancellation_generation IS NULL AND source_planning_call_id IS NULL AND source_decision_digest IS NULL AND parent_reservation_id IS NULL AND parent_reserved_model_calls IS NULL AND parent_reserved_tokens IS NULL AND parent_settlement_state IS NULL AND parent_settlement_revision IS NULL";
        String root = "parent_work_item_id IS NULL AND parent_scope_snapshot_id IS NULL AND root_work_item_id=id AND depth=0 AND consultation_round=0 AND " + empty + " AND max_model_calls=4 AND max_calls=6 AND max_depth=1 AND max_rounds=1 AND max_children=2";
        String child = "parent_work_item_id IS NOT NULL AND parent_work_item_id=root_work_item_id AND parent_scope_snapshot_id IS NOT NULL AND root_work_item_id<>id AND depth=1 AND consultation_round=1 "
                + "AND child_slot IS NOT NULL AND child_slot IN (1,2) AND root_cancellation_generation IS NOT NULL AND root_cancellation_generation>=0 AND source_planning_call_id IS NOT NULL AND source_decision_digest IS NOT NULL "
                + "AND parent_reservation_id IS NOT NULL AND parent_reserved_model_calls IS NOT NULL AND parent_reserved_model_calls=1 AND parent_reserved_tokens IS NOT NULL AND parent_reserved_tokens>0 "
                + "AND parent_settlement_state IS NOT NULL AND parent_settlement_revision IS NOT NULL AND ((parent_settlement_state='RESERVED' AND parent_settlement_revision=0) OR (parent_settlement_state='SETTLED' AND parent_settlement_revision>0)) "
                + "AND max_model_calls=1 AND max_calls=2 AND max_depth=0 AND max_rounds=0 AND max_children=0 AND collaboration_stage IN ('CONSULTING','FINISHED') AND state<>'WAITING_CHILDREN'";
        return "(execution_plan='SINGLE_MODEL' AND collaboration_stage='NONE' AND cancellation_generation>=0 AND " + empty + " AND " + old + ") OR (execution_plan='ONE_ROUND_TWO_EXPERTS' AND " + common + " AND ((" + root + ") OR (" + child + ")))";
    }

    public static String boundWorkCheck() {
        String old = consultationWorkCheck();
        String bound = old.replace("scope_schema_version=1", "scope_schema_version=2")
                .replace("binding_resource_agent_id IS NULL", "binding_resource_agent_id IS NOT NULL");
        return "((" + old + ") AND binding_resource_agent_id IS NULL AND scope_membership_revision IS NULL) OR (execution_plan='ONE_ROUND_TWO_EXPERTS' AND binding_resource_agent_id IS NOT NULL AND scope_schema_version=2 AND scope_membership_revision IS NOT NULL AND scope_membership_revision>=0 AND (" + bound + "))";
    }

    public static String singlePhaseWorkCheck() {
        String old = consultationWorkCheck();
        return old.substring(0, old.indexOf(" OR (execution_plan='ONE_ROUND_TWO_EXPERTS'"));
    }
}
