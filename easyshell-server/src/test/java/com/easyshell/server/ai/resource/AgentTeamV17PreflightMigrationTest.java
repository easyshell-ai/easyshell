package com.easyshell.server.ai.resource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

/** Real V16.1 -> V17 preflight. MySQL requires its own fresh guard-only schema. */
class AgentTeamV17PreflightMigrationTest {
    @Test void h2DuplicateFailsBeforeAnyV17Ddl() {
        prove(new DriverManagerDataSource("jdbc:h2:mem:preflight_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
    }
    @Test @EnabledIfEnvironmentVariable(named="EASYSHELL_RESOURCE_MYSQL_URL",matches="(?s).+")
    void mysqlDuplicateFailsBeforeAnyV17Ddl() throws Exception {
        var source=new GuardedResourceMySqlDataSource();
        try(var c=source.getConnection()){source.requireGuardOnly(c);}
        prove(source);
    }
    private static void prove(DataSource source) {
        Flyway.configure().dataSource(source).baselineOnMigrate(true).baselineVersion("0").target("1.2.16.1").cleanDisabled(true).load().migrate();
        var j=new JdbcTemplate(source);
        fixture(j);
        var calls=j.queryForList("SELECT * FROM ai_team_call ORDER BY id");
        var work=j.queryForList("SELECT * FROM ai_team_work_item ORDER BY id");
        var inputs=j.queryForList("SELECT * FROM ai_team_model_input ORDER BY id");
        var tables=j.queryForList("SELECT UPPER(table_name) FROM information_schema.tables WHERE UPPER(table_schema)=UPPER(?) ORDER BY 1",String.class,schema(j));
        var columns=j.queryForList("SELECT UPPER(table_name),UPPER(column_name) FROM information_schema.columns WHERE UPPER(table_schema)=UPPER(?) ORDER BY 1,2",schema(j));
        var constraints=j.queryForList("SELECT UPPER(table_name),UPPER(constraint_name) FROM information_schema.table_constraints WHERE UPPER(constraint_schema)=UPPER(?) ORDER BY 1,2",schema(j));
        var triggers=j.queryForList("SELECT UPPER(trigger_name) FROM information_schema.triggers WHERE UPPER(trigger_schema)=UPPER(?) ORDER BY 1",String.class,schema(j));
        var v17=Flyway.configure().dataSource(source).target("1.2.17").cleanDisabled(true).load();
        assertThatThrownBy(v17::migrate).hasStackTraceContaining("SINGLE_MODEL_EXISTING_DUPLICATE");
        assertThat(j.queryForList("SELECT * FROM ai_team_call ORDER BY id")).isEqualTo(calls);
        assertThat(j.queryForList("SELECT * FROM ai_team_work_item ORDER BY id")).isEqualTo(work);
        assertThat(j.queryForList("SELECT * FROM ai_team_model_input ORDER BY id")).isEqualTo(inputs);
        assertThat(j.queryForList("SELECT UPPER(table_name) FROM information_schema.tables WHERE UPPER(table_schema)=UPPER(?) ORDER BY 1",String.class,schema(j))).isEqualTo(tables);
        assertThat(j.queryForList("SELECT UPPER(table_name),UPPER(column_name) FROM information_schema.columns WHERE UPPER(table_schema)=UPPER(?) ORDER BY 1,2",schema(j))).isEqualTo(columns);
        assertThat(j.queryForList("SELECT UPPER(table_name),UPPER(constraint_name) FROM information_schema.table_constraints WHERE UPPER(constraint_schema)=UPPER(?) ORDER BY 1,2",schema(j))).isEqualTo(constraints);
        assertThat(j.queryForList("SELECT UPPER(trigger_name) FROM information_schema.triggers WHERE UPPER(trigger_schema)=UPPER(?) ORDER BY 1",String.class,schema(j))).isEqualTo(triggers);
        String history=source instanceof GuardedResourceMySqlDataSource?"`flyway_schema_history`":"\"flyway_schema_history\"";
        String version=source instanceof GuardedResourceMySqlDataSource?"`version`":"\"version\"";
        String success=source instanceof GuardedResourceMySqlDataSource?"`success`":"\"success\"";
        assertThat(j.queryForObject("SELECT COUNT(*) FROM "+history+" WHERE "+version+"='1.2.17' AND "+success+"=TRUE",Integer.class)).isZero();
        // Flyway may persist a failed V17 history entry on non-transactional DDL
        // databases. Never repair it or mutate/delete the conflicting data here.
        int failed=j.queryForObject("SELECT COUNT(*) FROM "+history+" WHERE "+version+"='1.2.17' AND "+success+"=FALSE",Integer.class);
        assertThat(failed).isBetween(0,1);
        System.out.println("V17 preflight retained duplicate rows; schema unchanged; failed Flyway V17 records="+failed);
    }
    private static String schema(JdbcTemplate j) {return j.queryForObject("SELECT "+(j.getDataSource() instanceof GuardedResourceMySqlDataSource?"DATABASE()":"CURRENT_SCHEMA()"),String.class);}
    private static void fixture(JdbcTemplate j) {
        var now=LocalDateTime.now().minusMinutes(1);var deadline=now.plusHours(2);
        j.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('s',1,'fixture',0)");
        j.update("INSERT INTO ai_team_identity(id,kind,registration_key,template_ref,state,display_name,created_at) VALUES('i','PROFESSIONAL','team.coordinator.model-only.v1','team.coordinator.model-only.v1','ACTIVE','Coordinator',?)",now);
        j.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,template_ref,role,state,display_name_snapshot,joined_at) VALUES('p','s','AGENT','i','PROFESSIONAL','team.coordinator.model-only.v1','COORDINATOR','ACTIVE','Coordinator',?)",now);
        j.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES('t','s','topic','p','OPEN',?,?)",now,now);
        j.update("UPDATE ai_chat_session SET mode='GROUP',coordinator_participant_id='p',team_schema_version=1,team_enabled_at=?,last_message_seq=1 WHERE id='s'",now);
        j.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES('reception','s',1,'SEND_MESSAGE','digest',1,'request',1,'ACCEPTED',?,?,?,?)",now,now,deadline,deadline);
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,payload_json,sender_kind,sender_user_id,initiator_user_id,provenance_type,reception_operation_id) VALUES('s','user','synthetic',1,'t','TEXT',1,'{}','USER',1,1,'USER_SUBMISSION','reception')");
        j.update("INSERT INTO ai_team_work_item(id,session_id,topic_id,root_work_item_id,recipient_participant_id,coordinator_participant_id,execution_owner_id,initiator_user_id,state,scope_snapshot_id,scope_schema_version,scope_digest,scope_captured_at,scope_snapshot_json,budget_json,max_model_calls,max_tokens,max_calls,deadline_at,created_at,updated_at,routing_version) VALUES('w','s','t','w','p','p','p',1,'QUEUED','scope',1,'digest',?,'{}','{}',2,100,2,?,?,?,2)",now,deadline,now,now);
        j.update("INSERT INTO ai_team_model_input(id,session_id,topic_id,work_item_id,source_message_id,message_cutoff_seq,speaker_participant_id,speaker_agent_identity_id,template_ref,template_version,config_schema_version,config_json,input_schema_version,input_json,input_digest,config_digest,token_counter,input_token_count,max_input_tokens,max_output_tokens,timeout_millis,created_at) SELECT 'input','s','t','w',id,message_seq,'p','i','team.coordinator.model-only.v1','v1',1,'{}',1,'{}','digest','configdigest','fixture-counter',10,80,20,30000,? FROM ai_chat_message WHERE reception_operation_id='reception'",now);
        j.update("INSERT INTO ai_team_run(id,session_id,topic_id,work_item_id,attempt,state,created_at,started_at) VALUES('run','s','t','w',1,'RUNNING',?,?)",now,now);
        j.update("UPDATE ai_team_work_item SET state='RUNNING',active_run_id='run',lease_owner_id='worker',lease_expires_at=?,fence_token=1,reserved_model_calls=2,reserved_tokens=100,calls_admitted_total=2 WHERE id='w'",deadline);
        for(String id:new String[]{"call-a","call-b"}) j.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,reservation_id,reserved_model_calls,reserved_tokens,settlement_state,created_at,model_input_id) VALUES(?,'s','t','w','run','MODEL','QUEUED','scope',1,'p','i','p','digest',?,1,50,'RESERVED',?,'input')",id,"reservation-"+id,now);
    }
}
