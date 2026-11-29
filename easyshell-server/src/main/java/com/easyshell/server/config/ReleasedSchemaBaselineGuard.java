package com.easyshell.server.config;

import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Read-only admission check before adopting a released, Hibernate-managed 1.1.2 database. */
@Component
public class ReleasedSchemaBaselineGuard implements Callback {
    private final boolean proofGuardAllowed;

    public ReleasedSchemaBaselineGuard() { this(false); }

    /** Tests may allow their already validated nonce guard, never a production environment override. */
    public ReleasedSchemaBaselineGuard(boolean proofGuardAllowed) { this.proofGuardAllowed = proofGuardAllowed; }
    private static final Map<String, Set<String>> REQUIRED = Map.ofEntries(
            table("agent", "id ip hostname status"),
            table("agent_definitions", "id name mode permissions system_prompt enabled max_iterations"),
            table("agent_tag", "agent_id tag_id"),
            table("ai_chat_message", "id session_id role content"),
            table("ai_chat_session", "id user_id title message_count"),
            table("ai_inspect_report", "id scheduled_task_id created_by ai_analysis script_output status"),
            table("ai_iteration_message", "id session_id iteration role content"),
            table("ai_scheduled_task", "id created_by name enabled task_type target_type target_ids cron_expression"),
            table("ai_session_summary", "id session_id user_id summary"),
            table("ai_sop_template", "id title steps_json confidence enabled success_count total_count"),
            table("audit_log", "id user_id username action detail result created_at"),
            table("cluster", "id name created_by"),
            table("cluster_agent", "cluster_id agent_id"),
            table("host_credential", "id agent_id ip ssh_username ssh_port auth_type provision_status"),
            table("host_software_inventory", "id agent_id software_name software_type detected_at is_docker_container"),
            table("job", "id task_id agent_id status output"),
            table("metric_snapshot", "id agent_id recorded_at"),
            table("script", "id name content script_type version is_public is_template created_by"),
            table("system_config", "id config_key config_value config_group"),
            table("sys_user", "id username password role status"),
            table("tag", "id name color"),
            table("task", "id name status created_by script_content script_type timeout_seconds target_agent_ids"));

    private static Map.Entry<String, Set<String>> table(String name, String columns) {
        return Map.entry(name, Set.of(columns.split(" ")));
    }

    private static final Set<String> TEAM_SESSION_COLUMNS = Set.of("mode", "coordinator_participant_id", "revision",
            "archived_at", "last_message_seq", "last_event_seq", "team_schema_version", "team_enabled_at", "runtime_mode");
    private static final Set<String> TEAM_MESSAGE_COLUMNS = Set.of("message_seq", "topic_id", "kind", "reply_to_message_id",
            "initiator_user_id", "payload_schema_version", "payload_json", "sender_kind", "sender_user_id",
            "sender_participant_id", "sender_agent_identity_id", "sender_producer", "sender_display_name_snapshot",
            "provenance_type", "reception_operation_id", "source_event_id", "legacy_message_id",
            "work_item_id", "run_id", "call_id", "consultation_call_id");

    @Override public boolean supports(Event event, Context context) { return event == Event.BEFORE_BASELINE; }
    @Override public boolean canHandleInTransaction(Event event, Context context) { return true; }
    @Override public String getCallbackName() { return "released-1.1.2-baseline-guard"; }

    @Override public void handle(Event event, Context context) {
        if (!supports(event, context)) return;
        if (!"1.1.2".equals(context.getConfiguration().getBaselineVersion().getVersion())) {
            throw new IllegalStateException("Only released 1.1.2 databases may be adopted automatically");
        }
        Map<String, Set<String>> actual = new HashMap<>();
        try (var query = context.getConnection().prepareStatement(
                "SELECT table_name, column_name FROM information_schema.columns WHERE table_schema=SCHEMA()");
             var rows = query.executeQuery()) {
            while (rows.next()) actual.computeIfAbsent(rows.getString(1).toLowerCase(Locale.ROOT), key -> new HashSet<>())
                    .add(rows.getString(2).toLowerCase(Locale.ROOT));
        } catch (SQLException unavailable) {
            throw new IllegalStateException("Cannot verify released database schema; baseline refused");
        }
        // Extra tables are not an undocumented upgrade path (including unpublished lite/ACL experiments).
        if (proofGuardAllowed) actual.remove("easyshell_proof_guard");
        // Flyway may create its empty history table before invoking BEFORE_BASELINE.
        if (actual.containsKey("flyway_schema_history")) {
            try (var query = context.getConnection().createStatement()) {
                String quote = context.getConnection().getMetaData().getIdentifierQuoteString();
                try (var rows = query.executeQuery("SELECT COUNT(*) FROM " + quote + "flyway_schema_history" + quote)) {
                rows.next();
                if (rows.getLong(1) != 0) throw new IllegalStateException("Existing migration history cannot be baselined");
                }
            } catch (SQLException unavailable) {
                throw new IllegalStateException("Cannot verify migration history; baseline refused");
            }
            actual.remove("flyway_schema_history");
        }
        if (!actual.keySet().equals(REQUIRED.keySet())) {
            throw new IllegalStateException("Database is not the complete released 1.1.2 schema; baseline refused");
        }
        for (var table : REQUIRED.entrySet()) {
            if (!actual.get(table.getKey()).containsAll(table.getValue())) {
                throw new IllegalStateException("Released 1.1.2 required columns are missing; baseline refused");
            }
        }
        if (actual.get("host_credential").stream().anyMatch(Set.of("archived_at", "active_attempt_id", "latest_attempt_id", "target_revision", "eligible_revision", "inspected_at")::contains)
                || actual.get("ai_chat_session").contains("resource_agent_id")
                || actual.get("ai_chat_session").stream().anyMatch(TEAM_SESSION_COLUMNS::contains)
                || actual.get("ai_chat_message").stream().anyMatch(TEAM_MESSAGE_COLUMNS::contains)
                || actual.get("ai_scheduled_task").contains("execution_user_id")
                || actual.get("job").stream().anyMatch(Set.of("target_generation", "bound_required")::contains)
                || actual.get("ai_inspect_report").stream().anyMatch(Set.of(
                "pending_task_id", "execution_task_id", "postprocess_state", "postprocess_config_json")::contains)) {
            throw new IllegalStateException("Unreleased lite columns already exist; baseline refused before business DDL");
        }
        try (var query = context.getConnection().prepareStatement(
                "SELECT table_name FROM information_schema.table_constraints WHERE table_schema=SCHEMA() "
                        + "AND constraint_type='PRIMARY KEY'"); var rows = query.executeQuery()) {
            Set<String> keyed = new HashSet<>();
            while (rows.next()) keyed.add(rows.getString(1).toLowerCase(Locale.ROOT));
            if (!keyed.containsAll(REQUIRED.keySet())) {
                throw new IllegalStateException("Released table primary keys are missing; baseline refused");
            }
        } catch (SQLException unavailable) {
            throw new IllegalStateException("Cannot verify released primary keys; baseline refused");
        }
    }
}
