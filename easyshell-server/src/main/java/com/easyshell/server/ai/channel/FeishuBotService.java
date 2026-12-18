package com.easyshell.server.ai.channel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class FeishuBotService implements BotChannelService {
    private static final String CONFIG = "ai.channel.feishu.";
    private static final String TOKEN_URL = "https://open.feishu.cn/open-apis/auth/v3/tenant_access_token/internal";
    private static final String SEND_MESSAGE_URL = "https://open.feishu.cn/open-apis/im/v1/messages";

    private final ChannelMessageRouter router;
    private final ObjectMapper objectMapper;
    private final WebClient outboundHttp;
    private volatile Generation active;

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
    public synchronized void start() {
        active = null;
        // The stored stream mode selects direct HTTP targets. No inbound connection is needed.
        boolean direct = "stream".equalsIgnoreCase(router.getConfigValue(CONFIG + "mode"));
        String id = direct ? router.decryptConfig(CONFIG + "app-id") : null;
        String key = direct ? router.decryptConfig(CONFIG + "app-secret") : null;
        URI webhook = ChannelHttp.webhookUri(router.decryptConfig(CONFIG + "webhook-url"));
        if (direct ? id == null || id.isBlank() || key == null || key.isBlank() : webhook == null) return;
        active = new Generation(id, key, webhook, router.decryptConfig(CONFIG + "secret"));
    }

    @Override
    public synchronized void stop() {
        active = null;
    }

    @Override
    public boolean isRunning() {
        return active != null;
    }

    @Override
    public boolean isStreamMode() {
        Generation generation = active;
        return generation != null && generation.appId != null;
    }

    public boolean verifyEventSignature(String timestamp, String nonce, String signature, String rawBody) {
        Generation generation = active;
        if (generation == null || generation.secret == null || generation.secret.isBlank() || signature == null) return false;
        try {
            String source = timestamp + nonce + generation.secret + rawBody;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String expected = HexFormat.of().formatHex(digest.digest(source.getBytes(StandardCharsets.UTF_8)));
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8))
                    && active == generation;
        } catch (GeneralSecurityException invalid) {
            return false;
        }
    }

    @Override
    public PushOutcome pushMessageWithOutcome(String targetId, String message) {
        Generation generation = active;
        if (generation == null) return PushOutcome.CHANNEL_NOT_RUNNING;
        if (message == null || message.isBlank()) return PushOutcome.INVALID_MESSAGE;
        if ("webhook".equals(targetId)) return generation.sendWebhookMessage(message);
        if (targetId == null || generation.appId == null) return PushOutcome.INVALID_TARGET;
        String[] target = targetId.split(":", 2);
        if (target.length != 2) return PushOutcome.INVALID_TARGET;
        String recipient = target[1].trim();
        return switch (target[0]) {
            case "chat" -> recipient.matches("oc_[a-zA-Z0-9]+")
                    ? generation.sendApiMessage("chat_id", recipient, message) : PushOutcome.INVALID_TARGET;
            case "user" -> recipient.matches("ou_[a-zA-Z0-9]+")
                    ? generation.sendApiMessage("open_id", recipient, message) : PushOutcome.INVALID_TARGET;
            default -> PushOutcome.INVALID_TARGET;
        };
    }

    private final class Generation {
        private final String appId;
        private final String appSecret;
        private final URI webhook;
        private final String secret;
        private String accessToken;
        private long tokenExpireTime;

        Generation(String appId, String appSecret, URI webhook, String secret) {
            this.appId = appId;
            this.appSecret = appSecret;
            this.webhook = webhook;
            this.secret = secret;
        }

        private boolean current() {
            return active == this && !Thread.currentThread().isInterrupted();
        }

        private final WebClient http = ChannelHttp.forGeneration(outboundHttp, this::current);

        private synchronized String token() {
            if (!current()) return null;
            long now = System.currentTimeMillis();
            if (accessToken != null && tokenExpireTime > now + 300_000) return accessToken;
            var response = ChannelHttp.exchange(http.post().uri(TOKEN_URL).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("app_id", appId, "app_secret", appSecret)));
            JsonNode body = response.json();
            JsonNode token = body.path("tenant_access_token");
            if (!current() || !response.successful() || ChannelHttp.codeOutcome(body.path("code")) != PushOutcome.DELIVERED
                    || !ChannelHttp.hasText(token)) return null;
            accessToken = token.textValue();
            tokenExpireTime = now + body.path("expire").asLong(7200) * 1000;
            return accessToken;
        }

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
            String token = token();
            if (!current()) return PushOutcome.CHANNEL_NOT_RUNNING;
            if (token == null) return PushOutcome.AUTH_UNAVAILABLE;
            return ChannelHttp.deliver(http.post().uri(SEND_MESSAGE_URL + "?receive_id_type=" + receiveIdType)
                    .headers(headers -> headers.setBearerAuth(token))
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(payload), Generation::apiReceipt);
        }

        private static PushOutcome apiReceipt(ChannelHttp.Response response) {
            JsonNode body = response.json();
            JsonNode code = body.path("code");
            if ("230049".equals(code.asText())) return PushOutcome.UNKNOWN;
            return response.outcome(ignored -> {
                PushOutcome outcome = ChannelHttp.codeOutcome(code);
                if (outcome != PushOutcome.DELIVERED) return outcome;
                return ChannelHttp.hasText(body.path("data").path("message_id"))
                        ? PushOutcome.DELIVERED : PushOutcome.UNKNOWN;
            });
        }

        private PushOutcome sendWebhookMessage(String content) {
            if (webhook == null) return PushOutcome.NOT_CONFIGURED;
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("msg_type", "text");
            if (secret != null && !secret.isBlank()) {
                String timestamp = Long.toString(System.currentTimeMillis() / 1000);
                try {
                    String stringToSign = timestamp + "\n" + secret;
                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                    body.put("timestamp", timestamp);
                    body.put("sign", Base64.getEncoder().encodeToString(mac.doFinal()));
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
            var request = http.post().uri(webhook).contentType(MediaType.APPLICATION_JSON).bodyValue(payload);
            return ChannelHttp.deliver(request, response -> response.outcome(receipt -> {
                JsonNode result = receipt.json();
                // A modern error must win even when a redundant legacy field is present.
                return ChannelHttp.codeOutcome(result.path(result.has("code") ? "code" : "StatusCode"));
            }));
        }
    }
}
