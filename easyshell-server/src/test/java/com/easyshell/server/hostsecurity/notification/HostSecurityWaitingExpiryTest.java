package com.easyshell.server.hostsecurity.notification;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.AiScheduleOccurrenceService;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-3B waiting expiry — expired/cancelled wait becomes PARTIAL, never a retry")
class HostSecurityWaitingExpiryTest {

    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityScanTargetRepository targets = mock(HostSecurityScanTargetRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final HostSecurityScanAdmissionWriter writer = mock(HostSecurityScanAdmissionWriter.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final AiScheduleOccurrenceService occurrences = mock(AiScheduleOccurrenceService.class);

    private final List<HostSecurityNotificationEvent> published = new ArrayList<>();
    private final HostSecurityScanService scanService = new HostSecurityScanService(
            scans, targets, identities, writer, new ObjectMapper(), users, audit, sessions);

    private DriverManagerDataSource source;
    private JdbcTemplate jdbc;
    private HostSecurityWaitingExpiryService service;
    private HostSecurityScan scan;

    @BeforeEach
    void setup() {
        source = new DriverManagerDataSource("jdbc:h2:mem:waiting-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_chat_continuation(id VARCHAR(64) PRIMARY KEY,session_id VARCHAR(64),suspended_run_id VARCHAR(64),"
                + "state VARCHAR(16),wait_kind VARCHAR(24),wait_ref VARCHAR(64),expires_at TIMESTAMP,"
                + "created_at TIMESTAMP NULL)");
        jdbc.execute("CREATE TABLE ai_chat_question(id VARCHAR(64) PRIMARY KEY,state VARCHAR(16))");
        jdbc.execute("CREATE TABLE dispatch_confirmation(id VARCHAR(64) PRIMARY KEY,"
                + "pending_task_id VARCHAR(64),status VARCHAR(16),expires_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE ai_chat_run_snapshot(run_id VARCHAR(64) PRIMARY KEY,"
                + "session_id VARCHAR(64),finished BOOLEAN)");

        scanService.setEvents(event -> published.add((HostSecurityNotificationEvent) event));
        scanService.setOccurrences(occurrences);
        service = new HostSecurityWaitingExpiryService(scans, scanService, jdbc,
                new DataSourceTransactionManager(source), audit);

        scan = new HostSecurityScan();
        scan.setId(11L);
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setStatus(HostSecurityScanStatus.WAITING);
        scan.setActorUserId(7L);
        scan.setAiSessionId("scan_5_7");
        scan.setOccurrenceId("occ-1");
        scan.setScheduledTaskId(5L);
        when(scans.findById(11L)).thenReturn(Optional.of(scan));
        when(scans.lockById(11L)).thenReturn(Optional.of(scan));
        when(scans.findTop50ByStatusOrderByUpdatedAtAsc(HostSecurityScanStatus.WAITING))
                .thenReturn(List.of(scan));
        when(targets.findByScanId(11L)).thenReturn(List.of());
        when(scans.saveAndFlush(any(HostSecurityScan.class))).thenAnswer(invocation -> invocation.getArgument(0));
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);
    }

    @Test
    @DisplayName("expired question closes the scan as PARTIAL, records WAITING_EXPIRED and notifies once")
    void expiredQuestionBecomesPartial() {
        continuation("WAITING", "QUESTION", "q1", StorageTime.now().minusMinutes(1));
        jdbc.update("INSERT INTO ai_chat_question(id,state) VALUES('q1','PENDING')");

        assertThat(service.expireIfOverdue(11L)).isTrue();
        assertThat(service.expireIfOverdue(11L)).isFalse();

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.PARTIAL);
        verify(occurrences).waitingExpiredScan("occ-1", "QUESTION_EXPIRED");
        verify(occurrences, times(1)).waitingExpiredScan(anyString(), anyString());
        assertThat(published).hasSize(1);
        HostSecurityNotificationEvent event = published.get(0);
        assertThat(event.eventType()).isEqualTo(HostSecurityNotificationEvent.SCAN_PARTIAL);
        assertThat(event.dedupeKey()).isEqualTo("scan:11:waiting-expired");
        assertThat(event.severity()).isEqualTo(com.easyshell.server.hostsecurity.model.HostSecuritySeverity.HIGH);
        assertThat(event.summary()).contains("等待确认过期");
        verify(audit).log(eq(7L), isNull(), eq("SECURITY_SCAN_WAITING_EXPIRED"),
                eq("host_security_scan"), eq("11"), contains("QUESTION_EXPIRED"),
                eq("waiting-expiry"), eq("failure"));
    }

    @Test
    @DisplayName("a cancelled continuation is a waiting expiry, not a rescan")
    void cancelledContinuationExpires() {
        continuation("CANCELLED", "QUESTION", "q1", LocalDateTime.now().plusMinutes(10));

        assertThat(service.expireIfOverdue(11L)).isTrue();

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.PARTIAL);
        verify(occurrences).waitingExpiredScan("occ-1", "CONTINUATION_CANCELLED");
        assertThat(published).extracting(HostSecurityNotificationEvent::eventType)
                .containsExactly(HostSecurityNotificationEvent.SCAN_PARTIAL);
    }

    @Test
    @DisplayName("expired risk confirmation is never extended or approved")
    void expiredRiskConfirmationExpires() {
        continuation("WAITING", "RISK_CONFIRMATION", "pending-1", LocalDateTime.now().plusMinutes(10));
        confirmation("pending", LocalDateTime.now().minusMinutes(1));

        assertThat(service.expireIfOverdue(11L)).isTrue();

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.PARTIAL);
        verify(occurrences).waitingExpiredScan("occ-1", "CONFIRMATION_EXPIRED");
        verifyNoInteractions(writer);
    }

    @Test
    @DisplayName("a pending confirmation before its local deadline stays waiting")
    void pendingRiskConfirmationBeforeDeadlineStaysWaiting() {
        continuation("WAITING", "RISK_CONFIRMATION", "pending-1", LocalDateTime.now().plusMinutes(10));
        confirmation("pending", LocalDateTime.now().plusMinutes(10));

        assertThat(service.expireIfOverdue(11L)).isFalse();

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.WAITING);
        assertThat(published).isEmpty();
        verifyNoInteractions(occurrences);
    }

    @Test
    @DisplayName("a rejected confirmation is never approved by the waiting sweep")
    void rejectedRiskConfirmationExpires() {
        continuation("WAITING", "RISK_CONFIRMATION", "pending-1", LocalDateTime.now().plusMinutes(10));
        confirmation("rejected", LocalDateTime.now().plusMinutes(10));

        assertThat(service.expireIfOverdue(11L)).isTrue();

        verify(occurrences).waitingExpiredScan("occ-1", "CONFIRMATION_REJECTED");
    }

    @Test
    @DisplayName("an approved confirmation is owned by the existing resume path, not this sweep")
    void approvedRiskConfirmationIsNotExpiredHere() {
        continuation("WAITING", "RISK_CONFIRMATION", "pending-1", LocalDateTime.now().minusMinutes(1));
        confirmation("approved", LocalDateTime.now().minusMinutes(1));

        assertThat(service.expireIfOverdue(11L)).isFalse();

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.WAITING);
        verifyNoInteractions(occurrences);
    }

    @Test
    @DisplayName("an answered READY continuation is not expired; its run end still needs evidence")
    void answeredContinuationIsNotExpired() {
        continuation("READY", "QUESTION", "q1", LocalDateTime.now().minusMinutes(1));

        assertThat(service.expireIfOverdue(11L)).isFalse();
        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.WAITING);
        assertThat(published).isEmpty();
        verifyNoInteractions(occurrences);

        scanService.closeScheduled(11L, HostSecurityScanStatus.COMPLETED,
                "chat-run:COMPLETED", "chat-event");

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
        assertThat(published).extracting(HostSecurityNotificationEvent::eventType)
                .containsExactly(HostSecurityNotificationEvent.SCAN_FAILED);
    }

    @Test
    @DisplayName("a RESUMING continuation is not expired by the waiting sweep")
    void resumingContinuationIsNotExpired() {
        continuation("RESUMING", "QUESTION", "q1", LocalDateTime.now().minusMinutes(1));

        assertThat(service.expireIfOverdue(11L)).isFalse();

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.WAITING);
        assertThat(published).isEmpty();
        verifyNoInteractions(occurrences);
    }

    @Test
    @DisplayName("a question already EXPIRED closes the wait even if the continuation deadline is future")
    void expiredQuestionStateExpires() {
        continuation("WAITING", "QUESTION", "q1", StorageTime.now().plusMinutes(10));
        jdbc.update("INSERT INTO ai_chat_question(id,state) VALUES('q1','EXPIRED')");

        assertThat(service.expireIfOverdue(11L)).isTrue();

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.PARTIAL);
        verify(occurrences).waitingExpiredScan("occ-1", "QUESTION_EXPIRED");
    }

    @Test
    @DisplayName("a live question with a future deadline stays waiting")
    void activeWaitingQuestionStaysWaiting() {
        continuation("WAITING", "QUESTION", "q1", StorageTime.now().plusMinutes(10));
        jdbc.update("INSERT INTO ai_chat_question(id,state) VALUES('q1','PENDING')");

        assertThat(service.expireIfOverdue(11L)).isFalse();

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.WAITING);
        assertThat(published).isEmpty();
        verifyNoInteractions(occurrences);
    }

    @Test
    @DisplayName("missing continuation with an active run is a transient start, not an expiry")
    void missingContinuationWithActiveRunDoesNotExpire() {
        jdbc.update("INSERT INTO ai_chat_run_snapshot(run_id,session_id,finished) "
                + "VALUES('run-1','scan_5_7',FALSE)");

        assertThat(service.expireIfOverdue(11L)).isFalse();

        assertThat(scan.getStatus()).isEqualTo(HostSecurityScanStatus.WAITING);
        assertThat(published).isEmpty();
    }

    @Test
    @DisplayName("missing continuation with no run is an orphaned wait and expires once")
    void missingContinuationWithoutRunExpires() {
        assertThat(service.expireIfOverdue(11L)).isTrue();
        assertThat(service.expireIfOverdue(11L)).isFalse();

        verify(occurrences).waitingExpiredScan("occ-1", "NO_ACTIVE_CONTINUATION");
        assertThat(published).hasSize(1);
    }

    private void continuation(String state, String waitKind, String waitRef, LocalDateTime expiresAt) {
        jdbc.update("INSERT INTO ai_chat_continuation(id,session_id,state,wait_kind,wait_ref,expires_at) "
                        + "VALUES(?,?,?,?,?,?)", "cont-1", "scan_5_7", state, waitKind, waitRef,
                Timestamp.valueOf(expiresAt));
    }

    private void confirmation(String status, LocalDateTime expiresAt) {
        jdbc.update("INSERT INTO dispatch_confirmation(id,pending_task_id,status,expires_at) "
                        + "VALUES('c1','pending-1',?,?)", status, Timestamp.valueOf(expiresAt));
    }
}
