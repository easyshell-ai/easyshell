package com.easyshell.server.ai.service;

import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.ChatExecutionModeWriter;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.mockito.Mockito.*;

/** Real registry, session lease, input writer and history projection with controllable execution and storage. */
final class RegisteredChatFixture {
    final AiChatRuns runs = new AiChatRuns();
    final SessionMutationLease leases = new SessionMutationLease();
    final AiChatMessageRepository messages = mock(AiChatMessageRepository.class);
    final OrchestratorEngine engine = mock(OrchestratorEngine.class);
    final AuditLogService audit = mock(AuditLogService.class);
    final AiChatService service;
    final String sid;

    RegisteredChatFixture(String sid) throws ReflectiveOperationException {
        this.sid = sid;
        var users = mock(LiteUserAccess.class);
        when(users.requireActive(anyLong())).thenAnswer(call -> {
            User user = new User();
            user.setId(call.getArgument(0));
            user.setUsername("actor");
            return user;
        });
        var session = new AiChatSession();
        session.setId(sid);
        session.setUserId(1L);
        var sessions = mock(AiChatSessionRepository.class);
        when(sessions.findById(sid)).thenReturn(Optional.of(session));
        when(sessions.findByIdForUpdate(sid)).thenReturn(Optional.of(session));
        var history = new CopyOnWriteArrayList<AiChatMessage>();
        when(messages.findBySessionIdOrderByCreatedAtAsc(sid)).thenReturn(history);
        org.mockito.stubbing.Answer<AiChatMessage> save = call -> {
            AiChatMessage message = call.getArgument(0);
            if (message.getId() == null) {
                message.setId((long) history.size() + 1);
                history.add(message);
            }
            return message;
        };
        when(messages.save(any(AiChatMessage.class))).thenAnswer(save);
        when(messages.saveAndFlush(any(AiChatMessage.class))).thenAnswer(save);
        var access = new AiSessionAccess(sessions, users);
        var attachments = mock(AttachmentService.class);
        var writer = new AiLegacySessionWriter(sessions, messages, attachments, null, leases);
        var filter = mock(SensitiveDataFilter.class);
        when(filter.filter(anyString())).thenAnswer(call -> call.getArgument(0));
        Map<Class<?>, Object> deps = new HashMap<>();
        deps.put(AiChatRuns.class, runs);
        deps.put(SessionMutationLease.class, leases);
        deps.put(AiChatMessageRepository.class, messages);
        deps.put(AiChatSessionRepository.class, sessions);
        deps.put(OrchestratorEngine.class, engine);
        deps.put(AuditLogService.class, audit);
        deps.put(AiSessionAccess.class, access);
        deps.put(AttachmentService.class, attachments);
        deps.put(AiLegacySessionWriter.class, writer);
        deps.put(SensitiveDataFilter.class, filter);
        deps.put(ChatExecutionModeWriter.class, new ChatExecutionModeWriter(writer, messages));
        deps.put(AiMessageContextService.class, new AiMessageContextService(sessions, messages, access,
                mock(AiMessageContextRepository.class), leases, audit, attachments, mock(PlatformTransactionManager.class)));
        var constructor = AiChatService.class.getConstructors()[0];
        service = (AiChatService) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> deps.computeIfAbsent(type, key -> mock(key))).toArray());
        ReflectionTestUtils.setField(service, "liteUsers", users);
    }

    AiChatRequest input(String content) {
        var request = new AiChatRequest();
        request.setSessionId(sid);
        request.setMessage(content);
        return request;
    }

    AiChatRuns.Snapshot await(String runId) {
        service.runEvents(runId, 1L, 0).blockLast(Duration.ofSeconds(5));
        return service.runSnapshot(runId, 1L);
    }
}
