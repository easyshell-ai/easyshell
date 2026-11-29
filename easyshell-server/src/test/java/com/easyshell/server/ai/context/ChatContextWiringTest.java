package com.easyshell.server.ai.context;

import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiLegacySessionWriter;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.context.annotation.Configuration;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Actual Spring construction/proxy contract without any database or application startup. */
class ChatContextWiringTest {
    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions { }

    @Test void writerModeWriterAndContextServiceWireWithoutCircularDependencies() {
        try (var spring = new AnnotationConfigApplicationContext()) {
            spring.registerBean(AiChatSessionRepository.class, () -> mock(AiChatSessionRepository.class));
            spring.registerBean(AiChatMessageRepository.class, () -> mock(AiChatMessageRepository.class));
            spring.registerBean(AiSessionAccess.class, () -> mock(AiSessionAccess.class));
            spring.registerBean(AiMessageContextRepository.class, () -> mock(AiMessageContextRepository.class));
            spring.registerBean(AttachmentService.class, () -> mock(AttachmentService.class));
            spring.registerBean(AuditLogService.class, () -> mock(AuditLogService.class));
            spring.registerBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
            spring.register(Transactions.class, SessionMutationLease.class, AiMessageContextService.class,
                    AiLegacySessionWriter.class, ChatExecutionModeWriter.class);
            spring.refresh();
            assertNotNull(spring.getBean(AiLegacySessionWriter.class));
            assertNotNull(spring.getBean(ChatExecutionModeWriter.class));
            assertTrue(org.springframework.aop.support.AopUtils.isAopProxy(spring.getBean(AiMessageContextService.class)));
            assertTrue(org.springframework.aop.support.AopUtils.isAopProxy(spring.getBean(AiLegacySessionWriter.class)));
        }
    }
}
