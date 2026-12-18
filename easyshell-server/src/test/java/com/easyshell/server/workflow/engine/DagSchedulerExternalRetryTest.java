package com.easyshell.server.workflow.engine;

import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DagSchedulerExternalRetryTest {
    @Test
    void onlyStructuredRetryableFailuresCanReleaseAnotherAttempt() {
        WorkflowNode node = new WorkflowNode();
        node.setKey("pause");
        node.setType("wait");
        node.setRetryMax(1);
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setNodes(List.of(node));
        WorkflowNodeRun attempt = new WorkflowNodeRun();
        attempt.setNodeKey(node.getKey());
        attempt.setNodeType(node.getType());
        attempt.setStatus("failed");
        var latest = Map.of(node.getKey(), attempt);
        for (String message : new String[]{null, "WAITING_UNSUPPORTED: misleading", "NODE_TIMEOUT: misleading"}) {
            attempt.setErrorMessage(message);
            for (String code : new String[]{null, "", "WAITING_UNSUPPORTED", "NODE_TIMEOUT ", "NODE_TIMEOUT_EXTRA"}) {
                attempt.setErrorCode(code);
                assertThat(DagScheduler.hasPendingRetry(definition, latest)).isFalse();
                assertThat(DagScheduler.findReady(definition, latest, ignored -> true)).isEmpty();
            }
            attempt.setErrorCode("NODE_TIMEOUT");
            assertThat(DagScheduler.hasPendingRetry(definition, latest)).isTrue();
            assertThat(DagScheduler.findReady(definition, latest, ignored -> true)).containsExactly(node);
        }
        attempt.setAttempt(2);
        assertThat(DagScheduler.hasPendingRetry(definition, latest)).isFalse();
    }

    @Test
    void unknownTaskNeverCreatesReplacementAttemptEvenWithRetryBudget() {
        WorkflowNode node = new WorkflowNode();
        node.setKey("script"); node.setType("script-exec"); node.setRetryMax(10);
        WorkflowNodeRun attempt = new WorkflowNodeRun();
        attempt.setNodeKey("script"); attempt.setAttempt(1); attempt.setTaskId("original-task");
        attempt.setNodeType(node.getType());
        attempt.setErrorCode("TASK_OUTCOME_UNKNOWN");
        attempt.setStatus("failed"); attempt.setErrorMessage("TASK_OUTCOME_UNKNOWN: 查证原任务");
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setNodes(List.of(node)); definition.setEdges(List.of());
        var latest = Map.of("script", attempt);
        assertThat(DagScheduler.hasPendingRetry(definition, latest)).isFalse();
        assertThat(DagScheduler.findReady(definition, latest, ignored -> true)).isEmpty();
        assertThat(attempt.getTaskId()).isEqualTo("original-task");
    }

    @Test
    void timedOutExternalEffectsAreNeverAutomaticallyRetried() {
        for (String type : List.of("script-exec", "notify", "code")) {
            WorkflowNode node = new WorkflowNode();
            node.setKey("external");
            node.setType(type);
            node.setRetryMax(3);
            WorkflowNodeRun attempt = new WorkflowNodeRun();
            attempt.setNodeKey("external");
            attempt.setNodeType(type);
            attempt.setErrorCode("NODE_TIMEOUT");
            attempt.setAttempt(1);
            attempt.setStatus("timeout");
            WorkflowDefinition definition = new WorkflowDefinition();
            definition.setNodes(List.of(node));
            definition.setEdges(List.of());
            Map<String, WorkflowNodeRun> latest = Map.of("external", attempt);

            assertThat(DagScheduler.automaticRetryAllowed(node)).as(type).isFalse();
            assertThat(DagScheduler.hasRetryRemaining(node, attempt)).as(type).isFalse();
            assertThat(DagScheduler.hasPendingRetry(definition, latest)).as(type).isFalse();
            assertThat(DagScheduler.findReady(definition, latest, ignored -> true)).as(type).isEmpty();
        }
    }
}
