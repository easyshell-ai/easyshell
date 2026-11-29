package com.easyshell.server.ai.resource;

import db.migration.V1_2_17_1__agent_team_model_budget_guards;
import db.migration.V1_2_23__team_usage_without_cumulative_limits;
import db.support.TeamUsageGuardSupport;
import org.flywaydb.core.api.migration.Context;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static com.easyshell.server.ai.resource.AgentTeamModelBudgetGuardsTest.*;

/** Execute the exact migration and durable reservation/mirror triggers without a provider. */
public class TeamUsageWithoutCumulativeLimitsTest {
    @Test void completeHistoryKeepsFullWorkShape() throws Exception {
        String url="jdbc:h2:mem:usage_history_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        Flyway.configure().dataSource(url,"sa","").target("1.2.23").load().migrate();
        try(var c=DriverManager.getConnection(url,"sa","")) {
            assertEquals(1,scalar(c,"SELECT COUNT(*) FROM information_schema.check_constraints WHERE constraint_name='ck_team_work_shape_usage_ledger'"));
            assertEquals(1,scalar(c,"SELECT COUNT(*) FROM information_schema.table_constraints WHERE constraint_name='uk_team_single_model_work'"));
            try(var s=c.createStatement();var r=s.executeQuery("SELECT check_clause FROM information_schema.check_constraints WHERE constraint_name='ck_team_work_shape_usage_ledger'")) {
                assertTrue(r.next());String clause=r.getString(1).toLowerCase();
                assertTrue(clause.contains("lease_owner_id"));assertTrue(clause.contains("scope_schema_version"));
                assertTrue(clause.contains("calls_admitted_total"));assertTrue(clause.contains("consumed_model_calls"));
                assertFalse(clause.matches("(?s).*calls_admitted_total.\\s*<=.*"));
            }
        }
    }
    @Test void oldQuotasNoLongerBlockButLedgerRemainsGuarded() throws Exception {
        try(var c=DriverManager.getConnection("jdbc:h2:mem:usage_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE","sa","")) {
            schema(c);
            sql(c,"ALTER TABLE ai_team_work_item ADD calls_admitted_total bigint DEFAULT 0 NOT NULL");
            sql(c,"ALTER TABLE ai_team_work_item ADD reserved_model_calls bigint DEFAULT 0 NOT NULL");
            sql(c,"ALTER TABLE ai_team_work_item ADD consumed_model_calls bigint DEFAULT 0 NOT NULL");
            sql(c,"ALTER TABLE ai_team_work_item ADD CONSTRAINT ck_team_work_shape_delegation CHECK(calls_admitted_total>=0 AND calls_admitted_total<=max_calls AND reserved_model_calls>=0 AND consumed_model_calls>=0 AND reserved_model_calls<=max_model_calls-consumed_model_calls)");
            Context context=(Context)Proxy.newProxyInstance(Context.class.getClassLoader(),new Class<?>[]{Context.class},
                    (proxy,method,args)->method.getName().equals("getConnection")?c:null);
            new V1_2_17_1__agent_team_model_budget_guards().migrate(context);
            sql(c,"INSERT INTO ai_team_call VALUES('unknown','actual','MODEL','RESERVED',0,0)");
            reject(c,"INSERT INTO ai_team_call VALUES('before','actual','MODEL','RESERVED',0,0)");
            reject(c,"UPDATE ai_team_work_item SET calls_admitted_total=20 WHERE id='actual'");
            // Isolate the exact guard installer here; completeHistoryKeepsFullWorkShape
            // executes the full migration including its complete predecessor preflight.
            TeamUsageGuardSupport.installSlotGuard(c,true);
            sql(c,"ALTER TABLE ai_team_work_item ADD CONSTRAINT ck_usage_nonnegative CHECK(calls_admitted_total>=0 AND reserved_model_calls>=0 AND consumed_model_calls>=0)");
            sql(c,"ALTER TABLE ai_team_work_item DROP CONSTRAINT ck_team_work_shape_delegation");
            sql(c,"UPDATE ai_team_work_item SET calls_admitted_total=20,reserved_model_calls=5,consumed_model_calls=15 WHERE id='actual'");
            reject(c,"UPDATE ai_team_work_item SET reserved_model_calls=-1 WHERE id='actual'");
            for(int i=0;i<12;i++) sql(c,"INSERT INTO ai_team_call VALUES('after-"+i+"','actual','MODEL','RESERVED',0,0)");
            assertEquals(13,scalar(c,"SELECT COUNT(*) FROM ai_team_model_slot WHERE budget_root_work_item_id='actual'"));
            sql(c,"INSERT INTO ai_team_delegation VALUES('actual-tool','actual','actual','actual-child',0)");
            sql(c,"INSERT INTO ai_team_work_item(id,routing_version,root_work_item_id,budget_mode,max_model_calls,max_calls,max_tokens) VALUES('actual-child',3,'actual-child','ACTUAL_USAGE',1,1,0)");
            sql(c,"INSERT INTO ai_team_call VALUES('delegated','actual-child','MODEL','RESERVED',0,0)");
            assertEquals(1,scalar(c,"SELECT COUNT(*) FROM ai_team_model_slot WHERE delegation_tool_call_id='actual-tool' AND model_call_id='delegated'"));
            assertEquals(14,scalar(c,"SELECT COUNT(*) FROM ai_team_model_slot WHERE budget_root_work_item_id='actual'"));
            // UNKNOWN is still reserved and never receives invented usage.
            assertEquals(0,scalar(c,"SELECT settled FROM ai_team_model_slot WHERE model_call_id='unknown'"));
            sql(c,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=999999 WHERE id='unknown'");
            assertEquals(999999,scalar(c,"SELECT settled_tokens FROM ai_team_call WHERE id='unknown'"));
            assertEquals(0,scalar(c,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:unknown'"));
            reject(c,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=1 WHERE slot_id='model:unknown'");
            reject(c,"UPDATE ai_team_model_slot SET generation=generation+1,settled=FALSE WHERE model_call_id='unknown'");
            reject(c,"DELETE FROM ai_team_model_slot");
            reject(c,"INSERT INTO ai_team_call VALUES('unknown','actual','MODEL','RESERVED',0,0)");
            // STRICT history also stops treating reported overage as admission debt.
            sql(c,"INSERT INTO ai_team_call VALUES('strict-over','root','MODEL','RESERVED',200,0)");
            sql(c,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=500 WHERE id='strict-over'");
            sql(c,"INSERT INTO ai_team_call VALUES('strict-next','root','MODEL','RESERVED',200,0)");
            assertEquals(700,scalar(c,"SELECT SUM(reserved_tokens) FROM ai_team_model_charge WHERE budget_root_work_item_id='root'"));
        }
    }
    public static void main(String[] args)throws Exception {
        new TeamUsageWithoutCumulativeLimitsTest().oldQuotasNoLongerBlockButLedgerRemainsGuarded();
        new TeamUsageWithoutCumulativeLimitsTest().completeHistoryKeepsFullWorkShape();
    }
}
