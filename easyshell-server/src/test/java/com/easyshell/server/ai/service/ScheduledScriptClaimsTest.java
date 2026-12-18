package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ScheduledScriptClaims.Candidate;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter.ScheduleRef;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.BaseEntity;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.support.SimpleTriggerContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

/** Real definition locks, journal constraints, legacy lookups and independent submission boundary. */
@SpringJUnitConfig
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ScheduledScriptClaimsTest {
    private static final Instant NOW = Instant.parse("2026-11-01T06:30:10Z");
    private static final long EPOCH = NOW.getEpochSecond();
    private static final ScheduledScriptTargets.Snapshot SNAPSHOT = new ScheduledScriptTargets.Snapshot(
            "agent", List.of("node"), List.of(new TaskTargetSnapshot.Target("node", 3)), List.of(), "fingerprint");

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = AiScheduledTaskRepository.class,
            excludeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = "^(?!.*[.]AiScheduledTaskRepository$).*$"))
    @Import({AiScheduleOccurrenceService.class, ScheduledConfirmationTracker.class})
    static class Config {
        final ScheduledScriptTargets targets = mock(ScheduledScriptTargets.class);
        final LiteUserAccess users = mock(LiteUserAccess.class);
        final AuditLogService audit = mock(AuditLogService.class);
        final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);

        @Bean HostSecurityScanAdmissionWriter writer(AiScheduledTaskRepository tasks) {
            return new HostSecurityScanAdmissionWriter(scans, mock(HostSecurityScanTargetRepository.class), audit, tasks,
                    null, new SessionMutationLease(), null, null, null);
        }

        @Bean DataSource dataSource() { return new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""); }
        @Bean JdbcTemplate jdbc(DataSource data) { return new JdbcTemplate(data); }
        @Bean SensitiveDataFilter filter() { return mock(SensitiveDataFilter.class); }
        @Bean ScheduledApprovalReconciler approvals() { return mock(ScheduledApprovalReconciler.class); }
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource data) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(data);
            factory.setManagedTypes(PersistenceManagedTypes.of(AiScheduledTask.class.getName(), BaseEntity.class.getName()));
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD"));
            return factory;
        }
        @Bean JpaTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }
        @Bean ScheduledScriptClaims claims(JdbcTemplate jdbc, AiScheduledTaskRepository tasks,
                                            AiScheduleOccurrenceService occurrences, ScheduledConfirmationTracker tracker) {
            return new ScheduledScriptClaims(jdbc, tasks, occurrences, targets, tracker, users, audit,
                    new ObjectMapper(), Optional.of(Clock.fixed(NOW, ZoneOffset.UTC)));
        }
    }

    @Autowired Config config;
    @Autowired JdbcTemplate jdbc;
    @Autowired AiScheduledTaskRepository tasks;
    @Autowired ScheduledScriptClaims claims;
    @Autowired AiScheduleOccurrenceService occurrences;
    @Autowired JpaTransactionManager transactions;
    @Autowired HostSecurityScanAdmissionWriter writer;

    @BeforeEach void resetRows() {
        jdbc.update("DELETE FROM ai_schedule_occurrence");
        jdbc.update("DELETE FROM ai_scheduled_task");
        reset(config.targets, config.users, config.audit, config.scans);
        when(config.targets.capture(any())).thenReturn(SNAPSHOT);
    }

    private Candidate insert(long id, Long epoch) {
        jdbc.update("""
                INSERT INTO ai_scheduled_task(id,name,created_by,execution_user_id,task_type,target_type,target_ids,
                  script_template,cron_expression,time_zone,enabled,script_due_epoch,definition_version,overlap_policy)
                VALUES(?, 'test', 7, 7, 'custom', 'agent', 'node', 'echo private-text', '* * * * * *',
                       'America/New_York', TRUE, ?, 1, 'BOTH')
                """, id, epoch);
        return new Candidate(id, 1, epoch);
    }

    private Long due(long id) {
        return jdbc.queryForObject("SELECT script_due_epoch FROM ai_scheduled_task WHERE id=?", Long.class, id);
    }

    private List<String> race(Callable<String> a, Callable<String> b) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        try {
            var first = pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return a.call(); });
            var second = pool.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return b.call(); });
            return Arrays.asList(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDelayedEditOrStopCannotReplaceOrCancelTheLatestSecurityTimer(boolean stop) {
        insert(1, null);
        jdbc.update("UPDATE ai_scheduled_task SET task_type='SECURITY_SCAN' WHERE id=1");
        var clock = mock(TaskScheduler.class);
        var original = mock(ScheduledFuture.class);
        var latest = mock(ScheduledFuture.class);
        var security = mock(AiSecurityScanScheduleService.class);
        doReturn(original, latest).when(clock).schedule(any(Runnable.class), any(Trigger.class));
        var scheduler = new AiSchedulerService(tasks, config.audit, clock, null, security, config.users, occurrences, claims);
        try {
            scheduler.init();
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                var old = tasks.lockById(1L).orElseThrow();
                old.setDefinitionVersion(2);
                old.setEnabled(!stop);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() {
                        // A separate request commits and installs its timer before this hook resumes.
                        CompletableFuture.runAsync(() -> {
                            jdbc.update("""
                                    UPDATE ai_scheduled_task SET definition_version=3, enabled=TRUE,
                                        cron_expression='0 0 9 * * *', time_zone='UTC+05:45' WHERE id=1
                                    """);
                            scheduler.scheduleTask(tasks.findById(1L).orElseThrow());
                        }).orTimeout(10, TimeUnit.SECONDS).join();
                        if (stop) scheduler.cancelTask(1L);
                        else scheduler.scheduleTask(old);
                    }
                });
            });
            var callbacks = ArgumentCaptor.forClass(Runnable.class);
            var triggers = ArgumentCaptor.forClass(Trigger.class);
            verify(clock, times(2)).schedule(callbacks.capture(), triggers.capture());
            verify(original).cancel(false);
            verify(latest, never()).cancel(false);
            // A callback already queued before cancellation must also be fenced.
            var context = new SimpleTriggerContext(Clock.fixed(NOW, ZoneOffset.UTC));
            triggers.getAllValues().forEach(trigger -> trigger.nextExecution(context));
            callbacks.getAllValues().forEach(Runnable::run);
            verify(security).execute(argThat(task -> task.getDefinitionVersion() == 3),
                    eq(Instant.parse("2026-11-02T03:15:00Z")), isNull());
            verifyNoMoreInteractions(security);
            jdbc.update("UPDATE ai_scheduled_task SET enabled=FALSE WHERE id=1");
            scheduler.cancelTask(1L);
            verify(latest).cancel(false);
        } finally {
            scheduler.destroy();
        }
    }

    private HostSecurityScan scheduledScan() {
        var scan = new HostSecurityScan();
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setScheduledTaskId(1L);
        scan.setActorUserId(7L);
        scan.setAiSessionId("investigation");
        scan.setActiveSessionId("investigation");
        when(config.scans.lockOwnedSession("investigation", 7L)).thenReturn(Optional.of("investigation"));
        when(config.scans.emptyInvestigationTranscript("investigation")).thenReturn(1);
        return scan;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void automaticAdmissionWaitsForTheDisableTransactionAndUsesItsOutcome(boolean commit) throws Exception {
        insert(1, null);
        jdbc.update("UPDATE ai_scheduled_task SET task_type='SECURITY_SCAN' WHERE id=1");
        var scan = scheduledScan();
        var worker = Executors.newSingleThreadExecutor();
        try {
            var admission = new TransactionTemplate(transactions).execute(status -> {
                var task = tasks.lockById(1L).orElseThrow();
                task.setEnabled(false);
                task.setDefinitionVersion(2);
                tasks.flush();
                var pending = worker.submit(() -> writer.admitScheduled(
                        new ScheduleRef(1, 1, false), scan, List.of(), "alice", "scheduler"));
                // Observe actual contention on this transaction rather than relying on thread timing.
                await().pollInSameThread().atMost(5, TimeUnit.SECONDS).until(() -> jdbc.queryForObject(
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = SESSION_ID()",
                        Integer.class) == 1);
                verifyNoInteractions(config.scans);
                if (!commit) status.setRollbackOnly();
                return pending;
            });
            if (commit) {
                assertThatThrownBy(() -> admission.get(10, TimeUnit.SECONDS))
                        .cause().isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_DEFINITION_CHANGED");
                verifyNoInteractions(config.scans, config.audit);
            } else {
                assertThat(admission.get(10, TimeUnit.SECONDS)).isSameAs(scan);
                verify(config.scans).saveAndFlush(scan);
            }
        } finally {
            worker.shutdownNow();
            assertThat(worker.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test void admissionRechecksTheCommittedVersionAndOnlyAllowsExplicitManualRunsWhilePaused() {
        insert(1, null);
        jdbc.update("UPDATE ai_scheduled_task SET task_type='SECURITY_SCAN',enabled=FALSE,definition_version=2 WHERE id=1");
        var scan = scheduledScan();
        for (var stale : List.of(new ScheduleRef(1, 1, true), new ScheduleRef(1, 2, false))) {
            assertThatThrownBy(() -> writer.admitScheduled(stale, scan, List.of(), "alice", "scheduler"))
                    .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_DEFINITION_CHANGED");
        }
        jdbc.update("UPDATE ai_scheduled_task SET enabled=TRUE,definition_version=3 WHERE id=1");
        assertThatThrownBy(() -> writer.admitScheduled(new ScheduleRef(1, 1, false), scan, List.of(), "alice", "scheduler"))
                .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_DEFINITION_CHANGED");
        verifyNoInteractions(config.scans);
        jdbc.update("UPDATE ai_scheduled_task SET enabled=FALSE,definition_version=4 WHERE id=1");
        writer.admitScheduled(new ScheduleRef(1, 4, true), scan, List.of(), "alice", "scheduler");
        verify(config.scans).saveAndFlush(scan);
    }

    @Test void competingScannersClaimTheRealSecondOnceAtTheGraceBoundary() throws Exception {
        var candidate = insert(1, EPOCH - 10);
        assertThat(claims.due()).containsExactly(candidate);
        var results = race(() -> claims.claim(candidate), () -> claims.claim(candidate));
        assertThat(results.stream().filter(Objects::nonNull)).hasSize(1);
        var row = occurrences.list(1, 20).get(0);
        assertThat(results).contains(row.id());
        assertThat(row.scheduledFor()).isEqualTo("2026-11-01T06:30:00Z");
        assertThat(row.triggerKind()).isEqualTo("TIMER");
        assertThat(row.requestedBy()).isNull();
        assertThat(row.calendar().timeZone()).isEqualTo("America/New_York");
        assertThat(row.calendar().offset()).isEqualTo("-05:00");
        assertThat(row.createdAtEpochMs()).isEqualTo(NOW.toEpochMilli());
        assertThat(row.definitionSnapshotJson()).contains("\"actor\":7", "\"manual\":false", "\"digest\"")
                .doesNotContain("private-text");
        assertThat(row.targetSnapshotJson()).contains("\"generation\":3");
        assertThat(due(1)).isEqualTo(EPOCH + 1);
        assertThat(occurrences.active(1)).isTrue();
        assertThat(claims.pending(row.id()).intent().version()).isEqualTo(1);
        assertThat(occurrences.failUnbound(row.id(), "failed handoff")).isTrue();
        jdbc.update("UPDATE ai_scheduled_task SET script_due_epoch=?,definition_version=2 WHERE id=1", EPOCH - 10);
        assertThat(claims.claim(claims.due().get(0))).isNull();
        assertThat(occurrences.list(1, 20)).hasSize(1);
        assertThat(due(1)).isEqualTo(EPOCH + 1);
        verify(config.targets).capture(any());
    }

    @Test void missedCursorSkipsOnceWithoutWalkingTheBacklogOrRevivingItOnRestart() {
        for (int i = 1; i <= ScheduledScriptClaims.BATCH + 1; i++) insert(i, EPOCH - 86_400);
        var page = claims.due();
        assertThat(page).hasSize(ScheduledScriptClaims.BATCH);
        page.forEach(candidate -> assertThat(claims.claim(candidate)).isNull());
        assertThat(claims.due()).hasSize(1);
        assertThat(claims.uninitialized(0)).isEmpty();
        assertThat(due(1)).isEqualTo(EPOCH + 1);
        assertThat(occurrences.list(1, 20)).singleElement().satisfies(row -> {
            assertThat(row.state()).isEqualTo("SKIPPED");
            assertThat(row.skipReason()).isEqualTo("MISSED_SLOT");
            assertThat(row.scheduledFor()).isEqualTo(NOW.minusSeconds(86_400).toString());
            assertThat(row.taskId()).isNull();
        });
        verifyNoInteractions(config.targets);
    }

    @Test void editDisableAndStaleCursorsCannotExecuteANewerDefinition() {
        var old = insert(1, EPOCH);
        jdbc.update("UPDATE ai_scheduled_task SET definition_version=2,script_template='echo new' WHERE id=1");
        assertThat(claims.claim(old)).isNull();
        assertThat(due(1)).isEqualTo(EPOCH);
        assertThatThrownBy(() -> claims.manual(1, 1, 7L, "old")).isInstanceOf(BusinessException.class);
        assertThat(tasks.findById(1L).orElseThrow().getLastRunAt()).isNull();
        var current = claims.due().get(0);
        jdbc.update("UPDATE ai_scheduled_task SET enabled=FALSE WHERE id=1");
        assertThat(claims.claim(current)).isNull();
        assertThat(due(1)).isNull();
        assertThat(occurrences.list(1, 20)).isEmpty();

        var before = insert(2, EPOCH);
        jdbc.update("UPDATE ai_scheduled_task SET script_due_epoch=? WHERE id=2", EPOCH + 60);
        assertThat(claims.claim(before)).isNull();
        assertThat(due(2)).isEqualTo(EPOCH + 60);
        verifyNoInteractions(config.targets);
    }

    @Test void aLockedEditDoesNotBlockOtherDefinitionsOrExecuteAfterCommit() {
        var before = insert(1, EPOCH);
        var independent = insert(2, EPOCH);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            var editing = tasks.lockById(1L).orElseThrow();
            editing.setDefinitionVersion(2);
            editing.setScriptTemplate("echo changed");
            assertThat(claims.claim(before)).isNull();
            assertThat(claims.claim(independent)).isNotNull();
        });
        assertThat(claims.claim(before)).isNull();
        assertThat(occurrences.list(1, 20)).isEmpty();
        assertThat(occurrences.list(2, 20)).hasSize(1);
        assertThat(due(1)).isEqualTo(EPOCH);
    }

    @Test void adjacentSecondsAreIndependentEvenInsideOneFormerBucket() {
        var first = insert(1, EPOCH - 2);
        String id = claims.claim(first);
        assertThat(id).isNotNull();
        assertThat(occurrences.failUnbound(id, "failed handoff")).isTrue();
        jdbc.update("UPDATE ai_scheduled_task SET script_due_epoch=? WHERE id=1", EPOCH - 1);
        assertThat(claims.claim(claims.due().get(0))).isNotNull();
        assertThat(occurrences.list(1, 20)).extracting(AiScheduleOccurrenceService.Occurrence::scheduledFor)
                .containsExactlyInAnyOrder(NOW.minusSeconds(2).toString(), NOW.minusSeconds(1).toString());
    }

    @Test void legacySeedingIsFutureOnlyAndInvalidDefinitionsNeverBecomeHotDueRows() {
        insert(1, null);
        insert(2, null);
        insert(3, EPOCH);
        insert(4, EPOCH);
        jdbc.update("UPDATE ai_scheduled_task SET time_zone='Invalid/Zone' WHERE id IN (2,3)");
        jdbc.update("UPDATE ai_scheduled_task SET cron_expression='invalid' WHERE id=4");
        claims.uninitialized(0).forEach(claims::claim);
        claims.due().forEach(claims::claim);
        assertThat(due(1)).isEqualTo(EPOCH + 1);
        assertThat(due(2)).isNull();
        assertThat(claims.due()).isEmpty();
        assertThat(claims.uninitialized(4)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_schedule_occurrence", Integer.class)).isZero();
    }

    @Test void lockedLegacyDefinitionDoesNotBlockLaterPagesOrLoseItsFirstFutureCursor() {
        int tail = ScheduledScriptClaims.BATCH + 1;
        for (int id = 1; id <= tail; id++) insert(id, null);
        var inspect = mock(InspectExecutionService.class);
        var scheduler = new AiSchedulerService(tasks, config.audit, mock(TaskScheduler.class), inspect,
                mock(AiSecurityScanScheduleService.class), config.users, occurrences, claims);
        try {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                tasks.lockById(1L).orElseThrow();
                scheduler.scanScripts();
            });
            assertThat(due(1)).isNull();
            assertThat(due(2)).isEqualTo(EPOCH + 1);
            assertThat(due(tail)).isNull();
            scheduler.scanScripts();
            assertThat(due(tail)).isEqualTo(EPOCH + 1);
            assertThat(due(1)).isNull();
            scheduler.scanScripts();
            assertThat(due(1)).isEqualTo(EPOCH + 1);
            assertThat(claims.uninitialized(0)).isEmpty();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_schedule_occurrence", Integer.class)).isZero();
            verifyNoInteractions(inspect, config.targets);
        } finally {
            scheduler.destroy();
        }
    }

    @Test void racingManualRetriesOnAPausedPlanReplayEvenAfterSettlementAndEdit() throws Exception {
        insert(1, null);
        insert(2, EPOCH);
        jdbc.update("UPDATE ai_scheduled_task SET enabled=FALSE WHERE id=1");
        Callable<String> run = () -> claims.manual(1, 1, 7L, "click");
        var results = race(run, run);
        assertThat(results.stream().filter(Objects::nonNull)).hasSize(1);
        var row = occurrences.list(1, 20).get(0);
        assertThat(row.slotKey()).startsWith("manual:").doesNotContain("click");
        assertThat(row.triggerKind()).isEqualTo("MANUAL_RUN");
        assertThat(row.requestedBy()).isEqualTo(7L);
        assertThat(row.definitionSnapshotJson()).contains("\"manual\":true");
        assertThat(due(1)).isNull();
        assertThat(occurrences.failUnbound(row.id(), "failed handoff")).isTrue();
        jdbc.update("UPDATE ai_scheduled_task SET definition_version=2 WHERE id=1");
        assertThat(claims.manual(1, 2, 7L, "click")).isNull();
        assertThat(occurrences.list(1, 20).get(0).definitionVersion()).isEqualTo(1);
        assertThat(occurrences.list(1, 20)).hasSize(1);
        assertThat(claims.manual(2, 1, 7L, "click")).isNotNull();
        assertThat(due(2)).isEqualTo(EPOCH);
        assertThatThrownBy(() -> claims.manual(1, 2, 8L, "click")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> claims.manual(1, 2, 7L, "bad key")).isInstanceOf(BusinessException.class);
    }

    @Test void committedManualReplayChecksAccessWithoutCompetingForTheSendLock() {
        insert(1, EPOCH);
        String id = claims.manual(1, 1, 7L, "retry");
        assertThat(id).isNotNull();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            tasks.lockById(1L).orElseThrow();
            assertThat(claims.manual(1, 1, 7L, "retry")).isNull();
            assertThatThrownBy(() -> claims.manual(1, 2, 7L, "retry"))
                    .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_DEFINITION_CHANGED");
            assertThatThrownBy(() -> claims.manual(1, 1, 8L, "retry"))
                    .isInstanceOf(BusinessException.class).hasMessage("SCHEDULE_CREATOR_ONLY");
            when(config.users.requireActive(7L)).thenThrow(new BusinessException(403, "INACTIVE"));
            assertThatThrownBy(() -> claims.manual(1, 1, 7L, "retry"))
                    .isInstanceOf(BusinessException.class).hasMessage("INACTIVE");
        });
        assertThat(occurrences.list(1, 20)).extracting(AiScheduleOccurrenceService.Occurrence::id).containsExactly(id);
        verify(config.targets).capture(any());
    }

    @Test void distinctManualAndCronSlotsCompeteForOneActiveGuardAndJournalOverlap() throws Exception {
        var candidate = insert(1, EPOCH);
        race(() -> claims.claim(candidate), () -> claims.manual(1, 1, 7L, "one"));
        // The nonblocking scanner may have skipped a schedule currently held by the manual transaction.
        claims.claim(candidate);
        var rows = occurrences.list(1, 20);
        assertThat(rows).extracting(AiScheduleOccurrenceService.Occurrence::state)
                .containsExactlyInAnyOrder("CLAIMED", "SKIPPED_OVERLAP");
        assertThat(rows).extracting(AiScheduleOccurrenceService.Occurrence::slotKey)
                .containsExactlyInAnyOrder("cron:" + EPOCH, ScheduledScriptClaims.manualKey("one"));
        assertThat(due(1)).isEqualTo(EPOCH + 1);
        assertThat(occurrences.active(1)).isTrue();
        verify(config.targets).capture(any());
    }

    @Test void oldManualAndBucketWorkBlockNewClaimsButSecurityKeysAreNotScriptWork() {
        for (int i = 1; i <= 3; i++) insert(i, EPOCH);
        jdbc.update("""
                INSERT INTO ai_schedule_occurrence(id,scheduled_task_id,slot_key,state)
                VALUES ('a',1,'manual:old','UNKNOWN'),('b',2,'slot:123:UTC','CLAIMED'),
                       ('c',3,'security-manual:3:7:123:v1','WAITING')
                """);
        assertThat(claims.manual(1, 1, 7L, "one")).isNull();
        assertThat(claims.manual(2, 1, 7L, "two")).isNull();
        assertThat(claims.manual(3, 1, 7L, "three")).isNotNull();
        assertThat(jdbc.queryForList("""
                SELECT scheduled_task_id FROM ai_schedule_occurrence
                WHERE state='SKIPPED_OVERLAP' ORDER BY scheduled_task_id
                """, Long.class)).containsExactly(1L, 2L);
    }

    @Test void unresolvedLegacyParametersFailBeforeTargetCaptureForBothTriggers() {
        var candidate = insert(1, EPOCH);
        jdbc.update("UPDATE ai_scheduled_task SET script_template='echo {{ environment }}' WHERE id=1");
        assertThat(claims.claim(candidate)).isNull();
        assertThat(claims.manual(1, 1, 7L, "retry")).isNull();
        verify(config.targets, never()).capture(any());
        assertThat(occurrences.list(1, 20)).hasSize(2).allSatisfy(row -> {
            assertThat(row.state()).isEqualTo("FAILED");
            assertThat(row.error()).isEqualTo("SCHEDULE_PARAMETERS_REQUIRED");
        });
        assertThat(occurrences.active(1)).isFalse();
        jdbc.update("UPDATE ai_scheduled_task SET script_template='docker ps --format ''{{.Names}}''' WHERE id=1");
        assertThat(claims.manual(1, 1, 7L, "resolved")).isNotNull();
    }

    @Test void failedCaptureRollsBackCursorAndAnIncompleteSnapshotNeverReachesTheWorker() {
        var candidate = insert(1, EPOCH);
        when(config.targets.capture(any())).thenThrow(new IllegalStateException("database"))
                .thenReturn(new ScheduledScriptTargets.Snapshot("agent", List.of("node"), List.of(),
                        List.of("offline"), "test"));
        assertThatThrownBy(() -> claims.claim(candidate)).isInstanceOf(IllegalStateException.class);
        assertThat(due(1)).isEqualTo(EPOCH);
        assertThat(occurrences.list(1, 20)).isEmpty();
        assertThat(claims.claim(candidate)).isNull();
        assertThat(occurrences.list(1, 20)).singleElement().satisfies(row -> {
            assertThat(row.state()).isEqualTo("FAILED");
            assertThat(row.targetSnapshotJson()).contains("offline");
        });
        assertThat(occurrences.active(1)).isFalse();
    }

    @Test void workerSeesCommittedClaimAndCanImmediatelyLockTheSchedule() throws Exception {
        insert(1, EPOCH);
        var result = new CompletableFuture<String>();
        var inspect = mock(InspectExecutionService.class);
        when(inspect.create(anyString())).thenAnswer(call -> {
            try {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                    assertThat(jdbc.queryForObject("SELECT id FROM ai_scheduled_task WHERE id=1 FOR UPDATE NOWAIT",
                            Long.class)).isEqualTo(1L);
                    assertThat(due(1)).isEqualTo(EPOCH + 1);
                    assertThat(occurrences.active(1)).isTrue();
                });
                result.complete(call.getArgument(0));
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
            throw new BusinessException(409, "test submission rejected");
        });
        var scheduler = new AiSchedulerService(tasks, config.audit, mock(TaskScheduler.class), inspect,
                mock(AiSecurityScanScheduleService.class), config.users, occurrences, claims);
        try {
            scheduler.scanScripts();
            assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(occurrences.list(1, 20).get(0).id());
            verify(config.audit, timeout(5000)).log(eq(7L), anyString(), eq("SCHEDULED_TASK_EXECUTE"),
                    anyString(), eq("1"), contains("SUBMISSION_FAILED"), eq("scheduler"), eq("failure"));
            assertThat(occurrences.active(1)).isFalse();
        } finally {
            scheduler.destroy();
        }
    }
}
