package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecurityLaunchState;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("H-1 query service — no-script LOW information is visible everywhere")
class HostSecurityQueryServiceTest {

    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityScanTargetRepository targets = mock(HostSecurityScanTargetRepository.class);
    private final HostSecurityFindingRepository findings = mock(HostSecurityFindingRepository.class);
    private final HostSecurityObservationRepository observations = mock(HostSecurityObservationRepository.class);
    private final HostSecurityStateEventRepository stateEvents = mock(HostSecurityStateEventRepository.class);
    private final HostSecurityQueryService service = new HostSecurityQueryService(
            scans, targets, findings, observations, stateEvents, new ObjectMapper());

    @Test
    void restartedScanDetailVerifiesReceiptsWithoutReplayingOrRepairingCachedDelivery() {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        var seed = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        for (long id = 11; id <= 14; id++) {
            seed.update("""
                    INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,submission_key_digest,
                            request_digest,status,request_snapshot_json,notification_state)
                    VALUES(?,'MANUAL',7,?,?,'digest','COMPLETED','{}','DELIVERED')
                    """, id, "session-" + id, "scan-key-" + id);
        }
        String insert = """
                INSERT INTO host_security_notification(scan_id,event_id,dedupe_key,channel,severity,event_type,
                        status,attempt,delivery_receipt_json)
                VALUES(?,?,?,'telegram','HIGH','FINDING_NEW','DELIVERED',1,?)
                """;
        seed.update(insert, 11L, "legacy", "legacy", null);
        String full = """
                {"channel":"telegram","outcome":"DELIVERED","targets":1,"counts":{"DELIVERED":1}}
                """;
        seed.update(insert, 12L, "full", "full", full);
        for (int i = 0; i < 20; i++) seed.update(insert, 13L, "event-" + i, "event-" + i, full);
        seed.update(insert, 13L, "mixed", "mixed", """
                {"channel":"telegram","outcome":"DELIVERED","targets":2,"counts":{"DELIVERED":1,"UNKNOWN":1}}
                """);
        seed.execute("SHUTDOWN");

        var db = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        try {
            var detail = new HostSecurityQueryService(scans, targets, findings, observations, stateEvents, new ObjectMapper());
            detail.setJdbc(db);
            var stored = db.query("""
                    SELECT id,ai_session_id,notification_state FROM host_security_scan
                    WHERE id BETWEEN 11 AND 14 ORDER BY id
                    """, (rs, i) -> {
                var scan = scan();
                scan.setId(rs.getLong(1));
                scan.setAiSessionId(rs.getString(2));
                scan.setNotificationState(rs.getString(3));
                return scan;
            });
            assertThat(stored).extracting(HostSecurityScan::getNotificationState).containsOnly("DELIVERED");
            db.execute("SET QUERY_STATISTICS TRUE");
            assertThat(stored).extracting(scan -> detail.scanDetail(scan, 7L).notificationState())
                    .containsExactly("UNKNOWN", "DELIVERED", "PARTIAL", "UNKNOWN");
            assertThat(db.queryForObject("""
                    SELECT SUM(execution_count) FROM information_schema.query_statistics
                    WHERE LOWER(sql_statement) LIKE '%from host_security_notification%'
                      AND LOWER(sql_statement) NOT LIKE '%query_statistics%'
                    """, Long.class)).isEqualTo(4L);
            assertThat(db.queryForList("""
                    SELECT sql_statement FROM information_schema.query_statistics
                    WHERE REGEXP_LIKE(UPPER(TRIM(sql_statement)), '^(INSERT|UPDATE|DELETE|MERGE|REPLACE)')
                    """, String.class)).isEmpty();
            assertThat(db.queryForObject("SELECT notification_state FROM host_security_scan WHERE id=11", String.class))
                    .isEqualTo("DELIVERED");
            verifyNoInteractions(scans, findings, stateEvents);
        } finally {
            db.execute("SHUTDOWN");
        }
    }

    @Test
    void unavailableNotificationEvidenceCannotConfirmCachedSuccess() {
        var scan = scan();
        scan.setNotificationState("DELIVERED");
        assertThat(service.scanDetail(scan, 7L).notificationState()).isEqualTo("UNKNOWN");
    }

    @Test
    void aSessionRunAloneNeverSuppliesTheInvestigationRunOrItsControls() {
        var scan = pending();
        var runs = mock(AiChatRuns.class);
        service.setChatRuns(runs);
        when(runs.activeRunId("session-1")).thenReturn("still-registering");
        assertUnknown(scan);
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        assertUnknown(scan);
        scan.setStatus(HostSecurityScanStatus.CANCELLED);
        scan.setActiveSessionId(null);
        var closed = service.scanDetail(scan, 7L);
        assertThat(closed.aiRunId()).isNull();
        assertThat(closed.canStop()).isFalse();
    }

    @Test
    void pendingSubmissionRequiresTheSamePersistedRunAndSessionAndOnlyTheOwnerCanStopIt() {
        var scan = pending();
        var ledger = mock(AiChatSubmissionRepository.class);
        service.setSubmissions(ledger);
        when(ledger.find(eq(7L), any())).thenReturn(Optional.of(
                new AiChatSubmissionRepository.Entry("request", "ASSOCIATED", "run", "session-1")));
        assertUnknown(scan);
        scan.setAiRunId("other");
        assertUnknown(scan);
        scan.setAiRunId("run");
        scan.setActiveSessionId("another");
        assertUnknown(scan);
        scan.setAiSessionId("another");
        assertUnknown(scan);
        scan.setAiSessionId("session-1");
        scan.setActiveSessionId("session-1");
        var owner = service.scanDetail(scan, 7L);
        assertThat(owner.launchState()).isEqualTo(HostSecurityLaunchState.SUBMITTED);
        assertThat(owner.aiRunId()).isEqualTo("run");
        assertThat(owner.canStart()).isFalse();
        assertThat(owner.canStop()).isTrue();
        assertThat(service.scanDetail(scan, 8L).canStop()).isFalse();

        scan.setStatus(HostSecurityScanStatus.WAITING);
        scan.setAiRunId("successor");
        var resumed = service.scanDetail(scan, 7L);
        assertThat(resumed.launchState()).isEqualTo(HostSecurityLaunchState.STARTED);
        assertThat(resumed.aiRunId()).isEqualTo("successor");
        assertThat(resumed.canStop()).isTrue();
    }

    private static HostSecurityScan pending() {
        var scan = scan();
        scan.setActiveSessionId(scan.getAiSessionId());
        scan.setStatus(HostSecurityScanStatus.PENDING);
        scan.setStartedAt(null);
        scan.setFinishedAt(null);
        return scan;
    }

    private void assertUnknown(HostSecurityScan scan) {
        var detail = service.scanDetail(scan, 7L);
        assertThat(detail.launchState()).isEqualTo(HostSecurityLaunchState.UNKNOWN);
        assertThat(detail.aiRunId()).isNull();
        assertThat(detail.canStart()).isFalse();
        assertThat(detail.canStop()).isFalse();
        assertThat(detail.canResume()).isFalse();
    }

    @Test
    @DisplayName("CVE references aggregate into the vulnerability library without inventing matches")
    void vulnerabilityLibraryAggregatesCvesAndHosts() {
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(
                new org.springframework.jdbc.datasource.DriverManagerDataSource(
                        "jdbc:h2:mem:vuln_" + java.util.UUID.randomUUID().toString().replace("-", "")
                                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE host_security_finding (id BIGINT, title VARCHAR(512), severity VARCHAR(16),"
                + "agent_id VARCHAR(64), references_json LONGTEXT, last_seen_at TIMESTAMP)");
        jdbc.update("INSERT INTO host_security_finding VALUES (1,'OpenSSL CVE-2024-12345','HIGH','host-a',"
                + "'[{\"label\":\"CVE-2024-12345\",\"url\":\"https://example.test\"}]',NOW())");
        jdbc.update("INSERT INTO host_security_finding VALUES (2,'OpenSSL CVE-2024-12345','MEDIUM','host-b',NULL,NOW())");
        jdbc.update("INSERT INTO host_security_finding VALUES (3,'No CVE here','LOW','host-c',NULL,NOW())");
        service.setJdbc(jdbc);

        var items = service.vulnerabilities(null, null, 100);

        assertThat(items).hasSize(1);
        assertThat(items.get(0).cve()).isEqualTo("CVE-2024-12345");
        assertThat(items.get(0).severity()).isEqualTo(HostSecuritySeverity.HIGH);
        assertThat(items.get(0).findingCount()).isEqualTo(2);
        assertThat(items.get(0).hostCount()).isEqualTo(2);
        assertThat(items.get(0).referenceUrl()).contains("nvd.nist.gov");
    }

    @Test
    @DisplayName("LOW + INFORMATION appears in list, detail and overview with null script/result fields")
    void lowInformationIsReadableAndCounted() {
        HostSecurityFinding finding = finding();
        when(findings.search(isNull(), isNull(), isNull(), isNull(), isNull(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(finding), PageRequest.of(0, 20), 1));

        var page = service.findings(null, null, null, null, null, 0, 20);
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).severity()).isEqualTo(HostSecuritySeverity.LOW);
        assertThat(page.items().get(0).type()).isEqualTo(HostSecurityFindingType.INFORMATION);
        assertThat(page.items().get(0).title()).isEqualTo("Listening port reminder");

        HostSecurityObservation observation = new HostSecurityObservation();
        observation.setId(200L);
        observation.setFindingId(100L);
        observation.setSource(HostSecurityObservationSource.AI);
        observation.setEvidenceSummary("ss showed the listener");
        observation.setObservedAt(LocalDateTime.now());
        observation.setReceivedAt(LocalDateTime.now());
        observation.setFindingRevision(0L);
        observation.setResultCode(null);
        when(observations.findByFindingIdOrderByReceivedAtDescIdDesc(100L)).thenReturn(List.of(observation));
        when(stateEvents.findByFindingIdOrderByCreatedAtAscIdAsc(100L)).thenReturn(List.of());

        var detail = service.findingDetail(finding);
        assertThat(detail.severity()).isEqualTo(HostSecuritySeverity.LOW);
        assertThat(detail.type()).isEqualTo(HostSecurityFindingType.INFORMATION);
        assertThat(detail.verification()).isNull();
        assertThat(detail.remediation()).isNull();
        assertThat(detail.references()).isNull();
        assertThat(detail.observations()).hasSize(1);
        assertThat(detail.observations().get(0).taskId()).isNull();
        assertThat(detail.observations().get(0).resultCode()).isNull();
        assertThat(detail.toString()).doesNotContain("echo", "scriptContent", "execute");

        when(findings.count()).thenReturn(1L);
        when(findings.countGroupedBySeverity()).thenReturn(List.<Object[]>of(new Object[]{HostSecuritySeverity.LOW, 1L}));
        when(findings.countGroupedByDisposition()).thenReturn(List.<Object[]>of(new Object[]{HostSecurityDisposition.OPEN, 1L}));
        when(scans.countByStatusIn(any())).thenReturn(0L);

        var overview = service.overview();
        assertThat(overview.totalFindings()).isEqualTo(1);
        assertThat(overview.unresolvedFindings()).isEqualTo(1);
        assertThat(overview.bySeverity()).containsEntry("LOW", 1L);
        assertThat(overview.byDisposition()).containsEntry("OPEN", 1L);
    }

    @Test
    @DisplayName("scan list is newest-first, bounded and includes batch target/finding counts")
    void scanListIsBoundedAndCounted() {
        HostSecurityScan scan = scan();
        when(scans.search(isNull(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(scan), PageRequest.of(0, 200), 1));
        when(targets.countByScanIdIn(List.of(11L)))
                .thenReturn(List.<Object[]>of(new Object[]{11L, 2L}));
        when(observations.countDistinctFindingIdsByScanIds(List.of(11L)))
                .thenReturn(List.<Object[]>of(new Object[]{11L, 3L}));

        var page = service.scans(null, null, 0, 500, 7L);

        assertThat(page.items()).hasSize(1);
        assertThat(page.page()).isZero();
        assertThat(page.size()).isEqualTo(200);
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items().get(0).id()).isEqualTo(11L);
        assertThat(page.items().get(0).status()).isEqualTo(HostSecurityScanStatus.COMPLETED);
        assertThat(page.items().get(0).targetCount()).isEqualTo(2L);
        assertThat(page.items().get(0).findingCount()).isEqualTo(3L);

        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(scans).search(isNull(), pageable.capture());
        assertThat(pageable.getValue().getPageNumber()).isZero();
        assertThat(pageable.getValue().getPageSize()).isEqualTo(200);
        assertThat(pageable.getValue().getSort().getOrderFor("createdAt").getDirection())
                .isEqualTo(Sort.Direction.DESC);
        assertThat(pageable.getValue().getSort().getOrderFor("id").getDirection())
                .isEqualTo(Sort.Direction.DESC);
    }

    @Test
    @DisplayName("scan list status filter is typed and empty results are not an error")
    void scanListFiltersStatusAndHandlesEmpty() {
        when(scans.search(eq(HostSecurityScanStatus.CANCELLED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));

        var page = service.scans("cancelled", null, 0, 20, 7L);

        assertThat(page.items()).isEmpty();
        assertThat(page.total()).isZero();
        verify(scans).search(eq(HostSecurityScanStatus.CANCELLED), any(Pageable.class));
        verify(targets, never()).countByScanIdIn(any());
        verify(observations, never()).countDistinctFindingIdsByScanIds(any());
    }

    @Test
    @DisplayName("unknown scan status is a 400 before any repository query")
    void scanListRejectsUnknownStatus() {
        assertThatThrownBy(() -> service.scans("not-a-status", null, 0, 20, 7L))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);
        verifyNoInteractions(scans, targets, observations);
    }

    private static HostSecurityScan scan() {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(11L);
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setActorUserId(7L);
        scan.setAiSessionId("session-1");
        scan.setActiveSessionId(null);
        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        scan.setCoverage("NOT_STARTED");
        scan.setCreatedAt(LocalDateTime.now().minusMinutes(5));
        scan.setStartedAt(LocalDateTime.now().minusMinutes(4));
        scan.setFinishedAt(LocalDateTime.now());
        return scan;
    }

    private static HostSecurityFinding finding() {
        HostSecurityFinding finding = new HostSecurityFinding();
        finding.setId(100L);
        finding.setFingerprint("a".repeat(64));
        finding.setAgentId("host-1");
        finding.setGeneration(3L);
        finding.setSeverity(HostSecuritySeverity.LOW);
        finding.setType(HostSecurityFindingType.INFORMATION);
        finding.setConfidence(HostSecurityConfidence.CONFIRMED);
        finding.setDisposition(HostSecurityDisposition.OPEN);
        finding.setTitle("Listening port reminder");
        finding.setDescription("No script is available");
        finding.setFirstSeenAt(LocalDateTime.now().minusDays(1));
        finding.setLastSeenAt(LocalDateTime.now());
        finding.setCreatedBy(7L);
        finding.setVersion(0L);
        return finding;
    }
}
