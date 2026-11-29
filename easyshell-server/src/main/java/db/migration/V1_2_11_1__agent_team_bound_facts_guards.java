package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import java.util.logging.Logger;

/** Frozen B3 work/input predicates plus B4 relational integrity. No JSON authorization/current reads. */
public class V1_2_11_1__agent_team_bound_facts_guards extends BaseJavaMigration {
    private static final Logger LOG = Logger.getLogger(V1_2_11_1__agent_team_bound_facts_guards.class.getName());
    private static final List<String> REPLACED = List.of("ai_team_work_item", "ai_team_model_input");
    private static final List<String> TABLES = List.of("ai_team_work_item", "ai_team_model_input", "ai_team_call", "ai_chat_message", "ai_team_participant", "ai_chat_session", "ai_team_topic");
    private static final List<String> WORK_FROZEN = List.of("execution_plan", "child_slot", "root_cancellation_generation",
            "source_planning_call_id", "source_decision_digest", "parent_reservation_id", "parent_reserved_model_calls", "parent_reserved_tokens");

    @Override public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        String dialect = c.getMetaData().getDatabaseProductName();
        boolean h2 = "H2".equals(dialect);
        if (!h2 && !"MySQL".equals(dialect)) throw failure("B4_UNSUPPORTED_DIALECT");
        // Validate the entire replacement set before any DDL in this Java migration.
        validatePreviousTriggers(c, h2);
        List<String> creates = h2 ? h2Statements() : mysqlStatements();
        try {
            replaceCheck(c, h2, "ai_team_work_item", "ck_team_work_shape_b3", "ck_team_work_shape_b4", workCheck());
            replaceCheck(c, h2, "ai_team_model_input", "ck_team_model_input_b3", "ck_team_model_input_b4", inputCheck());
            for (String table : REPLACED) {
                for (String suffix : h2 ? List.of("") : List.of("_insert", "_update"))
                    execute(c, "DROP TRIGGER trg_b3_" + table + suffix);
            }
            for (String sql : creates) execute(c, sql);
            LOG.info("B4_GUARDS_INSTALLED version=1.2.11.1");
        } catch (SQLException ex) {
            // MySQL DDL may already be committed. Keep Flyway failure and external logs; never repair globally.
            LOG.severe("B4_DDL_PARTIAL_FAILURE version=1.2.11.1 inspect_schema_and_flyway_history_before_targeted_recovery");
            throw failure("B4_DDL_PARTIAL_FAILURE");
        }
    }

    private static void replaceCheck(Connection c, boolean h2, String table, String oldName, String name, String body) throws SQLException {
        execute(c, "ALTER TABLE " + table + " ADD CONSTRAINT " + name + " CHECK (" + body + ")");
        execute(c, "ALTER TABLE " + table + " DROP " + (h2 ? "CONSTRAINT " : "CHECK ") + oldName);
    }

    /** Exact frozen B3 shape; only its consultation capability clause is extended in a separate branch. */
    private static String oldWorkCheck() throws Exception {
        String old = extract("V1_2_5__agent_team_execution_ledger.sql", "ck_team_work_shape");
        String common = "revision>=0 AND budget_revision>=0 AND fence_token>=0 AND cancellation_generation>=0 AND scope_schema_version=1 AND budget_schema_version=1 "
                + "AND binding_resource_agent_id IS NULL AND max_tool_calls=0 AND reserved_tool_calls=0 AND consumed_tool_calls=0 "
                + "AND max_tokens>0 AND reserved_tokens>=0 AND consumed_tokens>=0 AND reserved_model_calls>=0 AND consumed_model_calls>=0 AND reserved_model_calls<=max_model_calls-consumed_model_calls "
                + "AND calls_admitted_total>=0 AND calls_admitted_total<=max_calls AND children_admitted_total>=0 AND children_admitted_total<=max_children AND rounds_started_total>=0 AND rounds_started_total<=max_rounds "
                + "AND ((state='FINISHED' AND outcome IS NOT NULL AND outcome IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN') AND collaboration_stage='FINISHED') OR (state IN ('QUEUED','RUNNING','WAITING_CHILDREN','PAUSED','CANCELLING') AND outcome IS NULL AND collaboration_stage IN ('PLANNING','CONSULTING','SUMMARIZING'))) "
                + "AND ((lease_owner_id IS NULL AND lease_expires_at IS NULL) OR (lease_owner_id IS NOT NULL AND lease_expires_at IS NOT NULL AND fence_token>0)) "
                + "AND (state<>'RUNNING' OR (active_run_id IS NOT NULL AND lease_owner_id IS NOT NULL AND lease_expires_at IS NOT NULL)) "
                + "AND (state<>'WAITING_CHILDREN' OR (collaboration_stage='CONSULTING' AND active_run_id IS NULL AND lease_owner_id IS NULL AND lease_expires_at IS NULL))";
        String empty = "child_slot IS NULL AND root_cancellation_generation IS NULL AND source_planning_call_id IS NULL AND source_decision_digest IS NULL AND parent_reservation_id IS NULL AND parent_reserved_model_calls IS NULL AND parent_reserved_tokens IS NULL AND parent_settlement_state IS NULL AND parent_settlement_revision IS NULL";
        String root = "parent_work_item_id IS NULL AND parent_scope_snapshot_id IS NULL AND root_work_item_id=id AND depth=0 AND consultation_round=0 AND " + empty + " AND max_model_calls=4 AND max_calls=6 AND max_depth=1 AND max_rounds=1 AND max_children=2";
        String child = "parent_work_item_id IS NOT NULL AND parent_work_item_id=root_work_item_id AND parent_scope_snapshot_id IS NOT NULL AND root_work_item_id<>id AND depth=1 AND consultation_round=1 "
                + "AND child_slot IS NOT NULL AND child_slot IN (1,2) AND root_cancellation_generation IS NOT NULL AND root_cancellation_generation>=0 AND source_planning_call_id IS NOT NULL AND source_decision_digest IS NOT NULL "
                + "AND parent_reservation_id IS NOT NULL AND parent_reserved_model_calls IS NOT NULL AND parent_reserved_model_calls=1 AND parent_reserved_tokens IS NOT NULL AND parent_reserved_tokens>0 "
                + "AND parent_settlement_state IS NOT NULL AND parent_settlement_revision IS NOT NULL AND ((parent_settlement_state='RESERVED' AND parent_settlement_revision=0) OR (parent_settlement_state='SETTLED' AND parent_settlement_revision>0)) "
                + "AND max_model_calls=1 AND max_calls=2 AND max_depth=0 AND max_rounds=0 AND max_children=0 AND collaboration_stage IN ('CONSULTING','FINISHED') AND state<>'WAITING_CHILDREN'";
        return "(execution_plan='SINGLE_MODEL' AND collaboration_stage='NONE' AND cancellation_generation>=0 AND " + empty + " AND " + old + ") OR (execution_plan='ONE_ROUND_TWO_EXPERTS' AND " + common + " AND ((" + root + ") OR (" + child + ")))";
    }

    private static String workCheck() throws Exception {
        String old = oldWorkCheck();
        String bound = old.replace("scope_schema_version=1", "scope_schema_version=2")
                .replace("binding_resource_agent_id IS NULL", "binding_resource_agent_id IS NOT NULL");
        return "((" + old + ") AND binding_resource_agent_id IS NULL AND scope_membership_revision IS NULL) OR (execution_plan='ONE_ROUND_TWO_EXPERTS' AND binding_resource_agent_id IS NOT NULL AND scope_schema_version=2 AND scope_membership_revision IS NOT NULL AND scope_membership_revision>=0 AND (" + bound + "))";
    }

    private static String inputCheck() throws Exception {
        return extract("V1_2_6__agent_team_model_input.sql", "ck_team_model_input")
                .replace("input_schema_version=1", "((model_phase='SINGLE' AND input_schema_version=1) OR (model_phase IN ('PLANNING','EXPERT','SUMMARY') AND input_schema_version IN (2,3)))");
    }

    private static String extract(String file, String name) throws Exception {
        String text;
        try (var in = V1_2_11_1__agent_team_bound_facts_guards.class.getResourceAsStream("/db/migration/" + file)) {
            if (in == null) throw failure("B4_MIGRATION_RESOURCE_MISSING");
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        int marker = text.indexOf("CONSTRAINT " + name + " CHECK");
        if (marker < 0) throw failure("B4_CHECK_CONTRACT_CHANGED");
        int start = text.indexOf('(', marker), depth = 0;
        for (int i = start; i < text.length(); i++) {
            if (text.charAt(i) == '(') depth++;
            else if (text.charAt(i) == ')' && --depth == 0) return text.substring(start, i + 1);
        }
        throw failure("B4_CHECK_CONTRACT_CHANGED");
    }

    private static String oldWorkPredicate(String n) {
        return "SELECT 1 WHERE " + n + ".execution_plan='SINGLE_MODEL' OR EXISTS (SELECT 1 FROM ai_chat_session s WHERE s.id=" + n + ".session_id AND s.runtime_mode='CONSULTATION_V1' AND s.resource_agent_id IS NULL AND ((" + n + ".parent_work_item_id IS NULL) OR EXISTS (SELECT 1 FROM ai_team_work_item root JOIN ai_team_call plan ON plan.id=" + n + ".source_planning_call_id WHERE root.id=" + n + ".parent_work_item_id AND root.id=" + n + ".root_work_item_id AND root.session_id=" + n + ".session_id AND root.topic_id=" + n + ".topic_id AND root.execution_plan='ONE_ROUND_TWO_EXPERTS' AND root.cancellation_generation=" + n + ".root_cancellation_generation AND root.state='RUNNING' AND root.collaboration_stage='PLANNING' AND plan.work_item_id=root.id AND plan.model_phase='PLANNING' AND plan.status='SUCCEEDED' AND plan.decision_digest=" + n + ".source_decision_digest AND root.initiator_user_id=" + n + ".initiator_user_id AND root.coordinator_participant_id=" + n + ".coordinator_participant_id AND root.scope_snapshot_id=" + n + ".parent_scope_snapshot_id)))";
    }

    private static String oldInputPredicate(String n) {
        String basic = "SELECT 1 FROM ai_team_work_item w JOIN ai_chat_session s ON s.id=w.session_id JOIN ai_chat_message m ON m.id=" + n + ".source_message_id JOIN ai_team_reception_operation reception ON reception.id=m.reception_operation_id WHERE w.id=" + n + ".work_item_id AND s.resource_agent_id IS NULL AND w.binding_resource_agent_id IS NULL AND s.team_schema_version=1 AND s.team_enabled_at IS NOT NULL AND s.archived_at IS NULL AND m.session_id=w.session_id AND m.topic_id=w.topic_id AND m.provenance_type='USER_SUBMISSION' AND m.sender_kind='USER' AND m.kind='TEXT' AND m.sender_user_id=w.initiator_user_id AND m.initiator_user_id=w.initiator_user_id AND reception.operation_type='SEND_MESSAGE' AND reception.session_id=w.session_id AND reception.requester_user_id=w.initiator_user_id AND reception.status IN ('ACCEPTED','APPLIED') AND m.message_seq<=" + n + ".message_cutoff_seq AND " + n + ".message_cutoff_seq<=s.last_message_seq AND ((" + n + ".model_phase IN ('SINGLE','PLANNING') AND w.parent_work_item_id IS NULL AND w.recipient_participant_id=" + n + ".speaker_participant_id) OR (" + n + ".model_phase IN ('EXPERT','SUMMARY') AND EXISTS (SELECT 1 FROM ai_team_model_input base JOIN ai_team_call plan ON plan.id=" + n + ".source_planning_call_id WHERE base.id=" + n + ".base_input_id AND base.model_phase='PLANNING' AND base.work_item_id=w.root_work_item_id AND base.source_message_id=" + n + ".source_message_id AND plan.work_item_id=base.work_item_id AND plan.model_phase='PLANNING' AND plan.status='SUCCEEDED' AND plan.decision_digest=" + n + ".source_decision_digest) AND ((" + n + ".model_phase='EXPERT' AND w.parent_work_item_id IS NOT NULL AND w.recipient_participant_id=" + n + ".speaker_participant_id AND EXISTS (SELECT 1 FROM ai_team_call q WHERE q.id=" + n + ".consultation_call_id AND q.work_item_id=w.id AND q.call_kind='CONSULTATION' AND q.recipient_participant_id=" + n + ".speaker_participant_id)) OR (" + n + ".model_phase='SUMMARY' AND w.parent_work_item_id IS NULL AND w.coordinator_participant_id=" + n + ".speaker_participant_id";
        for (int i = 1; i <= 2; i++) basic += " AND " + slotPredicate(n, i);
        String raw = basic + "))))";
        return "SELECT 1 WHERE EXISTS (" + raw + ") AND (" + n + ".model_phase<>'SUMMARY' OR EXISTS (SELECT 1 FROM ai_team_work_item root WHERE root.id=" + n + ".work_item_id AND root.state='WAITING_CHILDREN' AND root.collaboration_stage='CONSULTING' AND root.active_run_id IS NULL AND root.lease_owner_id IS NULL AND root.lease_expires_at IS NULL))";
    }

    private static String slotPredicate(String n, int slot) {
        String p = n + ".slot" + slot + "_";
        return "EXISTS (SELECT 1 FROM ai_team_work_item success_child JOIN ai_team_call success_q ON success_q.id=" + p + "consultation_call_id WHERE success_child.id=" + p + "child_work_item_id AND (" + p + "reply_message_id IS NULL OR (success_child.state='FINISHED' AND success_child.outcome='COMPLETED' AND success_q.status='SUCCEEDED'))) AND "
                + "EXISTS (SELECT 1 FROM ai_team_work_item child JOIN ai_team_call q ON q.id=" + p + "consultation_call_id WHERE child.id=" + p + "child_work_item_id AND child.parent_work_item_id=w.id AND child.child_slot=" + slot + " AND child.root_cancellation_generation=w.cancellation_generation AND child.state='FINISHED' AND q.work_item_id=child.id AND q.call_kind='CONSULTATION' AND q.status IN ('SUCCEEDED','FAILED','CANCELLED','UNKNOWN') AND ((" + p + "reply_message_id IS NOT NULL AND EXISTS (SELECT 1 FROM ai_chat_message reply JOIN ai_team_call e ON e.id=reply.call_id WHERE reply.id=" + p + "reply_message_id AND reply.kind='CONSULTATION_REPLY' AND reply.consultation_call_id=q.id AND e.id=" + p + "expert_call_id AND e.work_item_id=child.id AND e.parent_call_id=q.id AND e.status='SUCCEEDED' AND reply.message_seq<=" + n + ".message_cutoff_seq)) OR (" + p + "reply_message_id IS NULL AND ((" + p + "missing_reason='FAILED' AND child.outcome='FAILED' AND q.status='FAILED') OR (" + p + "missing_reason='CANCELLED' AND child.outcome='CANCELLED' AND q.status='CANCELLED') OR (" + p + "missing_reason='REMOTE_UNKNOWN' AND child.outcome='UNKNOWN' AND q.status='UNKNOWN')) AND (" + p + "expert_call_id IS NULL OR EXISTS (SELECT 1 FROM ai_team_call e WHERE e.id=" + p + "expert_call_id AND e.work_item_id=child.id AND e.parent_call_id=q.id AND e.status IN ('FAILED','CANCELLED','UNKNOWN'))))))";
    }

    private static String professional(String participant, String session, String seat) {
        String id = "professional-" + seat + "-model-only-v1", key = "team." + seat + ".model-only.v1";
        return "EXISTS (SELECT 1 FROM ai_team_participant p JOIN ai_team_identity i ON i.id=p.agent_identity_id WHERE p.id=" + participant
                + " AND p.session_id=" + session + " AND p.kind='AGENT' AND p.state='ACTIVE' AND p.agent_identity_kind='PROFESSIONAL' AND p.resource_agent_id IS NULL AND p.role='"
                + (seat.equals("coordinator") ? "COORDINATOR" : "EXPERT") + "' AND BINARY_PLACEHOLDER(i.id,'" + id + "') AND i.kind='PROFESSIONAL' AND i.state='ACTIVE' AND i.resource_agent_id IS NULL AND BINARY_PLACEHOLDER(i.registration_key,'" + key + "') AND BINARY_PLACEHOLDER(i.template_ref,'" + key + "') AND BINARY_PLACEHOLDER(p.template_ref,'" + key + "'))";
    }

    private static String participantShape(String n) {
        List<String> seats = new ArrayList<>();
        for (String seat : List.of("coordinator", "operations", "security")) {
            String key = "team." + seat + ".model-only.v1";
            seats.add("(" + n + ".kind='AGENT' AND " + n + ".agent_identity_kind='PROFESSIONAL' AND " + n + ".resource_agent_id IS NULL AND " + n + ".role='" + (seat.equals("coordinator") ? "COORDINATOR" : "EXPERT")
                    + "' AND EXISTS (SELECT 1 FROM ai_team_identity i WHERE i.id=" + n + ".agent_identity_id AND BINARY_PLACEHOLDER(i.id,'professional-" + seat + "-model-only-v1') AND i.kind='PROFESSIONAL' AND BINARY_PLACEHOLDER(i.registration_key,'" + key + "') AND BINARY_PLACEHOLDER(i.template_ref,'" + key + "') AND BINARY_PLACEHOLDER(" + n + ".template_ref,'" + key + "')))" );
        }
        seats.add("(" + n + ".kind='AGENT' AND " + n + ".agent_identity_kind='RESOURCE' AND " + n + ".role='RESOURCE_REPRESENTATIVE' AND BINARY_PLACEHOLDER(" + n + ".resource_agent_id,s.resource_agent_id) AND EXISTS (SELECT 1 FROM ai_team_identity i WHERE i.id=" + n + ".agent_identity_id AND i.kind='RESOURCE' AND BINARY_PLACEHOLDER(i.resource_agent_id,s.resource_agent_id)))");
        return "SELECT 1 FROM ai_chat_session s WHERE s.id=" + n + ".session_id AND (s.resource_agent_id IS NULL OR s.mode<>'GROUP' OR s.runtime_mode<>'CONSULTATION_V1' OR " + n + ".kind='USER' OR " + String.join(" OR ", seats) + ")";
    }

    private static String roster(String w) {
        String s = w + ".session_id";
        return "EXISTS (SELECT 1 FROM ai_chat_session s JOIN ai_team_topic t ON t.session_id=s.id AND t.id=" + w + ".topic_id JOIN resource_ai_agent resource ON resource.id=s.resource_agent_id WHERE s.id=" + s
                + " AND s.mode='GROUP' AND s.runtime_mode='CONSULTATION_V1' AND s.team_schema_version=1 AND s.team_enabled_at IS NOT NULL AND s.archived_at IS NULL AND BINARY_PLACEHOLDER(s.resource_agent_id," + w + ".binding_resource_agent_id) AND s.coordinator_participant_id=" + w + ".coordinator_participant_id AND t.coordinator_participant_id=" + w + ".coordinator_participant_id"
                + " AND ((resource.resource_type='HOST' AND " + w + ".scope_membership_revision=0) OR (resource.resource_type='CLUSTER' AND " + w + ".scope_membership_revision>0)) AND "
                + professional(w + ".coordinator_participant_id", s, "coordinator")
                + " AND EXISTS (SELECT 1 FROM ai_team_participant seat WHERE seat.session_id=" + s + " AND " + professional("seat.id", s, "operations") + ")"
                + " AND EXISTS (SELECT 1 FROM ai_team_participant seat WHERE seat.session_id=" + s + " AND " + professional("seat.id", s, "security") + ")"
                + " AND (SELECT count(*) FROM ai_team_participant p WHERE p.session_id=" + s + " AND p.kind='AGENT' AND p.state<>'LEFT')=4"
                + " AND EXISTS (SELECT 1 FROM ai_team_participant p JOIN ai_team_identity i ON i.id=p.agent_identity_id WHERE p.session_id=" + s + " AND p.kind='AGENT' AND p.state='ACTIVE' AND p.role='RESOURCE_REPRESENTATIVE' AND p.agent_identity_kind='RESOURCE' AND i.kind='RESOURCE' AND i.state='ACTIVE' AND BINARY_PLACEHOLDER(p.resource_agent_id,s.resource_agent_id) AND BINARY_PLACEHOLDER(i.resource_agent_id,s.resource_agent_id)))";
    }

    private static String boundWork(String n) {
        String old = oldWorkPredicate(n).replace("s.resource_agent_id IS NULL", "s.resource_agent_id=" + n + ".binding_resource_agent_id");
        return "SELECT 1 WHERE " + n + ".binding_resource_agent_id IS NOT NULL AND " + n + ".scope_schema_version=2 AND " + n + ".execution_plan='ONE_ROUND_TWO_EXPERTS' AND " + roster(n)
                + " AND (" + professional(n + ".execution_owner_id", n + ".session_id", "coordinator") + " OR " + professional(n + ".execution_owner_id", n + ".session_id", "operations") + " OR " + professional(n + ".execution_owner_id", n + ".session_id", "security") + ")"
                + " AND EXISTS (" + old + ") AND ((" + n + ".parent_work_item_id IS NULL AND " + n + ".recipient_participant_id=" + n + ".coordinator_participant_id) OR ("
                + "(" + professional(n + ".recipient_participant_id", n + ".session_id", "operations") + " OR " + professional(n + ".recipient_participant_id", n + ".session_id", "security") + ")"
                + " AND EXISTS (SELECT 1 FROM ai_team_work_item root WHERE root.id=" + n + ".parent_work_item_id AND root.scope_schema_version=" + n + ".scope_schema_version AND BINARY_PLACEHOLDER(root.binding_resource_agent_id," + n + ".binding_resource_agent_id) AND root.scope_membership_revision=" + n + ".scope_membership_revision AND BINARY_PLACEHOLDER(root.scope_digest," + n + ".scope_digest) AND root.scope_captured_at=" + n + ".scope_captured_at)"
                + " AND NOT EXISTS (SELECT 1 FROM ai_team_work_item sibling WHERE sibling.parent_work_item_id=" + n + ".parent_work_item_id AND sibling.recipient_participant_id=" + n + ".recipient_participant_id AND sibling.id<>" + n + ".id)))";
    }

    private static String boundInput(String n) {
        String old = oldInputPredicate(n).replace("s.resource_agent_id IS NULL AND w.binding_resource_agent_id IS NULL", "s.resource_agent_id=w.binding_resource_agent_id AND w.binding_resource_agent_id IS NOT NULL");
        return "SELECT 1 FROM ai_team_work_item w WHERE w.id=" + n + ".work_item_id AND w.session_id=" + n + ".session_id AND w.topic_id=" + n + ".topic_id AND w.scope_schema_version=2 AND w.execution_plan='ONE_ROUND_TWO_EXPERTS' AND " + n + ".input_schema_version=3 AND " + n + ".model_phase IN ('PLANNING','EXPERT','SUMMARY') AND " + roster("w")
                + " AND EXISTS (" + old + ") AND ((" + professional(n + ".speaker_participant_id", "w.session_id", "coordinator") + ") OR (" + professional(n + ".speaker_participant_id", "w.session_id", "operations") + ") OR (" + professional(n + ".speaker_participant_id", "w.session_id", "security") + "))"
                + " AND EXISTS (SELECT 1 FROM ai_team_identity i WHERE i.id=" + n + ".speaker_agent_identity_id AND BINARY_PLACEHOLDER(i.template_ref," + n + ".template_ref)) AND BINARY_PLACEHOLDER(" + n + ".template_version,'v1')"
                + " AND (" + n + ".model_phase='PLANNING' OR EXISTS (SELECT 1 FROM ai_team_model_input base JOIN ai_team_work_item root ON root.id=base.work_item_id WHERE base.id=" + n + ".base_input_id AND base.input_schema_version=3 AND base.model_phase='PLANNING' AND root.id=w.root_work_item_id AND root.session_id=w.session_id AND root.topic_id=w.topic_id AND root.scope_schema_version=w.scope_schema_version AND BINARY_PLACEHOLDER(root.binding_resource_agent_id,w.binding_resource_agent_id) AND root.scope_membership_revision=w.scope_membership_revision AND BINARY_PLACEHOLDER(root.scope_digest,w.scope_digest) AND root.scope_captured_at=w.scope_captured_at))";
    }

    private static String predicate(String table, String n) {
        return switch (table) {
            case "ai_team_participant" -> participantShape(n);
            case "ai_chat_session" -> "SELECT 1 WHERE " + n + ".resource_agent_id IS NULL OR " + n + ".mode<>'GROUP' OR " + n + ".runtime_mode<>'CONSULTATION_V1' OR " + n + ".coordinator_participant_id IS NULL OR " + professional(n + ".coordinator_participant_id", n + ".id", "coordinator");
            case "ai_team_topic" -> "SELECT 1 FROM ai_chat_session s WHERE s.id=" + n + ".session_id AND (s.resource_agent_id IS NULL OR s.mode<>'GROUP' OR s.runtime_mode<>'CONSULTATION_V1' OR ((s.coordinator_participant_id IS NULL OR s.coordinator_participant_id=" + n + ".coordinator_participant_id) AND " + professional(n + ".coordinator_participant_id", n + ".session_id", "coordinator") + "))";
            case "ai_team_work_item" -> "SELECT 1 WHERE (" + n + ".binding_resource_agent_id IS NULL AND EXISTS (" + oldWorkPredicate(n) + ")) OR EXISTS (" + boundWork(n) + ")";
            case "ai_team_model_input" -> "SELECT 1 WHERE (" + n + ".input_schema_version IN (1,2) AND EXISTS (" + oldInputPredicate(n) + ")) OR EXISTS (" + boundInput(n) + ")";
            case "ai_team_call" -> "SELECT 1 FROM ai_team_work_item w WHERE w.id=" + n + ".work_item_id AND (w.binding_resource_agent_id IS NULL OR (" + roster("w")
                    + " AND ((" + n + ".call_kind='MODEL' AND EXISTS (SELECT 1 FROM ai_team_model_input i WHERE i.id=" + n + ".model_input_id AND i.input_schema_version=3) AND ((" + n + ".model_phase IN ('PLANNING','SUMMARY') AND " + professional(n + ".speaker_participant_id", "w.session_id", "coordinator") + ") OR (" + n + ".model_phase='EXPERT' AND (" + professional(n + ".speaker_participant_id", "w.session_id", "operations") + " OR " + professional(n + ".speaker_participant_id", "w.session_id", "security") + ")))) OR (" + n + ".call_kind='CONSULTATION' AND " + professional(n + ".speaker_participant_id", "w.session_id", "coordinator") + " AND (" + professional(n + ".recipient_participant_id", "w.session_id", "operations") + " OR " + professional(n + ".recipient_participant_id", "w.session_id", "security") + ")))))";
            case "ai_chat_message" -> "SELECT 1 WHERE " + n + ".provenance_type IS NULL OR " + n + ".provenance_type<>'AGENT_RUN' OR EXISTS (SELECT 1 FROM ai_team_work_item w JOIN ai_team_call c ON c.work_item_id=w.id WHERE c.id=" + n + ".call_id AND (w.binding_resource_agent_id IS NULL OR (" + roster("w") + " AND (" + professional(n + ".sender_participant_id", "w.session_id", "coordinator") + " OR " + professional(n + ".sender_participant_id", "w.session_id", "operations") + " OR " + professional(n + ".sender_participant_id", "w.session_id", "security") + "))))";
            default -> throw new IllegalArgumentException("B4_UNKNOWN_TABLE");
        };
    }

    private static Map<String, List<String>> enums(String table) {
        return table.equals("ai_team_work_item") ? Map.of("execution_plan", List.of("SINGLE_MODEL", "ONE_ROUND_TWO_EXPERTS"), "collaboration_stage", List.of("NONE", "PLANNING", "CONSULTING", "SUMMARIZING", "FINISHED"), "parent_settlement_state", List.of("RESERVED", "SETTLED"))
                : Map.of("model_phase", List.of("SINGLE", "PLANNING", "EXPERT", "SUMMARY"), "slot1_missing_reason", List.of("FAILED", "CANCELLED", "REMOTE_UNKNOWN"), "slot2_missing_reason", List.of("FAILED", "CANCELLED", "REMOTE_UNKNOWN"));
    }

    private static String canonicalMysql(String table, boolean update) {
        StringBuilder sql = new StringBuilder();
        enums(table).forEach((col, values) -> sql.append("IF NEW.").append(col).append(" IS NOT NULL ").append(update ? "AND NOT (CAST(OLD." + col + " AS BINARY) <=> CAST(NEW." + col + " AS BINARY)) " : "").append("AND NOT (").append(String.join(" OR ", values.stream().map(v -> "CAST(NEW." + col + " AS BINARY)=CAST('" + v + "' AS BINARY)").toList())).append(") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_ENUM'; END IF; "));
        return sql.toString();
    }

    private static String oldInsertBody(String table) {
        String rule = table.equals("ai_team_work_item") ? oldWorkPredicate("NEW") : oldInputPredicate("NEW");
        return "BEGIN " + canonicalMysql(table, false) + "IF NOT EXISTS (" + rule + ") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_RELATION'; END IF; END";
    }

    private static String oldUpdateBody(String table) {
        if (table.equals("ai_team_model_input")) return "BEGIN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_IMMUTABLE';  END";
        return "BEGIN " + canonicalMysql(table, true) + "IF " + String.join(" OR ", WORK_FROZEN.stream().map(V1_2_11_1__agent_team_bound_facts_guards::changed).toList()) + " THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_IMMUTABLE'; END IF; "
                + "IF NEW.cancellation_generation<OLD.cancellation_generation THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_CANCELLATION_GENERATION'; END IF; IF OLD.parent_settlement_state='SETTLED' AND (NOT (CAST(OLD.parent_settlement_state AS BINARY) <=> CAST(NEW.parent_settlement_state AS BINARY)) OR NEW.parent_settlement_revision<OLD.parent_settlement_revision) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_PARENT_SETTLEMENT'; END IF; IF NOT (CAST(OLD.collaboration_stage AS BINARY) <=> CAST(NEW.collaboration_stage AS BINARY)) AND NOT ((OLD.collaboration_stage='PLANNING' AND NEW.collaboration_stage IN ('CONSULTING','FINISHED')) OR (OLD.collaboration_stage='CONSULTING' AND NEW.collaboration_stage IN ('SUMMARIZING','FINISHED')) OR (OLD.collaboration_stage='SUMMARIZING' AND NEW.collaboration_stage='FINISHED')) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_STAGE'; END IF;  END";
    }

    private static String changed(String col) { return "NOT (CAST(OLD." + col + " AS BINARY) <=> CAST(NEW." + col + " AS BINARY))"; }

    /** Production CREATE statements; tests must exercise this exact generator. Old call/message guards stay installed. */
    public static List<String> mysqlStatements() {
        List<String> result = new ArrayList<>();
        for (String table : TABLES) {
            String validation = "IF NOT EXISTS (" + render(predicate(table, "NEW"), false) + ") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B4_RELATION'; END IF; ";
            result.add("CREATE TRIGGER trg_b4_" + table + "_insert BEFORE INSERT ON " + table + " FOR EACH ROW BEGIN "
                    + (REPLACED.contains(table) ? canonicalMysql(table, false) : "") + validation + "END");
            String body;
            if (table.equals("ai_team_work_item")) body = oldUpdateBody(table).replaceFirst(" END$", "") + " IF " + changed("scope_membership_revision") + " THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B4_SCOPE_IMMUTABLE'; END IF; END";
            else if (table.equals("ai_team_model_input")) body = oldUpdateBody(table);
            else body = table.equals("ai_team_call") ? "BEGIN IF NOT (OLD.status <=> NEW.status) THEN " + validation + "END IF; END" : "BEGIN " + validation + "END";
            result.add("CREATE TRIGGER trg_b4_" + table + "_update BEFORE UPDATE ON " + table + " FOR EACH ROW " + body);
        }
        return List.copyOf(result);
    }

    private static String h2Source(String owner, String table) {
        return "org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { " + owner + ".check(c,\"" + table + "\",o,n); } }; }";
    }

    private static List<String> h2Statements() {
        return TABLES.stream().map(table -> "CREATE TRIGGER trg_b4_" + table + " BEFORE INSERT, UPDATE" + (table.equals("ai_team_model_input") ? ", DELETE" : "") + " ON " + table + " FOR EACH ROW AS '" + h2Source(V1_2_11_1__agent_team_bound_facts_guards.class.getName(), table).replace("'", "''") + "'").toList();
    }

    private static String render(String sql, boolean h2) {
        // All operands are declared string IDs/keys. Exact equality avoids MySQL collation folding.
        var matcher = java.util.regex.Pattern.compile("BINARY_PLACEHOLDER\\(([^,()]+),([^()]+?)\\)").matcher(sql);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) matcher.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(h2
                ? matcher.group(1) + "=" + matcher.group(2)
                : "CAST(" + matcher.group(1) + " AS BINARY)=CAST(" + matcher.group(2) + " AS BINARY)"));
        matcher.appendTail(result);
        return result.toString();
    }

    /** H2 delegates here. Existing V5 core immutability and B3 call/message triggers remain independent. */
    public static void check(Connection c, String table, Object[] old, Object[] next) throws SQLException {
        Map<String, Integer> index = new TreeMap<>();
        Map<String, String> types = new HashMap<>();
        try (var s = c.createStatement(); var r = s.executeQuery("SELECT * FROM " + table + " WHERE 1=0")) {
            var md = r.getMetaData();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                String col = md.getColumnName(i).toLowerCase(Locale.ROOT); index.put(col, i - 1);
                types.put(col, switch (md.getColumnType(i)) { case Types.BIGINT -> "BIGINT"; case Types.INTEGER -> "INTEGER"; case Types.BOOLEAN, Types.BIT -> "BOOLEAN"; case Types.TIMESTAMP -> "TIMESTAMP"; default -> "VARCHAR"; });
            }
        }
        if (table.equals("ai_team_model_input") && old != null) throw failure(next == null ? "MODEL_INPUT_RETAINED" : "MODEL_INPUT_IMMUTABLE");
        if (REPLACED.contains(table)) for (var e : enums(table).entrySet()) {
            Object value = next[index.get(e.getKey())];
            if (value != null && (old == null || !Objects.equals(old[index.get(e.getKey())], value)) && !e.getValue().contains(value)) throw failure("B3_ENUM");
        }
        if (old != null) {
            if (table.equals("ai_team_work_item")) {
                // Public update entry point preserves all frozen B3 work checks; it performs no insert/global predicate.
                V1_2_8_1__agent_team_consultation_guards.check(c, table, old, next);
                if (!Objects.deepEquals(old[index.get("scope_membership_revision")], next[index.get("scope_membership_revision")])) throw failure("B4_SCOPE_IMMUTABLE");
            }
            if (table.equals("ai_team_work_item") || (table.equals("ai_team_call") && Objects.equals(old[index.get("status")], next[index.get("status")]))) return;
        }
        List<String> cols = new ArrayList<>(index.keySet());
        String row = "(SELECT " + String.join(",", cols.stream().map(k -> "CAST(? AS " + types.get(k) + ") AS " + k).toList()) + ") n";
        try (var p = c.prepareStatement("SELECT count(*) FROM " + row + " WHERE EXISTS (" + render(predicate(table, "n"), true) + ")")) {
            for (int i = 0; i < cols.size(); i++) p.setObject(i + 1, next[index.get(cols.get(i))]);
            try (var r = p.executeQuery()) { r.next(); if (r.getInt(1) != 1) throw failure("B4_RELATION"); }
        }
    }

    /** Order-insensitive only for independent top-level IF blocks (V8 Map.of enum iteration is unspecified). */
    public static String definitionHash(String body) {
        String text = body.replaceAll("\\s+", " ").trim();
        if (text.startsWith("BEGIN ") && text.endsWith(" END")) text = text.substring(6, text.length() - 4).trim();
        List<String> blocks = new ArrayList<>(Arrays.asList(text.split("END IF;")));
        blocks.replaceAll(String::trim); blocks.removeIf(String::isEmpty); Collections.sort(blocks);
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(String.join("\n", blocks).getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException("B4_HASH_FAILED"); }
    }

    public static Map<String, String> previousMysqlTriggerHashes() {
        Map<String, String> result = new TreeMap<>();
        for (String table : REPLACED) {
            result.put("trg_b3_" + table + "_insert", definitionHash(oldInsertBody(table)));
            result.put("trg_b3_" + table + "_update", definitionHash(oldUpdateBody(table)));
        }
        return Collections.unmodifiableMap(result);
    }

    private static void validatePreviousTriggers(Connection c, boolean h2) throws SQLException {
        if (h2) {
            for (String table : REPLACED) {
                String name = "trg_b3_" + table;
                String actualName = c.getMetaData().storesUpperCaseIdentifiers() ? name.toUpperCase(java.util.Locale.ROOT) : name;
                String actualTable = c.getMetaData().storesUpperCaseIdentifiers() ? table.toUpperCase(java.util.Locale.ROOT) : table;
                Set<String> events = new HashSet<>();
                try (var p = c.prepareStatement("SELECT EVENT_MANIPULATION,ACTION_TIMING,EVENT_OBJECT_TABLE,ACTION_ORIENTATION FROM INFORMATION_SCHEMA.TRIGGERS WHERE TRIGGER_SCHEMA=CURRENT_SCHEMA AND TRIGGER_NAME=?")) {
                    p.setString(1, actualName);
                    try (var r = p.executeQuery()) { while (r.next()) {
                        events.add(r.getString(1));
                        if (!"BEFORE".equals(r.getString(2)) || !actualTable.equals(r.getString(3)) || !"ROW".equals(r.getString(4))) throw failure("B4_PREVIOUS_TRIGGER_IDENTITY");
                    } }
                }
                Set<String> expected = table.equals("ai_team_model_input") ? Set.of("INSERT", "UPDATE", "DELETE") : Set.of("INSERT", "UPDATE");
                if (!events.equals(expected)) throw failure("B4_PREVIOUS_TRIGGER_EVENTS");
                String source = h2Source(V1_2_8_1__agent_team_consultation_guards.class.getName(), table).replace("'", "''");
                boolean found = false;
                try (var s = c.createStatement(); var r = s.executeQuery("SCRIPT NODATA")) { while (r.next()) {
                    String ddl = r.getString(1); if (ddl.contains("\"" + actualName + "\"") && ddl.contains(source)) found = true;
                } }
                if (!found) throw failure("B4_PREVIOUS_TRIGGER_HASH");
                LOG.info("B4_TRIGGER_PREFLIGHT name=" + name + " hash=" + definitionHash(source));
            }
        } else {
            for (var entry : previousMysqlTriggerHashes().entrySet()) {
                String name = entry.getKey();
                String table = name.contains("model_input") ? "ai_team_model_input" : "ai_team_work_item";
                try (var p = c.prepareStatement("SELECT EVENT_MANIPULATION,ACTION_TIMING,EVENT_OBJECT_TABLE,ACTION_STATEMENT,ACTION_ORIENTATION FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE() AND TRIGGER_NAME=?")) {
                    p.setString(1, name);
                    try (var r = p.executeQuery()) {
                        if (!r.next() || !(name.endsWith("_insert") ? "INSERT" : "UPDATE").equals(r.getString(1)) || !"BEFORE".equals(r.getString(2)) || !table.equals(r.getString(3)) || !"ROW".equals(r.getString(5))) throw failure("B4_PREVIOUS_TRIGGER_IDENTITY");
                        String actual = definitionHash(r.getString(4));
                        if (!entry.getValue().equals(actual) || r.next()) throw failure("B4_PREVIOUS_TRIGGER_HASH");
                        LOG.info("B4_TRIGGER_PREFLIGHT name=" + name + " hash=" + actual);
                    }
                }
            }
        }
    }

    private static SQLException failure(String code) { return new SQLException(code, "45000"); }
    private static void execute(Connection c, String sql) throws SQLException { try (var s = c.createStatement()) { s.execute(sql); } }
}
