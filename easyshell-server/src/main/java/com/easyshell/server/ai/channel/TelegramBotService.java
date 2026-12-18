package com.easyshell.server.ai.channel;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Sinks;

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

@Slf4j
@Component
public class TelegramBotService implements BotChannelService {
    private static final String CONFIG = "ai.channel.telegram.";
    private final ChannelMessageRouter router;
    private final ObjectReader json;
    private volatile Generation active;

    public TelegramBotService(@Lazy ChannelMessageRouter router, ObjectMapper objectMapper) {
        this.router = router;
        this.json = objectMapper.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Override
    public String getChannelKey() {
        return "telegram";
    }

    @Override
    public synchronized void start() {
        stop();
        try {
            var settings = router.settings(getChannelKey());
            String token = settings.secret("bot-token");
            if (token == null || token.isBlank()) return;
            WebClient client = ChannelHttp.builder(Duration.ofSeconds(40))
                    .baseUrl("https://api.telegram.org/bot" + token).build();
            Generation generation = activate(settings, token, client, ChannelExecutors.messageExecutor("telegram-msg-handler"));
            generation.poller.submit(generation::pollLoop);
        } catch (RuntimeException failed) {
            stop();
            log.warn("Telegram bot startup failed");
        }
    }

    synchronized Generation activate(String token, WebClient client, ExecutorService workers) {
        var settings = router.settings(getChannelKey());
        if (!token.equals(settings.secret("bot-token"))) throw new IllegalArgumentException("CHANNEL_TOKEN_CHANGED");
        return activate(settings, token, client, workers);
    }

    private Generation activate(ChannelMessageRouter.Settings settings, String token, WebClient client, ExecutorService workers) {
        stop();
        active = new Generation(settings, token, client, workers, Sinks.empty());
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
    public Transport activeTransport() {
        return active;
    }

    private Set<String> allowedChats() {
        String ids = router.getConfigValue(CONFIG + "allowed-chat-ids");
        if (ids == null || ids.isBlank()) return Set.of();
        return Arrays.stream(ids.split(",")).map(String::strip).filter(id -> !id.isEmpty())
                .map(TelegramBotService::target).collect(Collectors.toUnmodifiableSet());
    }

    private static String target(String id) {
        if (id.startsWith("@")) return id.toLowerCase(Locale.ROOT);
        try {
            return Long.toString(Long.parseLong(id));
        } catch (NumberFormatException invalid) {
            return "";
        }
    }

    private static boolean privateChat(JsonNode chat, long userId) {
        JsonNode id = chat.path("id");
        return "private".equals(chat.path("type").textValue()) && id.isIntegralNumber()
                && id.canConvertToLong() && id.longValue() == userId;
    }

    // Queued work keeps the client, audience and cursor of the poll that admitted it.
    final class Generation extends Transport {
        private static final int MAX_LENGTH = 4096;
        private final String token;
        private final Sinks.Empty<Void> stopped;
        private final Set<String> allowed;
        private final ExecutorService workers;
        private final ExecutorService poller = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "telegram-polling");
            thread.setDaemon(true);
            return thread;
        });
        private long offset;

        Generation(ChannelMessageRouter.Settings settings, String token, WebClient client, ExecutorService workers,
                   Sinks.Empty<Void> stopped) {
            super(TelegramBotService.this, settings, client.mutate().filter((request, next) ->
                    next.exchange(request).takeUntilOther(stopped.asMono())).build());
            this.token = token;
            this.allowed = Set.copyOf(settings.targets);
            this.stopped = stopped;
            this.workers = workers;
        }

        @Override boolean accepts(String chatId) {
            return chatId != null && chatId.matches("-?\\d+|@[a-zA-Z0-9_]+") && !target(chatId).isEmpty();
        }

        @Override boolean fits(String chatId, String message) {
            return message.length() <= MAX_LENGTH;
        }

        @Override PushOutcome send(String chatId, String message, WebClient client) {
            return send(chatId, () -> message, client);
        }

        private boolean authorized(String chatId) {
            return current() && allowed.contains(chatId) && "true".equals(router.getConfigValue(CONFIG + "enabled"))
                    && token.equals(router.decryptConfig(CONFIG + "bot-token")) && allowedChats().contains(chatId)
                    && current();
        }

        private void pollLoop() {
            while (current()) {
                try {
                    poll();
                } catch (Exception failed) {
                    if (!current()) return;
                    log.warn("Telegram polling failed");
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }

        void poll() throws IOException {
            if (!current()) return;
            String response = http.get().uri(uri -> uri.path("/getUpdates")
                            .queryParam("offset", offset).queryParam("timeout", 30).build())
                    .retrieve().bodyToMono(String.class).block(Duration.ofSeconds(45));
            if (!current() || response == null) return;
            JsonNode root = json.readValue(response);
            if (!root.path("ok").booleanValue() || !root.path("result").isArray()) return;
            for (JsonNode update : root.path("result")) {
                if (!current()) return;
                JsonNode id = update.path("update_id");
                if (!id.isIntegralNumber() || !id.canConvertToInt() || id.longValue() < offset) continue;
                offset = id.longValue() + 1;
                JsonNode message = update.path("message");
                // No verified link exists between a platform reply and a delivered report.
                if (message.has("reply_to_message") || message.has("external_reply") || message.has("quote")
                        || message.has("reply_to_story") || message.has("reply_to_checklist_task_id")) continue;
                JsonNode user = message.path("from").path("id");
                JsonNode bot = message.path("from").path("is_bot");
                if (!user.isIntegralNumber() || !user.canConvertToLong() || user.longValue() <= 0
                        || !bot.isBoolean() || bot.booleanValue() || message.has("sender_chat")
                        || !privateChat(message.path("chat"), user.longValue())) continue;
                long userId = user.longValue();
                String text = message.path("text").textValue();
                if (text != null && !text.isBlank() && allowed.contains(Long.toString(userId))) {
                    workers.execute(() -> handle(userId, text));
                }
            }
        }

        private boolean directMessage(long userId) {
            if (!authorized(Long.toString(userId))) return false;
            var response = ChannelHttp.exchange(http.get().uri("/getChat?chat_id={id}", userId));
            JsonNode body = response.json();
            return response.successful() && body.path("ok").booleanValue()
                    && privateChat(body.path("result"), userId) && current();
        }

        private void handle(long userId, String text) {
            try {
                String chatId = Long.toString(userId);
                if (!authorized(chatId)) return;
                var reply = router.routeMessage(getChannelKey(), text, chatId,
                        () -> directMessage(userId) && authorized(chatId));
                if (reply != null && directMessage(userId)) send(chatId, reply, http);
            } catch (RuntimeException failed) {
                log.warn("Telegram message handling failed");
            }
        }

        private PushOutcome send(String chatId, BoundChannelChatService.Reply reply, WebClient client) {
            if (!accepts(chatId)) return PushOutcome.INVALID_TARGET;
            String id = target(chatId);
            Object recipient = id.startsWith("@") ? id : Long.valueOf(id);
            if (!authorized(id)) return current() ? PushOutcome.INVALID_TARGET : PushOutcome.CHANNEL_NOT_RUNNING;
            String text = reply.authorizedText();
            if (!current()) return PushOutcome.CHANNEL_NOT_RUNNING;
            if (text == null || text.isBlank()) return PushOutcome.INVALID_MESSAGE;
            String truncated = ChannelHttp.truncateCharacters(text, MAX_LENGTH);
            var request = client.post().uri("/sendMessage").bodyValue(Map.of("chat_id", recipient, "text", truncated));
            return ChannelHttp.deliver(request, response -> response.outcome(result -> {
                JsonNode body = result.json();
                JsonNode ok = body.path("ok");
                if (!ok.isBoolean()) return PushOutcome.UNKNOWN;
                if (!ok.booleanValue()) return PushOutcome.PUSH_FAILED;
                return body.path("result").path("message_id").isIntegralNumber()
                        ? PushOutcome.DELIVERED : PushOutcome.UNKNOWN;
            }));
        }
    }
}
