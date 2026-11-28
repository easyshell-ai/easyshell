package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.FileInfoVO;
import com.easyshell.server.service.FileProxyService;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
import java.util.*;
import java.util.concurrent.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class FileProxyServiceImpl implements FileProxyService {

    private final AgentWebSocketHandler agentHandler;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private record PendingRequest(String agentId, CompletableFuture<String> future) {}
    private record DownloadRequest(String agentId, BlockingQueue<String> queue) {}
    private record UploadChunk(byte[] data, String sha256) {}

    private final Map<String, PendingRequest> pendingRequests = new ConcurrentHashMap<>();
    // For download: accumulate chunks
    private final Map<String, DownloadRequest> downloadQueues = new ConcurrentHashMap<>();

    private static final long LIST_TIMEOUT_SECONDS = 10;
    // Bounded so a stuck agent cannot pin a Tomcat thread indefinitely.
    private static final long DOWNLOAD_TIMEOUT_SECONDS = 120;
    private static final long UPLOAD_TIMEOUT_SECONDS = 120;
    private static final long OPERATION_TIMEOUT_SECONDS = 10;
    private static final int CHUNK_SIZE = 256 * 1024; // 256KB
    private static final int MAX_CHUNK_RETRIES = 3;
    private static final int DOWNLOAD_QUEUE_CAPACITY = 64;
    private static final int UPLOAD_CONFIRM_WINDOW = 8;

    /**
     * The agent reports policy failures (blacklist, traversal, symlinks, read-only) as plain
     * strings. Surface them as 4xx instead of a generic 500 so the caller can tell a
     * security refusal apart from an internal error.
     */
    private static BusinessException mapAgentError(String error) {
        String lower = error.toLowerCase();
        if (lower.contains("access denied") || lower.contains("blacklist") || lower.contains("security rules")
                || lower.contains("read-only") || lower.contains("read only")) {
            return new BusinessException(403, "ACCESS_DENIED", "Access denied by the host security policy");
        }
        if (lower.contains("traversal") || lower.contains("symlink") || lower.contains("unsafe path")) {
            return new BusinessException(400, "FILE_OPERATION_FAILED", "Rejected unsafe path");
        }
        if (lower.contains("no such file") || lower.contains("does not exist")) {
            return new BusinessException(404, "FILE_NOT_FOUND", "Path not found");
        }
        // Never echo an agent message: it can contain absolute sandbox paths.
        return new BusinessException(400, "FILE_OPERATION_FAILED", "File operation failed");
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

            JsonNode firstNode = objectMapper.readTree(firstChunkJson);
            if (firstNode.has("success") && !firstNode.get("success").asBoolean()) {
                String error = firstNode.has("error") ? firstNode.get("error").asText() : "Download failed";
                throw mapAgentError(error);
            }

            long totalSize = firstNode.has("totalSize") ? firstNode.get("totalSize").asLong() : -1;

            StreamingResponseBody responseBody = outputStream -> {
                try {
                    // Process first chunk that we already fetched
                    String data = firstNode.has("data") ? firstNode.get("data").asText() : "";
                    if (!data.isEmpty()) {
                        byte[] decoded = Base64.getDecoder().decode(data);
                        outputStream.write(decoded);
                        outputStream.flush();
                    }

                    boolean isFinal = firstNode.has("final") && firstNode.get("final").asBoolean();
                    if (isFinal) {
                        return;
                    }

                    // Continue processing remaining chunks
                    while (true) {
                        String chunkJson = queue.poll(DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                        if (chunkJson == null) {
                            throw new RuntimeException("Download timed out");
                        }

                        JsonNode node = objectMapper.readTree(chunkJson);

                        // Check for error response
                        if (node.has("success") && !node.get("success").asBoolean()) {
                            String error = node.has("error") ? node.get("error").asText() : "Download failed";
                            throw new RuntimeException(error);
                        }

                        String chunkData = node.has("data") ? node.get("data").asText() : "";
                        if (!chunkData.isEmpty()) {
                            byte[] decoded = Base64.getDecoder().decode(chunkData);
                            outputStream.write(decoded);
                            outputStream.flush();
                        }

                        boolean chunkFinal = node.has("final") && node.get("final").asBoolean();
                        if (chunkFinal) {
                            break;
                        }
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
            throw new BusinessException("Download failed: " + e.getMessage());
        }
    }

    @Override
    public void uploadFile(String agentId, String path, MultipartFile file) {
        try (java.io.InputStream input = file.getInputStream()) {
            uploadStream(agentId, path, file.getOriginalFilename(), file.getSize(), input);
        } catch (IOException e) {
            throw new BusinessException("Upload failed: " + e.getMessage());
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
            String startResponse = startFuture.get(OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            checkResponseSuccess(startResponse);
            pendingRequests.remove(requestId);

            // A server-side retry appends the chunk again on an agent that does not implement
            // the checksummed protocol, so retries stay disabled for those agents.
            boolean protocol2 = supportsUploadProtocol2(startResponse);
            int totalChunks = size == 0 ? 1 : (int) ((size + CHUNK_SIZE - 1) / CHUNK_SIZE);
            MessageDigest fileDigest = MessageDigest.getInstance("SHA-256");
            int index = 0;
            while (index < totalChunks) {
                int batchEnd = Math.min(index + UPLOAD_CONFIRM_WINDOW, totalChunks);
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
                String fileSha256 = batchEnd == totalChunks
                        ? HexFormat.of().formatHex(fileDigest.digest())
                        : null;
                List<CompletableFuture<String>> futures = new ArrayList<>();
                for (int i = index; i < batchEnd; i++) {
                    boolean last = i == totalChunks - 1;
                    futures.add(sendUploadChunk(agentId, requestId, i, batch.get(i - index), last,
                            last ? fileSha256 : null));
                }
                for (int i = index; i < batchEnd; i++) {
                    boolean last = i == totalChunks - 1;
                    awaitUploadChunk(agentId, requestId, i, batch.get(i - index), last,
                            last ? fileSha256 : null, futures.get(i - index), protocol2);
                }
                index = batchEnd;
            }
        } catch (TimeoutException e) {
            throw new BusinessException(504, "Upload timed out");
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("Upload failed: " + e.getMessage());
        } finally {
            pendingRequests.remove(requestId);
        }
    }

    private static String hexDigest(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    /**
     * Only an agent that acknowledges protocol 2 may receive chunk retries: for older
     * agents a retry appends the same bytes to the file a second time.
     */
    private boolean supportsUploadProtocol2(String responseJson) {
        try {
            JsonNode node = objectMapper.readTree(responseJson);
            return node.has("uploadProtocol") && node.get("uploadProtocol").asInt() >= 2;
        } catch (Exception ignored) {
            return false;
        }
    }

    private CompletableFuture<String> sendUploadChunk(String agentId, String requestId, int index,
                                                       UploadChunk chunk, boolean last, String fileSha256) {
        String key = requestId + "_chunk_" + index;
        CompletableFuture<String> future = new CompletableFuture<>();
        pendingRequests.put(key, new PendingRequest(agentId, future));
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
        sendToAgent(agentId, chunkMsg);
        return future;
    }

    private void awaitUploadChunk(String agentId, String requestId, int index, UploadChunk chunk, boolean last,
                                  String fileSha256, CompletableFuture<String> future, boolean protocol2) throws Exception {
        String key = requestId + "_chunk_" + index;
        int retries = 0;
        while (true) {
            try {
                checkResponseSuccess(future.get(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS));
                pendingRequests.remove(key);
                return;
            } catch (TimeoutException | BusinessException failure) {
                pendingRequests.remove(key);
                if (!protocol2) {
                    if (failure instanceof TimeoutException) {
                        throw new BusinessException(504,
                                "Agent version is too old for safe upload retries; upgrade the agent and retry");
                    }
                    throw failure;
                }
                retries++;
                if (retries >= MAX_CHUNK_RETRIES) throw failure;
                log.warn("Upload chunk {} failed (attempt {}/{}); retrying", index, retries, MAX_CHUNK_RETRIES);
            }
            future = sendUploadChunk(agentId, requestId, index, chunk, last, fileSha256);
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
            checkResponseSuccess(response);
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

        // Exact chunk key when the agent reports its index (new agents); fall back for old agents.
        try {
            JsonNode node = objectMapper.readTree(responseJson);
            if (node.has("index")) {
                PendingRequest chunk = pendingRequests.get(requestId + "_chunk_" + node.get("index").asInt());
                if (chunk != null) {
                    completeIfOwned(chunk, agentId, requestId, responseJson);
                    return;
                }
            }
        } catch (Exception ignored) {
            // Fall through to the legacy prefix scan.
        }
        for (Map.Entry<String, PendingRequest> entry : pendingRequests.entrySet()) {
            if (entry.getKey().startsWith(requestId + "_chunk_")) {
                completeIfOwned(entry.getValue(), agentId, requestId, responseJson);
                return;
            }
        }

        log.warn("No pending request found for requestId: {}", requestId);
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
            checkResponseSuccess(response);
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
            throw new BusinessException("Failed to serialize message: " + e.getMessage());
        }
    }

    private void checkResponseSuccess(String responseJson) {
        try {
            JsonNode node = objectMapper.readTree(responseJson);
            if (node.has("success") && !node.get("success").asBoolean()) {
                String error = node.has("error") ? node.get("error").asText() : "Operation failed";
                throw mapAgentError(error);
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(500, "FILE_OPERATION_FAILED", "File operation failed");
        }
    }

    private List<FileInfoVO> parseFileListResponse(String responseJson) {
        try {
            JsonNode node = objectMapper.readTree(responseJson);
            if (node.has("success") && !node.get("success").asBoolean()) {
                String error = node.has("error") ? node.get("error").asText() : "List failed";
                throw mapAgentError(error);
            }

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
