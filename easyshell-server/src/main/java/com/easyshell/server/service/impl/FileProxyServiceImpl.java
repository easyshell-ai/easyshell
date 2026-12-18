package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.FileInfoVO;
import com.easyshell.server.service.FileProxyService;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

@Slf4j
@Service
public class FileProxyServiceImpl implements FileProxyService {

    private final AgentWebSocketHandler agentHandler;
    private final long uploadTimeoutMillis;

    @Autowired
    public FileProxyServiceImpl(AgentWebSocketHandler agentHandler) {
        this(agentHandler, Duration.ofMinutes(2));
    }

    FileProxyServiceImpl(AgentWebSocketHandler agentHandler, Duration uploadTimeout) {
        this.agentHandler = agentHandler;
        this.uploadTimeoutMillis = uploadTimeout.toMillis();
    }

    private final ObjectMapper objectMapper = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private record PendingRequest(String agentId, CompletableFuture<String> future) {}
    private record DownloadRequest(String agentId, BlockingQueue<String> queue) {}
    private record UploadChunk(byte[] data, String sha256) {}
    private record UploadWindow(String agentId, boolean protocol2, int first, int end,
                                Map<Integer, CompletableFuture<JsonNode>> pending) {}

    private final Map<String, PendingRequest> pendingRequests = new ConcurrentHashMap<>();
    private final Map<String, UploadWindow> uploadWindows = new ConcurrentHashMap<>();
    // For download: accumulate chunks
    private final Map<String, DownloadRequest> downloadQueues = new ConcurrentHashMap<>();

    private static final long LIST_TIMEOUT_SECONDS = 10;
    // Bounded so a stuck agent cannot pin a Tomcat thread indefinitely.
    private static final long DOWNLOAD_TIMEOUT_SECONDS = 120;
    private static final long OPERATION_TIMEOUT_SECONDS = 10;
    private static final int CHUNK_SIZE = 256 * 1024; // 256KB
    private static final int MAX_CHUNK_RETRIES = 3;
    private static final int DOWNLOAD_QUEUE_CAPACITY = 64;
    private static final int UPLOAD_CONFIRM_WINDOW = 8;

    // Only an explicit failure can assert a code. Legacy diagnostics may contain private host paths.
    private static BusinessException mapAgentError(JsonNode node) {
        String code = node.path("errorCode").textValue();
        if ("ACCESS_DENIED".equals(code)) return BusinessException.coded(403, "ACCESS_DENIED");
        if ("FILE_NOT_FOUND".equals(code)) return BusinessException.coded(404, "FILE_NOT_FOUND");
        return BusinessException.coded(400, "FILE_OPERATION_FAILED");
    }

    private JsonNode readResponse(String json) {
        try {
            JsonNode node = objectMapper.readTree(json);
            if (node.isObject()) return node;
        } catch (JsonProcessingException ignored) {
            // Parser diagnostics can include the original response.
        }
        throw BusinessException.coded(500, "FILE_OPERATION_FAILED");
    }

    private static void checkResponseSuccess(JsonNode node) {
        JsonNode success = node.path("success");
        if (success.isBoolean() && !success.booleanValue()) throw mapAgentError(node);
        if (!success.isBoolean() || node.has("errorCode")) {
            throw BusinessException.coded(400, "FILE_OPERATION_FAILED");
        }
    }

    private JsonNode readDownloadChunk(String json) {
        JsonNode node = readResponse(json);
        // Download chunks omit success; failures arrive as ordinary file results.
        if (node.has("success") || node.has("errorCode")) checkResponseSuccess(node);
        if (!node.path("data").isTextual() || !node.path("final").isBoolean()) {
            throw BusinessException.coded(400, "FILE_OPERATION_FAILED");
        }
        return node;
    }

    /**
     * Strips anything that could break out of the Content-Disposition header: quotes, CR/LF
     * and control characters.
     */
    private static String sanitizeFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "download";
        }
        String cleaned = fileName.replaceAll("[\\\"/\\r\\n\\t]", "_")
                .replaceAll("[\\p{Cntrl}]", "_")
                .trim();
        return cleaned.isEmpty() ? "download" : cleaned;
    }

    /**
     * Rejects obviously hostile paths before they are forwarded to the agent: empty values,
     * NUL bytes and traversal segments are refused here; the agent enforces the real policy.
     */
    private static void validateProxyPath(String path) {
        if (path == null || path.isBlank()) {
            throw new BusinessException(400, "path is required");
        }
        if (path.indexOf('\0') >= 0) {
            throw new BusinessException(400, "invalid path");
        }
        String normalized = path.replace('\\', '/');
        for (String segment : normalized.split("/")) {
            if ("..".equals(segment)) {
                throw new BusinessException(400, "path traversal is not allowed");
            }
        }
    }

    @PostConstruct
    public void init() {
        agentHandler.setFileProxyService(this);
    }

    @Override
    public List<FileInfoVO> listFiles(String agentId, String path) {
        validateProxyPath(path);
        String requestId = UUID.randomUUID().toString();
        CompletableFuture<String> future = new CompletableFuture<>();
        pendingRequests.put(requestId, new PendingRequest(agentId, future));

        try {
            Map<String, Object> msg = Map.of(
                "type", "file_list",
                "requestId", requestId,
                "path", path
            );
            sendToAgent(agentId, msg);

            String response = future.get(LIST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return parseFileListResponse(response);
        } catch (TimeoutException e) {
            throw new BusinessException(504, "File operation timed out");
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(500, "FILE_OPERATION_FAILED", "File operation failed");
        } finally {
            pendingRequests.remove(requestId);
        }
    }

    @Override
    public ResponseEntity<StreamingResponseBody> downloadFile(String agentId, String path) {
        validateProxyPath(path);
        String requestId = UUID.randomUUID().toString();
        BlockingQueue<String> queue = new ArrayBlockingQueue<>(DOWNLOAD_QUEUE_CAPACITY);
        downloadQueues.put(requestId, new DownloadRequest(agentId, queue));

        try {
            Map<String, Object> msg = Map.of(
                "type", "file_download",
                "requestId", requestId,
                "path", path
            );
            sendToAgent(agentId, msg);

            String fileName = sanitizeFileName(
                    path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path);
            String encodedFileName = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");

            // Wait for the first chunk to get TotalSize for Content-Length header
            String firstChunkJson = queue.poll(DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (firstChunkJson == null) {
                throw new BusinessException(504, "Download timed out waiting for first chunk");
            }

            JsonNode firstNode = readDownloadChunk(firstChunkJson);

            long totalSize = firstNode.has("totalSize") ? firstNode.get("totalSize").asLong() : -1;

            StreamingResponseBody responseBody = outputStream -> {
                try {
                    JsonNode node = firstNode;
                    while (true) {
                        String chunkData = node.get("data").textValue();
                        if (!chunkData.isEmpty()) {
                            byte[] decoded;
                            try {
                                decoded = Base64.getDecoder().decode(chunkData);
                            } catch (IllegalArgumentException invalidData) {
                                throw BusinessException.coded(400, "FILE_OPERATION_FAILED");
                            }
                            outputStream.write(decoded);
                            outputStream.flush();
                        }
                        if (node.get("final").booleanValue()) return;
                        String chunkJson = queue.poll(DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                        if (chunkJson == null) throw BusinessException.coded(504, "FILE_OPERATION_FAILED");
                        node = readDownloadChunk(chunkJson);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Download interrupted", e);
                } finally {
                    downloadQueues.remove(requestId);
                }
            };

            var responseBuilder = ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=\"" + fileName + "\"; filename*=UTF-8''" + encodedFileName);

            if (totalSize > 0) {
                responseBuilder.header(HttpHeaders.CONTENT_LENGTH, String.valueOf(totalSize));
            }

            return responseBuilder.body(responseBody);
        } catch (BusinessException e) {
            downloadQueues.remove(requestId);
            throw e;
        } catch (InterruptedException e) {
            downloadQueues.remove(requestId);
            Thread.currentThread().interrupt();
            throw new BusinessException("Download interrupted");
        } catch (Exception e) {
            downloadQueues.remove(requestId);
            throw BusinessException.coded(500, "FILE_OPERATION_FAILED");
        }
    }

    @Override
    public void uploadFile(String agentId, String path, MultipartFile file) {
        try (java.io.InputStream input = file.getInputStream()) {
            uploadStream(agentId, path, file.getOriginalFilename(), file.getSize(), input);
        } catch (IOException e) {
            throw BusinessException.coded(500, "FILE_OPERATION_FAILED");
        }
    }

    @Override
    public void uploadFile(String agentId, String path, String fileName, long size, java.io.InputStream input) {
        uploadStream(agentId, path, fileName, size, input);
    }

    private void uploadStream(String agentId, String path, String fileName, long size, java.io.InputStream input) {
        validateProxyPath(path);
        if (fileName == null || fileName.isBlank() || fileName.contains("/") || fileName.contains("\\")) {
            throw new BusinessException(400, "invalid file name");
        }
        String requestId = UUID.randomUUID().toString();
        try {
            CompletableFuture<String> startFuture = new CompletableFuture<>();
            pendingRequests.put(requestId, new PendingRequest(agentId, startFuture));
            String destPath = path.endsWith("/") ? path + fileName : path + "/" + fileName;
            Map<String, Object> startMsg = new HashMap<>();
            startMsg.put("type", "file_upload_start");
            startMsg.put("requestId", requestId);
            startMsg.put("path", destPath);
            startMsg.put("size", size);
            startMsg.put("protocol", 2);
            sendToAgent(agentId, startMsg);
            JsonNode startResponse = readResponse(startFuture.get(OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            checkResponseSuccess(startResponse);
            pendingRequests.remove(requestId);

            // A server-side retry appends the chunk again on an agent that does not implement
            // the checksummed protocol, so retries stay disabled for those agents.
            JsonNode protocol = startResponse.path("uploadProtocol");
            boolean protocol2 = protocol.isIntegralNumber() && protocol.canConvertToInt() && protocol.intValue() >= 2;
            int totalChunks = size == 0 ? 1 : (int) ((size + CHUNK_SIZE - 1) / CHUNK_SIZE);
            MessageDigest fileDigest = MessageDigest.getInstance("SHA-256");
            int index = 0;
            while (index < totalChunks) {
                // Legacy acknowledgements may omit the index, so only one chunk can be outstanding.
                // Commit closes the agent's upload session. All nonfinal retries must finish first.
                boolean commit = index == totalChunks - 1;
                int batchEnd = commit ? totalChunks : Math.min(index + (protocol2 ? UPLOAD_CONFIRM_WINDOW : 1), totalChunks - 1);
                List<UploadChunk> batch = new ArrayList<>();
                for (int i = index; i < batchEnd; i++) {
                    int length = (int) Math.min(CHUNK_SIZE, size - (long) i * CHUNK_SIZE);
                    byte[] chunk = new byte[Math.max(0, length)];
                    int read = 0;
                    while (read < chunk.length) {
                        int next = input.read(chunk, read, chunk.length - read);
                        if (next < 0) throw new IOException("Unexpected end of upload");
                        read += next;
                    }
                    fileDigest.update(chunk);
                    batch.add(new UploadChunk(chunk, hexDigest(chunk)));
                }
                // The digest is final only once the last chunk of the file has been read.
                String fileSha256 = commit
                        ? HexFormat.of().formatHex(fileDigest.digest())
                        : null;
                UploadWindow window = new UploadWindow(agentId, protocol2, index, batchEnd, new ConcurrentHashMap<>());
                uploadWindows.put(requestId, window);
                try {
                    for (int i = index; i < batchEnd; i++) {
                        sendUploadChunk(window, requestId, i, batch.get(i - index), commit, fileSha256);
                    }
                    for (int i = index; i < batchEnd; i++) {
                        awaitUploadChunk(window, requestId, i, batch.get(i - index), commit, fileSha256);
                    }
                } finally {
                    uploadWindows.remove(requestId, window);
                }
                index = batchEnd;
            }
        } catch (TimeoutException e) {
            throw new BusinessException(504, "Upload timed out");
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw BusinessException.coded(500, "FILE_OPERATION_FAILED");
        } finally {
            pendingRequests.remove(requestId);
        }
    }

    private static String hexDigest(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private void sendUploadChunk(UploadWindow window, String requestId, int index,
                                 UploadChunk chunk, boolean last, String fileSha256) {
        window.pending().put(index, new CompletableFuture<>());
        Map<String, Object> chunkMsg = new HashMap<>();
        chunkMsg.put("type", "file_upload_chunk");
        chunkMsg.put("requestId", requestId);
        chunkMsg.put("index", index);
        chunkMsg.put("data", Base64.getEncoder().encodeToString(chunk.data()));
        chunkMsg.put("sha256", chunk.sha256());
        chunkMsg.put("final", last);
        if (fileSha256 != null) {
            chunkMsg.put("fileSha256", fileSha256);
        }
        sendToAgent(window.agentId(), chunkMsg);
    }

    private void awaitUploadChunk(UploadWindow window, String requestId, int index, UploadChunk chunk, boolean last,
                                  String fileSha256) throws Exception {
        int retries = 0;
        while (true) {
            try {
                JsonNode node = window.pending().get(index).get(uploadTimeoutMillis, TimeUnit.MILLISECONDS);
                // New agents discard failed uploads. Retrying would mask the original failure.
                boolean legacyFailure = node.path("success").isBoolean() && !node.get("success").booleanValue()
                        && !node.has("errorCode") && (node.has("index") || window.end() - window.first() == 1);
                if (!window.protocol2() || !legacyFailure || retries + 1 >= MAX_CHUNK_RETRIES) {
                    checkResponseSuccess(node);
                    return;
                }
            } catch (TimeoutException failure) {
                if (!window.protocol2()) {
                    throw new BusinessException(504,
                            "Agent version is too old for safe upload retries; upgrade the agent and retry");
                }
                if (retries + 1 >= MAX_CHUNK_RETRIES) throw failure;
            }
            retries++;
            log.warn("Upload chunk {} failed (attempt {}/{}); retrying", index, retries, MAX_CHUNK_RETRIES);
            sendUploadChunk(window, requestId, index, chunk, last, fileSha256);
        }
    }

    @Override
    public void mkdir(String agentId, String path) {
        validateProxyPath(path);
        simpleFileOperation(agentId, "file_mkdir", path, OPERATION_TIMEOUT_SECONDS);
    }

    @Override
    public void delete(String agentId, String path) {
        validateProxyPath(path);
        simpleFileOperation(agentId, "file_delete", path, OPERATION_TIMEOUT_SECONDS);
    }

    @Override
    public void rename(String agentId, String oldPath, String newPath) {
        validateProxyPath(oldPath);
        validateProxyPath(newPath);
        String requestId = UUID.randomUUID().toString();
        CompletableFuture<String> future = new CompletableFuture<>();
        pendingRequests.put(requestId, new PendingRequest(agentId, future));

        try {
            Map<String, Object> msg = new HashMap<>();
            msg.put("type", "file_rename");
            msg.put("requestId", requestId);
            msg.put("oldPath", oldPath);
            msg.put("newPath", newPath);
            sendToAgent(agentId, msg);

            String response = future.get(OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            checkResponseSuccess(readResponse(response));
        } catch (TimeoutException e) {
            throw new BusinessException(504, "File operation timed out");
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(500, "FILE_OPERATION_FAILED", "File operation failed");
        } finally {
            pendingRequests.remove(requestId);
        }
    }

    @Override
    public void handleFileResponse(String agentId, String requestId, String responseJson) {
        // First check download queues (for streaming chunks)
        DownloadRequest downloadQueue = downloadQueues.get(requestId);
        if (downloadQueue != null) {
            if (Objects.equals(downloadQueue.agentId(), agentId) && agentId != null) {
                if (!downloadQueue.queue().offer(responseJson)) {
                    // A stalled consumer must not buffer the whole file in heap.
                    log.warn("Download queue full for request {}; dropping stream", requestId);
                }
            } else {
                log.warn("Ignoring file response for request {} from wrong agent {}", requestId, agentId);
            }
            return;
        }

        // Then check pending futures
        PendingRequest pending = pendingRequests.get(requestId);
        if (pending != null) {
            completeIfOwned(pending, agentId, requestId, responseJson);
            return;
        }

        UploadWindow window = uploadWindows.get(requestId);
        if (window == null || agentId == null || !agentId.equals(window.agentId())) return;
        JsonNode node;
        try {
            node = readResponse(responseJson);
        } catch (BusinessException malformed) {
            return;
        }
        int index = window.first();
        if (node.has("index")) {
            JsonNode reported = node.get("index");
            if (!reported.isIntegralNumber() || !reported.canConvertToInt()) return;
            index = reported.intValue();
        } else if (window.protocol2()) {
            // Older checksummed agents omitted the index on failures only. An ambiguous
            // refusal fails the window; an unindexed success never confirms any bytes.
            if (!node.path("success").isBoolean() || node.get("success").booleanValue()) return;
            if (window.end() - window.first() > 1) {
                window.pending().values().forEach(future -> future.complete(node));
                return;
            }
        }
        CompletableFuture<JsonNode> chunk = window.pending().get(index);
        if (chunk != null) chunk.complete(node);
    }

    private void completeIfOwned(PendingRequest pending, String agentId, String requestId, String responseJson) {
        if (agentId != null && Objects.equals(pending.agentId(), agentId)) {
            pending.future().complete(responseJson);
        } else {
            log.warn("Ignoring file response for request {} from wrong agent {}", requestId, agentId);
        }
    }

    // --- Private helpers ---

    private void simpleFileOperation(String agentId, String type, String path, long timeoutSeconds) {
        String requestId = UUID.randomUUID().toString();
        CompletableFuture<String> future = new CompletableFuture<>();
        pendingRequests.put(requestId, new PendingRequest(agentId, future));

        try {
            Map<String, Object> msg = Map.of(
                "type", type,
                "requestId", requestId,
                "path", path
            );
            sendToAgent(agentId, msg);

            String response = future.get(timeoutSeconds, TimeUnit.SECONDS);
            checkResponseSuccess(readResponse(response));
        } catch (TimeoutException e) {
            throw new BusinessException(504, "File operation timed out");
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(500, "FILE_OPERATION_FAILED", "File operation failed");
        } finally {
            pendingRequests.remove(requestId);
        }
    }

    private void sendToAgent(String agentId, Map<String, Object> message) {
        try {
            String json = objectMapper.writeValueAsString(message);
            boolean sent = agentHandler.sendToAgent(agentId, json);
            if (!sent) {
                throw new BusinessException(400, "Agent not connected");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (JsonProcessingException e) {
            throw BusinessException.coded(500, "FILE_OPERATION_FAILED");
        }
    }

    private List<FileInfoVO> parseFileListResponse(String responseJson) {
        try {
            JsonNode node = readResponse(responseJson);
            checkResponseSuccess(node);

            List<FileInfoVO> files = new ArrayList<>();
            if (node.has("entries") && node.get("entries").isArray()) {
                for (JsonNode entry : node.get("entries")) {
                    files.add(FileInfoVO.builder()
                        .name(entry.get("name").asText())
                        .dir(entry.has("isDir") && entry.get("isDir").asBoolean())
                        .size(entry.has("size") ? entry.get("size").asLong() : 0)
                        .mode(entry.has("mode") ? entry.get("mode").asText() : "")
                        .modTime(entry.has("modTime") ? entry.get("modTime").asLong() : 0)
                        .build());
                }
            }
            return files;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(500, "FILE_OPERATION_FAILED", "File operation failed");
        }
    }
}
