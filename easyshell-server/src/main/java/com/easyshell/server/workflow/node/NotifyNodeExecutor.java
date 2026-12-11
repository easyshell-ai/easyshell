package com.easyshell.server.workflow.node;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.workflow.engine.NodeContext;
import com.easyshell.server.workflow.engine.NodeExecutor;
import com.easyshell.server.workflow.engine.NodeFailedException;
import com.easyshell.server.workflow.engine.NodeOutcome;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.graph.ValidationIssue;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Execute a notification node using {@link ChannelMessageRouter#pushMessage} (§3.1).
 *
 * <p>Every outbound message must pass through {@link SensitiveDataFilter}, which
 * masks sensitive content as {@code ***} (§6.7.3, output 17).</p>
 *
 * <p>The result separates {@code delivered}, {@code failed}, {@code skipped}
 * entries with reasons, and {@code unknown} (P-3). The router can warn without
 * throwing if a channel is unregistered, disabled, or has no destination.
 * Only {@link PushOutcome#DELIVERED} counts as delivery; an unsuccessful
 * notification does not change the workflow's overall result.</p>
 */
@Slf4j
@Component
public class NotifyNodeExecutor implements NodeExecutor {

    private final ChannelMessageRouter channelMessageRouter;
    private final ExpressionEvaluator expressionEvaluator;
    private final SensitiveDataFilter sensitiveDataFilter;

    public NotifyNodeExecutor(ChannelMessageRouter channelMessageRouter,
                              ExpressionEvaluator expressionEvaluator,
                              SensitiveDataFilter sensitiveDataFilter) {
        this.channelMessageRouter = channelMessageRouter;
        this.expressionEvaluator = expressionEvaluator;
        this.sensitiveDataFilter = sensitiveDataFilter;
    }

    @Override
    public NodeType supports() {
        return NodeType.NOTIFY;
    }

    @Override
    public void validate(WorkflowNode node, WorkflowDefinition def, ValidationIssue.Sink issues) {
        List<Object> channels = node.configList("channels");
        if (channels == null || channels.isEmpty()) {
            issues.error("NODE_CONFIG_INVALID", "notify 节点缺少 channels", node.getKey());
        } else if (channels.size() > 6) {
            issues.error("NODE_CONFIG_INVALID", "notify 节点 channels 最多 6 个", node.getKey());
        }
        if (node.configString("messageTemplate") == null || node.configString("messageTemplate").isBlank()) {
            issues.error("NODE_CONFIG_INVALID", "notify 节点缺少 messageTemplate", node.getKey());
        }
    }

    @Override
    public NodeOutcome execute(NodeContext ctx) {
        checkCancelled(ctx);
        WorkflowNode node = ctx.node();
        List<Object> channels = node.configList("channels");
        if (channels == null || channels.isEmpty()) {
            throw new NodeFailedException("NODE_CONFIG_INVALID", "notify 节点缺少 channels");
        }
        String template = node.configString("messageTemplate");
        if (template == null || template.isBlank()) {
            throw new NodeFailedException("NODE_CONFIG_INVALID", "notify 节点缺少 messageTemplate");
        }
        // Resolve ${path} expressions and {{NAME}} placeholders. Optional parameters can contain expressions or literals.
        String rendered = expressionEvaluator.renderTemplate(template,
                stringMap(node.getConfig() == null ? null : node.getConfig().get("parameters")),
                ctx.resolver(), ctx.variables()::addWarning);
        // Redact sensitive values before sending the notification (output 17).
        String content = sensitiveDataFilter.filter(rendered);
        String level = node.configString("level", "info");
        if (!"info".equals(level)) {
            content = "[" + level + "] " + content;
        }

        List<String> delivered = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        // Report channels that are unregistered, disabled, or lack a destination as skipped, never as delivered (P-3).
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (String channelKey : channels.stream().map(String::valueOf)
                .map(ChannelMessageRouter::normalizeChannelKey).distinct().toList()) {
            checkCancelled(ctx);
            PushOutcome outcome;
            try {
                outcome = channelMessageRouter.pushMessage(channelKey, content);
            } catch (com.easyshell.server.workflow.engine.NodeCancelledException cancelled) {
                throw cancelled;
            } catch (Exception e) {
                log.warn("notify 未能确定推送结果: {}", e.getClass().getSimpleName());
                unknown.add(channelKey);
                continue;
            }
            // A missing result provides no evidence that the platform received the message.
            switch (outcome == null ? PushOutcome.UNKNOWN : outcome) {
                case DELIVERED -> delivered.add(channelKey);
                case UNKNOWN -> unknown.add(channelKey);
                case PUSH_FAILED -> {
                    log.warn("notify 推送失败: channel={}（全部目标均未接收）", channelKey);
                    failed.add(channelKey);
                }
                default -> {
                    String channelLabel = channelKey.matches("[a-z0-9][a-z0-9._-]{0,31}") ? channelKey : "unknown";
                    log.warn("notify 渠道不可用，未发送: channel={} reason={}", channelLabel, outcome.code());
                    skipped.add(Map.of("channel", channelLabel, "reason", outcome.code()));
                }
            }
        }
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("delivered", delivered);
        output.put("failed", failed);
        if (!unknown.isEmpty()) output.put("unknown", unknown);
        output.put("skipped", skipped);
        checkCancelled(ctx);
        ctx.variables().putNodeOutput(node.getKey(), node.getOutputVar(), output);
        return NodeOutcome.SUCCEEDED;
    }

    private void checkCancelled(NodeContext ctx) {
        if (ctx.isCancelled()) throw new com.easyshell.server.workflow.engine.NodeCancelledException("通知已取消，停止后续发送");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> stringMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        map.forEach((key, item) -> result.put(String.valueOf(key), item == null ? null : String.valueOf(item)));
        return result;
    }
}
