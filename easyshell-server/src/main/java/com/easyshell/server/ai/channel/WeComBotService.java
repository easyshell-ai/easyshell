package com.easyshell.server.ai.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Lazy;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
public class WeComBotService implements BotChannelService {

    private final ChannelMessageRouter router;
    private final ObjectMapper objectMapper;

    private volatile String webhookUrl;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public WeComBotService(@Lazy ChannelMessageRouter router, ObjectMapper objectMapper) {
        this.router = router;
        this.objectMapper = objectMapper;
    }

    @Override
    public String getChannelKey() {
        return "wechat-work";
    }

    @Override
    public void start() {
        webhookUrl = router.decryptConfig("ai.channel.wechat-work.webhook-url");
        if (webhookUrl == null || webhookUrl.isBlank()) {
            log.warn("WeCom webhook-url not configured, skipping start");
            return;
        }
        running.set(true);
        log.info("WeCom bot started (webhook mode)");
    }

    @Override
    public void stop() {
        running.set(false);
        log.info("WeCom bot stopped");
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

        String truncated = ChannelHttp.truncateUtf8(message, 2048);
        return ChannelHttp.exchange(ChannelHttp.create().post().uri(url)
                        .bodyValue(Map.of("msgtype", "text", "text", Map.of("content", truncated))))
                .outcome(response -> ChannelHttp.codeOutcome(response.json().path("errcode")));
    }
}
