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
    private static final Map<String, Set<String>> MONITOR_TRIGGER_COLUMNS = Map.of(
            "monitor_trigger", Set.of("id", "probe_id", "probe_version", "collection_revision", "owner_id",
                    "version", "name", "metric", "unit", "comparator", "threshold", "consecutive",
                    "recovery_threshold", "recovery_consecutive", "enabled", "retired", "after_run_id",
                    "last_run_id", "hit_count", "clear_count", "firing", "episode", "last_fired_at",
                    "last_recovered_at", "created_at", "updated_at", "member_state_json", "measure_after",
                    "window_seconds", "window_state_json", "window_run_id"),
            "monitor_subscription", Set.of("id", "trigger_id", "version", "destination", "scope_key",
                    "authorized_metric", "binding_revision", "plan_id", "agent_id", "generation", "enabled",
                    "retired", "after_run_id", "measure_after", "last_episode", "incident_id", "created_at", "updated_at"),
            "monitor_trigger_change", Set.of("id", "trigger_id", "version", "actor_id", "action",
                    "snapshot_json", "created_at"),
            "monitor_subscription_change", Set.of("id", "subscription_id", "version", "actor_id", "action",
                    "snapshot_json", "created_at"),
            "monitor_trigger_request", Set.of("actor_id", "request_key", "fingerprint", "trigger_id"),
            "monitor_delivery", Set.of("id", "subscription_id", "subscription_version", "binding_revision",
                    "trigger_version", "episode", "run_id", "edge", "payload_json", "status", "available_at",
                    "created_at", "attempts", "error"),
            "ai_ops_signal_state", Set.of("plan_id", "probe_id", "plan_version", "binding_version", "probe_version",
                    "last_run_id", "last_observed_at", "latest_json", "incident_id", "after_run_id"),
            "ai_ops_incident", Set.of("id", "plan_id", "rule_id", "probe_id", "probe_version", "binding_version",
                    "actor_id", "target", "agent_id", "generation", "observation_agent_id", "observation_generation",
                    "status", "session_id", "previous_session_id", "trigger_json", "latest_json", "recovery_json",
                    "trend_json", "started_at", "updated_at", "recovered_at", "subscription_id", "subscription_version",
                    "binding_revision", "trigger_id", "trigger_version", "trigger_episode", "wake_version"));
    private static final Set<String> GENERATION_COLUMNS = Set.of("session_id", "actor_id", "finding_id", "agent_id",
            "generation", "kind", "first_run_id", "saved_run_id", "invocation_id", "version_id", "version_number", "sha256");
    private static final Set<String> INITIAL_CHAT_INPUT_COLUMNS = Set.of("id", "session_id", "run_id", "execution_user_id",
            "requested_by", "input_kind", "delivery", "source_ref", "message_id", "queue_item_id", "continuation_id",
            "offered_as", "send_now", "decision", "created_at");
    private static final Set<String> CHAT_INPUT_COLUMNS;
    static {
        var columns = new HashSet<>(INITIAL_CHAT_INPUT_COLUMNS);
        columns.add("delivered_digest");
        CHAT_INPUT_COLUMNS = Set.copyOf(columns);
    }
    private static final String DRAFT_RECEIPT = "ai_chat_draft_receipt";
    private static final String DRAFT_EVENT = "ai_chat_draft_event";
    private static final String NOTIFICATION_DELIVERY = "ai_notification_delivery";
    private static final String NOTIFICATION_CHANNEL = "ai_notification_channel";
    private static final String INQUIRY_REQUEST = "ai_ops_inquiry_request";
    private static final String REQUEST_EVIDENCE = "ai_chat_request_evidence";
    private static final Map<String, Set<String>> BUSINESS_ACTION_COLUMNS = Map.ofEntries(
            Map.entry(REQUEST_EVIDENCE, Set.of("invocation_id", "session_id", "actor_id", "run_id", "turn_id",
                    "attempt_no", "iteration_no", "retry_no", "snapshot_json", "snapshot_sha256", "response_received")),
            Map.entry("job_send_attempt", Set.of("job_id", "attempt_id", "task_id", "agent_id", "generation",
                    "connection_id", "auth_kind", "state", "started_at", "lease_until", "finished_at", "result_status",
                    "result_exit_code", "result_output", "result_payload", "result_coverage")),
            Map.entry("ai_inspect_report", Set.of("id", "created_at", "created_by", "scheduled_task_id", "updated_at",
                    "status", "task_type", "task_name", "target_summary", "ai_analysis", "script_output", "pending_task_id",
                    "execution_task_id", "postprocess_state", "postprocess_config_json", "inspection_verdict",
                    "notification_receipts", "analysis_deadline", "output_coverage")),
            Map.entry(NOTIFICATION_DELIVERY, Set.of("actor_id", "key_digest", "request_digest", "channels", "created_at")),
            Map.entry(NOTIFICATION_CHANNEL, Set.of("actor_id", "key_digest", "channel_key", "state", "receipt_json")),
            Map.entry(INQUIRY_REQUEST, Set.of("actor_id", "key_digest", "binding_digest", "request_digest",
                    "run_id", "active_binding", "state", "deadline", "reply_id")),
            Map.entry("ai_ops_plan", Set.of("id", "actor_id", "version", "name", "definition_json", "enabled", "deleted",
                    "reconciliation_error", "reconciled_at", "created_at", "updated_at", "wake_enabled", "wake_version",
                    "approval_revision")),
            Map.entry("ai_chat_business_draft", Set.of("id", "draft_id", "actor_id", "submission_digest", "step_key",
                    "session_id", "turn_id", "run_id", "user_message_id", "assistant_message_id", "version",
                    "fields_json", "targets_json", "stale_targets", "business_id", "business_digest", "chat_provider",
                    "chat_model", "cancelled_at", "step_ordinal")),
            Map.entry(DRAFT_RECEIPT, Set.of("draft_id", "actor_id", "session_id", "turn_id", "producer_run_id",
                    "assistant_message_id", "step_key", "draft_version", "business_id", "business_digest", "receipt_json",
                    "state", "created_at", "next_attempt_at", "watch_at", "run_id")),
            Map.entry(DRAFT_EVENT, Set.of("id", "draft_id", "event_key", "kind", "state", "created_at", "next_attempt_at", "run_id")),
            Map.entry("ai_ops_plan_submission", Set.of("actor_id", "key_digest", "request_digest", "plan_id", "created_at",
                    "submitted_version", "configuration_session_id", "receipt_digest")),
            Map.entry("ai_ops_follow_up", Set.of("incident_id", "attempt_id", "sample_run_id", "sample_json", "session_id", "run_id", "state", "due_at")),
            Map.entry("ai_ops_start", Set.of("session_id", "start_order", "plan_id", "plan_version", "incident_id", "actor_id",
                    "run_id", "status", "error", "claim_token", "lease_until", "created_at",
                    "trigger_kind", "requested_by", "wake_version")),
            Map.entry("ai_chat_delivery_receipt", Set.of("key_digest", "actor_id", "session_generation", "session_id",
                    "request_digest", "queue_item_id", "delivery", "created_epoch_us")),
            Map.entry("ai_chat_queued_message", Set.of("id", "session_id", "user_id", "source_ip", "request_json", "state",
                    "attempts", "next_attempt_at", "last_error", "created_at", "updated_at", "delivery", "claim_token",
                    "offered_as", "send_now")),
            Map.entry("ai_chat_submission", Set.of("user_id", "key_digest", "request_digest", "state", "run_id",
                    "session_id", "created_at", "queue_binding", "review_from_session_id", "review_incident_ref")),
            Map.entry("ai_session_approval", Set.of("session_id", "actor_id", "scan_id", "approval_mode", "allow_low",
                    "allow_medium", "allow_high", "version", "updated_at")),
            Map.entry("ai_mcp_session_consent", Set.of("session_id", "actor_id", "version", "consent_id", "updated_at")),
            Map.entry("ai_ops_repair_consent_cutover", Set.of("id", "last_legacy_id")));
    private static final Map<String, Set<String>> SCHEDULED_SCRIPT_COLUMNS = Map.of(
            "tag", Set.of("id", "name", "color", "created_at", "updated_at", "membership_revision"),
            "ai_scheduled_task", Set.of("id", "name", "description", "task_type", "cron_expression", "time_zone",
                    "target_type", "target_ids", "script_template", "ai_prompt", "enabled", "last_run_at",
                    "next_run_at", "created_by", "execution_user_id", "notify_strategy", "notify_ai_prompt",
                    "notify_channels", "created_at", "updated_at", "security_policy_json", "definition_version",
                    "script_due_epoch", "overlap_policy", "ai_provider", "ai_model", "reasoning_effort"),
            "ai_schedule_occurrence", Set.of("id", "scheduled_task_id", "slot_key", "state", "report_id",
                    "task_id", "error", "created_at", "updated_at", "scheduled_for", "definition_version",
                    "definition_snapshot_json", "target_snapshot_json", "scan_id", "run_id", "skip_reason",
                    "planned_epoch", "active_schedule_id", "next_check_at", "pending_task_id", "current_wave", "halted",
                    "trigger_kind", "requested_by"),
            "host_security_scan", Set.of("id", "actor_user_id", "scan_type", "ai_session_id", "active_session_id",
                    "first_ai_run_id", "first_ai_turn_id", "ai_run_id", "ai_turn_id", "scheduled_task_id", "occurrence_id",
                    "submission_key_digest", "request_digest", "status", "coverage", "request_snapshot_json",
                    "definition_snapshot_json", "report_state", "notification_state", "created_at", "updated_at",
                    "started_at", "finished_at", "version", "active_schedule_key", "ai_summary"),
            "ai_schedule_reservation", Set.of("resource_key", "occurrence_id"),
            "ai_schedule_wave", Set.of("job_id", "occurrence_id", "task_id", "wave_no", "released", "deadline"),
            "task", Set.of("id", "name", "script_id", "script_content", "script_type", "timeout_seconds",
                    "status", "total_count", "success_count", "failed_count", "created_by", "source",
                    "provenance_json", "risk_level", "approval_status", "target_agent_ids", "started_at",
                    "finished_at", "created_at", "updated_at"));
    private static final String CHAT_SHELL_INVOCATION = "ai_chat_shell_invocation";
    private static final String WORKFLOW_RUN_ADMISSION = "workflow_run_admission";
    private static final Map<String, Set<String>> ASSISTANT_COLUMNS = Map.of(
            "ai_chat_evidence_ref", Set.of("id", "session_id", "run_id", "turn_id", "user_id", "message_id",
                    "kind", "card_json", "answer_final", "created_at"),
            "ai_chat_human_turn", Set.of("run_id", "run_order", "turn_id", "session_id", "actor_id",
                    "submission_digest", "request_digest", "message_id", "message_digest", "context_revision", "ops_plan_id",
                    "resource_agent_id", "workspace_cluster_id"),
            "ai_chat_attachment", Set.of("id", "source_id", "original_name", "media_type", "size_bytes",
                    "uploader_user_id", "session_id", "message_id", "extracted_text", "created_at",
                    "parse_status", "text_pages", "total_pages"),
            "ai_chat_scan_action", Set.of("action_id", "actor_id", "submission_digest", "step_key",
                    "session_id", "turn_id", "message_id", "input_digest", "targets_json", "investigation_session_id",
                    "scan_id", "start_claimed", "created_at"),
            "ai_knowledge_document", Set.of("entry_id", "entry_version", "split_mode", "heading_level",
                    "split_delimiter", "parser_version", "rule_hash", "block_count", "operated_by", "index_error",
                    "retry_after_ms"),
            "ai_knowledge_block", Set.of("entry_id", "entry_version", "rule_hash", "block_no", "heading",
                    "document_heading", "first_line", "last_line", "block_hash", "search_body"),
            "ai_experience_source", Set.of("session_id", "requested_digest", "state", "claim_id", "claimed_at",
                    "source_digest", "summary_id", "summary_digest", "context_revision", "compaction_id",
                    "last_message_id", "generated_at"),
            "ai_experience_lesson", Set.of("summary_id", "source_digest", "ordinal", "fields_json"),
            "ai_knowledge_connector", Set.of("id", "owner_user_id", "version", "name", "description",
                    "connector_type", "endpoint", "dataset_id", "auth_mode", "sealed_secret", "mapping_json",
                    "shared_dataset", "model_use", "enabled", "automatic", "allowed_terms", "probe_sequence",
                    "trial_passed", "last_trial_at", "latency_ms", "failure", "consecutive_failures", "retry_after_ms",
                    "created_at", "updated_at"));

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
        tables.addAll(MONITOR_TRIGGER_COLUMNS.keySet());
        tables.addAll(BUSINESS_ACTION_COLUMNS.keySet());
        tables.add("ai_chat_input");
        tables.add("ai_chat_session_tool_binding");
        tables.add("host_security_script_generation");
        tables.addAll(SCHEDULED_SCRIPT_COLUMNS.keySet());
        tables.addAll(ASSISTANT_COLUMNS.keySet());
        tables.add("storage_clock");
        tables.add(CHAT_SHELL_INVOCATION);
        tables.add(WORKFLOW_RUN_ADMISSION);
        tables.addAll(Set.of("monitor_probe_observation", "monitor_probe_trend", "monitor_retention_settings",
                "monitor_probe_dispatch", "monitor_shell_window", "monitor_passive_slot",
                "ai_ops_network_probe", "ai_ops_rule", "ai_ops_rule_change", "ai_ops_rule_instance",
                "ai_ops_start", "ai_ops_repair_attempt",
                "ai_ops_repair_asset", "ai_ops_repair_authorization", "ai_ops_repair_experience",
                 "ai_ops_notice", "ai_ops_inquiry", "ai_ops_fault_group", "ai_ops_fault_signal",
                  "ai_ops_native_monitor", "ai_ops_native_monitor_change", "ai_ops_network_reuse",
                  "ai_ops_collector_consent"));
        var failures = new ArrayList<>(verify(c, tables));
        checkAssistantIndexes(c, failures);
        checkBusinessActions(c, failures);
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
        for (String column : List.of("appearance_initialized", "runtime_generation", "metric_generation",
                "metric_sample_id", "metric_sampled_at", "metric_received_at")) {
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
        failures.addAll(verifyScheduledScripts(c));
        checkIndex(c, failures, "monitor_probe_run", "idx_monitor_run_probe_id", "probe_id", "id");
        checkIndex(c, failures, "monitor_probe_run", "idx_monitor_run_evaluation_due",
                "evaluation_state", "evaluate_after", "id");
        checkIndex(c, failures, "monitor_probe_run", "idx_monitor_run_evaluation_order",
                "probe_id", "evaluation_state", "id");
        checkIndex(c, failures, "monitor_probe_run", "idx_monitor_run_dispatch_due",
                "dispatch_state", "next_check_at", "id");
        checkIndex(c, failures, "monitor_probe_run", "idx_monitor_run_dispatch_target",
                "dispatch_agent_id", "dispatch_state");
        checkIndex(c, failures, "monitor_probe_run", "idx_monitor_run_dispatch_probe", "probe_id", "dispatch_state");
        checkIndex(c, failures, "monitor_probe", "idx_monitor_passive_due",
                "kind", "enabled", "retired_at", "next_run_at", "id");
        if (!hasUniqueIndex(c, "monitor_passive_slot", List.of("probe_id"))) {
            failures.add("MISSING_UNIQUE_SLOT:monitor_passive_slot.probe_id");
        }
        for (var slot : List.of(List.of("probe_id", "scheduled_for"), List.of("probe_id", "intent_key"),
                List.of("run_id"), List.of("job_id"))) {
            String table = slot.size() == 1 ? "monitor_probe_dispatch" : "monitor_probe_run";
            if (!hasUniqueIndex(c, table, slot)) {
                failures.add("MISSING_UNIQUE_SLOT:" + table + "." + String.join(",", slot));
            }
        }
        checkIndex(c, failures, "monitor_trigger", "idx_monitor_trigger_probe", "probe_id", "retired", "id");
        checkIndex(c, failures, "monitor_subscription", "idx_monitor_subscription_plan", "plan_id", "retired", "trigger_id");
        checkIndex(c, failures, "monitor_trigger_change", "idx_monitor_trigger_change", "trigger_id", "version");
        checkIndex(c, failures, "monitor_subscription_change", "idx_monitor_subscription_change", "subscription_id", "version");
        checkIndex(c, failures, "monitor_delivery", "idx_monitor_delivery_due", "status", "available_at", "id");
        var monitorSlots = Map.of(
                "monitor_passive_slot", List.of("owner_id", "fingerprint"),
                "monitor_trigger_request", List.of("actor_id", "request_key"),
                "monitor_subscription", List.of("trigger_id", "destination", "scope_key"),
                "monitor_delivery", List.of("subscription_id", "binding_revision", "episode", "edge"),
                "ai_ops_incident", List.of("subscription_id", "binding_revision", "trigger_episode"),
                "ai_ops_signal_state", List.of("plan_id", "probe_id"),
                "ai_ops_rule_instance", List.of("probe_id"),
                "ai_ops_start", List.of("incident_id"));
        for (var slot : new TreeMap<>(monitorSlots).entrySet()) {
            if (!hasUniqueIndex(c, slot.getKey(), slot.getValue())) {
                failures.add("MISSING_UNIQUE_SLOT:" + slot.getKey() + "." + String.join(",", slot.getValue()));
            }
        }
        return List.copyOf(failures);
    }

    /** The legacy profile shares these JDBC tables but has a different overall inventory. */
    public static List<String> verifyBusinessActions(Connection c) throws SQLException {
        var failures = new ArrayList<String>();
        var columns = readColumns(c);
        for (var entry : new TreeMap<>(BUSINESS_ACTION_COLUMNS).entrySet()) {
            String table = entry.getKey();
            if (!columns.containsKey(table)) failures.add("MISSING_TABLE:" + table);
            checkColumns(table, entry.getValue(), columns.getOrDefault(table, Set.of()), failures);
        }
        checkColumns("ai_chat_input", CHAT_INPUT_COLUMNS, columns.getOrDefault("ai_chat_input", Set.of()), failures);
        if (!columns.getOrDefault("ai_chat_session", Set.of()).contains("title_pending")) {
            failures.add("MISSING_COLUMN:ai_chat_session.title_pending");
        }
        checkColumns("ai_chat_human_turn", ASSISTANT_COLUMNS.get("ai_chat_human_turn"),
                columns.getOrDefault("ai_chat_human_turn", Set.of()), failures);
        checkColumns("host_security_script_generation", GENERATION_COLUMNS,
                columns.getOrDefault("host_security_script_generation", Set.of()), failures);
        checkBusinessActions(c, failures);
        return List.copyOf(failures);
    }

    /** Called by the original input migration, before Phase B acknowledgements exist. */
    static List<String> verifyChatInputs(Connection c) throws SQLException {
        var failures = new ArrayList<String>();
        checkColumns("ai_chat_input", INITIAL_CHAT_INPUT_COLUMNS, readColumns(c).getOrDefault("ai_chat_input", Set.of()), failures);
        checkInputIndexes(c, failures);
        return failures;
    }

    private static void checkInputIndexes(Connection c, List<String> failures) throws SQLException {
        checkIndex(c, failures, "ai_chat_input", "idx_chat_input_session", "session_id", "id");
        checkIndex(c, failures, "ai_chat_input", "idx_chat_input_run", "run_id", "id");
        for (String key : List.of("id", "message_id", "queue_item_id", "continuation_id")) {
            if (!hasUniqueIndex(c, "ai_chat_input", List.of(key))) failures.add("MISSING_UNIQUE_SLOT:ai_chat_input." + key);
        }
    }

    static boolean hasCollectorReceipt(Connection c) throws SQLException {
        try (var statement = c.createStatement(); var rows = statement.executeQuery("""
                SELECT data_type, is_nullable, column_default FROM information_schema.columns
                WHERE table_schema=SCHEMA() AND LOWER(table_name)='dispatch_confirmation'
                    AND LOWER(column_name)='approved_collector_rule_id'
                """)) {
            return rows.next() && "BIGINT".equalsIgnoreCase(rows.getString(1))
                    && "YES".equals(rows.getString(2)) && rows.getString(3) == null;
        }
    }

    private static void checkPrimaryKey(Connection c, List<String> failures, String name, String... columns)
            throws SQLException {
        var meta = c.getMetaData();
        String table = meta.storesUpperCaseIdentifiers() ? name.toUpperCase(Locale.ROOT) : name;
        var key = new TreeMap<Short, String>();
        try (var rows = meta.getPrimaryKeys(c.getCatalog(), c.getSchema(), table)) {
            while (rows.next()) {
                key.put(rows.getShort("KEY_SEQ"), rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
        }
        if (!List.copyOf(key.values()).equals(List.of(columns))) {
            failures.add("MISSING_PRIMARY_KEY:" + name + "." + String.join(",", columns));
        }
    }

    private static void checkForeignKey(Connection c, List<String> failures, String child, String parent,
                                        boolean cascade, String... columns) throws SQLException {
        var meta = c.getMetaData();
        String table = meta.storesUpperCaseIdentifiers() ? child.toUpperCase(Locale.ROOT) : child;
        String failure = "INVALID_FOREIGN_KEY:" + child + "." + String.join(",", columns);
        try (var rows = meta.getImportedKeys(c.getCatalog(), c.getSchema(), table)) {
            for (int i = 0; i < columns.length; i++) {
                if (!rows.next()) {
                    failures.add(failure);
                    return;
                }
                int rule = rows.getShort("DELETE_RULE");
                boolean validDelete = cascade ? rule == DatabaseMetaData.importedKeyCascade
                        : rule == DatabaseMetaData.importedKeyRestrict || rule == DatabaseMetaData.importedKeyNoAction;
                if (rows.getShort("KEY_SEQ") != i + 1 || !validDelete
                        || !parent.equalsIgnoreCase(rows.getString("PKTABLE_NAME"))
                        || !columns[i].equalsIgnoreCase(rows.getString("FKCOLUMN_NAME"))
                        || !columns[i].equalsIgnoreCase(rows.getString("PKCOLUMN_NAME"))) {
                    failures.add(failure);
                    return;
                }
            }
            if (rows.next()) failures.add(failure);
        }
    }

    private static void checkDraftReceipt(Connection c, List<String> failures) throws SQLException {
        checkPrimaryKey(c, failures, DRAFT_RECEIPT, "draft_id");
        checkPrimaryKey(c, failures, DRAFT_EVENT, "id");
        checkForeignKey(c, failures, DRAFT_RECEIPT, "ai_chat_business_draft", true, "draft_id");
        checkForeignKey(c, failures, DRAFT_EVENT, DRAFT_RECEIPT, true, "draft_id");
        checkIndex(c, failures, DRAFT_RECEIPT, "idx_draft_receipt_due", "state", "next_attempt_at", "draft_id");
        checkIndex(c, failures, DRAFT_RECEIPT, "idx_draft_receipt_session", "session_id", "state", "created_at", "draft_id");
        checkIndex(c, failures, DRAFT_RECEIPT, "idx_draft_receipt_watch", "watch_at", "draft_id");
        checkIndex(c, failures, DRAFT_EVENT, "idx_draft_event_draft", "draft_id", "id");
        checkIndex(c, failures, DRAFT_EVENT, "idx_draft_event_due", "state", "next_attempt_at", "id");
        var meta = c.getMetaData();
        boolean upper = meta.storesUpperCaseIdentifiers();
        try (var rows = meta.getColumns(c.getCatalog(), c.getSchema(),
                upper ? DRAFT_EVENT.toUpperCase(Locale.ROOT) : DRAFT_EVENT, upper ? "ID" : "id")) {
            if (rows.next() && !"YES".equals(rows.getString("IS_AUTOINCREMENT"))) {
                failures.add("INVALID_COLUMN:" + DRAFT_EVENT + ".id");
            }
        }
    }

    private static void checkRequestEvidence(Connection c, List<String> failures) throws SQLException {
        if (failures.contains("MISSING_TABLE:" + REQUEST_EVIDENCE)) return;
        checkPrimaryKey(c, failures, REQUEST_EVIDENCE, "invocation_id");
        checkIndex(c, failures, REQUEST_EVIDENCE, "idx_chat_request_turn",
                "session_id", "turn_id", "attempt_no", "iteration_no", "retry_no");
        var meta = c.getMetaData();
        String table = meta.storesUpperCaseIdentifiers() ? REQUEST_EVIDENCE.toUpperCase(Locale.ROOT) : REQUEST_EVIDENCE;
        var missing = new TreeSet<>(List.of("invocation_id", "session_id"));
        try (var rows = meta.getImportedKeys(c.getCatalog(), c.getSchema(), table)) {
            while (rows.next()) {
                String column = rows.getString("FKCOLUMN_NAME").toLowerCase(Locale.ROOT);
                String parent = rows.getString("PKTABLE_NAME");
                String key = rows.getString("PKCOLUMN_NAME");
                int rule = rows.getShort("DELETE_RULE");
                boolean valid = switch (column) {
                    case "invocation_id" -> "ai_chat_actual_usage".equalsIgnoreCase(parent)
                            && "invocation_id".equalsIgnoreCase(key) && (rule == DatabaseMetaData.importedKeyRestrict
                            || rule == DatabaseMetaData.importedKeyNoAction);
                    case "session_id" -> "ai_chat_session".equalsIgnoreCase(parent) && "id".equalsIgnoreCase(key)
                            && rule == DatabaseMetaData.importedKeyCascade;
                    default -> false;
                };
                if (!missing.remove(column) || !valid || rows.getShort("KEY_SEQ") != 1) {
                    failures.add("INVALID_FOREIGN_KEY:" + REQUEST_EVIDENCE + "." + column);
                }
            }
        }
        for (String column : missing) failures.add("INVALID_FOREIGN_KEY:" + REQUEST_EVIDENCE + "." + column);
        ChatRequestEvidenceMigration.verify(c, failures);
    }

    private static void checkBusinessColumns(Connection c, List<String> failures) throws SQLException {
        try (var statement = c.createStatement(); var rows = statement.executeQuery("""
                SELECT LOWER(table_name), LOWER(column_name), is_nullable, column_default, LOWER(data_type),
                       character_maximum_length, datetime_precision
                FROM information_schema.columns WHERE table_schema=SCHEMA() AND (
                    LOWER(table_name) IN ('ai_chat_draft_receipt','ai_chat_draft_event','ai_notification_delivery',
                        'ai_notification_channel','ai_ops_inquiry_request','ai_chat_request_evidence','ai_ops_follow_up')
                    OR (LOWER(table_name)='job_send_attempt' AND LOWER(column_name)='result_coverage')
                    OR (LOWER(table_name)='ai_inspect_report'
                        AND LOWER(column_name) IN ('inspection_verdict','notification_receipts','analysis_deadline','output_coverage'))
                    OR (LOWER(table_name)='ai_chat_session' AND LOWER(column_name)='title_pending')
                    OR (LOWER(table_name)='ai_chat_submission' AND LOWER(column_name)='review_incident_ref')
                    OR (LOWER(table_name)='ai_ops_plan' AND LOWER(column_name)='approval_revision')
                    OR (LOWER(table_name)='ai_chat_business_draft'
                        AND LOWER(column_name) IN ('chat_provider','chat_model','cancelled_at'))
                    OR (LOWER(table_name)='ai_ops_plan_submission' AND LOWER(column_name)='receipt_digest'))
                """)) {
            while (rows.next()) {
                String name = rows.getString(2);
                String value = rows.getString(4);
                String type = rows.getString(5);
                long size = rows.getLong(6);
                boolean varchar = "varchar".equals(type) || "character varying".equals(type);
                boolean inquiry = INQUIRY_REQUEST.equals(rows.getString(1));
                boolean followUp = "ai_ops_follow_up".equals(rows.getString(1));
                boolean nullable = switch (name) {
                    case "session_id" -> followUp;
                    case "receipt_json" -> NOTIFICATION_CHANNEL.equals(rows.getString(1));
                    case "run_id" -> !inquiry && !REQUEST_EVIDENCE.equals(rows.getString(1));
                    case "active_binding", "reply_id", "review_incident_ref" -> true;
                    case "inspection_verdict", "notification_receipts", "analysis_deadline", "output_coverage", "result_coverage" -> true;
                    case "watch_at", "chat_provider", "chat_model", "receipt_digest", "cancelled_at", "business_id" -> true;
                    default -> false;
                };
                boolean valid = switch (name) {
                    case "title_pending", "response_received" -> ("boolean".equals(type) && "FALSE".equalsIgnoreCase(value))
                            || ("tinyint".equals(type) && "0".equals(value));
                    case "attempt_no", "iteration_no", "retry_no" -> ("int".equals(type) || "integer".equals(type)) && value == null;
                    case "approval_revision" -> "bigint".equals(type) && "0".equals(value);
                    case "chat_provider", "channels", "invocation_id" -> varchar && size == 128 && value == null;
                    case "chat_model" -> varchar && size == 256 && value == null;
                    case "draft_id" -> varchar && size == 36 && value == null;
                    case "session_id", "turn_id", "producer_run_id", "run_id" -> varchar && size == 64 && value == null;
                    case "step_key", "channel_key" -> varchar && size == 24 && value == null;
                    case "kind", "review_incident_ref" -> varchar && size == 32 && value == null;
                    case "business_digest", "event_key", "receipt_digest", "key_digest", "request_digest",
                            "binding_digest", "active_binding", "snapshot_sha256" ->
                            ("char".equals(type) || "character".equals(type)) && size == 64 && value == null;
                    case "output_coverage", "result_coverage" -> varchar && size == 16 && value == null;
                    case "inspection_verdict", "sample_json" -> ("text".equals(type) || varchar && size >= 65_535) && value == null;
                    case "receipt_json", "notification_receipts", "snapshot_json" ->
                            ("mediumtext".equals(type) || varchar && size >= 16_777_215) && value == null;
                    case "id", "actor_id", "assistant_message_id", "draft_version", "business_id", "reply_id",
                         "incident_id", "attempt_id", "sample_run_id" ->
                            "bigint".equals(type) && value == null;
                    case "state" -> varchar && size == 16
                            && (inquiry || followUp ? value == null : "PENDING".equals(value) || "'PENDING'".equals(value));
                    case "created_at", "next_attempt_at", "watch_at", "cancelled_at", "analysis_deadline", "deadline", "due_at" ->
                            ("datetime".equals(type) || "timestamp".equals(type)) && rows.getInt(7) == 6
                                    && (nullable || inquiry ? value == null : "CURRENT_TIMESTAMP(6)".equalsIgnoreCase(value));
                    default -> false;
                };
                if (!valid || nullable != "YES".equals(rows.getString(3))) {
                    failures.add("INVALID_COLUMN:" + rows.getString(1) + "." + name);
                }
            }
        }
    }

    private static void checkSendGuards(Connection c, List<String> failures) throws SQLException {
        var installed = new HashSet<String>();
        try (var statement = c.createStatement(); var rows = statement.executeQuery("""
                SELECT LOWER(trigger_name), LOWER(event_manipulation) FROM information_schema.triggers
                WHERE trigger_schema=SCHEMA() AND LOWER(event_object_table)='job_send_attempt'
                    AND action_timing='BEFORE' AND action_orientation='ROW'
                """)) {
            while (rows.next()) installed.add(rows.getString(1) + ":" + rows.getString(2));
        }
        boolean h2 = "H2".equals(c.getMetaData().getDatabaseProductName());
        for (String event : List.of("insert", "update", "delete")) {
            String suffix = (h2 ? "" : "_" + event) + ":" + event;
            if (!installed.contains("trg_send_job_send_attempt" + suffix)) {
                failures.add("MISSING_TRIGGER:job_send_attempt.trg_send_job_send_attempt" + suffix);
            }
            if (!event.equals("delete") && !installed.contains("trg_send_evidence" + suffix)) {
                failures.add("MISSING_TRIGGER:job_send_attempt.trg_send_evidence" + suffix);
            }
        }
    }

    private static void checkBusinessActions(Connection c, List<String> failures) throws SQLException {
        for (var key : List.of("session_id", "first_run_id", "version_id")) {
            if (!hasUniqueIndex(c, "host_security_script_generation", List.of(key))) {
                failures.add("MISSING_UNIQUE_SLOT:host_security_script_generation." + key);
            }
        }
        if (!hasCollectorReceipt(c)) failures.add("INVALID_COLUMN:dispatch_confirmation.approved_collector_rule_id");
        checkInputIndexes(c, failures);
        checkPrimaryKey(c, failures, NOTIFICATION_DELIVERY, "actor_id", "key_digest");
        checkPrimaryKey(c, failures, NOTIFICATION_CHANNEL, "actor_id", "key_digest", "channel_key");
        checkForeignKey(c, failures, NOTIFICATION_CHANNEL, NOTIFICATION_DELIVERY, false, "actor_id", "key_digest");
        checkPrimaryKey(c, failures, INQUIRY_REQUEST, "actor_id", "key_digest");
        try (var statement = c.createStatement(); var rows = statement.executeQuery("""
                SELECT 1 FROM information_schema.table_constraints
                WHERE table_schema=SCHEMA() AND LOWER(table_name)='ai_ops_inquiry_request'
                    AND LOWER(constraint_name)='ck_ops_inquiry_request_state' AND constraint_type='CHECK' AND enforced='YES'
                """)) {
            if (!rows.next()) failures.add("MISSING_CHECK:" + INQUIRY_REQUEST + ".ck_ops_inquiry_request_state");
        }
        checkDraftReceipt(c, failures);
        BusinessDraftOrdinalMigration.verify(c, failures);
        StructuredOutcomesMigration.verify(c, failures);
        checkPrimaryKey(c, failures, "ai_ops_follow_up", "incident_id");
        checkIndex(c, failures, "ai_ops_follow_up", "idx_ops_follow_up_due", "state", "due_at", "incident_id");
        checkIndex(c, failures, "ai_ops_follow_up", "idx_ops_follow_up_session", "session_id");
        if (!hasUniqueIndex(c, "ai_ops_follow_up", List.of("run_id"))) {
            failures.add("MISSING_UNIQUE_SLOT:ai_ops_follow_up.run_id");
        }
        checkRequestEvidence(c, failures);
        checkBusinessColumns(c, failures);
        checkSendGuards(c, failures);
        checkIndex(c, failures, "ai_inspect_report", "idx_air_analysis_deadline", "postprocess_state", "analysis_deadline", "id");
        checkIndex(c, failures, "ai_chat_session", "idx_chat_session_owner_parent", "user_id", "parent_session_id", "id");
        ChatHistoryIndexesMigration.verify(c, failures);
        if ("MySQL".equals(c.getMetaData().getDatabaseProductName())) SessionApprovalIndexMigration.verify(c, failures);
        checkIndex(c, failures, "ai_chat_business_draft", "idx_business_draft_run", "run_id", "session_id", "id");
        for (var slot : List.of(
                Map.entry("ai_chat_business_draft", List.of("id")),
                Map.entry("ai_chat_business_draft", List.of("draft_id")),
                Map.entry(DRAFT_RECEIPT, List.of("run_id")),
                Map.entry(DRAFT_EVENT, List.of("run_id")),
                Map.entry(DRAFT_EVENT, List.of("draft_id", "event_key")),
                Map.entry(INQUIRY_REQUEST, List.of("active_binding")),
                Map.entry(INQUIRY_REQUEST, List.of("run_id")),
                Map.entry(INQUIRY_REQUEST, List.of("reply_id")),
                Map.entry("ai_ops_plan_submission", List.of("actor_id", "key_digest")),
                Map.entry("ai_ops_plan_submission", List.of("plan_id")),
                Map.entry("ai_chat_delivery_receipt", List.of("key_digest")),
                Map.entry("ai_chat_delivery_receipt", List.of("queue_item_id")),
                Map.entry("ai_session_approval", List.of("session_id", "actor_id")),
                Map.entry("ai_mcp_session_consent", List.of("session_id", "actor_id")),
                Map.entry("ai_mcp_session_consent", List.of("consent_id")),
                Map.entry("ai_ops_repair_consent_cutover", List.of("id")))) {
            if (!hasUniqueIndex(c, slot.getKey(), slot.getValue())) {
                failures.add("MISSING_UNIQUE_SLOT:" + slot.getKey() + "." + String.join(",", slot.getValue()));
            }
        }
        if (failures.stream().noneMatch(item -> item.startsWith("MISSING_COLUMN:ai_ops_repair_consent_cutover."))) {
            try (var statement = c.createStatement();
                 var rows = statement.executeQuery("SELECT id,last_legacy_id FROM ai_ops_repair_consent_cutover")) {
                if (!rows.next() || rows.getInt(1) != 1 || rows.getLong(2) < 0 || rows.wasNull() || rows.next()) {
                    failures.add("INVALID_SINGLETON:ai_ops_repair_consent_cutover");
                }
            }
        }
    }

    private static void checkAssistantIndexes(Connection c, List<String> failures) throws SQLException {
        checkIndex(c, failures, "ai_chat_evidence_ref", "idx_chat_evidence_run", "run_id", "session_id", "id");
        checkIndex(c, failures, "ai_chat_evidence_ref", "idx_chat_evidence_message", "message_id", "kind", "id");
        checkIndex(c, failures, "ai_chat_subagent_notification", "idx_subagent_notif_queue_item", "queue_item_id");
        checkIndex(c, failures, "ai_ops_inquiry", "idx_ops_inquiry_proposal", "proposal_id", "proposal_version", "user_id", "id");
        checkIndex(c, failures, "ai_chat_submission", "idx_chat_submission_run", "run_id");
        checkIndex(c, failures, "ai_chat_attachment", "idx_attachment_library", "uploader_user_id", "source_id", "created_at", "id");
        checkIndex(c, failures, "ai_chat_scan_action", "idx_chat_scan_turn", "session_id", "turn_id");
        checkIndex(c, failures, "ai_knowledge_connector", "idx_knowledge_connector_owner", "owner_user_id", "id");
        checkIndex(c, failures, "ai_knowledge_connector", "idx_knowledge_connector_enabled", "enabled", "id");
        for (var slot : List.of(
                Map.entry("ai_chat_human_turn", List.of("run_id")),
                Map.entry("ai_chat_human_turn", List.of("actor_id", "submission_digest")),
                Map.entry("ai_chat_human_turn", List.of("turn_id")),
                Map.entry("ai_chat_human_turn", List.of("message_id")),
                Map.entry("ai_chat_human_turn", List.of("ops_plan_id")),
                Map.entry("ai_chat_attachment", List.of("source_id", "message_id")),
                Map.entry("ai_chat_scan_action", List.of("action_id")),
                Map.entry("ai_chat_scan_action", List.of("actor_id", "submission_digest", "step_key")),
                Map.entry("ai_chat_scan_action", List.of("investigation_session_id")),
                Map.entry("ai_chat_scan_action", List.of("scan_id")),
                Map.entry("ai_knowledge_block", List.of("entry_id", "entry_version", "rule_hash", "block_no")),
                Map.entry("ai_experience_lesson", List.of("summary_id", "source_digest", "ordinal")))) {
            if (!hasUniqueIndex(c, slot.getKey(), slot.getValue())) {
                failures.add("MISSING_UNIQUE_SLOT:" + slot.getKey() + "." + String.join(",", slot.getValue()));
            }
        }
    }

    static List<String> verifyHostFacts(Connection c) throws SQLException {
        return verify(c, HOST_FACTS_TABLES);
    }

    static List<String> verifyScheduledScripts(Connection c) throws SQLException {
        var failures = new ArrayList<String>();
        checkIndex(c, failures, "dispatch_confirmation", "idx_dispatch_confirmation_expiry", "status", "expires_at");
        checkIndex(c, failures, "ai_scheduled_task", "idx_schedule_script_due", "script_due_epoch");
        checkIndex(c, failures, "ai_schedule_occurrence", "idx_schedule_occurrence_due", "next_check_at", "id");
        checkIndex(c, failures, "ai_schedule_occurrence", "idx_schedule_occurrence_state",
                "scheduled_task_id", "state", "planned_epoch");
        checkIndex(c, failures, "ai_schedule_occurrence", "idx_schedule_occurrence_report", "report_id");
        checkIndex(c, failures, "ai_schedule_occurrence", "idx_schedule_occurrence_task_id", "task_id");
        checkIndex(c, failures, "ai_inspect_report", "idx_air_status_id", "status", "id");
        checkIndex(c, failures, "ai_inspect_report", "idx_air_postprocess_state_id", "postprocess_state", "id");
        checkIndex(c, failures, "ai_schedule_reservation", "idx_schedule_reservation_occurrence", "occurrence_id");
        checkIndex(c, failures, "ai_schedule_wave", "idx_schedule_wave_occurrence", "occurrence_id", "wave_no");
        checkIndex(c, failures, "ai_schedule_wave", "idx_schedule_wave_task", "task_id");
        for (var slot : List.of(List.of("scheduled_task_id", "slot_key"), List.of("active_schedule_id"),
                List.of("pending_task_id"))) {
            if (!hasUniqueIndex(c, "ai_schedule_occurrence", slot)) {
                failures.add("MISSING_UNIQUE_SLOT:ai_schedule_occurrence." + String.join(",", slot));
            }
        }
        if (!hasUniqueIndex(c, "ai_schedule_reservation", List.of("resource_key"))) {
            failures.add("MISSING_UNIQUE_SLOT:ai_schedule_reservation.resource_key");
        }
        if (!hasUniqueIndex(c, "ai_schedule_wave", List.of("job_id"))) {
            failures.add("MISSING_UNIQUE_SLOT:ai_schedule_wave.job_id");
        }
        // TEXT has different metadata names across engines. Check usable capacity and nullability.
        try (var statement = c.createStatement(); var rows = statement.executeQuery("""
                SELECT LOWER(table_name), LOWER(column_name) FROM information_schema.columns
                WHERE table_schema=SCHEMA() AND (
                    (LOWER(table_name)='ai_scheduled_task' AND LOWER(column_name)='target_ids'
                        AND (COALESCE(character_maximum_length,0)<>4096 OR is_nullable<>'NO'))
                    OR (LOWER(table_name)='task' AND LOWER(column_name)='target_agent_ids'
                        AND (COALESCE(character_maximum_length,0)<5000 OR is_nullable<>'YES')))
                """)) {
            while (rows.next()) failures.add("INVALID_COLUMN:" + rows.getString(1) + "." + rows.getString(2));
        }
        return List.copyOf(failures);
    }

    private static boolean hasUniqueIndex(Connection c, String tableName, List<String> expectedColumns)
            throws SQLException {
        return hasIndex(c, tableName, null, true, expectedColumns);
    }

    private static void checkIndex(Connection c, List<String> failures, String tableName, String indexName,
                                   String... columns) throws SQLException {
        if (!hasIndex(c, tableName, indexName, false, List.of(columns))) {
            failures.add("MISSING_INDEX:" + tableName + "." + indexName);
        }
    }

    static boolean hasIndex(Connection c, String tableName, String indexName, boolean uniqueOnly,
                                    List<String> expectedColumns) throws SQLException {
        var meta = c.getMetaData();
        for (String table : List.of(tableName, tableName.toUpperCase(Locale.ROOT))) {
            var indexes = new HashMap<String, SortedMap<Short, String>>();
            try (var rows = meta.getIndexInfo(c.getCatalog(), c.getSchema(), table, uniqueOnly, false)) {
                while (rows.next()) {
                    String index = rows.getString("INDEX_NAME");
                    String column = rows.getString("COLUMN_NAME");
                    if (index != null && column != null && (indexName == null || indexName.equalsIgnoreCase(index))) {
                        indexes.computeIfAbsent(index, ignored -> new TreeMap<>())
                                .put(rows.getShort("ORDINAL_POSITION"), column.toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (indexes.values().stream().anyMatch(columns -> List.copyOf(columns.values()).equals(expectedColumns))) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Set<String>> readColumns(Connection c) throws SQLException {
        Map<String,Set<String>> columns=new HashMap<>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT table_name,column_name FROM information_schema.columns WHERE table_schema=SCHEMA()")) {
            while(r.next()) {
                String table=r.getString(1).toLowerCase(Locale.ROOT);
                if(table.equals("flyway_schema_history"))continue;
                columns.computeIfAbsent(table,k->new HashSet<>()).add(r.getString(2).toLowerCase(Locale.ROOT));
            }
        }
        return columns;
    }

    private static void checkColumns(String table, Set<String> expected, Set<String> found, List<String> failures) {
        expected.stream().sorted().filter(name -> !found.contains(name))
                .forEach(name -> failures.add("MISSING_COLUMN:" + table + "." + name));
        found.stream().sorted().filter(name -> !expected.contains(name))
                .forEach(name -> failures.add("UNEXPECTED_COLUMN:" + table + "." + name));
    }

    private static List<String> verify(Connection c, Set<String> extraTables)throws SQLException {
        List<String> failures=new ArrayList<>();
        var columns = readColumns(c);
        var actual = new TreeSet<>(columns.keySet());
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
         if (expected.contains("ai_chat_business_draft")) checkedColumns.putAll(BUSINESS_ACTION_COLUMNS);
         if (expected.contains("ai_chat_input")) checkedColumns.put("ai_chat_input", CHAT_INPUT_COLUMNS);
         if (expected.contains("host_security_script_generation")) {
             checkedColumns.put("host_security_script_generation", GENERATION_COLUMNS);
         }
         if (expected.contains("ai_chat_session_tool_binding")) {
             checkedColumns.put("ai_chat_session_tool_binding", Set.of("session_id", "revision", "tools_json"));
         }
         if (expected.contains("ai_chat_evidence_ref")) {
             checkedColumns.putAll(ASSISTANT_COLUMNS);
             var sessionColumns = new HashSet<>(checkedColumns.get("ai_chat_session"));
             sessionColumns.add("review_incident_ref");
             sessionColumns.add("title_pending");
             checkedColumns.put("ai_chat_session", sessionColumns);
             checkedColumns.put("ai_ops_inquiry", Set.of("id", "session_id", "user_id", "question", "answer",
                     "created_at", "task_id", "proposal_id", "proposal_version", "wait_id", "wait_version"));
         }
          HOST_BATCH_COLUMNS.forEach((table, names) -> {
              if (expected.contains(table)) checkedColumns.put(table, names);
          });
            HOST_INVENTORY_COLUMNS.forEach((table, names) -> {
                if (expected.contains(table)) checkedColumns.put(table, names);
            });
            if (expected.contains("ai_schedule_wave")) checkedColumns.putAll(SCHEDULED_SCRIPT_COLUMNS);
            if (expected.contains("ai_chat_evidence_ref") && "MySQL".equals(c.getMetaData().getDatabaseProductName())) {
                var taskColumns = new HashSet<>(checkedColumns.get("task"));
                taskColumns.add("approval_session");
                checkedColumns.put("task", taskColumns);
            }
            if (expected.contains("storage_clock")) checkedColumns.put("storage_clock", Set.of("id", "storage_offset"));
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
                  if (expected.contains("ai_chat_evidence_ref")) {
                      probeColumns.addAll(Set.of("raw_run_pruned_from", "raw_run_pruned_through",
                              "raw_metric_pruned_from", "raw_metric_pruned_through"));
                  }
                 var runColumns = new HashSet<>(checkedColumns.get("monitor_probe_run"));
                 runColumns.addAll(Set.of("lease_until", "probe_version", "trusted"));
                  if (expected.contains("monitor_trigger")) {
                     checkedColumns.putAll(MONITOR_TRIGGER_COLUMNS);
                     probeColumns.addAll(Set.of("trigger_mode", "trigger_cutover_run_id", "consume_shell_version",
                             "collection_revision"));
                     runColumns.addAll(Set.of("collection_revision", "evaluation_state", "evaluate_after",
                             "evaluation_attempts", "reading_valid"));
                  }
                   if (expected.contains("monitor_passive_slot")) {
                       probeColumns.addAll(Set.of("sample_at", "sample_revision", "sample_trusted",
                               "coverage_revision", "coverage_expected", "coverage_count"));
                       checkedColumns.put("monitor_passive_slot", Set.of("owner_id", "fingerprint", "probe_id"));
                   }
                  if (expected.contains("monitor_shell_window")) {
                      probeColumns.add("raw_run_count");
                      checkedColumns.put("monitor_shell_window", Set.of("id"));
                      checkedColumns.put("monitor_probe_dispatch", Set.of("task_id", "evidence_ref", "run_id",
                              "job_id", "agent_id", "generation", "send_deadline"));
                      runColumns.addAll(Set.of("run_intent", "intent_key", "scheduled_for", "dispatch_state",
                              "next_check_at", "send_deadline", "result_deadline", "dispatch_actor_id",
                              "dispatch_agent_id", "dispatch_generation", "dispatch_timeout", "bound_task_id"));
                  }
                 checkedColumns.put("monitor_probe", probeColumns);
                 checkedColumns.put("monitor_probe_run", runColumns);
             }
          checkedColumns.forEach((table,names)->{
              if ((HOST_FACTS_TABLES.contains(table) || RULE_TABLES.contains(table) || TAG_SUGGESTION_TABLES.contains(table))
                      && !expected.contains(table)) return;
            checkColumns(table, names, columns.getOrDefault(table, Set.of()), failures);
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
