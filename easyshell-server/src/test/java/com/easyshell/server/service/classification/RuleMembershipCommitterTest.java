package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.HostTagMemberships;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.service.facts.HostFactsView;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.easyshell.server.service.classification.RuleModels.*;
import static com.easyshell.server.service.classification.RuleRepository.timestamp;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RuleMembershipCommitterTest {
    private static final long CLUSTER = 7;
    private static final long ACTOR = 11;
    private static final long TAG = 20;
    private static final String LEASE = "lease-1";
    private static final RuleNode TAG_RULE = rule(ConditionType.TAG, TAG);

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private ClusterMembershipService memberships;
    private HostTagMemberships tags;
    private RuleRepository rules;
    private HostFactsService facts;
    private RuleMembershipCommitter commit;
    private Instant queuedAt;
    private Instant deadlineAt;

    @BeforeEach
    void setUp() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(
                ";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        var manager = new DataSourceTransactionManager(source);
        var json = new ObjectMapper().findAndRegisterModules();
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(manager);
        memberships = transactional(new ClusterMembershipService(jdbc), manager);
        var fields = transactional(new ClusterCustomFieldService(jdbc, json), manager);
        tags = new HostTagMemberships(jdbc, new HostIdentityService(jdbc, mock(AgentRepository.class)), mock(TagRepository.class));
        rules = new RuleRepository(jdbc, json);
        facts = mock(HostFactsService.class);
        commit = transactional(new RuleMembershipCommitter(jdbc, memberships, fields, tags, rules, facts,
                mock(RuleShellService.class)), manager);
        queuedAt = Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(20);
        deadlineAt = queuedAt.plusSeconds(5);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(11,'executor','fixture','USER',1)");
        jdbc.update("INSERT INTO cluster(id,name) VALUES(7,'rule-test')");
        jdbc.update("INSERT INTO tag(id,name,color) VALUES(20,'selected','#000')");
    }

    @Test
    void anAppliedReceiptAndItsMemberDiffAreAtomicAndReplayIsIdempotent() {
        publish(TAG_RULE, Map.of("5", "default"));
        jdbc.update("INSERT INTO cluster_custom_field(id,cluster_id,label,field_type,required,created_at) "
                + "VALUES(5,7,'tier','text',TRUE,CURRENT_TIMESTAMP(6))");
        host("incoming", true);
        host("outgoing", false);
        host("irrelevant", false);
        addExisting("outgoing");
        jdbc.update("INSERT INTO cluster_agent_field VALUES(7,'outgoing',5,'\"old\"',CURRENT_TIMESTAMP(6))");
        long id = applyingBatch();
        for (String agentId : List.of("incoming", "outgoing", "irrelevant")) target(id, agentId, null);
        jdbc.execute("ALTER TABLE cluster_rule_batch ADD CONSTRAINT fail_applied CHECK (count_add IS NULL)");

        assertThatThrownBy(() -> commit.apply(CLUSTER, id, LEASE)).isInstanceOf(DataAccessException.class);
        assertThat(roster()).containsExactly("outgoing");
        assertThat(revision()).isOne();
        assertThat(rules.findBatch(CLUSTER, id).status()).isEqualTo(BatchStatus.APPLYING);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_rule_batch_target WHERE impact IS NOT NULL", Integer.class))
                .isZero();
        assertThat(field("outgoing")).isEqualTo("\"old\"");

        jdbc.execute("ALTER TABLE cluster_rule_batch DROP CONSTRAINT fail_applied");
        assertThat(commit.apply(CLUSTER, id, LEASE)).isTrue();
        assertThat(commit.apply(CLUSTER, id, "lost-response")).isTrue();
        assertThat(roster()).containsExactly("incoming");
        assertThat(revision()).isEqualTo(2);
        assertThat(field("incoming")).isEqualTo("\"default\"");
        assertThat(field("outgoing")).isNull();
        Batch receipt = rules.findBatch(CLUSTER, id);
        assertThat(receipt.status()).isEqualTo(BatchStatus.APPLIED);
        assertThat(receipt.membershipRevision()).isEqualTo(2);
        assertThat(receipt.counts()).isEqualTo(new Counts(1, 1, 0, 0));
        assertThat(receipt.leaseToken()).isNull();
    }

    @Test
    void aiRuleAppliesOnlyCurrentStoredFactsAndPreservesUnknownMembers() {
        var at = Instant.now().minusSeconds(5);
        var schedule = new Schedule(Frequency.DAILY, "03:00", null, "UTC");
        rules.insertVersion(new Version(CLUSTER, 1, "AI rule", null, rule(ConditionType.UBUNTU, null),
                schedule, Map.of(), ACTOR, at, true));
        rules.insertCurrent(new Current(CLUSTER, 1, ACTOR, RuleStatus.ENABLED, null, 1, at.plusSeconds(3600)));
        for (String agent : List.of("incoming", "unknown", "rotated")) host(agent, false);
        addExisting("unknown");
        long id = applyingBatch();
        for (String agent : List.of("incoming", "unknown", "rotated")) target(id, agent, null);
        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='rotated'");
        var known = new HostFactsView.Section("OS", "COMPLETE", at, at, null, Map.of("distributionId", "ubuntu"));
        when(facts.readMany(Map.of("incoming", 1L, "unknown", 1L)))
                .thenReturn(Map.of("incoming", new HostFactsView("incoming", 1, null, List.of(known))));

        assertThat(commit.apply(CLUSTER, id, LEASE)).isTrue();

        assertThat(roster()).containsExactly("incoming", "unknown");
        assertThat(rules.findBatch(CLUSTER, id).counts()).isEqualTo(new Counts(1, 0, 0, 2));
        verify(facts).readMany(Map.of("incoming", 1L, "unknown", 1L));
    }

    @Test
    void committedPinWinsTheNextRefreshAndUnpinDoesNotRemoveTheMember() throws Exception {
        publish(TAG_RULE, Map.of());
        host("fixed", false);
        addExisting("fixed");
        long id = applyingBatch();
        target(id, "fixed", null);
        var pinned = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var refreshStarted = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var pin = workers.submit(() -> tx.executeWithoutResult(status -> {
                commit.pin(CLUSTER, ACTOR, "fixed", 1, Map.of());
                pinned.countDown();
                await(release);
            }));
            await(pinned);
            var refresh = workers.submit(() -> {
                refreshStarted.countDown();
                return commit.apply(CLUSTER, id, LEASE);
            });
            await(refreshStarted);
            assertThatThrownBy(() -> refresh.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            pin.get(5, TimeUnit.SECONDS);
            assertThat(refresh.get(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
        assertThat(roster()).containsExactly("fixed");
        assertThat(rules.findBatch(CLUSTER, id).counts()).isEqualTo(new Counts(0, 0, 1, 0));
        assertThatThrownBy(() -> memberships.addAgents(CLUSTER, List.of("fixed"), Map.of("fixed", 1L)))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("RULE_MEMBER_REQUIRES_PIN"));
        assertThatThrownBy(() -> memberships.removeAgent(CLUSTER, "fixed"))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("RULE_MEMBER_REQUIRES_PIN"));
        commit.unpin(CLUSTER, ACTOR, "fixed", 1);
        assertThat(roster()).containsExactly("fixed");
        assertThat(revision()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_rule_pin", Integer.class)).isZero();
    }

    @Test
    void staleLeaseAndPauseEpochCannotWriteAndLatestTagStateWins() {
        publish(TAG_RULE, Map.of());
        host("candidate", true);
        long id = applyingBatch();
        target(id, "candidate", null);
        assertThat(commit.apply(CLUSTER, id, "previous-lease")).isFalse();
        assertThat(roster()).isEmpty();
        jdbc.update("UPDATE cluster_rule_current SET status='PAUSED',pause_epoch=2 WHERE cluster_id=7");
        assertThat(commit.apply(CLUSTER, id, LEASE)).isFalse();
        jdbc.update("UPDATE cluster_rule_current SET status='ENABLED' WHERE cluster_id=7");
        assertThat(commit.apply(CLUSTER, id, LEASE)).isFalse();
        jdbc.update("UPDATE cluster_rule_batch SET pause_epoch=2 WHERE id=?", id);
        tx.executeWithoutResult(status -> tags.removeById("candidate", TAG));
        assertThat(commit.apply(CLUSTER, id, LEASE)).isTrue();
        assertThat(roster()).isEmpty();
        assertThat(revision()).isOne();
        assertThat(rules.findBatch(CLUSTER, id).counts()).isEqualTo(new Counts(0, 0, 0, 0));
    }

    @Test
    void aNewPinRequiresTheCurrentGenerationAndRequiredFieldValues() {
        publish(TAG_RULE, Map.of("5", "default"));
        jdbc.update("INSERT INTO cluster_custom_field(id,cluster_id,label,field_type,required,created_at) "
                + "VALUES(5,7,'tier','text',TRUE,CURRENT_TIMESTAMP(6))");
        host("manual", false);

        assertThatThrownBy(() -> commit.pin(CLUSTER, ACTOR, "manual", 1, Map.of()))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("RULE_FIELDS_INVALID"));
        assertThatThrownBy(() -> commit.pin(CLUSTER, ACTOR, "manual", 2, Map.of("5", "custom")))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("CLUSTER_CANDIDATE_CHANGED"));
        assertThat(roster()).isEmpty();
        assertThat(revision()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_rule_pin", Integer.class)).isZero();

        commit.pin(CLUSTER, ACTOR, "manual", 1, Map.of("5", "custom"));
        commit.pin(CLUSTER, ACTOR, "manual", 1, Map.of());
        assertThat(roster()).containsExactly("manual");
        assertThat(revision()).isEqualTo(2);
        assertThat(field("manual")).isEqualTo("\"custom\"");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_rule_pin", Integer.class)).isOne();
    }

    @Test
    void nowaitDistinguishesActorContentionFromCommittedSuspension() throws Exception {
        publish(TAG_RULE, Map.of());
        host("candidate", true);
        long id = applyingBatch();
        target(id, "candidate", null);
        var actorLocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var deactivate = workers.submit(() -> tx.executeWithoutResult(status -> {
                jdbc.update("UPDATE sys_user SET status=0 WHERE id=11");
                actorLocked.countDown();
                await(release);
            }));
            await(actorLocked);
            var apply = workers.submit(() -> commit.apply(CLUSTER, id, LEASE));
            assertThatThrownBy(() -> apply.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BusinessException.class)
                    .satisfies(error -> assertThat(((BusinessException) error.getCause()).getErrorCode()).isEqualTo("RULE_BUSY"));
            assertThat(rules.findBatch(CLUSTER, id).status()).isEqualTo(BatchStatus.APPLYING);
            assertThat(rules.findCurrent(CLUSTER).status()).isEqualTo(RuleStatus.ENABLED);
            assertThat(roster()).isEmpty();
            release.countDown();
            deactivate.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
        assertThat(commit.apply(CLUSTER, id, LEASE)).isFalse();
        assertThat(rules.findCurrent(CLUSTER).status()).isEqualTo(RuleStatus.NEEDS_ATTENTION);
        assertThat(rules.findBatch(CLUSTER, id).reason()).isEqualTo("RULE_EXECUTOR_UNAVAILABLE");
        assertThat(roster()).isEmpty();
    }

    @Test
    void busyIdentitiesDeferWithinGraceThenLeaveTheirRosterUnchangedWhileHealthyEvidenceCommits() throws Exception {
        queuedAt = Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(60);
        deadlineAt = Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(30);
        publish(new RuleNode(Operator.ANY, List.of(new RuleNode(null, null, ConditionType.TAG, TAG),
                new RuleNode(null, null, ConditionType.UBUNTU, null)), null, null), Map.of("5", "default"));
        jdbc.update("INSERT INTO cluster_custom_field(id,cluster_id,label,field_type,required,created_at) "
                + "VALUES(5,7,'tier','text',TRUE,CURRENT_TIMESTAMP(6))");
        host("busy-new", true);
        host("busy-old", false);
        host("healthy", false);
        addExisting("busy-old");
        jdbc.update("INSERT INTO cluster_agent_field VALUES(7,'busy-old',5,'\"old\"',CURRENT_TIMESTAMP(6))");
        long id = applyingBatch();
        fixtureRun(98L, "healthy");
        target(id, "busy-new", null);
        target(id, "busy-old", null);
        target(id, "healthy", 98L);

        var identitiesLocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var holder = workers.submit(() -> tx.executeWithoutResult(status -> {
                for (String idToLock : List.of("busy-new", "busy-old")) {
                    jdbc.queryForList("SELECT agent_id FROM host_identity WHERE agent_id=? FOR UPDATE", String.class, idToLock);
                }
                identitiesLocked.countDown();
                await(release);
            }));
            await(identitiesLocked);
            tx.executeWithoutResult(status -> assertThat(jdbc.queryForList(
                    "SELECT agent_id FROM host_identity WHERE agent_id='healthy' FOR UPDATE NOWAIT", String.class))
                    .containsExactly("healthy"));
            var firstApply = workers.submit(() -> commit.apply(CLUSTER, id, LEASE));
            assertThatThrownBy(() -> firstApply.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BusinessException.class)
                    .satisfies(error -> assertThat(((BusinessException) error.getCause()).getErrorCode()).isEqualTo("RULE_BUSY"));

            // The logical deadline moves past grace while both identities stay locked. A separate
            // writer can lock the parent immediately after the busy attempt, just like pause.
            Instant expiredDeadline = queuedAt.plusSeconds(5);
            workers.submit(() -> tx.executeWithoutResult(status -> {
                assertThat(memberships.requireParent(CLUSTER)).isOne();
                assertThat(roster()).containsExactly("busy-old");
                assertThat(rules.findBatch(CLUSTER, id).status()).isEqualTo(BatchStatus.APPLYING);
                jdbc.update("UPDATE cluster_rule_batch SET deadline_at=? WHERE id=?", timestamp(expiredDeadline), id);
            })).get(2, TimeUnit.SECONDS);
            when(facts.readExactBatchEvidence("healthy", 1, 98, queuedAt, expiredDeadline)).thenReturn(
                    new HostFactsView("healthy", 1, null, List.of(new HostFactsView.Section(
                            "OS", "COMPLETE", queuedAt.plusSeconds(2), queuedAt, "OK", Map.of("distributionId", "ubuntu")))));

            assertThat(workers.submit(() -> commit.apply(CLUSTER, id, LEASE)).get(2, TimeUnit.SECONDS)).isTrue();
            assertThat(holder.isDone()).isFalse();
            verify(facts).readExactBatchEvidence("healthy", 1, 98, queuedAt, expiredDeadline);
            assertThat(roster()).containsExactly("busy-old", "healthy");
            assertThat(revision()).isEqualTo(2);
            assertThat(field("busy-old")).isEqualTo("\"old\"");
            assertThat(field("healthy")).isEqualTo("\"default\"");
            assertThat(rules.findBatch(CLUSTER, id).counts()).isEqualTo(new Counts(1, 0, 0, 2));
            assertThat(jdbc.queryForList("SELECT reason FROM cluster_rule_batch_target WHERE agent_id LIKE 'busy-%' ORDER BY agent_id",
                    String.class)).containsExactly("DEADLINE_EXPIRED", "DEADLINE_EXPIRED");
            assertThat(jdbc.queryForList("SELECT impact FROM cluster_rule_batch_target ORDER BY agent_id", String.class))
                    .containsExactly("UNKNOWN", "UNKNOWN", "ADD");
            assertThat(rules.findBatch(CLUSTER, id).status()).isEqualTo(BatchStatus.APPLIED);
            assertThat(rules.findBatch(CLUSTER, id).membershipRevision()).isEqualTo(2);
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void aTransactionAbortingDeadlockIsNotSkippedAfterGrace() {
        publish(TAG_RULE, Map.of());
        host("candidate", true);
        long id = applyingBatch();
        target(id, "candidate", null);
        var lookup = spy(jdbc);
        var deadlock = new CannotAcquireLockException("deadlock", new SQLException("deadlock", "40001", 1213));
        doThrow(deadlock).when(lookup).query(eq("SELECT generation,active FROM host_identity WHERE agent_id=? FOR UPDATE NOWAIT"),
                org.mockito.ArgumentMatchers.<RowMapper<Long>>any(), eq("candidate"));
        var isolated = transactional(new RuleMembershipCommitter(lookup, memberships,
                 new ClusterCustomFieldService(jdbc, new ObjectMapper()), tags, rules, facts, mock(RuleShellService.class)),
                new DataSourceTransactionManager(jdbc.getDataSource()));
        assertThatThrownBy(() -> isolated.apply(CLUSTER, id, LEASE)).isSameAs(deadlock);
        assertThat(roster()).isEmpty();
        assertThat(revision()).isOne();
        assertThat(rules.findBatch(CLUSTER, id).status()).isEqualTo(BatchStatus.APPLYING);
        assertThat(rules.findBatch(CLUSTER, id).counts()).isNull();
        verifyNoInteractions(facts);
    }

    @Test
    void heldAgentLifecycleRowsAreSkippedThenCommittedUninstallStillFencesTagOnlyAdd() throws Exception {
        deadlineAt = Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(60);
        queuedAt = deadlineAt.minusSeconds(5);
        publish(TAG_RULE, Map.of());
        host("candidate", true);
        host("member", false);
        addExisting("member");
        long id = applyingBatch();
        target(id, "candidate", null);
        target(id, "member", null);
        jdbc.update("INSERT INTO host_provision_owner(id,owner_id) VALUES(1,'fixture')");
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(12,'uninstaller','fixture','USER',1)");
        var deleting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var uninstall = workers.submit(() -> tx.executeWithoutResult(status -> {
                jdbc.queryForList("SELECT id FROM host_provision_owner WHERE id=1 FOR UPDATE");
                jdbc.queryForList("SELECT id FROM sys_user WHERE id=12 FOR UPDATE");
                jdbc.update("UPDATE agent SET lifecycle_state='DELETING' WHERE id IN ('candidate','member')");
                deleting.countDown();
                await(release);
            }));
            await(deleting);
            assertThat(workers.submit(() -> commit.apply(CLUSTER, id, LEASE)).get(2, TimeUnit.SECONDS)).isTrue();
            assertThat(uninstall.isDone()).isFalse();
            assertThat(jdbc.queryForList("SELECT reason FROM cluster_rule_batch_target WHERE batch_id=? ORDER BY agent_id",
                    String.class, id)).containsExactly("DEADLINE_EXPIRED", "DEADLINE_EXPIRED");
            release.countDown();
            uninstall.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
        assertThat(roster()).containsExactly("member");
        assertThat(revision()).isOne();
        assertThat(rules.findBatch(CLUSTER, id).counts()).isEqualTo(new Counts(0, 0, 0, 2));
        long afterUninstall = applyingBatch();
        target(afterUninstall, "candidate", null);
        target(afterUninstall, "member", null);
        assertThat(commit.apply(CLUSTER, afterUninstall, LEASE)).isTrue();
        assertThat(jdbc.queryForList("SELECT reason FROM cluster_rule_batch_target WHERE batch_id=? ORDER BY agent_id",
                String.class, afterUninstall)).containsExactly("HOST_DELETING", "HOST_DELETING");
        assertThatThrownBy(() -> commit.pin(CLUSTER, ACTOR, "candidate", 1, Map.of()))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("CLUSTER_CANDIDATE_CHANGED"));
        assertThat(roster()).containsExactly("member");
    }

    @Test
    void missingTagAndInvalidFieldDefaultsStopRulesWithoutAnAppliedReceipt() {
        publish(TAG_RULE, Map.of());
        host("candidate", true);
        long id = applyingBatch();
        target(id, "candidate", null);
        jdbc.update("INSERT INTO cluster_custom_field(id,cluster_id,label,field_type,required,created_at) "
                + "VALUES(5,7,'tier','text',TRUE,CURRENT_TIMESTAMP(6))");
        assertThat(commit.apply(CLUSTER, id, LEASE)).isFalse();
        assertThat(rules.findBatch(CLUSTER, id).reason()).isEqualTo("RULE_FIELDS_INVALID");
        assertThat(rules.findCurrent(CLUSTER).status()).isEqualTo(RuleStatus.NEEDS_ATTENTION);
        assertThat(roster()).isEmpty();
        jdbc.update("UPDATE cluster_rule_current SET status='ENABLED' WHERE cluster_id=7");
        long missing = applyingBatch();
        target(missing, "candidate", null);
        tx.executeWithoutResult(status -> tags.deleteTag(TAG));
        assertThat(commit.apply(CLUSTER, missing, LEASE)).isFalse();
        assertThat(rules.findBatch(CLUSTER, missing).reason()).isEqualTo("RULE_TAG_MISSING");
        assertThat(rules.findBatch(CLUSTER, missing).counts()).isNull();
        assertThat(roster()).isEmpty();
    }

    @Test
    void exactRunControlsTheOutcomeAndEvidenceForAnOlderGenerationCannotBeUsed() {
        publish(rule(ConditionType.UBUNTU, null), Map.of());
        host("linux", false);
        host("rotated", false);
        host("existing", false);
        addExisting("existing");
        long id = applyingBatch();
        fixtureRun(98L, "linux");
        fixtureRun(99L, "rotated");
        target(id, "linux", 98L);
        target(id, "rotated", 99L);
        target(id, "existing", null);
        jdbc.update("UPDATE cluster_rule_batch_target SET decision='MATCH',impact='ADD' WHERE agent_id='rotated'");
        jdbc.update("UPDATE cluster_rule_batch_target SET decision='UNKNOWN',reason='AGENT_NOT_CONNECTED' WHERE agent_id='existing'");
        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='rotated'");
        when(facts.readExactBatchEvidence("linux", 1, 98, queuedAt, deadlineAt)).thenReturn(
                new HostFactsView("linux", 1, null, List.of(new HostFactsView.Section(
                        "OS", "COMPLETE", queuedAt.plusSeconds(2), queuedAt, "OK", Map.of("distributionId", "ubuntu")))));
        assertThat(commit.apply(CLUSTER, id, LEASE)).isTrue();
        assertThat(roster()).containsExactly("existing", "linux");
        assertThat(rules.findBatch(CLUSTER, id).counts()).isEqualTo(new Counts(1, 0, 0, 2));
        assertThat(jdbc.queryForObject("SELECT reason FROM cluster_rule_batch_target WHERE agent_id='rotated'", String.class))
                .isEqualTo("CLUSTER_CANDIDATE_CHANGED");
        assertThat(jdbc.queryForObject("SELECT reason FROM cluster_rule_batch_target WHERE agent_id='existing'", String.class))
                .isEqualTo("AGENT_NOT_CONNECTED");
        assertThat(jdbc.queryForObject("SELECT evidence_json FROM cluster_rule_batch_target WHERE agent_id='linux'", String.class))
                .contains("\"boundRunId\":98", "\"section\":\"OS\"");
    }

    private void publish(RuleNode node, Map<String, Object> fieldValues) {
        rules.insertVersion(new Version(CLUSTER, 1, "rule-test", null, node,
                new Schedule(Frequency.DAILY, "03:00", null, "UTC"), fieldValues, ACTOR, queuedAt));
        rules.insertCurrent(new Current(CLUSTER, 1, ACTOR, RuleStatus.ENABLED, null, 1, queuedAt));
    }

    private long applyingBatch() {
        Current current = rules.findCurrent(CLUSTER);
        long batchId = rules.insertBatch(CLUSTER, current.ruleVersion(), current.pauseEpoch(), ACTOR, Trigger.MANUAL,
                queuedAt, null, null, ACTOR);
        jdbc.update("UPDATE cluster_rule_batch SET status='APPLYING',lease_token=?,lease_until=?,deadline_at=? WHERE id=?",
                LEASE, timestamp(Instant.now().plusSeconds(45)), timestamp(deadlineAt), batchId);
        return batchId;
    }

    private void host(String id, boolean tagged) {
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,?,1)", id, id, "192.0.2.10");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,TRUE)", id);
        if (tagged) tx.executeWithoutResult(status -> tags.addById(id, TAG));
    }

    private void target(long batch, String id, Long run) {
        jdbc.update("INSERT INTO cluster_rule_batch_target(batch_id,agent_id,generation,hostname,run_id) VALUES(?,?,1,?,?)",
                batch, id, id, run);
    }

    private void fixtureRun(long run, String id) {
        jdbc.update("INSERT INTO task(id,name,status,timeout_seconds) VALUES(?,'test facts',0,30)", id);
        new TaskTargetSnapshotRepository(jdbc).create(new TaskTargetSnapshot(id,
                List.of(new TaskTargetSnapshot.Target(id, 1))));
        jdbc.update("INSERT INTO job(id,task_id,agent_id,target_generation,bound_required,status) VALUES(?,?,?,1,FALSE,0)",
                id, id, id);
        jdbc.update("""
                INSERT INTO host_facts_run(id,agent_id,generation,actor_id,task_id,job_id,probe_version,status,started_at,deadline_at)
                VALUES(?,?,1,11,?,?,'2','PENDING',?,?)
                """, run, id, id, id, timestamp(queuedAt), timestamp(deadlineAt));
    }

    private void addExisting(String hostId) {
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(7,?)", hostId);
    }

    private List<String> roster() {
        return jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id=7 ORDER BY agent_id", String.class);
    }

    private long revision() {
        return jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=7", Long.class);
    }

    private String field(String agentId) {
        return jdbc.queryForList("SELECT value_json FROM cluster_agent_field WHERE agent_id=?", String.class, agentId)
                .stream().findFirst().orElse(null);
    }

    private static RuleNode rule(ConditionType type, Long tagId) {
        return new RuleNode(Operator.ALL, List.of(new RuleNode(null, null, type, tagId)), null, null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T transactional(T target, DataSourceTransactionManager manager) {
        var proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        return (T) proxy.getProxy();
    }

    private static void await(CountDownLatch barrier) {
        try {
            if (!barrier.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test barrier timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
