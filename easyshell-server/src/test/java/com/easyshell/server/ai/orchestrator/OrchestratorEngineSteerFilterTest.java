package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatQueueItemVO;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.ChatSteerService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.Message;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** MD-3 steer masking and STEER_APPLIED emission. */
@DisplayName("MD-3 durable steer delivery")
class OrchestratorEngineSteerFilterTest {
    private static final String FAKE_KEY = "sk-abcdefghijklmnopqrstuvwxyz012345";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void claimsMaskModelTextButPreserveOriginalReceiptAfterConfirmation(boolean closing) {
        var steers = mock(ChatSteerService.class);
        var item = new ChatSteerService.SteerItem(7L, 70L, "please use api_key=" + FAKE_KEY, null, null);
        var items = List.of(item);
        var claim = new ChatSteerService.ClaimResult(null, items);
        if (closing) when(steers.closeAndClaim(eq("chat_1"), any())).thenReturn(claim);
        else when(steers.claimPending(eq("chat_1"), any())).thenReturn(claim);
        when(steers.confirmDelivered(items)).thenReturn(items);
        var request = new OrchestratorRequest();
        request.setSessionId("chat_1");
        request.setRun(new OrchestrationRun());
        var delivery = new TurnSteers(steers, new com.easyshell.server.ai.security.SensitiveDataFilter());
        List<Message> messages = new ArrayList<>();
        var events = Flux.<AgentEvent>create(sink -> {
            assertThat(delivery.claim(request, 2, messages, sink, closing)).isTrue();
            verify(steers, never()).confirmDelivered(any());
            delivery.confirm(sink);
            sink.complete();
        }).collectList().block();

        assertThat(messages).singleElement().satisfies(message ->
                assertThat(message.getText()).doesNotContain(FAKE_KEY).contains("***"));
        var frozen = ContinuationPayload.forSuspension(messages).get(0);
        assertThat(frozen.userMessageId()).isEqualTo(70L);
        assertThat(frozen.text()).isNull();
        assertThat(events).extracting(AgentEvent::getType)
                .containsExactly(AgentEvent.Type.STEER_ADMITTED, AgentEvent.Type.STEER_APPLIED);
        assertThat(events.get(1).getMessageId()).isEqualTo(70L);
        assertThat(events.get(1).getContent()).isEqualTo(item.text());
        verify(steers).confirmDelivered(items);
    }

    @Test
    void steerEndpointPassesTheWholeAiChatRequestToThePersistentService() throws Exception {
        AiChatService chat = chatService();
        ChatSteerService steers = mock(ChatSteerService.class);
        AiSessionAccess access = mock(AiSessionAccess.class);
        AiChatSession session = new AiChatSession();
        session.setId("chat_1");
        session.setUserId(9L);
        ReflectionTestUtils.setField(chat, "chatSteers", steers);
        ReflectionTestUtils.setField(chat, "sessionAccess", access);
        when(access.requireRunnable("chat_1", 9L)).thenReturn(session);
        AiChatRequest request = new AiChatRequest();
        request.setSessionId("chat_1");
        request.setMessage("hello");
        var expected = new AiChatQueueItemVO(1, "chat_1", "hello", "PENDING", "steer", 0, null, null);
        when(steers.offer(eq("chat_1"), eq(request), eq(9L), eq("127.0.0.1"))).thenReturn(expected);

        var result = chat.steer("chat_1", 9L, request, "127.0.0.1");

        assertThat(result).isSameAs(expected);
        assertThat(request.getSessionId()).isEqualTo("chat_1");
        verify(steers).offer("chat_1", request, 9L, "127.0.0.1");
    }

    private static AiChatService chatService() throws Exception {
        Constructor<?> constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        Map<Class<?>, Object> dependencies = new HashMap<>();
        Class<?>[] types = constructor.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            args[i] = dependencies.computeIfAbsent(types[i], type -> mock(type));
        }
        constructor.setAccessible(true);
        return (AiChatService) constructor.newInstance(args);
    }

}
