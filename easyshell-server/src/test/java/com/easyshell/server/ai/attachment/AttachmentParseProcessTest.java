package com.easyshell.server.ai.attachment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class AttachmentParseProcessTest {
    @TempDir Path directory;

    private AttachmentParseProcess process(String workerMain, long maxTextOutputBytes) {
        return process(workerMain, maxTextOutputBytes, 64L * 1024 * 1024, 16L * 1024 * 1024);
    }

    private AttachmentParseProcess process(String workerMain, long maxTextOutputBytes,
                                           long maxRenderOutputBytes, long maxPageOutputBytes) {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return new AttachmentParseProcess(new AttachmentParseProcess.Settings(java.toString(), "128m",
                System.getProperty("java.class.path"), workerMain, directory.resolve("jobs"),
                maxTextOutputBytes, maxRenderOutputBytes, maxPageOutputBytes));
    }

    @Test
    void realWorkerExtractsTextAndRendersPagesWithinTheExistingPdfBudget() throws Exception {
        var parser = process(AttachmentParseWorker.class.getName(), 2L * 1024 * 1024);
        byte[] pdf = pdf();

        var text = parser.extractText(new ByteArrayInputStream(pdf), 1024 * 1024, 50, 200_000, 20_000);
        assertThat(text.status()).isEqualTo(AttachmentParseProcess.Status.OK);
        assertThat(text.text()).contains("disk full alert");
        assertThat(text.textPages()).isOne();
        assertThat(text.totalPages()).isOne();
        assertThat(text.charLimited()).isFalse();

        var render = parser.render(new ByteArrayInputStream(pdf), 1024 * 1024, 8,
                4_000_000, 16_000_000, 110, 36, 20_000);
        assertThat(render.status()).isEqualTo(AttachmentParseProcess.Status.OK);
        assertThat(render.pages()).hasSize(1);
        assertThat(render.pages().get(0).number()).isEqualTo(1);
        assertThat(render.pages().get(0).png()).startsWith((byte) 0x89, (byte) 'P', (byte) 'N', (byte) 'G');
        assertThat(parser.activeProcessCount()).isZero();
    }

    @Test void workerClipsTextWithoutAddingContentAndReportsTheLastPageActuallyProcessed() throws Exception {
        var parser = process(AttachmentParseWorker.class.getName(), 1024);
        var result = parser.extractText(new ByteArrayInputStream(pdf()), 1024 * 1024, 50, 4, 20_000);
        assertThat(result.status()).isEqualTo(AttachmentParseProcess.Status.OK);
        assertThat(result.text()).isEqualTo("disk");
        assertThat(result.textPages()).isOne();
        assertThat(result.totalPages()).isOne();
        assertThat(result.charLimited()).isTrue();
    }

    @Test void impossibleWorkerCoverageCannotCertifyText() throws Exception {
        var parser = process(AttachmentParseWorkerFixture.InvalidCoverage.class.getName(), 1024);
        var result = parser.extractText(new ByteArrayInputStream(pdf()), 1024 * 1024, 50, 200_000, 10_000);
        assertThat(result.status()).isEqualTo(AttachmentParseProcess.Status.FAILED);
        assertThat(result.text()).isNull();
        assertThat(result.textPages()).isNull();
        assertThat(result.totalPages()).isNull();
        assertThat(parser.activeProcessCount()).isZero();
    }

    @Test
    void hugePageStillRespectsThePixelBudgetInTheWorker() throws Exception {
        var parser = process(AttachmentParseWorker.class.getName(), 2L * 1024 * 1024);
        byte[] pdf = hugePagePdf();

        var render = parser.render(new ByteArrayInputStream(pdf), 1024 * 1024, 8,
                4_000_000, 16_000_000, 110, 36, 20_000);

        assertThat(render.status()).isEqualTo(AttachmentParseProcess.Status.OK);
        assertThat(render.pages()).isEmpty();
    }

    @Test
    @Timeout(20)
    void timeoutForcesKillAndReturnsOnlyAfterTheProcessExited() throws Exception {
        var parser = process(AttachmentParseWorkerFixture.Sleep.class.getName(), 2L * 1024 * 1024);
        long started = System.nanoTime();

        var text = parser.extractText(new ByteArrayInputStream(pdf()), 1024 * 1024, 50, 200_000, 300);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(text.status()).isEqualTo(AttachmentParseProcess.Status.TIMEOUT);
        // 300 ms deadline plus JVM startup; a killed child must not hold the task for 60 s.
        assertThat(elapsedMs).isLessThan(15_000L);
        assertThat(parser.activeProcessCount()).isZero();
    }

    @Test
    void nonZeroWorkerExitIsReportedAsFailure() throws Exception {
        var parser = process(AttachmentParseWorkerFixture.Fail.class.getName(), 2L * 1024 * 1024);

        var text = parser.extractText(new ByteArrayInputStream(pdf()), 1024 * 1024, 50, 200_000, 10_000);

        assertThat(text.status()).isEqualTo(AttachmentParseProcess.Status.FAILED);
        assertThat(text.text()).isNull();
        assertThat(parser.activeProcessCount()).isZero();
    }

    @Test
    void oversizedWorkerOutputIsRejectedWithoutReadingItAll() throws Exception {
        var parser = process(AttachmentParseWorkerFixture.Oversized.class.getName(), 1024);

        var text = parser.extractText(new ByteArrayInputStream(pdf()), 1024 * 1024, 50, 200_000, 10_000);

        assertThat(text.status()).isEqualTo(AttachmentParseProcess.Status.OUTPUT_TOO_LARGE);
        assertThat(text.text()).isNull();
        assertThat(parser.activeProcessCount()).isZero();
    }

    @Test
    void workerRunsWithBoundedHeapAndDoesNotInheritTheServerEnvironment() throws Exception {
        var parser = process(AttachmentParseWorkerFixture.HeapProbe.class.getName(), 2L * 1024 * 1024);

        var text = parser.extractText(new ByteArrayInputStream(pdf()), 1024 * 1024, 50, 200_000, 10_000);

        assertThat(text.status()).isEqualTo(AttachmentParseProcess.Status.OK);
        String[] probe = text.text().split("\n");
        assertThat(Long.parseLong(probe[0].strip())).isLessThan(160L * 1024 * 1024);
        assertThat(Integer.parseInt(probe[1].strip())).isZero();
    }

    @Test
    void encryptedPdfKeepsTheExistingUnsupportedStatus() throws Exception {
        var parser = process(AttachmentParseWorker.class.getName(), 2L * 1024 * 1024);
        byte[] encrypted;
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument()) {
            document.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            var policy = new org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy(
                    "owner-password", "user-password", new org.apache.pdfbox.pdmodel.encryption.AccessPermission());
            document.protect(policy);
            var bytes = new ByteArrayOutputStream();
            document.save(bytes);
            encrypted = bytes.toByteArray();
        }

        var text = parser.extractText(new ByteArrayInputStream(encrypted), 1024 * 1024, 50, 200_000, 20_000);

        assertThat(text.status()).isEqualTo(AttachmentParseProcess.Status.ENCRYPTED);
    }

    private static byte[] pdf() throws Exception {
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage();
            document.addPage(page);
            try (var content = new org.apache.pdfbox.pdmodel.PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 12);
                content.newLineAtOffset(50, 700);
                content.showText("disk full alert");
                content.endText();
            }
            var bytes = new ByteArrayOutputStream();
            document.save(bytes);
            return bytes.toByteArray();
        }
    }

    private static byte[] hugePagePdf() throws Exception {
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument()) {
            document.addPage(new org.apache.pdfbox.pdmodel.PDPage(
                    new org.apache.pdfbox.pdmodel.common.PDRectangle(14_400, 14_400)));
            var bytes = new ByteArrayOutputStream();
            document.save(bytes);
            return bytes.toByteArray();
        }
    }
}
