package db.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;

/** Candidate physical-schema boundary only. Does not claim JPA/consumer compatibility. */
public final class FinalSchemaContract {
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
        if (preview55) expected.addAll(Set.of("ai_extension_grant", "ai_knowledge_base_agent"));
        for(String table:expected)if(!actual.contains(table))failures.add("MISSING_TABLE:"+table);
        for(String table:actual)if(!expected.contains(table))failures.add("UNEXPECTED_TABLE:"+table);
        Map<String,Set<String>> chatColumns=Map.ofEntries(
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
                Map.entry("ai_extension",Set.of("id","kind","name","source_url","enabled","approval_mode","created_by","created_at","updated_at","revision")),
                Map.entry("ai_mcp_invocation",Set.of("id","extension_id","revision","tool_name","tool_digest","session_id","user_id","run_id","tool_call_id","arguments_json","arguments_digest","arguments_preview","state","approval_mode","resolved_by","result_summary","error_code","expires_at","created_at","resolved_at","endpoint")),
                Map.entry("ai_chat_question",Set.of("id","session_id","run_id","request_type","question_text","schema_json","state","request_version","created_at","expires_at","resolved_at","resolved_by","answer_json","requested_by")),
                Map.entry("ai_extension_revision",Set.of("id","extension_id","revision","version_label","content_digest","definition_json","created_by","created_at")),
                Map.entry("ai_mcp_tool_grant",Set.of("extension_id","tool_name","definition_digest","description","input_schema","enabled")),
                Map.entry("ai_extension_credential",Set.of("extension_id","user_id","ciphertext","updated_at")),
                Map.entry("ai_chat_continuation",Set.of("id","session_id","user_id","suspended_run_id","loop_kind","wait_kind","wait_ref","pending_tool_call_id","pending_tool_name","state","version","payload_version","payload_json","context_fingerprint","authorization_digest","runtime_digest","answer_json","parent_continuation_id","created_at","expires_at","resolved_at")));
        chatColumns.forEach((table,names)->{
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
