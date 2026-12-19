package com.easyshell.server.ai.action;

import com.easyshell.server.ai.ops.AiOpsModels.PlanInput;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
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
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DraftReceiptsTest {
    private static final String DIGEST = "a".repeat(64);
    private final String draft = UUID.randomUUID().toString();
    private String key;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;

    @BeforeEach
    void setUp() throws Exception {
        var db = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(draft.getBytes(StandardCharsets.UTF_8)));
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(701,'receipt-owner','unused','USER',1)");
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('chat',701,'source',2),('task',701,'task',0)
                """);
        jdbc.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content) VALUES
                (9,'chat','user','original prompt'),(10,'chat','assistant','earlier suggestion')
                """);
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('h1','web','192.0.2.1',1)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('h1',3,1)");
    }

    private void accepted(String type, Map<String, Long> revisions) {
        jdbc.update("""
                INSERT INTO ai_chat_business_draft(draft_id,actor_id,submission_digest,step_key,step_ordinal,session_id,turn_id,
                    run_id,user_message_id,assistant_message_id,version,fields_json,targets_json,business_id,business_digest)
                VALUES(?,701,?,?,1,'chat','turn','producer',9,10,2,'{}',?,41,?)
                """, draft, "b".repeat(64), type,
                DraftInputs.encode(new DraftTargets.Snapshot(Map.of("h1", 3L), revisions)), DIGEST);
    }

    private String json() {
        return jdbc.queryForObject("""
                SELECT receipt_json FROM ai_chat_draft_receipt WHERE draft_id=? AND actor_id=701 AND session_id='chat'
                  AND turn_id='turn' AND producer_run_id='producer' AND assistant_message_id=10 AND draft_version=2
                  AND business_id=41 AND business_digest=? AND state='PENDING' AND run_id IS NULL
                """, String.class, draft, DIGEST);
    }

    private PlanInput clusterPlan() {
        jdbc.update("INSERT INTO cluster(id,name,membership_revision) VALUES(8,'west',2)");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(8,'h1')");
        accepted("OPS_PLAN", Map.of("8", jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=8", Long.class)));
        var plan = new PlanInput("Monitor", "Check CPU", "cluster", List.of("8"), List.of(), true, false,
                List.of("private-channel"), null, null, List.of(), List.of("https://example.test/?x=private"),
                true, List.of("HIGH"), "medium");
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(41,701,1,'Monitor',?,TRUE)
                """, DraftInputs.encode(plan));
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status,trigger_kind,requested_by,wake_version)
                VALUES('task',41,1,701,'PENDING','AUTO_CONFIGURE',701,1)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_plan_submission(actor_id,key_digest,request_digest,plan_id,submitted_version,configuration_session_id)
                VALUES(701,?,?,41,1,'task')
                """, key, DIGEST);
        return plan;
    }

    @Test
    void originalConfigurationRequiresTheSameSubmittedVersionAndClusterMembership() {
        var plan = clusterPlan();
        assertThatThrownBy(() -> DraftReceipts.plan(jdbc, 701, draft, 1, DIGEST, 41, 1, plan, "task"))
                .isInstanceOf(BusinessException.class);
        tx.executeWithoutResult(status -> {
            DraftReceipts.plan(jdbc, 701, draft, 2, DIGEST, 41, 1, plan, "task");
            assertThat(DraftReceipts.verified(jdbc, draft, 701).json()).isEqualTo(json());
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_draft_receipt", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT receipt_digest FROM ai_ops_plan_submission", String.class)).isNull();
        DraftReceipts.plan(jdbc, 701, draft, 2, DIGEST, 41, 1, plan, "task");
        assertThat(jdbc.queryForObject("SELECT receipt_digest FROM ai_ops_plan_submission", String.class))
                .matches("[0-9a-f]{64}").isNotEqualTo(DIGEST);
        assertThat(json()).contains("Check CPU", "\"configurationSessionId\":\"task\"", "\"planId\":41")
                .doesNotContain(draft, key, DIGEST, "HIGH", "private", "prompt", "suggestion");
        assertThat(jdbc.queryForObject("SELECT watch_at IS NULL FROM ai_chat_draft_receipt", Boolean.class)).isTrue();
        assertThat(DraftReceipts.verified(jdbc, draft, 702)).isNull();
        jdbc.update("UPDATE ai_ops_plan_submission SET submitted_version=2");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
        jdbc.update("UPDATE ai_ops_plan_submission SET submitted_version=1");
        jdbc.update("UPDATE cluster SET membership_revision=membership_revision+1 WHERE id=8");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
    }

    private void changedPlan() {
        var plan = clusterPlan();
        DraftReceipts.plan(jdbc, 701, draft, 2, DIGEST, 41, 1, plan, "task");
        jdbc.update("UPDATE ai_ops_plan SET name='Renamed',definition_json=?", DraftInputs.encode(plan).replace("Monitor", "Renamed"));
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNotNull();
        jdbc.update("UPDATE ai_ops_plan SET version=2,definition_json='{}'");
        jdbc.update("UPDATE ai_ops_start SET status='CANCELLED',error='AI_OPS_PLAN_CHANGED' WHERE session_id='task'");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('replacement',701,'updated',0)");
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status,trigger_kind,requested_by,wake_version)
                VALUES('replacement',41,2,701,'PENDING','AUTO_CONFIGURE',701,1)
                """);
        assertThat(DraftReceipts.verified(jdbc, draft, 701).json()).isEqualTo(json());
        assertThat(json()).contains("Check CPU", "\"configurationSessionId\":\"task\"", "\"submittedVersion\":1")
                .doesNotContain("replacement", "Renamed");
    }

    @Test
    void anEditedPlanRetainsOnlyTheOriginalSessionAndSubmittedVersion() {
        changedPlan();
        jdbc.update("UPDATE ai_ops_plan_submission SET submitted_version=2,configuration_session_id='replacement'");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
        jdbc.update("UPDATE ai_ops_plan_submission SET submitted_version=1,configuration_session_id='task'");
        jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id='task'");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
        jdbc.update("UPDATE ai_chat_session SET archived_at=NULL WHERE id='task'");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNotNull();
        jdbc.update("UPDATE ai_ops_plan SET deleted=TRUE");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
    }

    @Test
    void anEditedPlanCannotSubstituteReceiptTextOrReplaceTheOriginalProof() {
        changedPlan();
        String original = json();
        jdbc.update("UPDATE ai_chat_draft_receipt SET receipt_json=?", original.replace("Check CPU", "Different objective"));
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
        jdbc.update("UPDATE ai_chat_draft_receipt SET receipt_json=?", original);
        jdbc.update("UPDATE ai_ops_plan_submission SET receipt_digest=NULL");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
        jdbc.update("UPDATE ai_ops_plan_submission SET receipt_digest=?", DIGEST);
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
    }

    @Test
    void changedTargetsCannotPassByRewritingTheDraftToTheNewHostGeneration() {
        changedPlan();
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='h1'");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
        long revision = jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=8", Long.class);
        jdbc.update("UPDATE ai_chat_business_draft SET targets_json=?",
                DraftInputs.encode(new DraftTargets.Snapshot(Map.of("h1", 4L), Map.of("8", revision))));
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
    }

    @Test
    void originalProbeAccessSurvivesAnEditThatUnlinksItButNotLossOfOwnership() {
        accepted("OPS_PLAN", Map.of());
        var input = new PlanInput("Probe", "Review availability", "agent", List.of("h1"), List.of(17L), false,
                false, List.of(), null, null, List.of(), List.of(), true);
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(41,701,1,'Probe',?,FALSE)
                """, DraftInputs.encode(input));
        jdbc.update("""
                INSERT INTO ai_ops_plan_submission(actor_id,key_digest,request_digest,plan_id,submitted_version)
                VALUES(701,?,?,41,1)
                """, key, DIGEST);
        jdbc.update("""
                INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by)
                VALUES(17,'Endpoint','HTTP','https://example.test',60,5,701)
                """);
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(41,17,1,TRUE)");
        DraftReceipts.plan(jdbc, 701, draft, 2, DIGEST, 41, 1, input, null);
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNotNull();
        jdbc.update("UPDATE ai_ops_network_probe SET linked=FALSE,link_version=2 WHERE plan_id=41");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
        jdbc.update("UPDATE ai_ops_plan SET version=2,definition_json='{}'");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNotNull();
        jdbc.update("UPDATE monitor_probe SET created_by=702 WHERE id=17");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
    }

    @Test
    void scanKeepsOnlyVisibleAdmissionFieldsAndRechecksBothStoredAndLiveGenerations() {
        accepted("SECURITY_SCAN", Map.of());
        var scan = new HostSecurityScan();
        scan.setId(41L);
        scan.setActorUserId(701L);
        scan.setAiSessionId("task");
        scan.setRequestDigest(DIGEST);
        scan.setRequestSnapshotJson("""
                {"schemaVersion":1,"objective":"Final selection","scope":"token=private-value",
                 "targetAgentIds":["h1"],"agentKey":"private-agent","model":"selected","provider":"provider"}
                """);
        jdbc.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,submission_key_digest,
                    request_digest,status,request_snapshot_json) VALUES(41,'MANUAL',701,'task',?,?,'PENDING',?)
                """, key, DIGEST, scan.getRequestSnapshotJson());
        jdbc.update("INSERT INTO host_security_scan_target(scan_id,agent_id,generation) VALUES(41,'h1',3)");
        DraftReceipts.scan(jdbc, draft, 2, scan);
        assertThat(json()).contains("Final selection", "selected", "\"scanId\":41", "\"aiSessionId\":\"task\"")
                .doesNotContain("private", "agentKey", draft, key, DIGEST);
        assertThat(DraftReceipts.verified(jdbc, draft, 701).json()).isEqualTo(json());
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='h1'");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
        jdbc.update("UPDATE host_identity SET generation=3 WHERE agent_id='h1'");
        jdbc.update("UPDATE host_security_scan_target SET generation=4 WHERE scan_id=41");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
        jdbc.update("UPDATE host_security_scan_target SET generation=3 WHERE scan_id=41");
        jdbc.update("UPDATE ai_chat_draft_receipt SET receipt_json='{}'");
        assertThat(DraftReceipts.verified(jdbc, draft, 701)).isNull();
    }
}
