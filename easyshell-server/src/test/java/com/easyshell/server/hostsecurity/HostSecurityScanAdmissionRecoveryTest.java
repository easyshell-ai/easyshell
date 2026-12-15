package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionRecovery;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=none", "spring.flyway.enabled=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = HostSecurityScanAdmissionRecoveryTest.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class HostSecurityScanAdmissionRecoveryTest {
    @Configuration
    @EnableAutoConfiguration
    @EnableJpaAuditing
    @EntityScan(basePackageClasses = {HostSecurityScan.class, AiScheduledTask.class})
    @EnableJpaRepositories(basePackageClasses = {HostSecurityScanRepository.class, AiScheduledTaskRepository.class},
            excludeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = "^(?!.*[.](HostSecurityScanRepository|HostSecurityScanTargetRepository|AiScheduledTaskRepository|AiChatSessionRepository)$).*$"))
    @Import(HostSecurityScanAdmissionWriter.class)
    static class Config {}

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> "sa");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.datasource.driver-class-name", () -> "org.h2.Driver");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired AiScheduledTaskRepository schedules;
    @Autowired AiChatSessionRepository sessions;
    @Autowired HostSecurityScanRepository scans;
    @Autowired HostSecurityScanTargetRepository targets;
    @Autowired HostSecurityScanAdmissionWriter writer;
    @MockitoBean AuditLogService audit;
    private final SessionMutationLease leases = new SessionMutationLease();
    private final ApplicationAvailability availability = mock(ApplicationAvailability.class);
    private HostSecurityScanAdmissionRecovery recovery;
    private HostSecurityScanService lifecycle;
    private AiScheduleOccurrenceService occurrences;

    @BeforeEach
    void setup() {
        for (String table : List.of("ai_chat_run_snapshot", "ai_chat_run_attempt", "ai_chat_turn", "ai_chat_message",
                "ai_chat_submission",
                "host_security_scan_target", "host_security_scan", "ai_schedule_occurrence", "ai_scheduled_task",
                "ai_chat_session")) jdbc.update("DELETE FROM " + table);
        var users = mock(LiteUserAccess.class);
        var user = new User();
        user.setId(7L);
        user.setUsername("owner");
        when(users.requireActive(7L)).thenReturn(user);
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        occurrences = spy(new AiScheduleOccurrenceService(jdbc));
        lifecycle = new HostSecurityScanService(scans, targets, mock(HostIdentityService.class), writer,
                new ObjectMapper(), users, audit, sessions);
        lifecycle.setOccurrences(occurrences);
        recovery = new HostSecurityScanAdmissionRecovery(jdbc, manager, availability, leases, schedules, scans,
                lifecycle, occurrences);
    }

    @Test
    void closesBothSidesOfSentProjectionWithoutReplayingOrAllowingALateBind() {
        var claimed = admit(11, false);
        var sent = admit(12, true);
        recovery.captureAdmissions();
        recovery.recoverBatch();
        recovery.recoverBatch();

        for (var scan : List.of(claimed, sent)) {
            var closed = scans.findById(scan.getId()).orElseThrow();
            assertThat(closed.getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
            assertThat(closed.getStartedAt()).isNull();
            assertThat(closed.getFinishedAt()).isNotNull();
            assertThat(closed.getActiveSessionId()).isNull();
            assertThat(closed.getActiveScheduleKey()).isNull();
            assertThat(targets.findByScanId(scan.getId())).singleElement().satisfies(target ->
                    assertThat(target.getState()).isEqualTo(HostSecurityScanTargetState.FAILED));
            var slot = occurrences.list(scan.getScheduledTaskId(), 2).get(0);
            assertThat(slot.id()).isEqualTo(scan.getOccurrenceId());
            assertThat(slot.scanId()).isEqualTo(scan.getId());
            assertThat(slot.state()).isEqualTo("FAILED");
            assertThat(slot.error()).isEqualTo("SECURITY_SCAN_ADMISSION_INTERRUPTED");
            assertThat(slot.runId()).isNull();
            assertThat(occurrences.claimSecurity(scan.getScheduledTaskId(), slot.slotKey(), Instant.EPOCH, 1,
                    "{}", "{}")).isNull();
            assertThatThrownBy(() -> bind(scan)).isInstanceOf(BusinessException.class)
                    .hasMessage("SCAN_RUN_BINDING_CONFLICT");
        }
        assertThat(admitSlot(11, 1800000060L).getStatus()).isEqualTo(HostSecurityScanStatus.PENDING);
    }

    @Test
    void refusesAnyRunOrSessionEvidenceAndInconsistentOrManualRecords() {
        var snapshot = admit(1, true);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                  content,content_truncated,events_json,finished) VALUES('r',?,'INTERRUPTED',1,0,'',FALSE,'[]',TRUE)
                """, snapshot.getAiSessionId());
        jdbc.update("INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status) VALUES('a','t',?,1,'UNKNOWN')",
                admit(2, true).getAiSessionId());
        jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status) VALUES('t2',?,7,'RUNNING')",
                admit(3, true).getAiSessionId());
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES(?,'user','existing')",
                admit(4, true).getAiSessionId());
        jdbc.update("UPDATE ai_schedule_occurrence SET run_id='other' WHERE id=?", admit(5, true).getOccurrenceId());
        jdbc.update("UPDATE ai_schedule_occurrence SET scan_id=999 WHERE id=?", admit(6, true).getOccurrenceId());
        jdbc.update("UPDATE ai_schedule_occurrence SET slot_key='different' WHERE id=?", admit(7, false).getOccurrenceId());
        jdbc.update("UPDATE host_security_scan_target SET last_task_id='work' WHERE scan_id=?", admit(8, true).getId());
        jdbc.update("UPDATE host_security_scan SET scan_type='MANUAL' WHERE id=?", admit(9, true).getId());
        var uncertain = admit(11, false);
        jdbc.update("INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state) VALUES(7,?,?,'UNKNOWN')",
                uncertain.getSubmissionKeyDigest(), uncertain.getRequestDigest());
        var clean = admit(10, true);
        recovery.captureAdmissions();
        recovery.recoverBatch();

        assertThat(jdbc.queryForList("SELECT id FROM host_security_scan WHERE status='FAILED'", Long.class))
                .containsExactly(clean.getId());
        assertThat(jdbc.queryForList("SELECT id FROM ai_schedule_occurrence WHERE state='FAILED'", String.class))
                .containsExactly(clean.getOccurrenceId());
    }

    @Test
    void startsOnlyWhenReadyAndPagesPastIneligibleAdmissions() {
        for (long id = 1; id <= 32; id++) admit(id, true);
        jdbc.update("UPDATE ai_chat_session SET message_count=1");
        var last = admit(33, true);
        recovery.captureAdmissions();
        when(availability.getReadinessState()).thenReturn(ReadinessState.REFUSING_TRAFFIC);
        recovery.recoverBatch();
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        recovery.recoverBatch();
        assertThat(scans.findById(last.getId()).orElseThrow().getStatus()).isEqualTo(HostSecurityScanStatus.PENDING);
        recovery.recoverBatch();
        assertThat(jdbc.queryForList("SELECT id FROM host_security_scan WHERE status='FAILED'", Long.class))
                .containsExactly(last.getId());
    }

    @Test
    void neverSweepsNewAdmissionsOrStealsAnActiveLeaseOrBinding() {
        var leased = admit(1, false);
        var bound = admit(2, true);
        var old = admit(3, true);
        recovery.captureAdmissions();
        var fresh = admit(4, true);
        recovery.captureAdmissions();
        bind(bound);
        try (var ignored = leases.acquire(leased.getAiSessionId())) {
            recovery.recoverBatch();
        }
        assertThat(scans.findById(old.getId()).orElseThrow().getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
        assertThat(scans.findById(bound.getId()).orElseThrow().getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        for (var scan : List.of(leased, fresh)) {
            assertThat(scans.findById(scan.getId()).orElseThrow().getStatus()).isEqualTo(HostSecurityScanStatus.PENDING);
        }
    }

    @Test
    void rollsBackAllReservationsAndTargetChangesOnLostOccurrenceWriteAndContinues() {
        var lost = admit(1, false);
        var next = admit(2, true);
        doNothing().when(occurrences).finishScan(eq(lost.getOccurrenceId()), eq("FAILED"), isNull(), anyString());
        recovery.captureAdmissions();
        recovery.recoverBatch();

        var pending = scans.findById(lost.getId()).orElseThrow();
        assertThat(pending.getStatus()).isEqualTo(HostSecurityScanStatus.PENDING);
        assertThat(pending.getActiveScheduleKey()).isEqualTo(lost.getActiveScheduleKey());
        assertThat(pending.getActiveSessionId()).isEqualTo(lost.getAiSessionId());
        assertThat(targets.findByScanId(lost.getId()).get(0).getState()).isEqualTo(HostSecurityScanTargetState.PENDING);
        assertThat(occurrences.list(1, 1).get(0).state()).isEqualTo("CLAIMED");
        assertThat(scans.findById(next.getId()).orElseThrow().getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
    }

    private void bind(HostSecurityScan scan) {
        new TransactionTemplate(manager).executeWithoutResult(tx ->
                lifecycle.bindInitialRun(scan.getId(), 7L, scan.getAiSessionId(), "run", "scheduler"));
    }

    private HostSecurityScan admit(long taskId, boolean sent) {
        jdbc.update("""
                INSERT INTO ai_scheduled_task(id,name,created_by,task_type,target_type,target_ids,cron_expression,enabled)
                VALUES(?,'plan',7,'SECURITY_SCAN','agent','host','0 * * * * *',TRUE)
                """, taskId);
        var scan = admitSlot(taskId, 1800000000L);
        if (sent) occurrences.sentScan(scan.getOccurrenceId(), scan.getId(), null);
        return scan;
    }

    private HostSecurityScan admitSlot(long taskId, long epoch) {
        String key = "security:" + taskId + ":" + epoch + ":v1";
        String id = occurrences.claimSecurity(taskId, key, Instant.ofEpochSecond(epoch), 1, "{}", "{}");
        String session = "scan_" + id;
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,7,'scan',0)", session);
        return lifecycle.admitScheduled(7L, "owner", session,
                new HostSecurityScanAdmissionWriter.ScheduleRef(taskId, 1, false), id, key, "{}", "{}",
                List.of(new HostSecurityScanAdmissionWriter.TargetGeneration("host", 1)), "scheduler").scan();
    }
}
