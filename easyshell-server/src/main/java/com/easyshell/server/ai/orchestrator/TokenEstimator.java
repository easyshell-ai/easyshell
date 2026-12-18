package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.config.AgenticConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class TokenEstimator {

    private static final int MESSAGE_OVERHEAD_TOKENS = 4;

    private final AgenticConfigService configService;

    public int estimate(String text) {
        if (text == null || text.isEmpty()) return 0;
        return (int) Math.ceil(text.length() / charsPerToken(configService));
    }

    static double charsPerToken(AgenticConfigService config) {
        double chars = config.getDouble("ai.context.chars-per-token", 3.0);
        return Double.isFinite(chars) && chars >= 0.1 ? chars : 3.0;
    }

    public int estimateMessage(Message message) {
        String content = message.getText();
        return estimate(content) + MESSAGE_OVERHEAD_TOKENS;
    }
}
