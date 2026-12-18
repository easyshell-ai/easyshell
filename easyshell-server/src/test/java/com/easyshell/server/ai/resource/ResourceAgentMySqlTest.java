package com.easyshell.server.ai.resource;

import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.ClusterMembershipService;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.*;
import org.springframework.dao.DataAccessException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * Opt-in, synthetic MySQL 8 proof. Missing URL skips the whole class; nothing creates Docker,
 * schemas or accounts. An operator must MANUALLY prepare a NEW guard-only schema for every run:
 * easyshell_lite_proof_<8..32 lowercase hex>, easyshell_proof_guard(nonce VARCHAR(64)), one
 * random 64-hex row, and easyshell_experience_proof_<lowercase alphanumeric> with direct grants
 * ONLY on that schema (migration DDL/DML, including RENAME fixture failure injection).
 * Never reuse an identity/dispatch proof schema or any demonstration business database.
 *
 * EASYSHELL_RESOURCE_MYSQL_URL must exactly match:
 * jdbc:mysql://127.0.0.1:<non-3306-port>/easyshell_lite_proof_<hex>?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC
 * USER selects that synthetic account; PASSWORD_FILE and NONCE_FILE select private files,
 * with PASSWORD/NONCE env fallbacks, all under EASYSHELL_RESOURCE_MYSQL_.
 * Default server isolation must be REPEATABLE READ. Service transactions must use READ COMMITTED.
 * No cleanup: retain the schema and test report even on failure. No business server is started.
 * After coordinating exclusive Gradle use, run from easyshell-server:
 * ./gradlew test --tests 'com.easyshell.server.ai.resource.ResourceAgentMySqlTest' --no-daemon --max-workers=1 --rerun-tasks
 */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_RESOURCE_MYSQL_URL", matches = "(?s).+")
class ResourceAgentMySqlTest {
    @Configuration
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = {ResourceAgentRepository.class, UserRepository.class, AgentDefinitionRepository.class},
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = {
                    ResourceAgentRepository.class, UserRepository.class, AgentRepository.class,
                    ClusterRepository.class, ClusterAgentRepository.class, AgentDefinitionRepository.class}))
    @Import({ResourceAgentService.class, LiteUserAccess.class, ClusterMembershipService.class})
    static class Config {
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource source) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(source);
            factory.setPackagesToScan("com.easyshell.server.model.entity", "com.easyshell.server.ai.resource", "com.easyshell.server.ai.agent");
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none", "hibernate.show_sql", "false",
                    "hibernate.dialect", "org.hibernate.dialect.MySQLDialect",
                    "hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
            return factory;
        }
        @Bean PlatformTransactionManager transactionManager(EntityManagerFactory factory) { return new JpaTransactionManager(factory); }
        @Bean JdbcTemplate jdbcTemplate(DataSource source) { return new JdbcTemplate(source); }
    }

    @Test void realServiceTransactionsOnFreshGuardedMySql() throws Exception {
        var source = new GuardedResourceMySqlDataSource();
        try (var guard = source.getConnection()) {
            source.requireGuardOnly(guard);
            try (var s = guard.createStatement(); var r = s.executeQuery("SELECT GET_LOCK('easyshell_resource_mysql_proof',0)")) {
                assertThat(r.next()).isTrue();
                assertThat(r.getInt(1)).as("Exclusive resource proof advisory lock").isOne();
            }
            var flyway = Flyway.configure().dataSource(source).locations("classpath:db/migration")
                    .baselineOnMigrate(true).baselineVersion("0").cleanDisabled(true).load();
            flyway.migrate();
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            try (var context = new AnnotationConfigApplicationContext()) {
                context.registerBean(DataSource.class, () -> source);
                context.register(Config.class);
                context.refresh();
                var jdbc = context.getBean(JdbcTemplate.class);
                var manager = context.getBean(PlatformTransactionManager.class);
                var service = context.getBean(ResourceAgentService.class);
                fixtures(jdbc);
                concurrentResolve(source, jdbc, service);
                clusterRevisionAbaAndLocking(jdbc, manager, service, context.getBean(ClusterMembershipService.class));
                memberAdditionSeesHostRegisteredAfterRepeatableReadSnapshot(jdbc, manager,
                        context.getBean(ClusterMembershipService.class));
                currentTransactionCaptureLocks(jdbc, manager, service, context.getBean(ClusterMembershipService.class));
                rejectsChangesBehindOuterRepeatableRead(jdbc, manager, service, context.getBean(UserRepository.class));
                repositoryFailurePreservesHistory(jdbc, manager, service, context.getBean(AgentDefinitionRepository.class));
            }
        }
    }

    private static void fixtures(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(9101,'synthetic-resource-a','not-a-login-password','USER',1),(9102,'synthetic-resource-b','not-a-login-password','USER',1)");
        for (String host : List.of("resource-proof-a", "resource-proof-b")) {
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,?,1)", host, host, "192.0.2.10");
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,7,true)", host);
        }
        jdbc.update("INSERT INTO cluster(id,name) VALUES(9101,'synthetic-resource-cluster')");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9101,'resource-proof-a')");
        for (String name : List.of(ResourceAgentService.HOST_TEMPLATE_KEY, ResourceAgentService.CLUSTER_TEMPLATE_KEY)) {
            jdbc.update("INSERT INTO agent_definitions(name,mode,permissions,system_prompt,max_iterations,enabled) VALUES(?,'primary','[]','Synthetic data only',1,true)", name);
        }
    }

    private static Authentication actor(long id) {
        return new UsernamePasswordAuthenticationToken(id, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    private static void concurrentResolve(GuardedResourceMySqlDataSource source, JdbcTemplate jdbc,
                                          ResourceAgentService service) throws Exception {
        var reachedLock = new CountDownLatch(2);
        var observed = new AtomicInteger();
        source.beforeLedgerLock = connection -> {
            try {
                assertThat(connection.getAutoCommit()).isFalse();
                assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
                observed.incrementAndGet();
                reachedLock.countDown();
            } catch (java.sql.SQLException e) { throw new IllegalStateException("Cannot inspect proof transaction", e); }
        };
        var pool = Executors.newFixedThreadPool(2);
        try (var blocker = source.getConnection()) {
            blocker.setAutoCommit(false);
            try (var s = blocker.createStatement(); var r = s.executeQuery(
                    "SELECT generation FROM host_identity WHERE agent_id='resource-proof-a' FOR UPDATE")) {
                assertThat(r.next()).isTrue();
            }
            Future<ResourceAgentResolution> first = pool.submit(() -> service.resolveOrCreate(ResourceType.HOST, "resource-proof-a", actor(9101), "synthetic"));
            Future<ResourceAgentResolution> second = pool.submit(() -> service.resolveOrCreate(ResourceType.HOST, "resource-proof-a", actor(9102), "synthetic"));
            try {
                assertThat(reachedLock.await(15, TimeUnit.SECONDS)).as("Both services read actor before contending on parent lock").isTrue();
            } finally { blocker.rollback(); }
            var a = first.get(20, TimeUnit.SECONDS);
            var b = second.get(20, TimeUnit.SECONDS);
            assertThat(a.id()).isEqualTo(b.id());
            assertThat(observed.get()).isGreaterThanOrEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM resource_ai_agent WHERE resource_type='HOST' AND resource_id='resource-proof-a' AND resource_generation=7", Integer.class)).isOne();
        } finally {
            source.beforeLedgerLock = connection -> {};
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static TransactionTemplate transaction(PlatformTransactionManager manager, int isolation) {
        var tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(isolation);
        tx.setTimeout(20);
        return tx;
    }

    private static void clusterRevisionAbaAndLocking(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                                    ResourceAgentService service, ClusterMembershipService members) throws Exception {
        var old = service.resolveOrCreate(ResourceType.CLUSTER, "9101", actor(9101), "synthetic").scope().orElseThrow();
        members.removeAgent(9101L, "resource-proof-a");
        members.addAgents(9101L, List.of("resource-proof-a"));
        var current = service.read(old.resourceAgentId(), actor(9101), "synthetic").scope().orElseThrow();
        assertThat(current.hosts()).isEqualTo(old.hosts());
        assertThat(current.membershipRevision()).isEqualTo(old.membershipRevision() + 2);
        rejected(service, old, 409);
        assertThat(service.revalidateReadScope(current)).isEqualTo(current);

        // A fresh qualification must wait behind an actual uncommitted membership mutation.
        var changed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var attempted = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var writer = pool.submit(() -> transaction(manager, TransactionDefinition.ISOLATION_READ_COMMITTED)
                    .executeWithoutResult(status -> {
                        members.removeAgent(9101L, "resource-proof-a");
                        changed.countDown();
                        awaitProof(release);
                    }));
            assertThat(changed.await(10, TimeUnit.SECONDS)).isTrue();
            var reader = pool.submit(() -> {
                attempted.countDown();
                return service.read(current.resourceAgentId(), actor(9101), "synthetic");
            });
            assertThat(attempted.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> reader.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            writer.get(20, TimeUnit.SECONDS);
            var after = reader.get(20, TimeUnit.SECONDS).scope().orElseThrow();
            assertThat(after.hosts()).isEmpty();
            assertThat(after.membershipRevision()).isEqualTo(current.membershipRevision() + 1);
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        members.addAgents(9101L, List.of("resource-proof-a"));

        // Existing caller snapshots cannot conceal an ABA with exactly the same final members.
        var frozen = service.read(current.resourceAgentId(), actor(9101), "synthetic").scope().orElseThrow();
        transaction(manager, TransactionDefinition.ISOLATION_REPEATABLE_READ).executeWithoutResult(status -> {
            assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=9101", Long.class))
                    .isEqualTo(frozen.membershipRevision());
            transaction(manager, TransactionDefinition.ISOLATION_READ_COMMITTED).executeWithoutResult(inner -> {
                members.removeAgent(9101L, "resource-proof-a");
                members.addAgents(9101L, List.of("resource-proof-a"));
            });
            assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=9101", Long.class))
                    .isEqualTo(frozen.membershipRevision());
            rejected(service, frozen, 409);
        });

        transaction(manager, TransactionDefinition.ISOLATION_REPEATABLE_READ).executeWithoutResult(status -> {
            assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id=9101", String.class))
                    .containsExactly("resource-proof-a");
            transaction(manager, TransactionDefinition.ISOLATION_READ_COMMITTED).executeWithoutResult(inner ->
                    members.addAgents(9101L, List.of("resource-proof-b")));
            assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id=9101", String.class))
                    .containsExactly("resource-proof-a");
            var snapshot = members.snapshot(9101L).orElseThrow();
            assertThat(snapshot.members()).extracting(com.easyshell.server.model.entity.ClusterAgent::getAgentId)
                    .containsExactly("resource-proof-a", "resource-proof-b");
            assertThat(snapshot.revision()).isGreaterThan(frozen.membershipRevision());
        });
        members.removeAgent(9101L, "resource-proof-b");
    }

    private static void awaitProof(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Proof latch timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); throw new IllegalStateException(e);
        }
    }

    private static void memberAdditionSeesHostRegisteredAfterRepeatableReadSnapshot(JdbcTemplate jdbc,
            PlatformTransactionManager manager, ClusterMembershipService members) {
        String host = "resource-proof-registered-after-snapshot";
        transaction(manager, TransactionDefinition.ISOLATION_REPEATABLE_READ).executeWithoutResult(status -> {
            assertThat(jdbc.queryForList("SELECT id FROM agent WHERE id=?", String.class, host)).isEmpty();
            long revision = jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id=9101", Long.class);
            transaction(manager, TransactionDefinition.ISOLATION_READ_COMMITTED).executeWithoutResult(registration -> {
                jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,true)", host);
                jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,?,1)", host, host, "192.0.2.11");
            });
            // Establish that an ordinary Agent existence lookup would still skip this committed host.
            assertThat(jdbc.queryForList("SELECT id FROM agent WHERE id=?", String.class, host)).isEmpty();
            members.addAgents(9101L, List.of(host));
            var snapshot = members.snapshot(9101L).orElseThrow();
            assertThat(snapshot.members()).extracting(com.easyshell.server.model.entity.ClusterAgent::getAgentId)
                    .contains(host);
            assertThat(snapshot.revision()).isEqualTo(revision + 1);
        });
        members.removeAgent(9101L, host);
    }

    private static void currentTransactionCaptureLocks(JdbcTemplate jdbc, PlatformTransactionManager manager,
            ResourceAgentService service, ClusterMembershipService members) throws Exception {
        var frozen = service.resolveOrCreate(ResourceType.CLUSTER, "9101", actor(9101), "capture").scope().orElseThrow();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var attempted = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var capture = pool.submit(() -> transaction(manager, TransactionDefinition.ISOLATION_READ_COMMITTED).execute(status -> {
                long connection = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
                return service.withCurrentScopeInCurrentTransaction(frozen, scope -> {
                    assertThat(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class)).isEqualTo(connection);
                    assertThat(service.requireExactReadScopeInCurrentTransaction(scope)).isEqualTo(frozen);
                    assertThat(service.resolveCurrentReadScopeInCurrentTransaction(scope.resourceAgentId(), 9101L, "capture")).isEqualTo(frozen);
                    jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) VALUES('same-tx-capture',9101,'Synthetic capture',0,?)", scope.resourceAgentId());
                    entered.countDown(); awaitProof(release); return scope;
                });
            }));
            assertThat(entered.await(15, TimeUnit.SECONDS)).isTrue();
            var mutation = pool.submit(() -> {
                attempted.countDown();
                members.removeAgent(9101L, "resource-proof-a");
                return jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_session WHERE id='same-tx-capture'", Integer.class);
            });
            assertThat(attempted.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> mutation.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            assertThat(capture.get(20, TimeUnit.SECONDS)).isEqualTo(frozen);
            assertThat(mutation.get(20, TimeUnit.SECONDS)).isOne();
        } finally {
            release.countDown(); pool.shutdownNow(); assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        members.addAgents(9101L, List.of("resource-proof-a"));
    }

    private static void rejectsChangesBehindOuterRepeatableRead(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                                               ResourceAgentService service, UserRepository users) {
        var scope = service.resolveOrCreate(ResourceType.CLUSTER, "9101", actor(9101), "synthetic").scope().orElseThrow();
        var outer = transaction(manager, TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var change = transaction(manager, TransactionDefinition.ISOLATION_READ_COMMITTED);
        outer.executeWithoutResult(status -> {
            // Establish an RR snapshot; each service invocation must suspend it.
            assertThat(service.revalidateReadScope(scope)).isEqualTo(scope);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_agent WHERE cluster_id=9101", Integer.class)).isOne();
            change.executeWithoutResult(inner -> jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(9101,'resource-proof-b')"));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_agent WHERE cluster_id=9101", Integer.class)).isOne();
            rejected(service, scope, 409);
        });
        change.executeWithoutResult(status -> jdbc.update("DELETE FROM cluster_agent WHERE cluster_id=9101 AND agent_id='resource-proof-b'"));
        outer.executeWithoutResult(status -> {
            assertThat(service.revalidateReadScope(scope)).isEqualTo(scope);
            assertThat(users.findById(9101L).orElseThrow().getStatus()).isOne();
            assertThat(jdbc.queryForObject("SELECT status FROM sys_user WHERE id=9101", Integer.class)).isOne();
            change.executeWithoutResult(inner -> jdbc.update("UPDATE sys_user SET status=0 WHERE id=9101"));
            assertThat(jdbc.queryForObject("SELECT status FROM sys_user WHERE id=9101", Integer.class)).isOne();
            assertThat(users.findById(9101L).orElseThrow().getStatus()).as("Caller persistence context remains stale").isOne();
            // The authenticated actor is now disabled, not anonymous.
            rejected(service, scope, 403);
        });
        change.executeWithoutResult(status -> jdbc.update("UPDATE sys_user SET status=1 WHERE id=9101"));
        outer.executeWithoutResult(status -> {
            assertThat(service.revalidateReadScope(scope)).isEqualTo(scope);
            assertThat(jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='resource-proof-a'", Long.class)).isEqualTo(7L);
            change.executeWithoutResult(inner -> jdbc.update("UPDATE host_identity SET generation=8 WHERE agent_id='resource-proof-a'"));
            assertThat(jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id='resource-proof-a'", Long.class)).isEqualTo(7L);
            rejected(service, scope, 409);
        });
        assertThat(jdbc.queryForObject("SELECT archived FROM resource_ai_agent WHERE id=?", Boolean.class, scope.resourceAgentId())).isFalse();
    }

    private static void rejected(ResourceAgentService service, ResourceScope scope, int code) {
        assertThatThrownBy(() -> service.revalidateReadScope(scope)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(code));
    }

    private static void repositoryFailurePreservesHistory(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                                         ResourceAgentService service, AgentDefinitionRepository templates) {
        var identity = service.resolveOrCreate(ResourceType.CLUSTER, "9101", actor(9101), "synthetic");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) VALUES('synthetic-resource-history',9101,'Preserved synthetic history',0,?)", identity.id());
        // Only this disposable schema is affected. A real repository SELECT now fails in MySQL.
        jdbc.execute("RENAME TABLE agent_definitions TO resource_proof_hidden_templates");
        try {
            transaction(manager, TransactionDefinition.ISOLATION_READ_COMMITTED).executeWithoutResult(status -> {
                assertThatThrownBy(() -> templates.findByNameAndEnabledTrue(ResourceAgentService.CLUSTER_TEMPLATE_KEY))
                        .isInstanceOf(DataAccessException.class);
                assertThat(status.isRollbackOnly()).as("Real JPA failure marks the participating transaction rollback-only").isTrue();
                status.setRollbackOnly();
            });
            var outer = transaction(manager, TransactionDefinition.ISOLATION_REPEATABLE_READ);
            outer.executeWithoutResult(status -> {
                var history = service.read(identity.id(), actor(9102), "synthetic");
                assertThat(history.id()).isEqualTo(identity.id());
                assertThat(history.qualification().historyReadable()).isTrue();
                assertThat(history.qualification().conversationAvailable()).isFalse();
                assertThat(history.qualification().executionAvailable()).isFalse();
                assertThat(history.qualification().reason()).isEqualTo(ResourceQualification.Reason.RESOURCE_LOOKUP_FAILED);
                assertThat(history.scope()).isEmpty();
                assertThat(status.isRollbackOnly()).as("Failed live probe must not poison caller or completed historical read").isFalse();
            });
            assertThat(jdbc.queryForObject("SELECT archived FROM resource_ai_agent WHERE id=?", Boolean.class, identity.id())).isFalse();
            assertThat(jdbc.queryForObject("SELECT resource_agent_id FROM ai_chat_session WHERE id='synthetic-resource-history'", String.class)).isEqualTo(identity.id());
        } finally {
            jdbc.execute("RENAME TABLE resource_proof_hidden_templates TO agent_definitions");
        }
    }
}
