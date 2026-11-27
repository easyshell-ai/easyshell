package com.easyshell.server.ai.service;

import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.context.ChatContextCompactionService;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.TokenEstimator;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Model-context reconstruction: checkpoint first, then only the raw tail. */
class AiChatServiceCompactionContextTest {

    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private AiChatService service;
    private ChatContextCompactionService compaction;
    private AttachmentService attachments;

    @BeforeEach
    void setUp() throws Exception {
        var constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] args = Arrays.stream(constructor.getParameterTypes())
                .map(type -> dependencies.computeIfAbsent(type, key -> mock(key))).toArray();
        service = (AiChatService) constructor.newInstance(args);
        compaction = depend(ChatContextCompactionService.class);
        attachments = depend(AttachmentService.class);
        ReflectionTestUtils.setField(service, "sessionAccess", mock(AiSessionAccess.class));
        when(depend(SensitiveDataFilter.class).filter(anyString())).thenAnswer(call -> call.getArgument(0));
        when(depend(AgenticConfigService.class)
                .getDouble(anyString(), anyDouble())).thenReturn(0.3);
        when(depend(TokenEstimator.class).estimate(anyString())).thenReturn(1);
        when(depend(ChatModelFactory.class).getContextWindowSize("p")).thenReturn(100_000);
        when(attachments.contextForMessage(anyString(), anyLong(), anyLong())).thenReturn(List.of());
        when(attachments.mediaForMessage(anyString(), anyLong(), anyLong())).thenReturn(List.of());
    }

    private <T> T depend(Class<T> type) { return type.cast(dependencies.get(type)); }

    @SuppressWarnings("unchecked")
    @Test void checkpointReplacesCoveredMessagesAndKeepsTheLatestUserTurn() {
        List<AiChatMessage> all = List.of(
                message(1, "user", "old request"),
                message(2, "assistant", "old answer"),
                message(3, "user", "kept request"),
                message(4, "assistant", "kept answer"),
                message(5, "user", "current request"));
        List<AiChatMessage> tail = all.subList(2, 5);
        when(compaction.checkpointContext("s", all, 1L)).thenReturn(
                new ChatContextCompactionService.CheckpointContext(
                        "<conversation-checkpoint><summary>old facts</summary></conversation-checkpoint>",
                        tail));

        List<Message> built = ReflectionTestUtils.invokeMethod(service, "buildMessages", all, "p", 1L, "s");

        assertThat(built).hasSize(4);
        assertThat(built.get(0).getText()).contains("<conversation-checkpoint>", "old facts");
        assertThat(built.subList(1, built.size())).extracting(Message::getText)
                .containsExactly("kept request", "kept answer", "current request");
        assertThat(built.get(built.size() - 1).getText()).isEqualTo("current request");
    }

    @SuppressWarnings("unchecked")
    @Test void noCheckpointUsesTheFullActiveHistory() {
        List<AiChatMessage> all = List.of(
                message(1, "user", "one"),
                message(2, "assistant", "two"),
                message(3, "user", "three"));
        when(compaction.checkpointContext("s", all, 1L)).thenReturn(null);

        List<Message> built = ReflectionTestUtils.invokeMethod(service, "buildMessages", all, "p", 1L, "s");

        assertThat(built).extracting(Message::getText).containsExactly("one", "two", "three");
    }

    private static AiChatMessage message(long id, String role, String content) {
        AiChatMessage message = new AiChatMessage();
        message.setId(id);
        message.setSessionId("s");
        message.setRole(role);
        message.setContent(content);
        return message;
    }
}
