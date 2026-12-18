package com.easyshell.server.ai.channel;

import org.springframework.web.reactive.function.client.WebClient;

import java.net.URI;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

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
    default boolean isRunning() {
        return activeTransport() != null;
    }

    /** Whether the active adapter uses application-bot targets as well as its optional webhook. */
    default boolean isStreamMode() {
        Transport transport = activeTransport();
        return transport != null && transport.settings.streamMode();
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

    default PushOutcome pushMessageWithOutcome(String targetId, String message) {
        Transport transport = activeTransport();
        if (transport == null) return PushOutcome.CHANNEL_NOT_RUNNING;
        return transport.send(targetId, message, transport.http);
    }

    Transport activeTransport();

    /** A revision belongs to one activation, even when a restart reuses identical settings. */
    abstract class Transport {
        final String revision = UUID.randomUUID().toString();
        final ChannelMessageRouter.Settings settings;
        final WebClient http;
        final WebClient reviewedHttp;
        private final BotChannelService owner;

        Transport(BotChannelService owner, ChannelMessageRouter.Settings settings, WebClient client) {
            this.owner = owner;
            this.settings = settings;
            http = ChannelHttp.forGeneration(client, this::current);
            // Recheck at subscription, including after token acquisition and before each recipient.
            reviewedHttp = ChannelHttp.forGeneration(client, this::reviewable);
        }

        final boolean current() {
            return owner.activeTransport() == this && !Thread.currentThread().isInterrupted();
        }

        final boolean reviewable() {
            return current() && settings.isCurrent() && current();
        }

        abstract boolean accepts(String target);
        abstract boolean fits(String target, String message);
        abstract PushOutcome send(String target, String message, WebClient client);
    }

    abstract class Webhook extends Transport {
        private final URI url;

        Webhook(BotChannelService owner, ChannelMessageRouter.Settings settings, String url) {
            super(owner, settings, ChannelHttp.create());
            this.url = ChannelHttp.webhookUri(url);
        }

        @Override boolean accepts(String target) {
            return "webhook".equals(target) && url != null;
        }

        @Override boolean fits(String target, String message) {
            return message.equals(bounded(message));
        }

        @Override PushOutcome send(String target, String message, WebClient client) {
            if (!"webhook".equals(target)) return PushOutcome.INVALID_TARGET;
            if (message == null || message.isBlank()) return PushOutcome.INVALID_MESSAGE;
            if (url == null) return PushOutcome.NOT_CONFIGURED;
            var request = client.post().uri(url).bodyValue(payload(bounded(message)));
            return ChannelHttp.deliver(request, response -> response.outcome(this::receipt));
        }

        abstract String bounded(String message);
        abstract Object payload(String text);
        abstract PushOutcome receipt(ChannelHttp.Response response);
    }

    /** Coalesce token loads within one generation without holding the monitor during HTTP. */
    abstract class AppTransport extends Transport {
        final URI webhook;
        final String secret;
        private CompletableFuture<String> loading;
        private String accessToken;
        private long expiresAt;

        AppTransport(BotChannelService owner, ChannelMessageRouter.Settings settings, WebClient client, URI webhook) {
            super(owner, settings, client);
            this.webhook = webhook;
            this.secret = settings.secret("secret");
        }

        final String token(WebClient client) {
            if (!current()) return null;
            CompletableFuture<String> pending;
            long now = System.currentTimeMillis();
            synchronized (this) {
                if (accessToken != null && expiresAt > now + 300_000) return accessToken;
                pending = loading;
                if (pending == null) loading = new CompletableFuture<>();
            }
            if (pending != null) return pending.join();
            Token response = null;
            try {
                response = requestToken(client);
                return response == null ? null : response.value;
            } finally {
                synchronized (this) {
                    accessToken = response == null ? null : response.value;
                    expiresAt = response == null ? 0 : now + response.seconds * 1000;
                    loading.complete(accessToken);
                    loading = null;
                }
            }
        }

        record Token(String value, long seconds) {}
        abstract Token requestToken(WebClient client);
    }
}
