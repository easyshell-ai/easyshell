package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository;
import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.*;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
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

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.flyway.enabled=false"})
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
        attachments = new AttachmentService(repository, null, null, access, new SensitiveDataFilter(), storage,
                parser, null, null);
        tools = new SessionFileTools(contexts, attachments);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES (?,7,'test',1)", session);
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES (?,'user','request')", session);
        user.setId(jdbc.queryForObject("SELECT id FROM ai_chat_message WHERE session_id=?", Long.class, session));
        user.setSessionId(session);
        user.setRole("user");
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
        jdbc.update("""
                INSERT INTO ai_chat_attachment(id,original_name,media_type,size_bytes,uploader_user_id,
                    session_id,message_id,extracted_text,created_at,source_id)
                VALUES(?,?,?,?,7,?,?,?,CURRENT_TIMESTAMP,?)
                """, id, name, type, bytes.length, session, user.getId(), text, source);
        return id;
    }

    private List<Message> history() throws Exception {
        var constructor = AiChatService.class.getDeclaredConstructors()[0];
        var chat = constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> type == AttachmentService.class ? attachments : mock(type)).toArray());
        List<Message> history = new ArrayList<>();
        ReflectionTestUtils.invokeMethod(chat, "addAttachmentMaterials", history, user, 7L);
        UserMessage message = ReflectionTestUtils.invokeMethod(chat, "userMessageWithAttachments", user, "request", 7L);
        history.add(message);
        return history;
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
