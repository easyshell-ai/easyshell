package com.easyshell.server.ai.channel;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Lazy;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
public class SlackBotService implements BotChannelService {

    private final ChannelMessageRouter router;

    private volatile String webhookUrl;
    private volatile String botToken;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public SlackBotService(@Lazy ChannelMessageRouter router) {
        this.router = router;
    }

    @Override
    public String getChannelKey() {
        return "slack";
    }

    @Override
    public void start() {
        webhookUrl = router.decryptConfig("ai.channel.slack.webhook-url");
        botToken = router.decryptConfig("ai.channel.slack.bot-token");
        if (webhookUrl == null || webhookUrl.isBlank()) {
            log.warn("Slack webhook-url not configured, skipping start");
            return;
        }
        running.set(true);
        log.info("Slack bot started (webhook mode)");
    }

    @Override
    public void stop() {
        running.set(false);
        log.info("Slack bot stopped");
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public PushOutcome pushMessageWithOutcome(String targetId, String message) {
        if (!running.get()) return PushOutcome.CHANNEL_NOT_RUNNING;
        if (!"webhook".equals(targetId)) return PushOutcome.INVALID_TARGET;
        if (message == null || message.isBlank()) return PushOutcome.INVALID_MESSAGE;
        URI url = ChannelHttp.webhookUri(webhookUrl);
        if (url == null) return PushOutcome.NOT_CONFIGURED;

        String truncated = ChannelHttp.truncateCharacters(message, 40_000);
        return ChannelHttp.exchange(ChannelHttp.create().post().uri(url).bodyValue(Map.of("text", truncated)))
                .outcome(response -> response.status() == 200 && "ok".equals(response.body().strip())
                        ? PushOutcome.DELIVERED : PushOutcome.UNKNOWN);
    }

    public boolean verifySlackSignature(String timestamp, String rawBody, String expectedSignature) {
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
            return MessageDigest.isEqual(
                    calculated.getBytes(StandardCharsets.UTF_8),
                    expectedSignature == null ? new byte[0] : expectedSignature.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("Slack signature verification failed");
            return false;
        }
    }

}
