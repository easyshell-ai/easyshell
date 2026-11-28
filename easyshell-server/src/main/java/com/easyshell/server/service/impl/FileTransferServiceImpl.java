package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.FileTransferRequest;
import com.easyshell.server.model.vo.FileInfoVO;
import com.easyshell.server.model.vo.FileTransferResultVO;
import com.easyshell.server.service.FileProxyService;
import com.easyshell.server.service.FileTransferService;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

/**
 * Server-side relay for one file: source host -> server temp file -> target host.
 *
 * <p>The relay is deliberately synchronous and limited to one transfer at a time by default.
 * It uses the existing download/upload protocols, so deployed Agents do not need an upgrade.</p>
 */
@Slf4j
@Service
public class FileTransferServiceImpl implements FileTransferService {

    private static final String TEMP_PREFIX = "easyshell-transfer-";
    private static final long STALE_TEMP_MILLIS = 60 * 60 * 1000L;
    private static final long MIN_FREE_BYTES = 64L * 1024 * 1024;

    private final FileProxyService fileProxyService;
    private final String configuredTempDir;
    private final Semaphore transferSlots;

    public FileTransferServiceImpl(
            FileProxyService fileProxyService,
            @Value("${easyshell.file.transfer.temp-dir:}") String configuredTempDir,
            @Value("${easyshell.file.transfer.max-concurrent:1}") int maxConcurrent) {
        this.fileProxyService = fileProxyService;
        this.configuredTempDir = configuredTempDir;
        this.transferSlots = new Semaphore(Math.max(1, maxConcurrent));
    }

    @PostConstruct
    void cleanupStaleTempFiles() {
        Path dir = tempDir();
        if (!Files.isDirectory(dir)) return;
        Instant cutoff = Instant.now().minusMillis(STALE_TEMP_MILLIS);
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, TEMP_PREFIX + "*")) {
            for (Path path : stream) {
                try {
                    if (Files.isRegularFile(path)
                            && Files.getLastModifiedTime(path).toInstant().isBefore(cutoff)) {
                        Files.deleteIfExists(path);
                    }
                } catch (IOException ignored) {
                    // A stale temp file must never prevent the service from starting.
                }
            }
        } catch (IOException unavailable) {
            log.warn("Unable to scan transfer temp directory {}", dir);
        }
    }

    @Override
    public FileTransferResultVO transfer(FileTransferRequest request) {
        validate(request);
        if (!transferSlots.tryAcquire()) {
            throw new BusinessException(429, "FILE_TRANSFER_BUSY", "Another transfer is already running");
        }
        try {
            return execute(request);
        } finally {
            transferSlots.release();
        }
    }

    private FileTransferResultVO execute(FileTransferRequest request) {
        String sourceAgentId = request.getSourceAgentId();
        String targetAgentId = request.getTargetAgentId();
        String sourcePath = request.getSourcePath();
        String targetPath = request.getTargetPath();
        String policy = request.getConflictPolicy().trim().toLowerCase(Locale.ROOT);
        String sourceName = fileName(sourcePath);

        if (Boolean.TRUE.equals(request.getCreateTargetDir())) {
            fileProxyService.mkdir(targetAgentId, targetPath);
        }

        List<FileInfoVO> targetEntries = fileProxyService.listFiles(targetAgentId, targetPath);
        FileInfoVO existing = targetEntries.stream()
                .filter(entry -> sourceName.equals(entry.getName()))
                .findFirst()
                .orElse(null);
        String finalName = sourceName;
        boolean skipped = false;

        if (existing != null) {
            switch (policy) {
                case "skip" -> {
                    skipped = true;
                }
                case "overwrite" -> {
                    if (existing.isDir()) {
                        throw new BusinessException(409, "FILE_TRANSFER_CONFLICT",
                                "Target path is a directory");
                    }
                }
                case "rename" -> finalName = uniqueName(targetEntries, sourceName);
                default -> throw invalidPolicy(policy);
            }
        }

        if (skipped) {
            return FileTransferResultVO.builder().skipped(true).build();
        }

        String targetFilePath = join(targetPath, finalName);
        Path temp = null;
        try {
            Path dir = tempDir();
            Files.createDirectories(dir);
            ensureUsableSpace(dir);
            temp = Files.createTempFile(dir, TEMP_PREFIX, ".part");

            ResponseEntity<StreamingResponseBody> download = fileProxyService.downloadFile(sourceAgentId, sourcePath);
            StreamingResponseBody body = download.getBody();
            if (body == null) {
                throw new BusinessException(502, "FILE_TRANSFER_FAILED", "Source returned no data");
            }
            try (OutputStream output = Files.newOutputStream(temp,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                body.writeTo(output);
            }

            long size = Files.size(temp);
            try (InputStream input = Files.newInputStream(temp)) {
                fileProxyService.uploadFile(targetAgentId, targetPath, finalName, size, input);
            }
            return FileTransferResultVO.builder()
                    .targetPath(targetFilePath)
                    .skipped(false)
                    .build();
        } catch (BusinessException failure) {
            throw failure;
        } catch (Exception failure) {
            log.warn("File transfer {} -> {} failed: {}", sourcePath, targetFilePath,
                    failure.getClass().getSimpleName());
            throw new BusinessException(502, "FILE_TRANSFER_FAILED", "File transfer failed");
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    log.warn("Unable to delete transfer temp file {}", temp);
                }
            }
        }
    }

    private void validate(FileTransferRequest request) {
        if (request.getSourceAgentId().equals(request.getTargetAgentId())) {
            throw new BusinessException(400, "FILE_TRANSFER_INVALID",
                    "Source and target must be different hosts");
        }
        String policy = request.getConflictPolicy().toLowerCase(Locale.ROOT);
        if (!Set.of("rename", "skip", "overwrite").contains(policy)) {
            throw invalidPolicy(policy);
        }
        if (fileName(request.getSourcePath()).isBlank()) {
            throw new BusinessException(400, "FILE_TRANSFER_INVALID", "Source file name is required");
        }
    }

    private static BusinessException invalidPolicy(String policy) {
        return new BusinessException(400, "FILE_TRANSFER_INVALID",
                "Unsupported conflict policy: " + policy);
    }

    private static String fileName(String path) {
        String normalized = path.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }

    private static String join(String directory, String name) {
        return directory.endsWith("/") ? directory + name : directory + "/" + name;
    }

    private static String uniqueName(List<FileInfoVO> entries, String name) {
        Set<String> used = entries.stream().map(FileInfoVO::getName).collect(Collectors.toSet());
        if (!used.contains(name)) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        for (int index = 1; index < 10_000; index++) {
            String candidate = base + " (" + index + ")" + extension;
            if (!used.contains(candidate)) return candidate;
        }
        throw new BusinessException(409, "FILE_TRANSFER_CONFLICT", "Unable to find a unique target name");
    }

    private Path tempDir() {
        String configured = configuredTempDir == null ? "" : configuredTempDir.trim();
        return Paths.get(configured.isEmpty() ? System.getProperty("java.io.tmpdir") : configured)
                .toAbsolutePath()
                .normalize();
    }

    private static void ensureUsableSpace(Path dir) {
        try {
            long usable = Files.getFileStore(dir).getUsableSpace();
            if (usable < MIN_FREE_BYTES) {
                throw new BusinessException(507, "FILE_TRANSFER_NO_SPACE",
                        "Insufficient temporary storage for file transfer");
            }
        } catch (BusinessException failure) {
            throw failure;
        } catch (IOException unavailable) {
            throw new BusinessException(503, "FILE_TRANSFER_FAILED",
                    "Unable to check temporary storage");
        }
    }
}
