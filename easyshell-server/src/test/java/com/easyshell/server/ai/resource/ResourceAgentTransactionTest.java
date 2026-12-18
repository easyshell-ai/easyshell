package com.easyshell.server.ai.resource;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.persistence.EntityManagerFactory;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Uses a real JPA persistence context and transaction manager; no transaction annotations/proxy assumptions. */
class ResourceAgentTransactionTest {
    @Test void currentScopeApisRequireExistingWritableReadCommittedTransaction() {
        try (var f = new Fixture()) {
            var frozen = f.service.resolveOrCreate(ResourceType.HOST, "h", f.auth, "test").scope().orElseThrow();
            assertThat(f.service.resolveHosts(List.of("h"), f.auth, "test")).containsExactly(frozen);
            assertThat(f.service.revalidateReadScopes(List.of(frozen))).containsExactly(frozen);
            assertThatThrownBy(() -> f.service.requireExactReadScopeInCurrentTransaction(frozen))
                    .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
            assertThatThrownBy(() -> f.service.resolveCurrentReadScopeInCurrentTransaction(frozen.resourceAgentId(), 1L, "test"))
                    .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
            for (boolean readOnly : List.of(false, true)) {
                var tx = new TransactionTemplate(f.transactions);
                tx.setIsolationLevel(readOnly ? TransactionDefinition.ISOLATION_READ_COMMITTED : TransactionDefinition.ISOLATION_REPEATABLE_READ);
                tx.setReadOnly(readOnly);
                assertThatThrownBy(() -> tx.execute(status -> f.service.withCurrentScopeInCurrentTransaction(frozen,
                        scope -> { throw new AssertionError("Callback must not run"); }))).isInstanceOf(BusinessException.class);
            }
            var tx = currentTx(f);
            tx.executeWithoutResult(status -> {
                assertThat(f.service.resolveCurrentReadScopeInCurrentTransaction(frozen.resourceAgentId(), 1L, "test")).isEqualTo(frozen);
                assertThat(f.service.requireExactReadScopeInCurrentTransaction(frozen)).isEqualTo(frozen);
                assertThat(f.service.requireExactReadScopesInCurrentTransaction(List.of(frozen))).containsExactly(frozen);
                ResourceScope actual = f.service.withCurrentScopeInCurrentTransaction(frozen, scope -> scope);
                assertThat(actual).isEqualTo(frozen);
            });
        }
    }

    @Test void currentProjectionsBypassCachedUserResourceAndTemplateWithoutOverwritingPendingChanges() {
        for (String changed : List.of("user", "resource", "template")) {
            try (var f = new Fixture()) {
                var frozen = f.service.resolveOrCreate(ResourceType.HOST, "h", f.auth, null).scope().orElseThrow();
                currentTx(f).executeWithoutResult(status -> {
                    var em = SharedEntityManagerCreator.createSharedEntityManager(f.factory);
                    var user = em.find(User.class, 1L);
                    var resource = f.resources.findById(frozen.resourceAgentId()).orElseThrow();
                    var template = em.createQuery("select d from AgentDefinition d where d.name=:name", AgentDefinition.class)
                            .setParameter("name", ResourceAgentService.HOST_TEMPLATE_KEY).getSingleResult();
                    template.setDescription("caller pending change");
                    var writer = currentTx(f);
                    writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    writer.executeWithoutResult(inner -> {
                        switch (changed) {
                            case "user" -> f.jdbc.update("UPDATE sys_user SET status=0 WHERE id=1");
                            case "resource" -> f.jdbc.update("UPDATE resource_ai_agent SET archived=true WHERE id=?", frozen.resourceAgentId());
                            case "template" -> f.jdbc.update("UPDATE agent_definitions SET enabled=false WHERE name=?", template.getName());
                        }
                    });
                    assertThat(user.getStatus()).isOne();
                    assertThat(resource.isArchived()).isFalse();
                    assertThat(template.getEnabled()).isTrue();
                    assertThatThrownBy(() -> f.service.requireExactReadScopeInCurrentTransaction(frozen)).isInstanceOf(BusinessException.class);
                    assertThat(template.getDescription()).isEqualTo("caller pending change");
                    assertThat(em.contains(template)).isTrue();
                    assertThat(f.jdbc.queryForObject("SELECT description FROM agent_definitions WHERE name=?", String.class, template.getName())).isNull();
                    status.setRollbackOnly();
                });
            }
        }
    }

    @Test void currentScopeCallbackReentersSameConnectionAndHoldsLedgerUntilCallerCommit() throws Exception {
        try (var f = new Fixture()) {
            var frozen = f.service.resolveOrCreate(ResourceType.HOST, "h", f.auth, null).scope().orElseThrow();
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var attempted = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var capture = pool.submit(() -> currentTx(f).execute(status ->
                        f.service.withCurrentScopeInCurrentTransaction(frozen, scope -> {
                            assertThat(f.service.requireExactReadScopeInCurrentTransaction(scope)).isEqualTo(scope);
                            f.jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('capture',1,'capture',0)");
                            entered.countDown(); await(release); return scope;
                        })));
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                var retiring = pool.submit(() -> currentTx(f).execute(status -> {
                    attempted.countDown();
                    f.jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='h' FOR UPDATE", Long.class);
                    return f.jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_session WHERE id='capture'", Integer.class);
                }));
                assertThat(attempted.await(10, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> retiring.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
                release.countDown();
                assertThat(capture.get(15, TimeUnit.SECONDS)).isEqualTo(frozen);
                assertThat(retiring.get(15, TimeUnit.SECONDS)).isOne();
            } finally { release.countDown(); pool.shutdownNow(); assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue(); }
        }
    }

    private static TransactionTemplate currentTx(Fixture fixture) {
        var tx = new TransactionTemplate(fixture.transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return tx;
    }

    @Test void currentScopeCallbackFailureRollsBackCallerWritesAndNeverArchivesIdentity() {
        try (var f = new Fixture()) {
            var frozen = f.service.resolveOrCreate(ResourceType.HOST, "h", f.auth, null).scope().orElseThrow();
            assertThatThrownBy(() -> currentTx(f).execute(status ->
                    f.service.withCurrentScopeInCurrentTransaction(frozen, scope -> {
                        f.jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('rolled-back-capture',1,'capture',0)");
                        throw new IllegalStateException("Synthetic capture failure");
                    }))).isInstanceOf(IllegalStateException.class);
            assertThat(f.jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_session WHERE id='rolled-back-capture'", Integer.class)).isZero();
            assertThat(f.jdbc.queryForObject("SELECT archived FROM resource_ai_agent WHERE id=?", Boolean.class, frozen.resourceAgentId())).isFalse();
        }
    }
    @Test void bindingLockCoversSessionInsertAndCommitBeforeRetirement() throws Exception {
        try (var fixture = new Fixture()) {
            var identity = fixture.service.resolveOrCreate(ResourceType.HOST, "h", fixture.auth, null);
            var entered = new CountDownLatch(1);
            var retiring = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var binding = pool.submit(() -> fixture.service.withCurrentResource(identity.id(), fixture.auth, null, view -> {
                    fixture.jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) VALUES('bound',1,'test',0,?)", view.id());
                    entered.countDown();
                    await(release);
                    return view.id();
                }));
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                var retirement = pool.submit(() -> new TransactionTemplate(fixture.transactions).execute(status -> {
                    retiring.countDown();
                    fixture.jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='h' FOR UPDATE", Long.class);
                    var bound = fixture.jdbc.queryForObject("SELECT resource_agent_id FROM ai_chat_session WHERE id='bound'", String.class);
                    fixture.jdbc.update("UPDATE host_identity SET active=false WHERE agent_id='h'");
                    return bound;
                }));
                assertThat(retiring.await(10, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> retirement.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(java.util.concurrent.TimeoutException.class);
                release.countDown();
                assertThat(binding.get(15, TimeUnit.SECONDS)).isEqualTo(identity.id());
                assertThat(retirement.get(15, TimeUnit.SECONDS)).isEqualTo(identity.id());
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }

    @Test void bindingCallbackFailureRollsBackSessionInsert() {
        try (var fixture = new Fixture()) {
            var identity = fixture.service.resolveOrCreate(ResourceType.HOST, "h", fixture.auth, null);
            assertThatThrownBy(() -> fixture.service.withCurrentResource(identity.id(), fixture.auth, null, view -> {
                fixture.jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) VALUES('failed',1,'test',0,?)", view.id());
                throw new IllegalStateException("synthetic save failure");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(fixture.jdbc.queryForObject("SELECT count(*) FROM ai_chat_session WHERE id='failed'", Integer.class)).isZero();
        }
    }

    @Test void failedJpaProbeTransactionCannotRollBackCompletedHistoricalReadOrCaller() {
        try (var fixture = new Fixture()) {
            var identity = fixture.service.resolveOrCreate(ResourceType.HOST, "h", fixture.auth, null);
            when(fixture.hosts.existsById("h")).thenAnswer(invocation -> {
                var participating = fixture.transactions.getTransaction(new org.springframework.transaction.support.DefaultTransactionDefinition());
                fixture.transactions.rollback(participating);
                throw new org.springframework.dao.DataAccessResourceFailureException("synthetic probe failure");
            });
            new TransactionTemplate(fixture.transactions).executeWithoutResult(status -> {
                var history = fixture.service.read(identity.id(), fixture.auth, null);
                assertThat(history.qualification().historyReadable()).isTrue();
                assertThat(history.qualification().reason()).isEqualTo(ResourceQualification.Reason.RESOURCE_LOOKUP_FAILED);
                assertThat(history.scope()).isEmpty();
                assertThat(status.isRollbackOnly()).isFalse();
            });
        }
    }

    @Test void freshRevalidationDoesNotReuseCallerJpaIdentityOrRepeatableReadSnapshot() {
        try (var fixture = new Fixture()) {
            var expected = fixture.service.resolveOrCreate(ResourceType.HOST, "h", fixture.auth, null).scope().orElseThrow();
            var outer = new TransactionTemplate(fixture.transactions);
            outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            outer.executeWithoutResult(status -> {
                var cached = fixture.resources.findById(expected.resourceAgentId()).orElseThrow();
                assertThat(cached.isArchived()).isFalse();
                assertThat(fixture.service.revalidateReadScope(expected)).isEqualTo(expected);
                var writer = new TransactionTemplate(fixture.transactions);
                writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                writer.executeWithoutResult(inner -> fixture.jdbc.update("UPDATE resource_ai_agent SET archived=true WHERE id=?", expected.resourceAgentId()));
                assertThat(fixture.resources.findById(expected.resourceAgentId()).orElseThrow()).isSameAs(cached);
                assertThat(cached.isArchived()).isFalse();
                assertThatThrownBy(() -> fixture.service.revalidateReadScope(expected)).isInstanceOf(BusinessException.class);
                assertThat(status.isRollbackOnly()).isFalse();
            });
        }
    }

    @Test void resolverWaitingAfterActorReadSeesCommittedWinner() throws Exception {
        try (var fixture = new Fixture()) {
            var lockHeld = new CountDownLatch(1);
            var actorRead = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var first = pool.submit(() -> new TransactionTemplate(fixture.transactions).execute(status -> {
                    fixture.jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='h' FOR UPDATE", Long.class);
                    lockHeld.countDown();
                    await(release);
                    return fixture.resources.saveAndFlush(new ResourceAgent(ResourceType.HOST, "h", 1, "host", ResourceAgentService.HOST_TEMPLATE_KEY)).getId();
                }));
                assertThat(lockHeld.await(10, TimeUnit.SECONDS)).isTrue();
                when(fixture.accounts.findById(1L)).thenAnswer(invocation -> {
                    // An ordinary DB read before waiting for the resource's serialization lock.
                    fixture.jdbc.queryForObject("SELECT count(*) FROM resource_ai_agent", Long.class);
                    actorRead.countDown();
                    return Optional.of(fixture.user);
                });
                var second = pool.submit(() -> fixture.service.resolveOrCreate(ResourceType.HOST, "h", fixture.auth, null));
                assertThat(actorRead.await(10, TimeUnit.SECONDS)).isTrue();
                release.countDown();
                assertThat(second.get(15, TimeUnit.SECONDS).id()).isEqualTo(first.get(15, TimeUnit.SECONDS));
                assertThat(fixture.jdbc.queryForObject("SELECT count(*) FROM resource_ai_agent", Integer.class)).isOne();
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("synthetic test timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new IllegalStateException(e);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final JdbcTemplate jdbc;
        final EntityManagerFactory factory;
        final JpaTransactionManager transactions;
        final ResourceAgentRepository resources;
        final UserRepository accounts = mock(UserRepository.class);
        final AgentRepository hosts = mock(AgentRepository.class);
        final User user = new User();
        final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(1L, null, List.of());
        final ResourceAgentService service;

        Fixture() {
            var source = new DriverManagerDataSource(
                    TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
            jdbc = new JdbcTemplate(source);
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('h',1,true)");
            jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(1,'resource-current-test','not-a-login','USER',1)");
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('h','host','192.0.2.1',1)");
            jdbc.update("INSERT INTO agent_definitions(name,mode,permissions,system_prompt,max_iterations,enabled) VALUES(?,'primary','[]','test',1,true)", ResourceAgentService.HOST_TEMPLATE_KEY);
            var bean = new LocalContainerEntityManagerFactoryBean();
            bean.setDataSource(source);
            bean.setPackagesToScan("com.easyshell.server.ai.resource", "com.easyshell.server.model.entity", "com.easyshell.server.ai.agent");
            bean.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            bean.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none",
                    "hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
            bean.afterPropertiesSet();
            factory = bean.getObject();
            transactions = new JpaTransactionManager(factory);
            resources = new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(factory))
                    .getRepository(ResourceAgentRepository.class);
            user.setId(1L); user.setStatus(1);
            when(accounts.findById(1L)).thenReturn(Optional.of(user));
            var host = new Agent(); host.setId("h"); host.setHostname("host");
            when(hosts.findById("h")).thenReturn(Optional.of(host));
            when(hosts.existsById("h")).thenReturn(true);
            var templates = mock(AgentDefinitionRepository.class);
            when(templates.findByNameAndEnabledTrue(ResourceAgentService.HOST_TEMPLATE_KEY)).thenReturn(Optional.of(new AgentDefinition()));
            service = new ResourceAgentService(resources, new LiteUserAccess(accounts), hosts, mock(ClusterRepository.class),
                    templates, jdbc, transactions, false,
                    new com.easyshell.server.service.ClusterMembershipService(jdbc));
        }

        @Override public void close() {
            factory.close();
            jdbc.execute("SHUTDOWN");
        }
    }
}
