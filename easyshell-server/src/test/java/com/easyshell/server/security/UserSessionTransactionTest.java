package com.easyshell.server.security;

import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.LoginFailureAudit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Uses real Spring proxies and JDBC transactions, without a full application context. */
class UserSessionTransactionTest {
    private AnnotationConfigApplicationContext context;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;

    @BeforeEach
    void setup() {
        context = new AnnotationConfigApplicationContext(Config.class);
        jdbc = context.getBean(JdbcTemplate.class);
        tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        jdbc.execute("CREATE TABLE sys_user (id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE user_refresh_generation (user_id BIGINT PRIMARY KEY, generation BIGINT NOT NULL)");
        jdbc.execute("CREATE TABLE login_audit_probe (detail VARCHAR(128))");
        jdbc.update("INSERT INTO sys_user VALUES (7)");
        tx.executeWithoutResult(status -> context.getBean(UserRefreshGenerationRepository.class).initialize(7));
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        when(context.getBean(UserRepository.class).findById(7L)).thenReturn(Optional.of(user));
    }

    @AfterEach
    void close() { context.close(); }

    @Test
    void bothPublicSessionEntriesOwnTransactionsIncludingInternalRequireCurrentCall() {
        UserSessionAccess access = context.getBean(UserSessionAccess.class);
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(access.requireCurrent(7L, 0L).getUsername()).isEqualTo("alice");
        Map<String, Object> attrs = Map.of(UserSessionAccess.ATTR_USER_ID, 7L,
                UserSessionAccess.ATTR_USERNAME, "alice", UserSessionAccess.ATTR_SESSION_GENERATION, 0L,
                UserSessionAccess.ATTR_SESSION_EXPIRES_AT, Instant.now().plusSeconds(60));
        // Repository.read explicitly rejects access without a bound JDBC transaction.
        assertThat(access.isCurrent(attrs)).isTrue();
        tx.executeWithoutResult(status -> context.getBean(UserRefreshGenerationRepository.class).increment(7));
        assertThat(access.isCurrent(attrs)).isFalse();
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    }

    @Test
    void failedLoginAuditCommitsIndependentlyOfOuterRollback() {
        AuditLogService audit = context.getBean(AuditLogService.class);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            jdbc.update("INSERT INTO login_audit_probe VALUES (?)", invocation.getArgument(5, String.class));
            return null;
        }).when(audit).logSync(isNull(), isNull(), eq("LOGIN"), eq("USER"), isNull(),
                anyString(), eq("ip"), eq("FAILURE"));
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            context.getBean(LoginFailureAudit.class).record("ip", "Invalid credentials");
            throw new IllegalStateException("login rejected");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForList("SELECT detail FROM login_audit_probe", String.class))
                .containsExactly("Invalid credentials");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Config {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource("jdbc:h2:mem:session_tx_" + UUID.randomUUID()
                    + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        }
        @Bean JdbcTemplate jdbc(DataSource source) { return new JdbcTemplate(source); }
        @Bean PlatformTransactionManager transactionManager(DataSource source) {
            return new DataSourceTransactionManager(source);
        }
        @Bean UserRepository users() { return mock(UserRepository.class); }
        @Bean LiteUserAccess liteUsers(UserRepository users) { return new LiteUserAccess(users); }
        @Bean UserRefreshGenerationRepository generations(JdbcTemplate jdbc) {
            return new UserRefreshGenerationRepository(jdbc);
        }
        @Bean UserSessionAccess sessions(LiteUserAccess users, UserRefreshGenerationRepository generations) {
            return new UserSessionAccess(users, generations);
        }
        @Bean AuditLogService audit() { return mock(AuditLogService.class); }
        @Bean LoginFailureAudit failureAudit(AuditLogService audit) { return new LoginFailureAudit(audit); }
    }
}
