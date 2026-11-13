package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.SetupStateRepository;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.SystemConfigRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.util.Optional;

class SetupServiceTest {
    private final SetupStateRepository state = mock(SetupStateRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final UserRefreshGenerationRepository generations = mock(UserRefreshGenerationRepository.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final AgentRepository agents = mock(AgentRepository.class);
    private final SystemConfigRepository configs = mock(SystemConfigRepository.class);
    private final SetupService service = new SetupService(state, users, generations, passwords, audit, identities, agents, configs);

    @BeforeEach
    void configure() {
        ReflectionTestUtils.setField(service, "setupToken", "synthetic-setup-proof");
        when(users.saveAndFlush(any())).thenAnswer(call -> {
            User user = call.getArgument(0); user.setId(7L); return user;
        });
        when(configs.findByConfigKey("server.external-url")).thenReturn(Optional.empty());
    }

    @Test
    void completedMissingProofAndLegacyUsersCannotCreateAccounts() {
        when(state.lock()).thenReturn(true);
        assertEquals(409, assertThrows(BusinessException.class, () -> complete("synthetic-setup-proof")).getCode());
        when(state.lock()).thenReturn(false);
        ReflectionTestUtils.setField(service, "setupToken", "");
        assertEquals(503, assertThrows(BusinessException.class, () -> complete("anything")).getCode());
        ReflectionTestUtils.setField(service, "setupToken", "synthetic-setup-proof");
        assertEquals(403, assertThrows(BusinessException.class, () -> complete("wrong")).getCode());
        when(state.hasAnyUser()).thenReturn(true);
        assertEquals(409, assertThrows(BusinessException.class, () -> complete("synthetic-setup-proof")).getCode());
        verifyNoInteractions(users, passwords, generations, audit);
    }

    @Test
    void completionInitializesIdentityAuditsAndClosesInstaller() {
        complete("synthetic-setup-proof");
        var order = inOrder(state, users, generations, audit);
        order.verify(state).lock();
        order.verify(state).hasAnyUser();
        order.verify(users).saveAndFlush(any());
        order.verify(generations).initialize(7L);
        order.verify(audit).logSync(7L, "first-user", "SETUP_COMPLETE", "user", "7", null, "192.0.2.1", "success");
        order.verify(state).complete();
    }

    @Test
    void auditFailureDoesNotMarkSetupComplete() {
        doThrow(new IllegalStateException("audit unavailable")).when(audit)
                .logSync(anyLong(), anyString(), anyString(), anyString(), anyString(), isNull(), anyString(), anyString());
        assertThrows(IllegalStateException.class, () -> complete("synthetic-setup-proof"));
        verify(state, never()).complete();
    }

    @Test
    void upgradeWithAnyExistingAccountClosesSetupWithoutCreatingDefaultAccount() {
        when(state.hasAnyUser()).thenReturn(true);
        service.initializeIdentityState();
        verify(state).complete();
        verify(state).initializeMissingGenerations();
        verify(identities).initializeExisting(java.util.List.of());
        verifyNoInteractions(users, passwords, audit, generations);
    }

    private void complete(String token) {
        service.complete(token, "first-user", "synthetic-password", null, "https://example.test", "192.0.2.1");
    }
}
