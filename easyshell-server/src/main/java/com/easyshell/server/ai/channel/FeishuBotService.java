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
        var settings = router.settings(getChannelKey());
        boolean direct = settings.streamMode();
        String id = direct ? settings.secret("app-id") : null;
        String key = direct ? settings.secret("app-secret") : null;
        URI webhook = ChannelHttp.webhookUri(settings.secret("webhook-url"));
        if (direct ? id == null || id.isBlank() || key == null || key.isBlank() : webhook == null) return;
        active = new Generation(settings, id, key, webhook);
    }

    @Override
    public synchronized void stop() {
        active = null;
    }

    @Override
    public Transport activeTransport() {
        return active;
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

    private final class Generation extends AppTransport {
        private static final int WEBHOOK_LIMIT = 20_000;
        private static final int API_LIMIT = 150_000;
        private final String appId;
        private final String appSecret;

        Generation(ChannelMessageRouter.Settings settings, String appId, String appSecret, URI webhook) {
            super(FeishuBotService.this, settings, outboundHttp, webhook);
            this.appId = appId;
            this.appSecret = appSecret;
        }

        @Override boolean accepts(String target) {
            if ("webhook".equals(target)) return webhook != null;
            if (appId == null || target == null) return false;
            String[] parts = target.split(":", 2);
            if (parts.length != 2) return false;
            String id = parts[1].trim();
            return switch (parts[0]) {
                case "chat" -> id.matches("oc_[a-zA-Z0-9]+");
                case "user" -> id.matches("ou_[a-zA-Z0-9]+");
                default -> false;
            };
        }

        @Override boolean fits(String target, String message) {
            try {
                return "webhook".equals(target) ? webhookPayload(message, true).length <= WEBHOOK_LIMIT
                        : apiPayload(recipient(target), message).length <= API_LIMIT;
            } catch (GeneralSecurityException | JsonProcessingException invalid) {
                return false;
            }
        }

        private String recipient(String target) {
            return target.substring(target.indexOf(':') + 1).trim();
        }

        @Override PushOutcome send(String target, String message, WebClient http) {
            if (message == null || message.isBlank()) return PushOutcome.INVALID_MESSAGE;
            if ("webhook".equals(target)) return sendWebhookMessage(message, http);
            if (!accepts(target)) return PushOutcome.INVALID_TARGET;
            String type = target.startsWith("chat:") ? "chat_id" : "open_id";
            return sendApiMessage(type, recipient(target), message, http);
        }

        @Override Token requestToken(WebClient http) {
            var response = ChannelHttp.exchange(http.post().uri(TOKEN_URL).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("app_id", appId, "app_secret", appSecret)));
            JsonNode body = response.json();
            JsonNode token = body.path("tenant_access_token");
            if (!current() || !response.successful() || ChannelHttp.codeOutcome(body.path("code")) != PushOutcome.DELIVERED
                    || !ChannelHttp.hasText(token)) return null;
            return new Token(token.textValue(), body.path("expire").asLong(7200));
        }

        private byte[] apiPayload(String receiveId, String content) throws JsonProcessingException {
            String contentJson = objectMapper.writeValueAsString(Map.of("text", content));
            return objectMapper.writeValueAsBytes(Map.of(
                    "receive_id", receiveId, "msg_type", "text", "content", contentJson));
        }

        private PushOutcome sendApiMessage(String receiveIdType, String receiveId, String content, WebClient http) {
            byte[] payload;
            try {
                payload = apiPayload(receiveId, content);
            } catch (JsonProcessingException invalid) {
                return PushOutcome.INVALID_MESSAGE;
            }
            if (payload.length > API_LIMIT) return PushOutcome.INVALID_MESSAGE;
            String token = token(http);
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

        private byte[] webhookPayload(String content, boolean exact) throws GeneralSecurityException, JsonProcessingException {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("msg_type", "text");
            if (secret != null && !secret.isBlank()) {
                String timestamp = Long.toString(System.currentTimeMillis() / 1000);
                String stringToSign = timestamp + "\n" + secret;
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(stringToSign.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                body.put("timestamp", timestamp);
                body.put("sign", Base64.getEncoder().encodeToString(mac.doFinal()));
            }
            if (exact) {
                body.put("content", Map.of("text", content));
                return objectMapper.writeValueAsBytes(body);
            }
            return ChannelHttp.boundedTextJson(objectMapper, content, WEBHOOK_LIMIT, text -> {
                body.put("content", Map.of("text", text));
                return body;
            });
        }

        private PushOutcome sendWebhookMessage(String content, WebClient http) {
            if (webhook == null) return PushOutcome.NOT_CONFIGURED;
            byte[] payload;
            try {
                payload = webhookPayload(content, http == reviewedHttp);
                if (payload.length > WEBHOOK_LIMIT) return PushOutcome.INVALID_MESSAGE;
            } catch (GeneralSecurityException invalid) {
                return PushOutcome.NOT_CONFIGURED;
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
