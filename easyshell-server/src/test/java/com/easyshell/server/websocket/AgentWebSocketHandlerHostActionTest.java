package com.easyshell.server.websocket;

import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.model.entity.AuditLog;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AuditLogRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.service.AgentCredentialGate;
import com.easyshell.server.service.HostActionService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.service.impl.AuditLogServiceImpl;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AgentWebSocketHandlerHostActionTest {

    private HostIdentityService identities;
    private AgentWebSocketHandler handler;
    private WebSocketSession session;

    @BeforeEach
    void setUp() {
        identities = mock(HostIdentityService.class);
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 3, true));
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        handler = new AgentWebSocketHandler(mock(TaskService.class), mock(JobRepository.class),
                mock(JdbcTemplate.class));
        handler.setSendProtocol(new AgentConnectionFence(identities, manager), mock(JobSendLedger.class));
        session = connection(3);
        handler.afterConnectionEstablished(session);
    }

    private WebSocketSession connection(long generation) {
        WebSocketSession result = mock(WebSocketSession.class, org.mockito.Mockito.withSettings()
                .extraInterfaces(org.springframework.web.socket.adapter.NativeWebSocketSession.class));
        var tomcat = mock(org.apache.tomcat.websocket.WsSession.class);
        when(tomcat.getUserProperties()).thenReturn(new HashMap<>());
        when(((org.springframework.web.socket.adapter.NativeWebSocketSession) result).getNativeSession())
                .thenReturn(tomcat);
        Map<String, Object> attributes = new HashMap<>();
        Instant expiry = Instant.now().plusSeconds(600);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_ID, "host");
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_GENERATION, generation);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_EXPIRES_AT, expiry);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_AUTH_KIND,
                WebSocketAuthInterceptor.AgentAuthKind.LEGACY);
        when(result.getAttributes()).thenReturn(attributes);
        when(result.isOpen()).thenReturn(true);
        return result;
    }

    @Test
    void sendsExactHostActionFrameOnTheAuthenticatedFencedConnection() throws Exception {
        String actionId = "123e4567-e89b-12d3-a456-426614174000";

        var outcome = handler.sendHostAction("host", actionId, "REBOOT_HOST", 3L);

        assertThat(outcome).isEqualTo(AgentWebSocketHandler.HostActionSendOutcome.SENT);
        var message = ArgumentCaptor.forClass(TextMessage.class);
        verify(session).sendMessage(message.capture());
        var json = new ObjectMapper().readTree(message.getValue().getPayload());
        assertThat(json.get("type").asText()).isEqualTo("host_action");
        assertThat(json.get("actionId").asText()).isEqualTo(actionId);
        assertThat(json.get("action").asText()).isEqualTo("REBOOT_HOST");
        assertThat(json.get("delaySeconds").asInt()).isEqualTo(1);
    }

    @Test
    void noLiveConnectionIsProvenNotSent() {
        handler.afterConnectionClosed(session, CloseStatus.NORMAL);

        assertThat(handler.sendHostAction("host", "123e4567-e89b-12d3-a456-426614174000", "SHUTDOWN_HOST", 3L))
                .isEqualTo(AgentWebSocketHandler.HostActionSendOutcome.NOT_SENT);
    }

    @Test
    void writeFailureIsUnknownBecauseTheFrameMayHaveReachedTheAgent() throws Exception {
        doThrow(new java.io.IOException("write acknowledgement lost"))
                .when(session).sendMessage(any());

        assertThat(handler.sendHostAction("host", "123e4567-e89b-12d3-a456-426614174000", "REBOOT_HOST", 3L))
                .isEqualTo(AgentWebSocketHandler.HostActionSendOutcome.UNKNOWN);
    }

    @Test
    void reconnectDoesNotProveRestartOrReboot() {
        handler.afterConnectionClosed(session, CloseStatus.NORMAL);
        var actions = mock(HostActionService.class);
        handler.setHostActionService(actions);

        handler.afterConnectionEstablished(connection(3));

        assertThat(handler.isAgentConnected("host", 3)).isTrue();
        verifyNoInteractions(actions);
    }

    @Test
    void resultFrameIsForwardedWithTheFencedGenerationAndValidatedByTheService() {
        var actions = mock(HostActionService.class);
        handler.setHostActionService(actions);
        String actionId = "123e4567-e89b-12d3-a456-426614174000";

        handler.handleTextMessage(session, new TextMessage("{\"type\":\"host_action_result\","
                + "\"actionId\":\"" + actionId + "\",\"status\":\"ACCEPTED\",\"detail\":\"systemd\"}"));

        verify(actions).applyResult("host", 3, actionId, "ACCEPTED", "systemd");
    }

    @Test
    void resultFrameWithoutActionIdIsStillHandedToValidationAndNotExecuted() {
        var actions = mock(HostActionService.class);
        handler.setHostActionService(actions);

        handler.handleTextMessage(session, new TextMessage(
                "{\"type\":\"host_action_result\",\"status\":\"ACCEPTED\"}"));

        verify(actions).applyResult("host", 3, "", "ACCEPTED", null);
    }

    @Test
    void fencedResultAndAuditShareOneCheckoutAndRollbackTogether() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"));
        config.setUsername("sa");
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(250);
        config.setTransactionIsolation("TRANSACTION_REPEATABLE_READ");
        try (var pool = new HikariDataSource(config);
             var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(DataSource.class, () -> pool);
            context.register(AuditPersistence.class);
            context.refresh();

            var jdbc = new JdbcTemplate(pool);
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES ('host',3,TRUE)");
            jdbc.update("INSERT INTO sys_user(id,username,password,role,status) "
                    + "VALUES (7007,'host-action-operator','unused','ADMIN',1)");
            var manager = context.getBean(PlatformTransactionManager.class);
            var agents = mock(AgentRepository.class);
            var realIdentities = new HostIdentityService(jdbc, agents);
            var fence = new AgentConnectionFence(realIdentities, manager);
            var fencedHandler = new AgentWebSocketHandler(mock(TaskService.class), mock(JobRepository.class), jdbc);
            fencedHandler.setSendProtocol(fence, mock(JobSendLedger.class));
            var audit = spy(new AuditLogServiceImpl(context.getBean(AuditLogRepository.class)));
            doAnswer(invocation -> {
                assertThat(fence.heldByCurrentThread()).isTrue();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
                return invocation.callRealMethod();
            }).when(audit).logSync(any(), any(), any(), any(), any(), any(), any(), any());
            fencedHandler.setHostActionService(new HostActionService(jdbc, manager, mock(LiteUserAccess.class),
                    agents, realIdentities, fencedHandler, audit, new ObjectMapper(), mock(AgentCredentialGate.class)));
            var original = connection(3);
            fencedHandler.afterConnectionEstablished(original);

            String completed = insertSentAction(jdbc, 3);
            fencedHandler.handleTextMessage(original, result(completed, "COMPLETED"));
            assertThat(status(jdbc, completed)).isEqualTo("COMPLETED");
            assertThat(jdbc.queryForObject("SELECT completed_at FROM host_action WHERE id=?",
                    LocalDateTime.class, completed)).isNotNull();

            jdbc.execute("ALTER TABLE audit_log ADD CONSTRAINT reject_failed_result CHECK (result <> 'failed')");
            String rollback = insertSentAction(jdbc, 3);
            fencedHandler.handleTextMessage(original, result(rollback, "FAILED"));
            assertThat(status(jdbc, rollback)).isEqualTo("SENT");

            String old = insertSentAction(jdbc, 3);
            jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='host'");
            var replacement = connection(4);
            fencedHandler.afterConnectionEstablished(replacement);
            fencedHandler.handleTextMessage(original, result(old, "COMPLETED"));
            assertThat(status(jdbc, old)).isEqualTo("SENT");

            String expired = insertSentAction(jdbc, 4);
            Instant afterExpiry = ((Instant) replacement.getAttributes()
                    .get(WebSocketAuthInterceptor.ATTR_AGENT_EXPIRES_AT)).plusSeconds(1);
            try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
                clock.when(Instant::now).thenReturn(afterExpiry);
                fencedHandler.handleTextMessage(replacement, result(expired, "COMPLETED"));
            }
            verify(replacement).close(CloseStatus.POLICY_VIOLATION);
            assertThat(status(jdbc, expired)).isEqualTo("SENT");
            assertThat(jdbc.queryForList("SELECT resource_id FROM audit_log WHERE action='HOST_ACTION_RESULT'",
                    String.class)).containsExactly(completed);
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }

    private static String insertSentAction(JdbcTemplate jdbc, long generation) {
        String actionId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("INSERT INTO host_action(id,agent_id,generation,action,status,requested_by,created_at,sent_at) "
                + "VALUES (?,'host',?,'REBOOT_HOST','SENT',7007,?,?)", actionId, generation, now, now);
        return actionId;
    }

    private static String status(JdbcTemplate jdbc, String actionId) {
        return jdbc.queryForObject("SELECT status FROM host_action WHERE id=?", String.class, actionId);
    }

    private static TextMessage result(String actionId, String status) {
        return new TextMessage("{\"type\":\"host_action_result\",\"actionId\":\"" + actionId
                + "\",\"status\":\"" + status + "\"}");
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = AuditLogRepository.class,
            excludeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = "^(?!com[.]easyshell[.]server[.]repository[.]AuditLogRepository$).*$"))
    static class AuditPersistence {
        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(dataSource);
            factory.setManagedTypes(PersistenceManagedTypes.of(AuditLog.class.getName()));
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none",
                    "hibernate.physical_naming_strategy",
                    "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
            return factory;
        }

        @Bean
        PlatformTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }
    }
}
