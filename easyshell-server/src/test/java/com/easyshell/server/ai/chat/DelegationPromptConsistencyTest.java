package com.easyshell.server.ai.chat;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DelegationPromptConsistencyTest {
    @Test void promptsReferenceActualToolsAndOnlyFormalSlots() {
        assertThat(SystemPrompts.OPS_ASSISTANT)
                .contains("delegateTask", "childSessionId", "runId", "<background-result kind=\"subagent\">",
                        "expert / operations / security", "子Agent可按需继续委派")
                .doesNotContain("delegate_task", "get_task_result", "getTaskResult", "deepAnalysis", "scriptSafetyReview",
                        "explore Agent", "execute Agent", "analyze Agent", "子Agent无法再委派");
        assertThat(SystemPrompts.PLANNER_AGENT)
                .contains("expert / operations / security")
                .doesNotContain("\"agent\": \"explore\"", "\"agent\": \"execute\"", "explore / execute / analyze");
    }
}
