package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class RepeatedToolCallGuardTest {
    private final AiChatQuestionService questions = mock(AiChatQuestionService.class);
    private final AiToolContext context = new AiToolContext(1L, "ip", "session", new AiToolContext.Global());

    @Test
    void thirdIdenticalCallAsksAndStopEndsTheTurn() {
        when(questions.ask(any(), anyString(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any()))
                .thenReturn("{\"values\":[\"Stop\"]}");
        var guard = new RepeatedToolCallGuard(3, Set.of());
        assertThat(guard.check("createTask", "{\"b\":2,\"a\":1}", context, questions).stop()).isFalse();
        assertThat(guard.check("createTask", "{\"a\":1,\"b\":2}", context, questions).stop()).isFalse();
        var decision = guard.check("createTask", "{\"a\":1,\"b\":2}", context, questions);
        assertThat(decision.stop()).isTrue();
        assertThat(decision.message()).contains("stopped the repeated tool call");
        verify(questions).ask(eq(context), contains("Continue or stop?"), eq(List.of("Continue", "Stop")),
                eq(false), eq(false), eq(false), isNull());
    }

    @Test
    void alternatingAbCallsStillTriggerOnEachThirdOccurrence() {
        when(questions.ask(any(), anyString(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any()))
                .thenReturn("{\"values\":[\"Continue\"]}");
        var guard = new RepeatedToolCallGuard(3, Set.of());
        for (int i = 0; i < 2; i++) {
            assertThat(guard.check("a", "{}", context, questions).stop()).isFalse();
            assertThat(guard.check("b", "{}", context, questions).stop()).isFalse();
        }
        assertThat(guard.check("a", "{}", context, questions).stop()).isFalse();
        assertThat(guard.check("b", "{}", context, questions).stop()).isFalse();
        verify(questions, times(2)).ask(any(), anyString(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any());
    }

    @Test
    void continuesOnlyAfterTheCurrentOrLegacyContinueChoice() {
        assertThat(RepeatedToolCallGuard.choseContinue("{\"answer\":{\"values\":[\"Continue\"]}}")).isTrue();
        assertThat(RepeatedToolCallGuard.choseContinue("{\"answer\":{\"values\":[\"继续\"]}}")).isTrue();
        assertThat(RepeatedToolCallGuard.choseContinue("{\"answer\":{\"values\":[\"Stop\"]}}")).isFalse();
        assertThat(RepeatedToolCallGuard.choseContinue("{\"answer\":{\"values\":[\"停止\"]}}")).isFalse();
    }

    @Test
    void whitelistedQueriesAndDisabledThresholdNeverAsk() {
        var whitelisted = new RepeatedToolCallGuard(3, Set.of("getTaskResult"));
        var disabled = new RepeatedToolCallGuard(0, Set.of());
        for (int i = 0; i < 5; i++) {
            assertThat(whitelisted.check("getTaskResult", "{}", context, questions).stop()).isFalse();
            assertThat(disabled.check("createTask", "{}", context, questions).stop()).isFalse();
        }
        verifyNoInteractions(questions);
    }

    @Test
    void aNewGuardStartsAFreshTurn() {
        when(questions.ask(any(), anyString(), any(), anyBoolean(), anyBoolean(), anyBoolean(), any()))
                .thenReturn("{\"values\":[\"继续\"]}");
        var first = new RepeatedToolCallGuard(3, Set.of());
        first.check("x", "{}", context, questions);
        first.check("x", "{}", context, questions);
        first.check("x", "{}", context, questions);
        var second = new RepeatedToolCallGuard(3, Set.of());
        assertThat(second.check("x", "{}", context, questions).stop()).isFalse();
    }
}
