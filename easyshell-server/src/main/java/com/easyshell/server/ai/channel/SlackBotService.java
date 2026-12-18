package com.easyshell.server.ai.channel;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Lazy;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.security.MessageDigest;

@Slf4j
@Component
public class SlackBotService implements BotChannelService {

    private final ChannelMessageRouter router;

    private volatile Generation active;

    public SlackBotService(@Lazy ChannelMessageRouter router) {
        this.router = router;
    }

    @Override
    public String getChannelKey() {
        return "slack";
    }

    @Override
    public synchronized void start() {
        active = null;
        var settings = router.settings(getChannelKey());
        String webhookUrl = settings.secret("webhook-url");
        if (webhookUrl == null || webhookUrl.isBlank()) {
            log.warn("Slack webhook-url not configured, skipping start");
            return;
        }
        active = new Generation(settings, webhookUrl);
        log.info("Slack bot started (webhook mode)");
    }

    @Override
    public synchronized void stop() {
        active = null;
        log.info("Slack bot stopped");
    }

    @Override
    public Transport activeTransport() {
        return active;
    }

    private final class Generation extends Webhook {
        private final String botToken;

        Generation(ChannelMessageRouter.Settings settings, String url) {
            super(SlackBotService.this, settings, url);
            botToken = settings.secret("bot-token");
        }

        @Override String bounded(String message) { return ChannelHttp.truncateCharacters(message, 40_000); }
        @Override Object payload(String text) { return Map.of("text", text); }
        @Override PushOutcome receipt(ChannelHttp.Response response) {
            return response.status() == 200 && "ok".equals(response.body().strip())
                    ? PushOutcome.DELIVERED : PushOutcome.UNKNOWN;
        }
    }

    public boolean verifySlackSignature(String timestamp, String rawBody, String expectedSignature) {
        var generation = active;
        String botToken = generation == null ? null : generation.botToken;
        if (botToken == null || botToken.isBlank()) {
            log.error("Slack signature verification requested but no signing secret is configured");
            return false;
        }
        try {
            String baseString = "v0:" + timestamp + ":" + rawBody;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(botToken.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] hash = mac.doFinal(baseString.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            String calculated = "v0=" + hexString.toString();
            return active == generation && MessageDigest.isEqual(
                    calculated.getBytes(StandardCharsets.UTF_8),
                    expectedSignature == null ? new byte[0] : expectedSignature.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("Slack signature verification failed");
            return false;
        }
    }

}
