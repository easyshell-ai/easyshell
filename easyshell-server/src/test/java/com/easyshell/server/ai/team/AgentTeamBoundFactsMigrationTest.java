package com.easyshell.server.ai.team;

import db.migration.V1_2_11_1__agent_team_bound_facts_guards;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

/** Direct SQL evidence: JSON truth/current resource proof remains the runtime/resource owner's contract. */
class AgentTeamBoundFactsMigrationTest {
    static final String COORD = "professional-coordinator-model-only-v1";
    static final String OPS = "professional-operations-model-only-v1";
    static final String SEC = "professional-security-model-only-v1";

    @Test void upgradePreservesGlobalConsultationAndAllOldInputGuards() {
        var source = AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.8.1").load().migrate();
        var j = new JdbcTemplate(source);
        AgentTeamConsultationMigrationTest.setup(j);
        Flyway.configure().dataSource(source).target("1.2.11.1").load().migrate();
        AgentTeamConsultationMigrationTest.planning(j);
        for (int slot = 1; slot <= 2; slot++) AgentTeamConsultationMigrationTest.child(j, slot);
        j.update("UPDATE ai_team_run SET state='FINISHED',outcome='COMPLETED',finished_at=CURRENT_TIMESTAMP WHERE id='r0'");
        j.update("UPDATE ai_team_work_item SET state='WAITING_CHILDREN',collaboration_stage='CONSULTING',active_run_id=NULL,lease_owner_id=NULL,lease_expires_at=NULL WHERE id='root'");
        for (int slot = 1; slot <= 2; slot++) AgentTeamConsultationMigrationTest.expert(j, slot);
        AgentTeamConsultationMigrationTest.summary(j, false);
        assertThat(j.queryForObject("SELECT count(*) FROM ai_team_call WHERE call_kind='MODEL'", Integer.class)).isEqualTo(4);
        assertThat(j.queryForObject("SELECT scope_membership_revision FROM ai_team_work_item WHERE id='root'", Long.class)).isNull();
        assertThatThrownBy(() -> j.update("UPDATE ai_team_model_input SET input_json='changed' WHERE id='planning-input'")).hasStackTraceContaining("MODEL_INPUT_IMMUTABLE");
        assertThatThrownBy(() -> j.update("DELETE FROM ai_team_model_input WHERE id='planning-input'")).hasStackTraceContaining("MODEL_INPUT_RETAINED");
    }

    @Test void boundPlanningAndChildShareCaptureAndKeepOldCallAndMessageTriggers() {
        var j = fresh(); office(j, true); root(j, "root", "resource"); input(j, "planning-input", "root", 3, null);
        AgentTeamConsultationMigrationTest.run(j, "r0", "root");
        j.update("UPDATE ai_team_work_item SET active_run_id='r0',state='RUNNING',lease_owner_id='worker',lease_expires_at=DATEADD('HOUR',1,CURRENT_TIMESTAMP),fence_token=1 WHERE id='root'");
        AgentTeamConsultationMigrationTest.model(j, "c0", "root", "r0", "PLANNING", "planning-input", "p0", COORD, null);
        AgentTeamConsultationMigrationTest.planning(j);
        child(j, "child1", "digest", 2, "resource");
        assertThat(j.queryForObject("SELECT scope_captured_at=(SELECT scope_captured_at FROM ai_team_work_item WHERE id='root') FROM ai_team_work_item WHERE id='child1'", Boolean.class)).isTrue();
        j.update("INSERT INTO ai_team_run(id,session_id,topic_id,work_item_id,attempt,state,created_at) VALUES('r1','s','t','child1',1,'QUEUED',CURRENT_TIMESTAMP)");
        j.update("UPDATE ai_team_work_item SET active_run_id='r1' WHERE id='child1'");
        j.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,parent_call_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,reservation_id,reserved_model_calls,reserved_tokens,settlement_state,created_at,model_phase,requester_work_item_id,recipient_participant_id,root_admission_fence,root_cancellation_generation,started_at) VALUES('q1','s','t','child1','r1','c0','CONSULTATION','RUNNING','scope-child1',1,'p0',?,'p0','digest','q-res',0,0,'RESERVED',CURRENT_TIMESTAMP,NULL,'root','p1',1,0,CURRENT_TIMESTAMP)", COORD);
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,payload_json,sender_kind,sender_participant_id,sender_agent_identity_id,initiator_user_id,provenance_type,work_item_id,run_id,call_id,consultation_call_id) VALUES('s','assistant','question',2,'t','CONSULTATION_REQUEST',1,'{}','AGENT','p0',?,1,'AGENT_RUN','child1','r1','q1','q1')", COORD);
        j.update("UPDATE ai_chat_session SET last_message_seq=2 WHERE id='s'");
        input(j, "expert-input", "child1", 3, "planning-input");
        assertThat(j.queryForObject("SELECT count(*) FROM information_schema.triggers WHERE trigger_name IN ('trg_b3_ai_team_call','trg_b3_ai_chat_message') AND event_manipulation='INSERT'", Integer.class)).isEqualTo(2);
        assertThatThrownBy(() -> j.update("UPDATE ai_team_work_item SET scope_membership_revision=1 WHERE id='root'")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("UPDATE ai_team_work_item SET collaboration_stage='SUMMARIZING' WHERE id='root'")).hasStackTraceContaining("B3_STAGE");
        root(j, "other-root", "resource"); input(j, "other-input", "other-root", 3, null);
        assertThatThrownBy(() -> input(j, "cross-root", "child1", 3, "other-input")).hasStackTraceContaining("B4_RELATION");
    }

    @Test void rejectsForgedBindingMissingRepresentativeAndWrongVersions() {
        var missing = fresh(); office(missing, false);
        assertThatThrownBy(() -> root(missing, "root", "resource")).hasStackTraceContaining("B4_RELATION");
        var forged = fresh(); office(forged, true);
        assertThatThrownBy(() -> root(forged, "root", "other-resource")).hasStackTraceContaining("B4_RELATION");
        root(forged, "root", "resource");
        assertThatThrownBy(() -> input(forged, "wrong-version", "root", 2, null)).hasStackTraceContaining("B4_RELATION");
        assertThatThrownBy(() -> input(forged, "unknown-version", "root", 4, null)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> forged.update("UPDATE ai_team_participant SET role='COORDINATOR' WHERE id='representative'")).isInstanceOf(Exception.class);
    }

    @Test void rejectsChildDigestVersionBindingAndCaptureMismatch() {
        var j = fresh(); office(j, true); root(j, "root", "resource"); input(j, "planning-input", "root", 3, null);
        AgentTeamConsultationMigrationTest.run(j, "r0", "root");
        j.update("UPDATE ai_team_work_item SET active_run_id='r0',state='RUNNING',lease_owner_id='worker',lease_expires_at=DATEADD('HOUR',1,CURRENT_TIMESTAMP),fence_token=1 WHERE id='root'");
        AgentTeamConsultationMigrationTest.model(j, "c0", "root", "r0", "PLANNING", "planning-input", "p0", COORD, null);
        AgentTeamConsultationMigrationTest.planning(j);
        assertThatThrownBy(() -> child(j, "bad-digest", "forged", 2, "resource")).hasStackTraceContaining("B4_RELATION");
        assertThatThrownBy(() -> child(j, "bad-version", "digest", 1, "resource")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> child(j, "bad-binding", "digest", 2, "other-resource")).hasStackTraceContaining("B4_RELATION");
        String sql = childSql().replace("?,scope_captured_at,scope_snapshot_json", "?,DATEADD('SECOND',1,scope_captured_at),scope_snapshot_json");
        final String badTime = sql;
        assertThatThrownBy(() -> j.update(badTime, "bad-time", "scope-bad-time", 2, "digest", "resource")).hasStackTraceContaining("B4_RELATION");
    }

    @Test void previousTriggerTamperingFailsBeforeJavaDdlAndGeneratedSqlIsPublic() {
        var source = AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.11").load().migrate();
        var j = new JdbcTemplate(source);
        j.execute("DROP TRIGGER trg_b3_ai_team_work_item");
        assertThatThrownBy(() -> Flyway.configure().dataSource(source).target("1.2.11.1").load().migrate()).hasStackTraceContaining("B4_PREVIOUS_TRIGGER_EVENTS");
        assertThat(j.queryForObject("SELECT count(*) FROM information_schema.check_constraints WHERE constraint_name='ck_team_work_shape_b3'", Integer.class)).isEqualTo(1);
        assertThat(V1_2_11_1__agent_team_bound_facts_guards.previousMysqlTriggerHashes()).hasSize(4).allSatisfy((name, hash) -> assertThat(hash).matches("[0-9a-f]{64}"));
        assertThat(V1_2_11_1__agent_team_bound_facts_guards.mysqlStatements()).hasSize(14).allSatisfy(sql -> assertThat(sql).doesNotContain("BINARY_PLACEHOLDER", "DROP TRIGGER", "REPAIR"));
    }

    @Test void frozenPreviousDefinitionsMatchActualV8GeneratorAndCheckShape() throws Exception {
        Class<?> old = db.migration.V1_2_8_1__agent_team_consultation_guards.class;
        for (String table : java.util.List.of("ai_team_work_item", "ai_team_model_input")) {
            for (String operation : java.util.List.of("Insert", "Update")) {
                // Test-only reflection: production V11 never accesses private migration generators.
                var method = old.getDeclaredMethod("mysql" + operation, String.class);
                method.setAccessible(true);
                String sql = (String) method.invoke(null, table);
                String name = "trg_b3_" + table + "_" + operation.toLowerCase(java.util.Locale.ROOT);
                assertThat(V1_2_11_1__agent_team_bound_facts_guards.definitionHash(sql.substring(sql.indexOf("BEGIN "))))
                        .as(name).isEqualTo(V1_2_11_1__agent_team_bound_facts_guards.previousMysqlTriggerHashes().get(name));
            }
        }
        var original = old.getDeclaredMethod("workCheck"); original.setAccessible(true);
        var frozen = V1_2_11_1__agent_team_bound_facts_guards.class.getDeclaredMethod("oldWorkCheck"); frozen.setAccessible(true);
        assertThat(frozen.invoke(null)).isEqualTo(original.invoke(null));
        var before = old.getDeclaredMethod("inputPredicate", String.class); before.setAccessible(true);
        var after = V1_2_11_1__agent_team_bound_facts_guards.class.getDeclaredMethod("oldInputPredicate", String.class); after.setAccessible(true);
        assertThat(after.invoke(null, "NEW")).isEqualTo(before.invoke(null, "NEW"));
    }

    static JdbcTemplate fresh() {
        var source = AgentTeamLedgerMigrationTest.source();
        Flyway.configure().dataSource(source).target("1.2.11.1").load().migrate();
        return new JdbcTemplate(source);
    }

    static void office(JdbcTemplate j, boolean representative) {
        for (String id : java.util.List.of("resource", "other-resource"))
            j.update("INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,created_at) VALUES(?,'HOST',?,1,'Host','host',CURRENT_TIMESTAMP)", id, id);
        j.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,mode,runtime_mode,resource_agent_id) VALUES('s',1,'B4',0,'GROUP','CONSULTATION_V1','resource')");
        String[] seats = {"coordinator", "operations", "security"};
        for (int i = 0; i < seats.length; i++) {
            String identity = "professional-" + seats[i] + "-model-only-v1", key = "team." + seats[i] + ".model-only.v1";
            j.update("INSERT INTO ai_team_identity(id,kind,registration_key,template_ref,state,display_name,created_at) VALUES(?,'PROFESSIONAL',?,?,'ACTIVE','Professional',CURRENT_TIMESTAMP)", identity, key, key);
            j.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,template_ref,role,state,display_name_snapshot,joined_at) VALUES(?,'s','AGENT',?,'PROFESSIONAL',?,?,'ACTIVE','Professional',CURRENT_TIMESTAMP)", "p" + i, identity, key, i == 0 ? "COORDINATOR" : "EXPERT");
        }
        if (representative) {
            j.update("INSERT INTO ai_team_identity(id,kind,registration_key,resource_agent_id,state,display_name,created_at) VALUES('ri','RESOURCE','resource-registration','resource','ACTIVE','Host',CURRENT_TIMESTAMP)");
            j.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,resource_agent_id,role,state,display_name_snapshot,joined_at) VALUES('representative','s','AGENT','ri','RESOURCE','resource','RESOURCE_REPRESENTATIVE','ACTIVE','Host',CURRENT_TIMESTAMP)");
        }
        j.update("UPDATE ai_chat_session SET coordinator_participant_id='p0',team_schema_version=1,team_enabled_at=CURRENT_TIMESTAMP,last_message_seq=1 WHERE id='s'");
        j.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES('t','s','B4','p0','OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        j.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES('rec','s',1,'SEND_MESSAGE','key',1,'request',1,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        j.update("INSERT INTO ai_chat_message(session_id,role,content,message_seq,topic_id,kind,payload_schema_version,sender_kind,sender_user_id,initiator_user_id,provenance_type,reception_operation_id) VALUES('s','user','question',1,'t','TEXT',1,'USER',1,1,'USER_SUBMISSION','rec')");
    }

    static void root(JdbcTemplate j, String id, String binding) {
        j.update("INSERT INTO ai_team_work_item(id,session_id,topic_id,root_work_item_id,recipient_participant_id,coordinator_participant_id,execution_owner_id,initiator_user_id,state,scope_snapshot_id,scope_schema_version,scope_digest,scope_captured_at,scope_snapshot_json,binding_resource_agent_id,scope_membership_revision,budget_json,max_model_calls,max_tokens,max_calls,max_depth,max_rounds,max_children,deadline_at,created_at,updated_at,execution_plan,collaboration_stage) VALUES(?,'s','t',?,'p0','p0','p0',1,'QUEUED',?,2,'digest',TIMESTAMP '2026-11-14 00:00:00','{}',?,0,'{}',4,10000,6,1,1,2,DATEADD('HOUR',1,CURRENT_TIMESTAMP),CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'ONE_ROUND_TWO_EXPERTS','PLANNING')", id, id, "scope-" + id, binding);
    }

    static String childSql() {
        return "INSERT INTO ai_team_work_item(id,session_id,topic_id,parent_work_item_id,root_work_item_id,depth,consultation_round,recipient_participant_id,coordinator_participant_id,execution_owner_id,initiator_user_id,state,scope_snapshot_id,scope_schema_version,scope_digest,scope_captured_at,scope_snapshot_json,binding_resource_agent_id,scope_membership_revision,parent_scope_snapshot_id,budget_json,max_model_calls,max_tokens,max_calls,deadline_at,created_at,updated_at,execution_plan,collaboration_stage,child_slot,root_cancellation_generation,source_planning_call_id,source_decision_digest,parent_reservation_id,parent_reserved_model_calls,parent_reserved_tokens,parent_settlement_state,parent_settlement_revision) SELECT ?,session_id,topic_id,id,id,1,1,'p1',coordinator_participant_id,'p1',initiator_user_id,'QUEUED',?,?,?,scope_captured_at,scope_snapshot_json,?,scope_membership_revision,scope_snapshot_id,'{}',1,1000,2,deadline_at,created_at,updated_at,execution_plan,'CONSULTING',1,0,'c0','decision','parent-res',1,100,'RESERVED',0 FROM ai_team_work_item WHERE id='root'";
    }

    static void child(JdbcTemplate j, String id, String digest, int version, String binding) { j.update(childSql(), id, "scope-" + id, version, digest, binding); }

    static void input(JdbcTemplate j, String id, String work, int version, String base) {
        boolean expert = base != null;
        long source = j.queryForObject("SELECT id FROM ai_chat_message WHERE provenance_type='USER_SUBMISSION'", Long.class);
        j.update("INSERT INTO ai_team_model_input(id,session_id,topic_id,work_item_id,source_message_id,message_cutoff_seq,speaker_participant_id,speaker_agent_identity_id,template_ref,template_version,config_schema_version,config_json,input_schema_version,input_json,input_digest,config_digest,token_counter,input_token_count,max_input_tokens,max_output_tokens,timeout_millis,created_at,model_phase,base_input_id,consultation_call_id,source_planning_call_id,source_decision_digest) VALUES(?,'s','t',?,?,1,?,?,?,'v1',1,'{}',?,'{}','digest','config','counter',10,1000,50,1000,CURRENT_TIMESTAMP,?,?,?,?,?)", id, work, source, expert ? "p1" : "p0", expert ? OPS : COORD, expert ? "team.operations.model-only.v1" : "team.coordinator.model-only.v1", version, expert ? "EXPERT" : "PLANNING", base, expert ? "q1" : null, expert ? "c0" : null, expert ? "decision" : null);
    }
}
