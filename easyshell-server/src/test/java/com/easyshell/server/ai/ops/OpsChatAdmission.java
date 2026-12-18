package com.easyshell.server.ai.ops;

import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

final class OpsChatAdmission {
    private OpsChatAdmission() {}

    static void bind(JdbcTemplate jdbc, String session, String run) {
        assertThat(jdbc.update("""
                UPDATE ai_ops_start SET status='RUNNING',run_id=?
                WHERE session_id=? AND run_id IS NULL
                """, run, session)).isOne();
        recordFirstAttempt(jdbc, session);
    }

    static void recordFirstAttempt(JdbcTemplate jdbc, String session) {
        assertThat(jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count)
                SELECT session_id,actor_id,'Operation',1 FROM ai_ops_start WHERE session_id=?
                """, session)).isOne();
        var run = jdbc.queryForObject("SELECT run_id FROM ai_ops_start WHERE session_id=?", String.class, session);
        assertThat(run).isNotBlank();
        assertThat(jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished)
                SELECT run_id,session_id,CASE WHEN status='WAITING' THEN 'WAITING_INPUT' ELSE status END,
                    1,0,'',FALSE,'[]',status<>'RUNNING' FROM ai_ops_start WHERE session_id=?
                """, session)).isOne();
        assertThat(jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id)
                SELECT ?,session_id,actor_id,CASE WHEN status='WAITING' THEN 'WAITING_QUESTION' ELSE status END,
                    CASE WHEN status<>'COMPLETED' THEN run_id END
                FROM ai_ops_start WHERE session_id=?
                """, "turn-" + run, session)).isOne();
        assertThat(jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                SELECT run_id,?,session_id,1,CASE WHEN status='WAITING' THEN 'SUSPENDED' ELSE status END
                FROM ai_ops_start WHERE session_id=?
                """, "turn-" + run, session)).isOne();
    }
}
