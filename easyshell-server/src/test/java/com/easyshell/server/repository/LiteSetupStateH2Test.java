package com.easyshell.server.repository;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** H2 evidence only; real MySQL REPEATABLE READ concurrency remains a release gate. */
class LiteSetupStateH2Test {
    record Fixture(JdbcTemplate jdbc, SetupStateRepository state, TransactionTemplate tx) { }

    @Test void historicalBaselineUpgradesToAllCurrentLiteMigrationsWithoutResettingIdentity() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:latest_lite_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        org.flywaydb.core.Flyway.configure().dataSource(ds)
                .target("1.1.2").cleanDisabled(true).load().migrate();
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES "
                + "(1,'legacy-one','synthetic','viewer',1),(2,'legacy-two','synthetic','admin',0)");
        var latest = org.flywaydb.core.Flyway.configure().dataSource(ds)
                .cleanDisabled(true).load();
        assertTrue(latest.migrate().migrationsExecuted >= 1);
        assertEquals(0, latest.migrate().migrationsExecuted);
        assertEquals(0, latest.info().pending().length);
        latest.validate();
        assertTrue(new SetupStateRepository(jdbc).isInitialized());
        assertEquals(0L, jdbc.queryForObject("SELECT generation FROM user_refresh_generation WHERE user_id=1", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT generation FROM user_refresh_generation WHERE user_id=2", Long.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Integer.class));
    }

    private Fixture fixture(boolean legacy) {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:setup_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        if (legacy) {
            new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(ds);
        }
        org.flywaydb.core.Flyway.configure().dataSource(ds).baselineOnMigrate(true)
                .baselineVersion("1.1.2").cleanDisabled(true).load().migrate();
        return new Fixture(jdbc, new SetupStateRepository(jdbc),
                new TransactionTemplate(new DataSourceTransactionManager(ds)));
    }

    @Test void freshSchemaOpensButEvenEmptyLegacyAccountTableClosesSetup() {
        assertFalse(fixture(false).state().isInitialized());
        assertTrue(fixture(true).state().isInitialized());
    }

    @Test void completionAndBackfillRollbackTogetherAndNeverResetGenerations() {
        var f = fixture(false);
        f.jdbc().update("INSERT INTO sys_user(id,username,password,role,status) VALUES "
                + "(1,'first','synthetic','viewer',1),(2,'second','synthetic','viewer',0)");
        f.jdbc().update("INSERT INTO user_refresh_generation VALUES (1, 7)");
        f.tx().executeWithoutResult(status -> {
            f.state().initializeMissingGenerations();
            f.state().complete();
            status.setRollbackOnly();
        });
        assertFalse(f.state().isInitialized());
        assertEquals(1, f.jdbc().queryForObject("SELECT COUNT(*) FROM user_refresh_generation", Integer.class));
        f.tx().executeWithoutResult(status -> {
            f.state().initializeMissingGenerations();
            f.state().initializeMissingGenerations();
            f.state().complete();
        });
        assertTrue(f.state().isInitialized());
        assertEquals(7L, f.jdbc().queryForObject("SELECT generation FROM user_refresh_generation WHERE user_id = 1", Long.class));
        assertEquals(0L, f.jdbc().queryForObject("SELECT generation FROM user_refresh_generation WHERE user_id = 2", Long.class));
    }

    @Test void emptyReleasedSchemaWithBaselineClosesSetup() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:history_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(ds);
        new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(ds);
        org.flywaydb.core.Flyway.configure().dataSource(ds).baselineOnMigrate(true)
                .baselineVersion("1.1.2").cleanDisabled(true).load().migrate();
        assertTrue(new SetupStateRepository(jdbc).isInitialized());
    }

    @Test void sharedStateLockSerializesConcurrentCompletion() throws Exception {
        var f = fixture(false);
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try {
            java.util.concurrent.Callable<Boolean> complete = () -> {
                ready.countDown(); assertTrue(start.await(3, TimeUnit.SECONDS));
                return f.tx().execute(status -> {
                    if (f.state().lock()) return false;
                    f.state().complete(); return true;
                });
            };
            var first = pool.submit(complete); var second = pool.submit(complete);
            assertTrue(ready.await(3, TimeUnit.SECONDS)); start.countDown();
            assertNotEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertTrue(f.state().isInitialized());
        } finally { pool.shutdownNow(); }
    }

    @Test void sharedLockPreservesOneEnabledAccountDuringConcurrentDisable() throws Exception {
        var f = fixture(true);
        f.jdbc().update("INSERT INTO sys_user(id,username,password,role,status) VALUES "
                + "(1,'first','synthetic','viewer',1),(2,'second','synthetic','viewer',1)");
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            java.util.function.LongFunction<java.util.concurrent.Callable<Boolean>> disable = id -> () -> {
                assertTrue(start.await(3, TimeUnit.SECONDS));
                return f.tx().execute(status -> {
                    f.state().lock();
                    if (f.state().lockEnabledUserIds().size() <= 1) return false;
                    f.jdbc().update("UPDATE sys_user SET status = 0 WHERE id = ?", id);
                    return true;
                });
            };
            var first = pool.submit(disable.apply(1)); var second = pool.submit(disable.apply(2));
            start.countDown();
            assertNotEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertEquals(1, f.jdbc().queryForObject("SELECT COUNT(*) FROM sys_user WHERE status = 1", Integer.class));
        } finally { pool.shutdownNow(); }
    }
}
