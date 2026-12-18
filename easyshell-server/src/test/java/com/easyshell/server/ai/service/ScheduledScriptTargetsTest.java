package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.service.ScheduledScriptTargets.Snapshot;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskTargetSnapshot.Target;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.HostTagMemberships;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class ScheduledScriptTargetsTest {
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private TransactionTemplate independent;
    private ScheduledScriptTargets targets;

    @BeforeEach
    void database() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE")
                + ";LOCK_TIMEOUT=5000", "sa", "");
        jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        targets = new ScheduledScriptTargets(jdbc);
        jdbc.update("""
                INSERT INTO sys_user(id,username,password,role,status)
                VALUES(71,'owner','unused','USER',1),(72,'other','unused','USER',1),(73,'off','unused','USER',0)
                """);
        jdbc.update("INSERT INTO cluster(id,name,created_by) VALUES(2,'first',72),(10,'second',72),(20,'empty',72)");
        jdbc.update("INSERT INTO tag(id,name) VALUES(2,'first'),(10,'second'),(20,'empty')");
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('a','A','192.0.2.1',1),('b','B','192.0.2.2',1)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('a',3,1),('b',7,1)");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(2,'b'),(2,'a'),(10,'b')");
        jdbc.update("""
                INSERT INTO agent_tag(tag_id,agent_id,created_at) VALUES
                (2,'b','2026-01-01 00:00:00'),(2,'a','2026-01-01 00:00:00'),(10,'b','2026-01-01 00:00:00')
                """);
    }

    @Test
    void overlappingSelectorsFreezeOneOrderedTargetSetAndRoundTripWithoutScriptOrHostDetails() throws Exception {
        var task = schedule("cluster", "10, 2, 10");
        task.setScriptTemplate("echo private-marker");
        var snapshot = targets.capture(task);
        assertThat(snapshot.complete()).isTrue();
        assertThat(snapshot.selectors()).containsExactly("2", "10");
        assertThat(snapshot.targets()).containsExactly(new Target("a", 3), new Target("b", 7));
        assertThat(snapshot.agents()).containsExactly("a", "b");
        assertThat(snapshot).isEqualTo(targets.capture(schedule("cluster", "2,10")));
        var json = new ObjectMapper();
        String stored = json.writeValueAsString(snapshot);
        assertThat(stored).doesNotContain("private-marker", "192.0.2", "owner", "first");
        var read = json.readValue(stored, Snapshot.class);
        assertThat(read).isEqualTo(snapshot);
        assertThatThrownBy(() -> read.targets().clear()).isInstanceOf(UnsupportedOperationException.class);
        tx.executeWithoutResult(status -> targets.requireCurrent(read));
        assertThat(send(read)).isTrue();
        reject(new Snapshot(read.type(), List.of("2"), read.targets(), List.of(), read.fingerprint()));
        reject(new Snapshot(read.type(), read.selectors(), List.of(new Target("a", 3)), List.of(), read.fingerprint()));
    }

    @Test
    void everySelectedGroupMustExistAndHaveMembersEvenWhenOtherSelectorsCoverLiveHosts() {
        for (String type : List.of("cluster", "tag")) {
            for (String invalid : List.of("2,20", "2,99", "2,bad", "2,0", "2,-1", "2,02", "2,+2",
                    "2,9223372036854775808", "2,,10", "2,", " ")) {
                assertIncomplete(schedule(type, invalid));
            }
        }
        assertIncomplete(schedule("agent", "a,,b"));
        assertIncomplete(schedule("agent", "a," + "x".repeat(65)));
        assertIncomplete(schedule("agent", null));
        assertIncomplete(schedule("network", "a"));
        assertIncomplete(schedule(null, "a"));
        jdbc.update("DELETE FROM cluster WHERE id=10");
        jdbc.update("DELETE FROM tag WHERE id=10");
        assertIncomplete(schedule("cluster", "2,10"));
        assertIncomplete(schedule("tag", "2,10"));
    }

    @Test
    void liteScopeRequiresTheActiveCreatorAndNeverSwitchesToAnotherExecutionAccount() {
        var task = schedule("cluster", "2");
        assertThat(targets.capture(task).complete()).isTrue();
        task.setExecutionUserId(72L);
        assertIncomplete(task);
        task.setExecutionUserId(null);
        for (long id : List.of(0L, 73L, 999L)) {
            task.setCreatedBy(id);
            assertIncomplete(task);
        }
        task.setCreatedBy(null);
        assertIncomplete(task);
        task.setCreatedBy(71L);
        task.setTaskType(AiScheduledTask.SECURITY_SCAN);
        assertIncomplete(task);
    }

    @Test
    void unavailableMembersNeverDisappearFromTheDenominator() {
        for (String type : List.of("agent", "cluster", "tag")) {
            var task = schedule(type, "agent".equals(type) ? "b,a" : "2");
            var healthy = targets.capture(task);
            assertThat(healthy.complete()).isTrue();
            for (int status : List.of(0, 2)) {
                jdbc.update("UPDATE agent SET status=? WHERE id='b'", status);
                var stopped = targets.capture(task);
                assertThat(stopped.targets()).isEqualTo(healthy.targets());
                assertThat(stopped.missing()).containsExactly("b");
                reject(healthy);
                reject(stopped);
            }
            jdbc.update("UPDATE agent SET status=1,lifecycle_state='DELETING' WHERE id='b'");
            assertIncomplete(task);
            reject(healthy);
            jdbc.update("UPDATE agent SET lifecycle_state=NULL WHERE id='b'");
            jdbc.update("UPDATE host_identity SET active=0 WHERE agent_id='b'");
            assertIncomplete(task);
            reject(healthy);
            jdbc.update("UPDATE host_identity SET active=1,generation=0 WHERE agent_id='b'");
            assertIncomplete(task);
            jdbc.update("UPDATE host_identity SET generation=8 WHERE agent_id='b'");
            reject(healthy);
            assertThat(targets.capture(task).targets()).contains(new Target("b", 8));
            jdbc.update("UPDATE host_identity SET generation=7 WHERE agent_id='b'");
        }
        jdbc.update("DELETE FROM agent WHERE id='b'");
        jdbc.update("DELETE FROM host_identity WHERE agent_id='a'");
        assertThat(targets.capture(schedule("cluster", "2")).missing()).containsExactly("a", "b");
        assertThat(targets.capture(schedule("tag", "2")).missing()).containsExactly("a", "b");
    }

    @Test
    void databaseCaseFoldingCannotSubstituteASelectorMemberIdentityOrAgent() {
        jdbc.execute("ALTER TABLE host_identity ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        assertThat(jdbc.queryForObject("SELECT agent_id FROM host_identity WHERE agent_id='A'", String.class))
                .isEqualTo("a");
        assertIncomplete(schedule("agent", "A,b"));
        jdbc.update("UPDATE cluster_agent SET agent_id='A' WHERE agent_id='a'");
        jdbc.update("UPDATE agent_tag SET agent_id='A' WHERE agent_id='a'");
        assertIncomplete(schedule("cluster", "2"));
        assertIncomplete(schedule("tag", "2"));
        jdbc.update("UPDATE agent SET id='A' WHERE id='a'");
        assertIncomplete(schedule("agent", "a,b"));
    }

    @Test
    void sameGenerationRejoinRevokesBothGroupApprovalsEvenWithUninterruptedUnionCoverage() {
        var cluster = schedule("cluster", "2,10");
        var tag = schedule("tag", "2,10");
        var beforeCluster = targets.capture(cluster);
        var beforeTag = targets.capture(tag);
        var clusters = new ClusterMembershipService(jdbc);
        var tags = new HostTagMemberships(jdbc, new HostIdentityService(jdbc, null), null);
        tx.executeWithoutResult(status -> tags.addById("b", 10));
        assertThat(targets.capture(tag)).isEqualTo(beforeTag);
        tx.executeWithoutResult(status -> {
            clusters.removeAgent(10L, "b");
            tags.removeById("b", 10);
        });
        tx.executeWithoutResult(status -> {
            clusters.addAgents(10L, List.of("b"));
            tags.addById("b", 10);
        });
        // Isolate the durable parent revision from the timestamp check.
        jdbc.update("UPDATE cluster_agent SET created_at=NULL WHERE cluster_id=10");
        jdbc.update("UPDATE agent_tag SET created_at='2026-01-01 00:00:00' WHERE tag_id=10");
        assertThat(targets.capture(cluster).targets()).isEqualTo(beforeCluster.targets());
        assertThat(targets.capture(tag).targets()).isEqualTo(beforeTag.targets());
        reject(beforeCluster);
        reject(beforeTag);
        var after = targets.capture(cluster);
        jdbc.update("UPDATE cluster_agent SET created_at=CURRENT_TIMESTAMP(6) WHERE cluster_id=10");
        reject(after);
    }

    @Test
    void limitCountsDistinctExpectedHostsBeforeFilteringAndNeverDispatchesATruncatedSet() {
        var rows = IntStream.range(0, 50).mapToObj(n -> new Object[]{"node-" + n}).toList();
        jdbc.batchUpdate("INSERT INTO agent(id,hostname,ip,status) VALUES(?,'node','192.0.2.10',1)", rows);
        jdbc.batchUpdate("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,1)", rows);
        jdbc.update("DELETE FROM cluster_agent");
        jdbc.batchUpdate("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(2,?)", rows);
        jdbc.batchUpdate("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(10,?)", rows);
        var task = schedule("cluster", "2,10");
        var fifty = targets.capture(task);
        assertThat(fifty.complete()).isTrue();
        assertThat(fifty.targets()).hasSize(50);
        assertThat(send(fifty)).isTrue();
        tx.executeWithoutResult(status -> targets.requireCurrent(fifty));
        String direct = String.join(",", fifty.agents());
        assertThat(targets.capture(schedule("agent", direct)).complete()).isTrue();
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(10,'absent')");
        reject(fifty);
        for (var oversized : List.of(task, schedule("agent", direct + ",absent"))) {
            var result = targets.capture(oversized);
            assertThat(result.missing()).contains("TARGET_LIMIT");
            assertThat(result.targets()).isEmpty();
            reject(result);
        }
    }

    @Test
    void admissionPinsEachParentAndLedgerAndSendNeverWaitsForThemOrRelocksIdentity() {
        var cluster = targets.capture(schedule("cluster", "10,2"));
        var tag = targets.capture(schedule("tag", "10,2"));
        tx.executeWithoutResult(outer -> {
            jdbc.queryForList("SELECT agent_id FROM host_identity WHERE agent_id='a' FOR UPDATE");
            assertTimeout(Duration.ofSeconds(2), () -> {
                assertThat(send(cluster)).isTrue();
                assertThat(send(tag)).isTrue();
            });
        });
        for (var snapshot : List.of(cluster, tag)) {
            tx.executeWithoutResult(outer -> {
                jdbc.queryForList("SELECT id FROM " + snapshot.type() + " WHERE id=10 FOR UPDATE");
                assertTimeout(Duration.ofSeconds(2), () -> {
                    assertThat(send(snapshot)).isFalse();
                    assertThat(send(snapshot == cluster ? tag : cluster)).isTrue();
                });
            });
            tx.executeWithoutResult(outer -> {
                targets.requireCurrent(snapshot);
                independent.executeWithoutResult(inner -> {
                    assertThat(jdbc.queryForList("SELECT id FROM " + snapshot.type()
                            + " WHERE id IN (2,10) FOR UPDATE SKIP LOCKED")).isEmpty();
                    assertThat(jdbc.queryForList("""
                            SELECT agent_id FROM host_identity WHERE agent_id IN ('a','b') FOR UPDATE SKIP LOCKED
                            """)).isEmpty();
                });
            });
            assertThat(send(snapshot)).isTrue();
        }
    }

    @Test
    void anEstablishedRepeatableReadCannotAuthorizeAnOldGeneration() {
        var snapshot = targets.capture(schedule("agent", "a"));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThatThrownBy(() -> tx.executeWithoutResult(outer -> {
            assertThat(jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='a'", Long.class))
                    .isEqualTo(3L);
            independent.executeWithoutResult(inner -> jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='a'"));
            assertThat(targets.current(snapshot)).isFalse();
            targets.requireCurrent(snapshot);
        })).isInstanceOfAny(BusinessException.class, ConcurrencyFailureException.class);
        // H2 may abort the stale reader on a locking read; MySQL returns the committed generation.
        assertThat(send(snapshot)).isFalse();
    }

    private void assertIncomplete(AiScheduledTask task) {
        var snapshot = targets.capture(task);
        assertThat(snapshot.complete()).as("%s: %s", task.getTargetType(), task.getTargetIds()).isFalse();
        assertThat(snapshot.missing()).isNotEmpty();
    }

    private void reject(Snapshot snapshot) {
        assertThat(send(snapshot)).isFalse();
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> targets.requireCurrent(snapshot)))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
    }

    private boolean send(Snapshot snapshot) {
        return Boolean.TRUE.equals(independent.execute(status -> targets.current(snapshot)));
    }

    private static AiScheduledTask schedule(String type, String ids) {
        var task = new AiScheduledTask();
        task.setTaskType("custom");
        task.setCreatedBy(71L);
        task.setTargetType(type);
        task.setTargetIds(ids);
        return task;
    }
}
