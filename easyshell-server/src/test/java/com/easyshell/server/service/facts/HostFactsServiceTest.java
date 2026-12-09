package com.easyshell.server.service.facts;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "easyshell.host-facts.sweep-delay-ms=600000",
        "easyshell.cluster-rules.worker-delay-ms=600000",
        "spring.datasource.hikari.connection-init-sql=SET LOCK_TIMEOUT 20000",
        "spring.datasource.hikari.transaction-isolation=TRANSACTION_REPEATABLE_READ",
        "spring.jpa.hibernate.ddl-auto=none"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class HostFactsServiceTest {
    private static final long ACTOR = 8928L;
    private static final long OTHER_ACTOR = 8929L;
    private static final String CONNECTION = "facts-test-connection";
    private static final String OUTPUT_V1 = """
            EASYSHELL_HOST_FACTS|1
            OS|COMPLETE|OK|distributionId=ubuntu|versionId=24.04|arch=x86_64
            PACKAGES|COMPLETE|OK|mysqlServerInstalled=true|mysqlClientInstalled=false|mariadbServerInstalled=false|mysqlServerResidualConfig=false
            SERVICES|PARTIAL|SYSTEMD_QUERY_INCOMPLETE|mysqlUnitState=inactive
            CONTAINERS|UNSUPPORTED|DOCKER_UNAVAILABLE
            EASYSHELL_HOST_FACTS_END|1
            """;
    private static final String OUTPUT_V2 = """
            EASYSHELL_HOST_FACTS|2
            OS|COMPLETE|OK|distributionId=ubuntu|versionId=24.04|arch=x86_64
            PACKAGES|COMPLETE|OK|mysqlServerInstalled=true|mysqlClientInstalled=false|mariadbServerInstalled=false|mysqlServerResidualConfig=false
            SERVICES|COMPLETE|OK|mysqlServerRunning=true
            CONTAINERS|UNSUPPORTED|DOCKER_UNAVAILABLE
            EASYSHELL_HOST_FACTS_END|2
            """;
    private static final String OUTPUT = OUTPUT_V2.replace("FACTS|2", "FACTS|3")
            .replace("EASYSHELL_HOST_FACTS_END|2", """
                    CAPACITY|UNSUPPORTED|CAPACITY_UNAVAILABLE
                    EASYSHELL_HOST_FACTS_END|3""");
    private static final String CAPACITY_OUTPUT = OUTPUT.replace("CAPACITY|UNSUPPORTED|CAPACITY_UNAVAILABLE",
            "CAPACITY|COMPLETE|OK|cpuCores=8|ramBytes=8589934592|diskBytes=1099511627776");

    @Autowired HostFactsService service;
    @Autowired HostIdentityService identities;
    @Autowired JobSendLedger ledger;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @MockitoSpyBean HostFactsRepository facts;
    @MockitoBean AgentWebSocketHandler socket;
    @MockitoBean StringRedisTemplate redis;

    private final LinkedBlockingQueue<String> sentTasks = new LinkedBlockingQueue<>();
    private String host;

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
    }

    @BeforeEach
    void addAgent() {
        host = "facts-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO sys_user (id, username, password, role, status) VALUES
                    (?, 'facts-user', 'hash', 'USER', 1), (?, 'another-facts-user', 'hash', 'USER', 1)
                ON DUPLICATE KEY UPDATE status=1
                """, ACTOR, OTHER_ACTOR);
        jdbc.update("INSERT INTO agent (id, hostname, ip, status) VALUES (?,?,?,1)", host, host, "192.0.2.10");
        jdbc.update("INSERT INTO host_identity (agent_id, generation, active) VALUES (?,1,1)", host);
        when(socket.dispatchJobDetailed(eq(host), any(), eq(HostFactsProbe.SCRIPT_V3), eq(30), eq(1L), eq(false)))
                .thenAnswer(call -> {
                    Job job = call.getArgument(1);
                    var committedTasks = jdbc.queryForList("SELECT task_id FROM host_facts_run WHERE job_id=?",
                            String.class, job.getId());
                    sentTasks.add(committedTasks.size() == 1 ? committedTasks.get(0) : "missing run binding");
                    return AgentWebSocketHandler.DispatchResult.sent();
                });
    }

    @Test
    void capacityBatchCreatesV3AndIgnoresUnverifiedJobOutput() throws Exception {
        // A v2 run was dispatched before upgrade and is still safely readable.
        var old = start();
        jdbc.update("UPDATE task SET script_content=? WHERE id=?", HostFactsProbe.SCRIPT_V2, old.taskId());
        jdbc.update("UPDATE host_facts_run SET probe_version='2' WHERE id=?", old.runId());
        report(old, 0, OUTPUT_V2);
        service.collectReady();
        assertThat(service.readCurrentEvidence(Map.of(host, 1L)).get(host)).doesNotContainKey("CAPACITY");
        assertThat(service.readBatchProbe(host, 1, old.runId(), old.startedAt(), Instant.now().plusSeconds(30)).sections())
                .containsKey("OS").doesNotContainKey("CAPACITY");

        var queued = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var deadline = queued.plusSeconds(60);
        var probe = readCommitted().execute(state -> service.bindBatchProbe(host, 1, ACTOR, queued, deadline, () -> true, true));
        assertThat(probe.probeVersion()).isEqualTo("3");
        assertThat(sentTasks.poll(5, TimeUnit.SECONDS)).isEqualTo(probe.taskId());
        var run = service.read(host, ACTOR, probe.runId()).latestRun();
        jdbc.update("UPDATE job SET output=? WHERE id=?", CAPACITY_OUTPUT, job(run));
        service.collectReady();
        assertThat(service.readBatchProbe(host, 1, probe.runId(), queued, deadline).sections()).isEmpty();

        report(run, 0, CAPACITY_OUTPUT);
        assertThat(service.collectBatchProbe(host, 1, probe.runId(), queued, deadline))
                .isEqualTo(HostFactsService.BatchCollection.COLLECTED);
        var capacity = service.readBatchProbe(host, 1, probe.runId(), queued, deadline).sections().get("CAPACITY");
        assertThat(capacity.facts()).containsEntry("diskBytes", "1099511627776").containsEntry("cpuCores", "8")
                .containsEntry("ramBytes", "8589934592");
        assertThat(service.readCurrentEvidence(Map.of(host, 1L)).get(host)).containsEntry("CAPACITY", capacity);
        assertThat(service.read(host, ACTOR, probe.runId()).sections()).hasSize(4);
    }

    @Test
    void rollbackDiscardsTaskRunAndAfterCommitDispatch() throws Exception {
        var rolledBack = new TransactionTemplate(transactions).execute(state -> {
            var run = service.detect(host, ACTOR);
            state.setRollbackOnly();
            return run;
        });
        assertThat(jdbc.queryForList("SELECT id FROM task WHERE id=?", rolledBack.taskId())).isEmpty();
        assertThat(jdbc.queryForList("SELECT id FROM host_facts_run WHERE id=?", rolledBack.runId())).isEmpty();
        assertThat(sentTasks).isEmpty();
        assertThat(start().status()).isEqualTo("PENDING");
    }

    @Test
    void usesOnlyAuthenticatedLedgerOutputAndResolvesAnUnknownSend() throws Exception {
        var unverified = start();
        jdbc.update("UPDATE job SET status=2, exit_code=0, output=? WHERE id=?", OUTPUT, job(unverified));
        service.collectReady();
        assertThat(runStatus(unverified)).isEqualTo("PENDING");
        assertThat(section("OS").state()).isEqualTo("UNOBSERVED");

        var run = start();
        String job = openAttempt(run);
        ledger.unknown(job);
        assertThat(ledger.result(result(job, 0, OUTPUT), host, 1L, "different-connection")).isFalse();
        service.collectReady();
        assertThat(runStatus(run)).isEqualTo("UNKNOWN");

        assertThat(ledger.result(result(job, 0, OUTPUT), host, 1L, CONNECTION)).isTrue();
        jdbc.update("UPDATE job SET output=? WHERE id=?", OUTPUT.replace("ubuntu", "debian"), job);
        service.collectReady();
        assertThat(runStatus(run)).isEqualTo("COMPLETED");
        assertThat(section("OS").facts()).containsEntry("distributionId", "ubuntu");
        assertThat(section("SERVICES").facts()).containsEntry("mysqlServerRunning", "true");
        assertThat(section("SERVICES").observedAt()).isNotNull();
        assertThat(service.read(host, OTHER_ACTOR, null).latestRun()).isNull();
        assertThatThrownBy(() -> service.read(host, OTHER_ACTOR, run.runId())).isInstanceOf(BusinessException.class);
    }

    @Test
    void retiredGenerationAndAlteredInterpreterDoNotSupplyFacts() throws Exception {
        var wrongInterpreter = start();
        report(wrongInterpreter, 0, OUTPUT);
        jdbc.update("UPDATE task SET script_type='python' WHERE id=?", wrongInterpreter.taskId());
        service.collectReady();
        assertThat(runStatus(wrongInterpreter)).isEqualTo("FAILED");
        assertThat(section("OS").facts()).isEmpty();

        var obsolete = start();
        report(obsolete, 0, OUTPUT);
        new TransactionTemplate(transactions).executeWithoutResult(state -> identities.rotate(identities.lock(host)));
        service.collectReady();
        assertThat(service.readMany(Map.of(host, 1L))).isEmpty();
        assertThat(service.read(host, ACTOR, null).generation()).isEqualTo(2);
        assertThat(section("OS").facts()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT reason FROM host_facts_run WHERE id=?", String.class, obsolete.runId()))
                .isEqualTo("IDENTITY_CHANGED");
    }

    @Test
    void olderResultsCannotOverwriteNewerAttemptsOrReuseTheirEvidence() throws Exception {
        var complete = start();
        report(complete, 0, OUTPUT);
        service.collectReady();
        var historical = section("PACKAGES");

        var old = start();
        var newest = start();
        report(old, 0, OUTPUT.replace("mysqlServerInstalled=true", "mysqlServerInstalled=false")
                .replace("SERVICES|COMPLETE|OK|mysqlServerRunning=true",
                        "SERVICES|PARTIAL|MYSQL_PACKAGE_UNCONFIRMED"));
        service.collectReady();
        assertThat(runStatus(old)).isEqualTo("COMPLETED");
        assertThat(runStatus(newest)).isEqualTo("PENDING");
        var pending = section("PACKAGES");
        assertThat(pending.state()).isEqualTo("UNOBSERVED");
        assertThat(pending.observedAt()).isEqualTo(historical.observedAt());
        assertThat(pending.facts()).isEqualTo(historical.facts());

        report(newest, 0, OUTPUT.replace("EASYSHELL_HOST_FACTS_END|3", ""));
        service.collectReady();
        assertThat(runStatus(newest)).isEqualTo("FAILED");
        var failed = section("PACKAGES");
        assertThat(failed.reason()).isEqualTo("INVALID_PROBE_OUTPUT");
        assertThat(failed.facts()).containsEntry("mysqlServerInstalled", "true");
        service.collectReady();
        assertThat(section("PACKAGES")).isEqualTo(failed);
    }

    @Test
    void missingExitCodeFailsAndLateSuccessRemainsUnknown() throws Exception {
        var invalid = start();
        report(invalid, null, OUTPUT);
        service.collectReady();
        assertThat(runStatus(invalid)).isEqualTo("FAILED");
        assertThat(section("PACKAGES").facts()).isEmpty();

        var late = start();
        String job = openAttempt(late);
        ledger.unknown(job);
        service.collectReady();
        assertThat(service.read(host, ACTOR, late.runId()).latestRun().reason()).isEqualTo("OUTCOME_UNKNOWN");
        assertThat(facts.readyRuns(LocalDateTime.now(), 32)).noneMatch(run -> run.id() == late.runId());
        LocalDateTime past = LocalDateTime.now().minusMinutes(3);
        jdbc.update("UPDATE host_facts_run SET started_at=?, deadline_at=? WHERE id=?",
                past, past.plusMinutes(2), late.runId());
        service.collectReady();
        assertThat(runStatus(late)).isEqualTo("UNKNOWN");
        assertThat(service.read(host, ACTOR, late.runId()).latestRun().reason()).isEqualTo("DEADLINE_EXPIRED");
        assertThat(section("PACKAGES").reason()).isEqualTo("DEADLINE_EXPIRED");
        assertThat(facts.readyRuns(LocalDateTime.now(), 32)).noneMatch(run -> run.id() == late.runId());

        assertThat(ledger.result(result(job, 0, OUTPUT), host, 1L, CONNECTION)).isTrue();
        assertThat(facts.readyRuns(LocalDateTime.now(), 32)).noneMatch(run -> run.id() == late.runId());
        service.collectReady();
        assertThat(runStatus(late)).isEqualTo("UNKNOWN");
        assertThat(service.read(host, ACTOR, late.runId()).latestRun().finishedAt()).isNull();
        assertThat(section("PACKAGES").state()).isEqualTo("UNOBSERVED");
        assertThat(section("PACKAGES").facts()).isEmpty();
        assertThat(sentTasks).isEmpty();
    }

    @Test
    void timelyReceiptRemainsEligibleAfterTheExpiryMarker() throws Exception {
        var run = start();
        String job = openAttempt(run);
        ledger.unknown(job);
        service.collectReady();
        assertThat(runStatus(run)).isEqualTo("UNKNOWN");
        assertThat(ledger.result(result(job, 0, OUTPUT), host, 1L, CONNECTION)).isTrue();
        var receivedAt = jdbc.queryForObject("SELECT finished_at FROM job_send_attempt WHERE job_id=?",
                LocalDateTime.class, job);
        // Model a committed expiry marker followed by discovery of an immutable receipt
        // at the cutoff. The background worker's current wall clock is already past it.
        jdbc.update("UPDATE host_facts_run SET deadline_at=?, reason='DEADLINE_EXPIRED' WHERE id=?",
                receivedAt, run.runId());
        service.collectReady();
        assertThat(runStatus(run)).isEqualTo("COMPLETED");
        assertThat(section("OS").facts()).containsEntry("distributionId", "ubuntu");
        assertThat(sentTasks).isEmpty();
    }

    @Test
    void disablementFirstDefersCollectionWithoutWaitingUnderTheIdentityLock() throws Exception {
        var run = start();
        report(run, 0, OUTPUT);
        var disabledBeforeCommit = new CountDownLatch(1);
        var releaseDisablement = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        var txn = new TransactionTemplate(transactions);
        try {
            var disabling = pool.submit(() -> txn.executeWithoutResult(state -> {
                jdbc.update("UPDATE sys_user SET status=0 WHERE id=?", ACTOR);
                disabledBeforeCommit.countDown();
                await(releaseDisablement);
            }));
            await(disabledBeforeCommit);
            var collector = pool.submit(service::collectReady);
            // The actor is held past this timeout, so a blocking lock would stall collection.
            collector.get(5, TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT status FROM host_facts_run WHERE id=?", String.class, run.runId()))
                    .isEqualTo("PENDING");

            txn.executeWithoutResult(state -> assertThat(jdbc.queryForObject(
                    "SELECT generation FROM host_identity WHERE agent_id=? FOR UPDATE NOWAIT",
                    Long.class, host)).isEqualTo(1L));
            releaseDisablement.countDown();
            disabling.get(10, TimeUnit.SECONDS);
            service.collectReady();

            assertThat(jdbc.queryForObject("SELECT reason FROM host_facts_run WHERE id=?", String.class, run.runId()))
                    .isEqualTo("ACTOR_UNAVAILABLE");
            assertThat(service.read(host, OTHER_ACTOR, null).sections())
                    .allMatch(section -> section.facts().isEmpty());
        } finally {
            releaseDisablement.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void collectionKeepsTheActorLockedUntilTheSectionWritesCommit() throws Exception {
        var run = start();
        report(run, 0, OUTPUT);
        var stored = facts.findActorRun(host, 1, ACTOR, run.runId());
        var sectionWritten = new CountDownLatch(1);
        var releaseCollection = new CountDownLatch(1);
        doAnswer(call -> {
            call.callRealMethod();
            sectionWritten.countDown();
            await(releaseCollection);
            return null;
        }).when(facts).setSection(eq(stored), eq("OS"), any(), any(), any(), any());

        var pool = Executors.newSingleThreadExecutor();
        var txn = new TransactionTemplate(transactions);
        try {
            var collector = pool.submit(service::collectReady);
            await(sectionWritten);
            assertThatThrownBy(() -> txn.executeWithoutResult(state -> jdbc.queryForObject(
                    "SELECT status FROM sys_user WHERE id=? FOR UPDATE NOWAIT", Integer.class, ACTOR)))
                    .isInstanceOfAny(PessimisticLockingFailureException.class, QueryTimeoutException.class);
            assertThat(runStatus(run)).isEqualTo("PENDING");
            assertThat(section("OS").facts()).isEmpty();

            releaseCollection.countDown();
            collector.get(10, TimeUnit.SECONDS);
            jdbc.update("UPDATE sys_user SET status=0 WHERE id=?", ACTOR);
            assertThat(jdbc.queryForObject("SELECT status FROM host_facts_run WHERE id=?", String.class, run.runId()))
                    .isEqualTo("COMPLETED");
            assertThat(service.read(host, OTHER_ACTOR, null).sections().get(0).facts())
                    .containsEntry("distributionId", "ubuntu");
        } finally {
            releaseCollection.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void freshCompleteBecomesStaleWithoutLosingTheLastCompleteEvidence() throws Exception {
        var run = start();
        report(run, 0, OUTPUT);
        service.collectReady();
        assertThat(section("OS").state()).isEqualTo("COMPLETE");
        var past = LocalDateTime.now().minusHours(25).truncatedTo(ChronoUnit.MICROS);
        jdbc.update("UPDATE host_facts_run SET started_at=?,deadline_at=?,finished_at=? WHERE id=?",
                past.minusSeconds(30), past.plusSeconds(60), past, run.runId());
        jdbc.update("UPDATE host_facts_section SET observed_at=? WHERE agent_id=? AND section_code='OS'",
                past, host);
        assertThat(section("OS").state()).isEqualTo("STALE");
        assertThat(section("OS").facts()).containsEntry("distributionId", "ubuntu");
        var observation = past.atZone(ZoneId.systemDefault()).toInstant();
        var batch = service.readBatchProbe(host, 1, run.runId(), observation.minusSeconds(30), observation.plusSeconds(60));
        assertThat(batch.sections()).doesNotContainKey("OS");
    }

    @Test
    void historicalV1BindingStillCollectsV1ButIsNotBatchEvidence() throws Exception {
        var old = start();
        // Model an existing run created by the historical Server before upgrading.
        jdbc.update("UPDATE task SET script_content=? WHERE id=?", HostFactsProbe.SCRIPT, old.taskId());
        jdbc.update("UPDATE host_facts_run SET probe_version='1' WHERE id=?", old.runId());
        report(old, 0, OUTPUT_V1);
        service.collectReady();

        assertThat(runStatus(old)).isEqualTo("COMPLETED");
        assertThat(section("SERVICES").facts()).containsEntry("mysqlUnitState", "inactive")
                .doesNotContainKey("mysqlServerRunning");
        assertThat(service.readCurrentEvidence(Map.of(host, 1L)).get(host).get("OS").probeVersion()).isEqualTo("1");
        assertThat(service.readBatchProbe(host, 1, old.runId(), old.startedAt(), Instant.now().plusSeconds(30))).isNull();
    }

    @Test
    void currentRunRejectsV1ProtocolEvenWithAnAuthenticatedSuccessReceipt() throws Exception {
        var run = start();
        report(run, 0, OUTPUT_V1);
        service.collectReady();
        assertThat(runStatus(run)).isEqualTo("FAILED");
        assertThat(section("OS").reason()).isEqualTo("INVALID_PROBE_OUTPUT");
    }

    @Test
    void batchBindingSharesAcrossActorsAndReusesAnUncollectedReceiptWithinTheWindow() throws Exception {
        var queued = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var deadline = queued.plusSeconds(90);
        var transaction = new TransactionTemplate(transactions);
        var offline = transaction.execute(state -> service.bindBatchProbe(host, 1, ACTOR, deadline, () -> false));
        assertThat(offline).isNull();
        assertThat(jdbc.queryForList("SELECT id FROM host_facts_run WHERE agent_id=?", host)).isEmpty();
        assertThat(sentTasks).isEmpty();

        var discarded = transaction.execute(state -> {
            var ref = service.bindBatchProbe(host, 1, ACTOR, deadline);
            assertThat(service.bindBatchProbe(host, 1, ACTOR, deadline)).isEqualTo(ref);
            state.setRollbackOnly();
            return ref;
        });
        assertThat(jdbc.queryForList("SELECT id FROM task WHERE id=?", discarded.taskId())).isEmpty();
        assertThat(service.readBatchProbe(host, 1, discarded.runId(), queued, deadline)).isNull();
        assertThat(sentTasks).isEmpty();

        var live = transaction.execute(state -> service.bindBatchProbe(host, 1, ACTOR, deadline));
        assertThat(sentTasks.poll(5, TimeUnit.SECONDS)).isEqualTo(live.taskId());
        assertThat(live.probeVersion()).isEqualTo("3");
        assertThat(live.deadlineAt()).isEqualTo(deadline);
        var sharedPending = transaction.execute(state -> service.bindBatchProbe(host, 1, ACTOR, deadline));
        assertThat(sharedPending).isEqualTo(live);
        String job = openAttempt(service.read(host, ACTOR, live.runId()).latestRun());
        ledger.unknown(job);
        service.collectReady();
        assertThat(service.readBatchProbe(host, 1, live.runId(), queued, deadline).status()).isEqualTo("UNKNOWN");
        assertThat(service.readBatchProbe(host, 1, live.runId(), queued, Instant.now().minusNanos(1)).reason())
                .isEqualTo("DEADLINE_EXPIRED");
        var sharedUnknown = transaction.execute(state -> service.bindBatchProbe(host, 1, ACTOR, deadline, () -> {
            throw new AssertionError("Connection check is only needed for a new dispatch");
        }));
        assertThat(sharedUnknown).isEqualTo(live);
        var anotherActor = transaction.execute(state ->
                service.bindBatchProbe(host, 1, OTHER_ACTOR, queued, deadline, () -> false));
        assertThat(anotherActor).isEqualTo(live);
        assertThat(jdbc.queryForObject("SELECT actor_id FROM host_facts_run WHERE id=?", Long.class, live.runId()))
                .isEqualTo(ACTOR);
        assertThat(sentTasks).isEmpty();

        // A timely authenticated receipt remains shareable until it is consumed.
        assertThat(ledger.result(result(job, 0, OUTPUT), host, 1L, CONNECTION)).isTrue();
        var beforeCollection = transaction.execute(state ->
                service.bindBatchProbe(host, 1, ACTOR, queued, deadline, () -> false));
        assertThat(beforeCollection).isEqualTo(live);
        assertThat(service.readBatchProbe(host, 1, live.runId(), queued, deadline).sections()).isEmpty();
        assertThat(service.collectBatchProbe(host, 1, live.runId(), queued, deadline))
                .isEqualTo(HostFactsService.BatchCollection.COLLECTED);
        assertThat(service.readBatchProbe(host, 1, live.runId(), queued, deadline).sections()).containsKey("SERVICES");

        // The completed, unprotected run is history even if its timestamp is in range.
        var next = transaction.execute(state ->
                service.bindBatchProbe(host, 1, ACTOR, queued, deadline, () -> true));
        assertThat(next.runId()).isNotEqualTo(live.runId());
        assertThat(sentTasks.poll(5, TimeUnit.SECONDS)).isEqualTo(next.taskId());
        assertThat(service.readBatchProbe(host, 1, live.runId(), queued, deadline).sections()).isEmpty();
    }

    @Test
    void protectedReferencePreventsManualOrSecondBatchOverwriteAndNeverLeaksAnothersRun() throws Exception {
        Instant queued = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant deadline = queued.plusSeconds(60);
        long batchId = createRuleBatch(queued, deadline);
        var original = bindRuleTarget(batchId, queued, deadline);
        assertThat(service.detect(host, ACTOR).runId()).isEqualTo(original.runId());
        assertThatThrownBy(() -> service.detect(host, OTHER_ACTOR)).isInstanceOfSatisfying(BusinessException.class,
                busy -> assertThat(busy.getErrorCode()).isEqualTo("RULE_BUSY"));
        assertThatThrownBy(() -> service.read(host, OTHER_ACTOR, original.runId())).isInstanceOf(BusinessException.class);
        assertThat(sentTasks).isEmpty();

        report(service.read(host, ACTOR, original.runId()).latestRun(), 0, OUTPUT);
        assertThat(service.collectBatchProbe(host, 1, original.runId(), queued, deadline))
                .isEqualTo(HostFactsService.BatchCollection.COLLECTED);
        var completed = service.readBatchProbe(host, 1, original.runId(), queued, deadline);
        var overlapping = readCommitted().execute(state ->
                service.bindBatchProbe(host, 1, OTHER_ACTOR, queued, deadline, () -> false));
        assertThat(overlapping).isEqualTo(original);
        Instant newerQueue = completed.sections().get("OS").observedAt().plusNanos(1);
        assertThatThrownBy(() -> readCommitted().execute(state ->
                service.bindBatchProbe(host, 1, OTHER_ACTOR, newerQueue, deadline, () -> true)))
                .isInstanceOf(CannotAcquireLockException.class);
        assertThatThrownBy(() -> service.detect(host, ACTOR)).isInstanceOfSatisfying(BusinessException.class,
                busy -> assertThat(busy.getErrorCode()).isEqualTo("RULE_BUSY"));
        assertThat(service.readBatchProbe(host, 1, original.runId(), queued, deadline).sections())
                .isEqualTo(completed.sections());
        assertThat(sentTasks).isEmpty();
    }

    @Test
    void expiredBatchWithoutAReceiptStopsProtectingButLiveApplyLeaseStillProtects() throws Exception {
        Instant queued = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant deadline = queued.plusSeconds(60);
        long batchId = createRuleBatch(queued, deadline);
        var original = bindRuleTarget(batchId, queued, deadline);
        // A deadline elapsed a moment ago, still within collection grace, but no receipt
        // exists. An already claimed APPLYING transaction nevertheless owns its live lease.
        jdbc.update("UPDATE cluster_rule_batch SET status='APPLYING',deadline_at=?,lease_token=?,lease_until=? WHERE id=?",
                LocalDateTime.now().minusSeconds(1), "applying", LocalDateTime.now().plusSeconds(30), batchId);
        assertThatThrownBy(() -> service.detect(host, OTHER_ACTOR)).isInstanceOfSatisfying(BusinessException.class,
                busy -> assertThat(busy.getErrorCode()).isEqualTo("RULE_BUSY"));
        jdbc.update("UPDATE cluster_rule_batch SET lease_until=? WHERE id=?", LocalDateTime.now().minusSeconds(1), batchId);
        var replacement = service.detect(host, OTHER_ACTOR);
        assertThat(replacement.runId()).isNotEqualTo(original.runId());
        assertThat(sentTasks.poll(5, TimeUnit.SECONDS)).isEqualTo(replacement.taskId());
    }

    @Test
    void syncingWithCollectedEvidenceRemainsProtectedAfterDeadlineAndGraceUntilApplied() throws Exception {
        var old = bindWithPastTimelyReceipt("SYNCING");
        assertThat(service.collectBatchProbe(host, 1, old.runId(), old.queuedAt(), old.deadline()))
                .isEqualTo(HostFactsService.BatchCollection.COLLECTED);
        var collected = service.readBatchProbe(host, 1, old.runId(), old.queuedAt(), old.deadline());
        assertThat(collected.sections()).containsKey("SERVICES");
        assertStillProtected(old);
        assertThat(service.readBatchProbe(host, 1, old.runId(), old.queuedAt(), old.deadline()).sections())
                .isEqualTo(collected.sections());

        jdbc.update("UPDATE cluster_rule_batch SET status='APPLIED' WHERE id=?", old.batchId());
        var next = service.detect(host, OTHER_ACTOR);
        assertThat(next.runId()).isNotEqualTo(old.runId());
        assertThat(sentTasks.poll(5, TimeUnit.SECONDS)).isEqualTo(next.taskId());
    }

    @Test
    void applyingWithTimelyPendingReceiptRemainsProtectedAfterLeaseExpiryUntilCancelled() throws Exception {
        var old = bindWithPastTimelyReceipt("APPLYING");
        assertThat(runStatus(service.read(host, ACTOR, old.runId()).latestRun())).isEqualTo("PENDING");
        assertStillProtected(old);

        jdbc.update("UPDATE cluster_rule_batch SET status='CANCELLED' WHERE id=?", old.batchId());
        Instant queued = Instant.now();
        var next = readCommitted().execute(state ->
                service.bindBatchProbe(host, 1, OTHER_ACTOR, queued, queued.plusSeconds(60), () -> true));
        assertThat(next.runId()).isNotEqualTo(old.runId());
        assertThat(sentTasks.poll(5, TimeUnit.SECONDS)).isEqualTo(next.taskId());
    }

    @Test
    void timelyReceiptSurvivesBatchCutoffAndNowaitContentionButCannotExceedEitherCutoff() throws Exception {
        Instant queued = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var receivedAfterBatch = start();
        report(receivedAfterBatch, 0, OUTPUT);
        Instant received = receiptTime(receivedAfterBatch).atZone(ZoneId.systemDefault()).toInstant();
        long runId = receivedAfterBatch.runId();
        assertThat(service.collectBatchProbe(host, 1, runId, queued, received.minusNanos(1)))
                .isEqualTo(HostFactsService.BatchCollection.NO_TIMELY_RECEIPT);
        assertThat(service.collectBatchProbe(host, 1, runId, received.plusNanos(1), received.plusSeconds(30)))
                .isEqualTo(HostFactsService.BatchCollection.NO_TIMELY_RECEIPT);
        assertThat(service.readBatchProbe(host, 1, runId, queued, received).reason()).isEqualTo("TIMELY_RECEIPT_PENDING");

        var identityHeld = new CountDownLatch(1);
        var releaseIdentity = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var locked = pool.submit(() -> readCommitted().executeWithoutResult(state -> {
                identities.lock(host);
                identityHeld.countDown();
                await(releaseIdentity);
            }));
            await(identityHeld);
            assertThat(service.collectBatchProbe(host, 1, runId, queued, received))
                    .isEqualTo(HostFactsService.BatchCollection.RETRY);
            assertThatThrownBy(() -> service.readBatchProbe(host, 1, runId, queued, received))
                    .isInstanceOf(CannotAcquireLockException.class);
            releaseIdentity.countDown();
            locked.get(10, TimeUnit.SECONDS);
        } finally {
            releaseIdentity.countDown();
            pool.shutdownNow();
        }
        assertThat(service.collectBatchProbe(host, 1, runId, queued, received))
                .isEqualTo(HostFactsService.BatchCollection.COLLECTED);
        assertThat(service.collectBatchProbe(host, 1, runId, queued, received))
                .isEqualTo(HostFactsService.BatchCollection.COLLECTED);
        assertThat(service.readBatchProbe(host, 1, runId, queued, received).sections()).containsKey("OS");

        var receivedAfterRun = start();
        report(receivedAfterRun, 0, OUTPUT);
        LocalDateTime secondReceipt = receiptTime(receivedAfterRun);
        jdbc.update("UPDATE host_facts_run SET deadline_at=? WHERE id=?", secondReceipt.minusNanos(1_000),
                receivedAfterRun.runId());
        Instant laterBatchDeadline = secondReceipt.atZone(ZoneId.systemDefault()).toInstant().plusSeconds(30);
        assertThat(service.collectBatchProbe(host, 1, receivedAfterRun.runId(), queued, laterBatchDeadline))
                .isEqualTo(HostFactsService.BatchCollection.NO_TIMELY_RECEIPT);
        assertThat(service.readBatchProbe(host, 1, receivedAfterRun.runId(), queued, laterBatchDeadline).reason())
                .isEqualTo("DEADLINE_EXPIRED");
    }

    @Test
    void exactBatchEvidenceUsesOnlyTheBoundObservationWindowAndBothSectionPointers() throws Exception {
        var queued = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var deadline = queued.plusSeconds(60);
        var transaction = new TransactionTemplate(transactions);
        var batch = transaction.execute(state -> service.bindBatchProbe(host, 1, ACTOR, deadline));
        assertThat(sentTasks.poll(5, TimeUnit.SECONDS)).isEqualTo(batch.taskId());
        report(service.read(host, ACTOR, batch.runId()).latestRun(), 0, OUTPUT);
        service.collectReady();

        var exact = readCommitted().execute(state -> {
            identities.lock(host);
            return service.readBatchProbe(host, 1, batch.runId(), queued, deadline);
        });
        assertThat(exact.status()).isEqualTo("COMPLETED");
        assertThat(exact.sections()).containsOnlyKeys("OS", "PACKAGES", "SERVICES");
        var serviceEvidence = exact.sections().get("SERVICES");
        assertThat(serviceEvidence.facts()).containsEntry("mysqlServerRunning", "true");
        assertThat(serviceEvidence.probeVersion()).isEqualTo("3");
        assertThat(serviceEvidence.runId()).isEqualTo(batch.runId());
        assertThat(serviceEvidence.freshUntil()).isAfter(serviceEvidence.observedAt());
        var observed = serviceEvidence.observedAt();
        assertThat(service.readBatchProbe(host, 1, batch.runId(), observed, observed).sections()).containsKey("SERVICES");
        assertThat(service.readBatchProbe(host, 1, batch.runId(), observed.plusNanos(1), deadline).sections()).isEmpty();
        assertThat(service.readBatchProbe(host, 1, batch.runId(), queued, observed.minusNanos(1)).sections()).isEmpty();

        var next = start();
        assertThat(service.readBatchProbe(host, 1, batch.runId(), queued, deadline).sections()).isEmpty();
        assertThat(service.readBatchProbe(host, 1, next.runId(), queued, deadline).sections()).isEmpty();
        report(next, 0, OUTPUT.replace("mysqlServerRunning=true", "mysqlServerRunning=false"));
        service.collectReady();
        // Current display can show the next result, but neither row pointer can be
        // substituted for the exact run persisted on the original batch target.
        assertThat(section("SERVICES").facts()).containsEntry("mysqlServerRunning", "false");
        assertThat(service.readExactBatchEvidence(host, 1, batch.runId(), queued, deadline).sections())
                .allMatch(section -> section.facts().isEmpty());
        assertThat(service.readBatchProbe(host, 2, batch.runId(), queued, deadline)).isNull();
        transaction.executeWithoutResult(state -> identities.rotate(identities.lock(host)));
        assertThat(service.readBatchProbe(host, 1, batch.runId(), queued, deadline)).isNull();
    }

    @Test
    void httpUsesActorOwnedRunAndRetainsTheInventoryEndpoint() throws Exception {
        jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1");
        String path = "/api/v1/hosts/{agentId}/facts";
        mvc.perform(get(path, host)).andExpect(status().is4xxClientError());

        var actor = new UsernamePasswordAuthenticationToken(ACTOR, null,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        var response = mvc.perform(post(path + "/detect", host).with(authentication(actor)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andReturn().getResponse();
        var run = json.readTree(response.getContentAsString()).path("data");
        assertThat(sentTasks.poll(5, TimeUnit.SECONDS)).isEqualTo(run.path("taskId").asText());

        mvc.perform(get(path, host).param("runId", run.path("runId").asText()).with(authentication(actor)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.agentId").value(host))
                .andExpect(jsonPath("$.data.generation").value(1))
                .andExpect(jsonPath("$.data.sections[0].state").value("UNOBSERVED"))
                .andExpect(jsonPath("$.data.latestRun.taskId").value(run.path("taskId").asText()));
        mvc.perform(get("/api/v1/hosts/{agentId}/inventory", host).with(authentication(actor)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }

    private HostFactsView.Run start() throws InterruptedException {
        var run = service.detect(host, ACTOR);
        assertThat(sentTasks.poll(5, TimeUnit.SECONDS)).isEqualTo(run.taskId());
        return run;
    }

    private TransactionTemplate readCommitted() {
        var transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transaction;
    }

    private long createRuleBatch(Instant queued, Instant deadline) {
        String name = "facts-batch-" + UUID.randomUUID();
        jdbc.update("INSERT INTO cluster (name) VALUES (?)", name);
        long cluster = jdbc.queryForObject("SELECT id FROM cluster WHERE name=?", Long.class, name);
        jdbc.update("""
                INSERT INTO cluster_rule_version (cluster_id,rule_version,name,rule_json,schedule_json,
                    auto_add_field_values_json,created_by,created_at) VALUES (?,1,?,'{}','{}','{}',?,?)
                """, cluster, name, ACTOR, local(queued));
        jdbc.update("""
                INSERT INTO cluster_rule_current (cluster_id,rule_version,executor_id,status,pause_epoch)
                VALUES (?,1,?,'ENABLED',1)
                """, cluster, ACTOR);
        jdbc.update("""
                INSERT INTO cluster_rule_batch (cluster_id,rule_version,pause_epoch,executor_id,trigger_type,status,
                    queued_at,deadline_at) VALUES (?,1,1,?,'MANUAL','SYNCING',?,?)
                """, cluster, ACTOR, local(queued), local(deadline));
        return jdbc.queryForObject("SELECT id FROM cluster_rule_batch WHERE cluster_id=?", Long.class, cluster);
    }

    private HostFactsService.BatchProbeRef bindRuleTarget(long batchId, Instant queued, Instant deadline)
            throws InterruptedException {
        var ref = readCommitted().execute(state -> {
            jdbc.queryForObject("SELECT id FROM cluster WHERE id=(SELECT cluster_id FROM cluster_rule_batch WHERE id=?) FOR UPDATE",
                    Long.class, batchId);
            var bound = service.bindBatchProbe(host, 1, ACTOR, queued, deadline, () -> true);
            jdbc.update("INSERT INTO cluster_rule_batch_target (batch_id,agent_id,generation,run_id) VALUES (?,?,1,?)",
                    batchId, host, bound.runId());
            return bound;
        });
        assertThat(sentTasks.poll(5, TimeUnit.SECONDS)).isEqualTo(ref.taskId());
        return ref;
    }

    private PastBatch bindWithPastTimelyReceipt(String status) throws InterruptedException {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant queued = now.minusSeconds(90);
        Instant futureDeadline = now.plusSeconds(60);
        Instant deadline = now.minusSeconds(40);
        Instant sent = queued.plusSeconds(5);
        Instant receipt = sent.plusSeconds(5);
        long batchId = createRuleBatch(queued, futureDeadline);
        var original = bindRuleTarget(batchId, queued, futureDeadline);
        String job = job(service.read(host, ACTOR, original.runId()).latestRun());

        readCommitted().executeWithoutResult(state -> {
            jdbc.update("UPDATE host_facts_run SET started_at=?,deadline_at=? WHERE id=?",
                    local(queued), local(deadline), original.runId());
            jdbc.update("""
                    UPDATE cluster_rule_batch SET status=?,deadline_at=?,lease_token='expired',lease_until=? WHERE id=?
                    """, status, local(deadline), local(deadline.plusSeconds(1)), batchId);
            // Model settled times without sleeping through the grace period, using the
            // real ledger transition (the schema rejects inserting terminal evidence).
            jdbc.update("""
                    INSERT INTO job_send_attempt
                        (job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,state,started_at,lease_until)
                    VALUES (?,?,?,?,1,?,'LEGACY','SEND_STARTED',?,?)
                    """, job, UUID.randomUUID().toString(), original.taskId(), host, CONNECTION,
                    local(sent), local(deadline));
            jdbc.update("""
                    UPDATE job_send_attempt SET state='RESULT',finished_at=?,result_status=2,result_exit_code=0,
                        result_output=? WHERE job_id=?
                    """, local(receipt), OUTPUT, job);
            jdbc.update("UPDATE job SET status=2,finished_at=?,exit_code=0 WHERE id=?", local(receipt), job);
        });
        return new PastBatch(batchId, original.runId(), queued, deadline);
    }

    private void assertStillProtected(PastBatch old) {
        assertThat(Instant.now()).isAfter(old.deadline().plus(HostFactsService.BATCH_COLLECTION_GRACE));
        assertThatThrownBy(() -> service.detect(host, OTHER_ACTOR)).isInstanceOfSatisfying(BusinessException.class,
                busy -> assertThat(busy.getErrorCode()).isEqualTo("RULE_BUSY"));
        Instant queued = Instant.now();
        assertThatThrownBy(() -> readCommitted().execute(state ->
                service.bindBatchProbe(host, 1, OTHER_ACTOR, queued, queued.plusSeconds(60), () -> true)))
                .isInstanceOf(CannotAcquireLockException.class);
        assertThat(sentTasks).isEmpty();
    }

    private record PastBatch(long batchId, long runId, Instant queuedAt, Instant deadline) {}

    private static LocalDateTime local(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
    }

    private LocalDateTime receiptTime(HostFactsView.Run run) {
        return jdbc.queryForObject("SELECT finished_at FROM job_send_attempt WHERE job_id=?", LocalDateTime.class, job(run));
    }

    private String job(HostFactsView.Run run) {
        return jdbc.queryForObject("SELECT job_id FROM host_facts_run WHERE id=?", String.class, run.runId());
    }

    private String openAttempt(HostFactsView.Run run) {
        String job = job(run);
        assertThat(ledger.start(job, host, 1L, CONNECTION, "LEGACY", false, 30)).isNotBlank();
        return job;
    }

    private void report(HostFactsView.Run run, Integer exit, String output) {
        String job = openAttempt(run);
        assertThat(ledger.result(result(job, exit, output), host, 1L, CONNECTION)).isTrue();
    }

    private JobResultRequest result(String job, Integer exit, String output) {
        return new JobResultRequest(job, host, 2, exit, output);
    }

    private String runStatus(HostFactsView.Run run) {
        return service.read(host, ACTOR, run.runId()).latestRun().status();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private HostFactsView.Section section(String code) {
        return service.read(host, ACTOR, null).sections().stream()
                .filter(section -> code.equals(section.code())).findFirst().orElseThrow();
    }
}
