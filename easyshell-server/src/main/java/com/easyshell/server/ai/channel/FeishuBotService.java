package com.easyshell.server.ai.channel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Lazy;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Slf4j
@Component
public class FeishuBotService implements BotChannelService {

    private final ChannelMessageRouter router;
    private final ObjectMapper objectMapper;
    private final WebClient outboundHttp;

    // Webhook mode fields
    private volatile String webhookUrl;
    private volatile String secret;

    // Stream mode fields
    private volatile String mode; // "webhook" or "stream"
    private volatile String appId;
    private volatile String appSecret;
    private volatile String tenantAccessToken;
    private volatile long tokenExpireTime;
    private final AtomicReference<WebSocketSession> wsSession = new AtomicReference<>();
    private final AtomicBoolean reconnecting = new AtomicBoolean(false);
    private volatile ScheduledExecutorService scheduler;
    private volatile ScheduledFuture<?> reconnectFuture;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile ExecutorService messageExecutor;

    private static final String TOKEN_URL = "https://open.feishu.cn/open-apis/auth/v3/tenant_access_token/internal";
    private static final String WS_ENDPOINT_URL = "https://open.feishu.cn/open-apis/callback/ws/endpoint";
    private static final String REPLY_URL_TEMPLATE = "https://open.feishu.cn/open-apis/im/v1/messages/%s/reply";
    private static final String SEND_MESSAGE_URL = "https://open.feishu.cn/open-apis/im/v1/messages";
    private static final int RECONNECT_DELAY_SECONDS = 5;
    private static final int MAX_RECONNECT_DELAY_SECONDS = 60;

    @Autowired
    public FeishuBotService(@Lazy ChannelMessageRouter router, ObjectMapper objectMapper) {
        this(router, objectMapper, ChannelHttp.create());
    }

    FeishuBotService(ChannelMessageRouter router, ObjectMapper objectMapper, WebClient outboundHttp) {
        this.router = router;
        this.objectMapper = objectMapper;
        this.outboundHttp = outboundHttp;
    }

    @Override
    public String getChannelKey() {
        return "feishu";
    }

    @Override
    public void start() {
        mode = router.getConfigValue("ai.channel.feishu.mode");
        if (mode == null || mode.isBlank()) {
            mode = "webhook";
        }

        if ("stream".equalsIgnoreCase(mode)) {
            startStreamMode();
        } else {
            startWebhookMode();
        }
    }

    private void startWebhookMode() {
        webhookUrl = router.decryptConfig("ai.channel.feishu.webhook-url");
        if (webhookUrl == null || webhookUrl.isBlank()) {
            log.warn("Feishu webhook-url not configured, skipping start");
            return;
        }
        secret = router.decryptConfig("ai.channel.feishu.secret");

        messageExecutor = ChannelExecutors.messageExecutor("feishu-msg-handler");

        running.set(true);
        log.info("Feishu bot started (webhook mode)");
    }

    private synchronized void startStreamMode() {
        appId = router.decryptConfig("ai.channel.feishu.app-id");
        appSecret = router.decryptConfig("ai.channel.feishu.app-secret");
        tenantAccessToken = null;
        if (appId == null || appId.isBlank() || appSecret == null || appSecret.isBlank()) {
            log.warn("Feishu Stream mode requires app-id and app-secret, skipping start");
            return;
        }
        // Stream mode can still send to the explicitly configured webhook target.
        webhookUrl = router.decryptConfig("ai.channel.feishu.webhook-url");
        secret = router.decryptConfig("ai.channel.feishu.secret");

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "feishu-stream-scheduler");
            t.setDaemon(true);
            return t;
        });

        messageExecutor = ChannelExecutors.messageExecutor("feishu-msg-handler");

        running.set(true);
        log.info("Feishu bot starting (stream mode)...");
        connectStream(0);
    }

    @Override
    public void stop() {
        running.set(false);
        // Cancel pending reconnect
        if (reconnectFuture != null) {
            reconnectFuture.cancel(false);
            reconnectFuture = null;
        }
        // Close WebSocket
        WebSocketSession session = wsSession.getAndSet(null);
        if (session != null && session.isOpen()) {
            try {
                session.close(CloseStatus.NORMAL);
            } catch (Exception e) {
                log.warn("Error closing Feishu Stream WebSocket: {}", e.getMessage());
            }
        }
        // Shutdown scheduler
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        // Shutdown messageExecutor
        if (messageExecutor != null) {
            messageExecutor.shutdownNow();
            messageExecutor = null;
        }
        log.info("Feishu bot stopped");
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    // ==================== Stream Mode: Token ====================

    private synchronized String getTenantAccessToken() {
        long now = System.currentTimeMillis();
        // Return cached token if still valid (with 5-minute buffer)
        if (tenantAccessToken != null && tokenExpireTime > now + 300_000) {
            return tenantAccessToken;
        }

        var response = ChannelHttp.exchange(outboundHttp.post().uri(TOKEN_URL).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("app_id", appId, "app_secret", appSecret)));
        JsonNode body = response.json();
        JsonNode token = body.path("tenant_access_token");
        if (!response.successful() || ChannelHttp.codeOutcome(body.path("code")) != PushOutcome.DELIVERED
                || !ChannelHttp.hasText(token)) return null;

        tenantAccessToken = token.textValue();
        tokenExpireTime = now + body.path("expire").asLong(7200) * 1000;
        return tenantAccessToken;
    }

    // ==================== Stream Mode: Connection ====================

    private void connectStream(int retryCount) {
        if (!running.get()) return;

        scheduler.execute(() -> {
            try {
                // Step 1: Get tenant access token
                String token = getTenantAccessToken();
                if (token == null || token.isBlank()) {
                    log.error("Feishu Stream: failed to obtain tenant_access_token");
                    scheduleReconnect(retryCount);
                    return;
                }

                // Step 2: Get WebSocket endpoint
                String responseStr = ChannelHttp.create().post()
                        .uri(WS_ENDPOINT_URL)
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .bodyValue(Map.of())
                        .retrieve()
                        .bodyToMono(String.class)
                        .block(java.time.Duration.ofSeconds(30));

                JsonNode endpointResp = objectMapper.readTree(responseStr);
                int code = endpointResp.path("code").asInt(-1);
                if (code != 0) {
                    log.error("Feishu Stream endpoint request failed: {}", responseStr);
                    scheduleReconnect(retryCount);
                    return;
                }

                JsonNode dataNode = endpointResp.path("data");
                String wsUrl = dataNode.path("URL").asText(dataNode.path("url").asText(null));

                if (wsUrl == null || wsUrl.isBlank()) {
                    log.error("Feishu Stream endpoint returned no URL. Response: {}", responseStr);
                    scheduleReconnect(retryCount);
                    return;
                }

                // Step 3: Connect WebSocket
                log.info("Feishu Stream connecting to: {}", wsUrl);

                StandardWebSocketClient wsClient = new StandardWebSocketClient();
                WebSocketSession session = wsClient.execute(new FeishuStreamHandler(), wsUrl).get(30, TimeUnit.SECONDS);
                wsSession.set(session);
                reconnecting.set(false);
                log.info("Feishu Stream connected successfully");

            } catch (Exception e) {
                log.error("Feishu Stream connection failed: {}", e.getMessage());
                scheduleReconnect(retryCount);
            }
        });
    }

    private void scheduleReconnect(int retryCount) {
        if (!running.get()) return;
        if (reconnecting.compareAndSet(false, true)) {
            int delay = Math.min(RECONNECT_DELAY_SECONDS * (1 << Math.min(retryCount, 5)), MAX_RECONNECT_DELAY_SECONDS);
            log.info("Feishu Stream will reconnect in {} seconds (retry #{})", delay, retryCount + 1);
            if (scheduler != null && !scheduler.isShutdown()) {
                reconnectFuture = scheduler.schedule(() -> {
                    reconnecting.set(false);
                    connectStream(retryCount + 1);
                }, delay, TimeUnit.SECONDS);
            }
        }
    }

    // ==================== Stream Mode: WebSocket Handler ====================

    private class FeishuStreamHandler implements WebSocketHandler {

        @Override
        public void afterConnectionEstablished(WebSocketSession session) {
            log.debug("Feishu Stream WebSocket connection established");
        }

        @Override
        public void handleMessage(WebSocketSession session, WebSocketMessage<?> message) {
            try {
                String payload = message.getPayload().toString();
                JsonNode msg = objectMapper.readTree(payload);

                // Feishu WS messages have a header with event_type
                JsonNode header = msg.path("header");
                String eventType = header.path("event_type").asText("");
                String messageId = header.path("message_id").asText(
                        header.path("event_id").asText(""));

                if ("im.message.receive_v1".equals(eventType)) {
                    handleStreamMessage(session, messageId, msg);
                } else {
                    log.debug("Feishu Stream ignoring event_type: {}", eventType);
                    sendAck(session, messageId);
                }
            } catch (Exception e) {
                log.error("Feishu Stream message handling error: {}", e.getMessage(), e);
            }
        }

        @Override
        public void handleTransportError(WebSocketSession session, Throwable exception) {
            log.warn("Feishu Stream transport error: {}", exception.getMessage());
        }

        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus closeStatus) {
            log.info("Feishu Stream WebSocket closed: {}", closeStatus);
            wsSession.compareAndSet(session, null);
            if (running.get()) {
                scheduleReconnect(0);
            }
        }

        @Override
        public boolean supportsPartialMessages() {
            return false;
        }
    }

    // ==================== Stream Mode: Message Processing ====================

    private void handleStreamMessage(WebSocketSession session, String messageId, JsonNode msg) {
        // Immediately ACK to prevent Feishu from retrying (must respond within 3s)
        sendAck(session, messageId);

        try {
            JsonNode event = msg.path("event");
            JsonNode messageNode = event.path("message");
            String msgId = messageNode.path("message_id").asText("");
            String contentStr = messageNode.path("content").asText("");

            String text = "";
            if (!contentStr.isBlank()) {
                try {
                    JsonNode contentJson = objectMapper.readTree(contentStr);
                    text = contentJson.path("text").asText("").trim();
                } catch (Exception e) {
                    log.warn("Failed to parse Feishu stream message content: {}", e.getMessage());
                }
            }

            if (text.isBlank()) {
                return;
            }

            String senderId = event.path("sender").path("sender_id").path("open_id").asText("unknown");

            String reply = router.routeMessage("feishu", text, senderId);

            if (reply != null && !reply.isBlank() && !msgId.isBlank()) {
                sendReply(msgId, reply);
            }
        } catch (Exception e) {
            log.error("Feishu Stream message processing error: {}", e.getMessage(), e);
        }
    }

    private void sendAck(WebSocketSession session, String messageId) {
        try {
            ObjectNode ack = objectMapper.createObjectNode();
            ack.put("code", 0);
            ack.put("message", "ok");
            if (messageId != null && !messageId.isBlank()) {
                ack.put("message_id", messageId);
            }

            session.sendMessage(new TextMessage(objectMapper.writeValueAsString(ack)));
        } catch (Exception e) {
            log.warn("Feishu Stream ACK send failed: {}", e.getMessage());
        }
    }

    private void sendReply(String messageId, String content) {
        try {
            String token = getTenantAccessToken();
            if (token == null) {
                log.warn("Feishu Stream: cannot reply, no tenant_access_token");
                return;
            }

            String replyUrl = String.format(REPLY_URL_TEMPLATE, messageId);

            // Feishu reply API expects content as a JSON string
            String contentJson = objectMapper.writeValueAsString(Map.of("text", content));

            ChannelHttp.create().post()
                    .uri(replyUrl)
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .bodyValue(Map.of(
                            "msg_type", "text",
                            "content", contentJson
                    ))
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(java.time.Duration.ofSeconds(10));
            log.debug("Feishu Stream reply sent for message: {}", messageId);
        } catch (Exception e) {
            log.warn("Feishu Stream reply failed: {}", e.getMessage());
        }
    }

    // ==================== Webhook Mode: Signature Verification ====================

    public boolean verifyEventSignature(String timestamp, String nonce, String signature, String rawBody) {
        if (secret == null || secret.isBlank()) {
            log.error("Feishu signature verification requested but no signing secret is configured");
            return false;
        }
        try {
            String source = timestamp + nonce + secret + rawBody;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String calculated = bytesToHex(digest.digest(source.getBytes(StandardCharsets.UTF_8)));
            return MessageDigest.isEqual(
                    calculated.getBytes(StandardCharsets.UTF_8),
                    signature == null ? new byte[0] : signature.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("Feishu event signature verification failed: {}", e.getMessage());
            return false;
        }
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    // ==================== Common: Incoming Message Handling ====================

    public String handleIncomingMessage(JsonNode body) {
        if (!running.get()) {
            return "飞书机器人未启用";
        }

        String text = "";
        JsonNode eventNode = body.path("event");
        JsonNode messageNode = eventNode.path("message");
        String contentStr = messageNode.path("content").asText("");
        if (!contentStr.isBlank()) {
            try {
                JsonNode contentJson = objectMapper.readTree(contentStr);
                text = contentJson.path("text").asText("").trim();
            } catch (Exception e) {
                log.warn("Failed to parse Feishu message content: {}", e.getMessage());
            }
        }
        if (text.isBlank()) {
            return "收到空消息";
        }

        String senderId = eventNode.path("sender").path("sender_id").path("open_id").asText("unknown");

        String reply = router.routeMessage("feishu", text, senderId);
        return reply;
    }

    // ==================== Common: Push Message ====================

    private PushOutcome sendApiMessage(String receiveIdType, String receiveId, String content) {
        byte[] payload;
        try {
            String contentJson = objectMapper.writeValueAsString(Map.of("text", content));
            payload = objectMapper.writeValueAsBytes(Map.of(
                    "receive_id", receiveId, "msg_type", "text", "content", contentJson));
        } catch (JsonProcessingException invalid) {
            return PushOutcome.INVALID_MESSAGE;
        }
        if (payload.length > 150_000) return PushOutcome.INVALID_MESSAGE;
        String token = getTenantAccessToken();
        if (token == null) return PushOutcome.AUTH_UNAVAILABLE;

        var response = ChannelHttp.exchange(outboundHttp.post().uri(SEND_MESSAGE_URL + "?receive_id_type=" + receiveIdType)
                .headers(headers -> headers.setBearerAuth(token)).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(payload));
        JsonNode body = response.json();
        JsonNode code = body.path("code");
        // Feishu explicitly reports "the message is being sent" as an error code.
        if ("230049".equals(code.asText())) return PushOutcome.UNKNOWN;
        return response.outcome(ignored -> {
            PushOutcome outcome = ChannelHttp.codeOutcome(code);
            if (outcome != PushOutcome.DELIVERED) return outcome;
            return ChannelHttp.hasText(body.path("data").path("message_id"))
                    ? PushOutcome.DELIVERED : PushOutcome.UNKNOWN;
        });
    }

    @Override
    public PushOutcome pushMessageWithOutcome(String targetId, String message) {
        if (!running.get()) return PushOutcome.CHANNEL_NOT_RUNNING;
        if (message == null || message.isBlank()) return PushOutcome.INVALID_MESSAGE;
        if ("webhook".equals(targetId)) return sendWebhookMessage(message);
        if (targetId == null || !isStreamMode()) return PushOutcome.INVALID_TARGET;
        if (appId == null || appId.isBlank() || appSecret == null || appSecret.isBlank()) {
            return PushOutcome.NOT_CONFIGURED;
        }
        String[] target = targetId.split(":", 2);
        if (target.length != 2) return PushOutcome.INVALID_TARGET;
        String recipient = target[1].trim();
        return switch (target[0]) {
            case "chat" -> recipient.matches("oc_[a-zA-Z0-9]+")
                    ? sendApiMessage("chat_id", recipient, message) : PushOutcome.INVALID_TARGET;
            case "user" -> recipient.matches("ou_[a-zA-Z0-9]+")
                    ? sendApiMessage("open_id", recipient, message) : PushOutcome.INVALID_TARGET;
            default -> PushOutcome.INVALID_TARGET;
        };
    }

    private PushOutcome sendWebhookMessage(String content) {
        URI url = ChannelHttp.webhookUri(webhookUrl);
        if (url == null) return PushOutcome.NOT_CONFIGURED;
        String signingSecret = secret;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("msg_type", "text");
        if (signingSecret != null && !signingSecret.isBlank()) {
            String timestamp = Long.toString(System.currentTimeMillis() / 1000);
            try {
                body.put("timestamp", timestamp);
                body.put("sign", calculateSign(timestamp, signingSecret));
            } catch (GeneralSecurityException invalid) {
                return PushOutcome.NOT_CONFIGURED;
            }
        }
        byte[] payload;
        try {
            payload = ChannelHttp.boundedTextJson(objectMapper, content, 20_000, text -> {
                body.put("content", Map.of("text", text));
                return body;
            });
        } catch (JsonProcessingException invalid) {
            return PushOutcome.INVALID_MESSAGE;
        }
        return ChannelHttp.exchange(outboundHttp.post().uri(url).contentType(MediaType.APPLICATION_JSON).bodyValue(payload))
                .outcome(response -> {
                    JsonNode result = response.json();
                    // A modern error must win even when a redundant legacy field is present.
                    return ChannelHttp.codeOutcome(result.path(result.has("code") ? "code" : "StatusCode"));
                });
    }

    private String calculateSign(String timestamp, String signingSecret) throws GeneralSecurityException {
        String stringToSign = timestamp + "\n" + signingSecret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal());
    }

    /**
     * Check if currently in stream mode.
     */
    @Override
    public boolean isStreamMode() {
        return "stream".equalsIgnoreCase(mode);
    }

    public ExecutorService getMessageExecutor() {
        return messageExecutor;
    }
}
