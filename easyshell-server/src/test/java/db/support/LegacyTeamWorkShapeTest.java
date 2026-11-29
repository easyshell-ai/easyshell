package db.support;

import db.migration.V1_2_8_1__agent_team_consultation_guards;
import db.migration.V1_2_11_1__agent_team_bound_facts_guards;
import db.migration.V1_2_14_1__agent_team_durable_tool_guards;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Reflection belongs only in this compatibility oracle, never in production support. */
class LegacyTeamWorkShapeTest {
    @Test void frozenPreflightMatchesHistoricalDefinitions() throws Exception {
        assertEquals(normalize(previous(V1_2_11_1__agent_team_bound_facts_guards.class, "workCheck")),
                normalize(LegacyTeamWorkShape.boundWorkCheck()));
        String single = previous(V1_2_8_1__agent_team_consultation_guards.class, "workCheck");
        single = single.substring(0, single.indexOf(" OR (execution_plan='ONE_ROUND_TWO_EXPERTS'"));
        assertEquals(normalize(single), normalize(LegacyTeamWorkShape.singlePhaseWorkCheck()));
    }

    @Test void toolInsertPreservesHistoricalSqlExceptRetiredQuota() throws Exception {
        var method = V1_2_14_1__agent_team_durable_tool_guards.class.getDeclaredMethod("parentRelation", String.class);
        method.setAccessible(true);
        String relation = (String) method.invoke(null, "NEW");
        assertEquals(relation, TeamUsageGuardSupport.toolParentRelation("NEW"));
        String reserve = previous(V1_2_14_1__agent_team_durable_tool_guards.class, "mysqlReserve")
                .replace(" AND admitted_calls<max_calls", "").replace("TOOL_BUDGET_EXHAUSTED", "TOOL_BUDGET_RELATION");
        String expected = "CREATE TRIGGER trg_durable_ai_team_tool_call_insert BEFORE INSERT ON ai_team_tool_call FOR EACH ROW BEGIN IF CAST(NEW.state AS BINARY)<>CAST('RESERVED' AS BINARY) OR NEW.revision<>0 OR NOT EXISTS (" + relation + ") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_PARENT_INELIGIBLE'; END IF; " + reserve + " END";
        assertEquals(expected, TeamUsageGuardSupport.mysqlToolInsert());
        assertEquals(V1_2_8_1__agent_team_consultation_guards.utcNowSql(true), TeamUsageGuardSupport.utcNowSql(true));
        assertEquals(V1_2_8_1__agent_team_consultation_guards.utcNowSql(false), TeamUsageGuardSupport.utcNowSql(false));
    }

    private static String previous(Class<?> type, String name) throws Exception {
        var method = type.getDeclaredMethod(name);
        method.setAccessible(true);
        return (String) method.invoke(null);
    }
    private static String normalize(String value) { return value.replaceAll("\\s+", " ").trim(); }
}
