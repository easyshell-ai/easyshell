package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.report.HostSecurityReportSnapshotBuilder;
import com.easyshell.server.hostsecurity.report.HostSecurityReportTransactionService;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.support.MigratedH2TestSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import({HostSecurityReportTransactionService.class, HostSecurityReportSnapshotBuilder.class, SensitiveDataFilter.class})
class HostSecurityReportBatchTest extends MigratedH2TestSupport {
    @Autowired JdbcTemplate db;
    @Autowired EntityManagerFactory factory;
    @Autowired HostSecurityScanRepository scans;
    @Autowired HostSecurityFindingRepository findings;
    @Autowired HostSecurityObservationRepository observations;
    @Autowired HostSecurityStateEventRepository events;
    @Autowired HostSecurityReportTransactionService reports;
    @Autowired HostSecurityReportSnapshotBuilder snapshots;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach void scans() {
        db.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,submission_key_digest,
                        request_digest,status,request_snapshot_json)
                VALUES(41,'MANUAL',7,'first','first-key','digest','COMPLETED','{}'),
                      (42,'MANUAL',7,'second','second-key','digest','COMPLETED','{}')
                """);
    }

    @ParameterizedTest
    @CsvSource({"0,6", "1,9", "100,9", "500,9", "501,12"})
    void preparationAddsThreeStatementsPerFindingBatchAndCountsBeyondTheDisplayCap(int size, int statements)
            throws Exception {
        seedFindings(size);
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        var report = reports.prepare(41L, 7L);
        // Four fixed reads and two writes for a new report, plus the three batched reads.
        assertThat(stats.getPrepareStatementCount()).isEqualTo(statements);
        var root = json.readTree(report.getSnapshotJson());
        assertThat(root.at("/summary/findingCount").asInt()).isEqualTo(size);
        assertThat(root.at("/summary/observationCount").asInt()).isEqualTo(size);
        assertThat(root.at("/summary/findingsTruncated").asBoolean()).isEqualTo(size > 500);
        assertThat(root.path("findings").size()).isEqualTo(Math.min(size, 500));
    }

    @Test void orderedScanEvidenceAndFindingWideEventsMatchPerFindingSnapshotAndHashes() throws Exception {
        seedFindings(2);
        db.update("""
                INSERT INTO host_security_observation(id,finding_id,scan_id,source,evidence_summary,observed_at,
                        received_at,finding_revision)
                SELECT 10+x,1,41,'AI',CONCAT('evidence-',x),'2026-03-01','2026-03-02',0 FROM SYSTEM_RANGE(1,21)
                """);
        db.update("""
                INSERT INTO host_security_observation(id,finding_id,scan_id,source,evidence_summary,observed_at,
                        received_at,finding_revision)
                VALUES(40,1,42,'AI','foreign','2026-03-03','2026-03-03',0),
                      (41,1,NULL,'USER','unscoped','2026-03-04','2026-03-04',0),
                      (42,1,41,'AI','older','2026-01-01','2026-01-01',0)
                """);
        db.update("""
                INSERT INTO host_security_state_event(id,finding_id,to_disposition,source,reason,created_at)
                SELECT x,1,'OPEN','USER',CONCAT('review-',x),'2026-03-04' FROM SYSTEM_RANGE(1,51)
                """);
        db.update("""
                INSERT INTO host_security_state_event(id,finding_id,to_disposition,source,reason,created_at)
                VALUES(52,1,'OPEN','USER','earliest','2026-01-01'),(53,2,'OPEN','USER','second-only','2026-03-02')
                """);

        var first = observations.findByFindingIdOrderByReceivedAtDescIdDesc(1L).stream()
                .filter(row -> Long.valueOf(41L).equals(row.getScanId())).toList();
        var second = observations.findByFindingIdOrderByReceivedAtDescIdDesc(2L);
        var firstEvents = events.findByFindingIdOrderByCreatedAtAscIdAsc(1L);
        var secondEvents = events.findByFindingIdOrderByCreatedAtAscIdAsc(2L);
        assertThat(observations.findReportObservations(41L, List.of(1L)))
                .extracting(HostSecurityObservation::getId).containsExactlyElementsOf(
                        first.stream().map(HostSecurityObservation::getId).toList());
        assertThat(events.findReportEvents(List.of(1L)))
                .extracting(HostSecurityStateEvent::getId).containsExactlyElementsOf(
                        firstEvents.stream().map(HostSecurityStateEvent::getId).toList());

        var report = reports.prepare(41L, 7L);
        var root = json.readTree(report.getSnapshotJson());
        var expected = snapshots.build(scans.findById(41L).orElseThrow(), List.of(), findings.findAllById(List.of(1L, 2L)),
                Map.of(1L, first, 2L, second), Map.of(1L, firstEvents, 2L, secondEvents),
                StorageTime.parse(root.at("/report/generatedAt").asText()), 1);
        assertThat(report.getSnapshotJson()).isEqualTo(expected.json()).doesNotContain("foreign", "unscoped");
        assertThat(report.getSnapshotSha256()).isEqualTo(expected.sha256());
        assertThat(snapshots.sourceSha256(report.getSnapshotJson())).isEqualTo(expected.sourceSha256());
        assertThat(root.at("/summary/observationCount").asInt()).isEqualTo(24);
        assertThat(root.at("/findings/0/observationsTruncated").asBoolean()).isTrue();
        assertThat(root.at("/findings/0/stateEventsTruncated").asBoolean()).isTrue();
        assertThat(root.at("/findings/0/observations").size()).isEqualTo(20);
        assertThat(root.at("/findings/0/stateEvents").size()).isEqualTo(50);
        assertThat(reports.prepare(41L, 7L).getId()).isEqualTo(report.getId());

        var other = reports.prepare(42L, 7L);
        assertThat(other.getSnapshotJson()).contains("foreign", "review-51")
                .doesNotContain("evidence-", "second-only", "unscoped");
    }

    private void seedFindings(int size) {
        if (size == 0) return;
        db.update("""
                INSERT INTO host_security_finding(id,fingerprint,agent_id,generation,severity,type,confidence,
                        title,first_seen_at,last_seen_at,created_by)
                SELECT x,LPAD(CAST(x AS VARCHAR),64,'0'),'host',1,'HIGH','EXPOSURE','CONFIRMED',
                       CONCAT('finding-',x),'2026-02-01','2026-02-01',7 FROM SYSTEM_RANGE(1,?)
                """, size);
        db.update("""
                INSERT INTO host_security_observation(id,finding_id,scan_id,source,evidence_summary,observed_at,
                        received_at,finding_revision)
                SELECT id,id,41,'AI',CONCAT('initial-',id),'2026-02-01','2026-02-01',0 FROM host_security_finding
                """);
    }
}
