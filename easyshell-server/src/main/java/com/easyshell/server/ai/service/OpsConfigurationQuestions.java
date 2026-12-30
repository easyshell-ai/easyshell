package com.easyshell.server.ai.service;

import org.springframework.jdbc.core.JdbcTemplate;

/** The worker owns only the first turn. A completed setup can still have an independent follow-up. */
final class OpsConfigurationQuestions {
    private OpsConfigurationQuestions() {}

    private static final String CONFIGURATION = """
            FROM ai_ops_start setup
            LEFT JOIN ai_ops_plan plan ON plan.id=setup.plan_id
            LEFT JOIN ai_ops_start newer ON newer.plan_id=setup.plan_id AND newer.incident_id IS NULL
                AND newer.start_order>setup.start_order
            WHERE setup.incident_id IS NULL AND setup.session_id=%s
            """;

    private static final String CURRENT = """
            plan.enabled=TRUE AND plan.deleted=FALSE AND plan.version=setup.plan_version
            AND plan.actor_id=setup.actor_id AND setup.requested_by=setup.actor_id
            AND newer.session_id IS NULL AND setup.run_id IS NOT NULL
            AND ((setup.trigger_kind='MANUAL_RUN' AND setup.wake_version IS NULL)
              OR (setup.trigger_kind='AUTO_CONFIGURE' AND plan.wake_enabled=TRUE
                  AND setup.wake_version=plan.wake_version AND setup.wake_version>0))
            AND (setup.status IN ('RUNNING','WAITING') OR (setup.status='COMPLETED' AND EXISTS (
                SELECT 1 FROM ai_chat_run_attempt initial_run
                JOIN ai_chat_run_attempt follow_up ON follow_up.session_id=initial_run.session_id
                    AND follow_up.turn_id<>initial_run.turn_id
                WHERE initial_run.session_id=setup.session_id AND initial_run.run_id=setup.run_id
                  AND initial_run.attempt_no=1 AND follow_up.run_id=%s)))
            """;

    // NULL provenance or a missing plan is not evidence of a current configuration.
    static final String CLOSED = "(q.request_type='ASK' AND EXISTS (SELECT 1 "
            + CONFIGURATION.formatted("q.session_id") + " AND CASE WHEN " + CURRENT.formatted("q.run_id")
            + " THEN 0 ELSE 1 END=1))";

    /** Serialize with scope changes, wake changes and replacement starts before locking the suspension. */
    static boolean lockCurrent(JdbcTemplate jdbc, String session, String run, long actor) {
        var plans = jdbc.queryForList("""
                SELECT plan_id FROM ai_ops_start WHERE session_id=? AND incident_id IS NULL
                """, Long.class, session);
        if (plans.isEmpty()) return true;
        long plan = plans.get(0);
        if (jdbc.queryForList("SELECT id FROM ai_ops_plan WHERE id=? FOR UPDATE", Long.class, plan).isEmpty()) {
            return false;
        }
        return jdbc.queryForList("SELECT setup.session_id " + CONFIGURATION.formatted("?")
                + " AND setup.plan_id=? AND setup.actor_id=? AND " + CURRENT.formatted("?") + " FOR UPDATE",
                String.class, session, plan, actor, run).equals(java.util.List.of(session));
    }
}
