package db.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;

/** Candidate physical-schema boundary only. Does not claim JPA/consumer compatibility. */
public final class FinalSchemaContract {
    private static final Set<String> HOST_FACTS_TABLES = Set.of("host_facts_run", "host_facts_section");
    static final Set<String> RULE_TABLES = Set.of("cluster_rule_version", "cluster_rule_current",
            "cluster_rule_batch", "cluster_rule_batch_target", "cluster_rule_pin", "cluster_rule_preview",
            "cluster_rule_preview_host");
    private static final Set<String> TAG_SUGGESTION_TABLES = Set.of("host_tag_suggestion_proposal",
            "host_tag_suggestion_application", "host_tag_suggestion_application_item");
    private static final Map<String, Set<String>> HOST_BATCH_COLUMNS = Map.of(
            "host_batch_operation", Set.of("id", "actor_id", "session_generation", "session_token_id", "action", "values_json",
                    "suggested_url", "created_at", "expires_at", "confirmed_at", "expanded_at"),
            "host_batch_target", Set.of("batch_id", "position", "target_key", "agent_id", "credential_id", "label",
                    "ip", "generation", "applicability", "preview_reason", "current_url", "canary", "fingerprint",
                    "status", "reason", "reference_type", "reference_id", "claimed_at", "retryable"));
    private static final Map<String, Set<String>> HOST_INVENTORY_COLUMNS = Map.of(
            "host_inventory_run", Set.of("id", "agent_id", "generation", "actor_id", "task_id", "job_id",
                    "evidence_ref", "status", "started_at", "deadline_at", "finished_at", "receipt_id", "sections_json"),
            "host_inventory_entry", Set.of("agent_id", "generation", "entry_id", "revision", "kind", "name",
                    "name_key", "version_value", "detail", "created_origin", "updated_origin", "actor_id", "confirmed",
                    "deleted", "observation_source", "observation_task_id", "evidence_session_id", "evidence_task_id", "updated_at"),
            "host_inventory_entry_audit", Set.of("agent_id", "generation", "entry_id", "revision", "action",
                    "actor_id", "origin", "chat_approved", "changed_at", "before_json", "after_json"));
    private static final String CHAT_SHELL_INVOCATION = "ai_chat_shell_invocation";
    private static final String WORKFLOW_RUN_ADMISSION = "workflow_run_admission";

    private FinalSchemaContract() {}
    public static Set<String> tables() {
        try(var in=FinalSchemaContract.class.getResourceAsStream("/db/final-schema/tables.txt")) {
            if(in==null)throw new IOException("Missing final table manifest");
            return Collections.unmodifiableSet(new TreeSet<>(new String(in.readAllBytes(),StandardCharsets.UTF_8).lines().filter(s->!s.isBlank()).toList()));
        } catch(IOException failure){throw new IllegalStateException("Cannot read final table manifest",failure);}
    }
    public static List<String> verify(Connection c)throws SQLException {
        return verify(c, false);
    }
    public static List<String> verify(Connection c, boolean preview55)throws SQLException {
        return verify(c, preview55 ? Set.of("ai_extension_grant", "ai_knowledge_base_agent") : Set.of());
    }

    /** Runtime inventory; historical migration checks keep their original scope. */
    public static List<String> verifyCurrent(Connection c) throws SQLException {
        var tables = new HashSet<>(HOST_FACTS_TABLES);
        tables.addAll(RULE_TABLES);
        tables.addAll(TAG_SUGGESTION_TABLES);
        tables.addAll(Set.of("cluster_rule_template", "cluster_rule_shell_run"));
        tables.addAll(HOST_BATCH_COLUMNS.keySet());
        tables.addAll(HOST_INVENTORY_COLUMNS.keySet());
        tables.add(CHAT_SHELL_INVOCATION);
        tables.add(WORKFLOW_RUN_ADMISSION);
        tables.addAll(Set.of("monitor_probe_observation", "monitor_probe_trend", "monitor_retention_settings",
                "monitor_probe_dispatch",
                "ai_ops_plan", "ai_ops_network_probe", "ai_ops_rule", "ai_ops_rule_change", "ai_ops_rule_instance",
                "ai_ops_signal_state", "ai_ops_incident", "ai_ops_start", "ai_ops_repair_attempt",
                "ai_ops_repair_asset", "ai_ops_repair_authorization", "ai_ops_repair_experience",
                 "ai_ops_notice", "ai_ops_inquiry", "ai_ops_fault_group", "ai_ops_fault_signal",
                  "ai_ops_native_monitor", "ai_ops_native_monitor_change", "ai_ops_network_reuse",
                  "ai_ops_collector_consent"));
        var failures = new ArrayList<>(verify(c, tables));
        if (!failures.contains("MISSING_TABLE:" + WORKFLOW_RUN_ADMISSION)) {
            try (var statement = c.createStatement();
                 var rows = statement.executeQuery("SELECT id FROM workflow_run_admission")) {
                if (!rows.next() || rows.getInt(1) != 1 || rows.next()) {
                    failures.add("INVALID_SINGLETON:" + WORKFLOW_RUN_ADMISSION);
                }
            }
        }
        Map<String, List<String>> indexes = Map.ofEntries(
                Map.entry("cluster_agent", List.of("idx_cluster_agent_agent_cluster")),
                Map.entry("cluster_rule_current", List.of("idx_rule_current_due")),
                Map.entry("cluster_rule_batch", List.of("idx_rule_batch_cluster", "idx_rule_batch_work")),
                Map.entry("cluster_rule_batch_target", List.of("idx_rule_target_identity_run")),
                Map.entry("cluster_rule_preview", List.of("idx_rule_preview_expiry")),
                Map.entry("cluster_rule_preview_host", List.of("idx_rule_preview_impact")),
                Map.entry("host_tag_suggestion_proposal", List.of("idx_tag_suggestion_proposal_expiry")),
                Map.entry("host_tag_suggestion_application", List.of("idx_tag_suggestion_application_expiry")),
                Map.entry("cluster_rule_shell_run", List.of("idx_rule_shell_test")),
                Map.entry("host_batch_operation", List.of("idx_host_batch_actor")),
                Map.entry("host_batch_target", List.of("idx_host_batch_config_evidence")),
                 Map.entry("ai_session_summary", List.of("idx_session_summary_pin")),
                 Map.entry("ai_chat_continuation", List.of("uk_chat_continuation_successor")),
                  Map.entry(CHAT_SHELL_INVOCATION, List.of("idx_chat_shell_invocation_scope")),
                 Map.entry("ai_ops_notice", List.of("idx_ai_ops_notice_pending")),
                 Map.entry("ai_ops_inquiry", List.of("idx_ai_ops_inquiry_session")),
                 Map.entry("monitor_probe_run", List.of("idx_monitor_run_probe_finished")),
                 Map.entry("monitor_metric_point", List.of("idx_monitor_point_probe_recorded")),
                 Map.entry("monitor_probe_trend", List.of("idx_monitor_trend_probe_bucket")),
                  Map.entry("ai_ops_start", List.of("idx_ai_ops_start_status")),
                  Map.entry("ai_ops_rule", List.of("idx_ai_ops_rule_related")),
                   Map.entry("ai_ops_fault_signal", List.of("idx_ai_ops_fault_signal_probe")),
                  Map.entry("ai_ops_native_monitor", List.of("idx_ai_ops_native_monitor_plan")),
                 Map.entry("ai_ops_incident", List.of("idx_ai_ops_incident_plan", "idx_ai_ops_incident_host")),
                 Map.entry("ai_ops_repair_attempt", List.of("idx_ai_ops_repair_state")),
                Map.entry("host_inventory_entry", List.of("idx_inventory_entry_name")),
                Map.entry("host_inventory_run", List.of("idx_inventory_run_current", "idx_inventory_run_snapshot",
                        "idx_inventory_run_sweep")));
        for (var table : new TreeMap<>(indexes).entrySet()) {
            for (String index : table.getValue()) {
                if (!JdbcSchemaSupport.indexExists(c, table.getKey(), index)) {
                    failures.add("MISSING_INDEX:" + table.getKey() + "." + index);
                }
            }
        }
        for (String table : List.of("agent", "host_credential", "cluster")) {
            for (String column : List.of("appearance_icon", "appearance_color")) {
                if (!JdbcSchemaSupport.columnExists(c, table, column)) failures.add("MISSING_COLUMN:" + table + "." + column);
            }
        }
        for (String column : List.of("appearance_initialized", "runtime_generation")) {
            if (!JdbcSchemaSupport.columnExists(c, "agent", column)) failures.add("MISSING_COLUMN:agent." + column);
        }
        for (String column : List.of("pinned_at", "origin_session_id")) {
            if (!JdbcSchemaSupport.columnExists(c, "ai_session_summary", column)) {
                failures.add("MISSING_COLUMN:ai_session_summary." + column);
            }
        }
        if (!JdbcSchemaSupport.columnExists(c, "ai_iteration_message", "invocation_id")) {
            failures.add("MISSING_COLUMN:ai_iteration_message.invocation_id");
        }
        for (String column : List.of("approval_task_id", "dispatched_task_id")) {
            if (!hasUniqueIndex(c, CHAT_SHELL_INVOCATION, List.of(column))) {
                failures.add("MISSING_UNIQUE_SLOT:" + CHAT_SHELL_INVOCATION + "." + column);
            }
        }
        if (!hasUniqueIndex(c, "cluster_rule_batch", List.of("cluster_id", "scheduled_for"))) {
            failures.add("MISSING_UNIQUE_SLOT:cluster_rule_batch.cluster_id,scheduled_for");
        }
        return List.copyOf(failures);
    }

    static List<String> verifyHostFacts(Connection c) throws SQLException {
        return verify(c, HOST_FACTS_TABLES);
    }

    private static boolean hasUniqueIndex(Connection c, String tableName, List<String> expectedColumns)
            throws SQLException {
        var indexes = new HashMap<String, SortedMap<Short, String>>();
        var meta = c.getMetaData();
        for (String table : List.of(tableName, tableName.toUpperCase(Locale.ROOT))) {
            try (var rows = meta.getIndexInfo(c.getCatalog(), c.getSchema(), table, true, false)) {
                while (rows.next()) {
                    String index = rows.getString("INDEX_NAME");
                    String column = rows.getString("COLUMN_NAME");
                    if (index != null && column != null) {
                        indexes.computeIfAbsent(index, ignored -> new TreeMap<>())
                                .put(rows.getShort("ORDINAL_POSITION"), column.toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return indexes.values().stream().anyMatch(columns -> List.copyOf(columns.values()).equals(expectedColumns));
    }

    private static List<String> verify(Connection c, Set<String> extraTables)throws SQLException {
        List<String> failures=new ArrayList<>();
        Set<String> actual=new TreeSet<>();
        Map<String,Set<String>> columns=new HashMap<>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT table_name,column_name FROM information_schema.columns WHERE table_schema=SCHEMA()")) {
            while(r.next()) {
                String table=r.getString(1).toLowerCase(Locale.ROOT);
                if(table.equals("flyway_schema_history"))continue;
                actual.add(table);
                columns.computeIfAbsent(table,k->new HashSet<>()).add(r.getString(2).toLowerCase(Locale.ROOT));
            }
        }
        Set<String> expected = new TreeSet<>(tables());
        expected.addAll(extraTables);
        for(String table:expected)if(!actual.contains(table))failures.add("MISSING_TABLE:"+table);
        for(String table:actual)if(!expected.contains(table))failures.add("UNEXPECTED_TABLE:"+table);
        Map<String,Set<String>> exactColumns=Map.ofEntries(
                Map.entry("ai_chat_session",Set.of("id","user_id","title","provider","message_count","parent_session_id","agent_name","summary_generated","created_at","updated_at","workspace_cluster_id","resource_agent_id","archived_at")),
                Map.entry("ai_chat_message",Set.of("id","session_id","role","content","tool_call_id","tool_name","process_data","server_tool_results_json","server_target_refs_json","created_at","updated_at")),
                Map.entry("ai_chat_submission",Set.of("user_id","key_digest","request_digest","state","run_id","session_id","created_at")),
                Map.entry("ai_chat_context_state",Set.of("session_id","revision","restore_revision","branch_source_session_id","branch_from_message_id","branch_boundary")),
                Map.entry("ai_chat_context_revision",Set.of("session_id","revision","operation","created_by","created_at")),
                Map.entry("ai_chat_context_entry",Set.of("session_id","revision","ordinal","source_session_id","source_message_id")),
                Map.entry("ai_chat_context_fork_key",Set.of("actor_user_id","key_digest","request_digest","result_session_id")),
                Map.entry("ai_chat_compaction",Set.of("id","session_id","status","reason","summary","keep_from_message_id","covered_from_message_id","covered_to_message_id","provider","model","native_payload","tokens_before","tokens_after","error","version","created_at","updated_at")),
                Map.entry("ai_chat_turn",Set.of("id","session_id","user_id","status","active_run_id","approval_task_id","question_id","authorization_digest","runtime_digest","last_error","created_at","updated_at","finished_at","version")),
                Map.entry("ai_chat_run_attempt",Set.of("run_id","turn_id","session_id","attempt_no","status","assistant_message_id","last_error","started_at","finished_at")),
                Map.entry("cluster_custom_field",Set.of("id","cluster_id","label","field_type","options_json","required","sort_order","created_at")),
                Map.entry("cluster_agent_field",Set.of("cluster_id","agent_id","field_id","value_json","updated_at")),
                 Map.entry("agent_bootstrap_session",Set.of("id","token_hash","agent_id","mode","operation","from_mode","generation","server_url","hostname","status","initiated_by","secret_encrypted","expires_at","consumed_at","created_at","completed_at","error","reconnect_proof_sha256","installer_verified_at","reconnect_verified_at")),
                 Map.entry("agent_config_override",Set.of("agent_id","config_json","updated_by","updated_at")),
                 Map.entry("host_security_dispatch_evidence",Set.of("invocation_id","scan_id","run_id","session_id","actor_user_id","task_id","pending_confirmation")),
                 Map.entry("host_registration_post_process",Set.of("id","agent_id","installation_proof","state","attempts","last_error","created_at","updated_at")),
                Map.entry("host_action",Set.of("id","agent_id","generation","action","status","requested_by","reason","created_at","sent_at","completed_at","error")),
                 Map.entry("monitor_probe",Set.of("id","name","kind","enabled","target","config_json","interval_seconds","timeout_seconds","next_run_at","last_run_at","last_status","target_agent_id","target_generation","script_content","result_contract_json","alert_json","alert_state","created_by","created_at","updated_at","version")),
                 Map.entry("monitor_probe_run",Set.of("id","probe_id","status","started_at","finished_at","duration_ms","error_code","message","result_json","created_at")),
                 Map.entry("monitor_metric_point",Set.of("id","probe_id","run_id","metric_key","value_double","value_text","unit","recorded_at")),
                 Map.entry("host_facts_run", Set.of("id", "agent_id", "generation", "actor_id", "task_id", "job_id",
                         "probe_version", "status", "reason", "started_at", "deadline_at", "finished_at")),
                   Map.entry("host_facts_section", Set.of("agent_id", "generation", "section_code", "attempt_run_id",
                           "last_attempt_at", "state", "reason", "attempt_facts", "complete_run_id", "observed_at", "complete_facts")),
                   Map.entry("cluster_rule_current", Set.of("cluster_id", "rule_version", "executor_id", "status",
                          "reason", "pause_epoch", "next_refresh_at")),
                  Map.entry("cluster_rule_version", Set.of("cluster_id", "rule_version", "name", "description",
                          "rule_json", "schedule_json", "auto_add_field_values_json", "created_by", "created_at")),
                  Map.entry("cluster_rule_batch", Set.of("id", "cluster_id", "rule_version", "pause_epoch",
                          "executor_id", "trigger_type", "status", "reason", "queued_at", "scheduled_for",
                          "retry_of_batch_id", "requested_by", "lease_token", "lease_until", "deadline_at", "finished_at",
                          "membership_revision", "count_add", "count_remove", "count_retain", "count_unknown")),
                  Map.entry("cluster_rule_batch_target", Set.of("batch_id", "agent_id", "generation", "hostname",
                          "run_id", "deferred_at", "member_before", "pinned", "decision", "impact", "reason", "source", "observed_at",
                          "evidence_json")),
                  Map.entry("cluster_rule_pin", Set.of("cluster_id", "agent_id", "pinned_by", "pinned_at")),
                  Map.entry("cluster_rule_preview", Set.of("id", "cluster_id", "actor_id", "draft_json", "fingerprint",
                          "scope_fingerprint",
                          "membership_revision", "evaluated_at", "expires_at", "next_refresh_at", "references_json",
                          "count_add", "count_remove", "count_retain", "count_unknown", "result_cluster_id",
                          "result_rule_version", "result_batch_id")),
                   Map.entry("cluster_rule_preview_host", Set.of("preview_id", "agent_id", "generation", "hostname",
                           "member_before", "pinned", "decision", "impact", "reason", "source", "observed_at")),
                   Map.entry("host_tag_suggestion_proposal", Set.of("id", "actor_id", "expires_at", "proposal_json")),
                   Map.entry("host_tag_suggestion_application", Set.of("id", "proposal_id", "actor_id",
                           "selection_digest", "expires_at")),
                   Map.entry("host_tag_suggestion_application_item", Set.of("id", "application_id", "candidate_id",
                           "agent_id", "generation", "hostname", "tag_name", "tag_id", "status", "reason", "retryable", "attempts")),
                Map.entry("ai_extension",Set.of("id","kind","name","source_url","enabled","approval_mode","created_by","created_at","updated_at","revision")),
                Map.entry("ai_mcp_invocation",Set.of("id","extension_id","revision","tool_name","tool_digest","session_id","user_id","run_id","tool_call_id","arguments_json","arguments_digest","arguments_preview","state","approval_mode","resolved_by","result_summary","error_code","expires_at","created_at","resolved_at","endpoint")),
                Map.entry("ai_chat_question",Set.of("id","session_id","run_id","request_type","question_text","schema_json","state","request_version","created_at","expires_at","resolved_at","resolved_by","answer_json","requested_by")),
                Map.entry("ai_extension_revision",Set.of("id","extension_id","revision","version_label","content_digest","definition_json","created_by","created_at")),
                Map.entry("ai_mcp_tool_grant",Set.of("extension_id","tool_name","definition_digest","description","input_schema","enabled")),
                Map.entry("ai_extension_credential",Set.of("extension_id","user_id","ciphertext","updated_at")),
                Map.entry("ai_chat_continuation",Set.of("id","session_id","user_id","suspended_run_id","loop_kind","wait_kind","wait_ref","pending_tool_call_id","pending_tool_name","state","version","payload_version","payload_json","context_fingerprint","authorization_digest","runtime_digest","answer_json","parent_continuation_id","created_at","expires_at","resolved_at")));
         var checkedColumns = new TreeMap<>(exactColumns);
          HOST_BATCH_COLUMNS.forEach((table, names) -> {
              if (expected.contains(table)) checkedColumns.put(table, names);
          });
           HOST_INVENTORY_COLUMNS.forEach((table, names) -> {
               if (expected.contains(table)) checkedColumns.put(table, names);
           });
           if (expected.contains(CHAT_SHELL_INVOCATION)) {
               checkedColumns.put(CHAT_SHELL_INVOCATION, Set.of("invocation_id", "session_id", "actor_user_id",
                       "origin_run_id", "tool_name", "command_preview", "approval_task_id", "dispatched_task_id",
                       "assistant_message_id", "created_at"));
               var continuationColumns = new HashSet<>(checkedColumns.get("ai_chat_continuation"));
               continuationColumns.add("successor_run_id");
               continuationColumns.add("parent_link_required");
               checkedColumns.put("ai_chat_continuation", continuationColumns);
           }
            if (expected.contains("monitor_probe_observation")) {
                var probeColumns = new HashSet<>(checkedColumns.get("monitor_probe"));
                probeColumns.addAll(Set.of("managed", "retention_days", "retention_enabled", "retired_at"));
                checkedColumns.put("monitor_probe", probeColumns);
                var runColumns = new HashSet<>(checkedColumns.get("monitor_probe_run"));
                runColumns.addAll(Set.of("lease_until", "probe_version", "trusted"));
                checkedColumns.put("monitor_probe_run", runColumns);
            }
          checkedColumns.forEach((table,names)->{
              if ((HOST_FACTS_TABLES.contains(table) || RULE_TABLES.contains(table) || TAG_SUGGESTION_TABLES.contains(table))
                      && !expected.contains(table)) return;
            var found=columns.getOrDefault(table,Set.of());
            names.stream().sorted().filter(name->!found.contains(name)).forEach(name->failures.add("MISSING_COLUMN:"+table+"."+name));
            found.stream().sorted().filter(name->!names.contains(name)).forEach(name->failures.add("UNEXPECTED_COLUMN:"+table+"."+name));
        });
        for (String name : new String[]{"runtime_json", "runtime_updated_at"}) {
            if (!columns.getOrDefault("agent", Set.of()).contains(name)) failures.add("MISSING_COLUMN:agent." + name);
        }
        for (String column : new String[]{"bootstrap_session_id", "host_key_sha256", "lifecycle_session_id"}) {
            if (!columns.getOrDefault("host_credential", Set.of()).contains(column)) {
                failures.add("MISSING_COLUMN:host_credential." + column);
            }
        }
        for (String column : new String[]{"reconnect_proof_sha256", "reconnect_verified_at", "reconnect_generation"}) {
            if (!columns.getOrDefault("host_provision_attempt", Set.of()).contains(column)) {
                failures.add("MISSING_COLUMN:host_provision_attempt." + column);
            }
        }
        if (!columns.getOrDefault("host_managed_install", Set.of()).contains("registration_verified_at")) {
            failures.add("MISSING_COLUMN:host_managed_install.registration_verified_at");
        }
        for (String index : List.of("uk_host_registration_post_process", "idx_host_registration_post_process_state")) {
            if (actual.contains("host_registration_post_process")
                    && !JdbcSchemaSupport.indexExists(c, "host_registration_post_process", index)) {
                failures.add("MISSING_INDEX:host_registration_post_process." + index);
            }
        }
        Map<String,Set<String>> forbidden=Map.of(
                "agent_definitions",Set.of("max_iterations"),
                "ai_chat_session",Set.of("mode","runtime_mode","team_schema_version","team_enabled_at","coordinator_participant_id"),
                "ai_chat_message",Set.of("topic_id","sender_participant_id","consultation_call_id","work_item_id","call_id"));
        forbidden.forEach((table,names)->names.stream().sorted().filter(columns.getOrDefault(table,Set.of())::contains).forEach(name->failures.add("LEGACY_COLUMN:"+table+"."+name)));
        return List.copyOf(failures);
    }
}
