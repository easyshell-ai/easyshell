package com.easyshell.server.ai.orchestrator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;


import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("AgentEvent factory methods")
class AgentEventTest {
    @Test
    void toolCallKeepsExactInvocationIdAndLegacyResultsStayTextOnly() {
        AgentEvent call = AgentEvent.toolCall("readWorkflow", "{}", "assistant", "exact-call");
        assertThat(call.getCallId()).isEqualTo("exact-call");
        AgentEvent legacy = AgentEvent.toolResult("readWorkflow", "{\"status\":\"SUCCEEDED\"}", "assistant");
        assertThat(legacy.getCallId()).isNull();
        assertThat(legacy.getWorkflowDraftResult()).isNull();
    }

    @Test
    void session_setsSessionId() {
        AgentEvent e = AgentEvent.session("sess-1");
        assertThat(e.getType()).isEqualTo(AgentEvent.Type.SESSION);
        assertThat(e.getSessionId()).isEqualTo("sess-1");
    }

    @Test
    void error_setsContent() {
        AgentEvent e = AgentEvent.error("boom");
        assertThat(e.getType()).isEqualTo(AgentEvent.Type.ERROR);
        assertThat(e.getContent()).isEqualTo("boom");
    }

    @Test
    void subtaskStarted_setsMetadata() {
        AgentEvent e = AgentEvent.subtaskStarted("t1", "executor", "run script");
        assertThat(e.getType()).isEqualTo(AgentEvent.Type.SUBTASK_STARTED);
        assertThat(e.getAgent()).isEqualTo("executor");
        assertThat(e.getContent()).isEqualTo("run script");
        assertThat(e.getMetadata()).containsEntry("taskId", "t1");
    }

    @Test
    void subtaskCompleted_truncatesLongResult() {
        String longResult = "x".repeat(600);
        AgentEvent e = AgentEvent.subtaskCompleted("t2", longResult);
        assertThat(e.getType()).isEqualTo(AgentEvent.Type.SUBTASK_COMPLETED);
        assertThat(e.getContent()).hasSize(503).endsWith("...");
    }
}
