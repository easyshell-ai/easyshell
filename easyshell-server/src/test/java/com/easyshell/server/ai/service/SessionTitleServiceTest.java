package com.easyshell.server.ai.service;

import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.memory.AiBackgroundTasks;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionTitleServiceTest {
    private final AiChatSession session = new AiChatSession();
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final ChatModel model = mock(ChatModel.class);
    private JdbcTemplate jdbc;

    @Test
    void cleanTitleRejectsMarkdownAndConversationalReplies() {
        String hijacked = "好，这个操作属于**只读低风险**，我可以直接执行，不需要你点确认卡。先跟你确认一下范围，避免白跑：\n## 需要你定两件事";
        assertThat(SessionTitleService.cleanTitle(hijacked)).isNull();
        assertThat(SessionTitleService.cleanTitle("## 磁盘排查报告\n详情如下")).isNull();
        assertThat(SessionTitleService.cleanTitle("好的，我来帮你排查磁盘。首先检查挂载点。")).isNull();
        assertThat(SessionTitleService.cleanTitle("```bash\ndf -h\n```")).isNull();
    }

    @Test
    void cleanTitleAcceptsConcisePlainTitleAndStripsWrapperNoise() {
        assertThat(SessionTitleService.cleanTitle("“两台主机磁盘占用排查”")).isEqualTo("两台主机磁盘占用排查");
        assertThat(SessionTitleService.cleanTitle("Disk usage check.")).isEqualTo("Disk usage check.");
        assertThat(SessionTitleService.cleanTitle("🚀".repeat(31))).isEqualTo("🚀".repeat(30));
    }

    @Test void searchAndCatalogDistinguishAPlaceholderFromAnIdenticalAuthoredTitle() throws Exception {
        fixture(List.of("unique message"));
        var search = new ChatSessionSearchService(jdbc, new SensitiveDataFilter());
        assertThat(AiChatService.toSessionVO(session).isTitlePending()).isTrue();
        assertThat(search.search("New chat", 81L)).isEmpty();
        assertThat(search.search("unique", 81L)).singleElement().satisfies(hit -> assertThat(hit.titlePending()).isTrue());
        jdbc.update("UPDATE ai_chat_session SET title_pending=FALSE WHERE id='root'");
        session.setTitlePending(false);
        assertThat(AiChatService.toSessionVO(session).isTitlePending()).isFalse();
        assertThat(search.search("New chat", 81L)).singleElement().satisfies(hit -> {
            assertThat(hit.titlePending()).isFalse();
            assertThat(hit.title()).isEqualTo("New chat");
        });
    }

    @Test void internalLaunchIsNeitherASearchHitNorASnippetForAnOtherwiseMatchingSession() throws Exception {
        fixture(List.of("human objective", "shared term", "shared term private envelope"));
        var search = new ChatSessionSearchService(jdbc, new SensitiveDataFilter());
        assertThat(search.search("private envelope", 81L)).isEmpty();
        assertThat(search.search("shared term", 81L)).singleElement()
                .satisfies(hit -> assertThat(hit.snippet()).isEqualTo("shared term"));
        jdbc.update("UPDATE ai_chat_message SET content='shared term private envelope' WHERE id=2");
        assertThat(search.search("private envelope", 81L)).singleElement()
                .satisfies(hit -> assertThat(hit.snippet()).isEqualTo("shared term private envelope"));
    }

    private SessionTitleService fixture(List<String> contents) throws Exception {
        var db = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(db);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(81,'owner','unused','USER',1)");
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,title,provider,message_count,title_pending)
                VALUES('root',81,'New chat','test',?,TRUE)
                """, contents.size());
        for (int i = 0; i < contents.size(); i++) {
            jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(?,'root','user',?)", i + 1, contents.get(i));
            jdbc.update("""
                    INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,delivery,message_id)
                    VALUES('root',?,81,81,?,'DIRECT',?)
                    """, "run-" + i, i == 2 ? "OPS_CONFIGURE" : "CHAT", i + 1);
        }
        session.setUserId(81L);
        session.setTitle("New chat");
        session.setTitlePending(true);
        when(sessions.findByIdForUpdate("root")).thenReturn(Optional.of(session));
        var background = mock(AiBackgroundTasks.class);
        when(background.submit(eq("title"), eq("root"), any())).thenAnswer(call -> {
            call.getArgument(2, Runnable.class).run();
            return true;
        });
        var models = mock(ChatModelFactory.class);
        when(models.getChatModel("test")).thenReturn(model);
        return new SessionTitleService(sessions, jdbc, models, background, new SensitiveDataFilter(),
                new DataSourceTransactionManager(db));
    }

    @Test
    void incompleteReplyFallsBackToTheMaskedOwnerExcerptWithoutRetry() throws Exception {
        var service = fixture(List.of("check token=hidden"));
        var generation = new Generation(new AssistantMessage("Invalid partial title"),
                ChatGenerationMetadata.builder().finishReason("length").build());
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(generation)));
        service.generateIfNeeded("root", 81L);
        verify(model).call(any(Prompt.class));
        verify(sessions).saveAndFlush(session);
        assertThat(session.getTitle()).isEqualTo("check token=***");
        assertThat(session.isTitlePending()).isFalse();
    }

    @Test
    void onlyActiveOwnerTextReachesTheModelAndAnExplicitDefaultTitleWins() throws Exception {
        var service = fixture(List.of("reverted", "你是谁", "synthetic", "看下磁盘占用", "token=confidential", "fourth"));
        var context = new com.easyshell.server.ai.context.AiMessageContextRepository(jdbc);
        context.initialize(new com.easyshell.server.ai.context.AiMessageContextRepository.State("root", 0L, null, null, null, null),
                java.util.stream.LongStream.rangeClosed(2, 6).mapToObj(id ->
                        new com.easyshell.server.ai.context.AiMessageContextRepository.Entry("root", id)).toList(), 81L, "INITIAL");
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getInstructions()).hasSize(2);
            assertThat(prompt.getSystemMessage().getText()).isEqualTo(BuiltinPrompt.TITLE.content());
            assertThat(prompt.getUserMessage().getText()).startsWith("你是谁\n看下磁盘占用\n")
                    .doesNotContain("reverted", "synthetic", "fourth", "confidential");
            session.setTitlePending(false);
            jdbc.update("UPDATE ai_chat_session SET title_pending=FALSE WHERE id='root'");
            return new ChatResponse(List.of(new Generation(new AssistantMessage("磁盘占用"))));
        });
        service.generateIfNeeded("root", 82L);
        service.generateIfNeeded("root", 81L);
        service.generateIfNeeded("root", 81L);
        verify(model).call(any(Prompt.class));
        verify(sessions, never()).saveAndFlush(any());
        assertThat(session.getTitle()).isEqualTo("New chat");
    }
}
