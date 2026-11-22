package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.service.SessionSteerService;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** MD-0 reproduction: steer text bypasses SensitiveDataFilter on its way to the model. */
@DisplayName("MD-0 steer filtering")
class OrchestratorEngineSteerFilterTest {
    private static final String FAKE_KEY = "sk-abcdefghijklmnopqrstuvwxyz012345";

    @Test
    @Disabled("MD-0: injectPendingSteers adds the raw in-memory text without SensitiveDataFilter")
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
