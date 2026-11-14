package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.*;
import java.util.*;

/** Seeds only opaque, non-secret metadata; never reads the configured credential. */
public class V1_2_7_1__agent_team_credential_seed extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        Connection c=context.getConnection();
        String product=c.getMetaData().getDatabaseProductName();
        if(!"H2".equals(product) && !"MySQL".equals(product)) throw new SQLException("Unsupported credential metadata dialect");
        boolean present=false;
        try(var s=c.createStatement();var r=s.executeQuery("SELECT config_key,credential_ref,credential_version FROM ai_team_credential_metadata")) {
            if(r.next()) {
                present=true;
                if(!"ai.openai.api-key".equals(r.getString(1)) || !uuid(r.getString(2)) || (r.getString(3)!=null && !uuid(r.getString(3))) || r.next()) throw new SQLException("Invalid credential metadata seed");
            }
        }
        if(!present) try(var p=c.prepareStatement("INSERT INTO ai_team_credential_metadata(config_key,credential_ref,credential_version) VALUES('ai.openai.api-key',?,NULL)")) {
            p.setString(1,UUID.randomUUID().toString()); p.executeUpdate();
        }
        if("H2".equals(product)) {
            String source="org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "+getClass().getName()+".check(c,o,n); } }; }";
            install(c,"trg_team_credential_metadata","UPDATE, DELETE",source,true);
        } else {
            install(c,"trg_team_credential_update","UPDATE","BEGIN IF NOT (CAST(OLD.config_key AS BINARY) <=> CAST(NEW.config_key AS BINARY)) OR NOT (CAST(OLD.credential_ref AS BINARY) <=> CAST(NEW.credential_ref AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='CREDENTIAL_METADATA_IMMUTABLE'; END IF; END",false);
            install(c,"trg_team_credential_delete","DELETE","SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='CREDENTIAL_METADATA_RETAINED'",false);
        }
    }
    private static boolean uuid(String value) { return value!=null && value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"); }
    private static void install(Connection c,String name,String event,String body,boolean h2) throws SQLException {
        String query=h2
            ? "SELECT EVENT_MANIPULATION,ACTION_TIMING,EVENT_OBJECT_TABLE,JAVA_CLASS,ACTION_ORIENTATION FROM INFORMATION_SCHEMA.TRIGGERS WHERE TRIGGER_SCHEMA=CURRENT_SCHEMA AND TRIGGER_NAME=?"
            : "SELECT EVENT_MANIPULATION,ACTION_TIMING,EVENT_OBJECT_TABLE,ACTION_STATEMENT,ACTION_ORIENTATION FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE() AND TRIGGER_NAME=?";
        boolean found=false;
        Set<String> events=new HashSet<>();
        try(var p=c.prepareStatement(query)) {
            p.setString(1,name);
            try(var r=p.executeQuery()) { while(r.next()) {
                found=true; events.add(r.getString(1));
                if(!"BEFORE".equals(r.getString(2)) || !"ai_team_credential_metadata".equals(r.getString(3)) || !"ROW".equals(r.getString(5))) throw new SQLException("Credential trigger identity mismatch");
                if(!h2 && !normalize(body).equals(normalize(r.getString(4)))) throw new SQLException("Credential trigger definition mismatch");
            } }
        }
        if(found) {
            if(!events.equals(new HashSet<>(Arrays.asList(event.split(", "))))) throw new SQLException("Credential trigger event mismatch");
            if(h2) {
                try(var s=c.createStatement();var r=s.executeQuery("SCRIPT NODATA")) {
                    boolean matched=false;
                    while(r.next()) { String ddl=r.getString(1); if(ddl.contains("\""+name+"\"") && ddl.contains(body.replace("'","''"))) matched=true; }
                    if(!matched) throw new SQLException("Credential trigger definition mismatch");
                }
            }
            return;
        }
        execute(c,"CREATE TRIGGER "+name+" BEFORE "+event+" ON ai_team_credential_metadata FOR EACH ROW "+(h2?"AS '"+body.replace("'","''")+"'":body));
    }
    private static String normalize(String sql) { return sql.replaceAll("\\s+"," ").trim(); }
    public static void check(Connection c,Object[] old,Object[] next) throws SQLException {
        if(next==null) throw new SQLException("CREDENTIAL_METADATA_RETAINED","45000");
        try(var s=c.createStatement();var r=s.executeQuery("SELECT * FROM ai_team_credential_metadata WHERE 1=0")) {
            var md=r.getMetaData();
            for(int i=1;i<=md.getColumnCount();i++) {
                String name=md.getColumnName(i);
                if((name.equalsIgnoreCase("config_key") || name.equalsIgnoreCase("credential_ref")) && !Objects.equals(old[i-1],next[i-1])) {
                    throw new SQLException("CREDENTIAL_METADATA_IMMUTABLE","45000");
                }
            }
        }
    }
    private static void execute(Connection c,String sql) throws SQLException { try(var s=c.createStatement()) { s.execute(sql); } }
}
