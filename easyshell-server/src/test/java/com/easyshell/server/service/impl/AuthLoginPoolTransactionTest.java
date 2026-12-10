package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.LoginRequest;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.LoginThrottle;
import com.easyshell.server.security.RefreshTokenStore;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.AuthService;
import com.easyshell.server.service.LoginFailureAudit;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real Spring transaction proxies and a one-connection pool, with JDBC probes for transaction order. */
class AuthLoginPoolTransactionTest {
    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder passwords = mock(PasswordEncoder.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final LoginThrottle throttle = spy(new LoginThrottle(new SimpleMeterRegistry()));
    private HikariDataSource pool;
    private JdbcTemplate jdbc;
    private AnnotationConfigApplicationContext context;
    private AuthService auth;

    @BeforeEach
    void setup() {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:login_pool_" + UUID.randomUUID());
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(500);
        pool = new HikariDataSource(config);
        jdbc = new JdbcTemplate(pool);
        jdbc.execute("CREATE TABLE login_probe (detail VARCHAR(128))");

        context = new AnnotationConfigApplicationContext();
        context.register(TransactionConfig.class, AuthServiceImpl.class, LoginFailureAudit.class);
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(pool));
        context.registerBean(UserRepository.class, () -> users);
        context.registerBean(PasswordEncoder.class, () -> passwords);
        context.getBeanFactory().registerSingleton("jwtUtils", mock(JwtUtils.class));
        context.registerBean(RefreshTokenStore.class, () -> mock(RefreshTokenStore.class));
        context.registerBean(UserRefreshGenerationRepository.class, () -> new UserRefreshGenerationRepository(jdbc));
        context.registerBean(LiteUserAccess.class, () -> new LiteUserAccess(users));
        context.registerBean(AuditLogService.class, () -> audit);
        context.registerBean(LoginThrottle.class, () -> throttle);
        context.refresh();
        auth = context.getBean(AuthService.class);

        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
            jdbc.update("INSERT INTO login_probe VALUES (?)", call.getArgument(5, String.class));
            return null;
        }).when(audit).logSync(isNull(), isNull(), eq("LOGIN"), eq("USER"), isNull(),
                anyString(), eq("ip"), eq("FAILURE"));
    }

    @AfterEach
    void close() {
        if (context != null) {
            context.close();
        }
        if (pool != null) {
            pool.close();
        }
    }

    @Test
    void bcryptAdmissionOwnsNoConnectionAndSaturationAuditsWithTheOnlyConnection() {
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
            return false;
        }).when(throttle).tryAcquirePasswordCheck();

        assertThatThrownBy(() -> auth.login(request(), "ip"))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(429);
                    assertThat(failure).hasMessage("Too many concurrent login attempts, please try again later");
                });
        verifyNoInteractions(users, passwords);
        assertThat(jdbc.queryForList("SELECT detail FROM login_probe", String.class)).containsExactly("Login throttled");
    }

    @Test
    void credentialRollbackReleasesTheOnlyConnectionBeforeTheFailureAuditCommits() {
        var user = new User();
        user.setPassword("stored-hash");
        when(users.findByUsernameForUpdate("alice")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            jdbc.update("INSERT INTO login_probe VALUES ('credential transaction')");
            return Optional.of(user);
        });

        assertThatThrownBy(() -> auth.login(request(), "ip"))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(401);
                    assertThat(failure).hasMessage("Invalid username or password");
                });
        verify(passwords).matches("wrong-password", "stored-hash");
        assertThat(jdbc.queryForList("SELECT detail FROM login_probe", String.class)).containsExactly("Invalid credentials");
    }

    @Test
    void infrastructureFailureIsNotAuditedAsACredentialRejection() {
        var storageFailure = new DataAccessResourceFailureException("database error");
        when(users.findByUsernameForUpdate("alice")).thenThrow(storageFailure);

        assertThatThrownBy(() -> auth.login(request(), "ip")).isSameAs(storageFailure);
        verify(throttle).releasePasswordCheck();
        verifyNoInteractions(audit);
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
    }

    private static LoginRequest request() {
        var request = new LoginRequest();
        request.setUsername("alice");
        request.setPassword("wrong-password");
        return request;
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class TransactionConfig {
    }
}
