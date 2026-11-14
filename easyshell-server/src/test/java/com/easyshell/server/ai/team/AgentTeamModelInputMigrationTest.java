package com.easyshell.server.ai.team;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

class AgentTeamModelInputMigrationTest {
    @Test void upgradeRetainsUnboundCallsButForbidsTheirExecutionAndResults() {
        var source=AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.5.1").load().migrate();
        var j=new JdbcTemplate(source);
        AgentTeamLedgerMigrationTest.fixtures(j);
        AgentTeamLedgerMigrationTest.work(j,"w");
        AgentTeamLedgerMigrationTest.run(j,"r","w",1);
        AgentTeamLedgerMigrationTest.call(j,"c","w","r");
        AgentTeamLedgerMigrationTest.work(j,"history-work");
        AgentTeamLedgerMigrationTest.run(j,"history-run","history-work",1);
        AgentTeamLedgerMigrationTest.call(j,"history-success","history-work","history-run");
        AgentTeamLedgerMigrationTest.complete(j,"history-success");
        var flyway=Flyway.configure().dataSource(source).target("1.2.6.1").load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(2);
        assertThat(flyway.info().current().getVersion().toString()).isEqualTo("1.2.6.1");
        assertThat(j.queryForObject("SELECT model_input_id FROM ai_team_call WHERE id='c'",String.class)).isNull();
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET status='RUNNING',started_at=CURRENT_TIMESTAMP WHERE id='c'")).hasStackTraceContaining("MODEL_INPUT_REQUIRED");
        assertThatThrownBy(()->AgentTeamLedgerMigrationTest.complete(j,"c")).hasStackTraceContaining("MODEL_INPUT_REQUIRED");
        assertThatThrownBy(()->AgentTeamLedgerMigrationTest.call(j,"new","w","r")).hasStackTraceContaining("MODEL_INPUT_REQUIRED");
        j.update("UPDATE ai_team_call SET usage_revision=1,usage_status='REPORTED',usage_json='{\"tokens\":25}',settled_tokens=25 WHERE id='history-success'");
        assertThat(j.queryForObject("SELECT settled_tokens FROM ai_team_call WHERE id='history-success'",Long.class)).isEqualTo(25L);
    }

    @Test void inputIsImmutableUniqueWorkBoundAndRequiredBeforeCallInsert() {
        var source=AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.6.1").load().migrate();
        var j=new JdbcTemplate(source);
        AgentTeamLedgerMigrationTest.fixtures(j); AgentTeamLedgerMigrationTest.work(j,"w"); AgentTeamLedgerMigrationTest.run(j,"r","w",1);
        j.update("UPDATE ai_chat_session SET coordinator_participant_id='p',team_schema_version=1,team_enabled_at=CURRENT_TIMESTAMP,last_message_seq=1 WHERE id='s'");
        j.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES('rec','s',1,'SEND_MESSAGE','key',1,'request',1,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,sender_kind,sender_user_id,initiator_user_id,provenance_type,reception_operation_id) VALUES('s','user','source',1,'t','TEXT',1,'USER',1,1,'USER_SUBMISSION','rec')");
        long sourceId=j.queryForObject("SELECT id FROM ai_chat_message WHERE session_id='s'",Long.class);
        assertThatThrownBy(()->insert(j,"future",sourceId,2)).hasStackTraceContaining("MODEL_INPUT_INELIGIBLE");
        assertThatThrownBy(()->insert(j,"missing",sourceId+100,1)).hasStackTraceContaining("MODEL_INPUT_INELIGIBLE");
        insert(j,"input",sourceId,1);
        assertThatThrownBy(()->j.update("DELETE FROM ai_team_model_input WHERE id='input'")).hasStackTraceContaining("MODEL_INPUT_RETAINED");
        assertThatThrownBy(()->insert(j,"duplicate",sourceId,1)).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_model_input SET input_json='rewritten' WHERE id='input'")).hasStackTraceContaining("MODEL_INPUT_IMMUTABLE");
        assertThatThrownBy(()->j.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,reservation_id,reserved_model_calls,reserved_tokens,settlement_state,created_at,model_input_id) VALUES('bad','s','t','w','r','MODEL','QUEUED','scope-w',1,'p','i','p','digest','bad-reservation',1,50,'RESERVED',CURRENT_TIMESTAMP,'missing')")).isInstanceOf(Exception.class);
        j.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,reservation_id,reserved_model_calls,reserved_tokens,settlement_state,created_at,model_input_id) VALUES('c','s','t','w','r','MODEL','QUEUED','scope-w',1,'p','i','p','digest','reservation',1,50,'RESERVED',CURRENT_TIMESTAMP,'input')");
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET model_input_id=NULL WHERE id='c'")).hasStackTraceContaining("MODEL_INPUT_IMMUTABLE");
        assertThatThrownBy(()->j.update("DELETE FROM ai_team_model_input WHERE id='input'")).isInstanceOf(Exception.class);
    }

    @Test void systemAgentAndOtherUserSourcesCannotCaptureInput() {
        var source=AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.5.1").load().migrate();
        var j=new JdbcTemplate(source);
        AgentTeamLedgerMigrationTest.fixtures(j); AgentTeamLedgerMigrationTest.work(j,"w");
        AgentTeamLedgerMigrationTest.run(j,"r","w",1); AgentTeamLedgerMigrationTest.call(j,"c","w","r"); AgentTeamLedgerMigrationTest.complete(j,"c");
        AgentTeamLedgerMigrationTest.message(j,"c",1,"p");
        j.update("INSERT INTO ai_team_event(id,session_id,seq,schema_version,type,actor_kind,actor_producer,payload_json,occurred_at) VALUES('source-event','s',1,1,'message.created','SYSTEM','SESSION_SERVICE','{}',CURRENT_TIMESTAMP)");
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,sender_kind,sender_producer,provenance_type,source_event_id) VALUES('s','system','system',2,'t','TEXT',1,'SYSTEM','SESSION_SERVICE','SYSTEM_EVENT','source-event')");
        j.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES('other-rec','s',2,'SEND_MESSAGE','key',1,'request',1,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,sender_kind,sender_user_id,initiator_user_id,provenance_type,reception_operation_id) VALUES('s','user','other',3,'t','TEXT',1,'USER',2,2,'USER_SUBMISSION','other-rec')");
        j.update("UPDATE ai_chat_session SET coordinator_participant_id='p',team_schema_version=1,team_enabled_at=CURRENT_TIMESTAMP,last_message_seq=3 WHERE id='s'");
        Flyway.configure().dataSource(source).target("1.2.6.1").load().migrate();
        for(Long id:j.queryForList("SELECT id FROM ai_chat_message WHERE session_id='s'",Long.class)) {
            assertThatThrownBy(()->insert(j,"rejected-"+id,id,3)).hasStackTraceContaining("MODEL_INPUT_INELIGIBLE");
        }
    }

    static void insert(JdbcTemplate j,String id,long source,long cutoff) {
        j.update("INSERT INTO ai_team_model_input(id,session_id,topic_id,work_item_id,source_message_id,message_cutoff_seq,speaker_participant_id,speaker_agent_identity_id,template_ref,template_version,config_schema_version,config_json,input_schema_version,input_json,input_digest,config_digest,token_counter,input_token_count,max_input_tokens,max_output_tokens,timeout_millis,created_at) VALUES(?,'s','t','w',?,?,'p','i','controlled-template','v1',1,'{}',1,'{}','input-digest','config-digest','synthetic-counter',10,100,50,1000,CURRENT_TIMESTAMP)",id,source,cutoff);
    }
}
