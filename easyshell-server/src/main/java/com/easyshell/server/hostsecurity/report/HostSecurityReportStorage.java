package com.easyshell.server.hostsecurity.report;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Immutable PDF files beneath the configured report directory. File keys are server-generated
 * with an attempt suffix for new renders; legacy scan-{id}-v{version}.pdf keys remain readable.
 * Any other value (including path traversal) is rejected
 * before touching the filesystem. Writes are temp-file + fsync + atomic rename, so a failed
 * render can never leave a partial PDF behind its READY row.
 */
@Component
public class HostSecurityReportStorage {
    public static final long MAX_PDF_BYTES = 64L * 1024 * 1024;
    private static final Pattern FILE_KEY = Pattern.compile(
            "scan-[1-9][0-9]{0,18}-v[1-9][0-9]{0,8}(?:-[0-9a-f]{32})?\\.pdf");
    private static final Pattern TEMP_NAME = Pattern.compile("\\.report-[0-9a-f-]{36}\\.tmp");

    private final Path configuredRoot;

    public HostSecurityReportStorage(
            @Value("${easyshell.security.report-dir:/var/lib/easyshell/security-reports}") String directory) {
        this.configuredRoot = Path.of(directory).toAbsolutePath().normalize();
    }

    public static String fileKey(long scanId, int reportVersion) {
        return fileStem(scanId, reportVersion) + ".pdf";
    }

    // Each claim writes a different path even if a timed-out renderer resumes after a retry.
    static String attemptKey(long scanId, int reportVersion) {
        return fileStem(scanId, reportVersion) + "-" + UUID.randomUUID().toString().replace("-", "") + ".pdf";
    }

    private static String fileStem(long scanId, int reportVersion) {
        if (scanId <= 0 || reportVersion <= 0) {
            throw new IllegalArgumentException("Invalid report identity");
        }
        return "scan-" + scanId + "-v" + reportVersion;
    }

    public static String downloadName(long scanId, int reportVersion) {
        return "security-report-" + scanId + "-v" + reportVersion + ".pdf";
    }

    public Stored write(String fileKey, byte[] pdf) throws IOException {
        if (pdf == null || pdf.length == 0) throw new IOException("Empty PDF bytes");
        if (pdf.length > MAX_PDF_BYTES) throw new IOException("PDF exceeds the report size limit");
        String sha256 = sha256(pdf);
        Path root = root();
        Path target = resolve(root, fileKey);
        Path temp = root.resolve(".report-" + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(pdf);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(root);
        } finally {
            Files.deleteIfExists(temp);
        }
        long size = Files.size(target);
        if (size != pdf.length) throw new IOException("Report file size changed after write");
        return new Stored(fileKey, size, sha256);
    }

    public byte[] read(String fileKey, long expectedSize, String expectedSha256) throws IOException {
        if (expectedSize < 1 || expectedSize > MAX_PDF_BYTES) {
            throw new IOException("Invalid report size");
        }
        if (expectedSha256 == null || expectedSha256.length() != 64) {
            throw new IOException("Invalid report hash");
        }
        Path root = root();
        Path target = resolve(root, fileKey);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Report file is not a regular file");
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(target, StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes((int) Math.min(expectedSize + 1, MAX_PDF_BYTES + 1));
        }
        if (bytes.length != expectedSize) throw new IOException("Report file size changed");
        if (!sha256(bytes).equalsIgnoreCase(expectedSha256)) {
            throw new IOException("Report file hash changed");
        }
        return bytes;
    }

    public void delete(String fileKey) {
        try {
            Path root = root();
            Path target = resolve(root, fileKey);
            Files.deleteIfExists(target);
        } catch (IOException ignored) {
            // A stale file never changes the report row's state.
        }
    }

    /**
     * Removes only this service's stale temp files. Recent files may belong to a concurrent
     * render and must not be deleted; a crashed render's residue is older than the cutoff.
     */
    public void cleanupTempFiles() {
        long cutoff = System.currentTimeMillis() - 60L * 60L * 1000L;
        try {
            Path root = root();
            try (var files = Files.list(root)) {
                files.filter(path -> TEMP_NAME.matcher(path.getFileName().toString()).matches())
                        .filter(path -> {
                            try {
                                return Files.getLastModifiedTime(path).toMillis() < cutoff;
                            } catch (IOException unreadable) {
                                return false;
                            }
                        })
                        .forEach(path -> {
                            try {
                                Files.deleteIfExists(path);
                            } catch (IOException ignored) {
                                // Best effort only.
                            }
                        });
            }
        } catch (IOException ignored) {
            // Missing/unwritable directory is reported by the actual write.
        }
    }

    private Path root() throws IOException {
        Path absolute = configuredRoot;
        for (Path part = absolute; part != null; part = part.getParent()) {
            if (Files.isSymbolicLink(part)) throw new IOException("Report directory contains a symbolic link");
        }
        Files.createDirectories(absolute);
        return absolute.toRealPath();
    }

    private static Path resolve(Path root, String fileKey) throws IOException {
        if (fileKey == null || !FILE_KEY.matcher(fileKey).matches()) {
            throw new BusinessException(404, "REPORT_FILE_NOT_FOUND");
        }
        Path target = root.resolve(fileKey).normalize();
        if (!target.getParent().equals(root)) throw new IOException("Invalid report location");
        return target;
    }

    private static void forceDirectory(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Some filesystems do not allow opening a directory; the atomic rename is enough.
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    public record Stored(String fileKey, long sizeBytes, String sha256) {
    }
}
