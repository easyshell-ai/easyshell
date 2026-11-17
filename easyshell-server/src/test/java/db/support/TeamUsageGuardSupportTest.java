package db.support;

import org.junit.jupiter.api.Test;
import java.sql.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises support-installed triggers without loading any versioned migration. */
class TeamUsageGuardSupportTest {
    @Test void slotRelationAndImmutableSettlementSurviveWithoutMigrationClasses() throws Exception {
        try (var c = connection()) {
            sql(c, "CREATE TABLE ai_team_work_item(id varchar PRIMARY KEY,routing_version int,routing_plan_id varchar,root_work_item_id varchar,budget_mode varchar)");
            sql(c, "CREATE TABLE ai_team_model_budget(root_work_item_id varchar PRIMARY KEY,max_calls bigint,max_tokens bigint)");
            sql(c, "CREATE TABLE ai_team_routing_target(plan_id varchar,work_item_id varchar,ordinal int)");
            sql(c, "CREATE TABLE ai_team_delegation(tool_call_id varchar,parent_work_item_id varchar,child_work_item_id varchar,budget_root_work_item_id varchar,reserved_tokens bigint)");
            sql(c, "CREATE TABLE ai_team_call(id varchar,work_item_id varchar,call_kind varchar,settlement_state varchar,settled_tokens bigint,reserved_tokens bigint)");
            sql(c, "CREATE TABLE ai_team_model_slot(id varchar PRIMARY KEY,budget_root_work_item_id varchar,work_item_id varchar,delegation_tool_call_id varchar,model_call_id varchar,reserved_tokens bigint,budget_mode varchar,settled boolean,generation bigint)");
            sql(c, "INSERT INTO ai_team_work_item VALUES('root',2,NULL,'root','ACTUAL_USAGE')");
            sql(c, "INSERT INTO ai_team_model_budget VALUES('root',1,0)");
            sql(c, TeamUsageGuardSupport.h2Trigger("slot_guard", "ai_team_model_slot", "checkSlot"));
            // Metadata cap is deliberately exceeded; identity and settlement still have to match.
            for (int i = 0; i < 3; i++) {
                sql(c, "INSERT INTO ai_team_call VALUES('call" + i + "','root','MODEL','RESERVED',0,0)");
                sql(c, "INSERT INTO ai_team_model_slot VALUES('slot" + i + "','root','root',NULL,'call" + i + "',0,'ACTUAL_USAGE',FALSE,0)");
            }
            reject(c, "INSERT INTO ai_team_model_slot VALUES('forged','root','other',NULL,'call0',0,'ACTUAL_USAGE',FALSE,0)", "MODEL_SLOT_RELATION");
            reject(c, "UPDATE ai_team_model_slot SET model_call_id='call1',generation=1 WHERE id='slot0'", "MODEL_SLOT_IMMUTABLE");
            reject(c, "UPDATE ai_team_model_slot SET generation=2 WHERE id='slot0'", "MODEL_SLOT_IMMUTABLE");
            sql(c, "UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=99 WHERE id='call0'");
            sql(c, "UPDATE ai_team_model_slot SET settled=TRUE,generation=1 WHERE id='slot0'");
            reject(c, "UPDATE ai_team_model_slot SET settled=FALSE,generation=2 WHERE id='slot0'", "MODEL_SLOT_IMMUTABLE");
            reject(c, "DELETE FROM ai_team_model_slot WHERE id='slot0'", "MODEL_SLOT_RETAINED");
        }
    }

    @Test void toolAdmissionCountsUsageAndUnknownCannotBeRewritten() throws Exception {
        try (var c = connection()) {
            sql(c, "CREATE TABLE ai_team_work_item(id varchar,state varchar,active_run_id varchar,fence_token bigint,lease_expires_at timestamp,deadline_at timestamp,routing_version int)");
            sql(c, "CREATE TABLE ai_team_run(id varchar,state varchar)");
            sql(c, "CREATE TABLE ai_team_call(id varchar,work_item_id varchar,run_id varchar,call_kind varchar,status varchar,admission_fence bigint,session_id varchar,topic_id varchar)");
            sql(c, "CREATE TABLE ai_team_tool_policy(work_item_id varchar,policy_version int)");
            sql(c, "CREATE TABLE ai_team_tool_budget(root_work_item_id varchar,max_calls int,admitted_calls int,reserved_calls int)");
            sql(c, "CREATE TABLE ai_team_tool_work_usage(work_item_id varchar,budget_root_work_item_id varchar,admitted_calls int,reserved_calls int)");
            sql(c, "CREATE TABLE ai_team_tool_model_usage(parent_call_id varchar,admitted_calls int,reserved_calls int)");
            sql(c, "CREATE TABLE ai_team_tool_call(id varchar,session_id varchar,topic_id varchar,work_item_id varchar,run_id varchar,parent_call_id varchar,budget_root_work_item_id varchar,provider_tool_call_id varchar,tool_name varchar,tool_version varchar,intent_digest varchar,created_at timestamp,state varchar,revision bigint)");
            sql(c, "INSERT INTO ai_team_work_item VALUES('work','RUNNING','run',7,TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2099-01-01 00:00:00',2)");
            sql(c, "INSERT INTO ai_team_run VALUES('run','RUNNING')");
            sql(c, "INSERT INTO ai_team_call VALUES('parent','work','run','MODEL','RUNNING',7,'session','topic')");
            sql(c, "INSERT INTO ai_team_tool_policy VALUES('work',1)");
            sql(c, "INSERT INTO ai_team_tool_budget VALUES('work',1,1,1)");
            sql(c, "INSERT INTO ai_team_tool_work_usage VALUES('work','work',1,1)");
            sql(c, "INSERT INTO ai_team_tool_model_usage VALUES('parent',1,1)");
            sql(c, TeamUsageGuardSupport.h2Trigger("tool_guard", "ai_team_tool_call", "checkTool"));
            String insert = "INSERT INTO ai_team_tool_call VALUES('tool','session','topic','work','run','parent','work','provider-call','read','1','digest',TIMESTAMP '2026-01-01 00:00:00','RESERVED',0)";
            sql(c, insert);
            for (String table : new String[]{"ai_team_tool_budget", "ai_team_tool_work_usage", "ai_team_tool_model_usage"}) {
                try (var s = c.createStatement(); var r = s.executeQuery("SELECT admitted_calls,reserved_calls FROM " + table)) {
                    assertTrue(r.next()); assertEquals(2, r.getInt(1)); assertEquals(2, r.getInt(2));
                }
            }
            reject(c, "UPDATE ai_team_tool_call SET intent_digest='forged',revision=1,state='STARTED'", "TOOL_IMMUTABLE");
            reject(c, "UPDATE ai_team_tool_call SET revision=2,state='STARTED'", "TOOL_REVISION");
            sql(c, "UPDATE ai_team_tool_call SET revision=1,state='STARTED'");
            sql(c, "UPDATE ai_team_tool_call SET revision=2,state='UNKNOWN'");
            reject(c, "UPDATE ai_team_tool_call SET revision=3,state='SUCCEEDED'", "TOOL_TRANSITION");
            reject(c, "DELETE FROM ai_team_tool_call", "TOOL_LEDGER_RETAINED");
            reject(c, insert.replace("'tool'", "'forged'").replace("'parent'", "'missing'"), "TOOL_PARENT_INELIGIBLE");
        }
    }

    @Test void utcExpressionDoesNotFollowSessionTimeZone() throws Exception {
        try (var c = connection()) {
            for (String zone : new String[]{"+09:00", "-08:00"}) {
                sql(c, "SET TIME ZONE '" + zone + "'");
                try (var s = c.createStatement(); var r = s.executeQuery("SELECT " + TeamUsageGuardSupport.utcNowSql(true))) {
                    assertTrue(r.next());
                    var utc = r.getObject(1, java.time.LocalDateTime.class).toInstant(java.time.ZoneOffset.UTC);
                    assertTrue(java.time.Duration.between(utc, java.time.Instant.now()).abs().getSeconds() < 5);
                }
            }
        }
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection("jdbc:h2:mem:support_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
    }
    private static void sql(Connection c, String text) throws SQLException { try (var s = c.createStatement()) { s.execute(text); } }
    private static void reject(Connection c, String text, String reason) {
        SQLException error = assertThrows(SQLException.class, () -> sql(c, text));
        assertTrue(error.getMessage().contains(reason), error.getMessage());
    }
}
