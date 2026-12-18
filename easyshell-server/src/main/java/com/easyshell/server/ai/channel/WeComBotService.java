package com.easyshell.server.ai.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Lazy;

import java.util.Map;

@Slf4j
@Component
public class WeComBotService implements BotChannelService {

    private final ChannelMessageRouter router;
    private volatile Webhook active;

    public WeComBotService(@Lazy ChannelMessageRouter router, ObjectMapper objectMapper) {
        this.router = router;
    }

    @Override
    public String getChannelKey() {
        return "wechat-work";
    }

    @Override
    public synchronized void start() {
        active = null;
        var settings = router.settings(getChannelKey());
        String webhookUrl = settings.secret("webhook-url");
        if (webhookUrl == null || webhookUrl.isBlank()) {
            log.warn("WeCom webhook-url not configured, skipping start");
            return;
        }
        active = new Webhook(this, settings, webhookUrl) {
            @Override String bounded(String message) { return ChannelHttp.truncateUtf8(message, 2048); }
            @Override Object payload(String text) { return Map.of("msgtype", "text", "text", Map.of("content", text)); }
            @Override PushOutcome receipt(ChannelHttp.Response response) {
                return ChannelHttp.codeOutcome(response.json().path("errcode"));
            }
        };
        log.info("WeCom bot started (webhook mode)");
    }

    @Override
    public synchronized void stop() {
        active = null;
        log.info("WeCom bot stopped");
    }

    @Override
    public Transport activeTransport() {
        return active;
    }
}
