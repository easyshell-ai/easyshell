package com.easyshell.server.ai.channel;

/** 主动推送结果。平台确认接收不代表收件人已读。 */
public enum PushOutcome {

    /** 平台确认接收；渠道聚合保留「至少一个目标接收」的旧语义。 */
    DELIVERED,

    /** 渠道标识不在已注册的 {@link BotChannelService} 里（拼错 / M1 未实现） */
    CHANNEL_UNKNOWN,

    /** 渠道已注册但未启用或未启动（{@code ai.channel.*.enabled=false}） */
    CHANNEL_NOT_RUNNING,

    /** 渠道在运行，但配置里解析不出任何推送目标（如 telegram 未配 allowed-chat-ids） */
    NO_TARGETS,

    INVALID_TARGET,
    NOT_CONFIGURED,
    INVALID_MESSAGE,
    AUTH_UNAVAILABLE,

    /** 平台明确拒绝了发送。 */
    PUSH_FAILED,

    /** Transport may have sent; never automatically retry. */
    UNKNOWN;

    public boolean attempted() {
        return this == DELIVERED || this == PUSH_FAILED || this == UNKNOWN;
    }

    /** output_json 里对外的稳定原因码（小写蛇形） */
    public String code() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
