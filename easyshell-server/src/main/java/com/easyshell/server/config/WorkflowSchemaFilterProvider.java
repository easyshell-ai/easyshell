package com.easyshell.server.config;

import org.hibernate.boot.model.relational.Namespace;
import org.hibernate.boot.model.relational.Sequence;
import org.hibernate.mapping.Table;
import org.hibernate.tool.schema.spi.SchemaFilter;
import org.hibernate.tool.schema.spi.SchemaFilterProvider;
import java.util.Locale;
import java.util.Set;

/**
 * Keep Hibernate and Flyway schema ownership disjoint. Hibernate manages legacy tables;
 * Flyway owns workflow tables, identity and session tables, and designated JDBC tables.
 *
 * <p>Create, drop, and migrate only apply to Hibernate-managed tables. Validate can check
 * Flyway-managed tables mapped to JPA entities. Legacy tables were deferred until the
 * full baseline.</p>
 *
 * <p>Both application.yml and application-test.yml set
 * {@code spring.jpa.properties.hibernate.hbm2ddl.schema_filter_provider}.
 * This also applies to {@code @DataJpaTest} slices, which do not scan
 * application {@code @Configuration} classes.</p>
 */
public class WorkflowSchemaFilterProvider implements SchemaFilterProvider {

    /** Flyway manages both workflow and JDBC tables. */
    private static final String WORKFLOW_TABLE_PREFIX = "workflow";
    // The session FK belongs to Flyway too. Retaining only its referenced table would
    // let Hibernate recreate the session table and silently discard that FK/index.
    private static final Set<String> RESOURCE_TABLES = Set.of("resource_ai_agent", "ai_chat_session", "ai_chat_message", "ai_chat_attachment");
    private static final Set<String> TEAM_TABLES = Set.of("ai_team_identity", "ai_team_participant",
            "ai_team_topic", "ai_team_reception_operation", "ai_team_event", "ai_team_message_mention",
            "ai_team_work_item", "ai_team_run", "ai_team_call", "ai_team_model_input", "ai_team_credential_metadata",
            "ai_team_routing_plan", "ai_team_routing_target", "ai_team_tool_policy", "ai_team_tool_call", "ai_team_tool_budget",
            "ai_team_tool_work_usage", "ai_team_tool_model_usage", "ai_team_model_budget", "ai_team_delegation", "ai_team_model_slot", "ai_team_model_charge",
            "ai_team_tool_provision_ref", "ai_team_tool_reconciliation");
    private static final Set<String> FLYWAY_JDBC_TABLES = Set.of(
            "host_identity", "agent_enrollment_token",
            "agent_bound_key", "agent_key_challenge", "user_refresh_generation", "lite_setup_state",
            "dispatch_confirmation", "job_send_attempt", "agent_identity_rate_limit", "ai_chat_run_snapshot", "ai_chat_actual_usage", "ai_resource_tool_call", "ai_chat_submission",
            "ai_chat_context_state", "ai_chat_context_revision", "ai_chat_context_entry", "ai_chat_context_fork_key",
            "ai_chat_question", "ai_chat_request_evidence",
            "ai_chat_work_state",
            "ai_chat_notification",
            "ai_project_knowledge", "ai_session_knowledge_pin", "ai_schedule_occurrence",
            "ai_session_goal", "ai_chat_review", "ai_multirun_group", "ai_multirun_lane",
            "ai_chat_source_context", "ai_chat_session_todo", "ai_chat_run_stats",
            "ai_chat_subagent_notification", "ai_chat_business_draft", "ai_ops_plan", "ai_ops_plan_submission",
            "ai_session_approval", "ai_mcp_session_consent", "ai_ops_repair_consent_cutover");
    private static final String TASK_TARGET_SNAPSHOT_PREFIX = "task_target_snapshot";
    private static final String HOST_SECURITY_TABLE_PREFIX = "host_security_";

    private static boolean isWorkflowTable(String name) {
        return name.toLowerCase(Locale.ROOT).startsWith(WORKFLOW_TABLE_PREFIX);
    }

    private static boolean isHostSecurityTable(String name) {
        return name.toLowerCase(Locale.ROOT).startsWith(HOST_SECURITY_TABLE_PREFIX);
    }

    private static boolean isFlywayTable(String name) {
        String normalized = name.toLowerCase(Locale.ROOT);
        return isWorkflowTable(normalized) || isHostSecurityTable(normalized)
                || RESOURCE_TABLES.contains(normalized) || TEAM_TABLES.contains(normalized)
                || FLYWAY_JDBC_TABLES.contains(normalized)
                || normalized.startsWith(TASK_TARGET_SNAPSHOT_PREFIX);
    }

    /** Hibernate owns create, drop, and update operations for legacy tables only. */
    private static final SchemaFilter LEGACY_ONLY = new SchemaFilter() {
        @Override
        public boolean includeNamespace(Namespace namespace) {
            return true;
        }

        @Override
        public boolean includeTable(Table table) {
            return table.getName() != null && !isFlywayTable(table.getName());
        }

        @Override
        public boolean includeSequence(Sequence sequence) {
            return true;
        }
    };

    /** Validate Flyway-managed tables that are mapped to JPA entities. */
    private static final SchemaFilter WORKFLOW_ONLY = new SchemaFilter() {
        @Override
        public boolean includeNamespace(Namespace namespace) {
            return true;
        }

        @Override
        public boolean includeTable(Table table) {
            return table.getName() != null && (isWorkflowTable(table.getName())
                    || isHostSecurityTable(table.getName())
                    || RESOURCE_TABLES.contains(table.getName().toLowerCase(Locale.ROOT))
                    || TEAM_TABLES.contains(table.getName().toLowerCase(Locale.ROOT))
                    || "dispatch_confirmation".equalsIgnoreCase(table.getName()));
        }

        @Override
        public boolean includeSequence(Sequence sequence) {
            return true;
        }
    };

    @Override
    public SchemaFilter getCreateFilter() {
        return LEGACY_ONLY;
    }

    @Override
    public SchemaFilter getDropFilter() {
        return LEGACY_ONLY;
    }

    @Override
    public SchemaFilter getMigrateFilter() {
        return LEGACY_ONLY;
    }

    @Override
    public SchemaFilter getValidateFilter() {
        return WORKFLOW_ONLY;
    }

    @Override
    public SchemaFilter getTruncatorFilter() {
        return SchemaFilter.ALL;
    }
}
