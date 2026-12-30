package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.service.SessionApprovalHistoryService.ApprovalView;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.service.DispatchProvenanceCodec;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.BeanPropertySqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionApprovalHistoryServiceTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 19, 12, 0, 0, 123456000);
    private static final String SESSION = "Chat-1";
    private static final String SCRIPT = "echo fixture";
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
    private final DispatchProvenanceCodec codec = new DispatchProvenanceCodec();
    private final DispatchConfirmationHmac signatures = new DispatchConfirmationHmac(
            Base64.getEncoder().encodeToString(new byte[32]));
    private final AiSessionAccess access = mock(AiSessionAccess.class);
    private final SessionApprovalHistoryService service = new SessionApprovalHistoryService(db, access,
            new SessionApprovalQuery(db), signatures, codec);
    private final String proof = proof(SESSION, 1L);

    @BeforeEach void authorize() {
        var session = new AiChatSession();
        session.setId(SESSION);
        when(access.requireReadable(SESSION, 1L)).thenReturn(session);
        when(access.requireReadable(SESSION, 2L)).thenReturn(session);
        when(access.requireReadable("chat-1", 1L)).thenReturn(session);
    }

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    @Test void signedDispatchIsOneAnchoredApprovalWithoutAnyDebugRows() {
        approved("review", "execution", NOW);
        anchor("review", SESSION, 1L);
        snapshot("review", SESSION);
        assertThat(service.list(SESSION, 1L)).containsExactly(new ApprovalView("review", "name-review", "SUCCESS",
                "approved", "HIGH", ChatTimestamps.toOffsetIso(NOW), "run-review", "call-review", 77L,
                "execution", "approved", "ai_auto", null));
        verify(access).requireReadable(SESSION, 1L);
        assertThat(service.list(SESSION, 2L)).isEmpty();
        verify(access).requireReadable(SESSION, 2L);
        assertThatThrownBy(() -> service.list("chat-1", 1L)).isInstanceOf(BusinessException.class);
    }

    @Test void onlyExactChatProvenanceCanAdmitDirectHistoryEvenIfToolOutputNamesOtherTasks() {
        task("direct", 2, null, NOW, proof);
        task("task_1111111111111111", 2, null, NOW, proof("chat-1", 1L));
        task("task_2222222222222222", 2, null, NOW, proof(SESSION, 2L));
        task("task_3333333333333333", 2, null, NOW, proof(SESSION + " ", 1L));
        task("task_4444444444444444", 2, null, NOW, codec.encode(new DispatchProvenance(1,
                DispatchProvenance.Mode.GLOBAL, 1L, DispatchSource.teamWork(SESSION, "call", null),
                SESSION, "root", null, "scope", "a".repeat(64), 0, 0, null)));
        task("task_5555555555555555", 2, null, NOW, "{\"sessionId\":\"Chat-1\"}");
        task("malformed", 2, null, NOW, "{");
        task("legacy", 2, null, NOW, null);
        task("foreign-source", 2, null, NOW, proof);
        db.update("UPDATE task SET risk_level='LOW'");
        db.update("UPDATE task SET source='scheduled' WHERE id='foreign-source'");
        task("detached-exec", 2, null, NOW, proof);
        db.update("""
                INSERT INTO ai_iteration_message(iteration,role,session_id,tool_result)
                VALUES(1,'tool_result',?,'task_1111111111111111 task_2222222222222222 task_3333333333333333
                        task_4444444444444444 task_5555555555555555')
                """, SESSION);
        assertThat(service.list(SESSION, 1L)).extracting(ApprovalView::taskId).containsExactly("direct");
        db.execute("DROP TABLE ai_iteration_message");
        assertThat(service.list(SESSION, 1L)).extracting(ApprovalView::taskId).containsExactly("direct");
    }

    @Test void waitsCannotOverrideActorSessionSourceOrInvalidEvidence() {
        for (String id : List.of("wrong-wait", "wrong-user", "wrong-run", "wrong-kind", "wrong-task", "other", "ok")) {
            var c = confirmation(id, "pending");
            if (id.equals("other")) c.setProvenanceJson(proof("other-session", 1L));
            save(c, NOW);
            anchor(id, id.equals("wrong-wait") ? "chat-1" : SESSION, id.equals("wrong-user") ? 2L : 1L);
        }
        snapshot("wrong-run", "chat-1");
        db.update("UPDATE ai_chat_continuation SET wait_kind='QUESTION' WHERE wait_ref='wrong-kind'");
        db.update("UPDATE task SET provenance_json=? WHERE id='wrong-task'", proof("other-session", 1L));
        task("unsigned", 6, "pending", NOW, proof);
        anchor("unsigned", SESSION, 1L);
        assertThat(service.list(SESSION, 1L)).singleElement().satisfies(view -> {
            assertThat(view.taskId()).isEqualTo("ok");
            assertThat(view.runId()).isEqualTo("run-ok");
            assertThat(view.assistantMessageId()).isNull();
        });
    }

    @Test void mismatchedOrTamperedSignedIdentityCannotBecomeAnUnsignedFallback() {
        for (String id : List.of("actor", "source", "proof", "script", "status", "signature", "ok")) {
            var c = confirmation(id, "pending");
            if (id.equals("actor")) {
                c.setSubmittedBy(2L);
                c.setProvenanceJson(proof(SESSION, 2L));
            }
            save(c, NOW);
        }
        db.update("UPDATE task SET source='ai-chat' WHERE id='source'");
        db.update("UPDATE task SET provenance_json=? WHERE id='proof'", proof.replace("127.0.0.1", "127.0.0.2"));
        db.update("UPDATE task SET script_content='changed' WHERE id='script'");
        db.update("UPDATE dispatch_confirmation SET status='rejected' WHERE pending_task_id='status'");
        // Matching task and confirmation fields are insufficient if the repair source was not signed.
        db.update("UPDATE task SET source='ai_ops' WHERE id='signature'");
        db.update("UPDATE dispatch_confirmation SET source='ai_ops' WHERE pending_task_id='signature'");
        assertThat(service.list(SESSION, 1L)).extracting(ApprovalView::taskId).containsExactly("ok");
    }

    @Test void executionMustBeConsumedByThisActorAndMatchTheSignedIntent() {
        for (String id : List.of("actor", "source", "proof", "script", "decision", "unconsumed", "missing", "ok")) {
            approved(id, "exec-" + id, NOW);
        }
        db.update("UPDATE task SET created_by=2 WHERE id='exec-actor'");
        db.update("UPDATE task SET source='ai-chat' WHERE id='exec-source'");
        db.update("UPDATE task SET provenance_json=? WHERE id='exec-proof'", proof("other-session", 1L));
        db.update("UPDATE task SET script_content='changed' WHERE id='exec-script'");
        db.update("UPDATE dispatch_confirmation SET decided_by=2 WHERE pending_task_id='decision'");
        db.update("UPDATE dispatch_confirmation SET consumed_at=NULL WHERE pending_task_id='unconsumed'");
        db.update("DELETE FROM task WHERE id='exec-missing'");
        assertThat(service.list(SESSION, 1L)).extracting(ApprovalView::taskId).containsExactly("ok");
    }

    @Test void rejectedExpiredAndCollectorDecisionsHaveNoExecution() {
        var rejected = confirmation("reject", "rejected");
        rejected.setDecidedBy(1L);
        rejected.setDecidedAt(NOW);
        save(rejected, NOW);
        save(confirmation("expiry", "expired"), NOW.minusDays(1));
        var collector = confirmation("collector", "approved");
        collector.setSource("ai_ops_collector");
        collector.setDecidedBy(1L);
        collector.setDecidedAt(NOW);
        collector.setApprovedCollectorRuleId(42L);
        save(collector, NOW.plusDays(1));
        db.update("UPDATE task SET source='ai_ops_collector',status=2 WHERE id='collector'");
        db.update("UPDATE task SET status=5 WHERE id IN ('reject','expiry')");
        var views = service.list(SESSION, 1L);
        assertThat(views).extracting(ApprovalView::confirmationStatus).containsExactly("approved", "rejected", "expired");
        assertThat(views).extracting(ApprovalView::source).containsExactly("ai_ops_collector", "ai_auto", "ai_auto");
        assertThat(views).extracting(ApprovalView::state).containsExactly("SUCCESS", "CANCELLED", "CANCELLED");
        assertThat(views).allSatisfy(view -> assertThat(view.dispatchedTaskId()).isNull());
    }

    @Test void pagesPastRejectedEvidenceAndPairsWhileKeepingAllOutstandingAndNewestHundred() {
        db.update("""
                INSERT INTO task(id,name,status,timeout_seconds,created_at,created_by,source,provenance_json)
                SELECT CONCAT('bad-',x),'bad',2,60,?,1,'user',? FROM SYSTEM_RANGE(1,130) AS numbers(x)
                """, NOW.plusDays(2), proof(SESSION, 2L));
        db.update("""
                INSERT INTO task(id,name,status,timeout_seconds,created_at,created_by,source,provenance_json)
                SELECT CONCAT('other-',x),'other',2,60,?,1,'ai_auto',? FROM SYSTEM_RANGE(1,500) AS numbers(x)
                """, NOW.plusDays(1), proof("elsewhere", 1L));
        for (int i = 0; i < 125; i++) {
            save(confirmation("pending-" + i, "pending"), null);
            approved("history-" + i, "exec-" + i, NOW.plusSeconds(i));
        }
        approved("active", "running", NOW.minusDays(1));
        db.update("UPDATE task SET status=1 WHERE id='running'");
        db.execute("SET QUERY_STATISTICS TRUE");
        var views = service.list(SESSION, 1L);
        assertThat(views).hasSize(226);
        assertThat(views.subList(0, 100)).extracting(ApprovalView::taskId).containsExactlyElementsOf(
                IntStream.range(0, 100).mapToObj(i -> "history-" + (124 - i)).toList());
        assertThat(views.get(100).taskId()).isEqualTo("active");
        assertThat(views.get(100).state()).isEqualTo("RUNNING");
        assertThat(views.subList(101, 226)).extracting(ApprovalView::taskId).containsExactlyInAnyOrderElementsOf(
                IntStream.range(0, 125).mapToObj(i -> "pending-" + i).toList());
        var stats = db.queryForMap("""
                SELECT SUM(execution_count) AS reads,SUM(cumulative_row_count) AS rows_read,MAX(max_row_count) AS largest
                FROM information_schema.query_statistics WHERE LOWER(sql_statement) LIKE 'select %'
                """);
        assertThat(((Number) stats.get("reads")).intValue()).isBetween(2, 8);
        assertThat(((Number) stats.get("largest")).intValue()).isLessThanOrEqualTo(100);
        assertThat(((Number) stats.get("rows_read")).intValue()).isLessThanOrEqualTo(381);
    }

    @Test void missingConfirmationTableIsAnErrorEvenWhenDirectTasksExist() {
        task("direct", 2, null, NOW, proof);
        db.update("UPDATE task SET risk_level='LOW' WHERE id='direct'");
        db.execute("ALTER TABLE dispatch_confirmation RENAME TO inaccessible_confirmation");
        assertThatThrownBy(() -> service.list(SESSION, 1L)).isInstanceOf(DataAccessException.class);
    }

    private String proof(String session, long actor) {
        return codec.encode(new DispatchProvenance(1, DispatchProvenance.Mode.GLOBAL, actor,
                DispatchSource.chatSession(session, "127.0.0.1"), session, null, null, null, null, 0, 0, null));
    }

    private void task(String id, int status, String approval, LocalDateTime created, String provenance) {
        db.update("""
                INSERT INTO task(id,name,status,approval_status,created_at,created_by,source,provenance_json,
                                 risk_level,script_content,script_type,timeout_seconds)
                VALUES(?,?,?,?,?,1,'ai_auto',?,'HIGH',?,'shell',60)
                """, id, "name-" + id, status, approval, created, provenance, SCRIPT);
    }

    private DispatchConfirmation confirmation(String id, String status) {
        var c = new DispatchConfirmation();
        c.setId("c-" + id);
        c.setPendingTaskId(id);
        c.setSubmittedBy(1L);
        c.setSubmittedUsername("actor");
        c.setSource("ai_auto");
        c.setRiskLevel("HIGH");
        c.setScriptType("shell");
        c.setFinalScript(SCRIPT);
        c.setScriptPreview(SCRIPT);
        c.setTimeoutSeconds(60);
        c.setTargetsJson("[{\"agentId\":\"host\",\"generation\":1}]");
        c.setSignatureVersion(2);
        c.setProvenanceJson(proof);
        c.setStatus(status);
        c.setCreatedAt(NOW);
        c.setExpiresAt(NOW.plusMinutes(15));
        return c;
    }

    private void approved(String id, String execution, LocalDateTime created) {
        var c = confirmation(id, "approved");
        c.setDispatchedTaskId(execution);
        c.setDecidedBy(1L);
        c.setDecidedAt(NOW.plusSeconds(1));
        c.setConsumedAt(NOW.plusSeconds(2));
        save(c, created);
        task(execution, 2, null, created.plusSeconds(1), proof);
    }

    private void save(DispatchConfirmation c, LocalDateTime created) {
        task(c.getPendingTaskId(), "pending".equals(c.getStatus()) ? 6 : 0, c.getStatus(), created, c.getProvenanceJson());
        c.setIntentHmac(signatures.sign(c));
        new NamedParameterJdbcTemplate(db).update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,signature_version,provenance_json,
                    risk_level,status,created_at,expires_at,decided_by,decided_at,consumed_at,dispatched_task_id,
                    approved_collector_rule_id)
                VALUES(:id,:pendingTaskId,:submittedBy,:submittedUsername,:source,:scriptType,:finalScript,:targetsJson,
                    :scriptPreview,:timeoutSeconds,:intentHmac,:signatureVersion,:provenanceJson,:riskLevel,:status,
                    :createdAt,:expiresAt,:decidedBy,:decidedAt,:consumedAt,:dispatchedTaskId,:approvedCollectorRuleId)
                """, new BeanPropertySqlParameterSource(c));
    }

    private void anchor(String id, String session, long actor) {
        db.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                    pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at)
                VALUES(?,?,?,?,'MAIN','RISK_CONFIRMATION',?,?,'executeScript','WAITING','digest',?)
                """, "wait-" + id, session, actor, "run-" + id, id, "call-" + id, NOW.plusMinutes(15));
    }

    private void snapshot(String id, String session) {
        db.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,content,
                    content_truncated,events_json,finished,assistant_message_id)
                VALUES(?,?,'WAITING_INPUT',1,1,'',FALSE,'[]',TRUE,77)
                """, "run-" + id, session);
    }
}
