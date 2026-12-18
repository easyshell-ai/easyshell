package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.UserUpdateRequest;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.RefreshTokenStore;
import com.easyshell.server.service.impl.AuditLogServiceImpl;
import com.easyshell.server.service.impl.UserServiceImpl;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Opt in on a disposable MySQL 8 database; no Docker, cleanup, or real credentials in output.
 * URL: jdbc:mysql://127.0.0.1:<isolated-port>/easyshell_lite_proof_<random-hex>?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC
 * EASYSHELL_LITE_MYSQL_URL enables the test; account is proof. PASSWORD and NONCE use
 * EASYSHELL_LITE_MYSQL_PASSWORD_FILE / NONCE_FILE (preferred) or PASSWORD / NONCE env values.
 * Before each run create only easyshell_proof_guard(nonce VARCHAR(64)) with one matching row,
 * using a dedicated proof account with direct schema SELECT and fixture DDL/trigger privileges.
 * EASYSHELL_LITE_MYSQL_SCENARIO=fresh (default), legacy or existinglite; each needs a new guard-only database.
 * Failed runs deliberately leave evidence intact. Never point this at a deployed database.
 */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_LITE_MYSQL_URL", matches = "(?s).+")
class LiteIdentityMySqlTest {
    private static final String PROOF = "synthetic-setup-proof";

    @Configuration
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = UserRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {UserRepository.class, AuditLogRepository.class}))
    static class Config {
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource source) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(source);
            factory.setPackagesToScan("com.easyshell.server.model.entity");
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none", "hibernate.show_sql", "false",
                    "hibernate.dialect", "org.hibernate.dialect.MySQLDialect"));
            return factory;
        }
        @Bean PlatformTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }
        @Bean JdbcTemplate jdbcTemplate(DataSource source) { return new JdbcTemplate(source); }
        @Bean SetupStateRepository state(JdbcTemplate jdbc) { return new SetupStateRepository(jdbc); }
        @Bean UserRefreshGenerationRepository generations(JdbcTemplate jdbc) { return new UserRefreshGenerationRepository(jdbc); }
        @Bean PasswordEncoder passwords() { return new BCryptPasswordEncoder(4); }
        @Bean AuditLogService audit(AuditLogRepository logs) { return new AuditLogServiceImpl(logs); }
        @Bean SetupService setup(SetupStateRepository state, UserRepository users,
                UserRefreshGenerationRepository generations, PasswordEncoder passwords, AuditLogService audit) {
            var setup = new SetupService(state, users, generations, passwords, audit,
                    mock(HostIdentityService.class), mock(AgentRepository.class), mock(com.easyshell.server.repository.SystemConfigRepository.class),
                    new com.easyshell.server.security.SetupTokenVerifier(PROOF));
            return setup;
        }
        @Bean UserService users(UserRepository users, PasswordEncoder passwords, SetupStateRepository state,
                UserRefreshGenerationRepository generations, AuditLogService audit) {
            return new UserServiceImpl(users, passwords, mock(RefreshTokenStore.class), state, generations, audit,
                    new com.easyshell.server.security.LiteUserAccess(users),
                    mock(org.springframework.context.ApplicationEventPublisher.class));
        }
    }

    @Test
    void identityTransactionsOnGuardedMySql8() throws Exception {
        var source = new ProofDataSource();
        String scenario = System.getenv().getOrDefault("EASYSHELL_LITE_MYSQL_SCENARIO", "fresh");
        assertTrue(Set.of("fresh", "legacy", "existinglite").contains(scenario), "Scenario must be fresh, legacy or existinglite");
        try (var guard = source.getConnection()) {
            source.requireGuardOnly(guard);
            try (var statement = guard.createStatement(); var lock = statement.executeQuery(
                    "SELECT GET_LOCK('easyshell_lite_identity_proof', 0)")) {
                assertTrue(lock.next()); assertEquals(1, lock.getInt(1), "Proof lock unavailable");
            }
            var jdbc = new JdbcTemplate(source);
            if(scenario.equals("existinglite")){
                var previous=Flyway.configure().dataSource(source).locations("classpath:db/migration").baselineOnMigrate(true).baselineVersion("0").target("1.2.0").cleanDisabled(true).load();
                assertEquals(2,previous.migrate().migrationsExecuted);
                jdbc.update("INSERT INTO host_credential(ip,ssh_port,ssh_username,auth_type,provision_status,provision_log) VALUES('synthetic-existing-lite',22,'root','password','PENDING','preserved historical evidence')");
                var upgrade=Flyway.configure().dataSource(source).cleanDisabled(true).load();
                // The two migrations through 1.2.0 are already applied.
                assertEquals(126, upgrade.migrate().migrationsExecuted);
                assertEquals("1.2.129", upgrade.info().current().getVersion().getVersion());
                assertEquals("PENDING",jdbc.queryForObject("SELECT provision_status FROM host_credential WHERE ip='synthetic-existing-lite'",String.class));
                assertEquals("preserved historical evidence",jdbc.queryForObject("SELECT provision_log FROM host_credential WHERE ip='synthetic-existing-lite'",String.class));
                assertEquals(0,count(jdbc,"host_provision_attempt"));assertEquals(0,upgrade.migrate().migrationsExecuted);
                provisionSchemaProof(jdbc,source);
                return;
            }
            if (scenario.equals("legacy")) {
                new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                        new org.springframework.core.io.ClassPathResource("db/released-1.1.2.sql")).execute(source);
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                        + "AND table_name='lite_setup_state'", Integer.class));
            }
            if (scenario.equals("legacy")) {
                jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES "
                        + "(101,'legacy-enabled','synthetic-hash','operator',1),(102,'legacy-disabled','synthetic-hash','super_admin',0)");
                createLegacyScheduledFixture(jdbc);
            }
            var latest = Flyway.configure().dataSource(source).locations("classpath:db/migration")
                    .baselineOnMigrate(true).baselineVersion(scenario.equals("legacy") ? "1.1.2" : "0")
                    .callbacks(scenario.equals("legacy")
                            ? new org.flywaydb.core.api.callback.Callback[]{new com.easyshell.server.config.ReleasedSchemaBaselineGuard(true)}
                            : new org.flywaydb.core.api.callback.Callback[0])
                    .cleanDisabled(true).load();
            // The 1.1.2 baseline already contains the first SQL migration.
            assertEquals(scenario.equals("legacy") ? 127 : 128, latest.migrate().migrationsExecuted);
            assertEquals(0, latest.migrate().migrationsExecuted);
            assertEquals(0, latest.info().pending().length);
            latest.validate();
            assertEquals(scenario.equals("legacy") ? 52 : 53, java.util.Arrays.stream(latest.info().applied())
                    .filter(info -> info.getType() == org.flywaydb.core.api.CoreMigrationType.SQL).count());
            assertEquals("1.2.129", latest.info().current().getVersion().getVersion());
            provisionSchemaProof(jdbc,source);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                    + "AND table_name IN ('host_acl_state','host_acl_grant','workflow_run_v3_birth')", Integer.class));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=SCHEMA() "
                    + "AND table_name='workflow_dispatch_approval_binding' AND column_name='dispatch_script_type' "
                    + "AND character_maximum_length=16 AND is_nullable='NO'", Integer.class));
            if (scenario.equals("legacy")) {
                legacyProof(source, jdbc);
                return;
            }
            createAuditFixture(jdbc);
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().getPropertySources().addFirst(
                        new org.springframework.core.env.MapPropertySource("synthetic-proof", Map.of("easyshell.setup.token", PROOF)));
                context.getBeanFactory().registerSingleton("dataSource", source);
                context.register(Config.class); context.refresh();
                var setup = context.getBean(SetupService.class);
                var users = context.getBean(UserService.class);
                assertFalse(setup.isInitialized());

                // Real MySQL trigger error, after user and generation inserts, must roll back all three.
                jdbc.update("UPDATE lite_proof_fault SET reject_audit = 1");
                assertThrows(RuntimeException.class, () -> setup.complete(PROOF, "first-user", "synthetic-password", null, "https://example.test", null));
                assertEquals(0, count(jdbc, "sys_user"));
                assertEquals(0, count(jdbc, "user_refresh_generation"));
                assertFalse(setup.isInitialized());
                jdbc.update("UPDATE lite_proof_fault SET reject_audit = 0");

                List<Integer> completions = race(() -> complete(setup, "first-a"), () -> complete(setup, "first-b"));
                assertEquals(1, Collections.frequency(completions, 200));
                assertEquals(1, Collections.frequency(completions, 409));
                assertTrue(setup.isInitialized());
                assertEquals(1, count(jdbc, "sys_user"));
                assertEquals(1, count(jdbc, "user_refresh_generation"));
                assertEquals(1, count(jdbc, "audit_log"));
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log a JOIN sys_user u "
                        + "ON a.user_id = u.id AND a.username = u.username WHERE a.action = 'SETUP_COMPLETE'", Integer.class));
                assertEquals(409, complete(setup, "cannot-reset"));

                // A new state/service reader must still observe the completed installer.
                assertTrue(new SetupStateRepository(jdbc).isInitialized());

                long first = jdbc.queryForObject("SELECT id FROM sys_user", Long.class);
                jdbc.update("INSERT INTO sys_user(username,password,role,status) VALUES ('second', 'synthetic-hash', 'admin', 1)");
                long second = jdbc.queryForObject("SELECT id FROM sys_user WHERE username = 'second'", Long.class);
                var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
                tx.executeWithoutResult(status -> context.getBean(SetupStateRepository.class).initializeMissingGenerations());
                List<Integer> disables = race(() -> disable(users, first, second), () -> disable(users, second, first));
                assertEquals(1, Collections.frequency(disables, 200));
                // LiteUserAccess reports a disabled account as 403; only the last-enabled-account
                // invariant is a 400. Both mean the losing request was correctly refused.
                assertEquals(1, disables.stream().filter(code -> code == 400 || code == 403).count(),
                        "Loser must observe its own disabled identity (403) or the last-enabled-account invariant (400)");
                assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE status=1", Integer.class));
                assertEquals(1L, jdbc.queryForObject("SELECT SUM(generation) FROM user_refresh_generation", Long.class));

                long disabled = jdbc.queryForObject("SELECT id FROM sys_user WHERE status=0", Long.class);
                long enabled = jdbc.queryForObject("SELECT id FROM sys_user WHERE status=1", Long.class);
                long auditCount = count(jdbc, "audit_log");
                long oldGeneration = jdbc.queryForObject("SELECT generation FROM user_refresh_generation WHERE user_id=?", Long.class, disabled);
                jdbc.update("UPDATE lite_proof_fault SET reject_audit=1");
                asActor(enabled, () -> {
                    var request = new UserUpdateRequest(); request.setStatus(1);
                    assertThrows(RuntimeException.class, () -> users.update(disabled, request)); return null;
                });
                assertEquals(0, jdbc.queryForObject("SELECT status FROM sys_user WHERE id=?", Integer.class, disabled));
                assertEquals(oldGeneration, jdbc.queryForObject("SELECT generation FROM user_refresh_generation WHERE user_id=?", Long.class, disabled));
                assertEquals(auditCount, count(jdbc, "audit_log"));
                jdbc.update("UPDATE lite_proof_fault SET reject_audit=0");
                asActor(enabled, () -> { users.delete(disabled); return null; });
                assertEquals(2, count(jdbc, "sys_user"), "Delete must retain historical identity");
            }
        }
    }

    private static void legacyProof(ProofDataSource source, JdbcTemplate jdbc) throws Exception {
        var state = new SetupStateRepository(jdbc);
        assertTrue(state.isInitialized(), "Even an empty legacy user table must close setup");
        assertEquals(2, count(jdbc, "sys_user"));
        assertEquals(0L, jdbc.queryForObject("SELECT generation FROM user_refresh_generation WHERE user_id=101", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT generation FROM user_refresh_generation WHERE user_id=102", Long.class));
        assertEquals(0, jdbc.queryForObject("SELECT status FROM sys_user WHERE id=102", Integer.class));
        assertEquals("legacy-enabled", jdbc.queryForObject("SELECT username FROM sys_user WHERE id=101", String.class));
        assertEquals("synthetic-hash", jdbc.queryForObject("SELECT password FROM sys_user WHERE id=101", String.class));
        assertEquals("operator", jdbc.queryForObject("SELECT role FROM sys_user WHERE id=101", String.class));
        assertEquals(1, count(jdbc, "audit_log"));
        assertEquals("synthetic historical audit", jdbc.queryForObject("SELECT detail FROM audit_log WHERE id=401", String.class));
        assertEquals(101L, jdbc.queryForObject("SELECT user_id FROM audit_log WHERE id=401", Long.class));
        assertEquals("legacy-enabled", jdbc.queryForObject("SELECT username FROM audit_log WHERE id=401", String.class));
        assertLegacyScheduledMigration(jdbc);
        // An explicit rebind must survive the startup binding repair, not just Flyway's no-op rerun.
        jdbc.update("UPDATE ai_scheduled_task SET execution_user_id=102 WHERE id=201");
        jdbc.update("UPDATE ai_inspect_report SET pending_task_id='synthetic-pending', postprocess_state='WAITING' WHERE id=301");
        try (var connection = source.getConnection()) {
            // Final SQL is applied once; repeat Flyway must never overwrite an explicit binding.
            Flyway.configure().dataSource(source).cleanDisabled(true).load().migrate();
        }
        assertEquals(102L, jdbc.queryForObject("SELECT execution_user_id FROM ai_scheduled_task WHERE id=201", Long.class));
        assertEquals(101L, jdbc.queryForObject("SELECT created_by FROM ai_scheduled_task WHERE id=201", Long.class));
        assertEquals("synthetic historical report", jdbc.queryForObject("SELECT ai_analysis FROM ai_inspect_report WHERE id=301", String.class));
        assertEquals("synthetic-pending", jdbc.queryForObject("SELECT pending_task_id FROM ai_inspect_report WHERE id=301", String.class));
        assertEquals("WAITING", jdbc.queryForObject("SELECT postprocess_state FROM ai_inspect_report WHERE id=301", String.class));
        assertTrue(state.isInitialized());
    }

    private static void provisionSchemaProof(JdbcTemplate jdbc,DataSource source)throws Exception{
        jdbc.update("INSERT INTO host_credential(ip,ssh_port,ssh_username,auth_type,provision_status) VALUES('synthetic-status-proof',22,'root','password','SAVED')");
        for(String outcome:List.of("BLOCKED_EXISTING_INSTALLATION","RECONCILIATION_INCONCLUSIVE","FRESH_INSTALL_ELIGIBLE","INSTALLED_UNVERIFIED","INTERRUPTED_UNKNOWN")){
            jdbc.update("UPDATE host_credential SET provision_status=? WHERE ip='synthetic-status-proof'",outcome);
            assertEquals(outcome,jdbc.queryForObject("SELECT provision_status FROM host_credential WHERE ip='synthetic-status-proof'",String.class));
        }
        var first=new com.easyshell.server.service.provision.HostProvisionOwner(source);
        var competing=new com.easyshell.server.service.provision.HostProvisionOwner(source);
        try{first.acquire();assertTrue(first.valid());assertThrows(Exception.class,competing::acquire);}
        finally{competing.close();first.close();}
        var next=new com.easyshell.server.service.provision.HostProvisionOwner(source);
        try{next.acquire();assertTrue(next.valid());}finally{next.close();}
    }

    private static void createLegacyScheduledFixture(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO audit_log(id,user_id,username,action,detail,result,created_at) "
                + "VALUES (401,101,'legacy-enabled','SYNTHETIC_RELEASED_EVENT','synthetic historical audit','success','2026-01-02 03:04:05')");
        // Deliberately omit every V23 column so real MySQL must execute the ALTER branches.
        jdbc.update("INSERT INTO ai_scheduled_task(id,name,created_by,enabled,target_type,task_type,cron_expression,target_ids,script_template) "
                + "VALUES (201,'preserved schedule',101,1,'agent','custom','0 * * * * *','synthetic-host','echo synthetic')");
        jdbc.update("INSERT INTO ai_inspect_report(id,created_by,ai_analysis,script_output) VALUES (301,101,'synthetic historical report','synthetic output')");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=SCHEMA() "
                + "AND table_name='ai_scheduled_task' AND column_name='execution_user_id'", Integer.class));
    }

    private static void assertLegacyScheduledMigration(JdbcTemplate jdbc) {
        assertEquals(101L, jdbc.queryForObject("SELECT execution_user_id FROM ai_scheduled_task WHERE id=201", Long.class));
        assertEquals(101L, jdbc.queryForObject("SELECT created_by FROM ai_scheduled_task WHERE id=201", Long.class));
        assertEquals("preserved schedule", jdbc.queryForObject("SELECT name FROM ai_scheduled_task WHERE id=201", String.class));
        assertEquals("echo synthetic", jdbc.queryForObject("SELECT script_template FROM ai_scheduled_task WHERE id=201", String.class));
        assertNull(jdbc.queryForObject("SELECT script_due_epoch FROM ai_scheduled_task WHERE id=201", Long.class));
        assertEquals(0, count(jdbc, "ai_schedule_occurrence"));
        assertEquals(1, count(jdbc, "ai_scheduled_task"));
        assertEquals(1, count(jdbc, "ai_inspect_report"));
        assertEquals(101L, jdbc.queryForObject("SELECT created_by FROM ai_inspect_report WHERE id=301", Long.class));
        assertEquals("synthetic historical report", jdbc.queryForObject("SELECT ai_analysis FROM ai_inspect_report WHERE id=301", String.class));
        assertEquals("synthetic output", jdbc.queryForObject("SELECT script_output FROM ai_inspect_report WHERE id=301", String.class));
        for (String column : List.of("pending_task_id", "execution_task_id", "postprocess_state", "postprocess_config_json")) {
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=SCHEMA() "
                    + "AND table_name='ai_inspect_report' AND column_name=?", Integer.class, column), "Missing report column: " + column);
            assertNull(jdbc.queryForObject("SELECT " + column + " FROM ai_inspect_report WHERE id=301", String.class));
        }
    }

    private static void createUserTable(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE sys_user (id BIGINT AUTO_INCREMENT PRIMARY KEY, username VARCHAR(64) UNIQUE NOT NULL, "
                + "password VARCHAR(128) NOT NULL, email VARCHAR(128), role VARCHAR(32) NOT NULL, status INT NOT NULL, "
                + "last_login_at DATETIME, created_at DATETIME, updated_at DATETIME) ENGINE=InnoDB");
    }
    private static void createAuditFixture(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE lite_proof_fault (reject_audit INT NOT NULL) ENGINE=InnoDB");
        jdbc.update("INSERT INTO lite_proof_fault VALUES (0)");
        jdbc.execute("CREATE TRIGGER lite_proof_audit_failure BEFORE INSERT ON audit_log FOR EACH ROW BEGIN "
                + "IF (SELECT reject_audit FROM lite_proof_fault LIMIT 1) = 1 THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'synthetic audit persistence failure'; END IF; END");
    }
    private static long count(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }
    private static int complete(SetupService setup, String username) {
         try { setup.complete(PROOF, username, "synthetic-password", null, "https://example.test", null); return 200; }
        catch (BusinessException expected) { return expected.getCode(); }
    }
    private static int disable(UserService users, long actor, long target) throws Exception {
        return asActor(actor, () -> {
            try { var request = new UserUpdateRequest(); request.setStatus(0); users.update(target, request); return 200; }
            catch (BusinessException expected) { return expected.getCode(); }
        });
    }
    private static <T> T asActor(long actor, Callable<T> action) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, "proof-actor"));
        try { return action.call(); } finally { SecurityContextHolder.clearContext(); }
    }
    private static List<Integer> race(Callable<Integer> first, Callable<Integer> second) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1);
        try {
            var a = pool.submit(() -> { ready.countDown(); assertTrue(start.await(5, TimeUnit.SECONDS)); return first.call(); });
            var b = pool.submit(() -> { ready.countDown(); assertTrue(start.await(5, TimeUnit.SECONDS)); return second.call(); });
            assertTrue(ready.await(5, TimeUnit.SECONDS)); start.countDown();
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
    }

    /** No generated toString; secrets are read only during an explicitly enabled test. */
    private static final class ProofDataSource extends AbstractDataSource {
        private final String url = System.getenv("EASYSHELL_LITE_MYSQL_URL");
        private final String database = databaseName(url);
        private final String password = secret("PASSWORD");
        private final String nonce = secret("NONCE");
        private final String username=System.getenv().getOrDefault("EASYSHELL_LITE_MYSQL_USER","proof");
        private String serverUuid;
        @Override public synchronized Connection getConnection() throws SQLException {
            require(database != null, "Use an isolated loopback URL and easyshell_lite_proof_<random-hex> database");
            require(password != null && nonce != null && nonce.matches("[0-9a-fA-F]{64}"), "Proof password and 64-hex guard nonce are required");
            require(DriverManager.getLogWriter() == null, "Disable DriverManager logging");
            require(username.equals("proof")||username.matches("easyshell_experience_proof_[a-z0-9]+"),"Use the exact scoped proof username");
            Connection connection;
            try { connection = DriverManager.getConnection(url, username, password); }
            catch (Exception failure) { throw new SQLException("Cannot open isolated lite proof connection"); }
            try {
                try (var statement = connection.createStatement(); var row = statement.executeQuery(
                        "SELECT DATABASE(), VERSION(), CURRENT_USER(), @@server_uuid, @@transaction_isolation")) {
                    require(row.next() && database.equals(row.getString(1)) && row.getString(2).startsWith("8.")
                            && Set.of(username+"@127.0.0.1",username+"@localhost").contains(row.getString(3)), "Unexpected MySQL proof identity");
                    require("REPEATABLE-READ".equals(row.getString(5)), "Proof requires MySQL REPEATABLE READ");
                    if (serverUuid == null) serverUuid = row.getString(4);
                    require(Objects.equals(serverUuid, row.getString(4)), "MySQL server identity changed");
                }
                try (var statement = connection.createStatement(); var row = statement.executeQuery("SELECT nonce FROM easyshell_proof_guard LIMIT 2")) {
                    require(row.next() && nonce.equals(row.getString(1)) && !row.next(), "Proof guard mismatch");
                }
                return connection;
            } catch (SQLException | RuntimeException failure) {
                connection.close(); throw new SQLException("Isolated lite proof guard validation failed");
            }
        }
        @Override public Connection getConnection(String user, String password) throws SQLException {
            throw new SQLException("Use the guarded proof connection");
        }
        void requireGuardOnly(Connection connection) throws SQLException {
            // Direct schema SELECT makes metadata absence meaningful (not privilege-filtered).
            boolean visible = false;
            try (var statement = connection.createStatement(); var rows = statement.executeQuery(
                    "SELECT TABLE_SCHEMA, GRANTEE, CURRENT_USER() FROM information_schema.SCHEMA_PRIVILEGES WHERE PRIVILEGE_TYPE='SELECT'")) {
                while (rows.next()) {
                    String account = rows.getString(3);
                    int at = account.lastIndexOf('@');
                    String grantee = "'" + account.substring(0, at) + "'@'" + account.substring(at + 1) + "'";
                    if (grantee.equals(rows.getString(2)) && Set.of(database, database.replace("_", "\\_")).contains(rows.getString(1))) visible = true;
                }
            }
            require(visible, "Proof account requires direct schema SELECT");
            try (var statement = connection.createStatement(); var rows = statement.executeQuery(
                    "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()")) {
                require(rows.next() && "easyshell_proof_guard".equals(rows.getString(1)) && !rows.next(), "Proof database must be guard-only");
            }
        }
        private static String secret(String suffix) {
            String file = System.getenv("EASYSHELL_LITE_MYSQL_" + suffix + "_FILE");
            if (file == null || file.isBlank()) return System.getenv("EASYSHELL_LITE_MYSQL_" + suffix);
            try { return Files.readString(Path.of(file)).stripTrailing(); }
            catch (Exception failure) { throw new IllegalStateException("Cannot read private proof parameter file"); }
        }
        private static String databaseName(String url) {
            if (url == null) return null;
            var match = java.util.regex.Pattern.compile("jdbc:mysql://127\\.0\\.0\\.1:([0-9]{2,5})/"
                    + "(easyshell_lite_proof_[0-9a-f]{8,32})\\?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC").matcher(url);
            if (!match.matches()) return null;
            int port = Integer.parseInt(match.group(1));
            return port <= 65535 && port != 3306 ? match.group(2) : null;
        }
        private static void require(boolean condition, String message) throws SQLException {
            if (!condition) throw new SQLException(message);
        }
    }
}
