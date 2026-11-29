package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FileProxyServiceImplTest {

    private static final int CHUNK_SIZE = 256 * 1024;

    private final AgentWebSocketHandler handler = mock(AgentWebSocketHandler.class);
    private final FileProxyServiceImpl service = new FileProxyServiceImpl(handler);
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> messages = new ArrayList<>();
    private final Map<Integer, AtomicInteger> attemptsByIndex = new ConcurrentHashMap<>();

    private void answer(String owner, Function<JsonNode, String> responder) {
        when(handler.sendToAgent(eq(owner), anyString())).thenAnswer(call -> {
            JsonNode message = mapper.readTree((String) call.getArgument(1));
            messages.add(message);
            String response = responder.apply(message);
            if (response != null) {
                service.handleFileResponse(owner, message.get("requestId").asText(), response);
            }
            return true;
        });
    }

    private List<JsonNode> chunks() {
        return messages.stream()
                .filter(message -> "file_upload_chunk".equals(message.get("type").asText()))
                .toList();
    }

    @Test
    void protocol2UploadCarriesChunkAndFileChecksums() throws Exception {
        byte[] content = new byte[CHUNK_SIZE + 10];
        new Random(42).nextBytes(content);

        answer("owner", message -> "file_upload_start".equals(message.get("type").asText())
                ? "{\"success\":true,\"uploadProtocol\":2}"
                : "{\"success\":true,\"index\":" + message.get("index").asInt() + "}");

        service.uploadFile("owner", "/test",
                new MockMultipartFile("file", "a.bin", "application/octet-stream", content));

        List<JsonNode> chunks = chunks();
        assertEquals(2, chunks.size());
        assertFalse(chunks.get(0).has("fileSha256"));
        assertFalse(chunks.get(0).get("final").asBoolean());
        assertTrue(chunks.get(1).get("final").asBoolean());

        MessageDigest fileDigest = MessageDigest.getInstance("SHA-256");
        assertEquals(HexFormat.of().formatHex(fileDigest.digest(content)),
                chunks.get(1).get("fileSha256").asText());

        for (JsonNode chunk : chunks) {
            byte[] data = Base64.getDecoder().decode(chunk.get("data").asText());
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            assertEquals(HexFormat.of().formatHex(digest.digest(data)), chunk.get("sha256").asText());
        }
    }

    @Test
    void protocol2RetryResendsTheSameChecksums() {
        answer("owner", message -> {
            if ("file_upload_start".equals(message.get("type").asText())) {
                return "{\"success\":true,\"uploadProtocol\":2}";
            }
            AtomicInteger attempts = attemptsByIndex.computeIfAbsent(
                    message.get("index").asInt(), key -> new AtomicInteger());
            return attempts.incrementAndGet() == 1
                    ? "{\"success\":false,\"error\":\"transient\"}"
                    : "{\"success\":true,\"index\":" + message.get("index").asInt() + "}";
        });

        service.uploadFile("owner", "/test",
                new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[]{1, 2, 3}));

        List<JsonNode> chunks = chunks();
        assertEquals(2, chunks.size(), "the failed final chunk must be retried once");
        assertEquals(chunks.get(0).get("sha256").asText(), chunks.get(1).get("sha256").asText());
        assertEquals(chunks.get(0).get("fileSha256").asText(), chunks.get(1).get("fileSha256").asText());
    }

    @Test
    void missingPathIsReportedWithoutLeakingTheAgentSandboxPath() {
        answer("owner", message -> "{\"success\":false,\"error\":\"open /tmp/agent/files/root: no such file or directory\"}");

        BusinessException error = assertThrows(BusinessException.class, () -> service.listFiles("owner", "/root"));

        assertEquals(404, error.getCode());
        assertEquals("FILE_NOT_FOUND", error.getErrorCode());
        assertFalse(error.getMessage().contains("/tmp/agent/files"));
    }

    @Test
    void legacyAgentGetsNoChunkRetries() {
        answer("owner", message -> "file_upload_start".equals(message.get("type").asText())
                ? "{\"success\":true}"
                : "{\"success\":false,\"error\":\"upload session not found\"}");

        BusinessException error = assertThrows(BusinessException.class, () -> service.uploadFile(
                "owner", "/test",
                new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[]{1})));

        assertEquals("FILE_OPERATION_FAILED", error.getErrorCode());
        assertEquals(1, chunks().size(), "an agent without uploadProtocol must not receive retries");
    }
}
