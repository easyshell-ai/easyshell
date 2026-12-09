package com.easyshell.server.ai.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Lazy;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Slf4j
@Component
public class TelegramBotService implements BotChannelService {

    private final ChannelMessageRouter router;
    private final ObjectMapper objectMapper;

    private volatile WebClient webClient;
    private volatile String botToken;
    private volatile Set<String> allowedChatIds;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile ExecutorService pollingExecutor;
    private volatile ExecutorService messageExecutor;
    private volatile boolean stopRequested = false;
    private volatile long lastUpdateId = 0;

    public TelegramBotService(@Lazy ChannelMessageRouter router, ObjectMapper objectMapper) {
        this.router = router;
        this.objectMapper = objectMapper;
    }

    @Override
    public String getChannelKey() {
        return "telegram";
    }

    @Override
    public void start() {
        botToken = router.decryptConfig("ai.channel.telegram.bot-token");
        if (botToken == null || botToken.isBlank()) {
            log.warn("Telegram bot-token not configured, skipping start");
            return;
        }

        String chatIdsStr = router.getConfigValue("ai.channel.telegram.allowed-chat-ids");
        allowedChatIds = parseChatIds(chatIdsStr);

        webClient = ChannelHttp.builder(Duration.ofSeconds(40))
                .baseUrl("https://api.telegram.org/bot" + botToken)
                .build();

        stopRequested = false;
        running.set(true);
        pollingExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "telegram-polling");
            t.setDaemon(true);
            return t;
        });
        // Separate thread pool for message handling so polling is never blocked
        messageExecutor = ChannelExecutors.messageExecutor("telegram-msg-handler");
        pollingExecutor.submit(this::pollLoop);
        log.info("Telegram bot started (long-polling mode, async message handling)");
    }

    @Override
    public void stop() {
        stopRequested = true;
        running.set(false);
        if (pollingExecutor != null) {
            pollingExecutor.shutdownNow();
            pollingExecutor = null;
        }
        if (messageExecutor != null) {
            messageExecutor.shutdownNow();
            messageExecutor = null;
        }
        log.info("Telegram bot stopped");
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void pollLoop() {
        while (!stopRequested && running.get()) {
            try {
                String response = webClient.get()
                        .uri(uri -> uri.path("/getUpdates")
                                .queryParam("offset", lastUpdateId + 1)
                                .queryParam("timeout", 30)
                                .build())
                        .retrieve()
                        .bodyToMono(String.class)
                        .block();

                if (response == null) continue;

                JsonNode root = objectMapper.readTree(response);
                if (!root.path("ok").asBoolean(false)) continue;

                JsonNode results = root.path("result");
                for (JsonNode update : results) {
                    long updateId = update.path("update_id").asLong();
                    if (updateId > lastUpdateId) {
                        lastUpdateId = updateId;
                    }
                    // Dispatch to message handler thread pool — never block polling
                    final JsonNode updateCopy = update;
                    messageExecutor.submit(() -> handleUpdate(updateCopy));
                }
            } catch (Exception e) {
                if (!stopRequested) {
                    log.warn("Telegram polling error: {}", e.getMessage());
                    sleepQuietly(5000);
                }
            }
        }
    }

    private void handleUpdate(JsonNode update) {
        JsonNode message = update.path("message");
        if (message.isMissingNode()) return;
        String chatId = message.path("chat").path("id").asText();
        String text = message.path("text").asText("");
        String fromUser = message.path("from").path("id").asText("");
        if (text.isBlank()) return;

        log.debug("Telegram received authenticated provider message");
        if (!allowedChatIds.isEmpty() && !allowedChatIds.contains(chatId)) {
            log.warn("Telegram message from unauthorized chat: {} (user: {}). Configure allowed-chat-ids or leave empty to allow all.", chatId, fromUser);
            return;
        }
        // A user binding must not cause a private AI reply to leak into a group chat.
        if (!"private".equals(message.path("chat").path("type").asText()) || !chatId.equals(fromUser)) return;

        try {
            // Send typing indicator so user knows we're processing
            sendChatAction(chatId, "typing");
            log.info("Routing Telegram message to AI for chat {}", chatId);
            String reply = router.routeMessage("telegram", text, fromUser);
            log.info("AI replied for chat {} ({} chars)", chatId, reply != null ? reply.length() : 0);
            sendMessage(chatId, reply);
        } catch (Exception e) {
            log.error("Error handling Telegram message from chat {}: {}", chatId, e.getMessage(), e);
            sendMessage(chatId, "处理消息时发生错误，请稍后重试。");
        }
    }

    @Override
    public PushOutcome pushMessageWithOutcome(String chatId, String message) {
        if (!running.get()) return PushOutcome.CHANNEL_NOT_RUNNING;
        return sendMessage(chatId, message);
    }

    private void sendChatAction(String chatId, String action) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("chat_id", chatId);
            body.put("action", action);
            webClient.post()
                    .uri("/sendChatAction")
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block();
        } catch (Exception e) {
            log.debug("Failed to send chat action to {}: {}", chatId, e.getMessage());
        }
    }

    private PushOutcome sendMessage(String chatId, String text) {
        if (text == null || text.isBlank()) return PushOutcome.INVALID_MESSAGE;
        if (chatId == null || !chatId.matches("-?\\d+|@[a-zA-Z0-9_]+")) return PushOutcome.INVALID_TARGET;
        Object recipient = chatId;
        if (!chatId.startsWith("@")) {
            try {
                recipient = Long.parseLong(chatId);
            } catch (NumberFormatException invalid) {
                return PushOutcome.INVALID_TARGET;
            }
        }
        WebClient client = webClient;
        String truncated = ChannelHttp.truncateCharacters(text, 4096);
        var response = ChannelHttp.exchange(client.post().uri("/sendMessage")
                .bodyValue(Map.of("chat_id", recipient, "text", truncated, "parse_mode", "Markdown")));
        JsonNode error = response.json();
        // Telegram has no separate formatting error code; require its explicit entity-parse rejection.
        if ((response.successful() || response.status() == 400)
                && error.path("ok").isBoolean() && !error.path("ok").booleanValue()
                && error.path("error_code").isIntegralNumber() && error.path("error_code").asInt() == 400
                && error.path("description").asText("").toLowerCase(Locale.ROOT)
                        .startsWith("bad request: can't parse entities")) {
            response = ChannelHttp.exchange(client.post().uri("/sendMessage")
                    .bodyValue(Map.of("chat_id", recipient, "text", truncated)));
        }
        return response.outcome(result -> {
            JsonNode body = result.json();
            JsonNode ok = body.path("ok");
            if (!ok.isBoolean()) return PushOutcome.UNKNOWN;
            if (!ok.booleanValue()) return PushOutcome.PUSH_FAILED;
            return body.path("result").path("message_id").isIntegralNumber()
                    ? PushOutcome.DELIVERED : PushOutcome.UNKNOWN;
        });
    }

    private Set<String> parseChatIds(String chatIdsStr) {
        if (chatIdsStr == null || chatIdsStr.isBlank()) return Set.of();
        return Arrays.stream(chatIdsStr.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
