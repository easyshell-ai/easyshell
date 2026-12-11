package com.easyshell.server.workflow.node;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.workflow.engine.NodeContext;
import com.easyshell.server.workflow.engine.NodeOutcome;
import com.easyshell.server.workflow.engine.VariableStore;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Notify node delivery-reporting regression (production E2E issue P-3).
 *
 * <p>The E2E stack disabled {@code ai.channel.dingtalk.enabled};
 * {@link ChannelMessageRouter#pushMessage} logged a warning and returned normally.
 * The old executor treated that return as delivery and recorded
 * {@code {"delivered":["dingtalk"]}} even though the message never left the system.</p>
 *
 * <p>Disabled, unregistered, and unaddressed channels belong in {@code skipped}
 * with reason codes, leaving {@code delivered} empty. Outbound content still
 * passes through {@link SensitiveDataFilter}. A nondelivery does not change the
 * workflow result; the node remains succeeded.</p>
 */
@DisplayName("notify 节点 — 推送结果如实上报与出站脱敏（P-3）")
class NotifyNodeExecutorTest {

    private ChannelMessageRouter channelMessageRouter;
    private NotifyNodeExecutor executor;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        channelMessageRouter = mock(ChannelMessageRouter.class);
        executor = new NotifyNodeExecutor(channelMessageRouter,
                new ExpressionEvaluator(objectMapper), new SensitiveDataFilter());
    }

    private WorkflowNode node(String template, List<String> channels, Map<String, Object> extra) {
        WorkflowNode node = new WorkflowNode();
        node.setKey("notify");
        node.setType("notify");
        node.setName("notify");
        Map<String, Object> config = new java.util.LinkedHashMap<>();
        config.put("channels", channels);
        config.put("messageTemplate", template);
        config.putAll(extra);
        node.setConfig(config);
        return node;
    }

    @Test void cancellationPreventsNewChannelSendsAndSuccessOutput() {
        for (boolean cancelRun : List.of(true, false)) {
            org.mockito.Mockito.reset(channelMessageRouter);
            var variables = new VariableStore();
            var ctx = context(node("done", List.of("telegram", "slack"), Map.of()), variables);
            when(channelMessageRouter.pushMessage(eq("telegram"), anyString())).thenAnswer(call -> {
                if (cancelRun) ctx.cancelled().set(true); else ctx.nodeCancelled().set(true);
                return PushOutcome.DELIVERED;
            });
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor.execute(ctx))
                    .isInstanceOf(com.easyshell.server.workflow.engine.NodeCancelledException.class);
            verify(channelMessageRouter, org.mockito.Mockito.never()).pushMessage(eq("slack"), anyString());
            assertThat(variables.nodeOutput("notify")).isNull();
        }
    }

    @Test void cancellationExceptionFromRouterIsNotSwallowed() {
        when(channelMessageRouter.pushMessage(anyString(), anyString()))
                .thenThrow(new com.easyshell.server.workflow.engine.NodeCancelledException("cancelled"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor.execute(context(
                node("done", List.of("telegram", "slack"), Map.of()), new VariableStore())))
                .isInstanceOf(com.easyshell.server.workflow.engine.NodeCancelledException.class);
        verify(channelMessageRouter, org.mockito.Mockito.never()).pushMessage(eq("slack"), anyString());
    }

    @Test void alreadyCancelledDoesNotRenderOrSend() {
        var ctx = context(node("${nodes.unavailable.output}", List.of("telegram"), Map.of()), new VariableStore());
        ctx.cancelled().set(true);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor.execute(ctx))
                .isInstanceOf(com.easyshell.server.workflow.engine.NodeCancelledException.class);
        org.mockito.Mockito.verifyNoInteractions(channelMessageRouter);
    }

    @Test void cancellationDuringLastChannelDoesNotPublishSuccessOutput() {
        var variables = new VariableStore();
        var ctx = context(node("done", List.of("telegram"), Map.of()), variables);
        when(channelMessageRouter.pushMessage(eq("telegram"), anyString())).thenAnswer(call -> {
            ctx.nodeCancelled().set(true);
            return PushOutcome.DELIVERED;
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor.execute(ctx))
                .isInstanceOf(com.easyshell.server.workflow.engine.NodeCancelledException.class);
        verify(channelMessageRouter).pushMessage(eq("telegram"), anyString());
        assertThat(variables.nodeOutput("notify")).isNull();
    }

    private NodeContext context(WorkflowNode node, VariableStore variables) {
        WorkflowRun run = new WorkflowRun();
        run.setId("wfr_notify");
        run.setWorkflowId(1L);
        run.setVersionId(1L);
        run.setVersionNo(1);
        run.setStatus("running");
        run.setStartedBy(42L);
        WorkflowNodeRun nodeRun = new WorkflowNodeRun();
        nodeRun.setId("wnr_notify");
        nodeRun.setRunId(run.getId());
        nodeRun.setNodeKey("notify");
        nodeRun.setNodeType("notify");
        nodeRun.setAttempt(1);
        nodeRun.setStatus("running");
        WorkflowDefinition def = new WorkflowDefinition();
        def.setNodes(List.of(node));
        return new NodeContext(run, nodeRun, node, def, variables,
                java.util.concurrent.Executors.newFixedThreadPool(1), new AtomicBoolean(),
                new AtomicBoolean(), false, event -> {
        }, variables);
    }

    @Test
    @DisplayName("渠道未启用（enabled=false）：delivered 为空 + skipped 带原因码，不谎报已交付")
    void disabledChannel_isReportedAsSkipped_notDelivered() {
        when(channelMessageRouter.pushMessage(anyString(), anyString()))
                .thenReturn(PushOutcome.CHANNEL_NOT_RUNNING);

        VariableStore variables = new VariableStore();
        NodeOutcome outcome = executor.execute(context(node("done: {{FINAL}}",
                List.of("dingtalk"), Map.of("parameters", Map.of("FINAL", "PASS-42"))), variables));

        assertThat(outcome).isEqualTo(NodeOutcome.SUCCEEDED);
        Map<String, Object> output = outputOf(variables);
        // A message that was never sent must not appear in delivered.
        assertThat(output.get("delivered")).isEqualTo(List.of());
        assertThat(output.get("failed")).isEqualTo(List.of());
        assertThat(output.get("skipped")).isEqualTo(
                List.of(Map.of("channel", "dingtalk", "reason", "channel_not_running")));
    }

    @Test
    @DisplayName("渠道未注册 / 无推送目标：同样进 skipped，原因码可区分")
    void unknownAndTargetlessChannels_areSkippedWithDistinctReasons() {
        when(channelMessageRouter.pushMessage(eq("typo-channel"), anyString()))
                .thenReturn(PushOutcome.CHANNEL_UNKNOWN);
        when(channelMessageRouter.pushMessage(eq("telegram"), anyString()))
                .thenReturn(PushOutcome.NO_TARGETS);

        VariableStore variables = new VariableStore();
        executor.execute(context(node("done", List.of("typo-channel", "telegram"), Map.of()), variables));

        Map<String, Object> output = outputOf(variables);
        assertThat(output.get("delivered")).isEqualTo(List.of());
        @SuppressWarnings("unchecked")
        List<Map<String, String>> skipped = (List<Map<String, String>>) (List<?>) output.get("skipped");
        assertThat(skipped).containsExactly(
                Map.of("channel", "typo-channel", "reason", "channel_unknown"),
                Map.of("channel", "telegram", "reason", "no_targets"));
    }

    @Test
    @DisplayName("推送已尝试但全部目标失败：进 failed，不进 delivered")
    void pushFailed_isReportedAsFailed() {
        when(channelMessageRouter.pushMessage(anyString(), anyString()))
                .thenReturn(PushOutcome.PUSH_FAILED);

        VariableStore variables = new VariableStore();
        executor.execute(context(node("done", List.of("slack"), Map.of()), variables));

        Map<String, Object> output = outputOf(variables);
        assertThat(output.get("delivered")).isEqualTo(List.of());
        assertThat(output.get("failed")).isEqualTo(List.of("slack"));
        assertThat(output.get("skipped")).isEqualTo(List.of());
    }

    @Test
    @DisplayName("pushMessage 抛异常：未知结果单独记录")
    void thrownPush_isReportedAsUnknown() {
        when(channelMessageRouter.pushMessage(anyString(), anyString()))
                .thenThrow(new IllegalStateException("boom"));

        VariableStore variables = new VariableStore();
        NodeOutcome outcome = executor.execute(context(node("done", List.of("slack"), Map.of()), variables));

        assertThat(outcome).isEqualTo(NodeOutcome.SUCCEEDED);
        assertThat(outputOf(variables).get("failed")).isEqualTo(List.of());
        assertThat(outputOf(variables).get("unknown")).isEqualTo(List.of("slack"));
    }

    @Test
    @DisplayName("推送结果缺失（null）：记为未知")
    void nullOutcome_isReportedAsUnknown() {
        when(channelMessageRouter.pushMessage(anyString(), anyString())).thenReturn(null);

        VariableStore variables = new VariableStore();
        executor.execute(context(node("done", List.of("dingtalk"), Map.of()), variables));

        Map<String, Object> output = outputOf(variables);
        assertThat(output.get("delivered")).isEqualTo(List.of());
        assertThat(output.get("failed")).isEqualTo(List.of());
        assertThat(output.get("unknown")).isEqualTo(List.of("dingtalk"));
    }

    @Test
    @DisplayName("渠道可用：正常进 delivered（回归：不改成功路径）")
    void deliveredChannel_isReportedAsDelivered() {
        when(channelMessageRouter.pushMessage(anyString(), anyString()))
                .thenReturn(PushOutcome.DELIVERED);

        VariableStore variables = new VariableStore();
        executor.execute(context(node("done", List.of("telegram"), Map.of()), variables));

        Map<String, Object> output = outputOf(variables);
        assertThat(output.get("delivered")).isEqualTo(List.of("telegram"));
        assertThat(output.get("failed")).isEqualTo(List.of());
        assertThat(output.get("skipped")).isEqualTo(List.of());
    }

    @Test
    @DisplayName("出站脱敏：模板渲染出的 token=... 在推送前已被掩码（出口 17 不削弱）")
    void sensitiveContent_isMaskedBeforePush() {
        when(channelMessageRouter.pushMessage(anyString(), anyString()))
                .thenReturn(PushOutcome.DELIVERED);

        VariableStore variables = new VariableStore();
        executor.execute(context(node("deploy token=sk-abcdefghijklmnopqrstuvwxyz012345",
                List.of("dingtalk"), Map.of()), variables));

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(channelMessageRouter).pushMessage(anyString(), content.capture());
        assertThat(content.getValue()).contains("***");
        assertThat(content.getValue()).doesNotContain("sk-abcdefghijklmnopqrstuvwxyz012345");
    }

    @Test
    @DisplayName("level 前缀仍拼在最前面（脱敏之后、推送之前）")
    void levelPrefixIsPrepended() {
        when(channelMessageRouter.pushMessage(anyString(), anyString()))
                .thenReturn(PushOutcome.DELIVERED);

        VariableStore variables = new VariableStore();
        executor.execute(context(node("disk almost full", List.of("dingtalk"),
                Map.of("level", "warning")), variables));

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(channelMessageRouter).pushMessage(anyString(), content.capture());
        assertThat(content.getValue()).isEqualTo("[warning] disk almost full");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private static Map<String, Object> outputOf(VariableStore variables) {
        Object value = variables.nodeOutput("notify").value();
        return value instanceof Map<?, ?> m ? cast(m) : Map.of();
    }
}
