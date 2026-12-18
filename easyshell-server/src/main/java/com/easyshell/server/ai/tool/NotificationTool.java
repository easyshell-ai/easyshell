package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.NotificationDeliveries;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** A tool binding permits a proposal, never an outbound delivery. */
@Component
public class NotificationTool {
    private static final Set<String> TYPES = Set.of("info", "warning", "error", "success");
    private final ChannelMessageRouter router;
    private final NotificationDeliveries deliveries;
    private final LiteUserAccess users;
    private final SensitiveDataFilter filter;
    private final PlatformOperationGate gate;
    private final ObjectMapper json;
    private final AiToolContext context;

    @Autowired
    public NotificationTool(@Lazy ChannelMessageRouter router, @Lazy NotificationDeliveries deliveries,
                            LiteUserAccess users, SensitiveDataFilter filter, PlatformOperationGate gate, ObjectMapper json) {
        this(router, deliveries, users, filter, gate, json, null);
    }

    private NotificationTool(ChannelMessageRouter router, NotificationDeliveries deliveries, LiteUserAccess users,
                             SensitiveDataFilter filter, PlatformOperationGate gate, ObjectMapper json, AiToolContext context) {
        this.router = router;
        this.deliveries = deliveries;
        this.users = users;
        this.filter = filter;
        this.gate = gate;
        this.json = json;
        this.context = context;
    }

    public NotificationTool forContext(AiToolContext context) {
        return new NotificationTool(router, deliveries, users, filter, gate, json, context);
    }

    private boolean authorized(OrchestrationRun run, ServerToolInvocation.Identity invocation) {
        return context != null && context.scope() instanceof AiToolContext.Global
                && context.executionMode() == ChatExecutionMode.BUILD && run != null && !run.isDelegated()
                && !run.isCancelled() && run.hasEventEmitter() && run.matchesInteractiveToolContext(context)
                && invocation != null && context.equals(invocation.context()) && "sendNotification".equals(invocation.toolName());
    }

    @Tool(description = "Propose one external notification. A user must confirm the exact channel and message each time.")
    public String sendNotification(@ToolParam(description = "Message body") String message,
                                   @ToolParam(description = "One of telegram, discord, dingtalk, slack, feishu, wechat-work") String channelName,
                                   @ToolParam(description = "info, warning, error or success") String messageType) {
        var run = OrchestrationRun.current();
        var invocation = ServerToolInvocation.current();
        if (!authorized(run, invocation)) return "NOTIFICATION_DENIED";
        String channel = ChannelMessageRouter.normalizeChannelKey(channelName);
        if (!NotificationDeliveries.CHANNELS.contains(channel)) return "NOTIFICATION_INVALID_CHANNEL";
        if (message == null || message.isBlank() || message.length() > 4096) return "NOTIFICATION_INVALID_MESSAGE";
        String type = messageType == null ? "info" : messageType.strip().toLowerCase(Locale.ROOT);
        if (!TYPES.contains(type)) return "NOTIFICATION_INVALID_TYPE";
        try {
            users.requireActive(context.userId());
            String body = type.toUpperCase(Locale.ROOT) + ": " + filter.filter(message);
            if (body.length() > 4096 || !body.equals(filter.filter(body)) || !router.canDeliverExactly(channel, body)) {
                return "NOTIFICATION_INVALID_MESSAGE";
            }
            String revision = router.destinationRevision(channel);
            if (revision == null) return "NOTIFICATION_DESTINATION_UNAVAILABLE";
            var deadline = gate.newConfirmationDeadline();
            var intent = Map.<String, Object>of("action", "SEND_NOTIFICATION", "target", channel,
                    "notificationMessage", body, "risk", "EXTERNAL_DELIVERY", "expiresAt", deadline.toString());
            if (!intent.equals(filter.filterJson(intent))) return "NOTIFICATION_INVALID_MESSAGE";
            return gate.requestUntil(run, context.userId(), intent, channel, Map.of(), deadline, () -> {
                if (!authorized(run, invocation)) return "NOTIFICATION_DENIED";
                try {
                    var receipt = deliveries.submitReviewed(context.userId(), invocation.id(), body, channel, revision);
                    return json.writeValueAsString(receipt);
                } catch (BusinessException failure) {
                    return failure.getErrorCode() == null ? "NOTIFICATION_DELIVERY_UNCERTAIN" : failure.getErrorCode();
                } catch (Exception uncertain) {
                    return "NOTIFICATION_DELIVERY_UNCERTAIN";
                }
            });
        } catch (RuntimeException unavailable) {
            return "NOTIFICATION_DENIED";
        }
    }

    @Tool(description = "List configured notification channels and their enabled state.")
    public String listChannels() {
        try {
            users.requireActive(context.userId());
            return json.writeValueAsString(router.enabledChannels());
        } catch (Exception unavailable) {
            return "NOTIFICATION_CHANNELS_UNAVAILABLE";
        }
    }
}
