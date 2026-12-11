package com.easyshell.server.ai.channel;

/** Result of an outbound push. Platform acknowledgment does not mean the recipient has read it. */
public enum PushOutcome {

    /** The platform acknowledged delivery. Channel aggregation retains the existing semantics: at least one destination accepted the message. */
    DELIVERED,

    /** No registered {@link BotChannelService} has this identifier (for example, a typo or a channel unavailable in M1). */
    CHANNEL_UNKNOWN,

    /** The channel is registered but disabled or not started ({@code ai.channel.*.enabled=false}). */
    CHANNEL_NOT_RUNNING,

    /** The channel is running but has no destination in its configuration, for example Telegram without allowed-chat-ids. */
    NO_TARGETS,

    INVALID_TARGET,
    NOT_CONFIGURED,
    INVALID_MESSAGE,
    AUTH_UNAVAILABLE,

    /** The platform explicitly declined delivery. */
    PUSH_FAILED,

    /** Transport may have sent; never automatically retry. */
    UNKNOWN;

    public boolean attempted() {
        return this == DELIVERED || this == PUSH_FAILED || this == UNKNOWN;
    }

    /** Stable external reason code in output_json, in lowercase snake case. */
    public String code() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
