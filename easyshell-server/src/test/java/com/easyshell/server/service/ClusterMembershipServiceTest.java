package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.ClusterAgent;
import com.easyshell.server.support.TemplateH2Database;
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
import java.util.Map;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

/** Real rows/transactions; MySQL-specific isolation is covered separately in ResourceAgentMySqlTest. */
class ClusterMembershipServiceTest {
    private JdbcTemplate jdbc;
    private ClusterMembershipService service;
    private TransactionTemplate tx;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(
                ";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO cluster(id,name) VALUES(7,'membership')");
        for (String host : List.of("a", "z")) {
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,?,1)", host, host, "192.0.2.10");
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,true)", host);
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

    @Test void reviewedMembershipFailsClosedOnChangedRevisionOrGeneration() {
        tx.executeWithoutResult(status -> {
            service.verifyReviewedChange(7, 1, Map.of("a", 1L, "z", 1L), false, () -> {});
            service.addAgents(7L, List.of("a", "z"), Map.of("a", 1L, "z", 1L));
        });
        assertReviewedConflict(() -> service.verifyReviewedChange(7, 1, Map.of("a", 1L), true, () -> {}));
        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='z'");
        assertReviewedConflict(() -> service.verifyReviewedChange(7, 2, Map.of("a", 1L, "z", 1L), true, () -> {}));
        jdbc.update("UPDATE agent SET lifecycle_state='DELETING' WHERE id='z'");
        assertReviewedConflict(() -> service.verifyReviewedChange(7, 2, Map.of("z", 2L), true, () -> {}));
        assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_agent ORDER BY agent_id", String.class))
                .containsExactly("a", "z");
    }

    @Test void reviewedWritesRejectCollationAliasesInEachLockedSource() {
        jdbc.execute("ALTER TABLE host_identity ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        jdbc.update("UPDATE host_identity SET agent_id='A' WHERE agent_id='a'");
        assertReviewedConflict(() -> service.addAgents(7L, List.of("a", "z"), Map.of("a", 1L, "z", 1L)));
        assertThat(revision()).isOne();
        jdbc.update("UPDATE host_identity SET agent_id='a' WHERE agent_id='A'");
        service.addAgents(7L, List.of("a"));
        jdbc.execute("ALTER TABLE cluster_agent ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        assertReviewedConflict(() -> service.removeAgent(7L, "A"));
        assertReviewedConflict(() -> service.reviewManualTarget(7, ClusterService.ManualAction.REMOVE, List.of("A")));
        var target = tx.execute(status -> service.reviewManualTarget(7, ClusterService.ManualAction.REMOVE, List.of("a")));
        jdbc.execute("ALTER TABLE agent ALTER COLUMN id VARCHAR_IGNORECASE(64) NOT NULL");
        jdbc.update("UPDATE agent SET id='A' WHERE id='a'");
        assertReviewedConflict(() -> service.verifyReviewedTarget(target, Map.of("a", 1L), () -> {}));
        assertThat(revision()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_agent", String.class)).containsExactly("a");
    }

    @Test void reviewedBatchCannotSilentlySkipAMissingOrDeletingAgent() {
        jdbc.update("UPDATE agent SET lifecycle_state='DELETING' WHERE id='z'");
        assertReviewedConflict(() -> service.addAgents(7L, List.of("a", "z"), Map.of("a", 1L, "z", 1L)));
        jdbc.update("DELETE FROM agent WHERE id='z'");
        assertReviewedConflict(() -> service.addAgents(7L, List.of("a", "z"), Map.of("a", 1L, "z", 1L)));
        assertThat(revision()).isOne();
        assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_agent", String.class)).isEmpty();
    }

    @Test void actorBoundaryPrecedesFinalLifecycleCheck() {
        assertReviewedConflict(() -> service.verifyReviewedChange(7, 1, Map.of("a", 1L), false,
                () -> jdbc.update("UPDATE agent SET lifecycle_state='DELETING' WHERE id='a'")));
        assertThat(revision()).isOne();
    }

    private void assertReviewedConflict(Runnable change) {
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> change.run()))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("CLUSTER_CANDIDATE_CHANGED"));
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
