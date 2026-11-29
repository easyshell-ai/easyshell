package com.easyshell.server.ai.team;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

class AgentTeamConsultationMigrationTest {
    @Test void utcLeaseGuardsIgnoreSessionOffsetForConsultationAndRequestInserts() throws Exception {
        var source=AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.8.1").load().migrate();
        // A single physical connection preserves SET TIME ZONE across every statement/trigger.
        try(var connection=source.getConnection()) {
            var j=new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection,true));
            setup(j);planning(j);child(j,1);
            int seq=20;
            for(String offset:java.util.List.of("+09:00","-07:00","+00:00")) {
                j.execute("SET TIME ZONE '"+offset+"'");
                for(boolean future:java.util.List.of(true,false)) {
                    java.time.LocalDateTime expiry=java.time.LocalDateTime.ofInstant(java.time.Instant.now().plusSeconds(future?300:-300),java.time.ZoneOffset.UTC);
                    // LocalDateTime binding avoids java.sql.Timestamp/JVM-zone conversion in this proof.
                    try(var p=connection.prepareStatement("UPDATE ai_team_work_item SET lease_expires_at=? WHERE id='root'")) {p.setObject(1,expiry);p.executeUpdate();}
                    assertThat(j.queryForObject("SELECT lease_expires_at>"+db.migration.V1_2_8_1__agent_team_consultation_guards.utcNowSql(true)+" FROM ai_team_work_item WHERE id='root'",Boolean.class)).as("UTC lease comparison at "+offset).isEqualTo(future);
                    String qSql="INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,parent_call_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,reservation_id,reserved_model_calls,reserved_tokens,settlement_state,created_at,model_phase,requester_work_item_id,recipient_participant_id,root_admission_fence,root_cancellation_generation,started_at) SELECT 'probe-q',session_id,topic_id,work_item_id,run_id,parent_call_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,'probe-reservation',reserved_model_calls,reserved_tokens,settlement_state,created_at,model_phase,requester_work_item_id,recipient_participant_id,root_admission_fence,root_cancellation_generation,started_at FROM ai_team_call WHERE id='q1'";
                    if(future) assertThatThrownBy(()->j.update(qSql)).hasStackTraceContaining("uk_team_consultation_child");
                    else assertThatThrownBy(()->j.update(qSql)).hasStackTraceContaining("B3_RELATION");
                    String requestSql="INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,payload_json,sender_kind,sender_participant_id,sender_agent_identity_id,initiator_user_id,provenance_type,work_item_id,run_id,call_id,consultation_call_id) SELECT session_id,role,content,?,topic_id,kind,payload_schema_version,payload_json,sender_kind,sender_participant_id,sender_agent_identity_id,initiator_user_id,provenance_type,work_item_id,run_id,call_id,consultation_call_id FROM ai_chat_message WHERE call_id='q1'";
                    final int nextSeq=seq++;
                    if(future) assertThatThrownBy(()->j.update(requestSql,nextSeq)).hasStackTraceContaining("uk_team_call_message");
                    else assertThatThrownBy(()->j.update(requestSql,nextSeq)).hasStackTraceContaining("B3_RELATION");
                }
            }
        }
    }
    @Test void modelInputSchemaVersionTracksPhaseAndPreservesNumericBounds() {
        var j=fresh();setup(j);
        assertThat(j.queryForObject("SELECT input_schema_version FROM ai_team_model_input WHERE id='planning-input'",Integer.class)).isEqualTo(2);
        String clause=j.queryForObject("SELECT check_clause FROM information_schema.check_constraints WHERE constraint_name='ck_team_model_input_b3'",String.class);
        j.execute("CREATE TABLE input_version_probe AS SELECT * FROM ai_team_model_input WHERE 1=0");
        j.execute("ALTER TABLE input_version_probe ADD CONSTRAINT probe_input_bounds CHECK ("+clause+")");
        for(String phase:java.util.List.of("SINGLE","PLANNING","EXPERT","SUMMARY")) {
            int valid=phase.equals("SINGLE")?1:2;
            j.update("INSERT INTO input_version_probe SELECT * FROM ai_team_model_input WHERE id='planning-input'");
            j.update("UPDATE input_version_probe SET model_phase=?,input_schema_version=?",phase,valid);
            assertThatThrownBy(()->j.update("UPDATE input_version_probe SET input_schema_version=?",valid==1?2:1)).isInstanceOf(Exception.class);
            assertThatThrownBy(()->j.update("UPDATE input_version_probe SET config_schema_version=2")).isInstanceOf(Exception.class);
            assertThatThrownBy(()->j.update("UPDATE input_version_probe SET input_token_count=max_input_tokens+1")).isInstanceOf(Exception.class);
            j.update("DELETE FROM input_version_probe");
        }
    }
    @Test void oldSingleRemainsSingleAndRootOnly() {
        var source=AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.7.1").load().migrate();
        var j=new JdbcTemplate(source);
        AgentTeamLedgerMigrationTest.fixtures(j); AgentTeamLedgerMigrationTest.work(j,"old");
        Flyway.configure().dataSource(source).target("1.2.8.1").load().migrate();
        assertThat(j.queryForObject("SELECT runtime_mode FROM ai_chat_session WHERE id='s'",String.class)).isEqualTo("ROOT_ONLY");
        assertThat(j.queryForObject("SELECT execution_plan FROM ai_team_work_item WHERE id='old'",String.class)).isEqualTo("SINGLE_MODEL");
        assertThat(j.queryForObject("SELECT collaboration_stage FROM ai_team_work_item WHERE id='old'",String.class)).isEqualTo("NONE");
        assertThatThrownBy(()->j.update("UPDATE ai_chat_session SET runtime_mode='CONSULTATION_V1' WHERE id='s'")).hasStackTraceContaining("B3_IMMUTABLE");
    }
    @Test void historicalSingleCallsAcrossRunsDoNotCollideOnUpgrade() {
        var source=AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.5.1").load().migrate();
        var j=new JdbcTemplate(source); AgentTeamLedgerMigrationTest.fixtures(j); AgentTeamLedgerMigrationTest.work(j,"old");
        AgentTeamLedgerMigrationTest.run(j,"old-r1","old",1);AgentTeamLedgerMigrationTest.call(j,"old-c1","old","old-r1");
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='FAILED',finished_at=CURRENT_TIMESTAMP WHERE id='old-r1'");
        AgentTeamLedgerMigrationTest.run(j,"old-r2","old",2);AgentTeamLedgerMigrationTest.call(j,"old-c2","old","old-r2");
        Flyway.configure().dataSource(source).target("1.2.8.1").load().migrate();
        assertThat(j.queryForObject("SELECT count(*) FROM ai_team_call WHERE model_phase='SINGLE' AND model_work_item_id IS NULL",Integer.class)).isEqualTo(2);
    }

    @Test void planningTwoConsultationsRepliesAndSummaryUseOneFrozenChain() {
        var j=fresh(); setup(j); planning(j);
        for(int slot=1;slot<=2;slot++) child(j,slot);
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='COMPLETED',finished_at=CURRENT_TIMESTAMP WHERE id='r0'");
        j.update("UPDATE ai_team_work_item SET state='WAITING_CHILDREN',collaboration_stage='CONSULTING',active_run_id=NULL,lease_owner_id=NULL,lease_expires_at=NULL,children_admitted_total=2,rounds_started_total=1 WHERE id='root'");
        for(int slot=1;slot<=2;slot++) expert(j,slot);
        summary(j,false);
        assertThat(j.queryForObject("SELECT count(*) FROM ai_team_call WHERE call_kind='MODEL'",Integer.class)).isEqualTo(4);
        assertThat(j.queryForObject("SELECT count(*) FROM ai_team_call WHERE call_kind='CONSULTATION' AND model_input_id IS NULL AND model_phase IS NULL",Integer.class)).isEqualTo(2);
        assertThat(j.queryForObject("SELECT count(*) FROM ai_chat_message WHERE kind='CONSULTATION_REPLY'",Integer.class)).isEqualTo(2);
        assertThat(j.queryForObject("SELECT state FROM ai_team_work_item WHERE id='root'",String.class)).isEqualTo("FINISHED");
    }

    @Test void partialMissingUsesPersistedTerminalEvidenceAndOldCancellationIsRejected() {
        var j=fresh(); setup(j); planning(j); child(j,1); child(j,2);
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='COMPLETED',finished_at=CURRENT_TIMESTAMP WHERE id='r0'");
        j.update("UPDATE ai_team_work_item SET state='WAITING_CHILDREN',collaboration_stage='CONSULTING',active_run_id=NULL,lease_owner_id=NULL,lease_expires_at=NULL WHERE id='root'");
        expert(j,1);
        j.update("UPDATE ai_team_call SET status='FAILED',settlement_state='SETTLED',settlement_revision=1,finished_at=CURRENT_TIMESTAMP WHERE id='q2'");
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='FAILED',finished_at=CURRENT_TIMESTAMP WHERE id='r2'");
        j.update("UPDATE ai_team_work_item SET state='FINISHED',outcome='FAILED',collaboration_stage='FINISHED',parent_settlement_state='SETTLED',parent_settlement_revision=1 WHERE id='child2'");
        summary(j,true);
        assertThat(j.queryForObject("SELECT slot2_missing_reason FROM ai_team_model_input WHERE id='summary-input'",String.class)).isEqualTo("FAILED");
        var cancelled=fresh(); setup(cancelled); planning(cancelled); child(cancelled,1); child(cancelled,2);
        cancelled.update("UPDATE ai_team_work_item SET cancellation_generation=1 WHERE id='root'");
        assertThatThrownBy(()->expert(cancelled,1)).isInstanceOf(Exception.class);
    }

    @Test void directFinishAndConsultMentionsRemainRestricted() {
        var j=fresh(); setup(j); planning(j);
        assertThatThrownBy(()->j.update("UPDATE ai_team_work_item SET collaboration_stage='SUMMARIZING' WHERE id='root'")).hasStackTraceContaining("B3_STAGE");
        assertThatThrownBy(()->j.update("UPDATE ai_team_work_item SET state='WAITING_CHILDREN',collaboration_stage='CONSULTING',active_run_id=NULL WHERE id='root'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_work_item SET child_slot=1 WHERE id='root'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET call_kind='CONSULTATION',model_phase=NULL,model_input_id=NULL WHERE id='c0'")).isInstanceOf(Exception.class);
        long user=j.queryForObject("SELECT id FROM ai_chat_message WHERE provenance_type='USER_SUBMISSION'",Long.class);
        assertThatThrownBy(()->j.update("INSERT INTO ai_team_message_mention(session_id,message_id,participant_id,purpose,ordinal) VALUES('s',?,'p1','CONSULT',0)",user)).hasStackTraceContaining("B3_RELATION");
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='COMPLETED',finished_at=CURRENT_TIMESTAMP WHERE id='r0'");
        j.update("UPDATE ai_team_work_item SET state='FINISHED',outcome='COMPLETED',collaboration_stage='FINISHED',active_run_id=NULL,lease_owner_id=NULL,lease_expires_at=NULL WHERE id='root'");
        assertThat(j.queryForObject("SELECT collaboration_stage FROM ai_team_work_item WHERE id='root'",String.class)).isEqualTo("FINISHED");
        assertThatThrownBy(()->j.update("UPDATE ai_team_work_item SET collaboration_stage='PLANNING' WHERE id='root'")).isInstanceOf(Exception.class);
    }
    @Test void reviewAdmissionPauseAndCanonicalEnumsAreRejectedBeforeResults() {
        var j=fresh();setup(j);planning(j);child(j,1);child(j,2);
        j.update("UPDATE ai_team_run SET state='RUNNING',started_at=CURRENT_TIMESTAMP WHERE id='r1'");
        j.update("UPDATE ai_team_work_item SET state='RUNNING',lease_owner_id='expert',lease_expires_at=DATEADD('HOUR',1,CURRENT_TIMESTAMP),fence_token=1 WHERE id='child1'");
        assertThatThrownBy(()->model(j,"premature","child1","r1","EXPERT","expert-input1","p1","i1","q1")).hasStackTraceContaining("B3_RELATION");
        assertThatThrownBy(()->input(j,"early-summary","root","SUMMARY","p0","i0","planning-input",null,new Object[]{null,null,true})).isInstanceOf(Exception.class);
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='COMPLETED',finished_at=CURRENT_TIMESTAMP WHERE id='r0'");
        j.update("UPDATE ai_team_work_item SET state='WAITING_CHILDREN',collaboration_stage='CONSULTING',active_run_id=NULL,lease_owner_id=NULL,lease_expires_at=NULL WHERE id='root'");
        model(j,"e1","child1","r1","EXPERT","expert-input1","p1","i1","q1");
        j.update("UPDATE ai_team_work_item SET state='PAUSED' WHERE id='root'");
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET status='RUNNING',started_at=CURRENT_TIMESTAMP WHERE id='e1'")).hasStackTraceContaining("B3_RELATION");
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET status='SUCCEEDED',settlement_state='SETTLED',settlement_revision=1,finished_at=CURRENT_TIMESTAMP WHERE id='q1'")).hasStackTraceContaining("B3_CANCELLATION_GENERATION");
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET model_phase='expert' WHERE id='e1'")).isInstanceOf(Exception.class);
        assertThatThrownBy(()->j.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,runtime_mode) VALUES('bad-mode',1,'bad',0,'consultation_v1')")).hasStackTraceContaining("B3_ENUM");
    }
    @Test void invalidPlanningUnknownUsageRetainsReservationAndCancellationNeedsEvidence() {
        var j=fresh();setup(j);
        j.update("UPDATE ai_team_call SET status='FAILED',finished_at=CURRENT_TIMESTAMP,settled_model_calls=1,settled_tokens=0,settlement_revision=1,usage_status='UNKNOWN',usage_json='{\"status\":\"UNKNOWN\"}',error_reason='INVALID_PLANNING_RESULT' WHERE id='c0'");
        assertThat(j.queryForObject("SELECT settlement_state FROM ai_team_call WHERE id='c0'",String.class)).isEqualTo("RESERVED");
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET usage_json=NULL WHERE id='c0'")).isInstanceOf(Exception.class);
        var q=fresh();setup(q);planning(q);child(q,1);child(q,2);
        assertThatThrownBy(()->q.update("UPDATE ai_team_call SET status='CANCELLED',settlement_state='SETTLED',settlement_revision=1,finished_at=CURRENT_TIMESTAMP WHERE id='q1'")).hasStackTraceContaining("B3_CANCEL_EVIDENCE");
        q.update("UPDATE ai_team_work_item SET cancellation_generation=1,state='CANCELLING' WHERE id='root'");
        q.update("UPDATE ai_team_call SET status='CANCELLED',settlement_state='SETTLED',settlement_revision=1,finished_at=CURRENT_TIMESTAMP,error_reason='CANCEL_REQUESTED' WHERE id='q1'");
        assertThatThrownBy(()->q.update("UPDATE ai_team_call SET status='SUCCEEDED',settlement_state='SETTLED',settlement_revision=1,finished_at=CURRENT_TIMESTAMP WHERE id='q2'")).isInstanceOf(Exception.class);
    }
    @Test void consultationCannotBeInsertedAsCancelledWithoutInitialRunningAdmission() {
        var j=fresh();setup(j);planning(j);child(j,1);
        // Reuse the real Q relationship; the new row must fail before the duplicate-child UNIQUE.
        assertThatThrownBy(()->j.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,parent_call_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,reservation_id,reserved_model_calls,reserved_tokens,settlement_state,settlement_revision,created_at,finished_at,model_phase,requester_work_item_id,recipient_participant_id,root_admission_fence,root_cancellation_generation) SELECT 'forged-cancel',session_id,topic_id,work_item_id,run_id,parent_call_id,call_kind,'CANCELLED',scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,'forged-reservation',0,0,'SETTLED',1,created_at,CURRENT_TIMESTAMP,NULL,requester_work_item_id,recipient_participant_id,root_admission_fence,root_cancellation_generation FROM ai_team_call WHERE id='q1'"))
                .hasStackTraceContaining("B3_RELATION");
    }

    static JdbcTemplate fresh() { var s=AgentTeamLedgerMigrationTest.source(); Flyway.configure().dataSource(s).target("1.2.8.1").load().migrate();return new JdbcTemplate(s); }
    static void setup(JdbcTemplate j) {
        j.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,runtime_mode) VALUES('s',1,'B3',0,'CONSULTATION_V1')");
        for(int i=0;i<3;i++) {
            j.update("INSERT INTO ai_team_identity(id,kind,registration_key,state,display_name,created_at) VALUES(?,'PROFESSIONAL',?,'ACTIVE','Synthetic',CURRENT_TIMESTAMP)","i"+i,"controlled:"+i);
            j.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,role,state,display_name_snapshot,joined_at) VALUES(?,'s','AGENT',?,'PROFESSIONAL',?,'ACTIVE','Synthetic',CURRENT_TIMESTAMP)","p"+i,"i"+i,i==0?"COORDINATOR":"EXPERT");
        }
        j.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES('t','s','B3','p0','OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        j.update("UPDATE ai_chat_session SET coordinator_participant_id='p0',team_schema_version=1,team_enabled_at=CURRENT_TIMESTAMP,last_message_seq=1 WHERE id='s'");
        j.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES('rec','s',1,'SEND_MESSAGE','key',1,'request',1,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,sender_kind,sender_user_id,initiator_user_id,provenance_type,reception_operation_id) VALUES('s','user','question',1,'t','TEXT',1,'USER',1,1,'USER_SUBMISSION','rec')");
        j.update("INSERT INTO ai_team_work_item(id,session_id,topic_id,root_work_item_id,recipient_participant_id,coordinator_participant_id,execution_owner_id,initiator_user_id,state,scope_snapshot_id,scope_schema_version,scope_digest,scope_captured_at,scope_snapshot_json,budget_json,max_model_calls,max_tokens,max_calls,max_depth,max_rounds,max_children,deadline_at,created_at,updated_at,execution_plan,collaboration_stage) VALUES('root','s','t','root','p0','p0','p0',1,'QUEUED','scope-root',1,'digest',CURRENT_TIMESTAMP,'{}','{}',4,10000,6,1,1,2,DATEADD('HOUR',1,CURRENT_TIMESTAMP),CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'ONE_ROUND_TWO_EXPERTS','PLANNING')");
        input(j,"planning-input","root","PLANNING","p0","i0",null,null,null);
        run(j,"r0","root");
        j.update("UPDATE ai_team_work_item SET active_run_id='r0',state='RUNNING',lease_owner_id='worker',lease_expires_at=DATEADD('HOUR',1,CURRENT_TIMESTAMP),fence_token=1 WHERE id='root'");
        model(j,"c0","root","r0","PLANNING","planning-input","p0","i0",null);
    }
    static void planning(JdbcTemplate j) {
        j.update("UPDATE ai_team_call SET status='SUCCEEDED',started_at=CURRENT_TIMESTAMP,finished_at=CURRENT_TIMESTAMP,settlement_state='SETTLED',settlement_revision=1,settled_model_calls=1,settled_tokens=10,decision_schema_version=1,decision_json='{\"type\":\"CONSULT\"}',decision_digest='decision' WHERE id='c0'");
        assertThatThrownBy(()->j.update("UPDATE ai_team_call SET decision_json='changed' WHERE id='c0'")).hasStackTraceContaining("B3_DECISION_IMMUTABLE");
        assertThatThrownBy(()->model(j,"duplicate-phase","root","r0","PLANNING","planning-input","p0","i0",null)).isInstanceOf(Exception.class);
    }
    static void child(JdbcTemplate j,int slot) {
        String w="child"+slot,r="r"+slot,q="q"+slot;
        j.update("INSERT INTO ai_team_work_item(id,session_id,topic_id,parent_work_item_id,root_work_item_id,depth,consultation_round,recipient_participant_id,coordinator_participant_id,execution_owner_id,initiator_user_id,state,scope_snapshot_id,scope_schema_version,scope_digest,scope_captured_at,scope_snapshot_json,parent_scope_snapshot_id,budget_json,max_model_calls,max_tokens,max_calls,deadline_at,created_at,updated_at,execution_plan,collaboration_stage,child_slot,root_cancellation_generation,source_planning_call_id,source_decision_digest,parent_reservation_id,parent_reserved_model_calls,parent_reserved_tokens,parent_settlement_state,parent_settlement_revision) VALUES(?,'s','t','root','root',1,1,?,'p0',?,1,'QUEUED',?,1,'digest',CURRENT_TIMESTAMP,'{}','scope-root','{}',1,1000,2,DATEADD('HOUR',1,CURRENT_TIMESTAMP),CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'ONE_ROUND_TWO_EXPERTS','CONSULTING',?,0,'c0','decision',?,1,100,'RESERVED',0)",w,"p"+slot,"p"+slot,"scope-"+w,slot,"parent-reservation"+slot);
        j.update("INSERT INTO ai_team_run(id,session_id,topic_id,work_item_id,attempt,state,created_at) VALUES(?,'s','t',?,1,'QUEUED',CURRENT_TIMESTAMP)",r,w);
        j.update("UPDATE ai_team_work_item SET active_run_id=? WHERE id=?",r,w);
        j.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,parent_call_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,reservation_id,reserved_model_calls,reserved_tokens,settlement_state,created_at,model_phase,requester_work_item_id,recipient_participant_id,root_admission_fence,root_cancellation_generation,started_at) VALUES(?,'s','t',?,?,'c0','CONSULTATION','RUNNING',?,1,'p0','i0','p0','question-digest',?,0,0,'RESERVED',CURRENT_TIMESTAMP,NULL,'root',?,1,0,CURRENT_TIMESTAMP)",q,w,r,"scope-"+w,"q-reservation"+slot,"p"+slot);
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,payload_json,sender_kind,sender_participant_id,sender_agent_identity_id,initiator_user_id,provenance_type,work_item_id,run_id,call_id,consultation_call_id) VALUES('s','assistant','bounded question',?,'t','CONSULTATION_REQUEST',1,'{}','AGENT','p0','i0',1,'AGENT_RUN',?,?,?,?)",slot+1,w,r,q,q);
        long msg=j.queryForObject("SELECT id FROM ai_chat_message WHERE call_id=?",Long.class,q);
        j.update("INSERT INTO ai_team_message_mention(session_id,message_id,participant_id,purpose,ordinal) VALUES('s',?,?,'CONSULT',0)",msg,"p"+slot);
        j.update("UPDATE ai_chat_session SET last_message_seq=? WHERE id='s'",slot+1);
        input(j,"expert-input"+slot,w,"EXPERT","p"+slot,"i"+slot,"planning-input",q,null);
    }
    static void expert(JdbcTemplate j,int slot) {
        String w="child"+slot,r="r"+slot,q="q"+slot,e="e"+slot;
        j.update("UPDATE ai_team_run SET state='RUNNING',started_at=CURRENT_TIMESTAMP WHERE id=?",r);
        j.update("UPDATE ai_team_work_item SET state='RUNNING',lease_owner_id='expert-worker',lease_expires_at=DATEADD('HOUR',1,CURRENT_TIMESTAMP),fence_token=1 WHERE id=?",w);
        model(j,e,w,r,"EXPERT","expert-input"+slot,"p"+slot,"i"+slot,q);
        AgentTeamLedgerMigrationTest.complete(j,e);
        long request=j.queryForObject("SELECT id FROM ai_chat_message WHERE call_id=?",Long.class,q);
        long seq=3+slot;
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,payload_json,sender_kind,sender_participant_id,sender_agent_identity_id,initiator_user_id,provenance_type,work_item_id,run_id,call_id,consultation_call_id,reply_to_message_id) VALUES('s','assistant','expert answer',?,'t','CONSULTATION_REPLY',1,'{}','AGENT',?,?,1,'AGENT_RUN',?,?,?,?,?)",seq,"p"+slot,"i"+slot,w,r,e,q,request);
        j.update("UPDATE ai_team_call SET status='SUCCEEDED',settlement_state='SETTLED',settlement_revision=1,finished_at=CURRENT_TIMESTAMP WHERE id=?",q);
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='COMPLETED',finished_at=CURRENT_TIMESTAMP WHERE id=?",r);
        j.update("UPDATE ai_team_work_item SET state='FINISHED',outcome='COMPLETED',collaboration_stage='FINISHED',parent_settlement_state='SETTLED',parent_settlement_revision=1 WHERE id=?",w);
        j.update("UPDATE ai_chat_session SET last_message_seq=? WHERE id='s'",seq);
    }
    static void summary(JdbcTemplate j,boolean missing) {
        Long reply1=j.queryForObject("SELECT id FROM ai_chat_message WHERE call_id='e1'",Long.class);
        Long reply2=missing?null:j.queryForObject("SELECT id FROM ai_chat_message WHERE call_id='e2'",Long.class);
        input(j,"summary-input","root","SUMMARY","p0","i0","planning-input",null,new Object[]{reply1,reply2,missing});
        j.update("UPDATE ai_team_work_item SET state='QUEUED',collaboration_stage='SUMMARIZING' WHERE id='root'");
        run(j,"summary-run","root");
        j.update("UPDATE ai_team_work_item SET state='RUNNING',active_run_id='summary-run',fence_token=2,lease_owner_id='summary-worker',lease_expires_at=DATEADD('HOUR',1,CURRENT_TIMESTAMP) WHERE id='root'");
        model(j,"c3","root","summary-run","SUMMARY","summary-input","p0","i0",null);
        AgentTeamLedgerMigrationTest.complete(j,"c3");
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='COMPLETED',finished_at=CURRENT_TIMESTAMP WHERE id='summary-run'");
        j.update("UPDATE ai_team_work_item SET state='FINISHED',outcome=?,collaboration_stage='FINISHED' WHERE id='root'",missing?"PARTIAL":"COMPLETED");
    }
    static void run(JdbcTemplate j,String r,String w) {j.update("INSERT INTO ai_team_run(id,session_id,topic_id,work_item_id,attempt,state,created_at,started_at) VALUES(?,'s','t',?,?,'RUNNING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",r,w,r.equals("r0")?1:2);}
    static void model(JdbcTemplate j,String id,String w,String r,String phase,String input,String speaker,String identity,String parent) {
        long fence=phase.equals("SUMMARY")?2:1;
        j.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,parent_call_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,reservation_id,reserved_model_calls,reserved_tokens,settlement_state,created_at,model_phase,model_input_id) VALUES(?,'s','t',?,?,?,'MODEL','QUEUED',?,?,?,?,?,'digest',?,1,100,'RESERVED',CURRENT_TIMESTAMP,?,?)",id,w,r,parent,"scope-"+w,fence,speaker,identity,speaker,"reservation-"+id,phase,input);
    }
    static void input(JdbcTemplate j,String id,String w,String phase,String speaker,String identity,String base,String q,Object[] summary) {
        long src=j.queryForObject("SELECT id FROM ai_chat_message WHERE provenance_type='USER_SUBMISSION'",Long.class);
        long cutoff=j.queryForObject("SELECT last_message_seq FROM ai_chat_session WHERE id='s'",Long.class);
        String extra="";Object[] tail=new Object[0];
        if(summary!=null) {extra=",slot1_child_work_item_id,slot1_consultation_call_id,slot1_expert_call_id,slot1_reply_message_id,slot2_child_work_item_id,slot2_consultation_call_id,slot2_expert_call_id,slot2_reply_message_id,slot2_missing_reason";tail=new Object[]{"child1","q1","e1",summary[0],"child2","q2",Boolean.TRUE.equals(summary[2])?null:"e2",summary[1],Boolean.TRUE.equals(summary[2])?"FAILED":null};}
        java.util.List<Object> args=new java.util.ArrayList<>(java.util.Arrays.asList(id,w,src,cutoff,speaker,identity,phase,base,q,base==null?null:"c0",base==null?null:"decision"));args.addAll(java.util.Arrays.asList(tail));
        j.update("INSERT INTO ai_team_model_input(id,session_id,topic_id,work_item_id,source_message_id,message_cutoff_seq,speaker_participant_id,speaker_agent_identity_id,template_ref,template_version,config_schema_version,config_json,input_schema_version,input_json,input_digest,config_digest,token_counter,input_token_count,max_input_tokens,max_output_tokens,timeout_millis,created_at,model_phase,base_input_id,consultation_call_id,source_planning_call_id,source_decision_digest"+extra+") VALUES(?,'s','t',?,?,?,?,?,'controlled','v1',1,'{}',2,'{}','digest','config','counter',10,1000,50,1000,CURRENT_TIMESTAMP,?,?,?,?,?"+",?".repeat(tail.length)+")",args.toArray());
    }
}
