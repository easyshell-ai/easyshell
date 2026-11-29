package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.agent.*;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.*;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class AgentDefinitionAuditTest {
    @Test void slotChangesAuditStableKeyAndInvalidateOnlyAfterCommit() throws Exception {
        var service = mock(AgentDefinitionSettingsService.class);
        var factory = mock(ChatModelFactory.class);
        var ctor = AgentDefinitionController.class.getConstructors()[0];
        Object[] args = new Object[ctor.getParameterCount()];
        for (int i = 0; i < args.length; i++) args[i] = ctor.getParameterTypes()[i] == AgentDefinitionSettingsService.class ? service
                : ctor.getParameterTypes()[i] == ChatModelFactory.class ? factory : mock(ctor.getParameterTypes()[i]);
        var controller = (AgentDefinitionController) ctor.newInstance(args);
        var users = mock(LiteUserAccess.class);
        var audit = mock(AuditLogService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "users", users);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "audit", audit);
        var user = new User(); user.setId(2L); user.setUsername("actual");
        when(users.requireActive((org.springframework.security.core.Authentication) null)).thenReturn(user);
        TransactionSynchronizationManager.initSynchronization();
        try {
            controller.resetDefault("expert");
            verify(service).reset("expert");
            verify(audit).logSync(2L, "actual", "RESET_AI_AGENT", "ai_agent_slot", "expert", null, null, "success");
            verifyNoInteractions(factory);
            for (var sync : TransactionSynchronizationManager.getSynchronizations()) sync.afterCommit();
            verify(factory).invalidateCache();
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
        reset(factory);
        doThrow(new IllegalStateException("audit unavailable")).when(audit)
                .logSync(any(), any(), any(), any(), any(), any(), any(), any());
        assertThrows(IllegalStateException.class, () -> controller.resetDefault("expert"));
        verifyNoInteractions(factory);
    }

    @Test void retiredCrudCannotWriteOrEmitSuccessAuditOrInvalidateCache() throws Exception {
        var repository=mock(AgentDefinitionRepository.class);var factory=mock(ChatModelFactory.class);
        var ctor=AgentDefinitionController.class.getConstructors()[0];Object[] args=new Object[ctor.getParameterCount()];
        for(int i=0;i<args.length;i++) args[i]=ctor.getParameterTypes()[i]==AgentDefinitionRepository.class ? repository
                : ctor.getParameterTypes()[i]==ChatModelFactory.class ? factory : mock(ctor.getParameterTypes()[i]);
        var controller=(AgentDefinitionController)ctor.newInstance(args);
        var users=mock(LiteUserAccess.class);var audit=mock(AuditLogService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"users",users);
        org.springframework.test.util.ReflectionTestUtils.setField(controller,"audit",audit);
        var user=new User();user.setId(2L);user.setUsername("actual");when(users.requireActive((org.springframework.security.core.Authentication)null)).thenReturn(user);
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThrows(com.easyshell.server.common.exception.BusinessException.class, () -> controller.toggle(7L));
            assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
            for(var sync:TransactionSynchronizationManager.getSynchronizations()) sync.afterCommit();
            verifyNoInteractions(repository, audit, factory);
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
    }
}
