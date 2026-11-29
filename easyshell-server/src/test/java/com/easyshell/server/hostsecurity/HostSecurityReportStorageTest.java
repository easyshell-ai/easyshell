package com.easyshell.server.hostsecurity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.report.HostSecurityReportStorage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("H-4 report storage — atomic, hash-checked and path-traversal safe")
class HostSecurityReportStorageTest {

    @TempDir
    Path directory;

    @Test
    @DisplayName("write/read round trip proves size and SHA-256, and a repeat write is atomic")
    void writeReadAndReplace() throws Exception {
        HostSecurityReportStorage storage = new HostSecurityReportStorage(directory.toString());
        String key = HostSecurityReportStorage.fileKey(12L, 3);
        byte[] first = "%PDF-1.7 first".getBytes(StandardCharsets.UTF_8);
        HostSecurityReportStorage.Stored stored = storage.write(key, first);

        assertThat(key).isEqualTo("scan-12-v3.pdf");
        assertThat(stored.sizeBytes()).isEqualTo(first.length);
        assertThat(stored.sha256()).isEqualTo(sha256(first));
        assertThat(storage.read(key, first.length, stored.sha256())).isEqualTo(first);
        try (var files = Files.list(directory)) {
            assertThat(files.filter(path -> path.getFileName().toString().endsWith(".tmp")).toList())
                    .isEmpty();
        }

        byte[] second = "%PDF-1.7 replacement".getBytes(StandardCharsets.UTF_8);
        HostSecurityReportStorage.Stored replaced = storage.write(key, second);
        assertThat(storage.read(key, replaced.sizeBytes(), replaced.sha256())).isEqualTo(second);
        assertThat(Files.readAllBytes(directory.resolve(key))).isEqualTo(second);
        assertThat(HostSecurityReportStorage.downloadName(12L, 3))
                .isEqualTo("security-report-12-v3.pdf");
    }

    @Test
    @DisplayName("tampered bytes, wrong size and arbitrary file keys are rejected")
    void integrityAndPathSafety() throws Exception {
        HostSecurityReportStorage storage = new HostSecurityReportStorage(directory.toString());
        String key = HostSecurityReportStorage.fileKey(1L, 1);
        byte[] pdf = "%PDF-1.7 safe".getBytes(StandardCharsets.UTF_8);
        HostSecurityReportStorage.Stored stored = storage.write(key, pdf);

        Files.writeString(directory.resolve(key), "%PDF-1.7 forged");
        assertThatThrownBy(() -> storage.read(key, stored.sizeBytes(), stored.sha256()))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("size");
        assertThatThrownBy(() -> storage.read(key, pdf.length, stored.sha256()))
                .isInstanceOf(java.io.IOException.class);

        for (String bad : List.of("../escape.pdf", "scan-1-v1.pdf/../../escape.pdf",
                "/etc/passwd", "scan-1-v1.pdf\n", "scan-0-v1.pdf")) {
            assertThatThrownBy(() -> storage.write(bad, pdf))
                    .as(bad)
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> storage.read(bad, 1, "0".repeat(64)))
                    .as(bad)
                    .isInstanceOf(BusinessException.class);
        }
        assertThat(directory.resolve("escape.pdf")).doesNotExist();
    }

    @Test
    @DisplayName("leftover temp files are removed without touching report PDFs")
    void cleanupOnlyRemovesOwnTempFiles() throws Exception {
        HostSecurityReportStorage storage = new HostSecurityReportStorage(directory.toString());
        Path report = directory.resolve(HostSecurityReportStorage.fileKey(4L, 1));
        Files.writeString(report, "kept");
        Path temp = directory.resolve(".report-123e4567-e89b-12d3-a456-426614174000.tmp");
        Files.writeString(temp, "partial");
        Files.setLastModifiedTime(temp, java.nio.file.attribute.FileTime.fromMillis(
                System.currentTimeMillis() - 2L * 60L * 60L * 1000L));
        Path recent = directory.resolve(".report-223e4567-e89b-12d3-a456-426614174000.tmp");
        Files.writeString(recent, "concurrent render");
        Path foreign = directory.resolve("other.tmp");
        Files.writeString(foreign, "keep me");

        storage.cleanupTempFiles();

        assertThat(temp).doesNotExist();
        assertThat(recent).exists();
        assertThat(report).exists();
        assertThat(foreign).exists();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
