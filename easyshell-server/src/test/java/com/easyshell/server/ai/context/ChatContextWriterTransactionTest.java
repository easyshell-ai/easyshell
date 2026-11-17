package com.easyshell.server.ai.context;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatContextWriterTransactionTest {
    static class Transactions extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object tx, TransactionDefinition definition) { }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
    }

    @Test void standaloneWritesReserveUntilCommitAndAppendInsideSameTransaction() {
        var sessions = mock(AiChatSessionRepository.class);
        var messages = mock(AiChatMessageRepository.class);
        var contexts = mock(AiMessageContextService.class);
        var leases = new SessionMutationLease();
        var session = new AiChatSession(); session.setId("s"); session.setUserId(1L);
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(session));
        when(messages.save(any())).thenAnswer(call -> {
            var message = call.getArgument(0, AiChatMessage.class); message.setId(8L); return message;
        });
        doAnswer(call -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertTrue(leases.isHeld("s"));
            return null;
        }).when(contexts).appendLocked("s", 8L);
        var writer = proxy(new AiLegacySessionWriter(sessions, messages, null, contexts, leases));
        writer.saveMessageWithTrustedResults("s", "assistant", "answer", null, null, List.of());
        verify(contexts).appendLocked("s", 8L);
        assertFalse(leases.isHeld("s"));
        try (var run = leases.acquire("s")) {
            assertThrows(BusinessException.class, () -> writer.saveMessageWithTrustedResults(
                    "s", "assistant", "background", null, null, List.of()));
            assertTrue(leases.isHeld("s"));
        }
    }

    @Test void backgroundFailureRollsBackAndReleasesShortLease() {
        var sessions = mock(AiChatSessionRepository.class);
        var contexts = mock(AiMessageContextService.class);
        var leases = new SessionMutationLease();
        var session = new AiChatSession(); session.setId("s");
        when(sessions.findByIdForUpdate("s")).thenReturn(Optional.of(session));
        var writer = proxy(new AiLegacySessionWriter(sessions, mock(AiChatMessageRepository.class), null, contexts, leases));
        assertThrows(IllegalStateException.class, () -> writer.commitBackground("s", ignored -> {
            assertTrue(leases.isHeld("s")); throw new IllegalStateException("background failed");
        }));
        assertFalse(leases.isHeld("s"));
        verify(contexts).requireBackgroundCompatibleLocked("s");
    }

    private AiLegacySessionWriter proxy(AiLegacySessionWriter writer) {
        var factory = new ProxyFactory(writer); factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(new Transactions(), new AnnotationTransactionAttributeSource()));
        return (AiLegacySessionWriter) factory.getProxy();
    }
}
