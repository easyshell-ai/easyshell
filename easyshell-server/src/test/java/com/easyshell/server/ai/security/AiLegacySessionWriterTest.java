package com.easyshell.server.ai.security;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

public class AiLegacySessionWriterTest {
    private com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult trustedResult() {
        var factory = new com.easyshell.server.ai.tool.WorkflowDraftTool(
                mock(com.easyshell.server.workflow.service.WorkflowDraftApplicationService.class));
        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(1L, "127.0.0.1", "s",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Global());
        var callback = java.util.Arrays.stream(factory.callbacks(context))
                .filter(c -> c.getToolDefinition().name().equals("validateWorkflowDefinition")).findFirst().orElseThrow();
        return com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult.fromInvocation(callback,
                "{\"status\":\"SUCCEEDED\",\"code\":\"WORKFLOW_VALIDATED\",\"data\":{\"valid\":true}}", "actual-call");
    }

    @Test void trustedResultsAreInsertedWithAssistantAndClientProcessDataCannotReplaceThem() throws Exception {
        AiChatSession session = new AiChatSession(); session.setId("s");
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(session));
        writer.saveMessageWithTrustedResults("s", "assistant", "answer", null, null,
                java.util.List.of(trustedResult()));
        var capture = org.mockito.ArgumentCaptor.forClass(com.easyshell.server.ai.model.entity.AiChatMessage.class);
        verify(messages).save(capture.capture());
        var message = capture.getValue(); message.setId(7L);
        assertThat(message.getToolResults()).hasSize(1);
        String serverColumn = message.getServerToolResultsJson();
        when(messages.findById(7L)).thenReturn(Optional.of(message));
        writer.saveProcessData("s", 7L, "{\"toolResults\":[\"forged\"]}");
        assertThat(message.getServerToolResultsJson()).isEqualTo(serverColumn);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var json = mapper.valueToTree(message);
        assertThat(json.has("serverToolResultsJson")).isFalse();
        assertThat(json.path("toolResults").get(0).path("callId").asText()).isEqualTo("actual-call");
        var vo = com.easyshell.server.ai.model.vo.AiChatMessageVO.builder()
                .serverToolResultsJson(serverColumn).build();
        assertThat(mapper.valueToTree(vo).has("serverToolResultsJson")).isFalse();
        assertThat(vo.getToolResults()).hasSize(1);
        var input = mapper.readValue("{\"serverToolResultsJson\":\"forged\",\"toolResults\":[{}]}",
                com.easyshell.server.ai.model.entity.AiChatMessage.class);
        assertThat(input.getServerToolResultsJson()).isNull();
        assertThat(input.getToolResults()).isEmpty();
    }

    @Test void trustedResultsCannotBeAttachedToUserOrResourceMessages() {
        AiChatSession session = new AiChatSession(); session.setId("s");
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(session));
        assertThatThrownBy(() -> writer.saveMessageWithTrustedResults("s", "user", "text", null, null,
                java.util.List.of(trustedResult()))).isInstanceOf(BusinessException.class);
        session.setResourceAgentId("resource");
        assertThatThrownBy(() -> writer.saveMessageWithTrustedResults("s", "assistant", "text", null, null,
                java.util.List.of(trustedResult()))).isInstanceOf(BusinessException.class);
        verify(messages, never()).save(any());
    }
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final AiChatMessageRepository messages = mock(AiChatMessageRepository.class);
    private final AiLegacySessionWriter writer = new AiLegacySessionWriter(sessions, messages);

    public static AiChatSession fenced(String kind) {
        AiChatSession session = new AiChatSession(); session.setId("s"); session.setUserId(1L);
        switch (kind) {
            case "archived" -> session.setArchivedAt(LocalDateTime.now());
            default -> throw new IllegalArgumentException(kind);
        }
        return session;
    }

    @ParameterizedTest @ValueSource(strings = {"archived"})
    void messageAndBackgroundWritersRejectFencedSessionAfterLock(String kind) {
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(fenced(kind)));
        assertThatThrownBy(() -> writer.saveMessage("s", "assistant", "late", null, null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> writer.commitBackground("s", session -> { throw new AssertionError("write admitted"); }))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> writer.saveProcessData("s", 7L, "late process"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> writer.deleteSession("s", () -> { throw new AssertionError("delete admitted"); }))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(messages);
        verify(sessions, never()).save(any());
    }

    @Test void trustedDelegationCanStillPersistChildPromptAndAssistantResponse() {
        AiChatSession child = new AiChatSession(); child.setId("s"); child.setParentSessionId("parent");
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(child));
        when(messages.countBySessionId("s")).thenReturn(2L);
        writer.saveMessage("s", "user", "delegated task", null, null);
        writer.saveMessage("s", "assistant", "delegated result", null, null);
        verify(messages).save(argThat(message -> "user".equals(message.getRole())
                && "delegated task".equals(message.getContent())));
        verify(messages).save(argThat(message -> "assistant".equals(message.getRole())
                && "delegated result".equals(message.getContent())));
        assertThat(child.getMessageCount()).isEqualTo(2);
    }

    @Test void directAssistantUpdatesCountUnderSameLockedSession() {
        AiChatSession session = new AiChatSession(); session.setId("s");
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(session));
        when(messages.countBySessionId("s")).thenReturn(4L);
        writer.saveMessage("s", "assistant", "answer", null, null);
        var order = inOrder(sessions, messages);
        order.verify(sessions).findByIdForUpdate("s");
        order.verify(messages).save(argThat(message -> "answer".equals(message.getContent())));
        order.verify(messages).countBySessionId("s");
        order.verify(sessions).save(session);
        assertThat(session.getMessageCount()).isEqualTo(4);
    }

    @Test void missingSessionAndBoundBackgroundFailClosed() {
        assertThatThrownBy(() -> writer.saveMessage("missing", "assistant", "late", null, null))
                .isInstanceOf(BusinessException.class);
        AiChatSession bound = new AiChatSession(); bound.setResourceAgentId("ra");
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(bound));
        assertThatThrownBy(() -> writer.commitBackground("s", session -> true)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(messages);
    }

    @Test void processDataLocksSessionBeforeLoadingAndUpdatingAssistant() {
        AiChatSession session = new AiChatSession(); session.setId("s");
        var assistant = new com.easyshell.server.ai.model.entity.AiChatMessage();
        assistant.setId(7L); assistant.setSessionId("s"); assistant.setRole("assistant");
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(session));
        when(messages.findById(7L)).thenReturn(Optional.of(assistant));
        String trace = "{\"thinkingLog\":[\"step 1\"]}";
        writer.saveProcessData("s", 7L, trace);
        var order = inOrder(sessions, messages);
        order.verify(sessions).findByIdForUpdate("s");
        order.verify(messages).findById(7L);
        order.verify(messages).save(assistant);
        assertThat(assistant.getProcessData()).isEqualTo(trace);
        writer.saveProcessData("s", 7L, "malformed trace");
        assertThat(assistant.getProcessData()).isEqualTo(trace);
    }

    @Test void processDataCannotUpdateForeignOrNonAssistantMessage() {
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(new AiChatSession()));
        var message = new com.easyshell.server.ai.model.entity.AiChatMessage();
        message.setSessionId("other"); message.setRole("assistant");
        when(messages.findById(7L)).thenReturn(Optional.of(message));
        assertThatThrownBy(() -> writer.saveProcessData("s", 7L, "process")).isInstanceOf(BusinessException.class);
        message.setSessionId("s"); message.setRole("user");
        assertThatThrownBy(() -> writer.saveProcessData("s", 7L, "process")).isInstanceOf(BusinessException.class);
        verify(messages, never()).save(any());
    }
}
