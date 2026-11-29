package com.easyshell.server.service;

import com.easyshell.server.repository.AgentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Real independent H2 transactions show lock lifetime; production RR proof is MySQL-only. */
class AgentConnectionFenceTest {
    @Test void sendHoldsIdentityUntilSocketBoundaryAndRetirementWinsBeforeLaterSend() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "");
        assertSendRetirementOrdering(source);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "EASYSHELL_LITE_DISPATCH_MYSQL_URL", matches = "(?s).+")
    void mysqlSendRetirementBarrierOnIsolatedGuardOnlySchema() throws Exception {
        var source = new GuardedDispatchMySqlDataSource();
        try (var connection = source.getConnection()) { source.requireGuardOnly(connection); }
        assertSendRetirementOrdering(source);
    }

    private void assertSendRetirementOrdering(javax.sql.DataSource source) throws Exception {
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE host_identity (agent_id VARCHAR(64) PRIMARY KEY,generation BIGINT,active BOOLEAN)");
        jdbc.update("INSERT INTO host_identity VALUES ('host',3,TRUE)");
        var manager = new DataSourceTransactionManager(source);
        var identities = new HostIdentityService(jdbc, mock(AgentRepository.class));
        var fence = new AgentConnectionFence(identities, manager);
        var transaction = new TransactionTemplate(manager);
        var sendEntered = new CountDownLatch(1);
        var releaseSend = new CountDownLatch(1);
        var retireStarted = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> send = executor.submit(() -> fence.withIdentity("host", identity -> {
                assertThat(identity.active()).isTrue();
                sendEntered.countDown();
                try { assertThat(releaseSend.await(5, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
                return true;
            }));
            assertThat(sendEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<?> retire = executor.submit(() -> transaction.executeWithoutResult(tx -> {
                retireStarted.countDown();
                var identity = identities.lock("host");
                identities.retire(identity);
            }));
            assertThat(retireStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> retire.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            releaseSend.countDown();
            assertThat(send.get(5, TimeUnit.SECONDS)).isTrue();
            retire.get(5, TimeUnit.SECONDS);
            assertThat(fence.withIdentity("host", HostIdentityService.Identity::active)).isFalse();
            transaction.executeWithoutResult(tx -> identities.activate(identities.lock("host")));
            assertThat(fence.withIdentity("host", HostIdentityService.Identity::generation)).isEqualTo(4L);
        } finally { releaseSend.countDown(); executor.shutdownNow(); }
    }
}
