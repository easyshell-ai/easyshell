package db.migration;

import org.flywaydb.core.api.migration.*;
import java.sql.*;
import java.util.*;

/** Versioned typed USER routing. Version zero retains the exact previous guards and shape. */
public class V1_2_13__agent_team_directed_routing extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var c = context.getConnection(); boolean h2 = c.getMetaData().getDatabaseProductName().equals("H2");
        if (!h2 && !c.getMetaData().getDatabaseProductName().equals("MySQL")) throw failure("DIRECTED_DIALECT");
        sql(c, "CREATE TABLE ai_team_routing_plan (id varchar(64) NOT NULL PRIMARY KEY, schema_version integer NOT NULL, mode varchar(32) NOT NULL,"
                + " session_id varchar(64) NOT NULL, topic_id varchar(64) NOT NULL, source_message_id bigint NOT NULL, message_cutoff_seq bigint NOT NULL,"
                + " reception_operation_id varchar(64) NOT NULL, initiator_user_id bigint NOT NULL, max_tokens bigint NOT NULL, target_count integer NOT NULL, admitted_count integer NOT NULL,"
                + " deadline_at datetime(6) NOT NULL, created_at datetime(6) NOT NULL,"
                + " CONSTRAINT uk_team_route_plan_chain UNIQUE(session_id,topic_id,id), CONSTRAINT uk_team_route_source UNIQUE(source_message_id),"
                + " CONSTRAINT uk_team_route_reception UNIQUE(reception_operation_id),"
                + " CONSTRAINT fk_team_route_topic FOREIGN KEY(session_id,topic_id) REFERENCES ai_team_topic(session_id,id),"
                + " CONSTRAINT fk_team_route_source FOREIGN KEY(session_id,source_message_id) REFERENCES ai_chat_message(session_id,id),"
                + " CONSTRAINT fk_team_route_reception FOREIGN KEY(session_id,reception_operation_id) REFERENCES ai_team_reception_operation(session_id,id),"
                + " CONSTRAINT ck_team_route_plan CHECK(schema_version=1 AND mode='DIRECTED_V1' AND message_cutoff_seq>0 AND max_tokens>=0 AND target_count BETWEEN 1 AND 4"
                + " AND admitted_count BETWEEN 1 AND target_count AND deadline_at>created_at))");
        sql(c, "CREATE TABLE ai_team_routing_target (id varchar(64) NOT NULL PRIMARY KEY, plan_id varchar(64) NOT NULL, session_id varchar(64) NOT NULL, topic_id varchar(64) NOT NULL,"
                + " ordinal integer NOT NULL, participant_id varchar(64) NOT NULL, agent_identity_id varchar(64) NOT NULL, template_ref varchar(128) NOT NULL, template_version varchar(32) NOT NULL,"
                + " work_item_id varchar(64) NULL, unavailable_reason varchar(64) NULL, max_tokens bigint NOT NULL,"
                + " CONSTRAINT uk_team_route_target_order UNIQUE(plan_id,ordinal), CONSTRAINT uk_team_route_target_seat UNIQUE(plan_id,participant_id),"
                + " CONSTRAINT uk_team_route_target_work UNIQUE(work_item_id),"
                + " CONSTRAINT uk_team_route_target_chain UNIQUE(session_id,topic_id,plan_id,work_item_id,participant_id),"
                + " CONSTRAINT fk_team_route_target_plan FOREIGN KEY(session_id,topic_id,plan_id) REFERENCES ai_team_routing_plan(session_id,topic_id,id),"
                + " CONSTRAINT fk_team_route_target_seat FOREIGN KEY(session_id,participant_id,agent_identity_id) REFERENCES ai_team_participant(session_id,id,agent_identity_id),"
                + " CONSTRAINT ck_team_route_target CHECK(ordinal BETWEEN 0 AND 3 AND max_tokens>=0 AND template_version='v1'"
                + " AND ((work_item_id IS NOT NULL AND unavailable_reason IS NULL) OR (work_item_id IS NULL AND unavailable_reason='DIRECTED_TARGET_UNAVAILABLE' AND max_tokens=0))))");
        sql(c, "ALTER TABLE ai_team_work_item ADD COLUMN routing_version integer NOT NULL DEFAULT 0");
        sql(c, "ALTER TABLE ai_team_work_item ADD COLUMN routing_plan_id varchar(64) NULL");
        sql(c, "ALTER TABLE ai_team_work_item ADD CONSTRAINT ck_team_routing_version CHECK((routing_version IN (0,2) AND routing_plan_id IS NULL) OR"
                + " (routing_version=1 AND routing_plan_id IS NOT NULL AND execution_plan='SINGLE_MODEL' AND max_model_calls=1 AND max_calls=1 AND max_children=0 AND parent_work_item_id IS NULL))");
        sql(c, "ALTER TABLE ai_team_work_item ADD CONSTRAINT fk_team_work_route_target FOREIGN KEY(session_id,topic_id,routing_plan_id,id,recipient_participant_id)"
                + " REFERENCES ai_team_routing_target(session_id,topic_id,plan_id,work_item_id,participant_id)");
        String old = clause(c, h2, "ck_team_work_shape_b4_usage");
        // Parser-provided complete previous expression; only the explicit directed version gets a bound SINGLE branch.
        String directedBound = old.replace("'ONE_ROUND_TWO_EXPERTS'", "'SINGLE_MODEL'")
                .replace("`scope_schema_version` = 1", "`scope_schema_version` = 2");
        // The previous expression already has a bound branch only for consultation. Build the directed branch
        // from the frozen original SINGLE shape, retaining all its counters/state/lease checks.
        String single = previous(V1_2_8_1__agent_team_consultation_guards.class, "workCheck");
        int cut = single.indexOf(" OR (execution_plan='ONE_ROUND_TWO_EXPERTS'");
        if (cut < 0) throw failure("DIRECTED_PREVIOUS_SHAPE");
        single = single.substring(0, cut).replace("scope_schema_version=1", "scope_schema_version=2")
                .replace("max_tokens>0", "((budget_mode='STRICT' AND max_tokens>0) OR (budget_mode='ACTUAL_USAGE' AND max_tokens>=0))");
        sql(c, "ALTER TABLE ai_team_work_item ADD CONSTRAINT ck_team_work_shape_directed CHECK((routing_version IN (0,2) AND (" + old + ")) OR"
                + " (routing_version=1 AND ((" + old + ") OR (binding_resource_agent_id IS NOT NULL AND scope_membership_revision IS NOT NULL"
                + " AND scope_membership_revision>=0 AND " + single + "))))");
        sql(c, "ALTER TABLE ai_team_work_item DROP " + (h2 ? "CONSTRAINT " : "CHECK ") + "ck_team_work_shape_b4_usage");
        for (String table : List.of("ai_team_work_item", "ai_team_model_input", "ai_team_call")) {
            if (h2) {
                sql(c, "DROP TRIGGER trg_b4_" + table);
                trigger(c, table, "INSERT, UPDATE" + (table.equals("ai_team_model_input") ? ", DELETE" : ""));
            } else {
                for (String suffix : List.of("insert", "update")) sql(c, "DROP TRIGGER trg_b4_" + table + "_" + suffix);
            }
        }
        if (!h2) for (String statement : mysqlReplacementStatements()) sql(c, statement);
        for (String table : List.of("ai_team_routing_plan", "ai_team_routing_target")) {
            if (h2) trigger(c, table, "INSERT, UPDATE, DELETE");
            else {
                sql(c, "CREATE TRIGGER trg_directed_" + table + "_insert BEFORE INSERT ON " + table + " FOR EACH ROW BEGIN IF NOT EXISTS ("
                        + relation(table, "NEW") + ") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='DIRECTED_RELATION'; END IF; END");
                for (String event : List.of("UPDATE", "DELETE")) sql(c, "CREATE TRIGGER trg_directed_" + table + "_" + event.toLowerCase(Locale.ROOT)
                        + " BEFORE " + event + " ON " + table + " FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='DIRECTED_IMMUTABLE'");
            }
        }
    }

    /** Exposed generator: MySQL proof executes these exact statements, including legacy branches. */
    public static List<String> mysqlReplacementStatements() {
        var statements = new ArrayList<String>();
        for (String old : V1_2_11_1__agent_team_bound_facts_guards.mysqlStatements()) {
            String table = List.of("ai_team_work_item", "ai_team_model_input", "ai_team_call").stream()
                    .filter(t -> old.startsWith("CREATE TRIGGER trg_b4_" + t + "_")).findFirst().orElse(null);
            if (table == null) continue;
            boolean update = old.contains("_update BEFORE UPDATE");
            // The previous complete trigger is nested intact. Its checks run only for version zero.
            String body = old.substring(old.indexOf(" FOR EACH ROW ") + " FOR EACH ROW ".length());
            String prefix = old.substring(0, old.indexOf(" FOR EACH ROW ") + " FOR EACH ROW ".length());
            String directed = versionPredicate(table, "NEW");
            String guard = "IF NOT EXISTS (" + relation(table, "NEW") + ") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='DIRECTED_RELATION'; END IF; ";
            if (update && table.equals("ai_team_model_input")) guard = "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_IMMUTABLE'; ";
            if (update && table.equals("ai_team_work_item")) guard = "IF NOT (OLD.routing_version <=> NEW.routing_version) OR NOT (CAST(OLD.routing_plan_id AS BINARY) <=> CAST(NEW.routing_plan_id AS BINARY)) OR NOT (CAST(OLD.execution_owner_id AS BINARY) <=> CAST(NEW.execution_owner_id AS BINARY)) OR NOT (CAST(OLD.coordinator_participant_id AS BINARY) <=> CAST(NEW.coordinator_participant_id AS BINARY)) OR NOT (OLD.scope_membership_revision <=> NEW.scope_membership_revision) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='DIRECTED_IMMUTABLE'; END IF; "
                    + "IF NEW.cancellation_generation<OLD.cancellation_generation THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_CANCELLATION_GENERATION'; END IF; ";
            if (update && table.equals("ai_team_call")) guard = "IF NOT (CAST(OLD.status AS BINARY) <=> CAST(NEW.status AS BINARY)) THEN " + guard + " END IF; ";
            String frozen = update && table.equals("ai_team_work_item") ? "IF NOT (OLD.routing_version <=> NEW.routing_version) OR NOT (CAST(OLD.routing_plan_id AS BINARY) <=> CAST(NEW.routing_plan_id AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='DIRECTED_IMMUTABLE'; END IF; " : "";
            // The nested compound statement needs its own delimiter before the enclosing IF.
            // Keep the old body intact, including all version-zero protections.
            statements.add(prefix + "BEGIN " + frozen + " IF " + directed + " THEN " + guard + " ELSE " + body + "; END IF; END");
        }
        return List.copyOf(statements);
    }
    private static String versionPredicate(String table, String n) {
        if (table.equals("ai_team_work_item")) return n + ".routing_version=1";
        return "EXISTS (SELECT 1 FROM ai_team_work_item rw WHERE rw.id=" + n + ".work_item_id AND rw.routing_version=1)";
    }
    private static String relation(String table, String n) {
        return switch (table) {
            case "ai_team_routing_plan" -> "SELECT 1 FROM ai_chat_message m JOIN ai_team_reception_operation r ON r.id=m.reception_operation_id"
                + " JOIN ai_chat_session s ON s.id=m.session_id JOIN ai_team_topic t ON t.id=m.topic_id WHERE m.id=" + n + ".source_message_id"
                + " AND m.session_id=" + n + ".session_id AND m.topic_id=" + n + ".topic_id AND m.message_seq=" + n + ".message_cutoff_seq"
                + " AND m.sender_kind='USER' AND m.kind='TEXT' AND m.provenance_type='USER_SUBMISSION' AND m.sender_user_id=" + n + ".initiator_user_id"
                + " AND m.initiator_user_id=" + n + ".initiator_user_id AND r.id=" + n + ".reception_operation_id AND r.status='ACCEPTED'"
                + " AND r.requester_user_id=" + n + ".initiator_user_id AND r.operation_type='SEND_MESSAGE' AND s.archived_at IS NULL AND t.state='OPEN'";
            case "ai_team_routing_target" -> "SELECT 1 FROM ai_team_routing_plan plan JOIN ai_team_message_mention a ON a.message_id=plan.source_message_id"
                + " JOIN ai_team_participant p ON p.id=a.participant_id JOIN ai_team_identity i ON i.id=p.agent_identity_id WHERE plan.id=" + n + ".plan_id"
                + " AND plan.session_id=" + n + ".session_id AND plan.topic_id=" + n + ".topic_id AND a.purpose='ADDRESS' AND a.ordinal=" + n + ".ordinal"
                + " AND p.id=" + n + ".participant_id AND p.kind='AGENT' AND p.agent_identity_kind='PROFESSIONAL' AND p.agent_identity_id=" + n + ".agent_identity_id"
                + " AND p.template_ref=" + n + ".template_ref AND i.template_ref=" + n + ".template_ref AND i.registration_key=" + n + ".template_ref"
                + " AND p.resource_agent_id IS NULL AND i.resource_agent_id IS NULL AND i.kind='PROFESSIONAL'"
                + " AND ((i.id='professional-coordinator-model-only-v1' AND i.registration_key='team.coordinator.model-only.v1')"
                + " OR (i.id='professional-operations-model-only-v1' AND i.registration_key='team.operations.model-only.v1')"
                + " OR (i.id='professional-security-model-only-v1' AND i.registration_key='team.security.model-only.v1'))"
                + " AND (" + n + ".work_item_id IS NULL OR (p.state='ACTIVE' AND i.state='ACTIVE'))";
            case "ai_team_work_item" -> workRelation(n);
            case "ai_team_model_input" -> "SELECT 1 FROM ai_team_work_item w JOIN ai_team_routing_plan p ON p.id=w.routing_plan_id"
                + " JOIN ai_team_routing_target t ON t.plan_id=p.id AND t.work_item_id=w.id WHERE w.id=" + n + ".work_item_id"
                + " AND w.routing_version=1 AND w.session_id=" + n + ".session_id AND w.topic_id=" + n + ".topic_id"
                + " AND p.source_message_id=" + n + ".source_message_id AND p.message_cutoff_seq=" + n + ".message_cutoff_seq"
                + " AND t.participant_id=" + n + ".speaker_participant_id AND t.agent_identity_id=" + n + ".speaker_agent_identity_id"
                + " AND t.template_ref=" + n + ".template_ref AND t.template_version=" + n + ".template_version"
                + " AND " + n + ".model_phase='SINGLE' AND " + n + ".input_schema_version=1 AND w.state='QUEUED' AND w.active_run_id IS NULL";
            case "ai_team_call" -> "SELECT 1 FROM ai_team_work_item w JOIN ai_team_routing_target t ON t.work_item_id=w.id AND t.plan_id=w.routing_plan_id"
                + " JOIN ai_team_model_input i ON i.id=" + n + ".model_input_id WHERE w.id=" + n + ".work_item_id AND w.routing_version=1"
                + " AND " + n + ".call_kind='MODEL' AND " + n + ".model_phase='SINGLE' AND " + n + ".parent_call_id IS NULL"
                + " AND " + n + ".speaker_participant_id=t.participant_id AND " + n + ".speaker_agent_identity_id=t.agent_identity_id"
                + " AND " + n + ".requester_participant_id=t.participant_id AND i.work_item_id=w.id AND i.speaker_participant_id=t.participant_id"
                + " AND i.speaker_agent_identity_id=t.agent_identity_id AND " + n + ".request_digest=i.input_digest";
            default -> throw new IllegalArgumentException(table);
        };
    }
    private static String workRelation(String n) {
        return "SELECT 1 FROM ai_team_routing_plan p JOIN ai_team_routing_target t ON t.plan_id=p.id JOIN ai_chat_session s ON s.id=p.session_id"
                + " WHERE p.id=" + n + ".routing_plan_id AND t.work_item_id=" + n + ".id AND p.session_id=" + n + ".session_id AND p.topic_id=" + n + ".topic_id"
                + " AND p.initiator_user_id=" + n + ".initiator_user_id AND t.participant_id=" + n + ".recipient_participant_id AND t.participant_id=" + n + ".execution_owner_id"
                + " AND t.unavailable_reason IS NULL AND t.max_tokens=" + n + ".max_tokens AND p.deadline_at=" + n + ".deadline_at"
                + " AND s.coordinator_participant_id=" + n + ".coordinator_participant_id AND ((s.resource_agent_id IS NULL AND " + n + ".binding_resource_agent_id IS NULL)"
                + " OR s.resource_agent_id=" + n + ".binding_resource_agent_id)"
                + " AND (SELECT COUNT(*) FROM ai_team_routing_target all_t WHERE all_t.plan_id=p.id)=p.target_count"
                + " AND (SELECT COUNT(*) FROM ai_team_routing_target ok_t WHERE ok_t.plan_id=p.id AND ok_t.work_item_id IS NOT NULL)=p.admitted_count"
                + " AND (SELECT SUM(max_tokens) FROM ai_team_routing_target budget_t WHERE budget_t.plan_id=p.id)<=p.max_tokens";
    }
    public static void check(Connection c, String table, Object[] old, Object[] next) throws SQLException {
        var index = new TreeMap<String,Integer>(); var types = new HashMap<String,String>();
        try (var s=c.createStatement(); var r=s.executeQuery("SELECT * FROM " + table + " WHERE 1=0")) {
            var md=r.getMetaData(); for(int i=1;i<=md.getColumnCount();i++) {
                String col=md.getColumnName(i).toLowerCase(Locale.ROOT); index.put(col,i-1);
                types.put(col,switch(md.getColumnType(i)) { case Types.BIGINT -> "BIGINT"; case Types.INTEGER -> "INTEGER"; case Types.TIMESTAMP -> "TIMESTAMP"; default -> "VARCHAR"; });
            }
        }
        if (table.startsWith("ai_team_routing_")) { if (old!=null) throw failure("DIRECTED_IMMUTABLE"); }
        else {
            if (table.equals("ai_team_work_item") && old!=null) for(String col:List.of("routing_version","routing_plan_id"))
                if(!Objects.equals(old[index.get(col)],next[index.get(col)])) throw failure("DIRECTED_IMMUTABLE");
            boolean directed;
            if(table.equals("ai_team_work_item")) directed=Integer.valueOf(1).equals(next[index.get("routing_version")]);
            else {
                Object[] row=next==null?old:next;
                try(var p=c.prepareStatement("SELECT routing_version FROM ai_team_work_item WHERE id=?")) {
                    p.setObject(1,row[index.get("work_item_id")]); try(var r=p.executeQuery()) { directed=r.next() && r.getInt(1)==1; }
                }
            }
            if(!directed) { V1_2_11_1__agent_team_bound_facts_guards.check(c,table,old,next); return; }
            if(table.equals("ai_team_model_input") && old!=null) throw failure("MODEL_INPUT_IMMUTABLE");
            if(table.equals("ai_team_work_item") && old!=null) {
                V1_2_8_1__agent_team_consultation_guards.check(c,table,old,next);
                for(String col:List.of("execution_owner_id","coordinator_participant_id","scope_membership_revision"))
                    if(!Objects.equals(old[index.get(col)],next[index.get(col)])) throw failure("DIRECTED_IMMUTABLE");
                return;
            }
            if(table.equals("ai_team_call") && old!=null && Objects.equals(old[index.get("status")],next[index.get("status")])) return;
        }
        var cols = new ArrayList<>(index.keySet());
        String row="(SELECT " + String.join(",",cols.stream().map(k -> "CAST(? AS " + types.get(k) + ") AS " + k).toList()) + ") n";
        try(var p=c.prepareStatement("SELECT COUNT(*) FROM " + row + " WHERE EXISTS (" + relation(table,"n") + ")")) {
            for(int i=0;i<cols.size();i++) p.setObject(i+1,next[index.get(cols.get(i))]);
            try(var r=p.executeQuery()) { r.next(); if(r.getInt(1)!=1) throw failure("DIRECTED_RELATION"); }
        }
    }
    private void trigger(Connection c,String table,String events) throws SQLException {
        String source="org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "
                + getClass().getName() + ".check(c,\"" + table + "\",o,n); } }; }";
        sql(c,"CREATE TRIGGER trg_directed_" + table + " BEFORE " + events + " ON " + table + " FOR EACH ROW AS '" + source.replace("'","''") + "'");
    }
    private static String previous(Class<?> type,String method) throws Exception { var m=type.getDeclaredMethod(method);m.setAccessible(true);return (String)m.invoke(null); }
    private static String clause(Connection c,boolean h2,String name) throws SQLException {
        String query=h2?"SELECT CHECK_CLAUSE FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=CURRENT_SCHEMA AND LOWER(CONSTRAINT_NAME)=?"
                :"SELECT CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_NAME=?";
        try(var p=c.prepareStatement(query)){p.setString(1,name);try(var r=p.executeQuery()){if(!r.next())throw failure("DIRECTED_PREVIOUS_CHECK_MISSING");return executableClause(r.getString(1),h2);}}
    }
    /** MySQL exposes string delimiters escaped in CHECK_CLAUSE, unlike executable DDL.
     * Only these generated checks are read; their literals contain no escaped data. */
    static String executableClause(String clause, boolean h2) {
        return h2 ? clause : clause.replace("\\'", "'");
    }
    private static SQLException failure(String code) { return new SQLException(code,"45000"); }
    private static void sql(Connection c,String text) throws SQLException { try(var s=c.createStatement()){s.execute(text);} }
}
