package db.migration;

import db.support.TeamUsageGuardSupport;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.*;
import java.util.*;

/** Retire the tool admission quota, retaining all three durable accounting levels. */
public class V1_2_25__team_tool_usage_without_cumulative_limit extends BaseJavaMigration {
    @Override public void migrate(Context context)throws Exception {
        Connection c=context.getConnection();
        boolean h2="H2".equals(c.getMetaData().getDatabaseProductName());
        if(!h2 && !"MySQL".equals(c.getMetaData().getDatabaseProductName()))throw error("TOOL_USAGE_DIALECT");
        String expected="max_calls BETWEEN 1 AND 128 AND admitted_calls>=0 AND admitted_calls<=max_calls AND reserved_calls>=0 AND consumed_calls>=0 AND admitted_calls=reserved_calls+consumed_calls";
        String actual=clause(c,h2,"ck_team_tool_budget");
        String probe="tool_usage_probe_"+UUID.randomUUID().toString().replace("-","");
        try {
            sql(c,"CREATE TABLE "+probe+" AS SELECT * FROM ai_team_tool_budget WHERE 1=0");
            sql(c,"ALTER TABLE "+probe+" ADD CONSTRAINT "+probe+" CHECK ("+expected+")");
            if(!actual.equals(clause(c,h2,probe)))throw error("TOOL_USAGE_PREVIOUS_CHECK_DEFINITION");
        } finally {sql(c,"DROP TABLE IF EXISTS "+probe);}
        sql(c,"ALTER TABLE ai_team_tool_budget ADD CONSTRAINT ck_team_tool_usage_ledger CHECK ("+expected.replace(" AND admitted_calls<=max_calls","")+")");
        sql(c,"ALTER TABLE ai_team_tool_budget DROP "+(h2?"CONSTRAINT ":"CHECK ")+"ck_team_tool_budget");
        TeamUsageGuardSupport.installToolGuard(c,h2);
    }
    public static String mysqlInsert()throws Exception {
        return TeamUsageGuardSupport.mysqlToolInsert();
    }
    public static void check(Connection c,Object[] old,Object[] next)throws SQLException {
        TeamUsageGuardSupport.checkTool(c,old,next);
    }
    private static String clause(Connection c,boolean h2,String name)throws SQLException {
        String q=h2?"SELECT CHECK_CLAUSE FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=CURRENT_SCHEMA AND LOWER(CONSTRAINT_NAME)=?"
                :"SELECT CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_NAME=?";
        try(var p=c.prepareStatement(q)){p.setString(1,name);try(var r=p.executeQuery()){
            if(!r.next())throw error("TOOL_USAGE_PREVIOUS_CHECK_MISSING");String result=r.getString(1).replaceAll("\\s+"," ").trim();
            if(r.next())throw error("TOOL_USAGE_PREVIOUS_CHECK_AMBIGUOUS");return result;
        }}
    }
    private static SQLException error(String reason){return new SQLException(reason,"45000");}
    private static void sql(Connection c,String text)throws SQLException {try(var s=c.createStatement()){s.execute(text);}}
}
