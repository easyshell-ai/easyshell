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
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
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
    private final EntityManager entityManager = mock(EntityManager.class);
    private final org.springframework.transaction.PlatformTransactionManager transactionManager =
            mock(org.springframework.transaction.PlatformTransactionManager.class);
    private final org.springframework.transaction.support.TransactionTemplate transactions =
            new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    private final Map<String, AiChatAttachment> stored = new HashMap<>();
    private LiteUserAccess users;
    private AttachmentParseProcess parser;
    private AttachmentService service;

    @BeforeEach void setup() {
        for (long id : List.of(1L, 2L)) {
            var user = new User(); user.setId(id); user.setStatus(1);
            when(accounts.findById(id)).thenReturn(Optional.of(user));
        }
        users = new LiteUserAccess(accounts);
        when(entityManager.find(eq(AiChatSession.class), anyString(), eq(LockModeType.PESSIMISTIC_WRITE)))
                .thenAnswer(call -> sessions.findById(call.getArgument(1, String.class)).orElse(null));
        parser = parser(AttachmentParseWorker.class.getName(), directory.resolve("parse-jobs"),
                2L * 1024 * 1024, 64L * 1024 * 1024, 16L * 1024 * 1024);
        service = serviceWith(parser);
        when(attachments.saveAndFlush(any())).thenAnswer(call -> {
            AiChatAttachment item = call.getArgument(0); stored.put(item.getId(), item); return item;
        });
        when(attachments.findById(any())).thenAnswer(call -> Optional.ofNullable(stored.get(call.getArgument(0))));
        when(attachments.findAllById(any())).thenAnswer(call -> {
            Iterable<String> ids = call.getArgument(0);
            var rows = new ArrayList<AiChatAttachment>();
            for (String id : ids) if (stored.containsKey(id)) rows.add(stored.get(id));
            Collections.reverse(rows);
            return rows;
        });
        when(attachments.findForUpdate(any())).thenAnswer(call -> Optional.ofNullable(stored.get(call.getArgument(0))));
        when(attachments.findByMessageIdOrderByCreatedAtAsc(any())).thenAnswer(call ->
                stored.values().stream().filter(item -> java.util.Objects.equals(item.getMessageId(), call.getArgument(0))).toList());
    }

    private AttachmentService serviceWith(AttachmentParseProcess process) {
        return new AttachmentService(attachments, messages, users, new AiSessionAccess(sessions, users),
                new SensitiveDataFilter(), new AttachmentStorage(directory.toString()), process, transactions, entityManager);
    }

    private static AttachmentParseProcess parser(String main, Path jobRoot, long maxTextOutputBytes,
                                                 long maxRenderOutputBytes, long maxPageOutputBytes) {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return new AttachmentParseProcess(new AttachmentParseProcess.Settings(java.toString(), "128m",
                System.getProperty("java.class.path"), main, jobRoot, maxTextOutputBytes,
                maxRenderOutputBytes, maxPageOutputBytes));
    }

    private AttachmentService.View upload(String name, String type, byte[] content) {
        return upload(service, name, type, content);
    }

    private AttachmentService.View upload(AttachmentService target, String name, String type, byte[] content) {
        return target.upload(new MockMultipartFile("file", name, type, content), null, 1L);
    }

    @Test void realUploadDownloadAndFilteredTextAreAvailableAcrossActiveAccounts() throws Exception {
        byte[] raw = "\uFEFF中文日志\npassword=do-not-share".getBytes(StandardCharsets.UTF_8);
        var view = upload("events.log", "text/plain", raw);
        assertThat(view.text()).contains("中文日志", "***").doesNotContain("do-not-share", "\uFEFF");
        assertThat(view.parseStatus()).isEqualTo("TEXT_EXTRACTED");
        assertThat(view.extractionCoverage()).isEqualTo("COMPLETE");
        assertThat(view.textPages()).isNull();
        assertThat(view.totalPages()).isNull();
        assertThat(service.read(view.id(), 2L).id()).isEqualTo(view.id());
        try (var stream = service.download(view.id(), 2L).stream()) {
            assertThat(stream.readAllBytes()).isEqualTo(raw);
        }
        assertThat(directory.resolve(view.id() + ".blob")).exists();
        assertThat(service.resolveForChat(List.of(view.id()), null, 1L).get(0).text()).doesNotContain("do-not-share");
        assertThatThrownBy(() -> service.resolveForChat(List.of(view.id()), null, 2L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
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
        assertThat(view.extractionCoverage()).isEqualTo("NONE");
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

    @Test void imageOverTheMediaBudgetIsStoredWithoutClaimingReadiness() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "mediaMaxBytes", 7L);
        var image = upload("large.png", "image/png", new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10});
        assertSkipped(image, "SIZE_LIMIT");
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
            assertThat(view.extractionCoverage()).isEqualTo("COMPLETE");
            assertThat(view.textPages()).isOne();
            assertThat(view.totalPages()).isOne();
            assertThat(view.text()).contains("disk full alert");
        }
    }

    @Test void transportCeilingDefaultsToTwentyMegabytes() {
        assertThat(AttachmentService.MAX_BYTES).isEqualTo(20L * 1024 * 1024);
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
        assertThatThrownBy(() -> service.bindToMessage(List.of(view.id()), "s", 10L, 2L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        assertThat(service.bindToMessage(List.of(view.id()), "s", 10L, 1L)).hasSize(1);
        assertThat(service.bindToMessage(List.of(view.id()), "s", 10L, 1L)).hasSize(1);
        assertThat(service.read(view.id(), 2L).messageId()).isEqualTo(10L);
        assertThatThrownBy(() -> service.resolveForChat(List.of(view.id()), "s", 1L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        var other = new AiChatMessage(); other.setId(11L); other.setSessionId("s"); other.setRole("user");
        when(messages.findById(11L)).thenReturn(Optional.of(other));
        assertThatThrownBy(() -> service.bindToMessage(List.of(view.id()), "s", 11L, 1L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        when(sessions.findById("s")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.read(view.id(), 2L)).isInstanceOf(BusinessException.class);
    }

    @Test void preflightBatchesOriginalsInRequestOrderAndRechecksReusedBlobs() throws Exception {
        String first = upload("first.txt", "text/plain", "first".getBytes()).id();
        String second = upload("second.txt", "text/plain", "second".getBytes()).id();
        var ids = List.of("reuse:" + second, first);
        assertThat(service.resolveForChat(ids, null, 1L)).extracting(AttachmentService.Context::attachmentId)
                .containsExactly(second, first);
        verify(attachments).findAllById(List.of(second, first));
        verify(attachments, never()).findById(anyString());
        verify(attachments, never()).findForUpdate(anyString());

        assertThatThrownBy(() -> service.resolveForChat(List.of(first, "reuse:" + first), null, 1L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(400));
        stored.remove(first);
        assertThatThrownBy(() -> service.resolveForChat(ids, null, 1L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
        Files.delete(directory.resolve(second + ".blob"));
        assertThatThrownBy(() -> service.resolveForChat(List.of("reuse:" + second), null, 1L))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
    }

    @Test void cannotBindToAssistantOrWrongSessionAndBoundsCombinedContext() {
        var session = new AiChatSession(); session.setId("s");
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        var message = new AiChatMessage(); message.setSessionId("s"); message.setRole("assistant");
        when(messages.findById(10L)).thenReturn(Optional.of(message));
        var view = upload("notes.txt", "text/plain", "a".repeat(80_000).getBytes());
        assertThat(view.truncated()).isTrue();
        assertThat(view.text()).hasSize(16_000);
        assertThat(view.extractionCoverage()).isEqualTo("COMPLETE");
        assertThatThrownBy(() -> service.bindToMessage(List.of(view.id()), "s", 10L, 1L)).isInstanceOf(BusinessException.class);
        message.setRole("user"); message.setSessionId("wrong");
        assertThatThrownBy(() -> service.bindToMessage(List.of(view.id()), "s", 10L, 1L)).isInstanceOf(BusinessException.class);
        var second = upload("second.txt", "text/plain", "hello".getBytes());
        var context = service.resolveForChat(List.of(view.id(), second.id()), null, 1L);
        assertThat(context.stream().mapToInt(c -> c.text().length()).sum()).isEqualTo(64_000);
        assertThat(context).allMatch(AttachmentService.Context::truncated);
        assertThat(context).extracting(AttachmentService.Context::extractionCoverage).containsExactly("COMPLETE");
        assertThatThrownBy(() -> service.resolveForChat(List.of(view.id(), view.id()), null, 1L))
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
        assertThatThrownBy(() -> service.resolveForChat(List.of(view.id()), "s", 2L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        assertThat(service.resolveForChat(List.of(view.id()), "s", 1L)).hasSize(1);
        assertThatThrownBy(() -> service.resolveForChat(List.of(view.id()), null, 1L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
    }

    @Test void oversizedUploadIsRejectedBeforeAnyBlobIsWritten() throws Exception {
        var huge = mock(org.springframework.web.multipart.MultipartFile.class);
        when(huge.isEmpty()).thenReturn(false);
        when(huge.getSize()).thenReturn(60L * 1024 * 1024);
        when(huge.getOriginalFilename()).thenReturn("huge.txt");
        when(huge.getContentType()).thenReturn("text/plain");

        assertThatThrownBy(() -> service.upload(huge, null, 1L))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(413));
        try (var files = Files.list(directory)) { assertThat(files.count()).isZero(); }
    }

    @Test void oversizedPdfIsStoredWithoutParsingIt() throws Exception {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "maxAttachmentBytes",
                40L * 1024 * 1024);
        Path pdf = directory.resolve("large.pdf");
        try (var file = new java.io.RandomAccessFile(pdf.toFile(), "rw")) {
            file.setLength(30L * 1024 * 1024);
            file.seek(0);
            file.write("%PDF-".getBytes(StandardCharsets.US_ASCII));
        }
        var view = service.upload(fileBacked("large.pdf", "application/pdf", pdf), null, 1L);
        assertThat(view.sizeBytes()).isEqualTo(30L * 1024 * 1024);
        assertSkipped(view, "SIZE_LIMIT");
    }

    @Test void oversizedTextIsStoredWithoutReadingItAsText() throws Exception {
        Path text = directory.resolve("large.log");
        Files.write(text, new byte[3 * 1024 * 1024]);
        var view = service.upload(fileBacked("large.log", "text/plain", text), null, 1L);
        assertThat(view.sizeBytes()).isEqualTo(3L * 1024 * 1024);
        assertSkipped(view, "SIZE_LIMIT");
    }

    private void assertSkipped(AttachmentService.View view, String reason) {
        assertThat(view.parseStatus()).isEqualTo(reason);
        assertThat(view.extractionCoverage()).isEqualTo("NONE");
        assertThat(view.textPages()).isNull();
        assertThat(view.totalPages()).isNull();
        assertThat(view.text()).isEmpty();
        assertThat(view.truncated()).isFalse();
        assertThat(stored.get(view.id()).getExtractedText()).isEmpty();
        assertThat(service.read(view.id(), 1L)).isEqualTo(view);
        assertThat(service.resolveForChat(List.of(view.id()), null, 1L)).isEmpty();
        assertThat(directory.resolve(view.id() + ".blob")).exists();
    }

    @Test void blankTextAndLiteralDiagnosticContentHaveIndependentReceipts() {
        var empty = upload("spaces.txt", "text/plain", "\uFEFF \r\n\t".getBytes(StandardCharsets.UTF_8));
        assertThat(empty.parseStatus()).isEqualTo("NO_TEXT");
        assertThat(empty.extractionCoverage()).isEqualTo("COMPLETE");
        assertThat(empty.text()).isEmpty();
        String literal = "…[PDF text truncated]";
        var actual = upload("literal.txt", "text/plain", literal.getBytes(StandardCharsets.UTF_8));
        assertThat(actual.parseStatus()).isEqualTo("TEXT_EXTRACTED");
        assertThat(actual.extractionCoverage()).isEqualTo("COMPLETE");
        assertThat(service.resolveForChat(List.of(empty.id(), actual.id()), null, 1L))
                .extracting(AttachmentService.Context::text).containsExactly(literal);
    }

    @Test void reuseCarriesTheActualPdfReceiptAndDoesNotCertifyUnprovenText() {
        var process = mock(AttachmentParseProcess.class);
        when(process.extractText(any(), anyLong(), anyInt(), anyInt(), anyLong())).thenReturn(
                new AttachmentParseProcess.Text("body password=hidden", AttachmentParseProcess.Status.OK, 2, 2, true));
        var target = serviceWith(process);
        var session = new AiChatSession(); session.setId("s"); session.setUserId(1L);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        var message = new AiChatMessage(); message.setId(10L); message.setSessionId("s"); message.setRole("user");
        when(messages.findById(10L)).thenReturn(Optional.of(message));
        when(attachments.save(any())).thenAnswer(call -> {
            AiChatAttachment alias = call.getArgument(0); stored.put(alias.getId(), alias); return alias;
        });
        try {
            var pdf = upload(target, "partial.pdf", "application/pdf", "%PDF-fixture".getBytes());
            assertThat(pdf.extractionCoverage()).isEqualTo("CHAR_LIMIT");
            assertThat(pdf.truncated()).isFalse();
            assertThat(pdf.text()).isEqualTo("body password=***");
            var legacy = upload("old.txt", "text/plain", "original".getBytes());
            stored.get(legacy.id()).setParseStatus(null);
            stored.get(legacy.id()).setExtractedText("unproven");
            var ids = List.of("reuse:" + legacy.id(), "reuse:" + pdf.id());
            assertThat(target.resolveForChat(ids, "s", 1L)).extracting(AttachmentService.Context::text)
                    .containsExactly(pdf.text());
            var context = target.bindToMessage(ids, "s", 10L, 1L);
            assertThat(context).singleElement().satisfies(material -> {
                assertThat(material.attachmentId()).isNotEqualTo(pdf.id());
                assertThat(material.text()).isEqualTo(pdf.text());
                assertThat(material.parseStatus()).isEqualTo("TEXT_EXTRACTED");
                assertThat(material.extractionCoverage()).isEqualTo("CHAR_LIMIT");
                assertThat(material.textPages()).isEqualTo(2);
                assertThat(material.totalPages()).isEqualTo(2);
                assertThat(material.truncated()).isFalse();
            });
            assertThat(target.contextForMessage("s", 10L, 1L)).containsExactlyElementsOf(context);
            var aliases = stored.values().stream().filter(file -> file.getSourceId() != null).toList();
            assertThat(aliases).hasSize(2);
            assertThat(aliases).filteredOn(file -> legacy.id().equals(file.getSourceId())).singleElement()
                    .satisfies(file -> assertThat(file.getExtractedText()).isEmpty());
            when(attachments.findByMessageIdInOrderByCreatedAtAsc(List.of(10L))).thenReturn(aliases);
            var metadata = target.metadataForMessages("s", List.of(10L), 1L).get(10L);
            assertThat(metadata).extracting(AttachmentService.Metadata::parseStatus,
                            AttachmentService.Metadata::extractionCoverage, AttachmentService.Metadata::textPages,
                            AttachmentService.Metadata::totalPages)
                    .containsExactlyInAnyOrder(tuple("TEXT_EXTRACTED", "CHAR_LIMIT", 2, 2),
                            tuple("UNAVAILABLE", "UNKNOWN", null, null));
        } finally {
            target.shutdownParsing();
        }
    }

    @Test void pdfTextIsLimitedToTheConfiguredPageCount() throws Exception {
        byte[] pdf = pdf(true);
        var view = upload("hundred.pdf", "application/pdf", pdf);
        assertThat(view.text()).contains("page 1", "page 50");
        assertThat(view.text()).doesNotContain("page 51");
        assertThat(view.parseStatus()).isEqualTo("TEXT_EXTRACTED");
        assertThat(view.extractionCoverage()).isEqualTo("PAGE_LIMIT");
        assertThat(view.textPages()).isEqualTo(50);
        assertThat(view.totalPages()).isEqualTo(100);
        assertThat(view.truncated()).isFalse();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "pdfMaxPages", 100);
        assertThat(service.read(view.id(), 1L)).isEqualTo(view);
    }

    @Test void hugePdfPageIsSkippedByThePixelBudget() throws Exception {
        byte[] pdf = pdf(false);
        var view = upload("huge-page.pdf", "application/pdf", pdf);
        assertThat(view.parseStatus()).isEqualTo("NO_TEXT");
        assertThat(view.extractionCoverage()).isEqualTo("COMPLETE");
        assertThat(view.textPages()).isOne();
        assertThat(view.totalPages()).isOne();
        assertThat(view.text()).isEmpty();
        var session = new AiChatSession(); session.setId("s"); session.setUserId(1L);
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        var message = new AiChatMessage(); message.setId(10L); message.setSessionId("s"); message.setRole("user");
        when(messages.findById(10L)).thenReturn(Optional.of(message));
        service.bindToMessage(List.of(view.id()), "s", 10L, 1L);

        assertThat(service.mediaForMessage("s", 10L, 1L)).isEmpty();
    }

    @Test void busyParserReturns503ForUploads() throws Exception {
        byte[] pdf = onePagePdf();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "parseTimeoutMs", 1L);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "parseSemaphore",
                new java.util.concurrent.Semaphore(0));

        assertThatThrownBy(() -> upload("busy.pdf", "application/pdf", pdf))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(503);
                    assertThat(e.getErrorCode()).isEqualTo("ATTACHMENT_PARSE_BUSY");
                });
    }

    @Test
    @Timeout(20)
    void parseTimeoutKillsWorkerAndReleasesThePermitOnlyAfterExit() throws Exception {
        var fixture = parser(AttachmentParseWorkerFixture.Sleep.class.getName(),
                directory.resolve("timeout-jobs"), 2L * 1024 * 1024, 64L * 1024 * 1024, 16L * 1024 * 1024);
        var timedService = serviceWith(fixture);
        org.springframework.test.util.ReflectionTestUtils.setField(timedService, "parseTimeoutMs", 400L);
        var permits = new java.util.concurrent.Semaphore(1);
        org.springframework.test.util.ReflectionTestUtils.setField(timedService, "parseSemaphore", permits);

        long started = System.nanoTime();
        var view = upload(timedService, "slow.pdf", "application/pdf", onePagePdf());
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertSkipped(view, "TIMEOUT");
        assertThat(permits.availablePermits()).isEqualTo(1);
        assertThat(fixture.activeProcessCount()).isZero();
        assertThat(elapsedMs).isLessThan(15_000L);
    }

    private org.springframework.web.multipart.MultipartFile fileBacked(String name, String type, Path path)
            throws Exception {
        var file = mock(org.springframework.web.multipart.MultipartFile.class);
        when(file.isEmpty()).thenReturn(false);
        when(file.getOriginalFilename()).thenReturn(name);
        when(file.getContentType()).thenReturn(type);
        when(file.getSize()).thenReturn(Files.size(path));
        when(file.getInputStream()).thenAnswer(call -> Files.newInputStream(path));
        return file;
    }

    private byte[] onePagePdf() throws Exception {
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage();
            document.addPage(page);
            try (var content = new org.apache.pdfbox.pdmodel.PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 12);
                content.newLineAtOffset(50, 700);
                content.showText("busy");
                content.endText();
            }
            var bytes = new java.io.ByteArrayOutputStream();
            document.save(bytes);
            return bytes.toByteArray();
        }
    }

    /** text=true produces 100 text pages; false produces one enormous (14400pt square) page. */
    private byte[] pdf(boolean text) throws Exception {
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument()) {
            int pages = text ? 100 : 1;
            for (int index = 0; index < pages; index++) {
                var page = text
                        ? new org.apache.pdfbox.pdmodel.PDPage()
                        : new org.apache.pdfbox.pdmodel.PDPage(
                                new org.apache.pdfbox.pdmodel.common.PDRectangle(14_400, 14_400));
                document.addPage(page);
                if (text) {
                    try (var content = new org.apache.pdfbox.pdmodel.PDPageContentStream(document, page)) {
                        content.beginText();
                        content.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 12);
                        content.newLineAtOffset(50, 700);
                        content.showText("page " + (index + 1));
                        content.endText();
                    }
                }
            }
            var bytes = new java.io.ByteArrayOutputStream();
            document.save(bytes);
            return bytes.toByteArray();
        }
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
