package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.NotificationDeliveries;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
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

import java.time.Instant;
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
        if (!authorized(run, invocation)) return denied(run);
        String channel = ChannelMessageRouter.normalizeChannelKey(channelName);
        if (!NotificationDeliveries.CHANNELS.contains(channel)) return reject("NOTIFICATION_INVALID_CHANNEL");
        if (message == null || message.isBlank() || message.length() > 4096) return reject("NOTIFICATION_INVALID_MESSAGE");
        String type = messageType == null ? "info" : messageType.strip().toLowerCase(Locale.ROOT);
        if (!TYPES.contains(type)) return reject("NOTIFICATION_INVALID_TYPE");
        String body;
        String revision;
        Instant deadline;
        Map<String, Object> intent;
        try {
            users.requireActive(context.userId());
            body = type.toUpperCase(Locale.ROOT) + ": " + filter.filter(message);
            if (body.length() > 4096 || !body.equals(filter.filter(body)) || !router.canDeliverExactly(channel, body)) {
                return reject("NOTIFICATION_INVALID_MESSAGE");
            }
            revision = router.destinationRevision(channel);
            if (revision == null) return reject("NOTIFICATION_DESTINATION_UNAVAILABLE");
            deadline = gate.newConfirmationDeadline();
            intent = Map.of("action", "SEND_NOTIFICATION", "target", channel,
                    "notificationMessage", body, "risk", "EXTERNAL_DELIVERY", "expiresAt", deadline.toString());
            if (!intent.equals(filter.filterJson(intent))) return reject("NOTIFICATION_INVALID_MESSAGE");
        } catch (RuntimeException unavailable) {
            return denied(run);
        }
        return gate.requestUntil(run, context.userId(), intent, channel, Map.of(), deadline, () -> {
            if (!authorized(run, invocation)) return denied(run);
            return deliver(invocation.id(), body, channel, revision);
        });
    }

    private String deliver(String id, String body, String channel, String revision) {
        NotificationDeliveries.Receipt receipt;
        try {
            receipt = deliveries.submitReviewed(context.userId(), id, body, channel, revision);
        } catch (BusinessException failure) {
            String code = failure.getErrorCode();
            if ("NOTIFICATION_DESTINATION_CHANGED".equals(code) || "NOTIFICATION_MESSAGE_CHANGED".equals(code)
                    || "NOTIFICATION_INVALID_REQUEST".equals(code) || "NOTIFICATION_INVALID_CHANNEL".equals(code)
                    || "NOTIFICATION_KEY_INVALID".equals(code)) return reject(code);
            return uncertain();
        } catch (RuntimeException lostAcknowledgement) {
            return uncertain();
        }
        if (receipt == null || receipt.channels() == null || receipt.channels().size() != 1) return uncertain();
        var result = receipt.channels().get(0);
        if (result == null || !channel.equals(result.channel())) return uncertain();
        var push = new ChannelMessageRouter.PushReceipt(result.outcome(), result.targets());
        if (!push.consistent() || push.partial() != result.partial()) return uncertain();
        for (int i = 1; i <= result.targets().size(); i++) {
            if (!result.targets().containsKey("target-" + i)) return uncertain();
        }

        // A channel can aggregate to DELIVERED even when another target has an unknown outcome.
        Status status = switch (result.outcome()) {
            case DELIVERED -> result.partial() ? Status.UNKNOWN : Status.SUCCEEDED;
            case UNKNOWN -> Status.UNKNOWN;
            case PUSH_FAILED -> Status.FAILED;
            case CHANNEL_UNKNOWN, CHANNEL_NOT_RUNNING, NO_TARGETS, INVALID_TARGET, NOT_CONFIGURED,
                    INVALID_MESSAGE, AUTH_UNAVAILABLE -> Status.REJECTED;
        };
        String code = result.partial() ? "NOTIFICATION_PARTIAL" : result.outcome() == PushOutcome.UNKNOWN
                ? "NOTIFICATION_DELIVERY_UNCERTAIN" : "NOTIFICATION_" + result.outcome().name();
        ServerToolInvocation.report(status, code);
        try {
            return json.writeValueAsString(receipt);
        } catch (Exception encodingFailure) {
            return code;
        }
    }

    private static String denied(OrchestrationRun run) {
        if (run != null && run.isCancelled()) {
            ServerToolInvocation.report(Status.CANCELLED, "NOTIFICATION_CANCELLED");
            return "NOTIFICATION_CANCELLED";
        }
        return reject("NOTIFICATION_DENIED");
    }

    private static String reject(String code) {
        ServerToolInvocation.report(Status.REJECTED, code);
        return code;
    }

    private static String uncertain() {
        ServerToolInvocation.report(Status.UNKNOWN, "NOTIFICATION_DELIVERY_UNCERTAIN");
        return "NOTIFICATION_DELIVERY_UNCERTAIN";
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
