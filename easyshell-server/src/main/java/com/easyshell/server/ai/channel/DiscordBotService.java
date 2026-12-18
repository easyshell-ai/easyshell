package com.easyshell.server.ai.channel;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

@Slf4j
@Component
public class DiscordBotService implements BotChannelService {
    private static final String CONFIG = "ai.channel.discord.";
    private final ChannelMessageRouter router;
    private volatile Generation active;

    public DiscordBotService(@Lazy ChannelMessageRouter router) {
        this.router = router;
    }

    @Override
    public String getChannelKey() {
        return "discord";
    }

    @Override
    public synchronized void start() {
        stop();
        try {
            String token = router.decryptConfig(CONFIG + "bot-token");
            if (token == null || token.isBlank()) return;
            WebClient client = ChannelHttp.builder(Duration.ofSeconds(40))
                    .baseUrl("https://discord.com/api/v10")
                    .defaultHeader("Authorization", "Bot " + token)
                    .defaultHeader("Content-Type", "application/json").build();
            Generation generation = activate(token, client, ChannelExecutors.messageExecutor("discord-msg-handler"));
            generation.poller.submit(generation::pollLoop);
        } catch (RuntimeException failed) {
            stop();
            log.warn("Discord bot startup failed");
        }
    }

    synchronized Generation activate(String token, WebClient client, ExecutorService workers) {
        stop();
        active = new Generation(token, client, workers);
        return active;
    }

    @Override
    public synchronized void stop() {
        Generation previous = active;
        active = null;
        if (previous != null) {
            previous.stopped.tryEmitEmpty();
            previous.poller.shutdownNow();
            previous.workers.shutdownNow();
        }
    }

    @Override
    public boolean isRunning() {
        return active != null;
    }

    @Override
    public PushOutcome pushMessageWithOutcome(String channelId, String message) {
        Generation generation = active;
        if (generation == null) return PushOutcome.CHANNEL_NOT_RUNNING;
        return generation.send(channelId, () -> message);
    }

    private Set<String> allowedChannels() {
        String ids = router.getConfigValue(CONFIG + "allowed-channel-ids");
        if (ids == null || ids.isBlank()) return Set.of();
        return Arrays.stream(ids.split(",")).map(String::strip).filter(DiscordBotService::snowflake)
                .collect(Collectors.toUnmodifiableSet());
    }

    private static boolean snowflake(String id) {
        return id != null && id.matches("[1-9][0-9]{0,19}");
    }

    private static boolean newer(String id, String previous) {
        return id.length() != previous.length() ? id.length() > previous.length() : id.compareTo(previous) > 0;
    }

    final class Generation {
        private final String token;
        private final WebClient client;
        private final Sinks.Empty<Void> stopped = Sinks.empty();
        private final Set<String> allowed = allowedChannels();
        private final ExecutorService workers;
        private final ExecutorService poller = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "discord-polling");
            thread.setDaemon(true);
            return thread;
        });
        // Owned exclusively by this generation's polling thread.
        private final Map<String, String> cursors = new HashMap<>();

        Generation(String token, WebClient client, ExecutorService workers) {
            this.token = token;
            // Fence subscription as well as request construction, including notification callers outside the pool.
            this.client = client.mutate().filter((request, next) -> Mono.<ClientResponse>defer(() ->
                    current() ? next.exchange(request) : Mono.empty()).takeUntilOther(stopped.asMono())).build();
            this.workers = workers;
        }

        private boolean current() {
            return active == this && !Thread.currentThread().isInterrupted();
        }

        private boolean authorized(String channelId) {
            return current() && allowed.contains(channelId) && "true".equals(router.getConfigValue(CONFIG + "enabled"))
                    && token.equals(router.decryptConfig(CONFIG + "bot-token")) && allowedChannels().contains(channelId)
                    && current();
        }

        private void pollLoop() {
            while (current()) {
                for (String channel : allowed) {
                    if (!current()) return;
                    try {
                        poll(channel);
                    } catch (RuntimeException failed) {
                        if (current()) log.warn("Discord polling failed");
                    }
                }
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        void poll(String channelId) {
            if (!current() || !allowed.contains(channelId)) return;
            String after = cursors.get(channelId);
            var request = after == null
                    ? client.get().uri("/channels/{id}/messages?limit=1", channelId)
                    : client.get().uri("/channels/{id}/messages?after={cursor}&limit=50", channelId, after);
            var response = ChannelHttp.exchange(request);
            if (!current() || !response.successful()) return;
            JsonNode messages = response.json();
            if (!messages.isArray()) return;
            if (after == null) {
                // Only a successful initial read may establish a new channel's baseline.
                if (messages.isEmpty()) cursors.put(channelId, "0");
                else if (messages.size() == 1 && channelId.equals(messages.get(0).path("channel_id").textValue())) {
                    String id = messages.get(0).path("id").textValue();
                    if (snowflake(id)) cursors.put(channelId, id);
                }
                return;
            }
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (!current()) return;
                JsonNode message = messages.get(i);
                String id = message.path("id").textValue();
                if (!channelId.equals(message.path("channel_id").textValue()) || !snowflake(id)
                        || !newer(id, cursors.get(channelId))) continue;
                cursors.put(channelId, id);
                JsonNode author = message.path("author");
                String user = author.path("id").textValue();
                String text = message.path("content").textValue();
                JsonNode bot = author.path("bot");
                if (!snowflake(user) || text == null || text.isBlank() || message.has("guild_id")
                        || message.has("webhook_id") || (author.has("bot") && (!bot.isBoolean() || bot.booleanValue()))) continue;
                workers.execute(() -> handle(channelId, user, text));
            }
        }

        private boolean directMessage(String channelId, String user) {
            if (!authorized(channelId)) return false;
            var response = ChannelHttp.exchange(client.get().uri("/channels/{id}", channelId));
            if (!response.successful()) return false;
            JsonNode channel = response.json();
            JsonNode type = channel.path("type");
            JsonNode recipients = channel.path("recipients");
            return channelId.equals(channel.path("id").textValue()) && !channel.has("guild_id")
                    && type.isIntegralNumber() && type.canConvertToInt() && type.intValue() == 1
                    && recipients.isArray() && recipients.size() == 1
                    && user.equals(recipients.get(0).path("id").textValue()) && current();
        }

        private void handle(String channelId, String user, String text) {
            try {
                if (!directMessage(channelId, user) || !authorized(channelId)) return;
                var reply = router.routeMessage(getChannelKey(), text, channelId + ":" + user,
                        () -> directMessage(channelId, user) && authorized(channelId));
                if (reply != null && directMessage(channelId, user)) send(channelId, reply);
            } catch (RuntimeException failed) {
                log.warn("Discord message handling failed");
            }
        }

        private PushOutcome send(String channelId, BoundChannelChatService.Reply reply) {
            if (!snowflake(channelId)) return PushOutcome.INVALID_TARGET;
            if (!authorized(channelId)) return current() ? PushOutcome.INVALID_TARGET : PushOutcome.CHANNEL_NOT_RUNNING;
            String text = reply.authorizedText();
            if (!current()) return PushOutcome.CHANNEL_NOT_RUNNING;
            if (text == null || text.isBlank()) return PushOutcome.INVALID_MESSAGE;
            String truncated = ChannelHttp.truncateCharacters(text, 2000);
            var request = client.post().uri("/channels/{id}/messages", channelId).bodyValue(
                    Map.of("content", truncated, "allowed_mentions", Map.of("parse", List.of())));
            return ChannelHttp.exchange(request).outcome(response -> ChannelHttp.hasText(response.json().path("id"))
                    ? PushOutcome.DELIVERED : PushOutcome.UNKNOWN);
        }
    }
}
