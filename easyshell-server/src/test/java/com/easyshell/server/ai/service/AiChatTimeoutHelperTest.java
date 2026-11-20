package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

class AiChatTimeoutHelperTest {
    @Test
    void onlyReactorTimeoutIsTreatedAsTimeout() {
        assertThat(AiChatService.isTimeout(new TimeoutException("slow"))).isTrue();
        assertThat(AiChatService.isTimeout(new RuntimeException(new TimeoutException("slow")))).isTrue();
        assertThat(AiChatService.isTimeout(new IllegalStateException("Scope revalidator unavailable"))).isFalse();
        assertThat(AiChatService.isTimeout(new RuntimeException("other"))).isFalse();
    }
}
