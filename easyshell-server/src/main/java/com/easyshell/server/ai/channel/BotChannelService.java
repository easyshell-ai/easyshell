package com.easyshell.server.ai.channel;

/**
 * Bot channel service interface, implemented by channels such as Telegram, Discord, and DingTalk.
 */
public interface BotChannelService {

    /**
     * Channel identifier, such as "telegram", "discord", or "dingtalk".
     */
    String getChannelKey();

    /**
     * Start the bot, for example by connecting or registering a webhook.
     */
    void start();

    /**
     * Stop the bot.
     */
    void stop();

    /**
     * Return whether the bot is currently running.
     */
    boolean isRunning();

    /** Whether the active adapter uses application-bot targets as well as its optional webhook. */
    default boolean isStreamMode() {
        return false;
    }

    /**
     * Push a message to a specified destination (chat ID, channel ID, or webhook) for noninteractive use such as scheduled notifications.
     *
     * @param targetId the channel's chat ID, channel ID, app bot destination, or "webhook"
     * @param message the message contents
     * @return whether the message was sent successfully
     */
    default boolean pushMessage(String targetId, String message) {
        return pushMessageWithOutcome(targetId, message) == PushOutcome.DELIVERED;
    }

    PushOutcome pushMessageWithOutcome(String targetId, String message);
}
