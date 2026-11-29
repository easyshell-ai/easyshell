package com.easyshell.server.workflow.node;

import com.easyshell.server.workflow.graph.ValidationIssue;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class NodeTimeoutParityTest {
    @Test void waitUsesConfiguredDefaultAndRejectsEquality() {
        var executor = new WaitNodeExecutor();
        var properties = new WorkflowProperties(); properties.getEngine().setDefaultNodeTimeoutSec(10);
        executor.setProperties(properties);
        var node = new WorkflowNode(); node.setKey("pause"); node.setType("wait");
        node.setConfig(Map.of("durationSec", 10));
        var invalid = new ValidationIssue.Sink(); executor.validate(node, new WorkflowDefinition(), invalid);
        assertThat(invalid.hasError()).isTrue();
        node.setTimeoutSec(11);
        var valid = new ValidationIssue.Sink(); executor.validate(node, new WorkflowDefinition(), valid);
        assertThat(valid.hasError()).isFalse();
    }

    @Test void approvalValidatesConfiguredCapNotOnlyHardcodedSevenDays() {
        var properties = new WorkflowProperties(); properties.getApproval().setMaxWaitSeconds(120);
        var executor = new ApprovalNodeExecutor(null, null, null, properties, null);
        var node = new WorkflowNode(); node.setKey("review");
        node.setConfig(Map.of("title", "Review", "timeoutSec", 121));
        var invalid = new ValidationIssue.Sink(); executor.validate(node, new WorkflowDefinition(), invalid);
        assertThat(invalid.hasError()).isTrue();
        node.setConfig(Map.of("title", "Review", "timeoutSec", 120));
        var valid = new ValidationIssue.Sink(); executor.validate(node, new WorkflowDefinition(), valid);
        assertThat(valid.hasError()).isFalse();
    }

    @Test void legacyWaitWarnsWithoutChangingConfiguredDuration() {
        var executor = new WaitNodeExecutor();
        var properties = new WorkflowProperties(); properties.getEngine().setDefaultNodeTimeoutSec(1);
        executor.setProperties(properties);
        var node = new WorkflowNode(); node.setKey("pause"); node.setType("wait"); node.setConfig(Map.of("durationSec", 1));
        var variables = new com.easyshell.server.workflow.engine.VariableStore();
        var ctx = new com.easyshell.server.workflow.engine.NodeContext(null, null, node, new WorkflowDefinition(), variables,
                null, new java.util.concurrent.atomic.AtomicBoolean(true), new java.util.concurrent.atomic.AtomicBoolean(), false, null, variables);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor.execute(ctx))
                .isInstanceOf(com.easyshell.server.workflow.engine.NodeCancelledException.class);
        assertThat(node.configInt("durationSec", 0)).isEqualTo(1);
        assertThat(variables.drainWarnings()).anyMatch(warning -> warning.startsWith("WAIT_TIMEOUT_INCOHERENT"));
    }

    @Test void legacyApprovalClampsOnlyNewSuspensionAndWarns() {
        var properties = new WorkflowProperties(); properties.getApproval().setMaxWaitSeconds(120);
        var provenance = org.mockito.Mockito.mock(com.easyshell.server.workflow.service.WorkflowRunProvenanceService.class);
        var suspension = org.mockito.Mockito.mock(com.easyshell.server.workflow.approval.WorkflowApprovalSuspensionService.class);
        var evaluator = new com.easyshell.server.workflow.expression.ExpressionEvaluator(new com.fasterxml.jackson.databind.ObjectMapper());
        var executor = new ApprovalNodeExecutor(null, suspension, evaluator, properties, provenance);
        var node = new WorkflowNode(); node.setKey("review"); node.setType("approval");
        node.setConfig(Map.of("title", "Review", "timeoutSec", 180));
        var run = new com.easyshell.server.model.entity.WorkflowRun(); run.setId("run"); run.setStartedBy(7L);
        var attempt = new com.easyshell.server.model.entity.WorkflowNodeRun(); attempt.setNodeType("approval");
        var variables = new com.easyshell.server.workflow.engine.VariableStore();
        var ctx = new com.easyshell.server.workflow.engine.NodeContext(run, attempt, node, new WorkflowDefinition(), variables,
                null, new java.util.concurrent.atomic.AtomicBoolean(), new java.util.concurrent.atomic.AtomicBoolean(), false, null, variables);
        org.mockito.Mockito.when(provenance.verifiedIdentity("run"))
                .thenReturn(com.easyshell.server.workflow.service.WorkflowRunProvenanceService.VerifiedIdentity.LEGACY);
        assertThat(executor.execute(ctx)).isEqualTo(com.easyshell.server.workflow.engine.NodeOutcome.WAITING);
        org.mockito.Mockito.verify(suspension).suspend(org.mockito.ArgumentMatchers.eq(ctx), org.mockito.ArgumentMatchers.eq("Review"),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq("USER"), org.mockito.ArgumentMatchers.eq(120));
        assertThat(variables.drainWarnings()).anyMatch(warning -> warning.startsWith("APPROVAL_TIMEOUT_CAPPED"));
        assertThat(node.configInt("timeoutSec", 0)).isEqualTo(180);
    }
}
