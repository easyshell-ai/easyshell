package com.easyshell.server.ai.action;

import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DraftPublicationTest {
    private static final String ID = "99dfe3a7-b79b-4406-94d8-b43d5488c44d";
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private DraftPublication publication;

    @BeforeEach
    void answeredAskThenDeliveredSteer() throws Exception {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        publication = new DraftPublication(jdbc);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(701,'owner','unused','USER',1)");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat',701,'chat',5)");
        jdbc.update("""
                INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state,run_id,session_id)
                VALUES(701,REPEAT('a',64),REPEAT('b',64),'ASSOCIATED','root','chat')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content,process_data) VALUES
                    (1,'chat','user','original','{"executionMode":"BUILD"}'),
                    (2,'chat','assistant','question',NULL),(3,'chat','assistant','sealed',NULL),
                    (4,'chat','user','steer',NULL),(5,'chat','assistant','final',NULL)
                """);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished,assistant_message_id) VALUES
                    ('root','chat','WAITING_INPUT',1,0,'',FALSE,'[]',TRUE,2),
                    ('producer','chat','RUNNING',1,0,'',FALSE,'[]',FALSE,NULL)
                """);
        jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id)
                VALUES('turn','chat',701,'RUNNING','producer')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,last_error,assistant_message_id)
                VALUES('root','turn','chat',1,'SUSPENDED','SUPERSEDED_BY_RESUME',2),
                      ('producer','turn','chat',2,'RUNNING',NULL,NULL)
                """);
        var digest = MessageDigest.getInstance("SHA-256");
        jdbc.update("""
                INSERT INTO ai_chat_human_turn(run_id,run_order,turn_id,session_id,actor_id,submission_digest,
                    request_digest,message_id,message_digest)
                SELECT run_id,run_order,'turn','chat',701,REPEAT('a',64),REPEAT('b',64),1,?
                FROM ai_chat_run_snapshot WHERE run_id='root'
                """, HexFormat.of().formatHex(digest.digest("original".getBytes(StandardCharsets.UTF_8))));
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,requested_by,request_type,question_text,schema_json,
                    state,expires_at,resolved_at,resolved_by,answer_json)
                VALUES('q','chat','root',701,'ASK','question','{}','ANSWERED','2037-01-01',NOW(),701,
                    '{"text":"reply","values":[]}')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                    pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at,resolved_at,
                    successor_run_id,answer_json)
                VALUES('c','chat',701,'root','MAIN','QUESTION','q','call','askUser','RESUMED','auth','2037-01-01',NOW(),
                    'producer','{"questionId":"q","status":"ANSWERED","answer":{"text":"reply","values":[]}}')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,delivery,
                    message_id,source_ref,continuation_id,decision,queue_item_id,offered_as,send_now,delivered_digest) VALUES
                    ('chat','root',701,701,'CHAT','DIRECT',1,NULL,NULL,NULL,NULL,NULL,NULL,NULL),
                    ('chat','root',701,701,'ASK','DECISION',NULL,'q','c','ANSWERED',NULL,NULL,NULL,NULL),
                    ('chat','producer',701,701,'CHAT','STEER',4,NULL,NULL,NULL,12,'steer',FALSE,?)
                """, HexFormat.of().formatHex(digest.digest("steer".getBytes(StandardCharsets.UTF_8))));
        jdbc.update("""
                INSERT INTO ai_chat_business_draft(draft_id,actor_id,submission_digest,step_key,step_ordinal,session_id,turn_id,
                    run_id,user_message_id,fields_json,targets_json)
                VALUES(?,701,REPEAT('a',64),'OPS_PLAN',1,'chat','turn','producer',1,?,?)
                """, ID, DraftInputs.encode(DraftInputs.empty()), DraftInputs.encode(DraftTargets.Snapshot.EMPTY));
    }

    @Test
    void publicationRejectsAnUnverifiedHandoffOrSealedSegment() {
        for (String change : List.of(
                "UPDATE ai_chat_input SET delivered_digest=NULL WHERE message_id=4",
                "UPDATE ai_chat_question SET resolved_by=702",
                "UPDATE ai_chat_human_turn SET resource_agent_id='replacement' WHERE session_id='chat'",
                "UPDATE ai_chat_human_turn SET workspace_cluster_id=8",
                "UPDATE ai_chat_turn SET active_run_id='root'",
                "UPDATE ai_chat_submission SET run_id='producer'",
                "UPDATE ai_chat_run_snapshot SET status='FAILED',finished=TRUE WHERE run_id='producer'")) {
            tx.executeWithoutResult(status -> {
                status.setRollbackOnly();
                assertThat(jdbc.update(change)).as(change).isOne();
                publication.publish(701, "chat", "producer", 5);
                assertThat(jdbc.queryForList("SELECT id FROM ai_chat_evidence_ref")).as(change).isEmpty();
            });
        }
        tx.executeWithoutResult(status -> publication.publish(701, "chat", "producer", 3));
        assertThat(jdbc.queryForList("SELECT id FROM ai_chat_evidence_ref")).isEmpty();
    }

    @Test
    void onlyTheFinalProducersFormSurvivesAndEveryReadRechecksBothEnds() {
        tx.executeWithoutResult(status -> publication.publish(701, "chat", "producer", 5));
        long evidence = jdbc.queryForObject("""
                SELECT id FROM ai_chat_evidence_ref WHERE run_id='producer' AND kind='FORM' AND message_id=5
                """, Long.class);
        assertThat(publication.byEvidence(701, evidence)).isNull();
        jdbc.update("UPDATE ai_chat_run_attempt SET assistant_message_id=5 WHERE run_id='producer'");
        jdbc.update("""
                UPDATE ai_chat_run_snapshot SET assistant_message_id=5,status='COMPLETED',finished=TRUE WHERE run_id='producer'
                """);
        assertThat(publication.byEvidence(701, evidence).run()).isEqualTo("producer");
        jdbc.update("UPDATE ai_chat_run_attempt SET status='COMPLETED',finished_at=NOW() WHERE run_id='producer'");
        jdbc.update("UPDATE ai_chat_turn SET status='COMPLETED',finished_at=NOW(),active_run_id=NULL");
        jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(6,'chat','user','later')");
        new AiMessageContextRepository(jdbc).initialize(
                new AiMessageContextRepository.State("chat", 0, null, null, null, null),
                List.of(1L, 2L, 3L, 4L, 5L, 6L).stream().map(id -> new AiMessageContextRepository.Entry("chat", id)).toList(),
                701, "INITIAL");
        assertThat(publication.byId(701, ID, false).id()).isEqualTo(ID);
        for (String change : List.of(
                "UPDATE ai_chat_human_turn SET run_order=run_order+1",
                "DELETE FROM ai_chat_context_entry WHERE source_message_id=4",
                "UPDATE ai_chat_message SET content='changed' WHERE id=4",
                "UPDATE ai_chat_input SET decision='SKIPPED' WHERE continuation_id='c'",
                "UPDATE ai_chat_run_snapshot SET status='FAILED' WHERE run_id='producer'",
                "UPDATE ai_chat_run_attempt SET assistant_message_id=3 WHERE run_id='producer'",
                "UPDATE ai_chat_evidence_ref SET run_id='root'")) {
            tx.executeWithoutResult(status -> {
                status.setRollbackOnly();
                assertThat(jdbc.update(change)).as(change).isOne();
                assertThat(publication.byEvidence(701, evidence)).as(change).isNull();
                assertThat(publication.byId(701, ID, false)).as(change).isNull();
                assertThat(publication.byId(701, ID, true)).as(change).isNull();
            });
        }
    }
}
