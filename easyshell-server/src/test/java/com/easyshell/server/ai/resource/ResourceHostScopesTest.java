package com.easyshell.server.ai.resource;

import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class ResourceHostScopesTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
    private final TransactionTemplate tx = new TransactionTemplate(manager);
    private final UsernamePasswordAuthenticationToken actor = new UsernamePasswordAuthenticationToken(7L, null, List.of());
    private final UserRepository accounts = mock(UserRepository.class);
    private final ResourceAgentService service = new ResourceAgentService(mock(ResourceAgentRepository.class),
            new LiteUserAccess(accounts), mock(AgentRepository.class), mock(ClusterRepository.class),
            mock(AgentDefinitionRepository.class), db, manager, false, new ClusterMembershipService(db));

    @BeforeEach void setup() {
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        db.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(7,'host-proof','unused','USER',1)");
        var user = new User();
        user.setId(7L);
        user.setStatus(1);
        when(accounts.findById(7L)).thenReturn(Optional.of(user));
        db.update("""
                INSERT INTO agent_definitions(name,mode,permissions,system_prompt,max_iterations,enabled)
                VALUES('resource-host','primary','[]','test',1,true),('resource-cluster','primary','[]','test',1,true)
                """);
        hosts(List.of("z", "a"));
    }

    @AfterEach void close() { db.execute("SHUTDOWN"); }

    private void hosts(List<String> ids) {
        db.batchUpdate("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,'192.0.2.1',0)",
                ids.stream().map(id -> new Object[]{id, id}).toList());
        db.batchUpdate("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,300,1)",
                ids.stream().map(id -> new Object[]{id}).toList());
    }

    private List<ResourceScope> capture() {
        return service.resolveHosts(List.of("z", "a"), actor, "source");
    }

    @Test void exactProofComparisonKeepsInputOrderAndRejectsExpansionOrReplacement() {
        assertThat(service.resolveHosts(List.of(), actor, null)).isEmpty();
        assertThat(service.revalidateReadScopes(List.of())).isEmpty();
        assertThat(service.requireExactReadScopesInCurrentTransaction(List.of())).isEmpty();
        assertThatThrownBy(() -> service.resolveHosts(List.of("a", "a"), actor, null)).isInstanceOf(BusinessException.class);
        var original = capture();
        assertThat(original).extracting(ResourceScope::resourceId).containsExactly("a", "z");
        assertThat(capture()).isEqualTo(original);
        var a = original.get(0);
        var z = original.get(1);
        var reversed = List.of(z, a);
        assertThat(service.revalidateReadScopes(reversed)).isEqualTo(reversed);
        assertThat(service.revalidateReadScopes(List.of(a))).containsExactly(a);
        for (var forged : List.of(a,
                new ResourceScope("other", ResourceType.HOST, "z", 300, 7L, "source", z.hosts()),
                new ResourceScope(a.resourceAgentId(), ResourceType.HOST, "z", 300, 7L, "source", z.hosts()),
                new ResourceScope(z.resourceAgentId(), ResourceType.HOST, "z", 300, 7L, "source", a.hosts()),
                new ResourceScope(z.resourceAgentId(), ResourceType.HOST, "z", 300, 8L, "source", z.hosts()),
                new ResourceScope(z.resourceAgentId(), ResourceType.HOST, "z", 300, 7L, null, z.hosts()),
                new ResourceScope(z.resourceAgentId(), ResourceType.CLUSTER, "1", 0, 7L, "source", z.hosts(), 1))) {
            rejectBoth(List.of(a, forged));
        }
        db.update("UPDATE host_identity SET generation=301 WHERE agent_id='a'");
        rejectBoth(original);
        var recreated = capture();
        assertThat(recreated.get(0).resourceAgentId()).isNotEqualTo(a.resourceAgentId());
        assertThat(recreated.get(1)).isEqualTo(z);
        rejectBoth(original);
    }

    @Test void missingArchivedDisabledOrInexactRowsCannotAuthorizeOrBeRepairedByRevalidation() {
        var proofs = capture();
        for (String change : List.of(
                "UPDATE resource_ai_agent SET archived=true WHERE resource_id='a'",
                "DELETE FROM resource_ai_agent WHERE resource_id='a'",
                "UPDATE resource_ai_agent SET resource_id='A' WHERE resource_id='a'",
                "UPDATE resource_ai_agent SET template_key='resource-cluster' WHERE resource_id='a'",
                "UPDATE agent_definitions SET enabled=false WHERE name='resource-host'",
                "UPDATE agent SET id='A' WHERE id='a'",
                "UPDATE host_identity SET agent_id='A' WHERE agent_id='a'",
                "UPDATE host_identity SET active=0 WHERE agent_id='a'",
                "UPDATE sys_user SET status=0 WHERE id=7")) {
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                assertThat(db.update(change)).isOne();
                service.requireExactReadScopesInCurrentTransaction(proofs);
            })).as(change).isInstanceOf(BusinessException.class);
        }
        db.update("DELETE FROM resource_ai_agent WHERE resource_id='a'");
        rejectBoth(proofs);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM resource_ai_agent", Integer.class)).isOne();
        db.update("UPDATE resource_ai_agent SET archived=true");
        assertThatThrownBy(this::capture).isInstanceOf(BusinessException.class);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM resource_ai_agent", Integer.class)).isOne();
    }

    private void rejectBoth(List<ResourceScope> proofs) {
        assertThatThrownBy(() -> service.revalidateReadScopes(proofs)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> service.requireExactReadScopesInCurrentTransaction(proofs)))
                .isInstanceOf(BusinessException.class);
    }

    @Test void databaseCollationDoesNotAuthorizeAlternateSpelling() {
        var proofs = capture();
        db.execute("ALTER TABLE host_identity ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        assertThat(db.queryForObject("SELECT agent_id FROM host_identity WHERE agent_id='A'", String.class)).isEqualTo("a");
        assertThatThrownBy(() -> service.resolveHosts(List.of("A", "z"), actor, "source"))
                .isInstanceOf(BusinessException.class);
        db.update("UPDATE resource_ai_agent SET resource_id='A' WHERE resource_id='a'");
        rejectBoth(proofs);
        db.update("UPDATE resource_ai_agent SET resource_id='a' WHERE resource_id='A'");
        db.update("UPDATE agent SET id='A' WHERE id='a'");
        rejectBoth(proofs);
        assertThatThrownBy(this::capture).isInstanceOf(BusinessException.class);
    }

    @Test void concurrentSelectionsShareEachCreatedBinding() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var competitors = tx.execute(status -> {
                db.queryForObject("SELECT generation FROM host_identity WHERE agent_id='a' FOR UPDATE", Long.class);
                var first = pool.submit(this::capture);
                var second = pool.submit(() -> service.resolveHosts(List.of("a", "z"), actor, "source"));
                await().pollInSameThread().atMost(5, TimeUnit.SECONDS).until(() -> db.queryForObject(
                        "SELECT COUNT(*) FROM information_schema.sessions WHERE blocker_id=SESSION_ID()", Integer.class) == 2);
                return List.of(first, second);
            });
            var first = competitors.get(0).get(10, TimeUnit.SECONDS);
            assertThat(competitors.get(1).get(10, TimeUnit.SECONDS)).isEqualTo(first);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM resource_ai_agent", Integer.class)).isEqualTo(2);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test void clusterMembershipChecksExistenceInBatchesAndRejectsSameMembersAfterRevisionChange() {
        db.update("INSERT INTO cluster(id,name,membership_revision) VALUES(9,'group',1)");
        db.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9,'z'),(9,'a')");
        db.update("""
                INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,
                                              display_name,template_key,archived,created_at)
                VALUES('group-binding','CLUSTER','9',0,'group','resource-cluster',false,CURRENT_TIMESTAMP)
                """);
        var cluster = new ResourceScope("group-binding", ResourceType.CLUSTER, "9", 0, 7L, "source",
                List.of(new ResourceScope.HostTarget("a", 300), new ResourceScope.HostTarget("z", 300)), 1);
        db.execute("SET QUERY_STATISTICS TRUE");
        assertThat(service.revalidateReadScopes(List.of(cluster))).containsExactly(cluster);
        assertThat(db.queryForObject("""
                SELECT SUM(execution_count) FROM information_schema.query_statistics
                WHERE LOWER(sql_statement) LIKE '% from agent where %' AND LOWER(sql_statement) NOT LIKE '%query_statistics%'
                """, Long.class)).isOne();
        db.update("UPDATE cluster SET membership_revision=3 WHERE id=9");
        rejectBoth(List.of(cluster));
    }

    @Test void onlyLedgerLocksScalePerHostAndProjectionBatchesStartAtFiveHundredAndOne() {
        var ids = IntStream.range(0, 501).mapToObj(i -> "id-" + i).sorted().toList();
        hosts(ids);
        db.execute("SET QUERY_STATISTICS TRUE");
        for (int n : List.of(2, 100, 500, 501)) {
            var selection = ids.subList(0, n);
            int batches = n == 501 ? 2 : 1;
            long before = reads();
            var scopes = service.resolveHosts(selection, actor, null);
            assertThat(scopes).extracting(ResourceScope::resourceId).containsExactlyElementsOf(selection);
            assertThat(reads() - before).as("capture %s", n).isEqualTo(n + batches + 1);
            before = reads();
            assertThat(service.revalidateReadScopes(scopes)).isEqualTo(scopes);
            assertThat(reads() - before).as("fresh %s", n).isEqualTo(n + batches + 2);
            before = reads();
            tx.executeWithoutResult(status -> assertThat(service.requireExactReadScopesInCurrentTransaction(scopes))
                    .isEqualTo(scopes));
            assertThat(reads() - before).as("joined %s", n).isEqualTo(n + batches + 2);
        }
    }

    private long reads() {
        return db.queryForObject("""
                SELECT COALESCE(SUM(execution_count),0) FROM information_schema.query_statistics
                WHERE LOWER(TRIM(sql_statement)) LIKE 'select %' AND LOWER(sql_statement) NOT LIKE '%query_statistics%'
                """, Long.class);
    }

    @Test void mandatoryChecksReenterAndSeeOwnWritesWhileFreshChecksSuspendCaller() {
        var proofs = capture();
        assertThatThrownBy(() -> service.requireExactReadScopesInCurrentTransaction(proofs))
                .isInstanceOf(IllegalTransactionStateException.class);
        tx.executeWithoutResult(status -> {
            db.queryForObject("SELECT generation FROM host_identity WHERE agent_id='a' FOR UPDATE", Long.class);
            assertThat(service.requireExactReadScopesInCurrentTransaction(proofs)).isEqualTo(proofs);
            assertThat(service.requireExactReadScopesInCurrentTransaction(proofs)).isEqualTo(proofs);
        });
        for (boolean readOnly : List.of(true, false)) {
            var invalid = new TransactionTemplate(manager);
            invalid.setIsolationLevel(readOnly ? TransactionDefinition.ISOLATION_READ_COMMITTED
                    : TransactionDefinition.ISOLATION_REPEATABLE_READ);
            invalid.setReadOnly(readOnly);
            assertThatThrownBy(() -> invalid.executeWithoutResult(status ->
                    service.requireExactReadScopesInCurrentTransaction(proofs))).isInstanceOf(BusinessException.class);
        }
        tx.executeWithoutResult(status -> {
            db.update("UPDATE resource_ai_agent SET archived=true WHERE resource_id='a'");
            assertThat(service.revalidateReadScopes(proofs)).isEqualTo(proofs);
            assertThatThrownBy(() -> service.requireExactReadScopesInCurrentTransaction(proofs))
                    .isInstanceOf(BusinessException.class);
            assertThat(status.isRollbackOnly()).isTrue();
            status.setRollbackOnly();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPDATE sys_user SET status=0 WHERE id=7",
            "UPDATE host_identity SET generation=301 WHERE agent_id='z'",
            "UPDATE agent_definitions SET enabled=false WHERE name='resource-host'",
            "UPDATE resource_ai_agent SET archived=true WHERE resource_id='a'"})
    void postLockReadsSeeChangesCommittedWhileWaiting(String change) throws Exception {
        var proofs = new ArrayList<>(capture());
        java.util.Collections.reverse(proofs);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var result = tx.execute(status -> {
                db.queryForObject("SELECT generation FROM host_identity WHERE agent_id='z' FOR UPDATE", Long.class);
                var reader = pool.submit(() -> service.revalidateReadScopes(proofs));
                await().pollInSameThread().atMost(5, TimeUnit.SECONDS).until(() -> db.queryForObject(
                        "SELECT COUNT(*) FROM information_schema.sessions WHERE blocker_id=SESSION_ID()", Integer.class) == 1);
                assertThat(db.queryForList("SELECT agent_id FROM host_identity WHERE agent_id='a' FOR UPDATE SKIP LOCKED",
                        String.class)).isEmpty();
                assertThat(db.update(change)).isOne();
                return reader;
            });
            assertThatThrownBy(() -> result.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class);
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }
}
