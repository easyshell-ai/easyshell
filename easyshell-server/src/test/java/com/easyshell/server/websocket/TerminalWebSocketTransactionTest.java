package com.easyshell.server.websocket;

import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.UserSessionAccess;
import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.service.UserSessionsRevokedEvent;
import com.easyshell.server.support.TemplateH2Database;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.tomcat.websocket.WsSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TerminalWebSocketTransactionTest {
    private static final String HOST = "terminal-fixture";
    private static final long USER = 7007;

    @Test
    void staleLegacyFrameReleasesIdentityAndSingleCheckoutBeforePtyClose() throws Exception {
        try (var fixture = new Fixture(1)) {
            var browser = fixture.openBrowser(0);
            String id = terminalId(browser);
            fixture.advanceGeneration();

            fixture.agents.handleTextMessage(fixture.agent, new TextMessage(
                    "{\"type\":\"terminal_output\",\"sessionId\":\"" + id + "\",\"data\":\"denied\"}"));

            verify(browser).close(CloseStatus.POLICY_VIOLATION);
            verify(browser, never()).sendMessage(any());
            verify(fixture.agent).sendMessage(argThat(message -> {
                var payload = message.getPayload().toString();
                return payload.contains("\"type\":\"terminal_close\"") && payload.contains("\"sessionId\":\"" + id + "\"");
            }));
            verify(fixture.audit).logSync(eq(USER), eq("terminal-operator"), eq("WS_ACCESS_DENIED"),
                    eq("agent"), eq(HOST), anyString(), isNull(), eq("denied"));
            assertThat(fixture.pool.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }

    @Test
    void revocationCommitReturnsWhileOriginalPtyCloseIsBlockedAndFreshLoginSurvives() throws Exception {
        try (var fixture = new Fixture(2)) {
            var oldBrowser = fixture.openBrowser(0);
            fixture.advanceGeneration();
            var freshBrowser = fixture.openBrowser(1);
            String connection = fixture.agents.terminalConnectionId(HOST, 3);
            var closeAttempted = new CountDownLatch(1);
            var releaseClose = new CountDownLatch(1);
            doAnswer(call -> {
                closeAttempted.countDown();
                assertThat(releaseClose.await(5, TimeUnit.SECONDS)).isTrue();
                return null;
            }).when(fixture.agent).sendMessage(argThat(message ->
                    message.getPayload().toString().contains("\"terminal_close\"")));
            var publisher = Executors.newSingleThreadExecutor();
            try {
                var committed = publisher.submit(() -> fixture.transaction.executeWithoutResult(status -> {
                    assertThat(fixture.jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
                    fixture.context.publishEvent(new UserSessionsRevokedEvent(USER));
                }));
                assertThat(closeAttempted.await(3, TimeUnit.SECONDS)).isTrue();
                committed.get(1, TimeUnit.SECONDS);
                assertThat(fixture.pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
                assertThat(fixture.jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
                verify(oldBrowser).close(CloseStatus.POLICY_VIOLATION);
                assertThat(fixture.terminals.isSessionOwnedByAgent(terminalId(oldBrowser), HOST, 3, connection)).isFalse();

                releaseClose.countDown();
                // Four account checks during the two opens, then the worker rechecks the
                // fresh login. The revoked generation fails before it reads the account.
                verify(fixture.users, timeout(3000).times(5)).requireActive(USER);
                assertThat(fixture.terminals.isSessionOwnedByAgent(terminalId(freshBrowser), HOST, 3, connection)).isTrue();
                verify(freshBrowser, never()).close(any(CloseStatus.class));
            } finally {
                releaseClose.countDown();
                publisher.shutdownNow();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {3, 4})
    void oldTerminalCannotSendInputOrCleanupToAReplacementConnection(long generation) throws Exception {
        try (var fixture = new Fixture(1)) {
            var browser = fixture.openBrowser(0);
            when(fixture.agent.isOpen()).thenReturn(false);
            fixture.jdbc.update("UPDATE host_identity SET generation=? WHERE agent_id=?", generation, HOST);
            var replacement = Fixture.agentSocket(generation);
            fixture.agents.afterConnectionEstablished(replacement);
            assertThat(fixture.agents.terminalConnectionId(HOST, generation)).isNotNull();
            verify(browser).close(CloseStatus.GOING_AWAY);

            fixture.terminals.handleTextMessage(browser, new TextMessage("{\"type\":\"input\",\"data\":\"ignored\"}"));
            fixture.terminals.afterConnectionClosed(browser, CloseStatus.NORMAL);

            verify(replacement, never()).sendMessage(any());
            verify(fixture.agent, times(1)).sendMessage(any()); // only the original open
        }
    }

    @Test
    void lossClosesIdleBrowsersAndLateCloseCannotDetachTheReplacement() throws Exception {
        try (var fixture = new Fixture(1)) {
            var old = fixture.openBrowser(0);
            fixture.agents.afterConnectionClosed(fixture.agent, CloseStatus.NORMAL);
            verify(old).close(CloseStatus.GOING_AWAY);
            var replacement = Fixture.agentSocket(3);
            fixture.agents.afterConnectionEstablished(replacement);
            var fresh = fixture.openBrowser(0);
            fixture.agents.afterConnectionClosed(fixture.agent, CloseStatus.NORMAL);
            verify(fresh, never()).close(any(CloseStatus.class));
            assertThat(fixture.terminals.isSessionOwnedByAgent(terminalId(fresh), HOST, 3,
                    fixture.agents.terminalConnectionId(HOST, 3))).isTrue();
        }
    }

    private static String terminalId(WebSocketSession browser) {
        return (String) browser.getAttributes().get("termSessionId");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class TransactionEvents { }

    private static final class Fixture implements AutoCloseable {
        private final HikariDataSource pool;
        private final JdbcTemplate jdbc;
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final TransactionTemplate transaction;
        private final UserRefreshGenerationRepository generations;
        private final AuditLogService audit = mock(AuditLogService.class);
        private final LiteUserAccess users = mock(LiteUserAccess.class);
        private final AgentWebSocketHandler agents;
        private final TerminalWebSocketHandler terminals;
        private final WebSocketSession agent = agentSocket(3);

        Fixture(int poolSize) {
            var config = new HikariConfig();
            config.setJdbcUrl(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"));
            config.setUsername("sa");
            config.setMaximumPoolSize(poolSize);
            config.setConnectionTimeout(500);
            pool = new HikariDataSource(config);
            jdbc = new JdbcTemplate(pool);
            var manager = new DataSourceTransactionManager(pool);
            transaction = new TransactionTemplate(manager);
            generations = new UserRefreshGenerationRepository(jdbc);

            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES (?,3,1)", HOST);
            jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES (?,'terminal-operator','unused','USER',1)", USER);
            transaction.executeWithoutResult(status -> generations.initialize(USER));
            var identities = new HostIdentityService(jdbc, mock(AgentRepository.class));
            agents = new AgentWebSocketHandler(mock(TaskService.class), mock(JobRepository.class), jdbc);
            agents.setSendProtocol(new AgentConnectionFence(identities, manager), mock(JobSendLedger.class));

            var user = new User();
            user.setUsername("terminal-operator");
            when(users.requireActive(USER)).thenReturn(user);
            var acl = mock(HostAclService.class);
            when(acl.activeGeneration(USER, HOST)).thenReturn(OptionalLong.of(3));
            when(acl.isActiveGeneration(USER, HOST, 3)).thenReturn(true);
            terminals = new TerminalWebSocketHandler(agents, acl, audit);
            context.register(TransactionEvents.class);
            context.registerBean(PlatformTransactionManager.class, () -> manager);
            context.registerBean(UserSessionAccess.class, () -> new UserSessionAccess(users, generations));
            context.registerBean(TerminalWebSocketHandler.class, () -> terminals);
            context.refresh();

            agents.afterConnectionEstablished(agent);
        }

        private static WebSocketSession agentSocket(long generation) {
            var socket = mock(WebSocketSession.class, withSettings().extraInterfaces(NativeWebSocketSession.class));
            var nativeSession = mock(WsSession.class);
            when(nativeSession.getUserProperties()).thenReturn(new HashMap<>());
            when(((NativeWebSocketSession) socket).getNativeSession()).thenReturn(nativeSession);
            when(socket.isOpen()).thenReturn(true);
            when(socket.getAttributes()).thenReturn(Map.of(
                    WebSocketAuthInterceptor.ATTR_AGENT_ID, HOST,
                    WebSocketAuthInterceptor.ATTR_AGENT_AUTH_KIND, WebSocketAuthInterceptor.AgentAuthKind.LEGACY,
                    WebSocketAuthInterceptor.ATTR_AGENT_GENERATION, generation,
                    WebSocketAuthInterceptor.ATTR_AGENT_EXPIRES_AT, Instant.now().plusSeconds(60)));
            return socket;
        }

        WebSocketSession openBrowser(long userGeneration) throws Exception {
            var browser = mock(WebSocketSession.class);
            when(browser.isOpen()).thenReturn(true);
            when(browser.getUri()).thenReturn(URI.create("/ws/terminal/" + HOST));
            when(browser.getAttributes()).thenReturn(new HashMap<>(Map.of(
                    UserSessionAccess.ATTR_USER_ID, USER,
                    UserSessionAccess.ATTR_USERNAME, "terminal-operator",
                    UserSessionAccess.ATTR_SESSION_GENERATION, userGeneration,
                    UserSessionAccess.ATTR_SESSION_EXPIRES_AT, Instant.now().plusSeconds(60))));
            terminals.afterConnectionEstablished(browser);
            assertThat(terminalId(browser)).isNotNull();
            return browser;
        }

        void advanceGeneration() {
            transaction.executeWithoutResult(status -> generations.increment(USER));
        }

        @Override
        public void close() {
            context.close();
            agents.stopSocketWriters();
            pool.close();
        }
    }
}
