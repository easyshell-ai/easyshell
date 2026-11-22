package com.easyshell.server.hostsecurity;

import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.report.HostSecurityReportService;
import com.easyshell.server.hostsecurity.report.HostSecurityReportSnapshotBuilder;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityReportRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.security.ActiveUser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/** End-to-end H-4 proof through the real JPA/Flyway schema, renderer, storage and audit. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@DisplayName("H-4 report integration — READY PDF, idempotency, supplement and audited download")
class HostSecurityReportIntegrationTest {

    private static final Path REPORT_DIR = Path.of(System.getProperty("java.io.tmpdir"),
            "h4-report-integration-" + UUID.randomUUID());

    @DynamicPropertySource
    static void reportProperties(DynamicPropertyRegistry registry) {
        registry.add("easyshell.security.report-dir", REPORT_DIR::toString);
        registry.add("easyshell.security.report.font", HostSecurityPdfRendererTest::trueTypeCjkFont);
    }

    @MockitoBean
    private StringRedisTemplate stringRedisTemplate;

    @Autowired private HostSecurityScanRepository scans;
    @Autowired private HostSecurityScanTargetRepository targets;
    @Autowired private HostSecurityFindingRepository findings;
    @Autowired private HostSecurityObservationRepository observations;
    @Autowired private HostSecurityStateEventRepository stateEvents;
    @Autowired private HostSecurityReportRepository reports;
    @Autowired private HostSecurityReportService reportService;
    @Autowired private JdbcTemplate jdbc;

    @BeforeAll
    static void createDirectory() throws Exception {
        Files.createDirectories(REPORT_DIR);
    }

    @AfterAll
    static void removeDirectory() {
        try (var paths = Files.walk(REPORT_DIR)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    @Test
    @DisplayName("generation is READY with searchable Chinese, double-click is idempotent, supplement keeps old hash")
    void endToEndReportLifecycle() throws Exception {
        Fixture fixture = fixture("host-a");
        ActiveUser actor = new ActiveUser(7L, "alice");

        HostSecurityReport first = reportService.generate(fixture.scan(), actor, "127.0.0.1");
        assertThat(first.getStatus()).isEqualTo(HostSecurityReportStatus.READY);
        assertThat(first.getReportVersion()).isEqualTo(1);
        assertThat(first.getPdfSha256()).hasSize(64);
        assertThat(first.getSizeBytes()).isPositive();
        assertThat(first.getSnapshotSha256()).isEqualTo(
                HostSecurityReportSnapshotBuilder.sha256(first.getSnapshotJson()));

        byte[] firstPdf = reportService.download(reports.findById(first.getId()).orElseThrow(),
                actor, "127.0.0.1").bytes();
        try (PDDocument document = PDDocument.load(new ByteArrayInputStream(firstPdf))) {
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains("EasyShell 主机安全报告", "高危", "未授权管理接口", "第 1 /");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action='SECURITY_REPORT_DOWNLOAD' "
                + "AND resource_id=?", Integer.class, String.valueOf(first.getId()))).isEqualTo(1);

        HostSecurityReport replay = reportService.generate(fixture.scan(), actor, "127.0.0.1");
        assertThat(replay.getId()).isEqualTo(first.getId());
        assertThat(replay.getReportVersion()).isEqualTo(1);
        assertThat(reports.findByScanIdOrderByReportVersionDesc(fixture.scan().getId())).hasSize(1);

        HostSecurityObservation second = observation(fixture.finding().getId(), fixture.scan().getId(),
                "second observation after review");
        observations.save(second);
        HostSecurityReport supplement = reportService.generate(fixture.scan(), actor, "127.0.0.1");
        assertThat(supplement.getReportVersion()).isEqualTo(2);
        assertThat(supplement.getId()).isNotEqualTo(first.getId());
        assertThat(reports.findByScanIdOrderByReportVersionDesc(fixture.scan().getId())).hasSize(2);

        HostSecurityReport old = reports.findById(first.getId()).orElseThrow();
        assertThat(old.getSnapshotSha256()).isEqualTo(first.getSnapshotSha256());
        assertThat(old.getPdfSha256()).isEqualTo(first.getPdfSha256());
        assertThat(reportService.download(old, actor, "127.0.0.1").bytes()).isEqualTo(firstPdf);
    }

    @Test
    @DisplayName("two concurrent generations produce one report version and one renderer outcome")
    void concurrentGenerationCreatesOneVersion() throws Exception {
        Fixture fixture = fixture("host-b");
        ActiveUser actor = new ActiveUser(7L, "alice");
        var executor = Executors.newFixedThreadPool(2);
        try {
            List<Callable<HostSecurityReport>> calls = List.of(
                    () -> reportService.generate(fixture.scan(), actor, "127.0.0.1"),
                    () -> reportService.generate(fixture.scan(), actor, "127.0.0.1"));
            var results = executor.invokeAll(calls).stream().map(future -> {
                try {
                    return future.get();
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            }).toList();
            assertThat(results).hasSize(2);
            assertThat(results.get(0).getId()).isEqualTo(results.get(1).getId());
        } finally {
            executor.shutdownNow();
        }
        assertThat(reports.findByScanIdOrderByReportVersionDesc(fixture.scan().getId())).hasSize(1);
        assertThat(reports.findFirstByScanIdOrderByReportVersionDesc(fixture.scan().getId())
                .orElseThrow().getStatus()).isEqualTo(HostSecurityReportStatus.READY);
    }

    private Fixture fixture(String host) {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setActorUserId(7L);
        String session = "session-" + UUID.randomUUID();
        scan.setAiSessionId(session);
        scan.setActiveSessionId(session);
        scan.setSubmissionKeyDigest(hex64());
        scan.setRequestDigest(hex64());
        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        scan.setCoverage("COMPLETE");
        scan.setRequestSnapshotJson("{}");
        scan.setStartedAt(LocalDateTime.now().minusMinutes(5));
        scan.setFinishedAt(LocalDateTime.now());
        scans.saveAndFlush(scan);
        HostSecurityScanTarget target = new HostSecurityScanTarget(scan.getId(), host, 1L);
        target.setState(HostSecurityScanTargetState.COMPLETED);
        target.setLastSeenAt(LocalDateTime.now());
        targets.saveAndFlush(target);

        HostSecurityFinding finding = new HostSecurityFinding();
        finding.setFingerprint(UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", ""));
        finding.setAgentId(host);
        finding.setGeneration(1L);
        finding.setAssetKey("nginx");
        finding.setLocation("/admin");
        finding.setSeverity(HostSecuritySeverity.HIGH);
        finding.setType(HostSecurityFindingType.EXPOSURE);
        finding.setConfidence(HostSecurityConfidence.CONFIRMED);
        finding.setDisposition(HostSecurityDisposition.OPEN);
        finding.setTitle("未授权管理接口");
        finding.setDescription("管理接口匿名可访问。");
        finding.setAttackScenario("攻击者可直接读取配置。");
        finding.setFirstSeenAt(LocalDateTime.now().minusMinutes(4));
        finding.setLastSeenAt(LocalDateTime.now());
        finding.setCreatedBy(7L);
        findings.saveAndFlush(finding);

        observations.save(observation(finding.getId(), scan.getId(), "GET /admin 返回 200"));
        HostSecurityStateEvent event = new HostSecurityStateEvent();
        event.setFindingId(finding.getId());
        event.setToDisposition(HostSecurityDisposition.OPEN);
        event.setActorUserId(7L);
        event.setSource(HostSecurityObservationSource.AI);
        event.setReason("Finding registered");
        stateEvents.save(event);
        return new Fixture(scan, finding);
    }

    private static HostSecurityObservation observation(long findingId, long scanId, String summary) {
        HostSecurityObservation observation = new HostSecurityObservation();
        observation.setFindingId(findingId);
        observation.setScanId(scanId);
        observation.setSource(HostSecurityObservationSource.AI);
        observation.setEvidenceSummary(summary);
        observation.setObservedAt(LocalDateTime.now().minusMinutes(2));
        observation.setReceivedAt(LocalDateTime.now().minusMinutes(1));
        observation.setFindingRevision(0L);
        return observation;
    }

    private static String hex64() {
        return (UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "")).substring(0, 64);
    }

    private record Fixture(HostSecurityScan scan, HostSecurityFinding finding) {
    }
}
