package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.HostCredentialRepository;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostProvisionService;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import com.easyshell.server.service.provision.HostProvisionOwner;
import com.easyshell.server.service.provision.HostProvisionTransport;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.util.CryptoUtils;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HostProvisionAttemptsTest {
    @TempDir Path temp;

    private final DriverManagerDataSource source = new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
    private final JdbcTemplate jdbc = new JdbcTemplate(source);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final UserRepository accounts = mock(UserRepository.class);
    private final ObjectProvider<HostProvisionTransport> transport = mock(ObjectProvider.class);

    private void seed() {
        // The template already ran the complete db/migration chain once per test JVM.
        jdbc.update("INSERT INTO host_credential(ip,ssh_port,ssh_username,auth_type,provision_status) VALUES('example.test',22,'root','password','SAVED')");
        var user = new User(); user.setId(7L); user.setUsername("effective-account"); user.setStatus(1);
        when(users.requireActive(any(org.springframework.security.core.Authentication.class))).thenReturn(user);
        // requireActive(null) is intentional in this isolated coordinator test, not an auth bypass in production.
        when(users.requireActive((org.springframework.security.core.Authentication) isNull())).thenReturn(user);
        when(accounts.findByIdForUpdate(7L)).thenReturn(Optional.of(user));
    }

    private HostProvisionAttempts coordinator(String lock) {
        return coordinator(jdbc, new DataSourceTransactionManager(source));
    }

    private HostProvisionAttempts coordinator(JdbcTemplate statements, DataSourceTransactionManager manager) {
        var coordinator = new HostProvisionAttempts(statements, manager, users, accounts, audit, transport);
        ReflectionTestUtils.setField(coordinator, "ownership", new HostProvisionOwner(statements.getDataSource()));
        var settings=mock(com.easyshell.server.service.provision.HostProvisionSettings.class);
        when(settings.freeze()).thenReturn(new com.easyshell.server.service.provision.HostProvisionSettings.Snapshot(
                "https://example.test","synthetic","unused","unused","","","","test","go1.26.0",new byte[]{1}));
        ReflectionTestUtils.setField(coordinator, "settings", settings);
        coordinator.recover();
        return coordinator;
    }

    private HikariDataSource oneUsableConnectionPool() {
        var config = new HikariConfig();
        config.setJdbcUrl(source.getUrl());
        config.setUsername("sa");
        config.setMaximumPoolSize(2);
        config.setConnectionTimeout(250);
        return new HikariDataSource(config);
    }

    @Test void archiveThroughServiceUsesOneCheckoutInAdditionToTheOwner() {
        seed();
        try (var pool = oneUsableConnectionPool()) {
            var manager = new DataSourceTransactionManager(pool);
            var pooledJdbc = new JdbcTemplate(pool);
            try (var owner = new Closing(coordinator(pooledJdbc, manager))) {
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
                var target = new HostProvisionServiceImpl(mock(HostCredentialRepository.class), mock(AgentRepository.class),
                        mock(CryptoUtils.class), new TransactionTemplate(manager), mock(SystemConfigRepository.class));
                ReflectionTestUtils.setField(target, "users", users);
                ReflectionTestUtils.setField(target, "attempts", owner.value);
                var advice = new TransactionInterceptor();
                advice.setTransactionManager(manager);
                advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
                var proxy = new ProxyFactory(target);
                proxy.addAdvice(advice);
                var service = (HostProvisionService) proxy.getProxy();

                var active = accounts.findByIdForUpdate(7L);
                when(accounts.findByIdForUpdate(7L)).thenReturn(Optional.empty());
                assertThatThrownBy(() -> service.deleteById(1L))
                        .isInstanceOf(BusinessException.class).hasMessage("ACTIVE_USER_REQUIRED");
                when(accounts.findByIdForUpdate(7L)).thenReturn(active);

                pooledJdbc.update("UPDATE host_credential SET lifecycle_session_id='busy' WHERE id=1");
                assertThatThrownBy(() -> service.deleteById(1L))
                        .isInstanceOf(BusinessException.class).hasMessage("PROVISION_ALREADY_ACTIVE");
                pooledJdbc.update("UPDATE host_credential SET lifecycle_session_id=NULL WHERE id=1");
                verifyNoInteractions(audit);

                doThrow(new IllegalStateException("synthetic archive audit failure")).doAnswer(invocation -> {
                    assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(2);
                    pooledJdbc.update("INSERT INTO audit_log(user_id,username,action,resource_type,resource_id,detail,ip,result) "
                            + "VALUES(?,?,?,?,?,?,?,?)", invocation.getArguments());
                    return null;
                }).when(audit).logSync(7L, "effective-account", "HOST_CREDENTIAL_ARCHIVED", "host_credential",
                        "1", "ARCHIVED", null, "success");
                assertThatThrownBy(() -> service.deleteById(1L)).hasMessage("synthetic archive audit failure");
                assertThat(pooledJdbc.queryForObject("SELECT archived_at FROM host_credential WHERE id=1",
                        LocalDateTime.class)).isNull();

                service.deleteById(1L);

                assertThat(pooledJdbc.queryForObject("SELECT archived_at FROM host_credential WHERE id=1",
                        LocalDateTime.class)).isNotNull();
                assertThat(pooledJdbc.queryForList("SELECT resource_id FROM audit_log WHERE action='HOST_CREDENTIAL_ARCHIVED'",
                        String.class)).containsExactly("1");
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
                verifyNoInteractions(transport);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void workerRejectionCommitsTerminalReceiptWithTheAdmissionCheckout(boolean shutdown) {
        seed();
        try (var pool = oneUsableConnectionPool()) {
            var manager = new DataSourceTransactionManager(pool);
            var pooledJdbc = new JdbcTemplate(pool);
            try (var owner = new Closing(coordinator(pooledJdbc, manager))) {
                var workers = workers(owner.value);
                var release = new CountDownLatch(1);
                try {
                    if (shutdown) {
                        doAnswer(invocation -> {
                            workers.shutdown();
                            return null;
                        }).when(audit).logSync(any(), any(), eq("HOST_PROVISION_QUEUED"), any(), any(), any(), any(), any());
                    } else {
                        occupyWorkers(workers, release);
                        while (workers.getQueue().remainingCapacity() > 0) workers.execute(() -> { });
                        assertThat(owner.value.hasWorkerCapacity()).isFalse();
                    }

                    String attempt = owner.value.queue(1L);

                    var receipt = owner.value.detail(1L, attempt);
                    assertThat(receipt.status()).isEqualTo("FAILED");
                    assertThat(receipt.summary()).isEqualTo("EXECUTOR_REJECTED");
                    assertThat(receipt.finishedAt()).isNotNull();
                    assertThat(receipt.auditPending()).isTrue();
                    assertThat(pooledJdbc.queryForObject("SELECT active_attempt_id FROM host_credential WHERE id=1",
                            String.class)).isNull();
                    assertThat(pooledJdbc.queryForObject("SELECT latest_attempt_id FROM host_credential WHERE id=1",
                            String.class)).isEqualTo(attempt);
                    assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
                    verifyNoInteractions(transport);

                    owner.value.reconcileDeadlinesAndAudit();
                    verify(audit).logSync(7L, "effective-account", "HOST_PROVISION_FINISHED", "host_provision_attempt",
                            attempt, "status=FAILED, summary=EXECUTOR_REJECTED", null, "failure");
                    assertThat(pooledJdbc.queryForObject("SELECT audit_pending FROM host_provision_attempt WHERE id=?",
                            Integer.class, attempt)).isZero();
                } finally {
                    release.countDown();
                }
            }
        }
    }

    @Test void rollbackAndDeadlineCancellationReturnAnUnstartedWorkerSlot() {
        seed();
        var manager = new DataSourceTransactionManager(source);
        try (var owner = new Closing(coordinator(jdbc, manager))) {
            var workers = workers(owner.value);
            var release = new CountDownLatch(1);
            try {
                occupyWorkers(workers, release);
                while (workers.getQueue().remainingCapacity() > 1) workers.execute(() -> { });

                new TransactionTemplate(manager).executeWithoutResult(transaction -> {
                    owner.value.queueLinked(1L, attempt -> { });
                    assertThat(workers.getQueue().remainingCapacity()).isZero();
                    transaction.setRollbackOnly();
                });
                assertThat(workers.getQueue().remainingCapacity()).isEqualTo(1);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_attempt", Integer.class)).isZero();

                String attempt = owner.value.queue(1L);
                assertThat(workers.getQueue().remainingCapacity()).isZero();
                jdbc.update("UPDATE host_provision_attempt SET deadline_at=DATEADD('SECOND',-1,CURRENT_TIMESTAMP) "
                        + "WHERE id=?", attempt);
                owner.value.reconcileDeadlinesAndAudit();

                assertThat(workers.getQueue().remainingCapacity()).isEqualTo(1);
                assertThat(owner.value.detail(1L, attempt).status()).isEqualTo("INTERRUPTED_UNKNOWN");
                assertThat(jdbc.queryForObject("SELECT active_attempt_id FROM host_credential WHERE id=1",
                        String.class)).isNull();
                verifyNoInteractions(transport);
            } finally {
                release.countDown();
            }
        }
    }

    private static ThreadPoolExecutor workers(HostProvisionAttempts coordinator) {
        return (ThreadPoolExecutor) ReflectionTestUtils.getField(coordinator, "executor");
    }

    private static void occupyWorkers(ThreadPoolExecutor workers, CountDownLatch release) {
        for (int i = 0; i < workers.getMaximumPoolSize(); i++) {
            workers.execute(() -> {
                try {
                    release.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }

    @Test void missingProductionTransportTerminatesWithoutRemoteExecution() throws Exception {
        seed();
        try (var owner = new Closing(coordinator("owner"))) {
            String id = owner.value.queue(1L);
            awaitTerminal(id);
            assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id=?", String.class, id)).isEqualTo("FAILED");
            assertThat(jdbc.queryForObject("SELECT summary FROM host_provision_attempt WHERE id=?", String.class, id)).isEqualTo("TRANSPORT_REVIEW_REQUIRED");
            assertThat(jdbc.queryForObject("SELECT active_attempt_id FROM host_credential WHERE id=1", String.class)).isNull();
        }
    }

    @Test void auditRollbackCreatesNoAttemptOrTransportCall() {
        seed();
        doThrow(new IllegalStateException("synthetic audit failure")).when(audit).logSync(any(), any(), eq("HOST_PROVISION_QUEUED"), any(), any(), any(), any(), any());
        try (var owner = new Closing(coordinator("owner"))) {
            assertThatThrownBy(() -> owner.value.queue(1L)).isInstanceOf(IllegalStateException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_attempt", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT provision_status FROM host_credential WHERE id=1", String.class)).isEqualTo("SAVED");
            verifyNoInteractions(transport);
        }
    }

    @Test void linkedReferenceRollbackNeverStartsTransport() {
        seed();
        jdbc.execute("CREATE TABLE test_link(parent_call_id VARCHAR(64),tool_call_id VARCHAR(128),credential_id BIGINT,provision_attempt_id VARCHAR(36),operation VARCHAR(16),submitted_by BIGINT)");
        try(var owner=new Closing(coordinator("owner"))) {
            var transaction=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(source));
            assertThatThrownBy(()->transaction.execute(status->owner.value.queueLinked(1L,id->{
                jdbc.update("INSERT INTO test_link(parent_call_id,tool_call_id,credential_id,provision_attempt_id,operation,submitted_by) VALUES('parent','tool',1,?,'INSTALL',7)",id);
                throw new IllegalStateException("REFERENCE_COMMIT_FAILED");
            }))).hasMessage("REFERENCE_COMMIT_FAILED");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_attempt",Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM test_link",Integer.class)).isZero();
            verifyNoInteractions(transport);
        }
    }

    @Test void linkedAttemptIsVisibleWithReferenceBeforeTransportAndSurvivesRecovery() throws Exception {
        seed();
        jdbc.execute("CREATE TABLE test_link(parent_call_id VARCHAR(64),tool_call_id VARCHAR(128),credential_id BIGINT,provision_attempt_id VARCHAR(36),operation VARCHAR(16),submitted_by BIGINT)");
        var seen=new CountDownLatch(1);
        when(transport.getIfAvailable()).thenReturn(context->{
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM test_link r JOIN host_provision_attempt a ON a.id=r.provision_attempt_id WHERE r.parent_call_id='parent' AND r.tool_call_id='tool'",Integer.class)).isEqualTo(1);
            seen.countDown();
            return new HostProvisionTransport.Result("INTERRUPTED_UNKNOWN","unknown");
        });
        String id;
        try(var owner=new Closing(coordinator("owner"))) {
            var transaction=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(source));
            id=transaction.execute(status->owner.value.queueLinked(1L,attempt->jdbc.update(
                    "INSERT INTO test_link(parent_call_id,tool_call_id,credential_id,provision_attempt_id,operation,submitted_by) VALUES('parent','tool',1,?,'INSTALL',7)",attempt)));
            assertThat(seen.await(5,TimeUnit.SECONDS)).isTrue(); awaitTerminal(id);
        }
        reset(transport);
        try(var recovered=new Closing(coordinator("owner"))) {
            assertThat(jdbc.queryForObject("SELECT provision_attempt_id FROM test_link WHERE parent_call_id='parent' AND tool_call_id='tool'",String.class)).isEqualTo(id);
            assertThatThrownBy(()->recovered.value.queue(1L)).hasMessage("TARGET_RECONCILIATION_REQUIRED");
            verifyNoInteractions(transport);
        }
    }

    @Test void fakeTransportSeesCommitAndConcurrentQueueIsRejected() throws Exception {
        seed();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        when(transport.getIfAvailable()).thenReturn(context -> {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_attempt WHERE claim_token IS NOT NULL", Integer.class)).isEqualTo(1);
            entered.countDown(); release.await(5, TimeUnit.SECONDS);
            return new HostProvisionTransport.Result("INSTALLED_UNVERIFIED", "secret-must-not-be-stored");
        });
        try (var owner = new Closing(coordinator("owner"))) {
            String id = owner.value.queue(1L);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> owner.value.queue(1L)).hasMessage("PROVISION_ALREADY_ACTIVE");
            assertThatThrownBy(() -> owner.value.archive(1L)).hasMessage("PROVISION_ALREADY_ACTIVE");
            release.countDown(); awaitTerminal(id);
            assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id=?", String.class, id)).isEqualTo("INSTALLED_UNVERIFIED");
            assertThat(jdbc.queryForObject("SELECT stage_log FROM host_provision_attempt WHERE id=?", String.class, id)).doesNotContain("secret");
            assertThatThrownBy(() -> owner.value.queue(1L)).hasMessage("TARGET_RECONCILIATION_REQUIRED");
        } finally { release.countDown(); }
    }

    @Test void boundRetryConsumesTheSessionFrozenAtQueueTime() throws Exception {
        seed();
        jdbc.update("UPDATE host_credential SET bootstrap_session_id='session-A' WHERE id=1");
        jdbc.update("INSERT INTO agent_bootstrap_session(id,token_hash,agent_id,mode,operation,generation,"
                + "server_url,hostname,status,initiated_by,expires_at,created_at) VALUES('session-A','hash',"
                + "'ag-bound','bound','INSTALL',3,'https://example.test','host','WAITING',7,"
                + "TIMESTAMPADD(MINUTE,30,CURRENT_TIMESTAMP),CURRENT_TIMESTAMP)");
        var bootstrap = mock(com.easyshell.server.service.AgentBootstrapService.class);
        when(bootstrap.boundDeployMaterial("session-A")).thenReturn(
                new com.easyshell.server.service.provision.AttemptContext.BoundBootstrap(
                        "session-A", "ag-bound", 3, "e".repeat(43), "https://example.test", false));
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var captured = new java.util.concurrent.atomic.AtomicReference<String>();
        when(transport.getIfAvailable()).thenReturn(context -> {
            captured.set(context.bootstrap == null ? null : context.bootstrap.sessionId());
            entered.countDown(); release.await(5, TimeUnit.SECONDS);
            return new HostProvisionTransport.Result("INSTALLED_UNVERIFIED", "LOCAL_SERVICE_VERIFIED_REGISTRATION_UNBOUND");
        });
        try (var owner = new Closing(coordinator("owner"))) {
            ReflectionTestUtils.setField(owner.value, "bootstrap", bootstrap);
            String id = owner.value.queue(1L);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            // A concurrent retry refreshes the mutable credential reference after enqueue.
            jdbc.update("UPDATE host_credential SET bootstrap_session_id='session-B' WHERE id=1");
            release.countDown();
            awaitTerminal(id);
            assertThat(captured.get()).isEqualTo("session-A");
            assertThat(jdbc.queryForObject("SELECT bootstrap_session_id FROM host_provision_attempt WHERE id=?", String.class, id))
                    .isEqualTo("session-A");
        } finally { release.countDown(); }
    }

    @Test void startupExcludesSecondOwnerAndNeverRedeliversUnknownAttempt() throws Exception {
        seed();
        var first = coordinator("owner");
        try {
            assertThatThrownBy(() -> coordinator("owner")).hasMessageContaining("exclusive single-server");
            jdbc.update("INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,status,owner_id,summary,stage_log,created_at,updated_at,deadline_at) VALUES('old',1,7,'historical-account','STARTING','old-owner','STARTING','STARTING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
            jdbc.update("UPDATE host_credential SET active_attempt_id='old',latest_attempt_id='old',provision_status='STARTING' WHERE id=1");
        } finally { first.close(); }
        try (var recovered = new Closing(coordinator("owner"))) {
            assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id='old'", String.class)).isEqualTo("INTERRUPTED_UNKNOWN");
            assertThatThrownBy(() -> recovered.value.queue(1L)).hasMessage("TARGET_RECONCILIATION_REQUIRED");
            verifyNoInteractions(transport);
            recovered.value.archive(1L);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_attempt", Integer.class)).isEqualTo(1);
        }
    }

    @Test void takeoverRequiresExistingInspectionAndQueuesExplicitOperation() throws Exception {
        seed();
        var entered=new CountDownLatch(1);
        when(transport.getIfAvailable()).thenReturn(context->{
            assertThat(context.operation).isEqualTo("TAKEOVER");
            entered.countDown();
            return new HostProvisionTransport.Result("INSTALLED_UNVERIFIED","LOCAL_SERVICE_VERIFIED_REGISTRATION_UNBOUND");
        });
        try (var owner = new Closing(coordinator("owner"))) {
            assertThatThrownBy(() -> owner.value.queue(1L, "TAKEOVER")).hasMessage("TAKEOVER_NOT_ELIGIBLE");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_attempt", Integer.class)).isZero();
            jdbc.update("UPDATE host_credential SET provision_status='EXISTING_INSTALLATION' WHERE id=1");
            String id = owner.value.queue(1L, "TAKEOVER");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            awaitTerminal(id);
            assertThat(jdbc.queryForObject("SELECT operation FROM host_provision_attempt WHERE id=?", String.class, id)).isEqualTo("TAKEOVER");
            assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id=?", String.class, id)).isEqualTo("INSTALLED_UNVERIFIED");
        }
    }

    @Test void terminalAuditFailureDoesNotUndoOutcomeOrRepeatTransport() throws Exception {
        seed();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(transport.getIfAvailable()).thenReturn(context -> {
            calls.incrementAndGet(); return new HostProvisionTransport.Result("INSTALLED_UNVERIFIED", "ignored");
        });
        doThrow(new IllegalStateException("synthetic failure")).when(audit).logSync(any(), any(), eq("HOST_PROVISION_FINISHED"), any(), any(), any(), any(), any());
        try (var owner = new Closing(coordinator("owner"))) {
            String id = owner.value.queue(1L); awaitTerminal(id);
            owner.value.reconcileDeadlinesAndAudit();
            assertThat(jdbc.queryForObject("SELECT audit_pending FROM host_provision_attempt WHERE id=?", Integer.class, id)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id=?", String.class, id)).isEqualTo("INSTALLED_UNVERIFIED");
            assertThat(calls.get()).isEqualTo(1);
            reset(audit); owner.value.reconcileDeadlinesAndAudit();
            assertThat(jdbc.queryForObject("SELECT audit_pending FROM host_provision_attempt WHERE id=?", Integer.class, id)).isZero();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "INSTALLED_UNVERIFIED, success",
            "BLOCKED_EXISTING_INSTALLATION, failure",
            "FRESH_INSTALL_ELIGIBLE, success",
            "EXISTING_INSTALLATION, success",
            "RECONCILIATION_INCONCLUSIVE, unknown",
            "INTERRUPTED_UNKNOWN, unknown"
    })
    void longTerminalStatusIsPreservedInAuditDetailAndRetried(String outcome, String result) {
        seed();
        try (var owner = new Closing(coordinator("owner"))) {
            jdbc.update("INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,status,owner_id,summary,stage_log,created_at,updated_at,deadline_at,finished_at,audit_pending) VALUES('terminal',1,7,'account',?,'owner','FIXED_SUMMARY','',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,1)", outcome);
            doThrow(new IllegalStateException("synthetic audit failure")).doNothing().when(audit)
                    .logSync(eq(7L), eq("account"), eq("HOST_PROVISION_FINISHED"), eq("host_provision_attempt"), eq("terminal"),
                            eq("status=" + outcome + ", summary=FIXED_SUMMARY"), isNull(), eq(result));

            owner.value.reconcileDeadlinesAndAudit();
            assertThat(jdbc.queryForObject("SELECT audit_pending FROM host_provision_attempt WHERE id='terminal'", Integer.class)).isEqualTo(1);
            owner.value.reconcileDeadlinesAndAudit();
            assertThat(jdbc.queryForObject("SELECT audit_pending FROM host_provision_attempt WHERE id='terminal'", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id='terminal'", String.class)).isEqualTo(outcome);
            verify(audit, times(2)).logSync(eq(7L), eq("account"), eq("HOST_PROVISION_FINISHED"), eq("host_provision_attempt"), eq("terminal"),
                    eq("status=" + outcome + ", summary=FIXED_SUMMARY"), isNull(), eq(result));
            verifyNoInteractions(transport);
        }
    }

    @Test void deadlineUnknownRejectsLateManagedSuccessAndBlocksArchiveUntilActualExit() throws Exception {
        seed();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var fenced=new java.util.concurrent.atomic.AtomicBoolean();
        when(transport.getIfAvailable()).thenReturn(context->{
            entered.countDown();
            boolean done=false;
            while(!done){try{done=release.await(5,TimeUnit.SECONDS);}catch(InterruptedException ignored){/* emulate slow external completion */}}
            try{context.managed(new com.easyshell.server.service.provision.AttemptContext.ManagedChange("not-created",1,"PREPARED","INSTALLED",null,null));}
            catch(Exception rejected){fenced.set(true);}
            return new HostProvisionTransport.Result("INSTALLED_UNVERIFIED","ignored");
        });
        try(var owner=new Closing(coordinator("owner"))){
            String id=owner.value.queue(1L);assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            jdbc.update("UPDATE host_provision_attempt SET deadline_at=DATEADD('SECOND',-1,CURRENT_TIMESTAMP) WHERE id=?",id);
            owner.value.reconcileDeadlinesAndAudit();
            assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id=?",String.class,id)).isEqualTo("INTERRUPTED_UNKNOWN");
            assertThatThrownBy(()->owner.value.archive(1L)).hasMessage("PROVISION_ALREADY_ACTIVE");
            release.countDown();
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(!fenced.get()&&System.nanoTime()<until)Thread.sleep(10);
            assertThat(fenced).isTrue();
            assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id=?",String.class,id)).isEqualTo("INTERRUPTED_UNKNOWN");
        }finally{release.countDown();}
    }

    private void awaitTerminal(String id) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < until) {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_attempt a JOIN host_credential c ON c.id=a.credential_id WHERE a.id=? AND a.finished_at IS NOT NULL AND c.active_attempt_id IS NULL", Integer.class, id) == 1) return;
            Thread.sleep(10);
        }
        fail("Attempt did not reach terminal state");
    }
    private void managedFixture(){
        jdbc.update("INSERT INTO host_managed_install(id,credential_id,attempt_id,install_nonce,target_revision,agent_id,arch,host_key_sha256,binary_sha256,config_sha256,unit_sha256,unit_path,inventory_json,lifecycle,created_at,updated_at) VALUES('managed',1,'previous',?,1,'synthetic-agent','amd64',?,?,? ,?,'/etc/systemd/system/easyshell-agent.service','[]','INSTALLED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)","a".repeat(64),"b".repeat(64),"c".repeat(64),"d".repeat(64),"e".repeat(64));
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('synthetic-agent',3,1)");
    }

    @ParameterizedTest
    @CsvSource({"true, UNINSTALLED", "false, INTERRUPTED_UNKNOWN"})
    void uninstallStagePreservesHostLinkAndClearsDeletingOnFailure(boolean succeeds, String expected) throws Exception {
        seed();
        managedFixture();
        jdbc.update("INSERT INTO agent(id,ip,hostname,status) VALUES('synthetic-agent','127.0.0.1','fixture',1)");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(transport.getIfAvailable()).thenReturn(context -> {
            context.step("UNINSTALLING");
            context.beforeMutation();
            context.managed(new com.easyshell.server.service.provision.AttemptContext.ManagedChange(
                    "managed", 1, "INSTALLED", "OPERATING", null, null));
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("fixture timed out");
            if (!succeeds) throw new IllegalStateException("synthetic interruption");
            context.managed(new com.easyshell.server.service.provision.AttemptContext.ManagedChange(
                    "managed", 2, "OPERATING", "UNINSTALLED_RESIDUALS", null, null));
            return new HostProvisionTransport.Result("UNINSTALLED", "UNINSTALLED_CLEAN");
        });
        try (var owner = new Closing(coordinator("owner"))) {
            String id = owner.value.consumeConfirmation(1L, owner.value.prepareConfirmation(1L, "UNINSTALL").id());
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(owner.value.detail(1L, id).status()).isEqualTo("UNINSTALLING");
                assertThat(owner.value.linkedAgentId(1L)).isEqualTo("synthetic-agent");
                assertThat(jdbc.queryForObject("SELECT lifecycle_state FROM agent WHERE id='synthetic-agent'", String.class)).isEqualTo("DELETING");
            } finally {
                release.countDown();
            }
            awaitTerminal(id);
            assertThat(owner.value.detail(1L, id).status()).isEqualTo(expected);
            assertThat(owner.value.linkedAgentId(1L)).isEqualTo("synthetic-agent");
            if (!succeeds) {
                assertThat(owner.value.managedCredentialForAgent("synthetic-agent")).isNull();
                assertThat(jdbc.queryForObject("SELECT lifecycle_state FROM agent WHERE id='synthetic-agent'", String.class)).isNull();
            }
        }
    }
    @Test void concurrentConfirmationIndependentTransactionsConsumeExactlyOnce()throws Exception{
        seed();managedFixture();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        when(transport.getIfAvailable()).thenReturn(context->{calls.incrementAndGet();entered.countDown();release.await(5,TimeUnit.SECONDS);return new HostProvisionTransport.Result("FAILED","ignored");});
        try(var owner=new Closing(coordinator("owner"))){
            var confirmation=owner.value.prepareConfirmation(1L,"UNINSTALL");
            var pool=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);
            try{
                java.util.concurrent.Callable<Boolean> consume=()->{start.await();try{owner.value.consumeConfirmation(1L,confirmation.id());return true;}catch(com.easyshell.server.common.exception.BusinessException rejected){return false;}};
                var a=pool.submit(consume);var b=pool.submit(consume);start.countDown();
                assertThat(java.util.List.of(a.get(5,TimeUnit.SECONDS),b.get(5,TimeUnit.SECONDS))).containsExactlyInAnyOrder(true,false);
                assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_attempt",Integer.class)).isEqualTo(1);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM host_provision_confirmation WHERE consumed_at IS NOT NULL",Integer.class)).isEqualTo(1);
                assertThat(calls.get()).isEqualTo(1);
                verify(audit,times(1)).logSync(any(),any(),eq("HOST_PROVISION_QUEUED"),any(),any(),any(),any(),any());
            }finally{release.countDown();pool.shutdownNow();}
        }finally{release.countDown();}
    }

    @Test void zeroRowTerminalCasRollsBackLifecyclePromotion()throws Exception{
        seed();managedFixture();
        try(var owner=new Closing(coordinator("owner"))){
            jdbc.update("INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,status,claim_token,owner_id,summary,stage_log,created_at,updated_at,deadline_at) VALUES('cas',1,7,'account','VERIFYING','claim','owner','VERIFYING','VERIFYING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,DATEADD('MINUTE',5,CURRENT_TIMESTAMP))");
            @SuppressWarnings("unchecked") var pending=(java.util.Map<String,com.easyshell.server.service.provision.AttemptContext.ManagedChange>)ReflectionTestUtils.getField(owner.value,"pendingManagedSuccess");
            pending.put("cas",new com.easyshell.server.service.provision.AttemptContext.ManagedChange("managed",1,"INSTALLED","INSTALLED","f".repeat(64),null));
            assertThatThrownBy(()->ReflectionTestUtils.invokeMethod(owner.value,"finish","cas","WRONG_STAGE","claim","INSTALLED_UNVERIFIED","INSTALLED_UNVERIFIED")).hasMessage("TERMINAL_ATTEMPT_CAS_FAILED");
            assertThat(jdbc.queryForObject("SELECT revision FROM host_managed_install WHERE id='managed'",Long.class)).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT binary_sha256 FROM host_managed_install WHERE id='managed'",String.class)).isEqualTo("c".repeat(64));
            assertThat(jdbc.queryForObject("SELECT finished_at FROM host_provision_attempt WHERE id='cas'",java.sql.Timestamp.class)).isNull();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void localVerificationAndAuthenticatedRegistrationReconcileInEitherOrder(boolean proofFirst) throws Exception {
        seed();
        var post = new com.easyshell.server.service.provision.RegistrationPostProcessService(jdbc,
                mock(com.easyshell.server.service.provision.RegistrationDetectionService.class));
        var transaction = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(source));
        String nonce = "a".repeat(64);
        Runnable proof = () -> transaction.executeWithoutResult(status -> post.enqueue("synthetic-agent", 1, nonce, null));
        when(transport.getIfAvailable()).thenReturn(context -> {
            context.managed(new com.easyshell.server.service.provision.AttemptContext.ManagedChange(
                    "proof-install", 0, null, "PREPARED", null, java.util.Map.of(
                    "nonce", nonce, "agent", "synthetic-agent", "arch", "amd64", "key", "key", "binary", "binary",
                    "config", "config", "unit", "unit", "unitPath", "unit-path", "inventory", "[]")));
            if (proofFirst) proof.run();
            context.managed(new com.easyshell.server.service.provision.AttemptContext.ManagedChange(
                    "proof-install", 1, "PREPARED", "INSTALLED", null, null));
            return new HostProvisionTransport.Result("INSTALLED_UNVERIFIED", "LOCAL_SERVICE_VERIFIED_REGISTRATION_UNBOUND");
        });
        try (var owner = new Closing(coordinator("owner"))) {
            String id = owner.value.queue(1L);
            awaitTerminal(id);
            if (!proofFirst) {
                assertThat(owner.value.detail(1L, id).status()).isEqualTo("INSTALLED_UNVERIFIED");
                proof.run();
            }
            assertThat(owner.value.detail(1L, id).status()).isEqualTo("INSTALLED_VERIFIED");
            assertThat(jdbc.queryForObject("SELECT provision_status FROM host_credential WHERE id=1", String.class))
                    .isEqualTo("INSTALLED_VERIFIED");
        }
    }
    @Test void terminalWriteFaultRollsBackPromotionThenSuccessfulRetryCommitsBoth()throws Exception{
        seed();managedFixture();
        try(var owner=new Closing(coordinator("owner"))){
            jdbc.update("INSERT INTO host_provision_attempt(id,credential_id,initiated_by,actor_name,status,claim_token,owner_id,summary,stage_log,created_at,updated_at,deadline_at) VALUES('fault',1,7,'account','VERIFYING','claim','owner','VERIFYING','VERIFYING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,DATEADD('MINUTE',5,CURRENT_TIMESTAMP))");
            @SuppressWarnings("unchecked") var pending=(java.util.Map<String,com.easyshell.server.service.provision.AttemptContext.ManagedChange>)ReflectionTestUtils.getField(owner.value,"pendingManagedSuccess");
            pending.put("fault",new com.easyshell.server.service.provision.AttemptContext.ManagedChange("managed",1,"INSTALLED","INSTALLED","f".repeat(64),null));
            var failing=spy(jdbc);
            doThrow(new org.springframework.dao.DataIntegrityViolationException("synthetic terminal write fault")).when(failing).update(startsWith("UPDATE host_provision_attempt SET status=?,summary=?,stage_log=CONCAT"),any(Object[].class));
            ReflectionTestUtils.setField(owner.value,"jdbc",failing);
            assertThatThrownBy(()->ReflectionTestUtils.invokeMethod(owner.value,"finish","fault","VERIFYING","claim","INSTALLED_UNVERIFIED","INSTALLED_UNVERIFIED")).hasMessage("synthetic terminal write fault");
            assertThat(jdbc.queryForObject("SELECT revision FROM host_managed_install WHERE id='managed'",Long.class)).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT finished_at FROM host_provision_attempt WHERE id='fault'",java.sql.Timestamp.class)).isNull();
            ReflectionTestUtils.setField(owner.value,"jdbc",jdbc);
            ReflectionTestUtils.invokeMethod(owner.value,"finish","fault","VERIFYING","claim","INSTALLED_UNVERIFIED","INSTALLED_UNVERIFIED");
            assertThat(jdbc.queryForObject("SELECT revision FROM host_managed_install WHERE id='managed'",Long.class)).isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT status FROM host_provision_attempt WHERE id='fault'",String.class)).isEqualTo("INSTALLED_UNVERIFIED");
        }
    }
    @Test void confirmationExpiryRevisionActorReplayAndAuditRollback()throws Exception{
        seed();managedFixture();
        try(var owner=new Closing(coordinator("owner"))){
            var expired=owner.value.prepareConfirmation(1L,"UNINSTALL");
            jdbc.update("UPDATE host_provision_confirmation SET expires_at=DATEADD('SECOND',-1,CURRENT_TIMESTAMP) WHERE id=?",expired.id());
            assertThatThrownBy(()->owner.value.consumeConfirmation(1L,expired.id())).hasMessage("CONFIRMATION_INVALID_OR_EXPIRED");
            var changed=owner.value.prepareConfirmation(1L,"UNINSTALL");
            jdbc.update("UPDATE host_managed_install SET revision=revision+1 WHERE id='managed'");
            assertThatThrownBy(()->owner.value.consumeConfirmation(1L,changed.id())).hasMessage("CONFIRMATION_TARGET_CHANGED");
            var wrongActor=owner.value.prepareConfirmation(1L,"UNINSTALL");
            jdbc.update("UPDATE host_provision_confirmation SET actor_id=8 WHERE id=?",wrongActor.id());
            assertThatThrownBy(()->owner.value.consumeConfirmation(1L,wrongActor.id())).hasMessage("CONFIRMATION_INVALID_OR_EXPIRED");
            var target=owner.value.prepareConfirmation(1L,"UNINSTALL");
            jdbc.update("UPDATE host_credential SET target_revision=2 WHERE id=1");
            assertThatThrownBy(()->owner.value.consumeConfirmation(1L,target.id())).hasMessage("CONFIRMATION_TARGET_CHANGED");
            jdbc.update("UPDATE host_credential SET target_revision=1 WHERE id=1");
            var rollback=owner.value.prepareConfirmation(1L,"UNINSTALL");
            doThrow(new IllegalStateException("audit failure")).when(audit).logSync(any(),any(),eq("HOST_PROVISION_QUEUED"),any(),any(),any(),any(),any());
            assertThatThrownBy(()->owner.value.consumeConfirmation(1L,rollback.id())).hasMessage("audit failure");
            assertThat(jdbc.queryForObject("SELECT consumed_at FROM host_provision_confirmation WHERE id=?",java.sql.Timestamp.class,rollback.id())).isNull();
            reset(audit);
            String id=owner.value.consumeConfirmation(1L,rollback.id());awaitTerminal(id);
            assertThatThrownBy(()->owner.value.consumeConfirmation(1L,rollback.id())).isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        }
    }

    @Test void managedPromotionRemainsIneligibleUntilAtomicTerminalCommit()throws Exception{
        seed();
        var observed=new CountDownLatch(1);var release=new CountDownLatch(1);
        when(transport.getIfAvailable()).thenReturn(context->{
            var p=new java.util.HashMap<String,Object>();
            p.put("nonce","a".repeat(64));p.put("agent","synthetic");p.put("arch","amd64");p.put("key","b".repeat(64));p.put("binary","c".repeat(64));p.put("config","d".repeat(64));p.put("unit","e".repeat(64));p.put("unitPath","/synthetic");p.put("inventory","[]");
            context.managed(new com.easyshell.server.service.provision.AttemptContext.ManagedChange("new-install",0,null,"PREPARED",null,p));
            context.managed(new com.easyshell.server.service.provision.AttemptContext.ManagedChange("new-install",1,"PREPARED","INSTALLED",null,null));
            observed.countDown();release.await(5,TimeUnit.SECONDS);
            return new HostProvisionTransport.Result("INSTALLED_UNVERIFIED","ignored");
        });
        try(var owner=new Closing(coordinator("owner"))){
            String id=owner.value.queue(1L);assertThat(observed.await(5,TimeUnit.SECONDS)).isTrue();
            assertThat(jdbc.queryForObject("SELECT lifecycle FROM host_managed_install WHERE id='new-install'",String.class)).isEqualTo("PREPARED");
            jdbc.update("UPDATE host_provision_attempt SET deadline_at=DATEADD('SECOND',-1,CURRENT_TIMESTAMP) WHERE id=?",id);
            owner.value.reconcileDeadlinesAndAudit();release.countDown();awaitTerminal(id);
            assertThat(jdbc.queryForObject("SELECT lifecycle FROM host_managed_install WHERE id='new-install'",String.class)).isEqualTo("UNKNOWN");
        }finally{release.countDown();}
    }
    private record Closing(HostProvisionAttempts value) implements AutoCloseable {
        @Override public void close() { value.close(); }
    }
}
