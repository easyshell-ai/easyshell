package com.easyshell.server.ai.resource;

import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.service.HostIdentityService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Real MySQL/InnoDB identity locking; the write callback is a controlled synthetic transport.
 * This proves lock ordering, not real remote delivery. Every run requires a fresh guarded schema. */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_RESOURCE_MYSQL_URL", matches = "(?s).+")
class AgentSendFenceMySqlTest {
    @Test void realIdentityLockBlocksRetirementUntilActualWriteExitsAndRejectsOldGeneration() throws Exception {
        var source = new GuardedResourceMySqlDataSource();
        try (var guard = source.getConnection()) { source.requireGuardOnly(guard); }
        var flyway = Flyway.configure().dataSource(source).baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).load();
        flyway.migrate(); flyway.validate();
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('send-fence-proof',7,1)");
        var manager = new DataSourceTransactionManager(source);
        var identities = new HostIdentityService(jdbc, mock(AgentRepository.class));
        var fence = new AgentConnectionFence(identities, manager);
        var tx = new TransactionTemplate(manager);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var retireStarted = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var send = pool.submit(() -> fence.withIdentity("send-fence-proof", identity -> {
                assertTrue(identity.active()); assertEquals(7, identity.generation());
                entered.countDown();
                try { assertTrue(release.await(15, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new IllegalStateException(e); }
                return identity.generation();
            }));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            var retire = pool.submit(() -> tx.execute(status -> {
                retireStarted.countDown();
                var identity = identities.lock("send-fence-proof");
                identities.retire(identity);
                return true;
            }));
            assertTrue(retireStarted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> retire.get(250, TimeUnit.MILLISECONDS));
            release.countDown();
            assertEquals(7L, send.get(10, TimeUnit.SECONDS));
            assertEquals(Boolean.TRUE, retire.get(10, TimeUnit.SECONDS));
            tx.executeWithoutResult(status -> identities.activate(identities.lock("send-fence-proof")));
            assertEquals(Boolean.FALSE, fence.withIdentity("send-fence-proof", identity ->
                    identity.active() && identity.generation() == 7));
            assertEquals(8L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='send-fence-proof'", Long.class));
            assertEquals(0, flyway.migrate().migrationsExecuted);
        } finally {
            release.countDown(); pool.shutdownNow();
        }
    }
}
