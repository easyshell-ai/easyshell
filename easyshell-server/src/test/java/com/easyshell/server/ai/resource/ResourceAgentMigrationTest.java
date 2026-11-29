package com.easyshell.server.ai.resource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

class ResourceAgentMigrationTest {
    @Test void membershipRevisionUpgradeBackfillsExistingClustersAndDefaultsNewClusters() {
        var source = source();
        Flyway.configure().dataSource(source).target("1.2.8").load().migrate();
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO cluster(id,name) VALUES(7,'existing'),(8,'empty')");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(7,'h')");
        var flyway = Flyway.configure().dataSource(source).load();
        flyway.migrate();
        jdbc.update("INSERT INTO cluster(id,name) VALUES(9,'new')");
        assertThat(jdbc.queryForList("SELECT membership_revision FROM cluster ORDER BY id", Long.class))
                .containsExactly(1L, 1L, 1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_agent WHERE cluster_id=7", Integer.class)).isOne();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
    }
    @Test void upgradePreservesOrdinarySessionsAndEnforcesPermanentIdentityAndRestrictBinding() {
        var source = source();
        Flyway.configure().dataSource(source).target("1.2.2").load().migrate();
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('legacy',1,'ordinary',0)");
        var flyway = Flyway.configure().dataSource(source).load();
        flyway.migrate();
        assertThat(jdbc.queryForObject("SELECT resource_agent_id FROM ai_chat_session WHERE id='legacy'", String.class)).isNull();
        insert(jdbc, "old", "HOST", "host-id", 1);
        insert(jdbc, "new", "HOST", "host-id", 2);
        insert(jdbc, "cluster-agent", "CLUSTER", "7", 0);
        assertThatThrownBy(() -> insert(jdbc, "duplicate", "HOST", "host-id", 1)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(jdbc, "zero-host", "HOST", "x", 0)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(jdbc, "bad-cluster", "CLUSTER", "8", 1)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insert(jdbc, "unknown", "OTHER", "9", 0)).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) VALUES('bound',1,'bound',0,'old')");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM resource_ai_agent WHERE id='old'")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE resource_ai_agent SET id='changed' WHERE id='old'")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) VALUES('invalid',1,'invalid',0,'missing')")).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT resource_agent_id FROM ai_chat_session WHERE id='bound'", String.class)).isEqualTo("old");
        assertThat(jdbc.queryForObject("SELECT resource_agent_id FROM ai_chat_session WHERE id='legacy'", String.class)).isNull();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
    }

    @Test void deletingRealResourcesDoesNotCascadeIdentityOrHistoricalSession() {
        var source = source();
        Flyway.configure().dataSource(source).load().migrate();
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('h','host','127.0.0.1',0)");
        jdbc.update("INSERT INTO cluster(id,name) VALUES(7,'cluster')");
        insert(jdbc, "h-agent", "HOST", "h", 1);
        insert(jdbc, "c-agent", "CLUSTER", "7", 0);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) VALUES('history',1,'bound',0,'h-agent')");
        jdbc.update("DELETE FROM agent WHERE id='h'");
        jdbc.update("DELETE FROM cluster WHERE id=7");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM resource_ai_agent", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT resource_agent_id FROM ai_chat_session WHERE id='history'", String.class)).isEqualTo("h-agent");
    }

    @Test void concurrentHostResolutionUsesSameLedgerLockAndUniqueIdentity() throws Exception {
        var source = source();
        Flyway.configure().dataSource(source).load().migrate();
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('h',4,true)");
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> tx.execute(status -> {
                jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='h' FOR UPDATE", Long.class);
                locked.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); throw new IllegalStateException(e);
                }
                insert(jdbc, "winner", "HOST", "h", 4);
                return "winner";
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> tx.execute(status -> {
                jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='h' FOR UPDATE", Long.class);
                return jdbc.queryForObject("SELECT id FROM resource_ai_agent WHERE resource_type='HOST' AND resource_id='h' AND resource_generation=4", String.class);
            }));
            release.countDown();
            assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(second.get(15, TimeUnit.SECONDS));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM resource_ai_agent", Integer.class)).isOne();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private DriverManagerDataSource source() {
        return new DriverManagerDataSource("jdbc:h2:mem:resource_migration_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    }

    private static void insert(JdbcTemplate jdbc, String id, String type, String resourceId, long generation) {
        jdbc.update("INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,archived,created_at) "
                + "VALUES(?,?,?,?,?,?,false,CURRENT_TIMESTAMP)", id, type, resourceId, generation, "test", "resource-host");
    }
}
