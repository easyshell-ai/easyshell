package com.easyshell.server.websocket;

import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.service.*;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.socket.*;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentWebSocketGenerationTest {
    private TaskService tasks;
    private HostIdentityService identities;
    private JobSendLedger ledger;
    private AgentWebSocketHandler handler;
    private WebSocketSession session;
    private Job job;

    @BeforeEach void setup() {
        tasks = mock(TaskService.class);
        identities = mock(HostIdentityService.class);
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 3, true));
        ledger = mock(JobSendLedger.class);
        when(ledger.safeOutput(any())).thenAnswer(i -> i.getArgument(0));
        var manager = new DataSourceTransactionManager(transactionSource());
        handler = new AgentWebSocketHandler(tasks, mock(JobRepository.class), mock(JdbcTemplate.class));
        handler.setSendProtocol(new AgentConnectionFence(identities, manager), ledger);
        session = connection(3, false);
        handler.afterConnectionEstablished(session);
        job = new Job();
        job.setId("j"); job.setAgentId("host"); job.setTaskId("t"); job.setTargetGeneration(3L);
        when(ledger.start(eq("j"), eq("host"), eq(3L), anyString(), anyString(), anyBoolean(), eq(30)))
                .thenReturn("attempt");
    }

    private static DriverManagerDataSource transactionSource() {
        return new DriverManagerDataSource("jdbc:h2:mem:" + java.util.UUID.randomUUID(), "sa", "");
    }

    private WebSocketSession connection(long generation, boolean bound) {
        WebSocketSession result = mock(WebSocketSession.class, withSettings().extraInterfaces(
                org.springframework.web.socket.adapter.NativeWebSocketSession.class));
        var tomcat = mock(org.apache.tomcat.websocket.WsSession.class);
        when(tomcat.getUserProperties()).thenReturn(new HashMap<>());
        when(((org.springframework.web.socket.adapter.NativeWebSocketSession) result).getNativeSession()).thenReturn(tomcat);
        Map<String,Object> attributes = new HashMap<>();
        Instant expiry = Instant.now().plusSeconds(600);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_ID, "host");
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_GENERATION, generation);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_EXPIRES_AT, expiry);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_AUTH_KIND, bound
                ? WebSocketAuthInterceptor.AgentAuthKind.BOUND : WebSocketAuthInterceptor.AgentAuthKind.LEGACY);
        if (bound) attributes.put(WebSocketAuthInterceptor.ATTR_BOUND_AGENT,
                new WebSocketAuthInterceptor.BoundAgent("host", generation, expiry));
        when(result.getAttributes()).thenReturn(attributes);
        when(result.isOpen()).thenReturn(true);
        return result;
    }

    @Test void statusObservationRequiresTheSameOpenGeneration() {
        assertThat(handler.isAgentConnected("host", 3)).isTrue();
        assertThat(handler.isAgentConnected("host", 4)).isFalse();
        when(session.isOpen()).thenReturn(false);
        assertThat(handler.isAgentConnected("host", 3)).isFalse();
    }

    @Test void legacyGlobalStillSendsAfterDurableClaim() throws Exception {
        assertThat(handler.dispatchJob("host", job, "echo ok", 30, 3, false))
                .isEqualTo(AgentWebSocketHandler.DispatchOutcome.SENT);
        var order = inOrder(identities, ledger, session);
        order.verify(identities).lock("host"); // registration
        order.verify(identities).lock("host"); // dispatch
        order.verify(ledger).hasAttempt("j");
        order.verify(ledger).start(eq("j"), eq("host"), eq(3L), anyString(), eq("LEGACY"), eq(false), eq(30));
        order.verify(session).sendMessage(any());
    }

    @Test void resourceRejectsLegacyAndGenerationMismatchBeforeClaimWithDistinctReasons() throws Exception {
        var legacy = handler.dispatchJobDetailed("host", job, "x", 30, 3, true);
        assertThat(legacy.outcome()).isEqualTo(AgentWebSocketHandler.DispatchOutcome.NOT_SENT);
        assertThat(legacy.failure()).isEqualTo(AgentWebSocketHandler.DispatchFailure.LEGACY_BOUND_UNSUPPORTED);
        assertThat(legacy.authMode()).isEqualTo("LEGACY");
        assertThat(legacy.expectedGeneration()).isEqualTo(3);

        var changed = handler.dispatchJobDetailed("host", job, "x", 30, 4, false);
        assertThat(changed.outcome()).isEqualTo(AgentWebSocketHandler.DispatchOutcome.NOT_SENT);
        assertThat(changed.failure()).isEqualTo(AgentWebSocketHandler.DispatchFailure.GENERATION_CHANGED);
        assertThat(changed.expectedGeneration()).isEqualTo(4);
        assertThat(changed.currentGeneration()).isEqualTo(3);

        verify(ledger, never()).start(any(), any(), anyLong(), any(), any(), anyBoolean(), anyInt());
        verify(session, never()).sendMessage(any());
    }

    @Test void disconnectedLegacySessionIsReportedAsNotConnectedNotAsModeMismatch() {
        handler.afterConnectionClosed(session, CloseStatus.NORMAL);
        var result = handler.dispatchJobDetailed("host", job, "x", 30, 3, false);
        assertThat(result.outcome()).isEqualTo(AgentWebSocketHandler.DispatchOutcome.NOT_SENT);
        assertThat(result.failure()).isEqualTo(AgentWebSocketHandler.DispatchFailure.NOT_CONNECTED);
    }

    @Test void sendExceptionIsUnknownAndNeverReportsSafeFailure() throws Exception {
        var remoteReceived = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(inv -> {
            remoteReceived.set(true);
            throw new java.io.IOException("peer received frame before write acknowledgement failed");
        }).when(session).sendMessage(any());
        assertThat(handler.dispatchJob("host", job, "x", 30, 3, false))
                .isEqualTo(AgentWebSocketHandler.DispatchOutcome.UNKNOWN);
        assertThat(remoteReceived).isTrue();
        verify(ledger).unknown("j");
        when(ledger.hasAttempt("j")).thenReturn(true);
        assertThat(handler.dispatchJob("host", job, "x", 30)).isTrue();
        verify(session, times(1)).sendMessage(any());
    }

    @Test void connectionReplacementWaitsForInFlightSendLatch() throws Exception {
        var enteredSend = new java.util.concurrent.CountDownLatch(1);
        var releaseSend = new java.util.concurrent.CountDownLatch(1);
        var replacementStarted = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        doAnswer(inv -> {
            enteredSend.countDown();
            assertThat(releaseSend.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(session).sendMessage(any());
        try {
            var send = executor.submit(() -> handler.dispatchJob("host", job, "x", 30, 3, false));
            assertThat(enteredSend.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            when(session.isOpen()).thenReturn(false);
            WebSocketSession replacement = connection(3, false);
            var replace = executor.submit(() -> {
                replacementStarted.countDown();
                handler.afterConnectionEstablished(replacement);
            });
            assertThat(replacementStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> replace.get(100, java.util.concurrent.TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            releaseSend.countDown();
            assertThat(send.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(AgentWebSocketHandler.DispatchOutcome.SENT);
            replace.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(handler.sendToAgent("host", "{}")).isTrue();
            verify(ledger).disconnected(eq("host"), anyString());
        } finally { releaseSend.countDown(); executor.shutdownNow(); }
    }

    @Test void callerTimeoutDoesNotReleaseIdentityWhileWriteIgnoresInterruptAndCloseCallbackIsDeferred() throws Exception {
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE host_identity (agent_id VARCHAR(64) PRIMARY KEY,generation BIGINT,active BOOLEAN)");
        jdbc.update("INSERT INTO host_identity VALUES ('host',3,TRUE)");
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(source);
        var realIdentities = new HostIdentityService(jdbc, mock(com.easyshell.server.repository.AgentRepository.class));
        handler.setSendProtocol(new AgentConnectionFence(realIdentities, manager), ledger);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var exited = new java.util.concurrent.CountDownLatch(1);
        var retirementStarted = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        var writer = new java.util.concurrent.atomic.AtomicReference<Thread>();
        doAnswer(inv -> {
            writer.set(Thread.currentThread()); entered.countDown();
            while (release.getCount() != 0) {
                try { release.await(); } catch (InterruptedException ignored) { /* emulate transport ignoring interrupts */ }
            }
            handler.afterConnectionClosed(session, CloseStatus.SERVER_ERROR);
            exited.countDown();
            return null;
        }).when(session).sendMessage(any());
        try {
            var send = executor.submit(() -> handler.dispatchJob("host", job, "x", 30, 3, false));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var retire = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(manager)
                    .executeWithoutResult(tx -> {
                        retirementStarted.countDown();
                        var identity = realIdentities.lock("host"); realIdentities.retire(identity);
                    }));
            assertThat(retirementStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            writer.get().interrupt();
            assertThat(send.get(7, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(AgentWebSocketHandler.DispatchOutcome.UNKNOWN);
            assertThat(exited.getCount()).isEqualTo(1);
            assertThatThrownBy(() -> retire.get(100, java.util.concurrent.TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            retire.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(exited.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            verify(ledger, timeout(3000)).unknown("j");
            verify(ledger, timeout(3000)).disconnected(eq("host"), anyString());
        } finally { release.countDown(); executor.shutdownNow(); handler.stopSocketWriters(); }
    }

    @Test void deadlineExpiringDuringClaimNeverAllowsFutureSocketWrite() throws Exception {
        doAnswer(inv -> {
            java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(5200));
            return "attempt";
        }).when(ledger).start(any(), any(), anyLong(), any(), any(), anyBoolean(), anyInt());
        assertThat(handler.dispatchJob("host", job, "x", 30, 3, false))
                .isEqualTo(AgentWebSocketHandler.DispatchOutcome.UNKNOWN);
        verify(ledger, timeout(3000)).unknown("j");
        verify(session, never()).sendMessage(any());
    }

    @Test void claimCommitFailureIsUnknownWithoutSending() throws Exception {
        when(ledger.start(any(), any(), anyLong(), any(), any(), anyBoolean(), anyInt()))
                .thenThrow(new IllegalStateException("lost commit acknowledgement"));
        assertThat(handler.dispatchJob("host", job, "x", 30, 3, false))
                .isEqualTo(AgentWebSocketHandler.DispatchOutcome.UNKNOWN);
        verify(session, never()).sendMessage(any());
    }

    @Test void replacementGenerationCannotReceiveOldJobAndOldCloseOnlyTouchesOldConnection() throws Exception {
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 4, true));
        WebSocketSession replacement = connection(4, true);
        handler.afterConnectionEstablished(replacement);
        assertThat(handler.dispatchJob("host", job, "x", 30, 3, false))
                .isEqualTo(AgentWebSocketHandler.DispatchOutcome.NOT_SENT);
        handler.afterConnectionClosed(session, CloseStatus.NORMAL);
        assertThat(handler.sendToAgent("host", "{}")).isTrue();
        verify(ledger, times(1)).disconnected(eq("host"), anyString());
        verify(tasks, never()).failRunningJobsForAgent(any(), any());
        verify(replacement, times(1)).sendMessage(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"close", "replacement", "rejected session"})
    void disconnectReconciliationCanBorrowFromASingleConnectionPool(String removal) {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + java.util.UUID.randomUUID());
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(250);
        try (var pool = new HikariDataSource(config)) {
            var manager = new DataSourceTransactionManager(pool);
            var fence = new AgentConnectionFence(identities, manager);
            handler.setSendProtocol(fence, ledger);
            handler.handleTextMessage(session, new TextMessage("{\"type\":\"log\",\"jobId\":\"j\",\"log\":\"x\"}"));
            var oldId = ArgumentCaptor.forClass(String.class);
            verify(ledger).owns(eq("j"), eq("host"), eq(3L), oldId.capture());

            var ledgerTransaction = new TransactionTemplate(manager);
            ledgerTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            doAnswer(invocation -> {
                assertThat(fence.heldByCurrentThread()).isFalse();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
                ledgerTransaction.executeWithoutResult(tx ->
                        assertThat(new JdbcTemplate(pool).queryForObject("SELECT 1", Integer.class)).isEqualTo(1));
                return null;
            }).when(ledger).disconnected(eq("host"), eq(oldId.getValue()));

            switch (removal) {
                case "close" -> handler.afterConnectionClosed(session, CloseStatus.NORMAL);
                case "replacement" -> {
                    when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 4, true));
                    handler.afterConnectionEstablished(connection(4, true));
                    handler.afterConnectionClosed(session, CloseStatus.NORMAL);
                    assertThat(handler.isBoundConnected("host")).isTrue();
                }
                case "rejected session" -> {
                    when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 3, false));
                    handler.handleTextMessage(session, new TextMessage("{\"type\":\"result\",\"jobId\":\"j\",\"status\":2}"));
                }
                default -> throw new AssertionError(removal);
            }
            verify(ledger).disconnected("host", oldId.getValue());
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }

    @Test void failedIdentityCommitDoesNotRunDisconnectReconciliation() {
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 4, true));
        var manager = new DataSourceTransactionManager(transactionSource()) {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                throw new TransactionSystemException("commit unavailable");
            }
        };
        manager.setRollbackOnCommitFailure(true);
        handler.setSendProtocol(new AgentConnectionFence(identities, manager), ledger);

        handler.afterConnectionEstablished(connection(4, true));

        verify(ledger, never()).disconnected(anyString(), anyString());
    }

    @Test void resultAndLogMustBelongToPersistedSendingConnection() {
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"log\",\"jobId\":\"j\",\"log\":\"x\"}"));
        verify(tasks, never()).appendJobLog(any(), any(), any());
        when(ledger.owns(eq("j"), eq("host"), eq(3L), anyString())).thenReturn(true);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"log\",\"jobId\":\"j\",\"log\":\"x\"}"));
        verify(tasks).appendJobLog("j", "x", "host");
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"result\",\"jobId\":\"j\",\"status\":2}"));
        verify(ledger).result(any(), eq("host"), eq(3L), anyString());
        verify(tasks, never()).reportJobResult(any(), any());
    }
}
