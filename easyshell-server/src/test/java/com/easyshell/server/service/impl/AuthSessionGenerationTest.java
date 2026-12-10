package com.easyshell.server.service.impl;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.LoginRequest;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.RefreshTokenStore;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.LoginFailureAudit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AuthSessionGenerationTest {
    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);
    private final RefreshTokenStore tokens = mock(RefreshTokenStore.class);
    private final UserRefreshGenerationRepository generations = mock(UserRefreshGenerationRepository.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final LoginFailureAudit failures = mock(LoginFailureAudit.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final JwtUtils jwt = new JwtUtils();
    private final AuthServiceImpl auth = new AuthServiceImpl(users, passwords, jwt, tokens,
            generations, new LiteUserAccess(users), audit, failures,
            new com.easyshell.server.security.LoginThrottle(new SimpleMeterRegistry()), transactions);
    private User user;

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(jwt, "jwtSecret", "unit-test-jwt-secret-value-with-enough-entropy-0123456789");
        ReflectionTestUtils.setField(jwt, "jwtExpire", 3_600_000L);
        ReflectionTestUtils.setField(jwt, "refreshExpire", 604_800_000L);
        user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setPassword("hash");
        user.setRole("obsolete-role");
        when(transactions.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        when(users.findByIdForUpdate(7L)).thenReturn(Optional.of(user));
        when(users.findByUsernameForUpdate("alice")).thenReturn(Optional.of(user));
        when(generations.read(7L)).thenReturn(3L);
    }

    @Test
    void loginIssuesCurrentGenerationAndAuditsWithoutCredentials() {
        LoginRequest request = new LoginRequest();
        request.setUsername("alice");
        request.setPassword("password");
        when(passwords.matches("password", "hash")).thenReturn(true);
        var response = auth.login(request, "127.0.0.1");
        assertThat(jwt.getSessionGeneration(response.getAccessToken())).isEqualTo(3L);
        assertThat(jwt.getSessionGeneration(response.getRefreshToken())).isEqualTo(3L);
        assertThat(jwt.getRoleFromToken(response.getAccessToken())).isNull();
        verify(audit).logSync(7L, "alice", "LOGIN", "USER", "7", "Login successful", "127.0.0.1", "SUCCESS");
        verify(users, never()).findByUsername(anyString());
        verify(tokens).store(eq(7L), eq(jwt.getTokenId(response.getRefreshToken())), any());
    }

    @Test
    void failedLoginUsesIndependentAuditWithoutIssuingTokens() {
        LoginRequest request = new LoginRequest();
        request.setUsername("alice");
        request.setPassword("wrong");
        assertThatThrownBy(() -> auth.login(request, "ip")).isInstanceOf(BusinessException.class);
        verify(failures).record("ip", "Invalid credentials");
        verifyNoInteractions(tokens);
    }

    @Test
    void refreshRequiresCurrentGenerationBeforeAtomicConsumeAndNeverScansOnReplay() {
        String refresh = jwt.generateRefreshToken(7L, 3L);
        String id = jwt.getTokenId(refresh);
        when(tokens.consume(7L, id)).thenReturn(true, false);
        var response = auth.refresh(refresh);
        assertThat(jwt.getSessionGeneration(response.getAccessToken())).isEqualTo(3L);
        var order = inOrder(users, generations, tokens);
        order.verify(users).findByIdForUpdate(7L);
        order.verify(generations).read(7L);
        order.verify(tokens).consume(7L, id);
        assertThatThrownBy(() -> auth.refresh(refresh)).isInstanceOf(BusinessException.class);
        verify(tokens, never()).revokeAllForUser(anyLong());
        verify(users, never()).findById(anyLong());
    }

    @Test
    void legacyStaleDisabledAndMissingGenerationCannotConsumeOrIssueRefreshTokens() {
        assertThatThrownBy(() -> auth.refresh(jwt.generateRefreshToken(7L))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> auth.refresh(jwt.generateRefreshToken(7L, 2L))).isInstanceOf(BusinessException.class);
        user.setStatus(0);
        assertThatThrownBy(() -> auth.refresh(jwt.generateRefreshToken(7L, 3L))).isInstanceOf(BusinessException.class);
        user.setStatus(1);
        when(generations.read(7L)).thenThrow(new IllegalStateException("missing generation"));
        assertThatThrownBy(() -> auth.refresh(jwt.generateRefreshToken(7L, 3L))).isInstanceOf(BusinessException.class);
        verifyNoInteractions(tokens);
    }
}
