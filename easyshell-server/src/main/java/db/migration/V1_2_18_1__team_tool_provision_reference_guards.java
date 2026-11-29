package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.*;
import java.util.*;

/** References are append-only evidence, never a mutable pointer to the latest installation. */
public class V1_2_18_1__team_tool_provision_reference_guards extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var c=context.getConnection();
        String dialect=c.getMetaData().getDatabaseProductName();
        if("H2".equals(dialect)) {
            String source="org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "+getClass().getName()+".check(c,o,n); } }; }";
            sql(c,"CREATE TRIGGER trg_tool_provision_ref BEFORE INSERT, UPDATE, DELETE ON ai_team_tool_provision_ref FOR EACH ROW AS '"+source.replace("'","''")+"'");
        } else if("MySQL".equals(dialect)) {
            sql(c,"CREATE TRIGGER trg_tool_provision_ref_update BEFORE UPDATE ON ai_team_tool_provision_ref FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_PROVISION_REF_IMMUTABLE'");
            sql(c,"CREATE TRIGGER trg_tool_provision_ref_delete BEFORE DELETE ON ai_team_tool_provision_ref FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_PROVISION_REF_RETAINED'");
            sql(c,"CREATE TRIGGER trg_tool_provision_ref_insert BEFORE INSERT ON ai_team_tool_provision_ref FOR EACH ROW BEGIN IF NOT (CAST(NEW.operation AS BINARY) IN (CAST('INSTALL' AS BINARY),CAST('UNINSTALL' AS BINARY))) OR NOT EXISTS ("+relation("NEW",true)+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_PROVISION_REF_RELATION'; END IF; END");
        } else throw error("TOOL_PROVISION_REF_DIALECT");
    }

    private static String relation(String n,boolean mysql) {
        return "SELECT 1 FROM ai_team_tool_call t JOIN ai_team_work_item w ON w.id=t.work_item_id WHERE t.parent_call_id="+n+".parent_call_id AND t.id="+n+".tool_call_id AND t.state='STARTED' AND w.initiator_user_id="+n+".submitted_by AND ("
                +"(t.tool_name='addHost' AND "+n+".operation='INSTALL' AND EXISTS (SELECT 1 FROM host_provision_attempt a WHERE a.id="+n+".provision_attempt_id AND a.credential_id="+n+".credential_id AND a.initiated_by="+n+".submitted_by AND "+(mysql?"CAST(a.operation AS BINARY)=CAST('INSTALL' AS BINARY)":"a.operation='INSTALL'")+" AND a.status='QUEUED')) OR "
                +"(t.tool_name='removeHost' AND "+n+".operation='UNINSTALL' AND EXISTS (SELECT 1 FROM host_provision_confirmation f WHERE f.id="+n+".provision_confirmation_id AND f.credential_id="+n+".credential_id AND f.actor_id="+n+".submitted_by AND "+(mysql?"CAST(f.operation AS BINARY)=CAST('UNINSTALL' AS BINARY)":"f.operation='UNINSTALL'")+" AND f.consumed_at IS NULL"+(mysql?mysqlSnapshot(n):"")+")))";
    }

    private static String mysqlSnapshot(String n) {
        String j=n+".confirmation_json";
        StringBuilder s=new StringBuilder(" AND JSON_VALID("+j+") AND JSON_TYPE(CAST("+j+" AS JSON))='OBJECT' AND JSON_LENGTH(CAST("+j+" AS JSON))=7");
        for(var field:List.of("id","operation","installId","artifactSha256")) {
            String column=switch(field){case "installId"->"install_id";case "artifactSha256"->"artifact_sha256";default->field;};
            s.append(" AND JSON_TYPE(JSON_EXTRACT(").append(j).append(",'$.").append(field).append("'))='STRING'")
                    .append(" AND CAST(JSON_UNQUOTE(JSON_EXTRACT(").append(j).append(",'$.").append(field).append("')) AS BINARY)=CAST(f.").append(column).append(" AS BINARY)");
        }
        for(var field:List.of("installRevision","targetRevision")) {
            String column=field.equals("installRevision")?"install_revision":"target_revision";
            s.append(" AND JSON_TYPE(JSON_EXTRACT(").append(j).append(",'$.").append(field).append("'))='INTEGER'")
                    .append(" AND CAST(JSON_UNQUOTE(JSON_EXTRACT(").append(j).append(",'$.").append(field).append("')) AS DECIMAL(20,0))=f.").append(column);
        }
        // ISO UTC Instant with microsecond precision; no timezone/session conversion.
        s.append(" AND JSON_TYPE(JSON_EXTRACT(").append(j).append(",'$.expiresAt'))='STRING'")
                .append(" AND JSON_UNQUOTE(JSON_EXTRACT(").append(j).append(",'$.expiresAt')) REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]{1,6})?Z$'")
                .append(" AND STR_TO_DATE(REPLACE(REPLACE(JSON_UNQUOTE(JSON_EXTRACT(").append(j).append(",'$.expiresAt')),'T',' '),'Z',''),CASE WHEN LOCATE('.',JSON_UNQUOTE(JSON_EXTRACT(").append(j).append(",'$.expiresAt')))>0 THEN '%Y-%m-%d %H:%i:%s.%f' ELSE '%Y-%m-%d %H:%i:%s' END)=f.expires_at");
        return s.toString();
    }

    public static void check(Connection c,Object[] old,Object[] next) throws SQLException {
        if(next==null)throw error("TOOL_PROVISION_REF_RETAINED");
        if(old!=null)throw error("TOOL_PROVISION_REF_IMMUTABLE");
        var columns=new HashMap<String,Integer>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT * FROM ai_team_tool_provision_ref WHERE 1=0")) {
            var m=r.getMetaData();for(int i=1;i<=m.getColumnCount();i++)columns.put(m.getColumnName(i).toLowerCase(Locale.ROOT),i-1);
        }
        String operation=(String)next[columns.get("operation")];
        if(!Set.of("INSTALL","UNINSTALL").contains(operation))throw error("TOOL_PROVISION_REF_RELATION");
        String row="(SELECT CAST(? AS VARCHAR) parent_call_id,CAST(? AS VARCHAR) tool_call_id,CAST(? AS BIGINT) credential_id,CAST(? AS VARCHAR) provision_attempt_id,CAST(? AS VARCHAR) provision_confirmation_id,CAST(? AS VARCHAR) operation,CAST(? AS BIGINT) submitted_by) n";
        try(var p=c.prepareStatement("SELECT COUNT(*) FROM "+row+" WHERE EXISTS ("+relation("n",false)+")")) {
            var names=List.of("parent_call_id","tool_call_id","credential_id","provision_attempt_id","provision_confirmation_id","operation","submitted_by");
            for(int i=0;i<names.size();i++)p.setObject(i+1,next[columns.get(names.get(i))]);
            try(var r=p.executeQuery()){r.next();if(r.getInt(1)!=1)throw error("TOOL_PROVISION_REF_RELATION");}
        }
        if(operation.equals("UNINSTALL"))checkSnapshot(c,next[columns.get("provision_confirmation_id")],next[columns.get("confirmation_json")]);
    }

    private static void checkSnapshot(Connection c,Object id,Object encoded)throws SQLException {
        try(var p=c.prepareStatement("SELECT id,operation,install_id,install_revision,target_revision,artifact_sha256,expires_at FROM host_provision_confirmation WHERE id=?")) {
            p.setObject(1,id);
            try(var r=p.executeQuery()) {
                if(!r.next())throw error("TOOL_PROVISION_REF_SNAPSHOT");
                String text=encoded instanceof java.sql.Clob clob?clob.getSubString(1,(int)clob.length()):(String)encoded;
                var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
                mapper.enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
                mapper.enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
                var json=mapper.readTree(text);
                if(json==null || !json.isObject() || json.size()!=7)throw error("TOOL_PROVISION_REF_SNAPSHOT");
                for(var field:List.of("id","operation","installId","artifactSha256")) {
                    String column=switch(field){case "installId"->"install_id";case "artifactSha256"->"artifact_sha256";default->field;};
                    if(!json.path(field).isTextual() || !json.path(field).textValue().equals(r.getString(column)))throw error("TOOL_PROVISION_REF_SNAPSHOT");
                }
                if(!json.path("installRevision").isIntegralNumber() || !json.path("installRevision").canConvertToLong() || json.path("installRevision").longValue()!=r.getLong("install_revision")
                        || !json.path("targetRevision").isIntegralNumber() || !json.path("targetRevision").canConvertToLong() || json.path("targetRevision").longValue()!=r.getLong("target_revision")
                        || !json.path("expiresAt").isTextual() || !java.time.Instant.parse(json.path("expiresAt").textValue()).equals(r.getTimestamp("expires_at").toInstant()))throw error("TOOL_PROVISION_REF_SNAPSHOT");
            }
        } catch(SQLException e){throw e;} catch(Exception invalid){throw error("TOOL_PROVISION_REF_SNAPSHOT");}
    }
    private static void sql(Connection c,String sql)throws SQLException {try(var s=c.createStatement()){s.execute(sql);}}
    private static SQLException error(String code){return new SQLException(code,"45000");}
}
