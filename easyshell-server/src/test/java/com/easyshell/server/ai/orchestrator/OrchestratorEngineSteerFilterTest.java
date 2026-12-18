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
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** MD-3 steer masking and STEER_APPLIED emission. */
@DisplayName("MD-3 durable steer delivery")
class OrchestratorEngineSteerFilterTest {
    private static final String FAKE_KEY = "sk-abcdefghijklmnopqrstuvwxyz012345";

    @Test
    void persistedSteerIsMaskedBeforeTheModelSeesIt() throws Exception {
        ChatSteerService steers = mock(ChatSteerService.class);
        when(steers.claimPending("chat_1")).thenReturn(List.of(
                new ChatSteerService.SteerItem(7L, 70L, "please use api_key=" + FAKE_KEY)));
        OrchestratorEngine engine = engine(steers);
        List<Message> messages = new ArrayList<>();

        var claimed = engine.injectPendingSteers("chat_1", messages);

        assertThat(claimed).hasSize(1);
        assertThat(messages).hasSize(1);
        String text = ((UserMessage) messages.get(0)).getText();
        assertThat(text).doesNotContain(FAKE_KEY).contains("***");
        var frozen = ContinuationPayload.forSuspension(messages).get(0);
        assertThat(frozen.userMessageId()).isEqualTo(70L);
        assertThat(frozen.text()).isNull();
        verify(steers).claimPending("chat_1");
    }

    @Test
    void lateDrainMessagesUseTheSameMasking() throws Exception {
        OrchestratorEngine engine = engine(null);
        List<Message> messages = new ArrayList<>();

        engine.appendSteerMessages(messages, List.of("password=hunter2", "AKIAABCDEFGHIJKLMNOP"));

        assertThat(messages).hasSize(2);
        assertThat(((UserMessage) messages.get(0)).getText()).doesNotContain("hunter2").contains("password=***");
        assertThat(((UserMessage) messages.get(1)).getText()).doesNotContain("AKIAABCDEFGHIJKLMNOP").contains("***");
    }

    @Test
    void phaseBPublishesOriginalTextWithStableMessageId() throws Exception {
        ChatSteerService steers = mock(ChatSteerService.class);
        var item = new ChatSteerService.SteerItem(7L, 70L, "original token=" + FAKE_KEY);
        when(steers.confirmDelivered(List.of(item))).thenReturn(List.of(item));
        OrchestratorEngine engine = engine(steers);

        List<AgentEvent> emitted = Flux.<AgentEvent>create(sink -> {
            engine.applySteerPhaseB(List.of(item), sink);
            sink.complete();
        }).collectList().block();

        assertThat(emitted).hasSize(1);
        AgentEvent event = emitted.get(0);
        assertThat(event.getType()).isEqualTo(AgentEvent.Type.STEER_APPLIED);
        assertThat(event.getMessageId()).isEqualTo(70L);
        assertThat(event.getContent()).isEqualTo("original token=" + FAKE_KEY);
        verify(steers).confirmDelivered(List.of(item));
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

    private static OrchestratorEngine engine(ChatSteerService steers) throws Exception {
        Constructor<?> constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        Class<?>[] types = constructor.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (ChatSteerService.class.equals(types[i])) args[i] = steers;
            else args[i] = mock(types[i]);
        }
        constructor.setAccessible(true);
        return (OrchestratorEngine) constructor.newInstance(args);
    }
}
