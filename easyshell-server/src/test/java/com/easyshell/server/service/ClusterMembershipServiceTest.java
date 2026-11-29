package com.easyshell.server.service;

import com.easyshell.server.model.entity.ClusterAgent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

/** Real rows/transactions; MySQL-specific isolation is covered separately in ResourceAgentMySqlTest. */
class ClusterMembershipServiceTest {
    private JdbcTemplate jdbc;
    private ClusterMembershipService service;
    private TransactionTemplate tx;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:membership_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE cluster(id bigint PRIMARY KEY, membership_revision bigint NOT NULL DEFAULT 1)");
        jdbc.execute("CREATE TABLE cluster_agent(cluster_id bigint, agent_id varchar(64), created_at timestamp, PRIMARY KEY(cluster_id,agent_id))");
        jdbc.execute("CREATE TABLE host_identity(agent_id varchar(64) PRIMARY KEY,generation bigint,active boolean)");
        jdbc.execute("CREATE TABLE agent(id varchar(64) PRIMARY KEY)");
        jdbc.update("INSERT INTO cluster(id) VALUES(7)");
        for (String host : List.of("a", "z")) {
            jdbc.update("INSERT INTO agent VALUES(?)", host);
            jdbc.update("INSERT INTO host_identity VALUES(?,1,true)", host);
        }
        var manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        var proxy = new ProxyFactory(new ClusterMembershipService(jdbc));
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        service = (ClusterMembershipService) proxy.getProxy();
    }

    @Test void onlyActualChangesAdvanceOncePerBatchAndAbaNeverRestoresRevision() {
        service.addAgents(7L, List.of("z", "a", "a", "missing"));
        assertThat(revision()).isEqualTo(2);
        service.addAgents(7L, List.of("a", "z"));
        service.removeAgent(7L, "missing");
        assertThat(revision()).isEqualTo(2);
        service.removeAgent(7L, "a");
        service.addAgents(7L, List.of("a"));
        assertThat(revision()).isEqualTo(4);
        assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_agent ORDER BY agent_id", String.class))
                .containsExactly("a", "z");
    }

    @Test void snapshotDefensivelyCopiesMutableMembersOnConstructionAndAccess() {
        var member = new ClusterAgent();
        member.setClusterId(7L);
        member.setAgentId("a");
        var snapshot = new ClusterMembershipService.Snapshot(2, List.of(member));
        member.setAgentId("changed-input");
        var returned = snapshot.members();
        assertThat(returned.get(0).getAgentId()).isEqualTo("a");
        returned.get(0).setAgentId("changed-output");
        assertThat(snapshot.members().get(0).getAgentId()).isEqualTo("a");
        assertThatThrownBy(() -> returned.add(member)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void overflowRollsBackMembershipDeletionAndInsertion() {
        service.addAgents(7L, List.of("a"));
        jdbc.update("UPDATE cluster SET membership_revision=?", Long.MAX_VALUE);
        assertThatThrownBy(() -> service.removeAgent(7L, "a")).isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> service.addAgents(7L, List.of("z"))).isInstanceOf(ArithmeticException.class);
        assertThat(revision()).isEqualTo(Long.MAX_VALUE);
        assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_agent", String.class)).containsExactly("a");
    }

    @Test void callerRollbackRestoresMembersAndRevisionTogether() {
        tx.executeWithoutResult(status -> {
            service.addAgents(7L, List.of("a"));
            assertThat(revision()).isEqualTo(2);
            status.setRollbackOnly();
        });
        assertThat(revision()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_agent", Integer.class)).isZero();
    }

    @Test void retiredMembershipCanBeRemovedWithoutLiveHostButCannotBeAdded() {
        service.addAgents(7L, List.of("a"));
        jdbc.update("UPDATE host_identity SET active=false WHERE agent_id='a'");
        jdbc.update("DELETE FROM agent WHERE id='a'");
        service.removeAgent(7L, "a");
        assertThat(revision()).isEqualTo(3);
        service.addAgents(7L, List.of("a"));
        assertThat(revision()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_agent", Integer.class)).isZero();
    }

    @Test void contendingWritersSerializeWithoutLosingIncrements() throws Exception {
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var attempted = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> tx.executeWithoutResult(status -> {
                service.requireParent(7L);
                locked.countDown();
                await(release);
                service.addAgents(7L, List.of("z"));
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> {
                attempted.countDown();
                service.addAgents(7L, List.of("a"));
            });
            assertThat(attempted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> second.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertThat(revision()).isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_agent", Integer.class)).isEqualTo(2);
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Test latch timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private long revision() {
        return jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=7", Long.class);
    }
}
