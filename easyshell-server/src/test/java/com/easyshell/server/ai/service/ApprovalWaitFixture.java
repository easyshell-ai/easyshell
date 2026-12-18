package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.common.time.StorageTime;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

/** Service-level fixtures for an invocation whose dispatch transaction has already committed. */
final class ApprovalWaitFixture {
    private ApprovalWaitFixture() {}

    static void pending(JdbcTemplate jdbc, String task, long actor) {
        jdbc.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,expires_at)
                VALUES(?,?,?,'operator','ai_auto','shell','echo test','[]','echo test',60,'test','LOW','pending',?,?)
                """, "approval-" + task, task, actor, StorageTime.now(), StorageTime.now().plusMinutes(10));
    }

    static String bind(JdbcTemplate jdbc, String task, long actor, String session, String run) {
        String invocation = "inv-" + task;
        jdbc.update("""
                INSERT INTO ai_chat_shell_invocation(invocation_id,session_id,actor_user_id,origin_run_id,
                    tool_name,command_preview,approval_task_id) VALUES(?,?,?,?,'executeScript','echo test',?)
                """, invocation, session, actor, run, task);
        return invocation;
    }

    static ContinuationPayload payload(String callId, String invocation) {
        var calls = List.of(new ContinuationPayload.ToolCallPayload(callId, "function", "executeScript", "{}"));
        return new ContinuationPayload(ContinuationPayload.CURRENT_VERSION, "ip", "BUILD", "expert",
                "provider", "model", true, "EXECUTE",
                new ContinuationPayload.ScopePayload("GLOBAL", null, List.of(), null, List.of()),
                List.of(new ContinuationPayload.MessagePayload("assistant", "", calls, List.of(), null)),
                calls, List.of(), callId, List.of(), new ContinuationPayload.LoopPayload(1, 0, 1, ""),
                new ContinuationPayload.GuardPayload(Map.of(), List.of()), null, null, -1, null, null, invocation);
    }
}
