package com.easyshell.server.ai.channel;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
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
            String token = router.decryptConfig(CONFIG + "bot-token");
            if (token == null || token.isBlank()) return;
            WebClient client = ChannelHttp.builder(Duration.ofSeconds(40))
                    .baseUrl("https://api.telegram.org/bot" + token).build();
            Generation generation = activate(token, client, ChannelExecutors.messageExecutor("telegram-msg-handler"));
            generation.poller.submit(generation::pollLoop);
        } catch (RuntimeException failed) {
            stop();
            log.warn("Telegram bot startup failed");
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
    public PushOutcome pushMessageWithOutcome(String chatId, String message) {
        Generation generation = active;
        if (generation == null) return PushOutcome.CHANNEL_NOT_RUNNING;
        return generation.send(chatId, () -> message);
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
    final class Generation {
        private final String token;
        private final WebClient client;
        private final Sinks.Empty<Void> stopped = Sinks.empty();
        private final Set<String> allowed = allowedChats();
        private final ExecutorService workers;
        private final ExecutorService poller = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "telegram-polling");
            thread.setDaemon(true);
            return thread;
        });
        private long offset;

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
            String response = client.get().uri(uri -> uri.path("/getUpdates")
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
            var response = ChannelHttp.exchange(client.get().uri("/getChat?chat_id={id}", userId));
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
                if (reply != null && directMessage(userId)) send(chatId, reply);
            } catch (RuntimeException failed) {
                log.warn("Telegram message handling failed");
            }
        }

        private PushOutcome send(String chatId, BoundChannelChatService.Reply reply) {
            if (chatId == null || !chatId.matches("-?\\d+|@[a-zA-Z0-9_]+")) return PushOutcome.INVALID_TARGET;
            String id = target(chatId);
            if (id.isEmpty()) return PushOutcome.INVALID_TARGET;
            Object recipient = id.startsWith("@") ? id : Long.valueOf(id);
            if (!authorized(id)) return current() ? PushOutcome.INVALID_TARGET : PushOutcome.CHANNEL_NOT_RUNNING;
            String text = reply.authorizedText();
            if (!current()) return PushOutcome.CHANNEL_NOT_RUNNING;
            if (text == null || text.isBlank()) return PushOutcome.INVALID_MESSAGE;
            String truncated = ChannelHttp.truncateCharacters(text, 4096);
            var request = client.post().uri("/sendMessage").bodyValue(Map.of("chat_id", recipient, "text", truncated));
            return ChannelHttp.exchange(request).outcome(result -> {
                JsonNode body = result.json();
                JsonNode ok = body.path("ok");
                if (!ok.isBoolean()) return PushOutcome.UNKNOWN;
                if (!ok.booleanValue()) return PushOutcome.PUSH_FAILED;
                return body.path("result").path("message_id").isIntegralNumber()
                        ? PushOutcome.DELIVERED : PushOutcome.UNKNOWN;
            });
        }
    }
}
