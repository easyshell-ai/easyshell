package com.easyshell.server.hostsecurity;

import com.easyshell.server.hostsecurity.report.HostSecurityPdfRenderer;
import com.easyshell.server.hostsecurity.report.HostSecurityReportSnapshotBuilder;
import com.easyshell.server.hostsecurity.report.ReportRenderException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

@DisplayName("H-4 PDF renderer — searchable Chinese, pages, footer and explicit font failures")
class HostSecurityPdfRendererTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("generates a searchable Chinese PDF with title, severity, evidence and page footer")
    void rendersSearchableChinesePdf() throws Exception {
        HostSecurityPdfRenderer renderer = new HostSecurityPdfRenderer(trueTypeCjkFont());
        byte[] pdf = renderer.render(snapshot(1));

        assertThat(pdf.length).isGreaterThan(1000);
        assertThat(sha256(pdf)).hasSize(64);
        try (PDDocument document = PDDocument.load(new ByteArrayInputStream(pdf))) {
            String text = new PDFTextStripper().getText(document);
            assertThat(text.lines().map(String::strip).toList()).anyMatch(line -> line.startsWith("host-a"));
            assertThat(text).contains("EasyShell 主机安全报告")
                    .contains("扫描 #42")
                    .contains("一、执行摘要")
                    .contains("高危")
                    .contains("未授权管理接口")
                    .contains("证据摘要")
                    .contains("未提供自动验证")
                    .contains("第 1 /")
                    .contains("已处理");
            assertThat(document.getDocumentInformation().getTitle())
                    .isEqualTo("EasyShell 主机安全报告 #42");
            assertThat(document.getNumberOfPages()).isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    @DisplayName("long reports paginate and each page carries its own footer number")
    void longReportPaginates() throws Exception {
        HostSecurityPdfRenderer renderer = new HostSecurityPdfRenderer(trueTypeCjkFont());
        byte[] pdf = renderer.render(snapshot(80));
        try (PDDocument document = PDDocument.load(new ByteArrayInputStream(pdf))) {
            int pages = document.getNumberOfPages();
            assertThat(pages).isGreaterThan(1);
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(2);
            stripper.setEndPage(2);
            assertThat(stripper.getText(document)).contains("第 2 / " + pages + " 页");
            stripper.setStartPage(pages);
            stripper.setEndPage(pages);
            assertThat(stripper.getText(document)).contains("第 " + pages + " / " + pages + " 页");
        }
    }

    @Test
    @DisplayName("a missing font fails the report; no fake PDF is produced")
    void missingFontFails() {
        HostSecurityPdfRenderer renderer = new HostSecurityPdfRenderer(
                "/tmp/easyshell-no-such-report-font.ttc");
        assertThatThrownBy(() -> renderer.render(snapshot(1)))
                .isInstanceOf(ReportRenderException.class)
                .hasMessageContaining("FONT_MISSING");
    }

    @Test
    @DisplayName("a CFF/OpenType collection is rejected with an explicit FONT_UNSUPPORTED reason")
    void cffCollectionFailsExplicitly() {
        Path noto = Path.of("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc");
        if (!Files.isRegularFile(noto)) return;
        HostSecurityPdfRenderer renderer = new HostSecurityPdfRenderer(noto.toString());
        assertThatThrownBy(() -> renderer.render(snapshot(1)))
                .isInstanceOf(ReportRenderException.class)
                .hasMessageContaining("FONT_UNSUPPORTED");
    }

    @Test
    @DisplayName("an empty snapshot is refused, never rendered as a blank success")
    void emptySnapshotFails() {
        HostSecurityPdfRenderer renderer = new HostSecurityPdfRenderer(trueTypeCjkFont());
        assertThatThrownBy(() -> renderer.render(" "))
                .isInstanceOf(ReportRenderException.class)
                .hasMessageContaining("SNAPSHOT_MISSING");
    }

    static String trueTypeCjkFont() {
        for (String candidate : List.of(
                "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc",
                "/usr/share/fonts/truetype/droid/DroidSansFallbackFull.ttf")) {
            if (Files.isRegularFile(Path.of(candidate))) return candidate;
        }
        fail("No TrueType CJK font available for the PDF renderer test");
        return null;
    }

    private static String snapshot(int findingCount) throws Exception {
        ObjectNode root = JSON.createObjectNode();
        root.put("schemaVersion", 1);
        ObjectNode report = root.putObject("report");
        report.put("version", 3);
        report.put("generatedAt", "2026-11-22T10:00:00.123456");
        report.put("rendererVersion", HostSecurityReportSnapshotBuilder.RENDERER_VERSION);
        report.put("sourceSha256", "a".repeat(64));
        ObjectNode scan = root.putObject("scan");
        scan.put("id", 42);
        scan.put("type", "MANUAL");
        scan.put("status", "COMPLETED");
        scan.put("coverage", "COMPLETE");
        scan.put("createdAt", "2026-11-22T09:30:00");
        scan.put("startedAt", "2026-11-22T09:31:00");
        scan.put("finishedAt", "2026-11-22T09:59:00");
        ObjectNode summary = root.putObject("summary");
        summary.put("targetCount", 1);
        summary.put("findingCount", findingCount);
        summary.put("observationCount", findingCount);
        summary.put("findingsTruncated", false);
        ObjectNode bySeverity = summary.putObject("bySeverity");
        bySeverity.put("HIGH", findingCount);
        bySeverity.put("MEDIUM", 0);
        bySeverity.put("LOW", 0);
        summary.putObject("byDisposition").put("OPEN", findingCount);
        summary.put("unresolvedCount", findingCount);
        ArrayNode targets = root.putArray("targets");
        targets.addObject().put("agentId", "host-a").put("generation", 3)
                .put("state", "COMPLETED").put("lastSeenAt", "2026-11-22T09:58:00");
        ArrayNode findings = root.putArray("findings");
        for (int index = 0; index < findingCount; index++) {
            ObjectNode finding = findings.addObject();
            finding.put("id", 100 + index);
            finding.put("fingerprint", "f".repeat(64));
            finding.put("agentId", "host-a");
            finding.put("generation", 3);
            finding.put("assetKey", "nginx");
            finding.put("location", "/admin");
            finding.put("severity", "HIGH");
            finding.put("type", "EXPOSURE");
            finding.put("confidence", "CONFIRMED");
            finding.put("disposition", "OPEN");
            finding.put("title", "未授权管理接口 " + index);
            finding.put("description", "管理接口匿名可访问，建议立即限制来源并增加认证。".repeat(3));
            finding.put("attackScenario", "攻击者可直接调用管理接口并读取配置。");
            finding.put("firstSeenAt", "2026-11-22T09:40:00");
            finding.put("lastSeenAt", "2026-11-22T09:50:00");
            finding.putNull("resolvedAt");
            finding.putNull("acceptedUntil");
            finding.put("revision", 1);
            finding.put("verificationProvided", false);
            finding.put("remediationProvided", false);
            finding.putArray("references");
            finding.putArray("cves");
            finding.put("observationsTruncated", false);
            finding.putArray("observations").addObject()
                    .put("id", 1).put("source", "AI").put("receivedAt", "2026-11-22T09:45:00")
                    .put("late", false).putNull("resultCode").put("findingRevision", 1)
                    .putNull("taskId").putNull("jobId")
                    .put("evidenceSummary", "GET /admin 返回 200，页面包含管理入口。");
            finding.put("stateEventsTruncated", false);
            finding.putArray("stateEvents").addObject()
                    .put("id", 1).putNull("from").put("to", "OPEN").putNull("actorUserId")
                    .put("source", "AI").put("reason", "已处理").put("createdAt", "2026-11-22T09:45:00");
        }
        ArrayNode limitations = root.putArray("limitations");
        limitations.add("部分风险未提供自动验证，需要人工确认。");
        return JSON.writeValueAsString(root);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
