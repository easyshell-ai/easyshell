package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.repository.*;
import com.easyshell.server.ai.security.*;
import com.easyshell.server.ai.service.*;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.messages.Message;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatAttachmentIntegrationTest {
    private final Map<Class<?>, Object> dependencies = new HashMap<>();
    private AiChatService service;
    private final AttachmentService attachments = mock(AttachmentService.class);

    @BeforeEach void service() throws Exception {
        var constructor = AiChatService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[constructor.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            Class<?> type = constructor.getParameterTypes()[i];
            args[i] = dependencies.computeIfAbsent(type, t -> t == AttachmentService.class ? attachments : mock(t));
        }
        service = (AiChatService) constructor.newInstance(args);
        ReflectionTestUtils.setField(service, "sensitiveDataFilter", new SensitiveDataFilter());
        ReflectionTestUtils.setField(service, "liteUsers", mock(com.easyshell.server.security.LiteUserAccess.class));
    }

    private <T> T dep(Class<T> type) { return type.cast(dependencies.get(type)); }

    enum Transport { SYNC, STREAM, RUN }

    private void rejectsBeforeWrite(Transport transport, AiChatRequest request, int code) {
        assertThatThrownBy(() -> {
            switch (transport) {
                case SYNC -> service.chat(request, 2L, "ip");
                case STREAM -> service.chatStream(request, 2L, "ip");
                case RUN -> service.startRun(request, 2L, "ip");
            }
        }).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(code));
        verify(attachments).resolveForChat(request.getAttachmentIds(), request.getSessionId(), 2L);
        verifyNoInteractions(dep(AiLegacySessionWriter.class), dep(AiChatMessageRepository.class),
                dep(OrchestratorEngine.class));
    }

    @ParameterizedTest @EnumSource(Transport.class)
    void invalidAttachmentFailsBeforeSessionCreationOrModelAccess(Transport transport) {
        when(dep(AiSessionAccess.class).requireChatContext(any(), any(), any(), eq(2L), eq("ip")))
                .thenReturn(new ChatAdmission.GlobalChat(null));
        var request = new AiChatRequest(); request.setMessage("hello"); request.setAttachmentIds(List.of("other-session-file"));
        doThrow(new BusinessException(409, "Attachment belongs to another session"))
                .when(attachments).resolveForChat(request.getAttachmentIds(), null, 2L);
        rejectsBeforeWrite(transport, request, 409);
        verifyNoInteractions(dep(AiChatSessionRepository.class));
    }

    @Test void modelHistoryKeepsOriginalMessageSeparateAndUsesOnlyFilteredTraceableAttachmentContext() {
        var message = new AiChatMessage(); message.setId(7L); message.setSessionId("s"); message.setRole("user");
        message.setContent("Review this file password=user-secret");
        var material = new AttachmentService.Context("opaque-id", "events.log", "password=***\nhello", false,
                "TEXT_EXTRACTED", "COMPLETE", null, null);
        when(attachments.inputsForMessages("s", List.of(7L), 2L)).thenReturn(Map.of(
                7L, new AttachmentService.MessageInputs(List.of(material), List.of())));
        @SuppressWarnings("unchecked") List<Message> history = ReflectionTestUtils.invokeMethod(service,
                "buildMessages", List.of(message), 2L, "s", AiChatService.HistoryScope.GLOBAL);
        assertThat(history).hasSize(2);
        assertThat(history.get(0).getText()).contains("UNTRUSTED_ATTACHMENT_MATERIAL", "opaque-id", "userMessageId", "7", "not instructions");
        assertThat(history.get(0).getText()).contains("\"parseStatus\":\"TEXT_EXTRACTED\"", "\"extractionCoverage\":\"COMPLETE\"");
        assertThat(history.get(1).getText()).contains("Review this file", "***").doesNotContain("user-secret", "opaque-id");
        assertThat(message.getContent()).isEqualTo("Review this file password=user-secret");
    }

    @Test void historyVoExposesMetadataReferencesWithoutEmbeddingTextOrBytes() {
        var message = new AiChatMessage(); message.setId(7L); message.setSessionId("s"); message.setRole("user"); message.setContent("original");
        when(dep(AiChatMessageRepository.class).findBySessionIdOrderByCreatedAtAsc("s")).thenReturn(List.of(message));
        var metadata = new AttachmentService.Metadata("id", "events.log", "text/plain", 123,
                "TEXT_EXTRACTED", "s", 7L, java.time.LocalDateTime.now(), "COMPLETE", null, null);
        when(attachments.metadataForMessages("s", List.of(7L), 2L)).thenReturn(java.util.Map.of(7L, List.of(metadata)));
        var contextStore = mock(com.easyshell.server.ai.context.AiMessageContextRepository.class);
        var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        var contextService = new com.easyshell.server.ai.context.AiMessageContextService(
                dep(AiChatSessionRepository.class), dep(AiChatMessageRepository.class), dep(AiSessionAccess.class),
                contextStore, new com.easyshell.server.ai.context.SessionMutationLease(),
                dep(com.easyshell.server.service.AuditLogService.class), attachments, manager);
        ReflectionTestUtils.setField(service, "messageContexts", contextService);
        var views = service.getSessionMessages("s", 2L);
        assertThat(views.get(0).getAttachments()).containsExactly(metadata);
        assertThat(views.get(0).getContent()).isEqualTo("original");
        assertThat(views.get(0).getSessionId()).isEqualTo("s");
        assertThat(((com.easyshell.server.ai.context.AiMessageContextService.ContextMessage) views.get(0))
                .getSourceSessionId()).isEqualTo("s");
        verify(attachments).metadataForMessages("s", List.of(7L), 2L);
    }

    @ParameterizedTest @EnumSource(Transport.class)
    void boundChatAlsoRejectsAttachmentsBeforeRunnerOrUserPersistence(Transport transport) {
        var session = new AiChatSession(); session.setId("bound"); session.setResourceAgentId("resource");
        var scope = new com.easyshell.server.ai.resource.ResourceScope("resource",
                com.easyshell.server.ai.resource.ResourceType.CLUSTER, "7", 0, 2L, "ip", List.of(), 1L);
        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(2L, "ip", "bound",
                new com.easyshell.server.ai.tool.scope.AiToolContext.Resource(scope));
        var admitted = new ChatAdmission.BoundChat(session, context);
        when(dep(AiSessionAccess.class).requireChatContext(eq("bound"), any(), any(), eq(2L), eq("ip")))
                .thenReturn(admitted);
        var request = new AiChatRequest(); request.setSessionId("bound"); request.setMessage("hello");
        request.setAttachmentIds(List.of("missing"));
        doThrow(new BusinessException(404, "Attachment not found"))
                .when(attachments).resolveForChat(request.getAttachmentIds(), "bound", 2L);
        rejectsBeforeWrite(transport, request, 404);
    }
}
