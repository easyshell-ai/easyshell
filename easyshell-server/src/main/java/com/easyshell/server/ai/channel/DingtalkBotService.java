package com.easyshell.server.ai.channel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@Component
public class DingtalkBotService implements BotChannelService {
    private static final String CONFIG = "ai.channel.dingtalk.";
    private static final String TOKEN_URL = "https://api.dingtalk.com/v1.0/oauth2/accessToken";
    private static final String GROUP_MESSAGE_URL = "https://api.dingtalk.com/v1.0/robot/groupMessages/send";
    private static final String USER_MESSAGE_URL = "https://api.dingtalk.com/v1.0/robot/oToMessages/batchSend";

    private final ChannelMessageRouter router;
    private final ObjectMapper objectMapper;
    private final WebClient outboundHttp;
    private volatile Generation active;

    @Autowired
    public DingtalkBotService(@Lazy ChannelMessageRouter router, ObjectMapper objectMapper) {
        this(router, objectMapper, ChannelHttp.create());
    }

    DingtalkBotService(ChannelMessageRouter router, ObjectMapper objectMapper, WebClient outboundHttp) {
        this.router = router;
        this.objectMapper = objectMapper;
        this.outboundHttp = outboundHttp;
    }

    @Override
    public String getChannelKey() {
        return "dingtalk";
    }

    @Override
    public synchronized void start() {
        active = null;
        // The stored stream mode selects direct HTTP targets. No inbound connection is needed.
        boolean direct = "stream".equalsIgnoreCase(router.getConfigValue(CONFIG + "mode"));
        String id = direct ? router.decryptConfig(CONFIG + "client-id") : null;
        String key = direct ? router.decryptConfig(CONFIG + "client-secret") : null;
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
        return generation != null && generation.clientId != null;
    }

    public boolean verifySignature(String timestamp, String sign) {
        Generation generation = active;
        if (generation == null || generation.secret == null || generation.secret.isBlank() || sign == null) return false;
        try {
            String expected = calculateSign(timestamp, generation.secret);
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), sign.getBytes(StandardCharsets.UTF_8))
                    && active == generation;
        } catch (GeneralSecurityException invalid) {
            return false;
        }
    }

    private static String calculateSign(String timestamp, String secret) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] signData = mac.doFinal((timestamp + "\n" + secret).getBytes(StandardCharsets.UTF_8));
        return URLEncoder.encode(Base64.getEncoder().encodeToString(signData), StandardCharsets.UTF_8);
    }

    @Override
    public PushOutcome pushMessageWithOutcome(String targetId, String message) {
        Generation generation = active;
        if (generation == null) return PushOutcome.CHANNEL_NOT_RUNNING;
        if (message == null || message.isBlank()) return PushOutcome.INVALID_MESSAGE;
        if ("webhook".equals(targetId)) return generation.sendWebhookMessage(message);
        if (targetId == null || generation.clientId == null) return PushOutcome.INVALID_TARGET;
        String[] target = targetId.split(":", 2);
        if (target.length != 2 || target[1].isBlank()) return PushOutcome.INVALID_TARGET;
        return switch (target[0]) {
            case "group" -> generation.sendApiMessage(target[1].trim(), true, message);
            case "user" -> generation.sendApiMessage(target[1].trim(), false, message);
            default -> PushOutcome.INVALID_TARGET;
        };
    }

    private final class Generation {
        private final String clientId;
        private final String clientSecret;
        private final URI webhook;
        private final String secret;
        private String accessToken;
        private long tokenExpireTime;

        Generation(String clientId, String clientSecret, URI webhook, String secret) {
            this.clientId = clientId;
            this.clientSecret = clientSecret;
            this.webhook = webhook;
            this.secret = secret;
        }

        private boolean current() {
            return active == this && !Thread.currentThread().isInterrupted();
        }

        private final WebClient http = ChannelHttp.forGeneration(outboundHttp, this::current);

        // Only token loads for the same credentials serialize. Stop and replacement never wait on HTTP.
        private synchronized String token() {
            if (!current()) return null;
            long now = System.currentTimeMillis();
            if (accessToken != null && tokenExpireTime > now + 300_000) return accessToken;
            var response = ChannelHttp.exchange(http.post().uri(TOKEN_URL).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("appKey", clientId, "appSecret", clientSecret)));
            JsonNode body = response.json();
            JsonNode token = body.path("accessToken");
            if (!current() || !response.successful() || !ChannelHttp.hasText(token)) return null;
            accessToken = token.textValue();
            tokenExpireTime = now + body.path("expireIn").asLong(7200) * 1000;
            return accessToken;
        }

        private PushOutcome sendApiMessage(String target, boolean group, String content) {
            String msgParam;
            try {
                msgParam = new String(ChannelHttp.boundedTextJson(objectMapper, content, 15_000,
                        text -> Map.of("content", text)), StandardCharsets.UTF_8);
            } catch (JsonProcessingException invalid) {
                return PushOutcome.INVALID_MESSAGE;
            }
            String token = token();
            if (!current()) return PushOutcome.CHANNEL_NOT_RUNNING;
            if (token == null) return PushOutcome.AUTH_UNAVAILABLE;
            Map<String, Object> request = Map.of(
                    "msgKey", "sampleText", "msgParam", msgParam, "robotCode", clientId,
                    group ? "openConversationId" : "userIds", group ? target : List.of(target));
            return ChannelHttp.deliver(http.post().uri(group ? GROUP_MESSAGE_URL : USER_MESSAGE_URL)
                    .header("x-acs-dingtalk-access-token", token)
                    .contentType(MediaType.APPLICATION_JSON).bodyValue(request), response -> apiReceipt(response, group));
        }

        private static PushOutcome apiReceipt(ChannelHttp.Response response, boolean group) {
            JsonNode body = response.json();
            String code = body.path("code").asText("");
            if ("unknown.send.result".equals(code)) return PushOutcome.UNKNOWN;
            return response.outcome(ignored -> {
                if (!code.isBlank()) return PushOutcome.PUSH_FAILED;
                if (!group) {
                    // Exactly one user per request: any rejection applies to that target.
                    JsonNode invalid = body.path("invalidStaffIdList");
                    JsonNode limited = body.path("flowControlledStaffIdList");
                    if ((invalid.isArray() && !invalid.isEmpty()) || (limited.isArray() && !limited.isEmpty())) {
                        return PushOutcome.PUSH_FAILED;
                    }
                    if ((!invalid.isMissingNode() && !invalid.isNull() && !invalid.isArray())
                            || (!limited.isMissingNode() && !limited.isNull() && !limited.isArray())) {
                        return PushOutcome.UNKNOWN;
                    }
                }
                return ChannelHttp.hasText(body.path("processQueryKey")) ? PushOutcome.DELIVERED : PushOutcome.UNKNOWN;
            });
        }

        private PushOutcome sendWebhookMessage(String content) {
            URI url = webhook;
            if (url == null) return PushOutcome.NOT_CONFIGURED;
            try {
                if (secret != null && !secret.isBlank()) {
                    String timestamp = Long.toString(System.currentTimeMillis());
                    url = UriComponentsBuilder.fromUri(url).replaceQueryParam("timestamp", timestamp)
                            .replaceQueryParam("sign", calculateSign(timestamp, secret)).build(true).toUri();
                }
            } catch (GeneralSecurityException | IllegalArgumentException invalid) {
                return PushOutcome.NOT_CONFIGURED;
            }
            var request = http.post().uri(url).bodyValue(Map.of("msgtype", "text", "text", Map.of("content", content)));
            return ChannelHttp.deliver(request, response -> response.outcome(result -> {
                JsonNode code = result.json().path("errcode");
                return "-1".equals(code.asText()) ? PushOutcome.UNKNOWN : ChannelHttp.codeOutcome(code);
            }));
        }
    }
}
