package com.easyshell.server.hostsecurity.report;

import com.easyshell.server.common.time.StorageTime;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.fontbox.ttf.CmapLookup;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeCollection;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Searchable PDF renderer built on PDFBox 2.0.37. The CJK font must contain TrueType (glyf)
 * outlines: PDFBox 2.0 cannot embed OpenType/CFF fonts such as NotoSansCJK-Regular.ttc. A
 * missing, unreadable or CFF-only font fails the report with an explicit FONT_* reason; this
 * class never substitutes a silent fallback or produces a partial PDF.
 */
@Component
public class HostSecurityPdfRenderer {
    public static final String VERSION = HostSecurityReportSnapshotBuilder.RENDERER_VERSION;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter OUTPUT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'");
    private static final int MAX_PAGES = 250;
    private static final String FONT_DEFAULT =
            "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc";

    private final String fontPath;

    public HostSecurityPdfRenderer(@Value("${easyshell.security.report.font:" + FONT_DEFAULT + "}")
                                   String fontPath) {
        this.fontPath = fontPath == null || fontPath.isBlank() ? FONT_DEFAULT : fontPath;
    }

    public byte[] render(String snapshotJson) {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            throw new ReportRenderException("SNAPSHOT_MISSING: report snapshot is empty");
        }
        JsonNode root;
        try {
            root = JSON.readTree(snapshotJson);
        } catch (IOException invalid) {
            throw new ReportRenderException("SNAPSHOT_INVALID: report snapshot is not valid JSON", invalid);
        }
        if (!root.isObject()) {
            throw new ReportRenderException("SNAPSHOT_INVALID: report snapshot root is not an object");
        }
        try (PDDocument document = new PDDocument()) {
            FontHandle fonts = loadFont(document);
            try {
                ByteArrayOutputStream output = new ByteArrayOutputStream(128 * 1024);
                writeDocument(document, fonts.font(), fonts.trueTypeFont(), root, snapshotJson);
                document.getDocumentInformation().setProducer(VERSION);
                document.save(output);
                if (output.size() > HostSecurityReportStorage.MAX_PDF_BYTES) {
                    throw new ReportRenderException("PDF_TOO_LARGE: rendered PDF exceeds the size limit");
                }
                return output.toByteArray();
            } finally {
                fonts.close();
            }
        } catch (ReportRenderException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new ReportRenderException("PDF_RENDER_FAILED: " + safeMessage(failure), failure);
        }
    }

    private void writeDocument(PDDocument document, PDType0Font font, TrueTypeFont trueTypeFont,
                               JsonNode root, String snapshotJson) throws IOException {
        JsonNode scan = root.path("scan");
        JsonNode summary = root.path("summary");
        JsonNode report = root.path("report");
        JsonNode findings = root.path("findings");
        JsonNode targets = root.path("targets");
        JsonNode limitations = root.path("limitations");
        long scanId = scan.path("id").asLong();

        setMetadata(document, scanId, report);
        Canvas canvas = new Canvas(document, font, trueTypeFont);
        canvas.newPage();
        canvas.title("EasyShell 主机安全报告");
        boolean stageSnapshot = scan.path("stageSnapshot").asBoolean(false);
        canvas.subtitle("扫描 #" + scanId + " · 报告版本 v" + report.path("version").asInt()
                + (stageSnapshot ? " · 阶段快照（调查未结束，非最终结论）" : ""));
        canvas.blank(4);

        if (stageSnapshot) {
            canvas.label("报告性质", "阶段快照（调查进行或等待处理中，不代表最终调查结论）");
        }
        canvas.label("扫描类型", statusValue(scan.path("type").asText(null)));
        canvas.label("扫描状态", scanStatus(scan.path("status").asText(null)));
        canvas.label("覆盖范围", coverage(scan.path("coverage").asText(null)));
        if (!scan.path("objective").isMissingNode() && !scan.path("objective").isNull()) {
            canvas.label("调查目标", bounded(scan.path("objective").asText(null), 200));
        }
        if (!scan.path("scope").isMissingNode() && !scan.path("scope").isNull()) {
            canvas.label("调查范围", bounded(scan.path("scope").asText(null), 200));
        }
        canvas.label("生成时间", time(report.path("generatedAt").asText(null)));
        canvas.label("开始时间", time(scan.path("startedAt").asText(null)));
        canvas.label("完成时间", time(scan.path("finishedAt").asText(null)));
        canvas.label("渲染器", report.path("rendererVersion").asText(VERSION));
        canvas.label("内容来源 SHA-256", report.path("sourceSha256").asText("未记录"));
        canvas.label("快照 SHA-256", HostSecurityReportSnapshotBuilder.sha256(snapshotJson));
        canvas.blank(8);

        canvas.heading("一、执行摘要");
        if (scan.hasNonNull("aiSummary")) {
            canvas.label("AI 调查总结", scan.path("aiSummary").asText());
        }
        long high = summary.path("bySeverity").path("HIGH").asLong();
        long medium = summary.path("bySeverity").path("MEDIUM").asLong();
        long low = summary.path("bySeverity").path("LOW").asLong();
        canvas.paragraph("目标主机 " + summary.path("targetCount").asLong()
                + " 台；风险项 " + summary.path("findingCount").asLong()
                + " 个（高危 " + high + " / 中危 " + medium + " / 低危 " + low + "）；未处置 "
                + summary.path("unresolvedCount").asLong() + " 个；观察记录 "
                + summary.path("observationCount").asLong() + " 条。", 10.5f, 0);
        if (summary.path("findingsTruncated").asBoolean(false)) {
            canvas.paragraph("本次报告快照按固定上限截取了风险项，未包含全部历史记录。", 10.5f, 0);
        }
        if (!limitations.isEmpty()) {
            canvas.blank(2);
            canvas.paragraph("已知限制：", 10.5f, 0);
            for (JsonNode limitation : limitations) {
                canvas.bullet(limitation.asText(""), 10, 10);
            }
        }

        canvas.blank(6);
        canvas.heading("二、目标与检查面");
        if (targets.isEmpty()) {
            canvas.paragraph("本次扫描没有冻结目标。", 10.5f, 0);
        } else {
            for (JsonNode target : targets) {
                String hostname = target.path("hostname").asText(null);
                String ip = target.path("ip").asText(null);
                String aid = target.path("agentId").asText("unknown");
                String identity = (hostname != null && !hostname.isBlank() ? hostname : aid)
                        + (ip != null && !ip.isBlank() ? " / " + ip : "")
                        + "（ID: " + aid + "，代次 " + target.path("generation").asLong()
                        + (hostname == null && ip == null ? "，调查时未记录名称/IP快照" : "") + "）";
                canvas.bullet(identity + " — 状态："
                        + targetState(target.path("state").asText(null))
                        + "；最后活动：" + time(target.path("lastSeenAt").asText(null)), 10, 10);
            }
        }

        canvas.blank(6);
        canvas.heading("三、风险详情");
        if (findings.isEmpty()) {
            canvas.paragraph("本次扫描未登记风险。这不代表主机不存在风险；请结合上面的覆盖范围与限制判断。", 10.5f, 0);
        } else {
            int index = 0;
            for (JsonNode finding : findings) {
                index++;
                if (canvas.pageCount() >= MAX_PAGES) {
                    canvas.paragraph("风险项数量超过报告页数上限，剩余内容保留在报告快照中。", 10.5f, 0);
                    break;
                }
                canvas.blank(6);
                canvas.findingTitle(index, severity(finding.path("severity").asText(null)),
                        finding.path("title").asText("未命名风险"));
                canvas.label("等级来源", "AI 评估（非 CVSS 或独立标准扫描认证）");
                canvas.label("类型 / 置信 / 处置",
                        type(finding.path("type").asText(null)) + " / "
                                + confidence(finding.path("confidence").asText(null)) + " / "
                                + disposition(finding.path("disposition").asText(null)));
                canvas.label("主机 / 代次 / 位置",
                        finding.path("agentId").asText("unknown") + " / "
                                + finding.path("generation").asLong() + " / "
                                + bounded(finding.path("location").asText(null), 180));
                canvas.label("首次 / 最近发现",
                        time(finding.path("firstSeenAt").asText(null)) + " / "
                                + time(finding.path("lastSeenAt").asText(null)));
                if (!finding.path("resolvedAt").isNull() || !finding.path("acceptedUntil").isNull()) {
                    canvas.label("解决 / 接受至",
                            time(finding.path("resolvedAt").asText(null)) + " / "
                                    + time(finding.path("acceptedUntil").asText(null)));
                }
                canvas.paragraph("描述：" + blankIfNull(finding.path("description").asText(null),
                        "未提供"), 10, 10);
                canvas.paragraph("定级理由：" + blankIfNull(finding.path("severityRationale").asText(null),
                        "AI 未单独登记定级理由（旧记录）"), 10, 10);
                canvas.paragraph("攻击场景：" + blankIfNull(finding.path("attackScenario").asText(null),
                        "未提供"), 10, 10);
                canvas.paragraph("自动验证：" + (finding.path("verificationProvided").asBoolean(false)
                        ? "已提供验证记录（本报告不执行脚本，详见系统记录）"
                        : "未提供自动验证，建议人工确认"), 10, 10);
                canvas.paragraph("修复记录：" + (finding.path("remediationProvided").asBoolean(false)
                        ? "已提供修复说明（详见系统记录）" : "未提供"), 10, 10);
                JsonNode cves = finding.path("cves");
                canvas.paragraph("CVE：" + cvesText(cves), 10, 10);
                JsonNode references = finding.path("references");
                if (references.isEmpty()) {
                    canvas.paragraph("参考资料：未提供", 10, 10);
                } else {
                    canvas.paragraph("参考资料（仅文字引用，不访问外链）：", 10, 10);
                    for (JsonNode reference : references) {
                        String label = blankIfNull(reference.path("label").asText(null), "");
                        String url = blankIfNull(reference.path("url").asText(null), "");
                        String note = blankIfNull(reference.path("note").asText(null), "");
                        String line = (label.isBlank() ? "引用" : label)
                                + (url.isBlank() ? "" : " — " + url)
                                + (note.isBlank() ? "" : "（" + note + "）");
                        canvas.bullet(line, 9.5f, 20);
                    }
                }

                JsonNode observations = finding.path("observations");
                if (observations.isEmpty()) {
                    canvas.paragraph("证据摘要：未提供观察记录。", 10, 10);
                } else {
                    canvas.paragraph("证据摘要（有界快照）：", 10, 10);
                    for (JsonNode observation : observations) {
                        canvas.bullet("[" + observation.path("source").asText("?") + "] "
                                + time(observation.path("receivedAt").asText(null)) + " — "
                                + blankIfNull(observation.path("evidenceSummary").asText(null), "未提供"), 9.5f, 20);
                    }
                    if (finding.path("observationsTruncated").asBoolean(false)) {
                        canvas.paragraph("（仅显示最近的部分观察记录，完整历史保留在系统中。）", 9, 10);
                    }
                }

                JsonNode events = finding.path("stateEvents");
                if (events.isEmpty()) {
                    canvas.paragraph("状态记录：未提供。", 10, 10);
                } else {
                    canvas.paragraph("状态记录：", 10, 10);
                    for (JsonNode event : events) {
                        canvas.bullet(time(event.path("createdAt").asText(null)) + "："
                                + disposition(event.path("from").asText(null)) + " → "
                                + disposition(event.path("to").asText(null)) + "（"
                                + event.path("source").asText("?") + "）"
                                + (event.path("reason").isNull() ? "" : " — "
                                + blankIfNull(event.path("reason").asText(null), "")), 9.5f, 20);
                    }
                    if (finding.path("stateEventsTruncated").asBoolean(false)) {
                        canvas.paragraph("（仅显示部分状态历史，完整历史保留在系统中。）", 9, 10);
                    }
                }
            }
        }

        canvas.blank(8);
        canvas.paragraph("本报告由固定快照生成，生成和下载都不会重新扫描主机或调用模型。"
                + "报告中的链接仅为文字引用，渲染器不会访问外链。", 9, 0);
        canvas.finish(scanId, report.path("version").asInt());
    }

    private static void setMetadata(PDDocument document, long scanId, JsonNode report) {
        PDDocumentInformation info = document.getDocumentInformation();
        info.setTitle("EasyShell 主机安全报告 #" + scanId);
        info.setAuthor("EasyShell");
        info.setCreator("EasyShell host security report");
        info.setProducer(VERSION);
        LocalDateTime generatedAt = parseTime(report.path("generatedAt").asText(null));
        if (generatedAt != null) {
            GregorianCalendar calendar = GregorianCalendar.from(
                    generatedAt.atZone(ZoneOffset.UTC));
            info.setCreationDate(calendar);
            info.setModificationDate(calendar);
        }
    }

    private FontHandle loadFont(PDDocument document) {
        File file = new File(fontPath);
        if (!file.isFile() || !file.canRead()) {
            throw new ReportRenderException("FONT_MISSING: cannot read report font " + fontPath);
        }
        boolean collection = isCollection(file);
        if (collection) return loadCollection(document, file);
        return loadSingle(document, file);
    }

    private FontHandle loadCollection(PDDocument document, File file) {
        TrueTypeCollection collection;
        try {
            collection = new TrueTypeCollection(file);
        } catch (IOException failure) {
            throw new ReportRenderException("FONT_UNREADABLE: cannot open font collection " + file, failure);
        }
        List<TrueTypeFont> candidates = new ArrayList<>();
        try {
            collection.processAllFonts(font -> {
                if (hasTrueTypeOutlines(font) && hasCjkGlyphs(font)) candidates.add(font);
            });
            if (candidates.isEmpty()) {
                throw new ReportRenderException("FONT_UNSUPPORTED: no TrueType (glyf) CJK font in "
                        + file + " (PDFBox 2.0 cannot embed CFF/OpenType collections)");
            }
            TrueTypeFont chosen = preferred(candidates);
            PDType0Font pdf = PDType0Font.load(document, chosen, true);
            return new FontHandle(pdf, chosen, collection);
        } catch (ReportRenderException failure) {
            closeQuietly(collection);
            throw failure;
        } catch (IOException | RuntimeException failure) {
            closeQuietly(collection);
            throw new ReportRenderException("FONT_UNSUPPORTED: cannot embed " + file + ": "
                    + safeMessage(failure), failure);
        }
    }

    private FontHandle loadSingle(PDDocument document, File file) {
        TrueTypeFont font = null;
        try {
            font = new TTFParser().parse(file);
            if (!hasTrueTypeOutlines(font)) {
                throw new ReportRenderException("FONT_UNSUPPORTED: " + file
                        + " has no TrueType (glyf) outlines; PDFBox 2.0 cannot embed CFF/OpenType fonts");
            }
            if (!hasCjkGlyphs(font)) {
                throw new ReportRenderException("FONT_UNSUPPORTED: " + file
                        + " does not contain the required CJK glyphs");
            }
            PDType0Font pdf = PDType0Font.load(document, font, true);
            return new FontHandle(pdf, font, null);
        } catch (ReportRenderException failure) {
            closeQuietly(font);
            throw failure;
        } catch (IOException | RuntimeException failure) {
            closeQuietly(font);
            throw new ReportRenderException("FONT_UNREADABLE: cannot embed " + file + ": "
                    + safeMessage(failure), failure);
        }
    }

    private static TrueTypeFont preferred(List<TrueTypeFont> candidates) throws IOException {
        for (TrueTypeFont candidate : candidates) {
            String name = candidate.getName();
            if (name != null && name.toLowerCase(Locale.ROOT).contains("sc")) return candidate;
        }
        return candidates.get(0);
    }

    private static boolean hasTrueTypeOutlines(TrueTypeFont font) {
        return font.getTableMap().containsKey("glyf");
    }

    private static boolean hasCjkGlyphs(TrueTypeFont font) {
        try {
            CmapLookup cmap = font.getUnicodeCmapLookup();
            return cmap != null && cmap.getGlyphId('中') != 0 && cmap.getGlyphId('报') != 0;
        } catch (IOException missing) {
            return false;
        }
    }

    private static boolean isCollection(File file) {
        try (var input = new java.io.FileInputStream(file)) {
            byte[] magic = input.readNBytes(4);
            return magic.length == 4 && magic[0] == 't' && magic[1] == 't'
                    && magic[2] == 'c' && magic[3] == 'f';
        } catch (IOException unreadable) {
            return file.getName().toLowerCase(Locale.ROOT).endsWith(".ttc");
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Exception ignored) {
            // The original failure is the useful one.
        }
    }

    private static String cvesText(JsonNode cves) {
        if (cves == null || cves.isEmpty()) return "未提供";
        List<String> values = new ArrayList<>();
        cves.forEach(node -> values.add(node.asText("")));
        return String.join(", ", values);
    }

    private static String severity(String value) {
        if (value == null) return "未知";
        return switch (value) {
            case "HIGH" -> "高危";
            case "MEDIUM" -> "中危";
            case "LOW" -> "低危";
            default -> value;
        };
    }

    private static String type(String value) {
        if (value == null) return "未知";
        return switch (value) {
            case "VULNERABILITY" -> "漏洞";
            case "CONFIGURATION" -> "配置问题";
            case "SUSPICIOUS_BEHAVIOR" -> "可疑行为";
            case "EXPOSURE" -> "暴露面";
            case "INFORMATION" -> "信息提示";
            default -> value;
        };
    }

    private static String confidence(String value) {
        if (value == null) return "未知";
        return switch (value) {
            case "CONFIRMED" -> "已确认";
            case "LIKELY" -> "较可能";
            case "NEEDS_REVIEW" -> "待复核";
            default -> value;
        };
    }

    private static String disposition(String value) {
        if (value == null) return "无";
        return switch (value) {
            case "OPEN" -> "待处理";
            case "ACKNOWLEDGED" -> "已知悉/处理中";
            case "ACCEPTED" -> "已接受风险";
            case "FALSE_POSITIVE" -> "误报";
            case "RESOLVED" -> "已解决";
            case "REOPENED" -> "复发";
            case "NEEDS_REVIEW" -> "待复核";
            default -> value;
        };
    }

    private static String scanStatus(String value) {
        if (value == null) return "未知";
        return switch (value) {
            case "PENDING" -> "待开始";
            case "RUNNING" -> "调查中";
            case "WAITING" -> "等待确认";
            case "COMPLETED" -> "已完成";
            case "PARTIAL" -> "部分完成";
            case "FAILED" -> "失败";
            case "CANCELLED" -> "已取消";
            default -> value;
        };
    }

    private static String targetState(String value) {
        if (value == null) return "未知";
        return switch (value) {
            case "PENDING" -> "待开始";
            case "RUNNING" -> "检查中";
            case "COMPLETED" -> "已完成";
            case "FAILED" -> "失败";
            case "WAITING" -> "等待";
            case "CANCELLED" -> "已取消";
            case "PARTIAL" -> "部分完成";
            default -> value;
        };
    }

    private static String coverage(String value) {
        if (value == null || value.isBlank()) return "AI 自由探索（未测量固定清单覆盖率）";
        return switch (value) {
            case "NOT_STARTED" -> "AI 自由探索（未测量固定清单覆盖率）";
            case "COMPLETE" -> "已完成";
            case "PARTIAL" -> "部分完成";
            default -> value;
        };
    }

    private static String statusValue(String value) {
        if (value == null) return "未知";
        return switch (value) {
            case "MANUAL" -> "手动扫描";
            case "SCHEDULED" -> "定时扫描";
            default -> value;
        };
    }

    private static String time(String iso) {
        LocalDateTime parsed = parseTime(iso);
        return parsed == null ? "未记录" : parsed.format(OUTPUT_TIME);
    }

    private static LocalDateTime parseTime(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return LocalDateTime.ofInstant(java.time.OffsetDateTime.parse(iso).toInstant(), ZoneOffset.UTC);
        } catch (RuntimeException invalid) {
            try {
                // Existing immutable reports recorded the storage wall time.
                return LocalDateTime.ofInstant(StorageTime.instant(LocalDateTime.parse(iso)), ZoneOffset.UTC);
            } catch (java.time.DateTimeException corrupt) {
                return null;
            }
        }
    }

    private static String blankIfNull(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String bounded(String value, int max) {
        if (value == null) return "未提供";
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) return failure.getClass().getSimpleName();
        return message.length() <= 300 ? message : message.substring(0, 300);
    }

    private record FontHandle(PDType0Font font, TrueTypeFont trueTypeFont,
                              TrueTypeCollection collection) implements AutoCloseable {
        @Override
        public void close() {
            if (collection != null) closeQuietly(collection);
            else closeQuietly(trueTypeFont);
        }
    }

    /** Minimal flowing-text canvas with footer page numbers. */
    private static final class Canvas {
        private static final float MARGIN = 50;
        private static final float TOP = 50;
        private static final float BOTTOM = 62;

        private final PDDocument document;
        private final PDType0Font font;
        private final CmapLookup cmap;
        private final float width;
        private final float height;
        private final Map<Integer, Boolean> glyphCache = new HashMap<>();
        private PDPageContentStream content;
        private float y;

        Canvas(PDDocument document, PDType0Font font, TrueTypeFont trueTypeFont) {
            this.document = document;
            this.font = font;
            CmapLookup lookup;
            try {
                lookup = trueTypeFont.getUnicodeCmapLookup();
            } catch (IOException missing) {
                lookup = null;
            }
            this.cmap = lookup;
            PDRectangle box = PDRectangle.A4;
            this.width = box.getWidth();
            this.height = box.getHeight();
        }

        void newPage() throws IOException {
            if (content != null) content.close();
            PDPage page = new PDPage(PDRectangle.A4);
            document.addPage(page);
            content = new PDPageContentStream(document, page);
            y = height - TOP;
        }

        int pageCount() {
            return document.getNumberOfPages();
        }

        void title(String text) throws IOException {
            line(text, 22, 0, 30);
        }

        void subtitle(String text) throws IOException {
            line(text, 11, 0, 17);
        }

        void heading(String text) throws IOException {
            ensure(24);
            y -= 4;
            line(text, 14, 0, 20);
        }

        void label(String name, String value) throws IOException {
            paragraph(name + "：" + blankIfNull(value, "未记录"), 10, 0);
        }

        void paragraph(String text, float size, float indent) throws IOException {
            if (text == null || text.isEmpty()) return;
            for (String raw : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
                if (raw.isBlank()) {
                    blank(size * 0.7f);
                    continue;
                }
                String safe = sanitize(raw);
                float maxWidth = width - 2 * MARGIN - indent;
                StringBuilder current = new StringBuilder();
                float currentWidth = 0;
                for (int offset = 0; offset < safe.length(); ) {
                    int codePoint = safe.codePointAt(offset);
                    String character = new String(Character.toChars(codePoint));
                    float characterWidth = textWidth(character, size);
                    if (currentWidth + characterWidth > maxWidth && current.length() > 0) {
                        line(current.toString(), size, indent, size * 1.45f);
                        current.setLength(0);
                        currentWidth = 0;
                    }
                    current.append(character);
                    currentWidth += characterWidth;
                    offset += Character.charCount(codePoint);
                }
                if (current.length() > 0) line(current.toString(), size, indent, size * 1.45f);
            }
        }

        void bullet(String text, float size, float indent) throws IOException {
            if (text == null || text.isBlank()) return;
            ensure(size + 2);
            // Draw the marker independently of the report font's glyph coverage.
            float side = size * 0.28f;
            content.addRect(MARGIN + indent, y + size * 0.2f, side, side);
            content.fill();
            paragraph(text.stripLeading(), size, indent + size * 0.8f);
        }

        void findingTitle(int index, String severity, String title) throws IOException {
            ensure(30);
            paragraph(index + ". [" + severity + "] " + title, 12, 0);
        }

        void blank(float amount) {
            y -= amount;
        }

        private void line(String text, float size, float indent, float advance) throws IOException {
            ensure(size + 2);
            String safe = sanitize(text);
            content.beginText();
            content.setFont(font, size);
            content.newLineAtOffset(MARGIN + indent, y);
            content.showText(safe);
            content.endText();
            y -= advance;
        }

        private void ensure(float required) throws IOException {
            if (y - required < BOTTOM) newPage();
        }

        private float textWidth(String text, float size) {
            try {
                return font.getStringWidth(text) / 1000f * size;
            } catch (IOException | IllegalArgumentException unmeasurable) {
                return size * 0.55f;
            }
        }

        private String sanitize(String value) {
            if (value == null) return "";
            StringBuilder result = new StringBuilder(value.length());
            for (int offset = 0; offset < value.length(); ) {
                int codePoint = value.codePointAt(offset);
                offset += Character.charCount(codePoint);
                if (codePoint < 32 && codePoint != '\t') continue;
                Boolean supported = glyphCache.get(codePoint);
                if (supported == null) {
                    supported = cmap != null && cmap.getGlyphId(codePoint) != 0;
                    glyphCache.put(codePoint, supported);
                }
                result.append(supported ? new String(Character.toChars(codePoint)) : "?");
            }
            return result.toString();
        }

        void finish(long scanId, int reportVersion) throws IOException {
            if (content != null) {
                content.close();
                content = null;
            }
            int pages = document.getNumberOfPages();
            for (int index = 0; index < pages; index++) {
                PDPage page = document.getPage(index);
                try (PDPageContentStream footer = new PDPageContentStream(
                        document, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                    footer.beginText();
                    footer.setFont(font, 8);
                    footer.newLineAtOffset(MARGIN, 34);
                    footer.showText(sanitize("EasyShell 主机安全报告 · 扫描 #" + scanId
                            + " · 报告 v" + reportVersion + " · 第 " + (index + 1) + " / " + pages + " 页"));
                    footer.endText();
                }
            }
        }
    }
}
