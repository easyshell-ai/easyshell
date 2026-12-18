package com.easyshell.server.service;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.service.impl.*;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.websocket.TaskLogWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.*;
import org.flywaydb.core.Flyway;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Real MySQL transactions, synthetic host identity, mock sender. No actual Agent execution.
 * Independently prepared guard-only random database, proof account, same URL format and
 * PASSWORD_FILE/NONCE_FILE convention as identity proof, but EASYSHELL_LITE_DISPATCH_MYSQL_*.
 * No cleanup; retain all rows and trigger evidence after success or failure.
 */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_LITE_DISPATCH_MYSQL_URL", matches = "(?s).+")
class LiteDispatchMySqlTest {
    @Configuration
    // Match Boot's class-proxy transaction configuration: the dispatcher injects
    // the concrete confirmation service as well as collecting its verifier interface.
    @EnableTransactionManagement(proxyTargetClass = true)
    @EnableJpaRepositories(basePackageClasses = TaskRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = {
                    TaskRepository.class, JobRepository.class, AgentRepository.class,
                    DispatchConfirmationRepository.class, UserRepository.class, AuditLogRepository.class}))
    @Import({TaskServiceImpl.class, TaskCounterService.class, DispatchConfirmationService.class,
            DispatchConfirmationFailureAudit.class, TaskTargetSnapshotRepository.class})
    static class Config {
        @Bean static org.springframework.context.support.PropertySourcesPlaceholderConfigurer syntheticAuthProperties() {
            // Plain AnnotationConfigApplicationContext does not load Boot's application properties.
            // @Value injection still runs on @Bean Mockito instances, including JwtUtils.
            var properties = new Properties();
            properties.setProperty("easyshell.auth.jwt-secret", "synthetic-lite-dispatch-proof-key-32-bytes");
            properties.setProperty("easyshell.auth.jwt-expire", "3600000");
            properties.setProperty("easyshell.auth.refresh-expire", "86400000");
            properties.setProperty("easyshell.auth.agent-token-expire", "3600000");
            var configurer = new org.springframework.context.support.PropertySourcesPlaceholderConfigurer();
            configurer.setProperties(properties);
            configurer.setLocalOverride(true);
            return configurer;
        }
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource source) {
            var f = new LocalContainerEntityManagerFactoryBean(); f.setDataSource(source);
            f.setPackagesToScan("com.easyshell.server.model.entity"); f.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            f.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none", "hibernate.show_sql", "false",
                    "hibernate.dialect", "org.hibernate.dialect.MySQLDialect")); return f;
        }
        @Bean PlatformTransactionManager transactionManager(EntityManagerFactory factory) { return new JpaTransactionManager(factory); }
        @Bean JdbcTemplate jdbc(DataSource source) { return new JdbcTemplate(source); }
        @Bean AgentConnectionFence connectionFence(HostIdentityService identities, PlatformTransactionManager manager) {
            return new AgentConnectionFence(identities, manager);
        }
        @Bean JobSendLedger sendLedger(JdbcTemplate jdbc, TaskCounterService counters,
                                       PlatformTransactionManager manager) {
            return new JobSendLedger(jdbc, counters, manager);
        }
        @Bean com.easyshell.server.security.JwtUtils jwtUtils() { return mock(com.easyshell.server.security.JwtUtils.class); }
        @Bean com.easyshell.server.security.AgentCredentialGenerationValidator credentialGenerations() {
            return mock(com.easyshell.server.security.AgentCredentialGenerationValidator.class);
        }
        @Bean LiteUserAccess users(UserRepository users) { return new LiteUserAccess(users); }
        @Bean AuditLogService audit(AuditLogRepository logs) { return new AuditLogServiceImpl(logs); }
        @Bean ObjectMapper mapper() { return new ObjectMapper(); }
        @Bean SensitiveDataFilter filter() { return new SensitiveDataFilter(); }
        @Bean DispatchConfirmationHmac signatures() {
            return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
        }
        @Bean HostIdentityService identities() {
            var h = mock(HostIdentityService.class);
            when(h.lock("mysql-proof-host")).thenReturn(new HostIdentityService.Identity("mysql-proof-host", 7, true)); return h;
        }
        @Bean HostAclService hosts() {
            var h = mock(HostAclService.class);
            when(h.isActiveGeneration(101L, "mysql-proof-host", 7)).thenReturn(true); return h;
        }
        @Bean CommandRiskEngine risks() {
            var r = mock(CommandRiskEngine.class);
            when(r.assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of())); return r;
        }
        @Bean ScriptAccess scripts() { return mock(ScriptAccess.class); }
        @Bean ClusterService clusters() { return mock(ClusterService.class); }
        @Bean TagService tags() { return mock(TagService.class); }
        @Bean TaskLogWebSocketHandler taskSocket() { return mock(TaskLogWebSocketHandler.class); }
        // Spring processes @Autowired fields on @Bean mocks too; WS session validation
        // is outside this database dispatch proof, but its mandatory dependency is explicit.
        @Bean com.easyshell.server.security.UserSessionAccess userSessions() {
            return mock(com.easyshell.server.security.UserSessionAccess.class);
        }
        @Bean AtomicInteger sends() { return new AtomicInteger(); }
        @Bean AgentWebSocketHandler sender(AtomicInteger sends, DataSource source) {
            var sender = mock(AgentWebSocketHandler.class);
            when(sender.dispatchJobDetailed(eq("mysql-proof-host"), any(), anyString(), anyInt(), eq(7L), eq(false))).thenAnswer(inv -> {
                assertEquals("echo {{B}}", inv.getArgument(2));
                assertEquals(60, (Integer) inv.getArgument(3));
                var job = (com.easyshell.server.model.entity.Job) inv.getArgument(1);
                // Independently opened connection must see committed task/job and consumed evidence.
                try (var connection = source.getConnection(); var statement = connection.prepareStatement(
                        "SELECT COUNT(*) FROM job j JOIN task t ON t.id=j.task_id JOIN dispatch_confirmation c "
                                + "ON c.dispatched_task_id=t.id WHERE j.id=? AND c.consumed_at IS NOT NULL")) {
                    statement.setString(1, job.getId());
                    try (var row = statement.executeQuery()) { assertTrue(row.next()); assertEquals(1, row.getInt(1)); }
                }
                sends.incrementAndGet(); return AgentWebSocketHandler.DispatchResult.sent();
            }); return sender;
        }
    }

    @Test void personalConcurrencyConsumptionAndAuditRollbackOnGuardedMySql8() throws Exception {
        var source = new GuardedDispatchMySqlDataSource();
        try (var guard = source.getConnection()) {
            source.requireGuardOnly(guard);
            try (var s = guard.createStatement(); var r = s.executeQuery("SELECT GET_LOCK('easyshell_lite_dispatch_proof',0)")) {
                assertTrue(r.next()); assertEquals(1, r.getInt(1), "Dispatch proof lock unavailable");
            }
            // The nonce guard is the only pre-existing table; baseline at 0 so all
            // official fresh-install migrations run, without recreating business tables.
            var flyway = Flyway.configure().dataSource(source).locations("classpath:db/migration")
                    .baselineOnMigrate(true).baselineVersion("0").cleanDisabled(true).load();
            assertEquals(128, flyway.migrate().migrationsExecuted);
            assertEquals("1.2.129", flyway.info().current().getVersion().getVersion());
            assertEquals(0, flyway.migrate().migrationsExecuted);
            flyway.validate();
            verifySessionApprovalIndex(guard);
            var jdbc = new JdbcTemplate(source); fixture(jdbc);
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getBeanFactory().registerSingleton("dataSource", source); context.register(Config.class); context.refresh();
                verifySessionAndDispatchLocks(context.getBean(PlatformTransactionManager.class), jdbc);
                verifyScheduledDecisionLocks(context.getBean(PlatformTransactionManager.class), jdbc,
                        context.getBean(DispatchConfirmationRepository.class));
                var tasks = context.getBean(TaskService.class); var sends = context.getBean(AtomicInteger.class);
                var pending = tasks.submitForConfirmation(request("concurrent"), 101L, "manual", null);
                assertEquals(403, confirm(tasks, pending.getId(), 102L));
                assertEquals(0, sends.get());
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action='DISPATCH_CONFIRMATION_APPROVE' "
                        + "AND user_id=102 AND username='bob' AND result='failure'", Integer.class));
                var results = race(() -> confirm(tasks, pending.getId(), 101L), () -> confirm(tasks, pending.getId(), 101L));
                assertEquals(1, Collections.frequency(results, 200)); assertEquals(1, Collections.frequency(results, 409));
                awaitSends(sends, 1);
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE resource_id=? "
                        + "AND action='DISPATCH_CONFIRMATION_APPROVE' AND user_id=101 AND username='alice' AND result='failure'",
                        Integer.class, pending.getId()));
                String actual = jdbc.queryForObject("SELECT dispatched_task_id FROM dispatch_confirmation WHERE pending_task_id=?", String.class, pending.getId());
                assertNotNull(actual);
                assertEquals("bash", jdbc.queryForObject("SELECT script_type FROM task WHERE id=?", String.class, actual));
                assertEquals("echo {{B}}", jdbc.queryForObject("SELECT script_content FROM task WHERE id=?", String.class, actual));
                assertEquals(actual, tasks.confirmationSummary(pending.getId()).dispatchedTaskId());
                assertEquals(1L, count(jdbc, "job"));
                assertEquals(2L, count(jdbc, "task_target_snapshot"));
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM dispatch_confirmation WHERE pending_task_id=? "
                        + "AND consumed_at IS NOT NULL AND decided_by=submitted_by", Integer.class, pending.getId()));
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE resource_id=? "
                        + "AND action='DISPATCH_CONFIRMATION_APPROVE' AND user_id=101 AND username='alice' AND result='success'",
                        Integer.class, pending.getId()));
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE resource_id=? "
                        + "AND action='SCRIPT_DISPATCH' AND user_id=101 AND username='alice' AND result='success'",
                        Integer.class, actual));
                assertEquals(409, confirm(tasks, pending.getId(), 101L)); assertEquals(1, sends.get());

                var rollback = tasks.submitForConfirmation(request("rollback"), 101L, "manual", null);
                long taskCount = count(jdbc, "task"), jobCount = count(jdbc, "job"), auditCount = count(jdbc, "audit_log");
                long snapshots = count(jdbc, "task_target_snapshot"), items = count(jdbc, "task_target_snapshot_item");
                jdbc.update("UPDATE lite_dispatch_fault SET reject_approval=1");
                assertThrows(RuntimeException.class, () -> tasks.confirmExecution(rollback.getId(), 101L));
                assertEquals(taskCount, count(jdbc, "task")); assertEquals(jobCount, count(jdbc, "job"));
                assertEquals(auditCount, count(jdbc, "audit_log"));
                assertEquals(snapshots, count(jdbc, "task_target_snapshot")); assertEquals(items, count(jdbc, "task_target_snapshot_item"));
                assertEquals("pending", jdbc.queryForObject("SELECT status FROM dispatch_confirmation WHERE pending_task_id=?", String.class, rollback.getId()));
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM dispatch_confirmation WHERE pending_task_id=? "
                        + "AND consumed_at IS NULL AND dispatched_task_id IS NULL AND decided_by IS NULL", Integer.class, rollback.getId()));
                assertEquals("pending", jdbc.queryForObject("SELECT approval_status FROM task WHERE id=?", String.class, rollback.getId()));
                assertEquals(1, sends.get(), "Rolled-back dispatch must not reach sender");
                jdbc.update("UPDATE lite_dispatch_fault SET reject_approval=0");
                assertEquals(200, confirm(tasks, rollback.getId(), 101L)); awaitSends(sends, 2);
                assertEquals(409, confirm(tasks, rollback.getId(), 101L)); assertEquals(2, sends.get());
            }
        }
    }

    private static TaskCreateRequest request(String name) {
        var r = new TaskCreateRequest(); r.setName(name); r.setScriptType("bash");
        r.setScriptContent("echo {{A}}"); r.setParameters(Map.of("A", "{{B}}", "B", "must-not-render-twice"));
        r.setAgentIds(List.of("mysql-proof-host")); r.setTimeoutSeconds(60); return r;
    }
    private static void verifySessionAndDispatchLocks(PlatformTransactionManager manager, JdbcTemplate jdbc) {
        var sessions = new UserRefreshGenerationRepository(jdbc);
        var independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.executeWithoutResult(tx -> sessions.initialize(101));
        independent.executeWithoutResult(request -> {
            assertEquals(0, sessions.read(101));
            // A replay authenticating the same actor must not look like a revoked account to the send guard.
            independent.executeWithoutResult(dispatch -> {
                assertEquals(List.of(101L), jdbc.queryForList(
                        "SELECT id FROM sys_user WHERE id=101 AND status=1 FOR SHARE SKIP LOCKED", Long.class));
                assertEquals(List.of(0L), jdbc.queryForList(
                        "SELECT generation FROM user_refresh_generation WHERE user_id=101 FOR SHARE SKIP LOCKED", Long.class));
            });
            // The validation transaction still excludes identity writers until it completes.
            independent.executeWithoutResult(writer -> {
                assertTrue(jdbc.queryForList("SELECT id FROM sys_user WHERE id=101 FOR UPDATE SKIP LOCKED").isEmpty());
                assertTrue(jdbc.queryForList("SELECT generation FROM user_refresh_generation WHERE user_id=101 FOR UPDATE SKIP LOCKED").isEmpty());
            });
        });
        independent.executeWithoutResult(writer -> {
            assertEquals(1, sessions.increment(101));
            independent.executeWithoutResult(dispatch -> assertTrue(jdbc.queryForList(
                    "SELECT id FROM sys_user WHERE id=101 AND status=1 FOR SHARE SKIP LOCKED").isEmpty()));
        });
        independent.executeWithoutResult(request -> assertEquals(1, sessions.read(101)));
    }

    private static void verifyScheduledDecisionLocks(PlatformTransactionManager manager, JdbcTemplate jdbc,
                                                     DispatchConfirmationRepository confirmations) {
        jdbc.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,expires_at)
                VALUES('decision-id','pending-id',101,'alice','scheduled','shell','echo','[]','echo',120,
                    'synthetic','MEDIUM','pending',CURRENT_TIMESTAMP(6),TIMESTAMPADD(MINUTE,15,CURRENT_TIMESTAMP(6)))
                """);
        var independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        independent.executeWithoutResult(loser -> {
            var stale = confirmations.findByPendingTaskId("pending-id").orElseThrow();
            independent.executeWithoutResult(winner -> {
                assertEquals("decision-id", confirmations.tryLockScheduledDecision(
                        stale.getId(), stale.getPendingTaskId(), stale.getExpiresAt()).orElseThrow());
                assertTrue(confirmations.tryLockScheduledDecision(
                        stale.getId(), stale.getPendingTaskId(), stale.getExpiresAt().plusSeconds(1)).isEmpty());
                assertEquals(1, jdbc.update("""
                        UPDATE dispatch_confirmation SET status='approved',dispatched_task_id='execution-id',
                            decided_by=101,decided_at=CURRENT_TIMESTAMP(6),consumed_at=CURRENT_TIMESTAMP(6)
                        WHERE id='decision-id'
                        """));
            });
            // A stale snapshot can still say pending. The losing locking read must leave the
            // committed evidence available to the send guard before the loser rolls back.
            assertEquals("pending", stale.getStatus());
            assertTrue(confirmations.tryLockScheduledDecision(
                    stale.getId(), stale.getPendingTaskId(), stale.getExpiresAt()).isEmpty());
            independent.executeWithoutResult(send -> assertEquals(List.of("decision-id"), jdbc.queryForList("""
                    SELECT id FROM dispatch_confirmation WHERE pending_task_id='pending-id'
                        AND dispatched_task_id='execution-id' AND status='approved' FOR UPDATE SKIP LOCKED
                    """, String.class)));
            loser.setRollbackOnly();
        });
    }

    private static int confirm(TaskService tasks, String id, long actor) {
        try { tasks.confirmExecution(id, actor); return 200; } catch (BusinessException expected) { return expected.getCode(); }
    }
    private static List<Integer> race(Callable<Integer> a, Callable<Integer> b) throws Exception {
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1); var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> { ready.countDown(); assertTrue(start.await(5, TimeUnit.SECONDS)); return a.call(); });
            var second = pool.submit(() -> { ready.countDown(); assertTrue(start.await(5, TimeUnit.SECONDS)); return b.call(); });
            assertTrue(ready.await(5, TimeUnit.SECONDS)); start.countDown();
            return List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
    }
    /** Dispatch runs on the after-commit executor, so a committed confirmation is not visible immediately. */
    private static void awaitSends(AtomicInteger sends, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (sends.get() < expected && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(expected, sends.get(), "post-commit dispatch count");
    }
    private static long count(JdbcTemplate jdbc, String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class); }

    private static void verifySessionApprovalIndex(java.sql.Connection connection) throws Exception {
        var db = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true));
        var context = mock(org.flywaydb.core.api.migration.Context.class);
        when(context.getConnection()).thenReturn(connection);
        var migration = new db.migration.V1_2_129__session_approval_index();
        migration.migrate(context);
        String drop = "ALTER TABLE task DROP INDEX idx_task_session_approval";
        db.execute(drop);
        migration.migrate(context);
        db.execute(drop);
        db.execute("CREATE INDEX idx_task_session_approval ON task(approval_session(12),approval_status,created_at)");
        assertThrows(java.sql.SQLException.class, () -> migration.migrate(context));
        db.execute(drop);
        db.execute("ALTER TABLE task DROP COLUMN approval_session");
        db.execute("""
                ALTER TABLE task ADD COLUMN approval_session VARBINARY(256) GENERATED ALWAYS AS
                (JSON_EXTRACT(IF(JSON_VALID(provenance_json),provenance_json,'{}'),'$.sessionID')) VIRTUAL INVISIBLE
                """);
        assertThrows(java.sql.SQLException.class, () -> migration.migrate(context));
        db.execute("ALTER TABLE task DROP COLUMN approval_session");
        String boundary = "🌊".repeat(64);
        var values = List.of("{", "{}", "{\"sessionId\":7}", "{\"sessionId\":\"" + boundary + "x\"}",
                "{\"sessionId\":\"" + boundary + "\"}", "{\"sessionId\":\"Root \"}", "{\"sessionId\":\"root\"}");
        for (int i = 0; i < values.size(); i++) {
            db.update("INSERT INTO task(id,name,status,timeout_seconds,provenance_json) VALUES(?, 'proof',6,60,?)",
                    "index-proof-" + i, values.get(i));
        }
        migration.migrate(context);
        assertEquals("YES", db.queryForObject("SELECT is_nullable FROM information_schema.columns WHERE "
                + "table_schema=SCHEMA() AND table_name='task' AND column_name='approval_session'", String.class));
        assertEquals(values, db.queryForList("SELECT provenance_json FROM task WHERE id LIKE 'index-proof-%' ORDER BY id", String.class));
        assertEquals(List.of(boundary, "Root ", "root"), db.queryForList("""
                SELECT CONVERT(approval_session USING utf8mb4) FROM task
                WHERE id LIKE 'index-proof-%' AND approval_session IS NOT NULL ORDER BY id
                """, String.class));
    }

    private static void fixture(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(101,'alice','synthetic-hash','viewer',1),(102,'bob','synthetic-hash','admin',1)");
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('mysql-proof-host','synthetic-host','127.0.0.1',1)");
        jdbc.execute("CREATE TABLE lite_dispatch_fault(reject_approval INT NOT NULL) ENGINE=InnoDB");
        jdbc.update("INSERT INTO lite_dispatch_fault VALUES(0)");
        jdbc.execute("CREATE TRIGGER lite_dispatch_audit_failure BEFORE INSERT ON audit_log FOR EACH ROW BEGIN "
                + "IF NEW.action='DISPATCH_CONFIRMATION_APPROVE' AND NEW.result='success' AND "
                + "(SELECT reject_approval FROM lite_dispatch_fault LIMIT 1)=1 THEN SIGNAL SQLSTATE '45000' "
                + "SET MESSAGE_TEXT='synthetic confirmation audit persistence failure'; END IF; END");
    }
}
