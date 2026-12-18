package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository;
import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.*;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.flyway.enabled=false",
        "spring.jpa.properties.hibernate.generate_statistics=true"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AttachmentInferenceTest {
    @DynamicPropertySource static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManagerFactory factory;
    @Autowired AiChatAttachmentRepository repository;
    private final AiSessionAccess access = mock(AiSessionAccess.class);
    private final AiMessageContextService contexts = mock(AiMessageContextService.class);
    private final AttachmentParseProcess parser = mock(AttachmentParseProcess.class);
    private final OrchestrationRun run = new OrchestrationRun("run");
    private final String session = UUID.randomUUID().toString();
    private final AiToolContext actor = new AiToolContext(7L, "ip", session, new AiToolContext.Global());
    private final AiChatMessage user = new AiChatMessage();
    private AttachmentService attachments;
    private AttachmentStorage storage;
    private SessionFileTools tools;

    @BeforeEach void setup(@TempDir Path directory) {
        storage = spy(new AttachmentStorage(directory.toString()));
        attachments = new AttachmentService(repository, null, mock(LiteUserAccess.class), access, new SensitiveDataFilter(), storage,
                parser, null, null);
        tools = new SessionFileTools(contexts, attachments);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES (?,7,'test',1)", session);
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES (?,'user','request')", session);
        user.setId(jdbc.queryForObject("SELECT id FROM ai_chat_message WHERE session_id=?", Long.class, session));
        user.setSessionId(session);
        user.setRole("user");
        user.setContent("request");
        when(contexts.activeMessages(session, 7L)).thenReturn(List.of(user));
        when(access.requireReadable(anyString(), eq(7L))).thenAnswer(invocation -> {
            var current = new AiChatSession();
            current.setId(invocation.getArgument(0));
            return current;
        });
    }

    @AfterEach void close() {
        run.finishScheduling();
        attachments.shutdownParsing();
    }

    private String file(String name, String type, byte[] bytes, String text, String source) throws Exception {
        String id = UUID.randomUUID().toString();
        if (source == null) storage.write(id, bytes);
        Integer pages = type.equals("application/pdf") ? 3 : null;
        String status = type.startsWith("image/") ? "IMAGE_READY" : text.isEmpty() ? "NO_TEXT" : "TEXT_EXTRACTED";
        jdbc.update("""
                INSERT INTO ai_chat_attachment(id,original_name,media_type,size_bytes,uploader_user_id,
                    session_id,message_id,extracted_text,created_at,source_id,parse_status,text_pages,total_pages)
                VALUES(?,?,?,?,7,?,?,?,CURRENT_TIMESTAMP,?,?,?,?)
                """, id, name, type, bytes.length, session, user.getId(), text, source, status, pages, pages);
        return id;
    }

    private List<Message> history() throws Exception {
        return history(List.of(user), session);
    }

    private List<Message> history(List<AiChatMessage> rows, String current) throws Exception {
        return ReflectionTestUtils.invokeMethod(chat(), "renderHistory", rows, 7L, current,
                AiChatService.HistoryScope.GLOBAL, Map.of());
    }

    private AiChatService chat() throws Exception {
        var constructor = AiChatService.class.getDeclaredConstructors()[0];
        var chat = (AiChatService) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> type == AttachmentService.class ? attachments : mock(type)).toArray());
        ReflectionTestUtils.setField(chat, "sensitiveDataFilter", new SensitiveDataFilter());
        return chat;
    }

    @Test void preflightReadsSixOriginalsOnceAndKeepsCallerOrder() throws Exception {
        var originals = new ArrayList<String>();
        for (int i = 0; i < 6; i++) originals.add(file("note-" + i + ".txt", "text/plain", new byte[]{1}, "note", null));
        originals.sort(Comparator.reverseOrder());
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        var result = attachments.resolveForChat(originals.stream().map(id -> "reuse:" + id).toList(), session, 7L);
        assertThat(stats.getPrepareStatementCount()).isOne();
        assertThat(result).extracting(AttachmentService.Context::attachmentId).containsExactlyElementsOf(originals);
    }

    @Test void unprovenExtractsStayOutOfHistoryAndPreviewsButTheOwnerCanReadTheBlob() throws Exception {
        String id = file("legacy.txt", "text/plain", "actual token=hidden".getBytes(), "unsafe cached body", null);
        var library = new AttachmentLibrary(jdbc, repository, storage, mock(LiteUserAccess.class), new SensitiveDataFilter());
        for (String code : Arrays.asList(null, "UNKNOWN_CODE", "TIMEOUT", "TEXT_CHAR_LIMIT")) {
            jdbc.update("UPDATE ai_chat_attachment SET parse_status=? WHERE id=?", code, id);
            assertThat(attachments.resolveForChat(List.of("reuse:" + id), session, 7L)).isEmpty();
            assertThat(history()).extracting(Message::getText).containsExactly("request");
            var view = attachments.read(id, 7L);
            assertThat(view.parseStatus()).isEqualTo("UNAVAILABLE");
            assertThat(view.extractionCoverage()).isEqualTo("UNKNOWN");
            assertThat(view.text()).isEmpty();
            assertThat(library.list(7L, "legacy.txt", 0, 50).items()).filteredOn(item -> id.equals(item.id()))
                    .singleElement().satisfies(item -> {
                        assertThat(item.parseStatus()).isEqualTo("UNAVAILABLE");
                        assertThat(item.extractionCoverage()).isEqualTo("UNKNOWN");
                    });
        }
        jdbc.update("UPDATE ai_chat_attachment SET parse_status=NULL WHERE id=?", id);
        var read = Arrays.stream(tools.callbacks(actor)).filter(tool -> tool.getToolDefinition().name().equals("readFile"))
                .findFirst().orElseThrow();
        assertThat(read.call("{\"versionId\":\"" + id + "\"}"))
                .contains("actual token=***", "TEXT_EXTRACTED", "COMPLETE").doesNotContain("unsafe cached body", "hidden");
        assertThat(history()).extracting(Message::getText).containsExactly("request");
    }

    @Test void missingOrImpossiblePageEvidenceDoesNotCertifyPdfMaterial() throws Exception {
        String id = file("legacy.pdf", "application/pdf", new byte[]{1}, "unsafe cached PDF", null);
        when(parser.render(any(), anyLong(), anyInt(), anyLong(), anyLong(), anyInt(), anyInt(), anyLong()))
                .thenReturn(new AttachmentParseProcess.Render(List.of(), AttachmentParseProcess.Status.OK));
        for (Integer count : Arrays.asList(null, -1, 0, 4)) {
            jdbc.update("UPDATE ai_chat_attachment SET text_pages=? WHERE id=?", count, id);
            assertThat(history()).extracting(Message::getText).containsExactly("request");
            var metadata = attachments.metadataForMessages(session, List.of(user.getId()), 7L).get(user.getId()).get(0);
            assertThat(metadata.parseStatus()).isEqualTo("UNAVAILABLE");
            assertThat(metadata.textPages()).isNull();
            assertThat(metadata.totalPages()).isNull();
        }
        jdbc.update("UPDATE ai_chat_attachment SET text_pages=2 WHERE id=?", id);
        var prepared = history();
        assertThat(prepared.get(0).getText()).contains("unsafe cached PDF", "PAGE_LIMIT", "\"textPages\":2", "\"totalPages\":3");
        tools.revalidate(run, actor, prepared);
        var library = new AttachmentLibrary(jdbc, repository, storage, mock(LiteUserAccess.class), new SensitiveDataFilter());
        assertThat(library.list(7L, "legacy.pdf", 0, 50).items()).filteredOn(item -> id.equals(item.id())).singleElement()
                .satisfies(item -> {
                    assertThat(item.parseStatus()).isEqualTo("TEXT_EXTRACTED");
                    assertThat(item.extractionCoverage()).isEqualTo("PAGE_LIMIT");
                    assertThat(item.textPages()).isEqualTo(2);
                    assertThat(item.totalPages()).isEqualTo(3);
                });
        jdbc.update("UPDATE ai_chat_attachment SET text_pages=3 WHERE id=?", id);
        assertThatThrownBy(() -> tools.revalidate(run, actor, prepared)).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_chat_attachment SET text_pages=2,parse_status=NULL WHERE id=?", id);
        assertThatThrownBy(() -> tools.revalidate(run, actor, prepared)).isInstanceOf(BusinessException.class);
    }

    @Test void readsEachHistorySourceInBatchesAndRetainsIndependentTextAndMediaProofs() throws Exception {
        var text = file("first.txt", "text/plain", new byte[]{1}, "first text", null);
        var image = file("first.png", "image/png", new byte[]{2}, "", null);
        String fork = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES (?,7,'fork',1)", fork);
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES (?,'user','local')", fork);
        var local = new AiChatMessage();
        local.setSessionId(fork);
        local.setId(jdbc.queryForObject("SELECT id FROM ai_chat_message WHERE session_id=?", Long.class, fork));
        local.setRole("user");
        local.setContent("local");
        var localText = file("second.txt", "text/plain", new byte[]{3}, "second text", null);
        var localImage = file("second.png", "image/png", new byte[]{4}, "", null);
        jdbc.update("UPDATE ai_chat_attachment SET session_id=?,message_id=? WHERE id IN (?,?)",
                fork, local.getId(), localText, localImage);
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES (?,'user','next')", fork);
        var next = new AiChatMessage();
        next.setSessionId(fork);
        next.setId(jdbc.queryForObject("SELECT MAX(id) FROM ai_chat_message WHERE session_id=?", Long.class, fork));
        next.setRole("user");
        next.setContent("next");
        var nextText = file("third.txt", "text/plain", new byte[]{5}, "third text", null);
        jdbc.update("UPDATE ai_chat_attachment SET session_id=?,message_id=? WHERE id=?", fork, next.getId(), nextText);
        var rows = new ArrayList<>(List.of(user, local, next));
        for (long i = 1; i <= 128; i++) {
            var row = new AiChatMessage();
            row.setId(next.getId() + i);
            row.setSessionId(session);
            row.setRole("user");
            row.setContent("plain");
            rows.add(row);
        }
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        var rendered = history(rows, fork);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(3);
        verify(access).requireReadable(session, 7L);
        verify(access).requireReadable(fork, 7L);
        assertThat(rendered).hasSize(rows.size() + 3);
        assertThat(rendered.get(0).getText()).contains(session, "first text").doesNotContain("second text");
        assertThat(rendered.get(2).getText()).contains(fork, "second text").doesNotContain("first text", "third text");
        assertThat(rendered.get(4).getText()).contains(fork, "third text").doesNotContain("second text");
        assertThat(rendered.get(1).getText()).isEqualTo("request");
        assertThat(rendered.get(3).getText()).isEqualTo("local");
        var expected = List.of(text, image, localText, localImage, nextText);
        for (int index = 0; index < expected.size(); index++) {
            var versions = new HashSet<AttachmentInputs.Version>();
            AttachmentInputs.collect(List.of(rendered.get(index)), 7L, versions);
            assertThat(versions).extracting(AttachmentInputs.Version::id).containsExactly(expected.get(index));
            var proof = AttachmentInputs.evidence((UserMessage) rendered.get(index), 7L);
            var row = rows.get(index / 2);
            assertThat(proof.sessionId()).isEqualTo(row.getSessionId());
            assertThat(proof.messageId()).isEqualTo(row.getId());
            assertThat(proof.attachments()).extracting(AttachmentInputs.Part::attachmentId).containsExactly(expected.get(index));
        }
        assertThat(AttachmentInputs.evidence((UserMessage) rendered.get(6), 7L))
                .isEqualTo(new AttachmentInputs.Evidence(session, rows.get(3).getId(), List.of()));
        var state = new AiMessageContextRepository.State(fork, 0, null, session, user.getId(), "THROUGH");
        new AiMessageContextRepository(jdbc).initialize(state, List.of(
                new AiMessageContextRepository.Entry(session, user.getId()),
                new AiMessageContextRepository.Entry(fork, local.getId()),
                new AiMessageContextRepository.Entry(fork, next.getId())), 7, "FORK");
        var branch = new AiToolContext(7L, "ip", fork, new AiToolContext.Global());
        tools.revalidate(run, branch, rendered);
        storage.delete(localImage);
        assertThatThrownBy(() -> tools.revalidate(run, branch, rendered)).isInstanceOf(BusinessException.class);
    }

    @Test void resumeRebuildsOrderedDigestsFromFilteredTextAndRenderedPagesOnly() throws Exception {
        var id = file("private.pdf", "application/pdf", new byte[]{1}, "abc", null);
        var pages = List.of(new AttachmentParseProcess.Page(1, new byte[]{1}),
                new AttachmentParseProcess.Page(3, new byte[]{2}));
        when(parser.render(any(), anyLong(), anyInt(), anyLong(), anyLong(), anyInt(), anyInt(), anyLong()))
                .thenReturn(new AttachmentParseProcess.Render(pages, AttachmentParseProcess.Status.OK));
        var messages = history();
        var reference = (UserMessage) messages.get(0);
        var request = (UserMessage) messages.get(1);
        var text = AttachmentInputs.evidence(reference, 7L);
        var media = AttachmentInputs.evidence(request, 7L);
        var material = text.attachments().get(0);
        assertThat(material.kind()).isEqualTo(AttachmentInputs.Kind.TEXT);
        assertThat(material.sha256()).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(media.attachments()).extracting(AttachmentInputs.Part::page).containsExactly(1, 3);
        assertThat(media.attachments()).extracting(AttachmentInputs.Part::sha256).containsExactly(
                "4bf5122f344554c53bde2ebb8cd2b7e3d1600ad631c385a5d7cce23c7785459a",
                "dbc1b4c900ffe48d575b5da5c638040125f65db0fe3e24494b76ea986457d986");
        assertThat(media.attachments()).allSatisfy(part -> {
            assertThat(part.kind()).isEqualTo(AttachmentInputs.Kind.PDF_PAGE);
            assertThat(part.attachmentId()).isEqualTo(id);
            assertThat(part.revision()).isEqualTo(material.revision());
        });
        assertThat(new ObjectMapper().writeValueAsString(List.of(text, media)))
                .doesNotContain("private.pdf", "\"abc\"", "fileKey", "uploader", "AQ==", "Ag==");
        assertThat(reference.getText()).doesNotContain(material.sha256(), material.revision());
        assertThat(request.getText()).isEqualTo("request");
        var swapped = UserMessage.builder().text(request.getText()).metadata(request.getMetadata())
                .media(List.of(request.getMedia().get(1), request.getMedia().get(0))).build();
        assertThatThrownBy(() -> AttachmentInputs.evidence(swapped, 7L)).isInstanceOf(BusinessException.class);

        var row = mock(AiChatContinuationService.Row.class);
        when(row.sessionId()).thenReturn(session);
        when(row.userId()).thenReturn(7L);
        var payload = mock(ContinuationPayload.class);
        when(payload.messages()).thenReturn(List.of(ContinuationPayload.message(request)));
        var constructor = Class.forName("com.easyshell.server.ai.service.ResumeHistory").getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var active = constructor.newInstance(List.of(user), AiChatService.HistoryScope.GLOBAL, Map.of(), false);
        List<Message> resumed = ReflectionTestUtils.invokeMethod(chat(), "resumeMessages", payload, row, active);
        assertThat(resumed).extracting(m -> AttachmentInputs.evidence((UserMessage) m, 7L)).containsExactly(text, media);
    }

    @Test void historyRejectsMismatchedSourceSessionsBeforeReadingBlobs() throws Exception {
        var id = file("photo.png", "image/png", new byte[]{42}, "", null);
        jdbc.update("UPDATE ai_chat_attachment SET session_id=? WHERE id=?", "other", id);
        assertThatThrownBy(this::history).isInstanceOf(BusinessException.class);
        verify(storage, never()).read(anyString(), anyLong());
        var wrong = new AiChatSession();
        wrong.setId("different");
        when(access.requireReadable(session, 7L)).thenReturn(wrong);
        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        assertThatThrownBy(this::history).isInstanceOf(BusinessException.class);
        assertThat(stats.getPrepareStatementCount()).isZero();
    }

    @Test void rechecksSharedTextAgainstTheForkAndOriginalSourceEvenAfterCompaction() throws Exception {
        String original = file("a.txt", "text/plain", new byte[]{1}, "content", null);
        jdbc.update("UPDATE ai_chat_attachment SET message_id=NULL,session_id=NULL WHERE id=?", original);
        file("a.txt", "text/plain", new byte[]{1}, "content", original);
        var messages = history();
        assertThat(messages.get(0).getText()).contains("content").doesNotContain(original);
        clearInvocations(access);
        String fork = UUID.randomUUID().toString();
        var context = new AiToolContext(7L, "ip", fork, new AiToolContext.Global());
        var store = new AiMessageContextRepository(jdbc);
        var state = new AiMessageContextRepository.State(fork, 0, null, session, user.getId(), "THROUGH");
        store.initialize(state, List.of(new AiMessageContextRepository.Entry(session, user.getId())), 7, "FORK");
        tools.revalidate(run, context, messages);
        verify(access).requireReadable(session, 7L);
        verify(access).requireReadable(fork, 7L);
        jdbc.update("UPDATE ai_chat_attachment SET uploader_user_id=8 WHERE id=?", original);
        assertThatThrownBy(() -> tools.revalidate(run, context, List.of())).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_chat_attachment SET uploader_user_id=7 WHERE id=?", original);
        tools.revalidate(run, context, messages);
        store.advance(state, List.of(), 0L, 7, "REVERT");
        assertThatThrownBy(() -> tools.revalidate(run, context, messages)).isInstanceOf(BusinessException.class);
    }

    @Test void requiresServerProvenanceAndFreshAccessBeforeTheFirstInference() throws Exception {
        file("note.txt", "text/plain", new byte[]{1}, "content", null);
        var messages = history();
        var copy = UserMessage.builder().text(messages.get(0).getText())
                .metadata(Map.of(ContinuationPayload.REFERENCE, ContinuationPayload.ATTACHMENT)).build();
        assertThatThrownBy(() -> AttachmentInputs.evidence(copy, 7L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> AttachmentInputs.evidence((UserMessage) messages.get(0), 8L))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> tools.revalidate(run, actor, List.of(copy))).isInstanceOf(BusinessException.class);
        var other = new AiToolContext(8L, "ip", session, new AiToolContext.Global());
        assertThatThrownBy(() -> tools.revalidate(run, other, messages)).isInstanceOf(BusinessException.class);
        when(access.requireReadable(session, 7L)).thenThrow(new BusinessException(403, "DENIED"));
        assertThatThrownBy(() -> tools.revalidate(run, actor, messages)).isInstanceOf(BusinessException.class)
                .hasMessage("DENIED");
    }

    @Test void scopesListedAndReadVersionsToTheRunWithoutScanningOtherFilesOrRereadingBytes() throws Exception {
        String hidden = file("other.txt", "text/plain", new byte[]{42}, "", null);
        String listed = file("one.txt", "text/plain", new byte[]{42}, "", null);
        String read = file("two.txt", "text/plain", "data".getBytes(), "", null);
        for (var callback : tools.callbacks(actor)) {
            boolean listing = "findFiles".equals(callback.getToolDefinition().name());
            String args = listing ? "{\"query\":\"one.txt\"}" : "{\"versionId\":\"" + read + "\"}";
            assertThat(run.call(() -> callback.call(args))).contains(listing ? listed : "data").doesNotContain(hidden);
        }
        clearInvocations(storage, contexts);
        storage.delete(hidden);
        tools.revalidate(run, actor, List.of());
        tools.revalidate(run, actor, List.of());
        verify(storage, never()).read(anyString(), anyLong());
        verify(storage, never()).open(anyString(), anyLong());
        verifyNoInteractions(parser, contexts);
        jdbc.update("UPDATE ai_chat_attachment SET uploader_user_id=8 WHERE id=?", listed);
        assertThatThrownBy(() -> tools.revalidate(run, actor, List.of())).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_chat_attachment SET uploader_user_id=7 WHERE id=?", listed);
        storage.delete(read);
        assertThatThrownBy(() -> tools.revalidate(run, actor, List.of())).isInstanceOf(BusinessException.class);
        tools.revalidate(new OrchestrationRun("run"), actor, List.of());
    }

    @Test void emptyResponseCannotRetryWithWithdrawnMediaEvenWhenToolsAreDisabled() throws Exception {
        String id = file("photo.png", "image/png", new byte[]{42}, "", null);
        var request = new OrchestratorRequest();
        request.setUserId(7L);
        request.setSessionId(session);
        request.setHistory(history());
        request.setEnableTools(false);
        assertThat(((UserMessage) request.getHistory().get(0)).getMedia()).hasSize(1);
        var model = mock(ChatModel.class);
        var models = mock(ChatModelFactory.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(model.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("fixture").build());
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            storage.delete(id);
            return Flux.empty();
        });
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        var engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> type == ChatModelFactory.class ? models : mock(type)).toArray());
        ReflectionTestUtils.setField(engine, "sessionFileTools", tools);
        try {
            var events = engine.process(request, run).collectList().block(Duration.ofSeconds(8));
            assertThat(events).filteredOn(event -> event.getType() == AgentEvent.Type.ERROR)
                    .extracting(AgentEvent::getErrorCode).containsExactly(AgentEvent.Failure.ATTACHMENT_MATERIAL_UNAVAILABLE);
            verify(model, times(1)).stream(any(Prompt.class));
            verify(storage, times(1)).read(id, 1L);
            verify(storage, times(3)).stamp(id, 1L);
        } finally {
            ReflectionTestUtils.invokeMethod(engine, "shutdownWorkers");
        }
    }
}
