package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Lazy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

@Slf4j
@Component
public class NotificationTool {

    private static final List<String> CHANNELS =
            List.of("telegram", "discord", "dingtalk", "slack", "feishu", "wechat-work");

    private final ChannelMessageRouter channelMessageRouter;
    @org.springframework.beans.factory.annotation.Autowired private com.easyshell.server.security.LiteUserAccess users;
    @org.springframework.beans.factory.annotation.Autowired private com.easyshell.server.ai.security.SensitiveDataFilter filter;
    private Long actor;

    public NotificationTool forUser(Long actor,String ip) {
        var bound=new NotificationTool(channelMessageRouter);bound.users=users;bound.filter=filter;bound.actor=actor;return bound;
    }

    public NotificationTool(@Lazy ChannelMessageRouter channelMessageRouter) {
        this.channelMessageRouter = channelMessageRouter;
    }

    @Tool(description = "发送通知消息到配置的 Bot 渠道（Telegram、Discord、Slack、钉钉、飞书、企业微信）。")
    public String sendNotification(
            @ToolParam(description = "通知消息内容") String message,
            @ToolParam(description = "渠道名称：telegram/discord/dingtalk/slack/feishu/wechat-work（兼容 wecom）。为空则发送到所有已启用的渠道") String channelName,
            @ToolParam(description = "消息类型：info/warning/error/success，影响消息前缀样式，默认 info") String messageType) {
        try {
            users.requireActive(actor);
            if (message == null || message.isBlank()) {
                return "通知消息内容不能为空";
            }

            // Format message with type prefix
            String effectiveType = messageType != null ? messageType.strip().toLowerCase(Locale.ROOT) : "info";
            String prefix = switch (effectiveType) {
                case "warning" -> "⚠️ 警告：";
                case "error" -> "❌ 错误：";
                case "success" -> "✅ 成功：";
                default -> "ℹ️ 通知：";
            };
            String formattedMessage = prefix + filter.filter(message);

            String requested = ChannelMessageRouter.normalizeChannelKey(channelName);
            if (!requested.isEmpty() && !CHANNELS.contains(requested)) return "未尝试发送：未知通知渠道";
            List<String> results = new ArrayList<>();
            for (String channel : requested.isEmpty() ? CHANNELS : List.of(requested)) {
                users.requireActive(actor);
                try {
                    results.add(describe(channel, channelMessageRouter.pushMessageDetailed(channel, formattedMessage)));
                } catch (RuntimeException failure) {
                    log.warn("Notification tool could not obtain a receipt for {}", channel);
                    results.add(channel + "：" + describe(PushOutcome.UNKNOWN));
                }
            }
            return String.join("\n", results);
        } catch (Exception e) {
            log.warn("Notification tool could not complete ({})", e.getClass().getSimpleName());
            return "发送通知失败或未完成；如果已有渠道开始发送，请先核对结果。";
        }
    }

    private static String describe(String channel, ChannelMessageRouter.PushReceipt receipt) {
        if (receipt == null) return channel + "：" + describe(PushOutcome.UNKNOWN);
        String summary = receipt.partial() ? "部分目标已被平台接收" : describe(receipt.outcome());
        String details = receipt.targets().entrySet().stream()
                .map(target -> target.getKey() + "=" + describe(target.getValue()))
                .collect(Collectors.joining("，"));
        return channel + "：" + summary + (details.isEmpty() ? "" : "（" + details + "）");
    }

    private static String describe(PushOutcome outcome) {
        return switch (outcome) {
            case DELIVERED -> "已发送，平台确认接收";
            case PUSH_FAILED -> "发送失败，平台明确拒绝";
            case UNKNOWN -> "发送结果未知";
            case CHANNEL_UNKNOWN -> "未尝试发送：未知渠道";
            case CHANNEL_NOT_RUNNING -> "未尝试发送：渠道未运行";
            case NO_TARGETS -> "未尝试发送：没有有效目标";
            case INVALID_TARGET -> "未尝试发送：目标格式不正确";
            case NOT_CONFIGURED -> "未尝试发送：渠道配置无效或缺失";
            case INVALID_MESSAGE -> "未尝试发送：消息无效";
            case AUTH_UNAVAILABLE -> "未尝试发送：未能取得平台访问凭证";
        };
    }

    @Tool(description = "列出所有可用的通知渠道及其状态。")
    public String listChannels() {
        try {
            users.requireActive(actor);
            StringBuilder sb = new StringBuilder("可用通知渠道：\n\n");

            for (String channel : CHANNELS) {
                String enabled = channelMessageRouter.getConfigValue("ai.channel." + channel + ".enabled");
                boolean isEnabled = "true".equals(enabled);
                sb.append("- **").append(channel).append("**: ")
                        .append(isEnabled ? "✅ 已启用" : "❌ 未启用")
                        .append("\n");
            }

            return sb.toString();
        } catch (Exception e) {
            return "查询渠道列表失败：" + e.getMessage();
        }
    }
}
