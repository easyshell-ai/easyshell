package com.easyshell.server.config;

import org.hibernate.boot.model.relational.Namespace;
import org.hibernate.boot.model.relational.Sequence;
import org.hibernate.mapping.Table;
import org.hibernate.tool.schema.spi.SchemaFilter;
import org.hibernate.tool.schema.spi.SchemaFilterProvider;
import java.util.Locale;
import java.util.Set;

/**
 * "双主管"对冲（MF-6 / 复核官结论）：存量 22 张表仍由 Hibernate 的 ddl-auto 管理，
 * workflow*、资源身份/会话表与指定 JDBC 表只归 Flyway 纳管——两个 schema 主管的管辖范围必须不相交。
 *
 * <p>做法：create / drop / migrate 三个动作只放行仍由 Hibernate 管理的存量表，
 * 让 Hibernate 永远不建、不改、不删 Flyway 受管表；validate 动作反过来只放行受管 JPA 表，
 * 使得一旦把 ddl-auto 切成 validate，Hibernate 校验的是 Flyway 纳管的 JPA 表
 * （存量表留待 M2 全量 baseline 后再纳入全局 validate）。</p>
 *
 * <p>配置方式：{@code spring.jpa.properties.hibernate.hbm2ddl.schema_filter_provider}，
 * 由 application.yml 与 application-test.yml 同时声明——测试切片（@DataJpaTest）不扫描
 * @Configuration，只有 YAML 属性能保证 Flyway 与 Hibernate 在测试里同样不相交。</p>
 */
public class WorkflowSchemaFilterProvider implements SchemaFilterProvider {

    /** 工作流表及 JDBC 表均由 Flyway 管辖。 */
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
            "ai_chat_question",
            "ai_chat_work_state",
            "ai_chat_notification",
            "ai_project_knowledge", "ai_session_knowledge_pin", "ai_schedule_occurrence",
            "ai_session_goal", "ai_chat_review", "ai_multirun_group", "ai_multirun_lane",
            "ai_chat_source_context", "ai_chat_session_todo", "ai_chat_run_stats",
            "ai_chat_subagent_notification");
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

    /** Hibernate 侧（存量表）：建、删、改都只归它 */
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

    /** Flyway 侧：validate 校验映射为 JPA 实体的受管表。 */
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
