package db.migration;

import db.support.LegacyTeamWorkShape;
import db.support.TeamUsageGuardSupport;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

/** Keep the execution ledger and its immutable bindings; retire cumulative admission quotas. */
public class V1_2_23__team_usage_without_cumulative_limits extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        Connection c=context.getConnection();
        boolean h2="H2".equals(c.getMetaData().getDatabaseProductName());
        if(!h2 && !"MySQL".equals(c.getMetaData().getDatabaseProductName())) throw error("USAGE_DIALECT");
        String query=h2 ? "SELECT CHECK_CLAUSE FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=CURRENT_SCHEMA AND LOWER(CONSTRAINT_NAME)='ck_team_work_shape_delegation'"
                : "SELECT CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_NAME='ck_team_work_shape_delegation'";
        String clause;
        try(var s=c.createStatement();var r=s.executeQuery(query)) {
            if(!r.next()) throw error("USAGE_PREVIOUS_CHECK_MISSING");
            clause=r.getString(1);
            if(r.next()) throw error("USAGE_PREVIOUS_CHECK_AMBIGUOUS");
        }
        verifyPredecessor(c,h2,clause);
        // Verify the complete raw metadata first, then decode only MySQL's escaped enum delimiters.
        if (!h2) clause = db.support.MySqlCheckMetadata.executable(clause);
        // Modify only two leaves of the DB's complete parsed expression. Unknown predecessor
        // shapes fail closed; never replace the state/lease/scope tree with a partial check.
        clause=removeUpperBounds(clause);
        sql(c,"ALTER TABLE ai_team_work_item ADD CONSTRAINT ck_team_work_shape_usage_ledger CHECK ("+clause+")");
        sql(c,"ALTER TABLE ai_team_work_item DROP "+(h2?"CONSTRAINT ":"CHECK ")+"ck_team_work_shape_delegation");
        installSlotGuard(c,h2);
    }
    private static void installSlotGuard(Connection c,boolean h2)throws SQLException {
        TeamUsageGuardSupport.installSlotGuard(c,h2);
    }

    private static void verifyPredecessor(Connection c,boolean h2,String actual)throws Exception {
        // Reconstruct the frozen V12 -> V13 -> V17 expression and let the same
        // database parser canonicalize it. A changed unrelated predicate is drift.
        String old=LegacyTeamWorkShape.boundWorkCheck()
                .replace("parent_reserved_tokens>0","((budget_mode='STRICT' AND parent_reserved_tokens>0) OR (budget_mode='ACTUAL_USAGE' AND parent_reserved_tokens=0))")
                .replace("max_tokens>0","((budget_mode='STRICT' AND max_tokens>0) OR (budget_mode='ACTUAL_USAGE' AND max_tokens>=0))");
        String single=LegacyTeamWorkShape.singlePhaseWorkCheck();
        String directed=single.replace("scope_schema_version=1","scope_schema_version=2")
                .replace("max_tokens>0","((budget_mode='STRICT' AND max_tokens>0) OR (budget_mode='ACTUAL_USAGE' AND max_tokens>=0))");
        String v13="(routing_version IN (0,2) AND ("+old+")) OR (routing_version=1 AND (("+old+") OR (binding_resource_agent_id IS NOT NULL AND scope_membership_revision IS NOT NULL AND scope_membership_revision>=0 AND "+directed+")))";
        String expected="("+v13+") OR (routing_version=3 AND "+single.replace("scope_schema_version=1","scope_schema_version IN (1,2)")+")";
        String probe="usage_probe_"+UUID.randomUUID().toString().replace("-","");
        try {
            sql(c,"CREATE TABLE "+probe+" AS SELECT * FROM ai_team_work_item WHERE 1=0");
            sql(c,"ALTER TABLE "+probe+" ADD CONSTRAINT "+probe+" CHECK ("+expected+")");
            String q=h2 ? "SELECT CHECK_CLAUSE FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=CURRENT_SCHEMA AND CONSTRAINT_NAME=?"
                    : "SELECT CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_NAME=?";
            try(var p=c.prepareStatement(q)) {
                p.setString(1,h2 && !c.getMetaData().storesLowerCaseIdentifiers()?probe.toUpperCase(Locale.ROOT):probe);
                try(var r=p.executeQuery()) {
                    if(!r.next() || !actual.replaceAll("\\s+"," ").trim().equals(r.getString(1).replaceAll("\\s+"," ").trim())) throw error("USAGE_PREVIOUS_CHECK_DEFINITION");
                }
            }
        } finally {sql(c,"DROP TABLE IF EXISTS "+probe);}
    }

    static String removeUpperBounds(String clause) throws SQLException {
        String identifier="[\\\"`]?";
        String calls=identifier+"calls_admitted_total"+identifier+"\\s*<=\\s*"+identifier+"max_calls"+identifier;
        String models=identifier+"reserved_model_calls"+identifier+"\\s*<=\\s*\\(*\\s*"+identifier+"max_model_calls"+identifier+"\\s*-\\s*"+identifier+"consumed_model_calls"+identifier+"\\s*\\)*";
        for(String expression:List.of(calls,models)) {
            var pattern=Pattern.compile(expression,Pattern.CASE_INSENSITIVE);
            if(!pattern.matcher(clause).find()) throw error("USAGE_PREVIOUS_CHECK_DEFINITION");
            // Preserve enclosing parentheses: consume only the subtraction's own pair.
            if(expression.equals(models)) {
                pattern=Pattern.compile(identifier+"reserved_model_calls"+identifier+"\\s*<=\\s*(?:\\(\\s*"+identifier+"max_model_calls"+identifier+"\\s*-\\s*"+identifier+"consumed_model_calls"+identifier+"\\s*\\)|"+identifier+"max_model_calls"+identifier+"\\s*-\\s*"+identifier+"consumed_model_calls"+identifier+")",Pattern.CASE_INSENSITIVE);
            }
            clause=pattern.matcher(clause).replaceAll("TRUE");
        }
        return clause;
    }

    public static void check(Connection c,Object[] old,Object[] next) throws SQLException {
        TeamUsageGuardSupport.checkSlot(c,old,next);
    }
    public static String mysqlSlotInsert() {
        return TeamUsageGuardSupport.mysqlSlotInsert();
    }
    private static SQLException error(String reason) {return new SQLException(reason,"45000");}
    private static void sql(Connection c,String text)throws SQLException {try(var s=c.createStatement()){s.execute(text);}}
}
