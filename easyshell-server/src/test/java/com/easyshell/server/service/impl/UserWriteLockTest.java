package com.easyshell.server.service.impl;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.LoginRequest;
import com.easyshell.server.model.dto.PasswordResetRequest;
import com.easyshell.server.model.dto.UserUpdateRequest;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.repository.SetupStateRepository;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.LoginFailureAudit;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.security.RefreshTokenStore;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UserWriteLockTest {
    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);
    private final RefreshTokenStore tokens = mock(RefreshTokenStore.class);
    private final JwtUtils jwt = mock(JwtUtils.class);
    private final SetupStateRepository state = mock(SetupStateRepository.class);
    private final UserRefreshGenerationRepository generations = mock(UserRefreshGenerationRepository.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final UserServiceImpl userService = new UserServiceImpl(users, passwords, tokens, state, generations, audit,
            mock(LiteUserAccess.class), mock(org.springframework.context.ApplicationEventPublisher.class));
    private final LoginFailureAudit failureAudit = mock(LoginFailureAudit.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final AuthServiceImpl auth = new AuthServiceImpl(users, passwords, jwt, tokens,
            generations, new LiteUserAccess(users), audit, failureAudit,
            new com.easyshell.server.security.LoginThrottle(new SimpleMeterRegistry()), transactions);

    @BeforeEach
    void actor() {
        when(transactions.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(99L, "actor"));
    }

    @AfterEach
    void clearActor() { SecurityContextHolder.clearContext(); }

    private User user() {
        User user = new User();
        user.setId(1L);
        user.setUsername("alice");
        user.setPassword("new-hash");
        user.setRole("viewer");
        user.setStatus(1);
        return user;
    }

    @Test
    void updateAndPasswordResetUseLockedCurrentUser() {
        User user = user();
        user.setStatus(0);
        when(users.findByIdForUpdate(1L)).thenReturn(Optional.of(user));
        when(users.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(passwords.encode("new-password")).thenReturn("encoded");
        UserUpdateRequest update = new UserUpdateRequest();
        update.setEmail("alice@example.test");
        userService.update(1L, update);
        PasswordResetRequest reset = new PasswordResetRequest();
        reset.setNewPassword("new-password");
        userService.resetPassword(1L, reset);
        assertEquals("viewer", user.getRole());
        assertEquals(0, user.getStatus());
        verify(users, times(2)).findByIdForUpdate(1L);
        verify(users, never()).findById(1L);
    }

    @Test
    void deleteUsesLockedUser() {
        User user = user();
        when(users.findByIdForUpdate(1L)).thenReturn(Optional.of(user));
        when(state.lockEnabledUserIds()).thenReturn(java.util.List.of(1L, 99L));
        userService.delete(1L);
        verify(users).save(user);
        verify(users, never()).delete(any());
        verify(generations).increment(1L);
        assertEquals(0, user.getStatus());
        verify(users, never()).findById(1L);
    }

    @Test
    void loginChecksLockedPasswordAndStatusBeforeWritingOrIssuingTokens() {
        User user = user();
        when(users.findByUsernameForUpdate("alice")).thenReturn(Optional.of(user));
        LoginRequest request = new LoginRequest();
        request.setUsername("alice");
        request.setPassword("old-password");
        when(passwords.matches("old-password", "new-hash")).thenReturn(false);
        assertThrows(BusinessException.class, () -> auth.login(request, "ip"));
        when(passwords.matches("old-password", "new-hash")).thenReturn(true);
        user.setStatus(0);
        assertThrows(BusinessException.class, () -> auth.login(request, "ip"));
        verify(users, times(2)).findByUsernameForUpdate("alice");
        verify(users, never()).findByUsername(anyString());
        verify(users, never()).save(any());
        verify(failureAudit).record("ip", "Invalid credentials");
        verify(failureAudit).record("ip", "Account unavailable");
        verifyNoInteractions(jwt, tokens, generations, audit);
    }

    @Test
    void successfulLoginUsesLockedGenerationAndPreservesAccountState() {
        User user = user();
        when(users.findByUsernameForUpdate("alice")).thenReturn(Optional.of(user));
        when(passwords.matches("password", "new-hash")).thenReturn(true);
        when(generations.read(1L)).thenReturn(4L);
        when(jwt.generateRefreshToken(1L, 4L)).thenReturn("refresh");
        when(jwt.getRefreshExpire()).thenReturn(604_800_000L);
        when(jwt.getTokenId("refresh")).thenReturn("token-id");
        LoginRequest request = new LoginRequest();
        request.setUsername("alice");
        request.setPassword("password");
        auth.login(request, "ip");
        var order = inOrder(users, generations, jwt);
        order.verify(users).findByUsernameForUpdate("alice");
        order.verify(generations).read(1L);
        order.verify(jwt).generateAccessToken(1L, "alice", 4L);
        verify(jwt).generateRefreshToken(1L, 4L);
        verify(jwt, never()).generateAccessToken(anyLong(), anyString(), anyString());
        verify(tokens).store(1L, "token-id", java.time.Duration.ofMillis(604_800_000L));
        verify(audit).logSync(1L, "alice", "LOGIN", "USER", "1", "Login successful", "ip", "SUCCESS");
        verifyNoInteractions(failureAudit);
        verify(users).save(user);
        assertEquals("viewer", user.getRole());
        assertEquals(1, user.getStatus());
        assertNotNull(user.getLastLoginAt());
    }
}
