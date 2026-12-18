package com.easyshell.server.ai.service;

import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DraftLineageTest {
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;

    @BeforeEach void setUp() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat',7,'test',0)");
        jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status) VALUES('turn','chat',7,'RUNNING')");
        attempt(1);
        message(10, "user", " root ");
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,delivery,message_id)
                VALUES('chat','r1',7,7,'CHAT','DIRECT',10)
                """);
    }

    @Test void onlyAnUnextendedDirectTurnCanLackAnInputLedger() {
        jdbc.update("DELETE FROM ai_chat_input");
        message(15, "assistant", "segment");
        message(20, "assistant", "answer");
        message(21, "user", "next turn");
        assertThat(verify(1, 20L, false)).isEqualTo(new DraftLineage.Verified(List.of(" root "), List.of()));
        assertThat(verify(1, null, false)).isNull();
        steer(1, 16, "extra", true);
        assertThat(verify(1, 20L, false)).isNull();
    }

    @Test void successiveAnswersAndIdenticalSteersKeepTheirOrderAndMessageIds() {
        steer(1, 11, "same", true);
        answer(1, "{\"text\":\"  first  \",\"values\":[\"v1\",\"v2\"]}");
        message(12, "assistant", "segment");
        steer(2, 13, "same", true);
        answer(2, "{\"text\":\"\",\"values\":[\"choice\"]}");
        steer(3, 14, "last", true);
        var expected = new DraftLineage.Verified(
                List.of(" root ", "same", "  first  ", "v1", "v2", "same", "choice", "last"), List.of(11L, 13L, 14L));
        assertThat(verify(3, null, false)).isEqualTo(expected);
        assertThat(verify(2, null, false)).isNull();
        message(18, "assistant", "final");
        message(20, "user", "later");
        assertThat(verify(3, 18L, false)).isEqualTo(expected);
        message(17, "user", "same");
        assertThat(verify(3, 18L, false)).isNull();
    }

    @Test void provisionalRequiresAnExactCurrentSendingRowAndCannotPublish() {
        steer(1, 11, "raw", false);
        assertThat(verify(1, null, true)).isNull();
        jdbc.update("""
                INSERT INTO ai_chat_queued_message(id,session_id,user_id,delivery,offered_as,send_now,state,request_json)
                VALUES(111,'chat',7,'steer','steer',FALSE,'SENDING','{"_steerRunId":"r1","sessionId":"chat","message":"raw"}')
                """);
        assertThat(verify(1, null, true).steers()).containsExactly(11L);
        assertThat(verify(1, null, false)).isNull();
        assertThat(verify(1, 12L, true)).isNull();
        for (String change : List.of("state='FAILED'", "user_id=9", "delivery='queue'", "send_now=TRUE",
                "offered_as='queue'", "request_json=REPLACE(request_json,'r1','r2')",
                "request_json=REPLACE(request_json,'raw','Raw')",
                "request_json=REPLACE(request_json,'_steerRunId','_reportRunId')",
                "request_json=CONCAT(request_json,'{}')")) {
            rejects(1, true, "UPDATE ai_chat_queued_message SET " + change);
        }
        answer(1, "{\"text\":\"yes\",\"values\":[]}");
        assertThat(verify(2, null, true)).isNull();
    }

    @Test void deliveryNeedsTheOriginalActorMessageAndPositiveAcknowledgement() {
        steer(1, 13, "raw", true);
        assertThat(verify(1, null, false).steers()).containsExactly(13L);
        for (String change : List.of("offered_as='queue'", "offered_as=NULL", "send_now=TRUE", "send_now=NULL",
                "input_kind='REPORT'", "delivery='QUEUE'", "source_ref='report'", "requested_by=9",
                "execution_user_id=9", "run_id='foreign'", "session_id='foreign'", "delivered_digest=NULL",
                "delivered_digest=UPPER(delivered_digest)")) {
            rejects(1, true, "UPDATE ai_chat_input SET " + change + " WHERE message_id=13");
        }
        rejects(1, false, "UPDATE ai_chat_message SET content='Raw' WHERE id=13");
        rejects(1, false, "UPDATE ai_chat_message SET tool_name='tool' WHERE id=13");
        rejects(1, false, "DELETE FROM ai_chat_message WHERE id=13");
        rejects(1, false, "UPDATE ai_chat_input SET delivery='QUEUE',queue_item_id=99 WHERE message_id=10");
        message(11, "background", "report");
        assertThat(verify(1, null, false)).isNull();
    }

    @Test void eachEdgeMustBeASingleResumedHumanAskWithAnExactAnswer() {
        answer(1, "{\"text\":\"yes\",\"values\":[]}");
        assertThat(verify(2, null, false).inputs()).containsExactly(" root ", "yes");
        for (String change : List.of("user_id=8", "wait_ref='wrong'", "pending_tool_name='delegateTask'",
                "loop_kind='SUBAGENT'", "parent_continuation_id='foreign'", "successor_run_id='wrong'",
                "answer_json=REPLACE(answer_json,'yes','Yes')", "answer_json=CONCAT(answer_json,'{}')",
                "answer_json=REPLACE(answer_json,'\"questionId\"','\"questionId\":\"q1\",\"questionId\"')")) {
            rejects(2, false, "UPDATE ai_chat_continuation SET " + change);
        }
        for (String change : List.of("state='REJECTED'", "state='SKIPPED'", "resolved_by=8", "requested_by=NULL",
                "session_id='foreign'", "run_id='r2'", "answer_json='{}'", "resolved_at=expires_at")) {
            rejects(2, false, "UPDATE ai_chat_question SET " + change);
        }
        rejects(2, false, "UPDATE ai_chat_run_attempt SET attempt_no=3 WHERE run_id='r2'");
        rejects(2, false, """
                INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state,run_id,session_id)
                VALUES(7,REPEAT('b',64),REPEAT('c',64),'ASSOCIATED','r2','chat')
                """);
        rejects(2, false, "UPDATE ai_chat_run_snapshot SET status='FAILED' WHERE run_id='r1'");
        rejects(2, false, "DELETE FROM ai_chat_input WHERE delivery='DECISION'");
        rejects(2, false, "UPDATE ai_chat_input SET decision='REJECTED' WHERE delivery='DECISION'");
        rejects(2, false, "UPDATE ai_chat_input SET requested_by=8 WHERE delivery='DECISION'");
        rejects(2, false, "UPDATE ai_chat_input SET source_ref='q2' WHERE delivery='DECISION'");
        rejects(2, false, """
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                    pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at)
                VALUES('fork','chat',7,'r1','MAIN','QUESTION','fork','call','askUser','WAITING','test',NOW(6))
                """);
    }

    private DraftLineage.Verified verify(int current, Long end, boolean provisional) {
        return DraftLineage.verify(jdbc, 7, "chat", "turn", "r1", "r" + current, 10, end, provisional);
    }

    private void rejects(int current, boolean provisional, String sql) {
        tx.executeWithoutResult(status -> {
            assertThat(jdbc.update(sql)).as(sql).isOne();
            assertThat(verify(current, null, provisional)).as(sql).isNull();
            status.setRollbackOnly();
        });
    }

    private void attempt(int number) {
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished) VALUES(?,'chat','RUNNING',1,0,'',FALSE,'[]',FALSE)
                """, "r" + number);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES(?,'turn','chat',?,'RUNNING')
                """, "r" + number, number);
    }

    private void message(long id, String role, String text) {
        jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(?,'chat',?,?)", id, role, text);
    }

    private void steer(int number, long message, String text, boolean delivered) {
        message(message, "user", text);
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,delivery,
                    message_id,queue_item_id,offered_as,send_now,delivered_digest)
                VALUES('chat',?,7,7,'CHAT','STEER',?,?,'steer',FALSE,?)
                """, "r" + number, message, message + 100,
                delivered ? AiChatSubmissionService.digest(text.getBytes(StandardCharsets.UTF_8)) : null);
    }

    private void answer(int number, String answer) {
        String run = "r" + number, question = "q" + number, continuation = "c" + number;
        jdbc.update("UPDATE ai_chat_run_snapshot SET status='WAITING_INPUT',finished=TRUE WHERE run_id=?", run);
        jdbc.update("UPDATE ai_chat_run_attempt SET status='SUSPENDED',last_error='SUPERSEDED_BY_RESUME' WHERE run_id=?", run);
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,state,requested_by,
                    resolved_by,resolved_at,expires_at,answer_json)
                VALUES(?,'chat',?,'ASK','prompt','{}','ANSWERED',7,7,NOW(6),TIMESTAMPADD(HOUR,1,NOW(6)),?)
                """, question, run, answer);
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                    pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at,resolved_at,
                    successor_run_id,answer_json)
                SELECT ?,'chat',7,?,'MAIN','QUESTION',id,'call','askUser','RESUMED','test',expires_at,NOW(6),?,?
                FROM ai_chat_question WHERE id=?
                """, continuation, run, "r" + (number + 1),
                "{\"questionId\":\"" + question + "\",\"status\":\"ANSWERED\",\"answer\":" + answer + "}", question);
        ChatInputs.decision(jdbc, "chat", 7, run, continuation,
                new ChatInputs.Origin(ChatInputs.Kind.ASK, 7L, question), "ANSWERED");
        attempt(number + 1);
    }
}
