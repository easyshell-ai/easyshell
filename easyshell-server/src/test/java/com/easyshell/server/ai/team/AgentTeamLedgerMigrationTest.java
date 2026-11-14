package com.easyshell.server.ai.team;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class AgentTeamLedgerMigrationTest {
    @Test void upgradePreservesP3aUserProvenanceAndHistoricalUnknownAuthors() {
        var source=source();
        Flyway.configure().dataSource(source).target("1.2.4.1").load().migrate();
        var j=new JdbcTemplate(source);
        fixtures(j);
        j.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES('orphan','tool','old')");
        j.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES('rec','s',1,'SEND_MESSAGE','digest',1,'request',1,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,sender_kind,sender_user_id,provenance_type,reception_operation_id) VALUES('s','user','hello',1,'t','TEXT',1,'USER',1,'USER_SUBMISSION','rec')");
        var f=Flyway.configure().dataSource(source).target("1.2.5.1").load();
        assertThat(f.migrate().migrationsExecuted).isEqualTo(2);
        assertThat(f.info().current().getVersion().toString()).isEqualTo("1.2.5.1");
        assertThat(j.queryForObject("SELECT count(*) FROM ai_chat_message WHERE work_item_id IS NULL AND run_id IS NULL AND call_id IS NULL",Integer.class)).isEqualTo(2);
        assertThat(j.queryForObject("SELECT sender_kind FROM ai_chat_message WHERE session_id='orphan'",String.class)).isNull();
        assertThat(j.queryForObject("SELECT sender_user_id FROM ai_chat_message WHERE session_id='s'",Long.class)).isEqualTo(1L);
    }

    @Test void modelLedgerEnforcesChainSpeakerSingleRunBudgetsAndImmutableCore() {
        var source=source();
        Flyway.configure().dataSource(source).target("1.2.5.1").load().migrate();
        var j=new JdbcTemplate(source);
        fixtures(j); work(j,"w"); run(j,"r","w",1); call(j,"c","w","r");
        assertThatThrownBy(()->run(j,"second-active","w",2)).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_work_item SET reserved_tokens=-1 WHERE id='w'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_work_item SET lease_expires_at=NULL WHERE id='w'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_work_item SET scope_snapshot_json='rewritten' WHERE id='w'")).hasStackTraceContaining("LEDGER_IMMUTABLE");
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET call_kind='TOOL' WHERE id='c'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET speaker_agent_identity_id='fake' WHERE id='c'")).hasStackTraceContaining("LEDGER_IMMUTABLE");
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET scope_snapshot_id='fake' WHERE id='c'")).hasStackTraceContaining("LEDGER_IMMUTABLE");
        assertThatThrownBy(()->message(j,"c",1,"p")).hasStackTraceContaining("LEDGER_RESULT_INELIGIBLE");
        complete(j,"c");
        message(j,"c",1,"p");
        assertThatThrownBy(()->message(j,"c",2,"p")).isInstanceOf(Exception.class);
        long messageId=j.queryForObject("SELECT id FROM ai_chat_message WHERE call_id='c'",Long.class);
        j.update("INSERT INTO ai_team_event(id,session_id,seq,schema_version,type,topic_id,actor_kind,actor_participant_id,actor_agent_identity_id,payload_json,occurred_at) VALUES('result-event','s',1,1,'message.created','t','AGENT','p','i',?,CURRENT_TIMESTAMP)","{\"messageId\":\""+messageId+"\",\"messageSeq\":\"1\"}");
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='COMPLETED',finished_at=CURRENT_TIMESTAMP WHERE id='r'");
        j.update("UPDATE ai_team_work_item SET state='FINISHED',outcome='COMPLETED' WHERE id='w'");
        assertThat(j.queryForObject("SELECT actor_agent_identity_id FROM ai_team_event WHERE id='result-event'",String.class)).isEqualTo("i");
        assertThat(j.queryForObject("SELECT outcome FROM ai_team_work_item WHERE id='w'",String.class)).isEqualTo("COMPLETED");
        assertThatThrownBy(()->j.update("UPDATE ai_team_work_item SET state='finished' WHERE id='w'")).hasStackTraceContaining("LEDGER_TERMINAL");
        assertThatThrownBy(()->j.update("UPDATE ai_team_run SET state='finished' WHERE id='r'")).hasStackTraceContaining("LEDGER_TERMINAL");
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET settlement_state='settled' WHERE id='c'")).hasStackTraceContaining("LEDGER_SETTLEMENT");
        assertThatThrownBy(()->message(j,"c",2,"p")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_chat_message SET call_id=NULL WHERE session_id='s'")).hasStackTraceContaining("LEDGER_IMMUTABLE");
        assertThatThrownBy(()->j.update("DELETE FROM ai_team_call WHERE id='c'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET status='RUNNING',finished_at=NULL,settlement_state='RESERVED',settlement_revision=0,settled_model_calls=0,settled_tokens=0 WHERE id='c'")).hasStackTraceContaining("LEDGER_TERMINAL");
    }

    @Test void completeSpeakerFkAndFenceRejectFabricatedOrLateResult() {
        var source=source();
        Flyway.configure().dataSource(source).target("1.2.5.1").load().migrate();
        var j=new JdbcTemplate(source);
        fixtures(j); work(j,"w"); run(j,"r","w",1); call(j,"c","w","r"); complete(j,"c");
        j.update("INSERT INTO ai_team_identity(id,kind,registration_key,state,display_name,created_at) VALUES('other','PROFESSIONAL','controlled:other','ACTIVE','Other',CURRENT_TIMESTAMP)");
        j.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,role,state,display_name_snapshot,joined_at) VALUES('other-seat','s','AGENT','other','PROFESSIONAL','EXPERT','ACTIVE','Other',CURRENT_TIMESTAMP)");
        assertThatThrownBy(()->message(j,"c",1,"other-seat")).isInstanceOf(Exception.class);
        j.update("UPDATE ai_team_work_item SET fence_token=2 WHERE id='w'");
        assertThatThrownBy(()->message(j,"c",1,"p")).hasStackTraceContaining("LEDGER_RESULT_INELIGIBLE");
        assertThatThrownBy(()->j.update("UPDATE ai_team_work_item SET state='FINISHED',outcome=NULL WHERE id='w'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_run SET state='FINISHED',outcome=NULL,finished_at=CURRENT_TIMESTAMP WHERE id='r'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET settlement_state='RESERVED',settled_tokens=1 WHERE id='c'")).isInstanceOf(Exception.class);
    }

    @Test void unknownUsageKeepsTokenReservationAndReportedOverageIsNotTruncated() {
        var source=source();
        Flyway.configure().dataSource(source).target("1.2.5.1").load().migrate();
        var j=new JdbcTemplate(source);
        fixtures(j); work(j,"w"); run(j,"r","w",1); call(j,"c","w","r");
        j.update("UPDATE ai_team_call SET status='SUCCEEDED',finished_at=CURRENT_TIMESTAMP,settled_model_calls=1,settlement_revision=1,usage_status='UNKNOWN',usage_json='{\"status\":\"UNKNOWN\"}' WHERE id='c'");
        message(j,"c",1,"p");
        assertThat(j.queryForObject("SELECT reserved_tokens FROM ai_team_call WHERE id='c'",Long.class)).isEqualTo(50L);
        assertThat(j.queryForObject("SELECT settlement_state FROM ai_team_call WHERE id='c'",String.class)).isEqualTo("RESERVED");
        j.update("UPDATE ai_team_call SET usage_status='REPORTED',usage_revision=1,usage_json='{\"tokens\":150}',settled_tokens=150,settlement_state='SETTLED',settlement_revision=2 WHERE id='c'");
        j.update("UPDATE ai_team_work_item SET consumed_tokens=150,reserved_tokens=0 WHERE id='w'");
        assertThat(j.queryForObject("SELECT settled_tokens FROM ai_team_call WHERE id='c'",Long.class)).isEqualTo(150L);
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET settled_tokens=149 WHERE id='c'")).hasStackTraceContaining("LEDGER_REVISION");
        work(j,"unknown-work"); run(j,"unknown-run","unknown-work",1); call(j,"unknown-call","unknown-work","unknown-run");
        j.update("UPDATE ai_team_call SET status='UNKNOWN',finished_at=CURRENT_TIMESTAMP WHERE id='unknown-call'");
        assertThat(j.queryForObject("SELECT settled_model_calls FROM ai_team_call WHERE id='unknown-call'",Long.class)).isZero();
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET settled_model_calls=1,settlement_revision=1 WHERE id='unknown-call'")).isInstanceOf(Exception.class);
    }

    @Test void successfulCallCannotPublishFromQueuedOrSupersededRun() {
        var source=source();
        Flyway.configure().dataSource(source).target("1.2.5.1").load().migrate();
        var j=new JdbcTemplate(source);
        fixtures(j); work(j,"w"); run(j,"r","w",1); call(j,"c","w","r"); complete(j,"c");
        j.update("UPDATE ai_team_run SET state='QUEUED' WHERE id='r'");
        assertThatThrownBy(()->message(j,"c",1,"p")).hasStackTraceContaining("LEDGER_RESULT_INELIGIBLE");
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='PARTIAL',finished_at=CURRENT_TIMESTAMP WHERE id='r'");
        run(j,"next-run","w",2);
        j.update("UPDATE ai_team_run SET state='RUNNING',started_at=CURRENT_TIMESTAMP WHERE id='next-run'");
        j.update("UPDATE ai_team_work_item SET active_run_id='next-run' WHERE id='w'");
        assertThatThrownBy(()->message(j,"c",1,"p")).hasStackTraceContaining("LEDGER_RESULT_INELIGIBLE");
    }

    @Test void notSentIsFailedSettledConsumesCallAndReleasesTokensWithoutProviderUsage() {
        var source=source();
        Flyway.configure().dataSource(source).target("1.2.5.1").load().migrate();
        var j=new JdbcTemplate(source);
        fixtures(j); work(j,"w"); run(j,"r","w",1); call(j,"c","w","r");
        j.update("UPDATE ai_team_work_item SET reserved_model_calls=1,reserved_tokens=50,calls_admitted_total=1 WHERE id='w'");
        String notSent="usage_status='NOT_SENT',settlement_state='SETTLED',settled_model_calls=1,settled_tokens=0,settlement_revision=1,finished_at=CURRENT_TIMESTAMP,usage_json='{\"status\":\"NOT_SENT\"}'";
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET status='SUCCEEDED',"+notSent+" WHERE id='c'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET status='UNKNOWN',"+notSent+" WHERE id='c'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET status='FAILED',"+notSent+",usage_json=NULL WHERE id='c'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET status='FAILED',"+notSent+",settled_model_calls=0 WHERE id='c'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET status='FAILED',"+notSent+",settled_tokens=1 WHERE id='c'")).isInstanceOf(Exception.class);
        j.update("UPDATE ai_team_call SET status='FAILED',"+notSent+" WHERE id='c'");
        j.update("UPDATE ai_team_work_item SET reserved_model_calls=0,reserved_tokens=0,consumed_model_calls=1 WHERE id='w'");
        assertThat(j.queryForObject("SELECT calls_admitted_total FROM ai_team_work_item WHERE id='w'",Long.class)).isEqualTo(1L);
        assertThat(j.queryForObject("SELECT consumed_model_calls FROM ai_team_work_item WHERE id='w'",Long.class)).isEqualTo(1L);
        assertThat(j.queryForObject("SELECT reserved_tokens FROM ai_team_work_item WHERE id='w'",Long.class)).isZero();
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET usage_status='REPORTED' WHERE id='c'")).hasStackTraceContaining("LEDGER_USAGE");
        assertThatThrownBy(()->message(j,"c",1,"p")).hasStackTraceContaining("LEDGER_RESULT_INELIGIBLE");
    }

    @Test void lifecycleEventsAcceptOnlyExactContractTypesAndActualSpeakerRelations() {
        var source=source();
        Flyway.configure().dataSource(source).target("1.2.5.1").load().migrate();
        var j=new JdbcTemplate(source);
        fixtures(j); work(j,"w"); run(j,"r","w",1); call(j,"c","w","r");
        int seq=1;
        for(String type:java.util.List.of("work_item.changed","run.changed","call.changed")) {
            // Actor is selected from the persisted call speaker, never a caller-provided name.
            j.update("INSERT INTO ai_team_event(id,session_id,seq,schema_version,type,topic_id,actor_kind,actor_participant_id,actor_agent_identity_id,payload_json,occurred_at) SELECT ?,session_id,?,1,?,topic_id,'AGENT',speaker_participant_id,speaker_agent_identity_id,?,CURRENT_TIMESTAMP FROM ai_team_call WHERE id='c'",type,seq++,type,"{\"callId\":\"c\",\"workItemId\":\"w\",\"runId\":\"r\",\"revision\":\"0\"}");
        }
        assertThat(j.queryForObject("SELECT count(*) FROM ai_team_event WHERE actor_participant_id='p' AND actor_agent_identity_id='i'",Integer.class)).isEqualTo(3);
        assertThatThrownBy(()->j.update("INSERT INTO ai_team_event(id,session_id,seq,schema_version,type,actor_kind,actor_producer,payload_json,occurred_at) VALUES('arbitrary','s',4,1,'arbitrary.changed','SYSTEM','SESSION_SERVICE','{}',CURRENT_TIMESTAMP)")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("INSERT INTO ai_team_event(id,session_id,seq,schema_version,type,actor_kind,actor_participant_id,actor_agent_identity_id,payload_json,occurred_at) VALUES('forged','s',5,1,'call.changed','AGENT','p','fake','{}',CURRENT_TIMESTAMP)")).isInstanceOf(Exception.class);
    }

    static DriverManagerDataSource source() { return new DriverManagerDataSource("jdbc:h2:mem:ledger_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa",""); }
    static void fixtures(JdbcTemplate j) {
        j.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('s',1,'test',0)");
        j.update("INSERT INTO ai_team_identity(id,kind,registration_key,state,display_name,created_at) VALUES('i','PROFESSIONAL','controlled:test','ACTIVE','Coordinator',CURRENT_TIMESTAMP)");
        j.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,role,state,display_name_snapshot,joined_at) VALUES('p','s','AGENT','i','PROFESSIONAL','COORDINATOR','ACTIVE','Coordinator',CURRENT_TIMESTAMP)");
        j.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES('t','s','topic','p','OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
    }
    static void work(JdbcTemplate j,String id) {
        j.update("INSERT INTO ai_team_work_item(id,session_id,topic_id,root_work_item_id,recipient_participant_id,coordinator_participant_id,execution_owner_id,initiator_user_id,state,scope_snapshot_id,scope_schema_version,scope_digest,scope_captured_at,scope_snapshot_json,budget_json,max_model_calls,max_tokens,max_calls,deadline_at,created_at,updated_at) VALUES(?,'s','t',?,'p','p','p',1,'QUEUED',?,1,'digest',CURRENT_TIMESTAMP,'{}','{}',2,100,2,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",id,id,"scope-"+id);
    }
    static void run(JdbcTemplate j,String id,String work,int attempt) {
        j.update("INSERT INTO ai_team_run(id,session_id,topic_id,work_item_id,attempt,state,created_at) VALUES(?,'s','t',?,?,'QUEUED',CURRENT_TIMESTAMP)",id,work,attempt);
    }
    static void call(JdbcTemplate j,String id,String work,String run) {
        j.update("UPDATE ai_team_run SET state='RUNNING',started_at=COALESCE(started_at,CURRENT_TIMESTAMP) WHERE id=?",run);
        j.update("UPDATE ai_team_work_item SET active_run_id=?,state='RUNNING',lease_owner_id='worker',lease_expires_at=CURRENT_TIMESTAMP,fence_token=1 WHERE id=?",run,work);
        j.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,reservation_id,reserved_model_calls,reserved_tokens,settlement_state,created_at) VALUES(?,'s','t',?,?,'MODEL','QUEUED',?,1,'p','i','p','digest',?,1,50,'RESERVED',CURRENT_TIMESTAMP)",id,work,run,"scope-"+work,"reservation-"+id);
    }
    static void complete(JdbcTemplate j,String id) { j.update("UPDATE ai_team_call SET status='SUCCEEDED',started_at=CURRENT_TIMESTAMP,finished_at=CURRENT_TIMESTAMP,settlement_state='SETTLED',settlement_revision=1,settled_model_calls=1,settled_tokens=20 WHERE id=?",id); }
    static void message(JdbcTemplate j,String call,long seq,String speaker) {
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,sender_kind,sender_participant_id,sender_agent_identity_id,initiator_user_id,provenance_type,work_item_id,run_id,call_id) VALUES('s','assistant','answer',?,'t','RESULT',1,'AGENT',?,'i',1,'AGENT_RUN','w','r',?)",seq,speaker,call);
    }
}
