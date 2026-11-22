package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.PasswordResetRequest;
import com.easyshell.server.model.dto.UserCreateRequest;
import com.easyshell.server.model.dto.UserUpdateRequest;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.RefreshTokenStore;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LiteUserManagementTest {
    final UserRepository users = mock(UserRepository.class);
    final PasswordEncoder passwords = mock(PasswordEncoder.class);
    final RefreshTokenStore tokens = mock(RefreshTokenStore.class);
    final SetupStateRepository state = mock(SetupStateRepository.class);
    final UserRefreshGenerationRepository generations = mock(UserRefreshGenerationRepository.class);
    final AuditLogService audit = mock(AuditLogService.class);
    final com.easyshell.server.security.LiteUserAccess access = mock(com.easyshell.server.security.LiteUserAccess.class);
    final UserServiceImpl service = new UserServiceImpl(users, passwords, tokens, state, generations, audit, access,
            mock(org.springframework.context.ApplicationEventPublisher.class));
    User target;

    @BeforeEach void actor() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(9L, "actor"));
        target = new User(); target.setId(1L); target.setUsername("target"); target.setStatus(1);
        when(users.findByIdForUpdate(1L)).thenReturn(Optional.of(target));
        when(users.save(any())).thenAnswer(call -> call.getArgument(0));
        when(state.lock()).thenReturn(true);
    }
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void cannotDisableLastEnabledAccountOrSelfFromService() {
        when(state.lockEnabledUserIds()).thenReturn(List.of(1L));
        UserUpdateRequest request = new UserUpdateRequest(); request.setStatus(0);
        assertThrows(BusinessException.class, () -> service.update(1L, request));
        target.setId(9L);
        assertThrows(BusinessException.class, () -> service.delete(1L));
        verifyNoInteractions(generations, tokens, audit);
    }

    @Test void deleteRetainsIdentityAndInvalidatesSessionsBeforeSynchronousAudit() {
        when(state.lockEnabledUserIds()).thenReturn(List.of(1L, 9L));
        service.delete(1L);
        assertEquals(0, target.getStatus());
        verify(users, never()).delete(any());
        var order = inOrder(state, users, generations, tokens, audit);
        order.verify(state).lock(); order.verify(users).findByIdForUpdate(1L);
        order.verify(state).lockEnabledUserIds(); order.verify(generations).increment(1L);
        order.verify(users).save(target); order.verify(tokens).revokeAllForUser(1L);
        order.verify(audit).logSync(9L, "actor", "ACCOUNT_ADMIN_DELETE", "user", "1",
                "actor=9, target=1, ip=unknown, result=success", null, "success");
    }

    @Test void directoryListsOnlyActiveAccountsWithoutAdministrationFields() {
        User active = new User(); active.setId(2L); active.setUsername("active"); active.setStatus(1);
        active.setEmail("active@example.test"); active.setRole("admin");
        User disabled = new User(); disabled.setId(3L); disabled.setUsername("disabled"); disabled.setStatus(0);
        when(users.findAll()).thenReturn(List.of(active, disabled));

        var directory = service.findDirectory();
        assertEquals(1, directory.size());
        assertEquals(2L, directory.get(0).getId());
        assertEquals("active", directory.get(0).getUsername());
        assertEquals(1, directory.get(0).getStatus());
    }

    @Test void rejectsInvalidStatusAndPropagatesAuditFailure() {
        UserUpdateRequest request = new UserUpdateRequest(); request.setStatus(2);
        assertThrows(BusinessException.class, () -> service.update(1L, request));
        request.setStatus(null);
        doThrow(new IllegalStateException("audit failure")).when(audit)
                .logSync(anyLong(), anyString(), anyString(), anyString(), anyString(), anyString(), isNull(), anyString());
        assertThrows(IllegalStateException.class, () -> service.update(1L, request));
    }

    @Test void auditFailureFailsClosedForEveryAccountAdministrationMutation() {
        when(users.saveAndFlush(any())).thenAnswer(call -> {
            User user = call.getArgument(0); user.setId(3L); return user;
        });
        when(state.lockEnabledUserIds()).thenReturn(List.of(1L, 9L));
        doThrow(new IllegalStateException("audit failure")).when(audit)
                .logSync(anyLong(), anyString(), anyString(), anyString(), anyString(), anyString(), isNull(), anyString());

        UserCreateRequest create = new UserCreateRequest();
        create.setUsername("new-user"); create.setPassword("synthetic-password");
        assertThrows(IllegalStateException.class, () -> service.create(create));
        assertThrows(IllegalStateException.class, () -> service.update(1L, new UserUpdateRequest()));
        assertThrows(IllegalStateException.class, () -> service.delete(1L));
        PasswordResetRequest reset = new PasswordResetRequest(); reset.setNewPassword("synthetic-password");
        assertThrows(IllegalStateException.class, () -> service.resetPassword(1L, reset));
    }

    @Test void activeActorRecheckHappensAfterSharedLockAndBeforeTargetLock() {
        doThrow(new BusinessException(401, "Account disabled")).when(access).requireActive(9L);
        assertThrows(BusinessException.class, () -> service.update(1L, new UserUpdateRequest()));
        var order = inOrder(state, access);
        order.verify(state).lock();
        order.verify(access).requireActive(9L);
        verify(users, never()).findByIdForUpdate(anyLong());
        verifyNoInteractions(generations, audit, tokens);
    }
}
