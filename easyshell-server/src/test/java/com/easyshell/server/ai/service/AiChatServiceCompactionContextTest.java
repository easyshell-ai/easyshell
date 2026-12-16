package com.easyshell.server.ai.service;

import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.ChatContextCompactionService;
import com.easyshell.server.ai.context.ModelHistory;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.orchestrator.TokenEstimator;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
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

    @Test void hardTrimBudgetsOnlyTheSafeFallbackAndKeepsTheCurrentQuestion() {
        var all = List.of(message(1, "user", "old"), message(2, "assistant", "ordinary"),
                message(3, "user", "lookup"), message(4, "assistant", "WITHDRAWN"),
                message(5, "user", "current"));
        when(depend(ModelHistory.class).excluded(all)).thenReturn(Set.of(4L));
        when(depend(ChatModelFactory.class).getContextWindowSize("p")).thenReturn(6);
        when(depend(TokenEstimator.class).estimateMessage(any(Message.class))).thenReturn(1);

        List<Message> built = ReflectionTestUtils.invokeMethod(service, "buildMessages", all, "p", 1L, "s");

        assertThat(built).extracting(Message::getText).containsExactly("ordinary", "lookup", "current");
        assertThat(all.get(3).getContent()).isEqualTo("WITHDRAWN");
    }

    @Test void finalTextOnlySegmentPersistsItsRestrictionWithoutAConnectorOrANewToolEvent() {
        var request = new OrchestratorRequest();
        request.setSessionId("s");
        request.setUserId(1L);
        request.setSiteInteractive(true);
        Supplier<Flux<String>> work = () -> {
            request.setRetrievalOnly(true);
            request.getRun().recordToolCall("first", "searchKnowledge", "{}");
            request.getRun().resetSegmentAfterSeal(24L);
            request.getRun().append("answer for display");
            return Flux.empty();
        };
        Flux<?> source = ReflectionTestUtils.invokeMethod(service, "withSessionActor", "s", request, "actor", work);
        source.blockLast();

        var data = ArgumentCaptor.forClass(String.class);
        verify(depend(AiLegacySessionWriter.class)).saveRunMessageWithTrustedResults(eq("s"), eq("assistant"),
                eq("answer for display"), isNull(), isNull(), any(), data.capture());
        assertThat(ChatMessageServerSegments.displayOnly(data.getValue())).isTrue();
        assertThat(data.getValue()).doesNotContain("answer for display");
    }

    @Test void currentContinuationReplaysOnlyActiveUserTextAndEmptyCallEnvelopes() {
        var active = List.of(message(1, "user", "question"), message(2, "assistant", "WITHDRAWN"));
        when(depend(AiMessageContextService.class).activeMessages("s", 1L)).thenReturn(active);
        var row = mock(AiChatContinuationService.Row.class);
        when(row.sessionId()).thenReturn("s");
        when(row.userId()).thenReturn(1L);
        var payload = mock(ContinuationPayload.class);
        when(payload.turnState()).thenReturn(new ContinuationPayload.TurnState(
                true, null, null, false, null, true, false, null));
        var call = new ContinuationPayload.ToolCallPayload("c1", "function", "readSiteRecord", "WITHDRAWN_ARGS");
        var result = new ContinuationPayload.ToolResponsePayload("c1", "readSiteRecord", "WITHDRAWN_DATA");
        when(payload.messages()).thenReturn(List.of(
                new ContinuationPayload.MessagePayload("user", "<conversation-checkpoint>WITHDRAWN", List.of(), List.of(), null),
                new ContinuationPayload.MessagePayload("user", "question", List.of(), List.of(), null),
                new ContinuationPayload.MessagePayload("assistant", "WITHDRAWN", List.of(), List.of(), null),
                new ContinuationPayload.MessagePayload("assistant", "WITHDRAWN", List.of(call), List.of(), null, "WITHDRAWN"),
                new ContinuationPayload.MessagePayload("tool", null, List.of(), List.of(result), null)));

        List<Message> replay = ReflectionTestUtils.invokeMethod(service, "resumeMessages", payload, row);

        assertThat(replay).hasSize(3);
        assertThat(replay.get(0).getText()).isEqualTo("question");
        var envelope = (AssistantMessage) replay.get(1);
        assertThat(envelope.getText()).isNullOrEmpty();
        assertThat(envelope.getReasoning()).isEmpty();
        assertThat(envelope.getToolCalls()).singleElement().satisfies(tool -> {
            assertThat(tool.id()).isEqualTo("c1");
            assertThat(tool.arguments()).isEqualTo("{}");
        });
        var receipt = ((ToolResponseMessage) replay.get(2)).getResponses().get(0);
        assertThat(receipt.id()).isEqualTo("c1");
        assertThat(receipt.responseData()).contains("MATERIAL_UNAVAILABLE").doesNotContain("WITHDRAWN");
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
