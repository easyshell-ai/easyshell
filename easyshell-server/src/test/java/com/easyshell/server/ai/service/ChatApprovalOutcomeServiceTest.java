package com.easyshell.server.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ChatApprovalOutcomeServiceTest {
    private JdbcTemplate jdbc;
    private ChatApprovalOutcomeService service;

    @BeforeEach
    void setup() {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:approval_outcome_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE ai_chat_continuation (id VARCHAR(64) PRIMARY KEY,"
                + "suspended_run_id VARCHAR(64),wait_kind VARCHAR(24),wait_ref VARCHAR(64),"
                + "pending_tool_call_id VARCHAR(128),answer_json LONGTEXT,created_at TIMESTAMP(6))");
        jdbc.execute("CREATE TABLE ai_chat_run_snapshot (run_id VARCHAR(64) PRIMARY KEY,"
                + "assistant_message_id BIGINT)");
        jdbc.execute("CREATE TABLE ai_chat_message (id BIGINT PRIMARY KEY,process_data LONGTEXT)");
        service = new ChatApprovalOutcomeService(jdbc, new ObjectMapper());
    }

    @Test
    void runEndRepairsAnAutoApprovalThatBeatTheAssistantMessageBinding() throws Exception {
        jdbc.update("INSERT INTO ai_chat_continuation(id,suspended_run_id,wait_kind,wait_ref,"
                        + "pending_tool_call_id,answer_json,created_at) VALUES(?,?,?,?,?,?,NOW(6))",
                "c1", "run-1", "RISK_CONFIRMATION", "task-high", "call-1",
                "{\"status\":\"DISPATCHED\",\"taskId\":\"task-exec\",\"confirmationTaskId\":\"task-high\"}");
        jdbc.update("INSERT INTO ai_chat_run_snapshot(run_id,assistant_message_id) VALUES(?,?)",
                "run-1", 42L);
        jdbc.update("INSERT INTO ai_chat_message(id,process_data) VALUES(?,?)", 42L,
                "{\"serverSegments\":[{\"kind\":\"tool\",\"toolCallId\":\"call-1\","
                        + "\"toolName\":\"executeScript\",\"partStatus\":\"WAITING_APPROVAL\"}]}");

        service.onRunEnded(new ChatRunEndedEvent("session", "run-1", "WAITING_INPUT", false, true));

        JsonNode segment = new ObjectMapper().readTree(jdbc.queryForObject(
                "SELECT process_data FROM ai_chat_message WHERE id=42", String.class))
                .path("serverSegments").get(0);
        assertThat(segment.path("toolResult").asText()).contains("DISPATCHED").contains("task-exec");
        assertThat(segment.path("partStatus").asText()).isEqualTo("COMPLETED");
    }
}
