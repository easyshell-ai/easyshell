package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;
import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SessionFileToolsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AiChatAttachmentRepository repository = mock(AiChatAttachmentRepository.class);
    private final AiSessionAccess sessions = mock(AiSessionAccess.class);
    private final AiMessageContextService contexts = mock(AiMessageContextService.class);
    private final AttachmentParseProcess parser = mock(AttachmentParseProcess.class);
    private final Map<String, AiChatAttachment> rows = new HashMap<>();
    private final Map<String, ToolCallback> tools = new HashMap<>();
    private AttachmentStorage storage;
    private AttachmentService attachments;

    @BeforeEach void setup(@TempDir Path directory) {
        storage = new AttachmentStorage(directory.toString());
        attachments = new AttachmentService(repository, mock(AiChatMessageRepository.class), mock(LiteUserAccess.class),
                sessions, new SensitiveDataFilter(), storage, parser,
                new TransactionTemplate(mock(PlatformTransactionManager.class)), mock(EntityManager.class));
        var session = new AiChatSession();
        session.setId("local");
        session.setParentSessionId("parent");
        when(sessions.requireReadable("local", 7L)).thenReturn(session);
        when(contexts.activeMessages("local", 7L)).thenReturn(List.of(message(1, "parent", "user"),
                message(2, "local", "user"), message(3, "local", "assistant"), message(4, "local", "user")));
        when(repository.saveAndFlush(any())).thenAnswer(invocation -> {
            AiChatAttachment file = invocation.getArgument(0);
            rows.put(file.getId(), file);
            return file;
        });
        when(repository.findById(anyString())).thenAnswer(call -> Optional.ofNullable(rows.get(call.getArgument(0))));
        when(repository.findByMessageIdInOrderByCreatedAtAsc(anyCollection())).thenAnswer(call -> {
            Collection<Long> ids = call.getArgument(0);
            return rows.values().stream().filter(row -> row.getMessageId() != null && ids.contains(row.getMessageId())).toList();
        });
        var context = new AiToolContext(7L, "ip", "local", new AiToolContext.Global(), ChatExecutionMode.PLAN);
        for (var tool : new SessionFileTools(contexts, attachments).callbacks(context)) {
            tools.put(tool.getToolDefinition().name(), tool);
        }
    }

    @AfterEach void close() {
        attachments.shutdownParsing();
    }

    @Test void readsOnlyLocalActiveUserBindingsOwnedByTheCaller() throws Exception {
        assertThat(tools.keySet()).containsExactlyInAnyOrder("findFiles", "readFile");
        tools.values().forEach(tool -> assertThat(tool.getToolDefinition().inputSchema())
                .doesNotContain("sessionId", "userId", "messageId", "path", "sourceId"));
        var allowed = upload("visible.txt", "ok", 2L);
        upload("inherited.txt", "parent", 1L).setSessionId("parent");
        upload("wrong-source.txt", "parent", 2L).setSessionId("parent");
        upload("forged.txt", "wrong message", 1L);
        upload("assistant.txt", "assistant", 3L);
        upload("stale.txt", "reverted", 5L);
        upload("unsent.txt", "unbound", null);
        upload("private.txt", "other user", 2L).setUploaderUserId(8L);
        upload("other.pem", "key", 2L);
        upload("id_ed25519", "key", 2L);
        upload("renamed.txt", "-----BEGIN OPENSSH PRIVATE KEY-----\nmaterial\n-----END OPENSSH PRIVATE KEY-----", 2L);
        var found = call("findFiles", Map.of());
        assertThat(found.path("items").size()).isEqualTo(1);
        assertThat(found.at("/items/0/versionId").asText()).isEqualTo(allowed.getId());
        for (String id : rows.keySet()) {
            if (!id.equals(allowed.getId())) assertThat(read(id)).isEqualTo(json.readTree("{\"status\":\"NOT_FOUND\"}"));
        }
        assertThat(read("../other.txt").path("status").asText()).isEqualTo("NOT_FOUND");
        assertThat(read("reuse:" + allowed.getId()).path("status").asText()).isEqualTo("NOT_FOUND");
    }

    @Test void rechecksTheActiveBranchAndAccessOnEveryCall() throws Exception {
        var file = upload("notes.txt", "material", 4L);
        assertThat(read(file.getId()).path("text").asText()).isEqualTo("material");
        when(contexts.activeMessages("local", 7L)).thenReturn(List.of(message(2, "local", "user")));
        assertThat(read(file.getId()).path("status").asText()).isEqualTo("NOT_FOUND");
        assertThat(call("findFiles", Map.of()).path("items").size()).isZero();
        when(contexts.activeMessages("local", 7L)).thenReturn(List.of(message(4, "local", "user")));
        when(sessions.requireReadable("local", 7L)).thenThrow(new BusinessException(403, "denied"));
        assertThat(read(file.getId()).path("status").asText()).isEqualTo("NOT_FOUND");
        assertThat(call("findFiles", Map.of()).path("status").asText()).isEqualTo("NOT_FOUND");
    }

    @Test void explicitReuseExposesOnlyItsBindingAndRequiresAnAvailableOriginal() throws Exception {
        var source = upload("source.txt", "attached", 1L);
        source.setSessionId("parent");
        var alias = upload("source.txt", "attached", 2L);
        alias.setSourceId(source.getId());
        storage.delete(alias.getId());
        assertThat(call("findFiles", Map.of()).toString()).contains(alias.getId()).doesNotContain(source.getId());
        assertThat(read(alias.getId()).path("text").asText()).isEqualTo("attached");
        assertThat(read(source.getId()).path("status").asText()).isEqualTo("NOT_FOUND");
        source.setUploaderUserId(8L);
        assertThat(read(alias.getId()).path("status").asText()).isEqualTo("NOT_FOUND");
        source.setUploaderUserId(7L);
        storage.delete(source.getId());
        assertThat(read(alias.getId()).path("status").asText()).isEqualTo("NOT_FOUND");
    }

    @Test void searchPaginatesMatchesAndReadsBeyondThePreviewInFilteredCodePoints() throws Exception {
        var first = upload("one.log", "a".repeat(70_000) + "🙂Needle password=hidden", 2L);
        var second = upload("needle.log", "other", 4L);
        var page = call("findFiles", Map.of("query", "NEEDLE", "limit", 1));
        assertThat(page.at("/items/0/versionId").asText()).isEqualTo(first.getId());
        assertThat(page.toString()).doesNotContain("password", "hidden", "🙂");
        var next = call("findFiles", Map.of("query", "NEEDLE", "limit", 1, "cursor", page.path("nextCursor").asInt()));
        assertThat(next.at("/items/0/versionId").asText()).isEqualTo(second.getId());
        assertThat(next.has("nextCursor")).isFalse();
        assertThat(call("findFiles", Map.of("query", "hidden")).path("items").size()).isZero();
        var chunk = call("readFile", Map.of("versionId", first.getId(), "offset", 70_000, "limit", 1));
        assertThat(chunk.path("text").asText()).isEqualTo("🙂");
        var tail = call("readFile", Map.of("versionId", first.getId(), "offset", chunk.path("nextOffset").asInt()));
        assertThat(tail.path("text").asText()).isEqualTo("Needle password=***");
        assertThat(tail.has("nextOffset")).isFalse();
        assertThat(call("readFile", Map.of("versionId", first.getId(), "offset", Integer.MAX_VALUE))
                .path("status").asText()).isEqualTo("OUT_OF_RANGE");
        assertThat(call("readFile", Map.of("versionId", first.getId(), "limit", 8001))
                .path("status").asText()).isEqualTo("INVALID_ARGUMENTS");
        assertThat(call("findFiles", Map.of("cursor", -1)).path("status").asText()).isEqualTo("INVALID_ARGUMENTS");
    }

    @Test void imageAndOversizedTextReportLimitsWithoutReturningBytesOrDiagnostics() throws Exception {
        var image = bind(new MockMultipartFile("file", "screenshot.png", "image/png",
                new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10}), 2L);
        ReflectionTestUtils.setField(attachments, "textMaxBytes", 3L);
        var oversized = upload("large.txt", "too large", 4L);
        var result = read(image.getId());
        assertThat(result.path("parseStatus").asText()).isEqualTo("IMAGE_ONLY");
        assertThat(result.path("mediaDelivered").asBoolean(true)).isFalse();
        assertThat(result.toString()).doesNotContain("iVBOR", "bytes", "\"text\"");
        var skipped = read(oversized.getId());
        assertThat(skipped.path("status").asText()).isEqualTo("TEXT_UNAVAILABLE");
        assertThat(skipped.path("parseStatus").asText()).isEqualTo("SIZE_LIMIT");
        assertThat(skipped.has("text")).isFalse();
        ReflectionTestUtils.setField(attachments, "textMaxBytes", 10L);
        assertThat(read(oversized.getId()).path("text").asText()).isEqualTo("too large");
        verifyNoInteractions(parser);
    }

    @Test void pdfReportsTypedFailuresAndOnlyActualRenderedPageNumbers() throws Exception {
        var timeout = AttachmentParseProcess.Text.failed(AttachmentParseProcess.Status.TIMEOUT);
        when(parser.extractText(any(), anyLong(), anyInt(), anyInt(), anyLong())).thenReturn(timeout, timeout,
                new AttachmentParseProcess.Text("body token=hidden", AttachmentParseProcess.Status.OK, 2, 4, false));
        var pdf = bind(new MockMultipartFile("file", "report.pdf", "application/pdf",
                "%PDF-fixture".getBytes(StandardCharsets.US_ASCII)), 2L);
        var listing = call("findFiles", Map.of());
        assertThat(listing.at("/items/0/parseStatus").asText()).isEqualTo("PDF_UNVERIFIED");
        assertThat(listing.at("/items/0/uploadParseStatus").asText()).isEqualTo("TIMEOUT");
        var failure = read(pdf.getId());
        assertThat(failure.path("parseStatus").asText()).isEqualTo("TIMEOUT");
        assertThat(failure.has("text")).isFalse();
        assertThat(failure.has("textPages")).isFalse();
        assertThat(failure.path("extractionCoverage").asText()).isEqualTo("NONE");
        when(parser.render(any(), anyLong(), anyInt(), anyLong(), anyLong(), anyInt(), anyInt(), anyLong()))
                .thenReturn(new AttachmentParseProcess.Render(List.of(new AttachmentParseProcess.Page(2, new byte[]{1, 2, 3})),
                        AttachmentParseProcess.Status.OK));
        var result = read(pdf.getId());
        assertThat(result.path("text").asText()).isEqualTo("body token=***");
        assertThat(result.path("renderedPages").toString()).isEqualTo("[2]");
        assertThat(result.path("textPages").asInt()).isEqualTo(2);
        assertThat(result.path("totalPages").asInt()).isEqualTo(4);
        assertThat(result.path("extractionCoverage").asText()).isEqualTo("PAGE_LIMIT");
        assertThat(attachments.read(pdf.getId(), 7L).parseStatus()).isEqualTo("TIMEOUT");
        assertThat(result.path("mediaDelivered").asBoolean(true)).isFalse();
        assertThat(result.path("textMayBePartial").asBoolean()).isTrue();
        assertThat(result.toString()).doesNotContain("AQID", "hidden", "png", "fixture");
        when(contexts.activeMessages("local", 7L)).thenReturn(List.of(message(2, "local", "user")))
                .thenReturn(List.of());
        assertThat(read(pdf.getId()).path("status").asText()).isEqualTo("NOT_FOUND");
    }

    private static AiChatMessage message(long id, String sessionId, String role) {
        var message = new AiChatMessage();
        message.setId(id);
        message.setSessionId(sessionId);
        message.setRole(role);
        return message;
    }

    private AiChatAttachment upload(String name, String text, Long messageId) {
        return bind(new MockMultipartFile("file", name, "text/plain", text.getBytes(StandardCharsets.UTF_8)), messageId);
    }

    private AiChatAttachment bind(MockMultipartFile file, Long messageId) {
        var row = rows.get(attachments.upload(file, null, 7L).id());
        row.setSessionId("local");
        row.setMessageId(messageId);
        return row;
    }

    private JsonNode read(String versionId) throws Exception {
        return call("readFile", Map.of("versionId", versionId));
    }

    private JsonNode call(String name, Map<String, Object> args) throws Exception {
        return json.readTree(tools.get(name).call(json.writeValueAsString(args)));
    }
}
