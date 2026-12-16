package com.easyshell.server.ai.resource;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.AgentHeartbeatRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.MetricSnapshot;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.*;
import com.easyshell.server.service.*;
import com.easyshell.server.service.impl.AgentServiceImpl;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.flywaydb.core.Flyway;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Opt-in real MySQL proof. One fresh guarded schema per CLASS, never per scenario.
 * No cleanup/repair: consumed tokens, challenges, buckets and retired identities remain evidence.
 * Barriers control scheduling only; every ledger lock and transaction is real InnoDB/JDBC.
 */
@EnabledIfEnvironmentVariable(named = "EASYSHELL_RESOURCE_MYSQL_URL", matches = "(?s).+")
class AgentIdentityConcurrencyMySqlTest {
    @Test void enrollmentReplaySharedBudgetsAndPostFilterRetirementAreAtomic() throws Exception {
        var source = new GuardedResourceMySqlDataSource();
        try (var connection = source.getConnection()) { source.requireGuardOnly(connection); }
        var flyway = Flyway.configure().dataSource(source).baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).load();
        assertEquals(117, flyway.migrate().migrationsExecuted);
        flyway.validate();
        assertEquals("1.2.118", flyway.info().current().getVersion().getVersion());
        assertEquals(0, flyway.info().pending().length);
        var jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        var tx = new TransactionTemplate(manager);

        // Real repositories for heartbeat: a rejected request must not update the host or insert metrics.
        var configuration = new Configuration().addAnnotatedClass(Agent.class).addAnnotatedClass(MetricSnapshot.class);
        configuration.getProperties().put("hibernate.connection.datasource", source);
        configuration.setProperty("hibernate.hbm2ddl.auto", "none");
        configuration.setProperty("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD");
        try (SessionFactory factory = configuration.buildSessionFactory()) {
            var jpaManager = new JpaTransactionManager(factory);
            jpaManager.setJpaDialect(new HibernateJpaDialect());
            jpaManager.setDataSource(source);
            var heartbeatTx = new TransactionTemplate(jpaManager);
            var repositories = new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(factory));
            var agents = repositories.getRepository(AgentRepository.class);
            var metrics = repositories.getRepository(MetricSnapshotRepository.class);
            var identities = new HostIdentityService(jdbc, agents);
            var tokens = new AgentEnrollmentTokenService(new AgentEnrollmentTokenRepository(jdbc));
            var keys = new AgentBoundKeyService(jdbc, tokens);

            for (String id : List.of("identity-consume", "identity-proof", "heartbeat-retired", "heartbeat-rebuilt")) {
                tx.executeWithoutResult(status -> identities.activate(identities.lock(id)));
                jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,?,0)", id, id, "192.0.2.17");
            }
            enrollmentConsumedOnce(jdbc, tx, identities, tokens);
            bindingAndProofConsumedOnce(jdbc, tx, identities, tokens, keys);
            sharedRateLimit(jdbc, source);
            var jwt = new JwtUtils();
            String secret = "synthetic-mysql-identity-proof-jwt-secret-0123456789abcdef";
            ReflectionTestUtils.setField(jwt, "jwtSecret", secret);
            var validator = new AgentCredentialGenerationValidator(jwt, jdbc);
            var configs = mock(SystemConfigService.class);
            var gate = new AgentCredentialGate(identities, validator, configs);
            var service = new AgentServiceImpl(agents, metrics, identities, validator, gate, mock(com.easyshell.server.service.AuditLogService.class), mock(com.easyshell.server.service.AgentRuntimeService.class));
            for (boolean rebuild : List.of(false, true)) {
                postFilterHeartbeatRejected(jdbc, tx, heartbeatTx, identities, service, jwt, validator, secret, rebuild);
            }
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM metric_snapshot", Integer.class));
            assertEquals(0, flyway.migrate().migrationsExecuted);
            flyway.validate();
        }
    }

    private static void enrollmentConsumedOnce(JdbcTemplate jdbc, TransactionTemplate tx,
            HostIdentityService identities, AgentEnrollmentTokenService tokens) throws Exception {
        String id = "identity-consume";
        String token = tx.execute(status -> {
            var identity = identities.lock(id);
            return tokens.issue(id, identity.generation(), 42, Instant.now().plusSeconds(300));
        });
        List<Boolean> results = raceTransactions(jdbc, tx, 8, () -> {
            var identity = identities.lock(id);
            return tokens.consume(token, id, identity.generation());
        });
        assertEquals(1L, results.stream().filter(Boolean.TRUE::equals).count());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_enrollment_token WHERE agent_id=? AND consumed_at IS NOT NULL",
                Integer.class, id));
        assertEquals(Boolean.FALSE, tx.execute(status -> {
            identities.lock(id);
            return tokens.consume(token, id, 1);
        }));
    }

    private static void bindingAndProofConsumedOnce(JdbcTemplate jdbc, TransactionTemplate tx,
            HostIdentityService identities, AgentEnrollmentTokenService tokens, AgentBoundKeyService keys) throws Exception {
        String id = "identity-proof";
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] publicKey = pair.getPublic().getEncoded();
        String token = tx.execute(status -> {
            identities.lock(id);
            return tokens.issue(id, 1, 42, Instant.now().plusSeconds(300));
        });
        byte[] binding = sign(pair.getPrivate(), AgentBoundKeyService.bindingSigningInput(id, 1, token, publicKey));
        var bindings = raceTransactions(jdbc, tx, 8, () -> keys.bind(id, 1, token, publicKey, binding));
        assertEquals(1L, bindings.stream().filter(Boolean.TRUE::equals).count());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bound_key WHERE agent_id=?", Integer.class, id));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_enrollment_token WHERE agent_id=? AND consumed_at IS NOT NULL",
                Integer.class, id));
        String challenge = tx.execute(status -> keys.challenge(id, 1, Instant.now().plusSeconds(300)));
        byte[] proof = sign(pair.getPrivate(), AgentBoundKeyService.signingInput(id, 1, challenge));
        byte[] invalid = proof.clone();
        invalid[0] ^= 1;
        assertEquals(Boolean.FALSE, tx.execute(status -> keys.verify(id, 1, challenge, invalid)));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM agent_key_challenge WHERE agent_id=? AND consumed_at IS NOT NULL",
                Integer.class, id));
        var proofs = raceTransactions(jdbc, tx, 8, () -> keys.verify(id, 1, challenge, proof));
        assertEquals(1L, proofs.stream().filter(Boolean.TRUE::equals).count());
        assertEquals(Boolean.FALSE, tx.execute(status -> keys.verify(id, 1, challenge, proof)));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_key_challenge WHERE agent_id=?", Integer.class, id));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_key_challenge WHERE agent_id=? AND consumed_at IS NOT NULL",
                Integer.class, id));
    }

    private static void sharedRateLimit(JdbcTemplate jdbc, GuardedResourceMySqlDataSource source) throws Exception {
        // Separate service/manager instances share only MySQL, not an in-memory limiter.
        var first = new AgentIdentityRateLimit(jdbc, new DataSourceTransactionManager(source));
        var second = new AgentIdentityRateLimit(new JdbcTemplate(source), new DataSourceTransactionManager(source));
        var ready = new CountDownLatch(36);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(36);
        long windowStart = System.nanoTime();
        try {
            var futures = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 36; i++) {
                var limiter = i % 2 == 0 ? first : second;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    await(start);
                    try { limiter.acquire("shared-proof-agent", "192.0.2.31"); return true; }
                    catch (BusinessException denied) { assertEquals(429, denied.getCode()); return false; }
                }));
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS));
            start.countDown();
            int accepted = 0;
            for (var future : futures) if (future.get(30, TimeUnit.SECONDS)) accepted++;
            assertTrue(System.nanoTime() - windowStart < TimeUnit.SECONDS.toNanos(55), "Proof must stay within one DB window");
            assertEquals(30, accepted);
            int agentBucket = 65 + Math.floorMod(Objects.hashCode("shared-proof-agent"), 64);
            int peerBucket = 1 + Math.floorMod(Objects.hashCode("192.0.2.31"), 64);
            assertEquals(31, jdbc.queryForObject("SELECT attempts FROM agent_identity_rate_limit WHERE bucket_id=?", Integer.class, agentBucket));
            assertEquals(36, jdbc.queryForObject("SELECT attempts FROM agent_identity_rate_limit WHERE bucket_id=?", Integer.class, peerBucket));
            assertEquals(36, jdbc.queryForObject("SELECT attempts FROM agent_identity_rate_limit WHERE bucket_id=0", Integer.class));
            assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM agent_identity_rate_limit", Integer.class));
        } finally { start.countDown(); pool.shutdownNow(); }
    }

    private static void postFilterHeartbeatRejected(JdbcTemplate jdbc, TransactionTemplate tx, TransactionTemplate heartbeatTx,
            HostIdentityService identities, AgentServiceImpl service, JwtUtils jwt,
            AgentCredentialGenerationValidator validator, String secret, boolean rebuild) throws Exception {
        String id = rebuild ? "heartbeat-rebuilt" : "heartbeat-retired";
        String token = Jwts.builder().subject(id).claim("type", "bound-agent").claim("host_generation", 1L)
                .expiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8))).compact();
        var filtered = new CountDownLatch(1);
        var changed = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        var request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + token);
        try {
            var heartbeat = pool.submit(() -> {
                try {
                    new JwtAuthenticationFilter(jwt, mock(UserSessionAccess.class), validator).doFilter(request,
                            new MockHttpServletResponse(), (req, res) -> {
                                var credential = AgentCredentialContext.require(SecurityContextHolder.getContext().getAuthentication());
                                assertEquals(1L, credential.expectedGeneration());
                                filtered.countDown();
                                await(changed);
                                var body = new AgentHeartbeatRequest();
                                body.setAgentId(id);
                                body.setCpuUsage(99.0);
                                var denied = assertThrows(BusinessException.class, () -> heartbeatTx.executeWithoutResult(status ->
                                        service.heartbeat(body, "192.0.2.99", credential)));
                                assertEquals(401, denied.getCode());
                            });
                    return true;
                } finally { SecurityContextHolder.clearContext(); }
            });
            assertTrue(filtered.await(15, TimeUnit.SECONDS), "Real filter must authenticate before identity changes");
            tx.executeWithoutResult(status -> {
                var locked = identities.lock(id);
                identities.retire(locked);
                if (rebuild) identities.activate(identities.lock(id));
            });
            changed.countDown();
            assertTrue(heartbeat.get(20, TimeUnit.SECONDS));
            assertEquals(rebuild ? 2L : 1L, jdbc.queryForObject("SELECT generation FROM host_identity WHERE agent_id=?", Long.class, id));
            assertEquals(rebuild, jdbc.queryForObject("SELECT active FROM host_identity WHERE agent_id=?", Boolean.class, id));
            assertEquals(0, jdbc.queryForObject("SELECT status FROM agent WHERE id=?", Integer.class, id));
            assertNull(jdbc.queryForObject("SELECT last_heartbeat FROM agent WHERE id=?", Object.class, id));
            assertNull(jdbc.queryForObject("SELECT connection_ip FROM agent WHERE id=?", String.class, id));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM metric_snapshot WHERE agent_id=?", Integer.class, id));
        } finally { changed.countDown(); pool.shutdownNow(); }
    }

    private static <T> List<T> raceTransactions(JdbcTemplate jdbc, TransactionTemplate tx, int count, Supplier<T> action) throws Exception {
        var barrier = new CyclicBarrier(count);
        Set<Long> connections = ConcurrentHashMap.newKeySet();
        var pool = Executors.newFixedThreadPool(count);
        try {
            var futures = new ArrayList<Future<T>>();
            for (int i = 0; i < count; i++) futures.add(pool.submit(() -> tx.execute(status -> {
                assertTrue(status.isNewTransaction());
                assertFalse(status.isCompleted());
                connections.add(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class));
                try { barrier.await(20, TimeUnit.SECONDS); }
                catch (Exception e) { throw new AssertionError("Independent transaction barrier failed", e); }
                return action.get();
            })));
            var results = new ArrayList<T>();
            for (var future : futures) results.add(future.get(30, TimeUnit.SECONDS));
            assertEquals(count, connections.size(), "Every contender must have an independent MySQL connection");
            return results;
        } finally { pool.shutdownNow(); }
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(20, TimeUnit.SECONDS), "Proof barrier timeout"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }

    private static byte[] sign(PrivateKey key, byte[] input) throws Exception {
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(key);
        signature.update(input);
        return signature.sign();
    }
}
