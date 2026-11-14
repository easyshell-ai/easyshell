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
                    "host_identity", "agent_enrollment_token", "task_target_snapshot",
                    "agent_bound_key", "AGENT_KEY_CHALLENGE", "lite_setup_state", "dispatch_confirmation",
                    "task_target_snapshot_item", "TASK_TARGET_SNAPSHOT_FUTURE",
                    "resource_ai_agent", "RESOURCE_AI_AGENT", "ai_chat_session", "AI_CHAT_SESSION",
                    "ai_chat_message", "AI_CHAT_MESSAGE", "ai_team_identity", "AI_TEAM_PARTICIPANT",
                    "ai_team_topic", "ai_team_reception_operation", "ai_team_event", "ai_team_message_mention",
                    "ai_team_work_item", "AI_TEAM_RUN", "ai_team_call", "AI_TEAM_MODEL_INPUT", "AI_TEAM_CREDENTIAL_METADATA"}) {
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
        for (String name : new String[]{"ai_team_identity", "AI_TEAM_PARTICIPANT", "ai_team_topic",
                "ai_team_reception_operation", "ai_team_event", "ai_team_message_mention",
                "ai_team_work_item", "AI_TEAM_RUN", "ai_team_call", "AI_TEAM_MODEL_INPUT", "AI_TEAM_CREDENTIAL_METADATA"}) {
            assertThat(filter.includeTable(table(name))).as(name).isTrue();
        }
        for (String name : new String[]{"host_identity",
                "task_target_snapshot", "task_target_snapshot_item", "task"}) {
            assertThat(filter.includeTable(table(name))).as(name).isFalse();
        }
    }
}
