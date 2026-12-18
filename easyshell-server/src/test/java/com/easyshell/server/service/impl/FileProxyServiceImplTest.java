package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.time.Duration;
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
    private final FileProxyServiceImpl service = new FileProxyServiceImpl(handler, Duration.ofMillis(50));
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
        answer("owner", message -> """
                {"success":false,"errorCode":"FILE_NOT_FOUND","error":"access denied: /tmp/agent/files/root"}
                """);

        BusinessException error = assertThrows(BusinessException.class, () -> service.listFiles("owner", "/root"));

        assertEquals(404, error.getCode());
        assertEquals("FILE_NOT_FOUND", error.getErrorCode());
        assertFalse(error.getMessage().contains("/tmp/agent/files"));
    }

    @Test
    void legacyOrUnrecognizedFailuresCannotAssertAStatus() {
        var replies = List.of(
                "{\"success\":false,\"error\":\"/private/root: no such file or directory\"}",
                "{\"success\":false,\"error\":\"/private/root: access denied by security rules\"}",
                "{\"success\":false,\"errorCode\":\"file_not_found\"}",
                "{\"success\":false,\"errorCode\":\"ACCESS_DENIED \"}",
                "{\"success\":false,\"errorCode\":\"FILE_UNSAFE_PATH\",\"error\":\"does not exist\"}",
                "{\"success\":false,\"errorCode\":[\"ACCESS_DENIED\"]}",
                "{\"success\":false,\"errorCode\":\"FILE_NOT_FOUND" + "x".repeat(4096) + "\"}",
                "{\"success\":\"false\",\"errorCode\":\"ACCESS_DENIED\"}",
                "{\"success\":true,\"errorCode\":\"ACCESS_DENIED\"}",
                "{\"errorCode\":\"ACCESS_DENIED\"}");
        answer("owner", message -> replies.get(messages.size() - 1));
        for (int i = 0; i < replies.size(); i++) {
            var error = assertThrows(BusinessException.class, () -> service.delete("owner", "/test"));
            assertEquals(400, error.getCode());
            assertEquals("FILE_OPERATION_FAILED", error.getErrorCode());
            assertEquals("FILE_OPERATION_FAILED", error.getMessage());
        }
    }

    @Test
    void policyRefusalIsConsistentAcrossOperations() {
        answer("owner", message -> """
                {"success":false,"errorCode":"ACCESS_DENIED","error":"no such file: /private/root"}
                """);
        var errors = List.of(
                assertThrows(BusinessException.class, () -> service.mkdir("owner", "/folder")),
                assertThrows(BusinessException.class, () -> service.rename("owner", "/a", "/b")),
                assertThrows(BusinessException.class, () -> service.downloadFile("owner", "/file")),
                assertThrows(BusinessException.class, () -> service.uploadFile("owner", "/test",
                        new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[]{1}))));
        for (var error : errors) {
            assertEquals(403, error.getCode());
            assertEquals("ACCESS_DENIED", error.getErrorCode());
            assertFalse(error.getMessage().contains("/private"));
        }
        assertTrue(chunks().isEmpty());
    }

    @Test
    void downloadFailureAfterFirstChunkNeverExposesRawDiagnostics() {
        var replies = List.of(
                "{\"success\":false,\"error\":\"access denied: /private/root\"}",
                "{\"success\":false,\"errorCode\":\"FILE_NOT_FOUND\",\"error\":\"/private/root\"}",
                "{\"success\":false,\"errorCode\":\"/private/root\",\"errorCode\":\"ACCESS_DENIED\"}");
        answer("owner", message -> {
            service.handleFileResponse("owner", message.get("requestId").asText(),
                    "{\"data\":\"YQ==\",\"totalSize\":2,\"final\":false}");
            return replies.get(messages.size() - 1);
        });
        for (String code : List.of("FILE_OPERATION_FAILED", "FILE_NOT_FOUND", "FILE_OPERATION_FAILED")) {
            var body = service.downloadFile("owner", "/test").getBody();
            var output = new ByteArrayOutputStream();
            var error = assertThrows(BusinessException.class, () -> body.writeTo(output));
            assertEquals(code, error.getErrorCode());
            assertFalse(error.getMessage().contains("/private"));
            assertNull(error.getCause());
            assertArrayEquals(new byte[]{'a'}, output.toByteArray());
        }
    }

    @Test
    void typedUploadFailureIsTerminalEvenWithChecksummedRetries() {
        answer("owner", message -> "file_upload_start".equals(message.get("type").asText())
                ? "{\"success\":true,\"uploadProtocol\":2}"
                : mapper.createObjectNode().put("success", false).put("index", message.get("index").asInt())
                        .put("errorCode", message.get("index").asInt() == 0 ? "ACCESS_DENIED" : "FILE_OPERATION_FAILED")
                        .put("error", "/private/root").toString());
        var error = assertThrows(BusinessException.class, () -> service.uploadFile("owner", "/test",
                new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[CHUNK_SIZE + 1])));
        assertEquals(403, error.getCode());
        assertEquals("ACCESS_DENIED", error.getErrorCode());
        assertEquals(1, chunks().size());
        assertFalse(chunks().get(0).get("final").booleanValue());
        assertEquals(Map.of(), ReflectionTestUtils.getField(service, "pendingRequests"));
        assertEquals(Map.of(), ReflectionTestUtils.getField(service, "uploadWindows"));
    }

    @Test
    void protocol2OnlyExactIndexedSuccessCanCompleteAnOutstandingChunk() {
        answer("owner", message -> {
            if ("file_upload_start".equals(message.get("type").asText())) {
                return "{\"success\":true,\"uploadProtocol\":2}";
            }
            if (message.get("index").asInt() == 0) return "{\"success\":true,\"index\":0}";
            String id = message.get("requestId").asText();
            for (String invalid : List.of("{\"success\":true}", "{\"success\":true,\"index\":0}",
                    "{\"success\":true,\"index\":null}", "{\"success\":true,\"index\":\"1\"}",
                    "{\"success\":true,\"index\":1.0}", "{\"success\":true,\"index\":4294967297}",
                    "{\"success\":true,\"index\":1,\"index\":0}")) {
                service.handleFileResponse("owner", id, invalid);
            }
            service.handleFileResponse("owner", id + "_chunk_1", "{\"success\":true}");
            service.handleFileResponse("other", id, "{\"success\":true,\"index\":1}");
            return "{\"success\":false,\"index\":1,\"errorCode\":\"ACCESS_DENIED\"}";
        });
        var error = assertThrows(BusinessException.class, () -> service.uploadFile("owner", "/test",
                new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[CHUNK_SIZE + 1])));
        assertEquals("ACCESS_DENIED", error.getErrorCode());
        assertEquals(2, chunks().size());
    }

    @Test
    void lostPenultimateAckIsRecoveredBeforeTheAgentCommits() {
        var attempts = new AtomicInteger();
        answer("owner", message -> {
            if (message.has("protocol")) return "{\"success\":true,\"uploadProtocol\":2}";
            int index = message.required("index").intValue();
            if (index == 1 && attempts.incrementAndGet() == 1) return null;
            if (message.required("final").booleanValue()) assertEquals(2, attempts.get());
            return "{\"success\":true,\"index\":" + index + "}";
        });
        service.uploadFile("owner", "/test",
                new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[2 * CHUNK_SIZE + 1]));
        assertEquals(List.of(0, 1, 1, 2), chunks().stream().map(chunk -> chunk.get("index").asInt()).toList());
        assertEquals(chunks().get(1), chunks().get(2));
        assertTrue(chunks().get(3).get("final").booleanValue());
    }

    @Test
    void protocol2AcceptsReorderedIndexedAcksAndRejectsAmbiguousFailure() {
        answer("owner", message -> {
            if ("file_upload_start".equals(message.get("type").asText())) {
                return "{\"success\":true,\"uploadProtocol\":2}";
            }
            if (message.get("index").asInt() == 0) return null;
            if (message.get("final").booleanValue()) return "{\"success\":true,\"index\":2}";
            if (chunks().size() > 3) return "{\"success\":false,\"error\":\"/private/root\"}";
            String id = message.get("requestId").asText();
            service.handleFileResponse("owner", id, "{\"success\":true,\"index\":1}");
            service.handleFileResponse("owner", id, "{\"success\":true,\"index\":1}");
            return "{\"success\":true,\"index\":0}";
        });
        var file = new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[2 * CHUNK_SIZE + 1]);
        service.uploadFile("owner", "/test", file);
        var error = assertThrows(BusinessException.class, () -> service.uploadFile("owner", "/test", file));
        assertEquals("FILE_OPERATION_FAILED", error.getErrorCode());
        assertEquals(List.of(0, 1, 2, 0, 1), chunks().stream().map(chunk -> chunk.get("index").asInt()).toList());
    }

    @Test
    void legacyUnindexedUploadsStopBeforeSendingBeyondTheFirstRejectedChunk() {
        answer("owner", message -> message.path("index").asInt(-1) == 1
                ? "{\"success\":false,\"error\":\"/private/root\"}"
                : "{\"success\":true}");
        var error = assertThrows(BusinessException.class, () -> service.uploadFile("owner", "/test",
                new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[2 * CHUNK_SIZE + 1])));
        assertEquals("FILE_OPERATION_FAILED", error.getErrorCode());
        assertEquals(List.of(0, 1), chunks().stream().map(chunk -> chunk.get("index").asInt()).toList());
        assertEquals(Map.of(), ReflectionTestUtils.getField(service, "uploadWindows"));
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

    @Test
    void malformedProtocolCannotEnableRetriesAndStaleIndexedFailureCannotClaimAnotherChunk() {
        answer("owner", message -> {
            if ("file_upload_start".equals(message.get("type").asText())) {
                return "{\"success\":true,\"uploadProtocol\":\"2\"}";
            }
            service.handleFileResponse("owner", message.get("requestId").asText(),
                    "{\"success\":false,\"index\":7,\"errorCode\":\"ACCESS_DENIED\"}");
            return "{\"success\":false,\"error\":\"no such file\"}";
        });
        var error = assertThrows(BusinessException.class, () -> service.uploadFile("owner", "/test",
                new MockMultipartFile("file", "a.bin", "application/octet-stream", new byte[]{1})));
        assertEquals("FILE_OPERATION_FAILED", error.getErrorCode());
        assertEquals(1, chunks().size());
    }
}
