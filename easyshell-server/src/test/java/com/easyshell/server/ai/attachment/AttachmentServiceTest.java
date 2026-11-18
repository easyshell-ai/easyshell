package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;
import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.*;
import com.easyshell.server.ai.security.*;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AttachmentServiceTest {
    @TempDir Path directory;
    private final AiChatAttachmentRepository attachments = mock(AiChatAttachmentRepository.class);
    private final AiChatMessageRepository messages = mock(AiChatMessageRepository.class);
    private final UserRepository accounts = mock(UserRepository.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final Map<String, AiChatAttachment> stored = new HashMap<>();
    private AttachmentService service;

    @BeforeEach void setup() {
        for (long id : List.of(1L, 2L)) {
            var user = new User(); user.setId(id); user.setStatus(1);
            when(accounts.findById(id)).thenReturn(Optional.of(user));
        }
        var users = new LiteUserAccess(accounts);
        service = new AttachmentService(attachments, messages, users, new AiSessionAccess(sessions, users),
                new SensitiveDataFilter(), new AttachmentStorage(directory.toString()));
        when(attachments.saveAndFlush(any())).thenAnswer(call -> {
            AiChatAttachment item = call.getArgument(0); stored.put(item.getId(), item); return item;
        });
        when(attachments.findById(any())).thenAnswer(call -> Optional.ofNullable(stored.get(call.getArgument(0))));
        when(attachments.findForUpdate(any())).thenAnswer(call -> Optional.ofNullable(stored.get(call.getArgument(0))));
        when(attachments.findByMessageIdOrderByCreatedAtAsc(any())).thenAnswer(call ->
                stored.values().stream().filter(item -> java.util.Objects.equals(item.getMessageId(), call.getArgument(0))).toList());
    }

    private AttachmentService.View upload(String name, String type, byte[] content) {
        return service.upload(new MockMultipartFile("file", name, type, content), null, 1L);
    }

    @Test void realUploadDownloadAndFilteredTextAreAvailableAcrossActiveAccounts() {
        byte[] raw = "\uFEFF中文日志\npassword=do-not-share".getBytes(StandardCharsets.UTF_8);
        var view = upload("events.log", "text/plain", raw);
        assertThat(view.text()).contains("中文日志", "***").doesNotContain("do-not-share", "\uFEFF");
        assertThat(view.parseStatus()).isEqualTo("TEXT_EXTRACTED");
        assertThat(service.read(view.id(), 2L).id()).isEqualTo(view.id());
        assertThat(service.download(view.id(), 2L).bytes()).isEqualTo(raw);
        assertThat(directory.resolve(view.id() + ".blob")).exists();
        assertThat(service.resolveForChat(List.of(view.id()), null, 2L).get(0).text()).doesNotContain("do-not-share");
    }

    @Test void supportsJsonYamlMarkdownAndNeverClaimsImagePdfOrInvalidUtf8WasRead() {
        assertThat(upload("data.json", "application/json", "{\"token\":\"hidden\",\"ok\":1}".getBytes()).text())
                .contains("***").doesNotContain("hidden");
        assertThat(upload("data.yaml", "application/yaml", "password: hidden\nname: hello".getBytes()).text())
                .contains("hello").doesNotContain("hidden");
        assertThat(upload("notes.md", "text/markdown", "# hello".getBytes()).text()).isEqualTo("# hello");
        assertThatThrownBy(() -> upload("archive.zip", "application/octet-stream", new byte[]{1}))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(415));
        assertThatThrownBy(() -> upload("photo.png", "image/png", new byte[]{1}))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(415));
        assertThatThrownBy(() -> upload("report.pdf", "application/pdf", new byte[]{1}))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(415));
        assertThatThrownBy(() -> upload("bad.txt", "text/plain", new byte[]{(byte) 0xc3, 0x28}))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> upload("binary.txt", "text/plain", new byte[]{0, 1, 2}))
                .isInstanceOf(BusinessException.class);
    }

    @Test void imageBytesBecomeMediaForTheBoundMessage() {
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
        var view = upload("photo.png", "image/png", png);
        assertThat(view.parseStatus()).isEqualTo("IMAGE_READY");
        assertThat(view.text()).isEmpty();
        var session = new AiChatSession(); session.setId("s"); session.setUserId(1L);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        var message = new AiChatMessage(); message.setId(10L); message.setSessionId("s"); message.setRole("user");
        when(messages.findById(10L)).thenReturn(Optional.of(message));
        service.bindToMessage(List.of(view.id()), "s", 10L, 1L);
        var media = service.mediaForMessage("s", 10L, 1L);
        assertThat(media).hasSize(1);
        assertThat(media.get(0).getMimeType().toString()).isEqualTo("image/png");
        assertThat(media.get(0).getDataAsByteArray()).isEqualTo(png);
    }

    @Test void pdfTextIsExtracted() throws Exception {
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
            var bytes = new java.io.ByteArrayOutputStream();
            document.save(bytes);
            var view = upload("report.pdf", "application/pdf", bytes.toByteArray());
            assertThat(view.parseStatus()).isEqualTo("TEXT_EXTRACTED");
            assertThat(view.text()).contains("disk full alert");
        }
    }

    @Test void rejectsEmptySpoofedTypesAndUnsafeNamesBeforeWriting() throws Exception {
        var huge = mock(org.springframework.web.multipart.MultipartFile.class);
        when(huge.isEmpty()).thenReturn(false);
        when(huge.getSize()).thenReturn(AttachmentService.MAX_BYTES + 1);
        assertThatThrownBy(() -> service.upload(huge, null, 1L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(413));
        assertThatThrownBy(() -> upload("empty.txt", "text/plain", new byte[0])).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> upload("image.txt", "image/png", "hello".getBytes())).isInstanceOf(BusinessException.class);
        for (String name : List.of("../data.txt", "..\\data.txt", "bad\n.txt")) {
            assertThatThrownBy(() -> upload(name, "text/plain", "hello".getBytes())).isInstanceOf(BusinessException.class);
        }
        try (var files = Files.list(directory)) { assertThat(files.count()).isZero(); }
    }

    @Test void noAccountOrDisabledAccountFailsBeforeAttachmentLookup() {
        var view = upload("notes.txt", "text/plain", "hello".getBytes());
        var disabled = new User(); disabled.setId(2L); disabled.setStatus(0);
        when(accounts.findById(2L)).thenReturn(Optional.of(disabled));
        clearInvocations(attachments);
        for (Long id : Arrays.asList(null, 2L, 3L)) {
            assertThatThrownBy(() -> service.read(view.id(), id)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.download(view.id(), id)).isInstanceOf(BusinessException.class);
        }
        verifyNoInteractions(attachments);
    }

    @Test void bindingUsesStoredSessionAndRealUserMessageAndIsIdempotent() {
        var view = upload("notes.txt", "text/plain", "hello".getBytes());
        var session = new AiChatSession(); session.setId("s"); session.setUserId(1L);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        var message = new AiChatMessage(); message.setId(10L); message.setSessionId("s"); message.setRole("user");
        when(messages.findById(10L)).thenReturn(Optional.of(message));
        assertThat(service.bindToMessage(List.of(view.id()), "s", 10L, 2L)).hasSize(1);
        assertThat(service.bindToMessage(List.of(view.id()), "s", 10L, 2L)).hasSize(1);
        assertThat(service.read(view.id(), 2L).messageId()).isEqualTo(10L);
        assertThatThrownBy(() -> service.resolveForChat(List.of(view.id()), "s", 2L)).isInstanceOf(BusinessException.class);
        var other = new AiChatMessage(); other.setId(11L); other.setSessionId("s"); other.setRole("user");
        when(messages.findById(11L)).thenReturn(Optional.of(other));
        assertThatThrownBy(() -> service.bindToMessage(List.of(view.id()), "s", 11L, 2L)).isInstanceOf(BusinessException.class);
        when(sessions.findById("s")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.read(view.id(), 2L)).isInstanceOf(BusinessException.class);
    }

    @Test void cannotBindToAssistantOrWrongSessionAndBoundsCombinedContext() {
        var session = new AiChatSession(); session.setId("s");
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        var message = new AiChatMessage(); message.setSessionId("s"); message.setRole("assistant");
        when(messages.findById(10L)).thenReturn(Optional.of(message));
        var view = upload("notes.txt", "text/plain", "a".repeat(80_000).getBytes());
        assertThat(view.truncated()).isTrue();
        assertThatThrownBy(() -> service.bindToMessage(List.of(view.id()), "s", 10L, 2L)).isInstanceOf(BusinessException.class);
        message.setRole("user"); message.setSessionId("wrong");
        assertThatThrownBy(() -> service.bindToMessage(List.of(view.id()), "s", 10L, 2L)).isInstanceOf(BusinessException.class);
        var second = upload("second.txt", "text/plain", "hello".getBytes());
        var context = service.resolveForChat(List.of(view.id(), second.id()), null, 2L);
        assertThat(context.stream().mapToInt(c -> c.text().length()).sum()).isEqualTo(64_000);
        assertThat(context).allMatch(AttachmentService.Context::truncated);
        assertThatThrownBy(() -> service.resolveForChat(List.of(view.id(), view.id()), null, 2L))
                .isInstanceOf(BusinessException.class);
    }

    @Test void repositoryFailureRemovesBlob() throws Exception {
        doThrow(new IllegalStateException("database unavailable")).when(attachments).saveAndFlush(any());
        assertThatThrownBy(() -> upload("notes.txt", "text/plain", "hello".getBytes())).isInstanceOf(IllegalStateException.class);
        try (var files = Files.list(directory)) { assertThat(files.count()).isZero(); }
    }

    @Test void attachmentScopedToAnExistingSessionCannotBeUsedToCreateAnotherSession() {
        var session = new AiChatSession(); session.setId("s"); session.setUserId(1L);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        var view = service.upload(new MockMultipartFile("file", "notes.txt", "text/plain", "hello".getBytes()), "s", 1L);
        assertThat(service.resolveForChat(List.of(view.id()), "s", 2L)).hasSize(1);
        assertThatThrownBy(() -> service.resolveForChat(List.of(view.id()), null, 2L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
    }

    @Test void opaqueIdsAndSymlinksCannotReadArbitraryFiles() throws Exception {
        assertThatThrownBy(() -> service.download("../../etc/passwd", 2L)).isInstanceOf(BusinessException.class);
        var storage = new AttachmentStorage(directory.resolve("storage").toString());
        String id = UUID.randomUUID().toString();
        Files.createDirectories(directory.resolve("storage"));
        Path outside = directory.resolve("outside.txt"); Files.writeString(outside, "secret");
        Files.createSymbolicLink(directory.resolve("storage").resolve(id + ".blob"), outside);
        assertThatThrownBy(() -> storage.read(id, 6)).isInstanceOf(java.io.IOException.class);
        assertThatThrownBy(() -> storage.write(id, "overwrite".getBytes())).isInstanceOf(java.io.IOException.class);
        assertThat(Files.readString(outside)).isEqualTo("secret");
        Files.createSymbolicLink(directory.resolve("linked"), directory.resolve("storage"));
        assertThatThrownBy(() -> new AttachmentStorage(directory.resolve("linked").toString()).write(
                UUID.randomUUID().toString(), new byte[]{1})).isInstanceOf(java.io.IOException.class);
    }
}
