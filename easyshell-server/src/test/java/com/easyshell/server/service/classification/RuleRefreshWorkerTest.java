package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.AgentConnectionProbe;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static com.easyshell.server.service.classification.RuleModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RuleRefreshWorkerTest {
    private static final long CLUSTER = 9417;
    private static final long ACTOR = 9418;
    private static final long RUN = 9419;
    private static final Schedule SCHEDULE = new Schedule(Frequency.DAILY, "03:00", null, "Europe/Berlin");
    private static final RuleNode UBUNTU = group(ConditionType.UBUNTU, null);

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private TransactionTemplate transactions;
    private RuleRepository rules;
    private RuleRefreshQueue queue;
    private ClusterMembershipService parents;
    private HostAclService acl;
    private AgentConnectionProbe connections;
    private HostFactsService facts;
    private RuleMembershipCommitter committer;

    @BeforeEach
    void freshDatabase() {
        var database = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(database);
        manager = new DataSourceTransactionManager(database);
        transactions = new TransactionTemplate(manager);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        parents = new ClusterMembershipService(jdbc);
        rules = new RuleRepository(jdbc, new ObjectMapper().registerModule(new JavaTimeModule()));
        acl = mock(HostAclService.class);
        when(acl.requireActiveAgentIds(ACTOR)).thenAnswer(call -> Set.copyOf(jdbc.queryForList("""
                SELECT i.agent_id FROM host_identity i JOIN agent a ON a.id=i.agent_id WHERE i.active=1
                """, String.class)));
        queue = new RuleRefreshQueue(jdbc, parents, rules, acl);
        facts = mock(HostFactsService.class);
        when(facts.collectBatchProbe(anyString(), anyLong(), anyLong(), any(Instant.class), any(Instant.class)))
                .thenReturn(HostFactsService.BatchCollection.NO_TIMELY_RECEIPT);
        connections = mock(AgentConnectionProbe.class);
        when(connections.isConnected(anyString())).thenReturn(true);
        committer = mock(RuleMembershipCommitter.class);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(?,'rule-executor','hash','USER',1)", ACTOR);
        jdbc.update("INSERT INTO cluster(id,name,membership_revision) VALUES(?,'rule-targets',1)", CLUSTER);
    }

    @Test
    void matchingAssignedSoftwareTagSkipsTheCapacityProbeAndUnreachableHardwareStaysUnknown() {
        addHost("tagged", 1);
        addHost("offline", 1);
        jdbc.update("INSERT INTO tag(id,name) VALUES(19,'PostgreSQL ready')");
        jdbc.update("INSERT INTO agent_tag(tag_id,agent_id) VALUES(19,'tagged')");
        var rule = new RuleNode(Operator.ANY, List.of(
                new RuleNode(null, null, ConditionType.SOFTWARE_TAG, null, null,
                        new FactCondition("postgresql", null, null)),
                new RuleNode(null, null, ConditionType.DISK_TOTAL, null, null,
                        new FactCondition(null, NumericComparison.AT_LEAST, BigDecimal.TEN))), null, null);
        configure(rule, future());
        long batch = enqueue();
        worker().tick();

        assertThat(decision(batch, "tagged")).isEqualTo("MATCH");
        assertThat(decision(batch, "offline")).isEqualTo("UNKNOWN");
        verify(facts).bindBatchProbe(eq("offline"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class), eq(true));
        verify(facts, never()).bindBatchProbe(eq("tagged"), anyLong(), anyLong(), any(), any(), any(), eq(true));
        verify(committer).apply(eq(CLUSTER), eq(batch), anyString());
    }

    @Test
    void scheduleCoalescesMissedOccurrencesAndConcurrentClaims() throws Exception {
        Instant now = RuleRefreshQueue.now();
        Instant firstMissed = RuleSchedule.nextAfter(SCHEDULE, now.minus(5, ChronoUnit.DAYS));
        configure(UBUNTU, firstMissed);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var a = pool.submit(() -> scheduleAfter(start));
            var b = pool.submit(() -> scheduleAfter(start));
            start.countDown();
            a.get(10, TimeUnit.SECONDS);
            b.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        var open = rules.activeBatch(CLUSTER, 1, 1);
        assertThat(open.trigger()).isEqualTo(Trigger.SCHEDULE);
        assertThat(open.scheduledFor()).isEqualTo(firstMissed);
        assertThat(rules.findCurrent(CLUSTER).nextRefreshAt()).isAfter(now);

        jdbc.update("UPDATE cluster_rule_current SET next_refresh_at=? WHERE cluster_id=?",
                Timestamp.from(firstMissed.plus(1, ChronoUnit.DAYS)), CLUSTER);
        transactions.executeWithoutResult(state -> queue.schedule(CLUSTER));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_rule_batch WHERE cluster_id=?", Integer.class, CLUSTER))
                .isEqualTo(1);
        assertThat(rules.findCurrent(CLUSTER).nextRefreshAt()).isAfter(now);
    }

    @Test
    void scheduledAiVersionSkipsProbesAndHandsOffToMembershipCommit() {
        addHost("known", 1);
        addHost("unknown", 1);
        Instant now = RuleRefreshQueue.now();
        rules.insertVersion(new Version(CLUSTER, 1, "AI rule", null, UBUNTU, SCHEDULE, Map.of(), ACTOR, now, true));
        rules.insertCurrent(new Current(CLUSTER, 1, ACTOR, RuleStatus.ENABLED, null, 1, now.minusSeconds(1)));
        var shell = mock(RuleShellService.class);

        new RuleRefreshWorker(rules, queue, connections, facts, committer, manager, shell).tick();

        var batch = rules.activeBatch(CLUSTER, 1, 1);
        assertThat(batch.trigger()).isEqualTo(Trigger.SCHEDULE);
        assertThat(batch.status()).isEqualTo(BatchStatus.APPLYING);
        assertThat(decision(batch.id(), "unknown")).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM cluster_rule_batch_target WHERE batch_id=? AND run_id IS NOT NULL
                """, Integer.class, batch.id())).isZero();
        verify(committer).apply(eq(CLUSTER), eq(batch.id()), anyString());
        verifyNoInteractions(connections, shell, facts);
    }

    @Test
    void expiredLeasePreservesFrozenTargetsAndBindingsAndFencesFormerOwner() {
        addHost("known", 1);
        configure(UBUNTU, future());
        long batchId = enqueue();
        var key = new RuleRefreshQueue.BatchKey(CLUSTER, batchId);
        var first = transactions.execute(state -> queue.claim(key));
        assertThat(first.status()).isEqualTo(BatchStatus.SYNCING);
        var competing = transactions.execute(state -> queue.claim(key));
        assertThat(competing).isNull();
        transactions.executeWithoutResult(state -> {
            assertThat(queue.fenced(first)).isNotNull();
            persistProbe("known", first.deadlineAt());
            queue.bind(queue.target(batchId, "known"), RUN);
        });

        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='known'");
        addHost("arrived-after-first-claim", 1);
        expireLease(batchId);
        var restarted = new RuleRefreshQueue(jdbc, parents, rules, acl);
        var next = transactions.execute(state -> restarted.claim(key));
        assertThat(next.leaseToken()).isNotEqualTo(first.leaseToken());
        assertThat(next.deadlineAt()).isEqualTo(first.deadlineAt());
        assertThat(restarted.target(batchId, "known").generation()).isEqualTo(1);
        assertThat(restarted.target(batchId, "known").runId()).isEqualTo(RUN);
        assertThat(restarted.target(batchId, "arrived-after-first-claim")).isNull();
        var formerOwner = transactions.execute(state -> restarted.fenced(first));
        assertThat(formerOwner).isNull();

        var current = rules.findCurrent(CLUSTER);
        transactions.executeWithoutResult(state -> {
            parents.requireParent(CLUSTER);
            rules.updateCurrent(new Current(CLUSTER, 1, ACTOR, RuleStatus.ENABLED, null, 2, current.nextRefreshAt()));
        });
        var invalidated = transactions.execute(state -> restarted.applying(next));
        assertThat(invalidated).isNull();
        assertThat(restarted.ready(RuleRefreshQueue.now(), 10)).isEmpty();
    }

    @Test
    void tagOnlyAndKnownConjunctiveMissDoNotDispatch() {
        addHost("tagged", 1);
        addHost("untagged", 1);
        jdbc.update("INSERT INTO tag(id,name) VALUES(19,'production')");
        jdbc.update("INSERT INTO agent_tag(tag_id,agent_id) VALUES(19,'tagged')");
        configure(group(ConditionType.TAG, 19L), future());
        long tagBatch = enqueue();
        when(committer.apply(eq(CLUSTER), eq(tagBatch), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(rules.findBatch(CLUSTER, tagBatch).status()).isEqualTo(BatchStatus.APPLYING);
            return true;
        });
        worker().tick();
        verify(committer).apply(eq(CLUSTER), eq(tagBatch), anyString());
        verifyNoInteractions(facts, connections);
        assertThat(decision(tagBatch, "tagged")).isEqualTo("MATCH");
        assertThat(decision(tagBatch, "untagged")).isEqualTo("MISS");

        var conjunction = new RuleNode(Operator.ALL, List.of(new RuleNode(null, null, ConditionType.TAG, 19L),
                new RuleNode(null, null, ConditionType.UBUNTU, null)), null, null);
        transactions.executeWithoutResult(state -> {
            parents.requireParent(CLUSTER);
            rules.finishOpenBatches(CLUSTER, BatchStatus.SUPERSEDED, "RULE_VERSION_CHANGED", RuleRefreshQueue.now());
            rules.insertVersion(new Version(CLUSTER, 2, "conjunction", null, conjunction, SCHEDULE, Map.of(),
                    ACTOR, RuleRefreshQueue.now()));
            rules.updateCurrent(new Current(CLUSTER, 2, ACTOR, RuleStatus.ENABLED, null, 2, future()));
        });
        long next = enqueue();
        stubProbeBinding("tagged");
        worker().tick();
        assertThat(decision(next, "untagged")).isEqualTo("MISS");
        verify(facts).bindBatchProbe(eq("tagged"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class));
    }

    @Test
    void restartDoesNotResendAndBusyApplyRetriesTheSameBatch() {
        addHost("known", 1);
        configure(UBUNTU, future());
        long batchId = enqueue();
        stubProbeBinding("known");
        worker().tick();
        assertThat(queue.target(batchId, "known").runId()).isEqualTo(RUN);
        when(connections.isConnected("known")).thenReturn(false);

        expireLease(batchId);
        worker().tick();
        verify(facts).bindBatchProbe(eq("known"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class));
        verifyNoInteractions(committer);

        var batch = rules.findBatch(CLUSTER, batchId);
        var observed = RuleRefreshQueue.now();
        jdbc.update("UPDATE host_facts_run SET status='COMPLETED',finished_at=? WHERE id=?", Timestamp.from(observed), RUN);
        var reference = new HostFactsService.BatchProbeRef(RUN, "test-task", "known", 1, "2", observed, batch.deadlineAt());
        var evidence = new HostFactsService.ProbeEvidence(RUN, "2", observed, observed.plusSeconds(90),
                Map.of("distributionId", "ubuntu"));
        when(facts.readBatchProbe("known", 1, RUN, batch.queuedAt(), batch.deadlineAt()))
                .thenReturn(new HostFactsService.BatchProbeView(reference, "COMPLETED", null, Map.of("OS", evidence)));
        when(committer.apply(eq(CLUSTER), eq(batchId), anyString()))
                .thenThrow(new BusinessException(409, "RULE_BUSY", "try again"))
                .thenReturn(true);
        expireLease(batchId);
        worker().tick();
        assertThat(decision(batchId, "known")).isEqualTo("MATCH");
        assertThat(rules.findBatch(CLUSTER, batchId).status()).isEqualTo(BatchStatus.APPLYING);

        expireLease(batchId);
        worker().tick();
        verify(committer, times(2)).apply(eq(CLUSTER), eq(batchId), anyString());
        verify(facts).readBatchProbe("known", 1, RUN, batch.queuedAt(), batch.deadlineAt());
        verify(facts).bindBatchProbe(eq("known"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class));
        verify(connections).isConnected("known");
    }

    @Test
    void cutoffRoutesUnresolvedHostToApplyAsUnknownWithoutResending() {
        addHost("offline", 1);
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id,created_at) VALUES(?,'offline',CURRENT_TIMESTAMP)", CLUSTER);
        configure(UBUNTU, future());
        long batchId = enqueue();
        stubProbeBinding("offline");
        worker().tick();
        jdbc.update("UPDATE cluster_rule_batch SET deadline_at=? WHERE id=?",
                Timestamp.from(RuleRefreshQueue.now().minusSeconds(1)), batchId);
        var batch = rules.findBatch(CLUSTER, batchId);
        var probe = new HostFactsService.BatchProbeRef(RUN, "test-task", "offline", 1, "2",
                batch.queuedAt(), batch.deadlineAt());
        when(facts.readBatchProbe("offline", 1, RUN, batch.queuedAt(), batch.deadlineAt()))
                .thenReturn(new HostFactsService.BatchProbeView(probe, "UNKNOWN", "DEADLINE_EXPIRED", Map.of()));
        expireLease(batchId);
        worker().tick();
        assertThat(decision(batchId, "offline")).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("""
                SELECT reason FROM cluster_rule_batch_target WHERE batch_id=? AND agent_id='offline'
                """, String.class, batchId)).isEqualTo("DEADLINE_EXPIRED");
        verify(committer).apply(eq(CLUSTER), eq(batchId), anyString());
        verify(facts).bindBatchProbe(eq("offline"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class));
    }

    @Test
    void registeredHostWithoutAWebSocketIsUnknownAndDoesNotCreateATask() {
        addHost("not-connected", 1);
        configure(UBUNTU, future());
        long batchId = enqueue();
        when(connections.isConnected("not-connected")).thenReturn(false);
        when(facts.bindBatchProbe(eq("not-connected"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class)))
                .thenAnswer(call -> {
                    BooleanSupplier mayDispatch = call.getArgument(5);
                    assertThat(mayDispatch.getAsBoolean()).isFalse();
                    return null;
                });
        worker().tick();
        assertThat(decision(batchId, "not-connected")).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("""
                SELECT reason FROM cluster_rule_batch_target WHERE batch_id=? AND agent_id='not-connected'
                """, String.class, batchId)).isEqualTo("AGENT_NOT_CONNECTED");
        assertThat(jdbc.queryForList("SELECT id FROM host_facts_run")).isEmpty();
        assertThat(jdbc.queryForList("SELECT id FROM task")).isEmpty();
        verify(committer).apply(eq(CLUSTER), eq(batchId), anyString());
    }

    @Test
    void unavailableExecutorPausesRuleWithoutStartingProbes() {
        addHost("known", 1);
        configure(UBUNTU, future());
        long batchId = enqueue();
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=?", ACTOR);
        worker().tick();
        var batch = rules.findBatch(CLUSTER, batchId);
        assertThat(batch.status()).isEqualTo(BatchStatus.FAILED);
        assertThat(batch.reason()).isEqualTo("RULE_EXECUTOR_UNAVAILABLE");
        var current = rules.findCurrent(CLUSTER);
        assertThat(current.status()).isEqualTo(RuleStatus.NEEDS_ATTENTION);
        assertThat(current.pauseEpoch()).isEqualTo(2);
        assertThat(queue.target(batchId, "known")).isNull();
        verifyNoInteractions(facts, committer);
    }

    @Test
    void snapshotIncludesOnlyCurrentHostsInTheExecutorsAuthorizedScope() {
        addHost("visible", 1);
        addHost("outside-scope", 1);
        configure(UBUNTU, future());
        when(acl.requireActiveAgentIds(ACTOR)).thenReturn(Set.of("visible", "not-registered"));
        long batchId = enqueue();
        var claimed = transactions.execute(state -> queue.claim(new RuleRefreshQueue.BatchKey(CLUSTER, batchId)));
        assertThat(claimed.status()).isEqualTo(BatchStatus.SYNCING);
        assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_rule_batch_target WHERE batch_id=?",
                String.class, batchId)).containsExactly("visible");
    }

    @Test
    void failedTargetBindingRollsBackItsProbeAndPersistsAFailureReceipt() {
        addHost("known", 1);
        configure(UBUNTU, future());
        long batchId = enqueue();
        when(facts.bindBatchProbe(eq("known"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class)))
                .thenAnswer(call -> {
                    Instant deadline = call.getArgument(4);
                    Instant started = persistProbe("known", deadline);
                    // The returned run does not exist. The target's FK should roll back the task,
                    // snapshot, job and run from this transaction along with the failed binding.
                    return new HostFactsService.BatchProbeRef(RUN + 1, "test-task", "known", 1, "2",
                            started, deadline);
                });
        worker().tick();
        assertThat(queue.target(batchId, "known").runId()).isNull();
        assertThat(jdbc.queryForList("SELECT id FROM task WHERE id='test-task'")).isEmpty();
        assertThat(jdbc.queryForList("SELECT id FROM job WHERE id='test-job'")).isEmpty();
        assertThat(jdbc.queryForList("SELECT id FROM host_facts_run WHERE id=?", RUN)).isEmpty();
        var failed = rules.findBatch(CLUSTER, batchId);
        assertThat(failed.status()).isEqualTo(BatchStatus.FAILED);
        assertThat(failed.reason()).isEqualTo("RULE_REFRESH_FAILED");
        assertThat(failed.finishedAt()).isNotNull();
        assertThat(failed.leaseToken()).isNull();
        verifyNoInteractions(committer);
    }

    @Test
    void transientDatabaseLockDefersInsteadOfPersistingAFailure() {
        addHost("known", 1);
        configure(UBUNTU, future());
        long batchId = enqueue();
        when(facts.bindBatchProbe(eq("known"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class)))
                .thenThrow(new CannotAcquireLockException("actor row busy"));
        worker().tick();
        var deferred = rules.findBatch(CLUSTER, batchId);
        assertThat(deferred.status()).isEqualTo(BatchStatus.SYNCING);
        assertThat(deferred.finishedAt()).isNull();
        expireLease(batchId);
        stubProbeBinding("known");
        worker().tick();
        assertThat(queue.target(batchId, "known").runId()).isEqualTo(RUN);
        verifyNoInteractions(committer);
    }

    @Test
    void protectedRunDefersOnlyItsTargetAndNoNewProbeStartsPastCutoff() {
        addHost("a-protected", 1);
        addHost("b-eligible", 1);
        configure(UBUNTU, future());
        long batchId = enqueue();
        when(facts.bindBatchProbe(eq("a-protected"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class)))
                .thenThrow(new BusinessException(409, "FACTS_BUSY", "Earlier batch needs this run"));
        when(connections.isConnected("b-eligible")).thenReturn(false);
        when(facts.bindBatchProbe(eq("b-eligible"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class)))
                .thenAnswer(call -> {
                    BooleanSupplier mayDispatch = call.getArgument(5);
                    assertThat(mayDispatch.getAsBoolean()).isFalse();
                    return null;
                });

        worker().tick();
        assertThat(decision(batchId, "a-protected")).isNull();
        assertThat(jdbc.queryForObject("""
                SELECT deferred_at FROM cluster_rule_batch_target WHERE batch_id=? AND agent_id='a-protected'
                """, Timestamp.class, batchId)).isNotNull();
        assertThat(decision(batchId, "b-eligible")).isEqualTo("UNKNOWN");
        verifyNoInteractions(committer);

        setDeadline(batchId, RuleRefreshQueue.now().minusSeconds(1));
        expireLease(batchId);
        worker().tick();
        assertThat(decision(batchId, "a-protected")).isEqualTo("UNKNOWN");
        assertThat(reason(batchId, "a-protected")).isEqualTo("DEADLINE_EXPIRED");
        verify(facts).bindBatchProbe(eq("a-protected"), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class));
        verify(committer).apply(eq(CLUSTER), eq(batchId), anyString());
    }

    @Test
    void timelyReceiptCommittedBetweenPreflightAndExactReadIsCollectedNextTurn() {
        addHost("known", 1);
        configure(UBUNTU, future());
        var batch = bindProbeBeforeCutoff("known", RuleRefreshQueue.now().minusSeconds(1));
        var reference = new HostFactsService.BatchProbeRef(RUN, "test-task", "known", 1, "2",
                batch.queuedAt(), batch.deadlineAt());
        var evidence = new HostFactsService.ProbeEvidence(RUN, "2", batch.deadlineAt(), future(),
                Map.of("distributionId", "ubuntu"));
        when(facts.collectBatchProbe("known", 1, RUN, batch.queuedAt(), batch.deadlineAt())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return HostFactsService.BatchCollection.NO_TIMELY_RECEIPT;
        }).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return HostFactsService.BatchCollection.COLLECTED;
        });
        when(facts.readBatchProbe("known", 1, RUN, batch.queuedAt(), batch.deadlineAt())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return new HostFactsService.BatchProbeView(reference, "UNKNOWN", "TIMELY_RECEIPT_PENDING", Map.of());
        }).thenReturn(new HostFactsService.BatchProbeView(reference, "COMPLETED", null, Map.of("OS", evidence)));

        expireLease(batch.id());
        worker().tick();
        assertThat(decision(batch.id(), "known")).isNull();
        verifyNoInteractions(committer);

        expireLease(batch.id());
        worker().tick();
        assertThat(decision(batch.id(), "known")).isEqualTo("MATCH");
        verify(committer).apply(eq(CLUSTER), eq(batch.id()), anyString());
    }

    @Test
    void collectionContentionOnlyDefersWithinGrace() {
        addHost("known", 1);
        configure(UBUNTU, future());
        var batch = bindProbeBeforeCutoff("known", RuleRefreshQueue.now().minusSeconds(1));
        when(facts.collectBatchProbe(eq("known"), eq(1L), eq(RUN), eq(batch.queuedAt()), any(Instant.class)))
                .thenReturn(HostFactsService.BatchCollection.RETRY);

        expireLease(batch.id());
        worker().tick();
        assertThat(decision(batch.id(), "known")).isNull();
        verify(facts, never()).readBatchProbe(eq("known"), eq(1L), eq(RUN), eq(batch.queuedAt()), any(Instant.class));
        verifyNoInteractions(committer);

        setDeadline(batch.id(), RuleRefreshQueue.now().minus(HostFactsService.BATCH_COLLECTION_GRACE).minusSeconds(1));
        var expired = rules.findBatch(CLUSTER, batch.id());
        var reference = new HostFactsService.BatchProbeRef(RUN, "test-task", "known", 1, "2",
                batch.queuedAt(), expired.deadlineAt());
        when(facts.readBatchProbe("known", 1, RUN, expired.queuedAt(), expired.deadlineAt()))
                .thenReturn(new HostFactsService.BatchProbeView(reference, "UNKNOWN", "DEADLINE_EXPIRED", Map.of()));
        expireLease(batch.id());
        worker().tick();
        assertThat(reason(batch.id(), "known")).isEqualTo("DEADLINE_EXPIRED");
        verify(committer).apply(eq(CLUSTER), eq(batch.id()), anyString());
    }

    @Test
    void firstIdentityLockDoesNotBlockLaterHealthyHostOrRetainClusterParent() throws Exception {
        addHost("a-locked", 1);
        addHost("b-healthy", 1);
        configure(UBUNTU, future());
        long batchId = enqueue();
        stubProbeBinding("b-healthy");
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var holder = pool.submit(() -> transactions.executeWithoutResult(state -> {
                jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='a-locked' FOR UPDATE",
                        Long.class);
                locked.countDown();
                try {
                    assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }));
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            pool.submit(worker()::tick).get(5, TimeUnit.SECONDS);
            assertThat(queue.target(batchId, "a-locked").runId()).isNull();
            assertThat(queue.target(batchId, "b-healthy").runId()).isEqualTo(RUN);
            assertThat(jdbc.queryForObject("SELECT id FROM cluster WHERE id=? FOR UPDATE NOWAIT", Long.class, CLUSTER))
                    .isEqualTo(CLUSTER);
            verify(facts, never()).bindBatchProbe(eq("a-locked"), eq(1L), eq(ACTOR), any(Instant.class),
                    any(Instant.class), any(BooleanSupplier.class));
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void unboundDeferralRotatesOldestEvenWhenBusyTargetsOutnumberTheBudget() {
        int budget = RuleRefreshWorker.NEW_PROBE_LIMIT;
        var agents = IntStream.range(0, budget + 2).mapToObj(index -> "busy-%03d".formatted(index)).toList();
        transactions.executeWithoutResult(state -> agents.forEach(id -> addHost(id, 1)));
        configure(UBUNTU, future());
        long batchId = enqueue();
        var batch = transactions.execute(state -> queue.claim(new RuleRefreshQueue.BatchKey(CLUSTER, batchId)));
        String freshTarget = agents.get(agents.size() - 1);
        jdbc.update("UPDATE cluster_rule_batch_target SET deferred_at=? WHERE batch_id=? AND agent_id<>?",
                Timestamp.from(batch.queuedAt().minusSeconds(1)), batchId, freshTarget);
        var attempted = new ArrayList<String>();
        when(facts.bindBatchProbe(anyString(), eq(1L), eq(ACTOR), eq(batch.queuedAt()), eq(batch.deadlineAt()),
                any(BooleanSupplier.class))).thenAnswer(call -> {
                    attempted.add(call.getArgument(0));
                    throw new CannotAcquireLockException("Run protected by another active batch");
                });

        expireLease(batchId);
        worker().tick();
        assertThat(attempted).hasSize(budget);
        assertThat(attempted.get(0)).isEqualTo(freshTarget);
        assertThat(attempted.subList(1, budget)).containsExactlyElementsOf(agents.subList(0, budget - 1));

        expireLease(batchId);
        worker().tick();
        assertThat(attempted).hasSize(budget * 2);
        assertThat(attempted.subList(budget, budget + 2)).containsExactlyElementsOf(agents.subList(budget - 1, budget + 1));
        verifyNoInteractions(committer);
    }

    @Test
    void boundIdentityContentionEndsWithUnknownOnceGraceExpires() {
        addHost("known", 1);
        configure(UBUNTU, future());
        var batch = bindProbeBeforeCutoff("known", RuleRefreshQueue.now().minusSeconds(1));
        when(facts.collectBatchProbe(eq("known"), eq(1L), eq(RUN), eq(batch.queuedAt()), any(Instant.class)))
                .thenReturn(HostFactsService.BatchCollection.COLLECTED);
        when(facts.readBatchProbe(eq("known"), eq(1L), eq(RUN), eq(batch.queuedAt()), any(Instant.class)))
                .thenThrow(new CannotAcquireLockException("Identity still locked"));

        expireLease(batch.id());
        worker().tick();
        assertThat(decision(batch.id(), "known")).isNull();
        verifyNoInteractions(committer);

        setDeadline(batch.id(), RuleRefreshQueue.now().minus(HostFactsService.BATCH_COLLECTION_GRACE).minusSeconds(1));
        expireLease(batch.id());
        worker().tick();
        assertThat(decision(batch.id(), "known")).isEqualTo("UNKNOWN");
        assertThat(reason(batch.id(), "known")).isEqualTo("DEADLINE_EXPIRED");
        verify(committer).apply(eq(CLUSTER), eq(batch.id()), anyString());
    }

    @Test
    void disappearedIdentityIsNotRecreatedByRefresh() {
        addHost("vanished", 1);
        configure(UBUNTU, future());
        long batchId = enqueue();
        transactions.execute(state -> queue.claim(new RuleRefreshQueue.BatchKey(CLUSTER, batchId)));
        jdbc.update("DELETE FROM host_identity WHERE agent_id='vanished'");

        expireLease(batchId);
        worker().tick();
        assertThat(decision(batchId, "vanished")).isEqualTo("UNKNOWN");
        assertThat(reason(batchId, "vanished")).isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(jdbc.queryForList("SELECT agent_id FROM host_identity WHERE agent_id='vanished'")).isEmpty();
        verifyNoInteractions(facts, connections);
    }

    @Test
    void fullScopeGetsSeparateDispatchAndTimelyLedgerBudgetsWithReceiptBacklog() {
        int hosts = RulePreviewBasis.MAX_HOSTS;
        int receiptBudget = RuleRefreshWorker.RECEIPT_LIMIT;
        int dispatchBudget = RuleRefreshWorker.NEW_PROBE_LIMIT;
        var agentIds = IntStream.range(0, hosts).mapToObj(index -> "host-%04d".formatted(index)).toList();
        transactions.executeWithoutResult(state -> agentIds.forEach(id -> addHost(id, 1)));
        configure(UBUNTU, future());
        long batchId = enqueue();
        var batch = transactions.execute(state -> queue.claim(new RuleRefreshQueue.BatchKey(CLUSTER, batchId)));
        var probeStart = batch.queuedAt().minusSeconds(3);
        transactions.executeWithoutResult(state -> {
            for (int index = 0; index <= receiptBudget + 1; index++) {
                String id = agentIds.get(index);
                long runId = RUN + index;
                persistProbe(id, runId, probeStart, batch.deadlineAt());
                queue.bind(queue.target(batchId, id), runId);
                // The last result predates queuedAt and must not enter the early collection budget.
                var receiptAt = index <= receiptBudget ? batch.queuedAt() : batch.queuedAt().minusSeconds(1);
                persistReceipt(id, runId, probeStart, receiptAt);
            }
            queue.deferTarget(queue.target(batchId, agentIds.get(0)), batch.queuedAt());
            queue.deferTarget(queue.target(batchId, agentIds.get(1)), batch.queuedAt().minusSeconds(1));
        });
        when(facts.collectBatchProbe(anyString(), anyLong(), anyLong(), eq(batch.queuedAt()), eq(batch.deadlineAt())))
                .thenReturn(HostFactsService.BatchCollection.COLLECTED);
        when(facts.readBatchProbe(anyString(), eq(1L), anyLong(), eq(batch.queuedAt()), eq(batch.deadlineAt())))
                .thenAnswer(call -> {
                    String id = call.getArgument(0);
                    long runId = call.getArgument(2);
                    var ref = new HostFactsService.BatchProbeRef(runId, "task-" + runId, id, 1, "2", probeStart,
                            batch.deadlineAt());
                    var os = new HostFactsService.ProbeEvidence(runId, "2", batch.queuedAt(), future(),
                            Map.of("distributionId", "ubuntu"));
                    return new HostFactsService.BatchProbeView(ref, "COMPLETED", null, Map.of("OS", os));
                });
        when(facts.bindBatchProbe(anyString(), eq(1L), eq(ACTOR), eq(batch.queuedAt()), eq(batch.deadlineAt()),
                any(BooleanSupplier.class))).thenAnswer(call -> {
                    String id = call.getArgument(0);
                    long runId = RUN + Long.parseLong(id.substring("host-".length()));
                    var started = RuleRefreshQueue.now();
                    persistProbe(id, runId, started, batch.deadlineAt());
                    return new HostFactsService.BatchProbeRef(runId, "task-" + runId, id, 1, "2", started, batch.deadlineAt());
                });

        expireLease(batchId);
        worker().tick();
        assertThat(queue.target(batchId, agentIds.get(receiptBudget + 1 + dispatchBudget)).runId())
                .isEqualTo(RUN + receiptBudget + 1 + dispatchBudget);
        assertThat(queue.target(batchId, agentIds.get(receiptBudget + 2 + dispatchBudget)).runId()).isNull();
        verify(facts, times(dispatchBudget)).bindBatchProbe(anyString(), eq(1L), eq(ACTOR), eq(batch.queuedAt()),
                eq(batch.deadlineAt()), any(BooleanSupplier.class));
        verify(facts, times(receiptBudget)).collectBatchProbe(anyString(), eq(1L), anyLong(), eq(batch.queuedAt()),
                eq(batch.deadlineAt()));
        assertThat(decision(batchId, agentIds.get(receiptBudget))).isEqualTo("MATCH");
        assertThat(decision(batchId, agentIds.get(1))).isEqualTo("MATCH");
        assertThat(decision(batchId, agentIds.get(0))).isNull();
        assertThat(queue.readyReceipts(batch, RuleRefreshQueue.now(), receiptBudget))
                .extracting(RuleRefreshQueue.BoundTarget::agentId).containsExactly(agentIds.get(0));
        assertThat(Duration.ofSeconds(5).multipliedBy((hosts + dispatchBudget - 1) / dispatchBudget))
                .isLessThan(Duration.ofMinutes(3));
    }

    private void configure(RuleNode rule, Instant next) {
        transactions.executeWithoutResult(state -> {
            rules.insertVersion(new Version(CLUSTER, 1, "rule", null, rule, SCHEDULE, Map.of(), ACTOR, RuleRefreshQueue.now()));
            rules.insertCurrent(new Current(CLUSTER, 1, ACTOR, RuleStatus.ENABLED, null, 1, next));
        });
    }

    private long enqueue() {
        return enqueue(RuleRefreshQueue.now());
    }

    private long enqueue(Instant queuedAt) {
        return transactions.execute(state -> {
            parents.requireParent(CLUSTER);
            var current = rules.findCurrent(CLUSTER);
            return rules.insertBatch(CLUSTER, current.ruleVersion(), current.pauseEpoch(), ACTOR, Trigger.MANUAL,
                    queuedAt, null, null, ACTOR);
        });
    }

    private Batch bindProbeBeforeCutoff(String host, Instant cutoff) {
        Instant queuedAt = cutoff.minusSeconds(30);
        long batchId = enqueue(queuedAt);
        return transactions.execute(state -> {
            queue.claim(new RuleRefreshQueue.BatchKey(CLUSTER, batchId));
            persistProbe(host, RUN, queuedAt, cutoff);
            queue.bind(queue.target(batchId, host), RUN);
            setDeadline(batchId, cutoff);
            return rules.findBatch(CLUSTER, batchId);
        });
    }

    private Void scheduleAfter(CountDownLatch start) throws InterruptedException {
        assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
        transactions.executeWithoutResult(state -> queue.schedule(CLUSTER));
        return null;
    }

    private void addHost(String name, long generation) {
        jdbc.update("INSERT INTO agent(id,ip,hostname,status) VALUES(?,'192.0.2.10',?,1)", name, name);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,?,1)", name, generation);
    }

    private void expireLease(long id) {
        jdbc.update("UPDATE cluster_rule_batch SET lease_until=? WHERE id=?",
                Timestamp.from(RuleRefreshQueue.now().minusSeconds(1)), id);
    }

    private void setDeadline(long id, Instant deadline) {
        jdbc.update("UPDATE cluster_rule_batch SET deadline_at=? WHERE id=?", Timestamp.from(deadline), id);
    }

    private void stubProbeBinding(String agentId) {
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            BooleanSupplier mayDispatch = call.getArgument(5);
            assertThat(mayDispatch.getAsBoolean()).isTrue();
            Instant deadline = call.getArgument(4);
            Instant started = persistProbe(agentId, deadline);
            return new HostFactsService.BatchProbeRef(RUN, "test-task", agentId, 1, "2", started, deadline);
        }).when(facts).bindBatchProbe(eq(agentId), eq(1L), eq(ACTOR), any(Instant.class), any(Instant.class),
                any(BooleanSupplier.class));
    }

    private Instant persistProbe(String host, Instant deadline) {
        Instant now = RuleRefreshQueue.now();
        persistProbe(host, RUN, now, deadline);
        return now;
    }

    private void persistProbe(String host, long runId, Instant started, Instant deadline) {
        String taskId = runId == RUN ? "test-task" : "task-" + runId;
        String jobId = runId == RUN ? "test-job" : "job-" + runId;
        jdbc.update("INSERT INTO task(id,name,status,timeout_seconds) VALUES(?,'test facts',0,30)", taskId);
        new TaskTargetSnapshotRepository(jdbc).create(new TaskTargetSnapshot(taskId,
                List.of(new TaskTargetSnapshot.Target(host, 1))));
        jdbc.update("""
                INSERT INTO job(id,agent_id,target_generation,bound_required,task_id,status)
                VALUES(?,?,1,FALSE,?,0)
                """, jobId, host, taskId);
        jdbc.update("""
                INSERT INTO host_facts_run(id,agent_id,generation,actor_id,task_id,job_id,probe_version,status,started_at,deadline_at)
                VALUES(?,?,1,?,?,?,'2','PENDING',?,?)
                """, runId, host, ACTOR, taskId, jobId, Timestamp.from(started), Timestamp.from(deadline));
    }

    private void persistReceipt(String host, long runId, Instant started, Instant finished) {
        String taskId = runId == RUN ? "test-task" : "task-" + runId;
        String jobId = runId == RUN ? "test-job" : "job-" + runId;
        jdbc.update("""
                INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                    state,started_at,lease_until)
                VALUES(?,?,?,?,1,'connection','LEGACY','SEND_STARTED',?,?)
                """, jobId, "attempt-" + runId, taskId, host, Timestamp.from(started),
                Timestamp.from(started.plusSeconds(30)));
        jdbc.update("""
                UPDATE job_send_attempt SET state='RESULT',finished_at=?,result_status=2,result_exit_code=0 WHERE job_id=?
                """, Timestamp.from(finished), jobId);
    }

    private String decision(long batchId, String host) {
        return jdbc.queryForObject("SELECT decision FROM cluster_rule_batch_target WHERE batch_id=? AND agent_id=?",
                String.class, batchId, host);
    }

    private String reason(long batchId, String host) {
        return jdbc.queryForObject("SELECT reason FROM cluster_rule_batch_target WHERE batch_id=? AND agent_id=?",
                String.class, batchId, host);
    }

    private RuleRefreshWorker worker() {
        return new RuleRefreshWorker(rules, queue, connections, facts, committer, manager, mock(RuleShellService.class));
    }

    private static RuleNode group(ConditionType condition, Long tag) {
        return new RuleNode(Operator.ALL, List.of(new RuleNode(null, null, condition, tag)), null, null);
    }

    private static Instant future() {
        return RuleRefreshQueue.now().plus(1, ChronoUnit.DAYS);
    }
}
