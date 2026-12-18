package com.easyshell.server.workflow;

import com.easyshell.server.config.WorkflowSchemaFilterProvider;
import org.hibernate.mapping.Table;
import org.hibernate.tool.schema.spi.SchemaFilter;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowSchemaFilterProviderTest {
    private Table table(String name) {
        Table table = new Table();
        table.setName(name);
        return table;
    }
    @Test
    void flywayTablesAreExcludedFromHibernateDdl() {
        WorkflowSchemaFilterProvider provider = new WorkflowSchemaFilterProvider();
        for (SchemaFilter filter : new SchemaFilter[]{provider.getCreateFilter(), provider.getDropFilter(),
                provider.getMigrateFilter()}) {
            for (String name : new String[]{"workflow", "WORKFLOW_DISPATCH_APPROVAL_BINDING",
                    "host_identity", "agent_enrollment_token", "task_target_snapshot", "ai_chat_run_snapshot", "AI_CHAT_RUN_SNAPSHOT", "ai_chat_actual_usage",
                    "ai_chat_request_evidence", "agent_bound_key", "AGENT_KEY_CHALLENGE", "lite_setup_state", "dispatch_confirmation",
                    "task_target_snapshot_item", "TASK_TARGET_SNAPSHOT_FUTURE",
                    "resource_ai_agent", "RESOURCE_AI_AGENT", "ai_chat_session", "AI_CHAT_SESSION",
                    "ai_chat_message", "AI_CHAT_MESSAGE", "ai_chat_attachment", "AI_CHAT_ATTACHMENT", "ai_team_identity", "AI_TEAM_PARTICIPANT",
                    "ai_team_topic", "ai_team_reception_operation", "ai_team_event", "ai_team_message_mention",
                    "ai_team_work_item", "AI_TEAM_RUN", "ai_team_call", "AI_TEAM_MODEL_INPUT", "AI_TEAM_CREDENTIAL_METADATA",
                    "ai_team_routing_plan", "AI_TEAM_ROUTING_TARGET", "ai_team_tool_policy", "ai_team_tool_call", "ai_team_tool_budget",
                    "ai_team_tool_work_usage", "AI_TEAM_TOOL_MODEL_USAGE", "ai_team_model_budget", "AI_TEAM_DELEGATION", "ai_team_model_slot", "ai_team_model_charge", "ai_team_tool_provision_ref", "ai_team_tool_reconciliation", "job_send_attempt", "agent_identity_rate_limit",
                    "host_security_scan", "HOST_SECURITY_SCAN_TARGET", "host_security_finding", "HOST_SECURITY_OBSERVATION", "host_security_state_event",
                    "host_security_script_version", "HOST_SECURITY_SCRIPT_ATTEMPT", "host_security_report", "HOST_SECURITY_REPORT",
                    "ai_chat_subagent_notification", "AI_CHAT_SUBAGENT_NOTIFICATION",
                    "ai_chat_business_draft", "ai_ops_plan", "ai_ops_plan_submission", "AI_SESSION_APPROVAL",
                    "ai_mcp_session_consent", "ai_ops_repair_consent_cutover"}) {
                assertThat(filter.includeTable(table(name))).as(name).isFalse();
            }
            assertThat(filter.includeTable(table("task"))).isTrue();
            assertThat(filter.includeTable(table("host_credential"))).isTrue();
        }
    }

    @Test
    void validateIncludesWorkflowButNotJdbcOrLegacyTables() {
        SchemaFilter filter = new WorkflowSchemaFilterProvider().getValidateFilter();
        assertThat(filter.includeTable(table("workflow_dispatch_approval_binding"))).isTrue();
        assertThat(filter.includeTable(table("dispatch_confirmation"))).isTrue();
        assertThat(filter.includeTable(table("resource_ai_agent"))).isTrue();
        assertThat(filter.includeTable(table("AI_CHAT_SESSION"))).isTrue();
        assertThat(filter.includeTable(table("AI_CHAT_MESSAGE"))).isTrue();
        assertThat(filter.includeTable(table("ai_chat_attachment"))).isTrue();
        assertThat(filter.includeTable(table("AI_CHAT_ATTACHMENT"))).isTrue();
        assertThat(filter.includeTable(table("host_security_scan"))).isTrue();
        assertThat(filter.includeTable(table("HOST_SECURITY_FINDING"))).isTrue();
        for (String name : new String[]{"ai_team_identity", "AI_TEAM_PARTICIPANT", "ai_team_topic",
                "ai_team_reception_operation", "ai_team_event", "ai_team_message_mention",
                "ai_team_work_item", "AI_TEAM_RUN", "ai_team_call", "AI_TEAM_MODEL_INPUT", "AI_TEAM_CREDENTIAL_METADATA",
                "ai_team_routing_plan", "AI_TEAM_ROUTING_TARGET", "ai_team_tool_policy", "ai_team_tool_call", "ai_team_tool_budget",
                "ai_team_tool_work_usage", "AI_TEAM_TOOL_MODEL_USAGE", "ai_team_model_budget", "AI_TEAM_DELEGATION", "ai_team_model_slot", "ai_team_model_charge", "ai_team_tool_provision_ref", "ai_team_tool_reconciliation"}) {
            assertThat(filter.includeTable(table(name))).as(name).isTrue();
        }
        for (String name : new String[]{"host_identity", "ai_chat_request_evidence",
                "task_target_snapshot", "task_target_snapshot_item", "task", "job_send_attempt", "agent_identity_rate_limit", "ai_chat_run_snapshot", "ai_chat_actual_usage"}) {
            assertThat(filter.includeTable(table(name))).as(name).isFalse();
        }
    }
}
