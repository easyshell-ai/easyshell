package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiChatTimeoutHelperTest {
    @Test
    void onlyReactorTimeoutIsTreatedAsTimeout() {
        assertThat(AiChatService.isTimeout(reactor.core.Exceptions.propagate(new TimeoutException("slow")))).isTrue();
        assertThat(AiChatService.isTimeout(new RuntimeException(new TimeoutException("slow")))).isFalse();
        assertThat(AiChatService.isTimeout(new IllegalStateException("Scope revalidator unavailable"))).isFalse();
        assertThat(AiChatService.isTimeout(new RuntimeException("other"))).isFalse();
    }

    @Test
    void timeoutReturns504AndCancelsTheRun() {
        AtomicBoolean cancelled = new AtomicBoolean();
        assertThatThrownBy(() -> AiChatService.awaitChat(Flux.never(), Duration.ofMillis(100),
                () -> cancelled.set(true)))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(504));
        assertThat(cancelled).isTrue();
    }

    @Test
    void otherFailureIsRethrownUnchanged() {
        IllegalStateException failure = new IllegalStateException("Scope revalidator unavailable");
        assertThatThrownBy(() -> AiChatService.awaitChat(Flux.error(failure), Duration.ofSeconds(1), () -> { }))
                .isSameAs(failure);
    }
}
