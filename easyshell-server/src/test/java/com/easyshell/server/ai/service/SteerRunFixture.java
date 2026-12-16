package com.easyshell.server.ai.service;

import org.springframework.jdbc.core.JdbcTemplate;

final class SteerRunFixture {
    private SteerRunFixture() { }

    static void start(JdbcTemplate jdbc, String sessionId, String runId, long actor) {
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished) VALUES(?,?,'RUNNING',1,0,'',FALSE,'[]',FALSE)
                """, runId, sessionId);
        jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id) VALUES(?,?,?,'RUNNING',?)
                """, "turn-" + runId, sessionId, actor, runId);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status) VALUES(?,?,?,1,'RUNNING')
                """, runId, "turn-" + runId, sessionId);
    }

    static void finish(JdbcTemplate jdbc, String runId) {
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='COMPLETED',finished=TRUE WHERE run_id=?", runId);
        jdbc.update("UPDATE ai_chat_run_attempt SET status='COMPLETED',finished_at=NOW(6) WHERE run_id=?", runId);
        jdbc.update("UPDATE ai_chat_turn SET status='COMPLETED',active_run_id=NULL,finished_at=NOW(6) WHERE active_run_id=?", runId);
    }
}
