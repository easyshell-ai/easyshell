package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.service.SessionSteerService;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.security.AiSessionAccess;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** MD-0 reproduction: steer text bypasses SensitiveDataFilter on its way to the model. */
@DisplayName("MD-0 steer filtering")
class OrchestratorEngineSteerFilterTest {
    private static final String FAKE_KEY = "sk-abcdefghijklmnopqrstuvwxyz012345";

    @Test
    void injectedSteerIsMaskedBeforeTheModelSeesIt() throws Exception {
        SessionSteerService steer = new SessionSteerService();
        steer.enqueue("chat_1", "please use api_key=" + FAKE_KEY);
        OrchestratorEngine engine = engine(steer);
        List<Message> messages = new ArrayList<>();

        Method inject = OrchestratorEngine.class.getDeclaredMethod("injectPendingSteers", String.class, List.class);
        inject.setAccessible(true);
        inject.invoke(engine, "chat_1", messages);

        assertThat(messages).hasSize(1);
        String text = ((UserMessage) messages.get(0)).getText();
        assertThat(text).doesNotContain(FAKE_KEY).contains("***");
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
    void steerHistoryKeepsTheOriginalTextWhileTheModelCopyIsMasked() throws Exception {
        AiChatService chat = chatService();
        AiChatRuns runs = mock(AiChatRuns.class);
        AiLegacySessionWriter writer = mock(AiLegacySessionWriter.class);
        AiSessionAccess access = mock(AiSessionAccess.class);
        SessionSteerService steer = new SessionSteerService();
        steer.open("chat_1");
        ReflectionTestUtils.setField(chat, "chatRuns", runs);
        ReflectionTestUtils.setField(chat, "legacyWriter", writer);
        ReflectionTestUtils.setField(chat, "sessionAccess", access);
        ReflectionTestUtils.setField(chat, "steerQueue", steer);
        when(runs.latest("chat_1")).thenReturn(new AiChatRuns.Snapshot(
                "run-1", "chat_1", "RUNNING", 0, 0, "", false, List.of(), "PROCESS_LOCAL"));
        String original = "rotate this token=" + FAKE_KEY;

        chat.steer("chat_1", 9L, original);

        verify(writer).saveUserMessage("chat_1", original, List.of(), 9L, null);
        List<Message> modelMessages = new ArrayList<>();
        engine(null).appendSteerMessages(modelMessages, steer.drain("chat_1"));
        assertThat(((UserMessage) modelMessages.get(0)).getText()).doesNotContain(FAKE_KEY).contains("***");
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

    private static OrchestratorEngine engine(SessionSteerService steer) throws Exception {
        Constructor<?> constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        Class<?>[] types = constructor.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (SessionSteerService.class.equals(types[i])) args[i] = steer;
        }
        constructor.setAccessible(true);
        return (OrchestratorEngine) constructor.newInstance(args);
    }
}
