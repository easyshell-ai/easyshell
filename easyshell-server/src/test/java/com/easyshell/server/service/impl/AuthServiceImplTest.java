package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.LoginRequest;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.security.LoginThrottle;
import com.easyshell.server.security.RefreshTokenStore;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.LoginFailureAudit;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AuthServiceImplTest {

    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);
    private final JwtUtils jwt = mock(JwtUtils.class);
    private final RefreshTokenStore tokens = mock(RefreshTokenStore.class);
    private final UserRefreshGenerationRepository generations = mock(UserRefreshGenerationRepository.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final LoginFailureAudit failureAudit = mock(LoginFailureAudit.class);
    private final AtomicLong clock = new AtomicLong(0);
    private final LoginThrottle throttle = new LoginThrottle(new SimpleMeterRegistry(), clock::get);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final AuthServiceImpl auth = new AuthServiceImpl(users, passwords, jwt, tokens, generations,
            mock(com.easyshell.server.security.LiteUserAccess.class), audit, failureAudit, throttle, transactions);
    private User alice;

    @BeforeEach
    void setup() {
        alice = new User();
        alice.setId(7L);
        alice.setUsername("alice");
        alice.setPassword("hash");
        alice.setStatus(1);
        when(transactions.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        when(users.findByUsernameForUpdate("alice")).thenReturn(Optional.of(alice));
        when(passwords.matches("bad", "hash")).thenReturn(false);
        when(passwords.matches("good", "hash")).thenReturn(true);
        when(generations.read(7L)).thenReturn(1L);
        when(jwt.generateAccessToken(7L, "alice", 1L)).thenReturn("access");
        when(jwt.generateRefreshToken(7L, 1L)).thenReturn("refresh");
        when(jwt.getTokenId("refresh")).thenReturn("refresh-id");
        when(jwt.getJwtExpire()).thenReturn(3_600_000L);
        when(jwt.getRefreshExpire()).thenReturn(604_800_000L);
    }

    private LoginRequest request(String username, String password) {
        var request = new LoginRequest();
        request.setUsername(username);
        request.setPassword(password);
        return request;
    }

    private void failTenTimes(String sourceIp) {
        for (int attempt = 0; attempt < 10; attempt++) {
            assertThatThrownBy(() -> auth.login(request("alice", "bad"), sourceIp))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(401));
        }
    }

    @Test
    void tenFailuresFromOneSourceDoNotBlockAnotherSource() {
        failTenTimes("198.51.100.7");
        assertThatThrownBy(() -> auth.login(request("alice", "bad"), "198.51.100.7"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(429));

        var response = auth.login(request("alice", "good"), "203.0.113.9");
        assertThat(response.getAccessToken()).isEqualTo("access");
        assertThat(response.getRefreshToken()).isEqualTo("refresh");
    }

    @Test
    void sourceLayerRejectsTheFiftyFirstUsernameWithoutTouchingTheDatabase() {
        when(users.findByUsernameForUpdate(anyString())).thenReturn(Optional.empty());
        when(passwords.matches(anyString(), anyString())).thenReturn(false);
        for (int attempt = 0; attempt < 50; attempt++) {
            int index = attempt;
            assertThatThrownBy(() -> auth.login(request("user-" + index, "bad"), "192.0.2.55"))
                    .isInstanceOf(BusinessException.class);
        }
        clearInvocations(users, passwords, transactions);

        assertThatThrownBy(() -> auth.login(request("user-50", "bad"), "192.0.2.55"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(429));
        verifyNoInteractions(users, passwords, transactions);
    }

    @Test
    void usernameAndPasswordLengthsAreCheckedBeforeTheThrottleOrDatabase() {
        assertThatThrownBy(() -> auth.login(request("a".repeat(65), "x"), "192.0.2.1"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThatThrownBy(() -> auth.login(request("alice", "p".repeat(129)), "192.0.2.1"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        verifyNoInteractions(users, passwords, failureAudit, transactions);
    }

    @Test
    void successfulLoginClearsTheAccountBucket() {
        for (int attempt = 0; attempt < 9; attempt++) {
            assertThatThrownBy(() -> auth.login(request("alice", "bad"), "192.0.2.77"))
                    .isInstanceOf(BusinessException.class);
        }
        auth.login(request("alice", "good"), "192.0.2.77");
        for (int attempt = 0; attempt < 9; attempt++) {
            assertThatThrownBy(() -> auth.login(request("alice", "bad"), "192.0.2.77"))
                    .isInstanceOf(BusinessException.class);
        }
        assertThat(throttle.blockedLayer("alice", "192.0.2.77")).isNull();
    }

    @Test
    void bcryptGateRejectsWithoutQueryingTheDatabaseWhenSaturated() {
        var gate = new LoginThrottle(new SimpleMeterRegistry(), clock::get);
        org.springframework.test.util.ReflectionTestUtils.setField(gate, "bcryptConcurrency", 1);
        org.springframework.test.util.ReflectionTestUtils.setField(gate, "bcryptWaitMs", 0L);
        assertThat(gate.tryAcquirePasswordCheck()).isTrue();
        var saturated = new AuthServiceImpl(users, passwords, jwt, tokens, generations,
                mock(com.easyshell.server.security.LiteUserAccess.class), audit, failureAudit, gate, transactions);

        assertThatThrownBy(() -> saturated.login(request("alice", "good"), "192.0.2.88"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(429));
        verifyNoInteractions(users, passwords, transactions);
        gate.releasePasswordCheck();
        clearInvocations(users, passwords);
        assertThat(saturated.login(request("alice", "good"), "192.0.2.88").getAccessToken()).isEqualTo("access");
    }
}
