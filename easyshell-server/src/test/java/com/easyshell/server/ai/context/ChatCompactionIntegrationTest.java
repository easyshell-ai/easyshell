package com.easyshell.server.ai.context;

import com.easyshell.server.ai.model.entity.AiChatCompaction;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatCompactionVO;
import com.easyshell.server.ai.model.vo.AiChatMessagePageVO;
import com.easyshell.server.ai.orchestrator.RequestWindow;
import com.easyshell.server.ai.repository.AiChatCompactionRepository;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** End-to-end checkpoint persistence and reconstruction against the real chat repositories. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "spring.jpa.hibernate.ddl-auto=none")
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ChatCompactionIntegrationTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
    }

    private static final String SUMMARY = """
            ## Objective
            - Complete the deployment

            ## Requirements
            - Preserve /etc/nginx/nginx.conf

            ## Decisions
            - Keep the existing topology

            ## Work State

            ### Completed
            - Packages installed

            ### Active
            - Verify

            ### Blocked
            - none

            ## Next Move
            1. Run the verification

            ## Relevant Files
            - `/etc/nginx/nginx.conf`: config

            ## Important Context
            - host h-1
            """;

    @MockitoBean private StringRedisTemplate stringRedisTemplate;
    @MockitoBean private ChatModelFactory chatModelFactory;

    @Autowired private ChatContextCompactionService compaction;
    @Autowired private AiChatService chatService;
    @Autowired private AiChatSessionRepository sessions;
    @Autowired private AiChatMessageRepository messages;
    @Autowired private AiChatCompactionRepository compactions;
    @Autowired private UserRepository users;
    @Autowired private AiMessageContextService contexts;
    @Autowired private JdbcTemplate jdbc;

    private User user;
    private AiChatSession session;

    @BeforeEach
    void setUp() {
        user = new User();
        user.setUsername("compaction_" + UUID.randomUUID().toString().substring(0, 8));
        user.setPassword("{noop}unused");
        user.setRole("USER");
        user.setStatus(1);
        user = users.save(user);

        session = new AiChatSession();
        session.setId("chat_compaction_" + UUID.randomUUID().toString().substring(0, 12));
        session.setUserId(user.getId());
        session.setTitle("Compaction test");
        session.setProvider("p");
        session.setMessageCount(0);
        session = sessions.save(session);
    }

    @Test
    void automaticCompactionPersistsCheckpointAndLeavesFullHistoryReadable() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage(SUMMARY)))));
        when(chatModelFactory.resolveModel("p", null)).thenReturn(new ChatModelFactory.ResolvedModel(model, "p", "test"));

        save("user", "initial request " + "x".repeat(60_000));
        save("assistant", "initial answer " + "y".repeat(60_000));
        save("user", "current request");

        var admitted = messages.findBySessionIdOrderByCreatedAtAsc(session.getId());
        var budget = new RequestWindow(40_000, 2_000, 0, 5_000, 50_000);
        var applied = compaction.compactRequest(session.getId(), user.getId(), "p", null, "127.0.0.1", admitted, budget);
        assertThat(applied).isNotNull();
        AiChatCompactionVO auto = compaction.latest(session.getId(), user.getId());

        assertThat(auto).isNotNull();
        assertThat(auto.getStatus()).isEqualTo("COMPLETED");
        assertThat(auto.getReason()).isEqualTo("AUTO");
        assertThat(auto.getSummary()).contains("## Objective");
        AiChatCompaction stored = compactions.findFirstBySessionIdOrderByIdDesc(session.getId())
                .orElseThrow();
        assertThat(stored.getKeepFromMessageId()).isNotNull();
        assertThat(stored.getCoveredToMessageId()).isNotNull();

        List<AiChatMessage> active = messages.findBySessionIdOrderByCreatedAtAsc(session.getId());
        assertThat(active).as("compaction never deletes chat history").hasSize(3);
        var checkpoint = compaction.checkpointContext(session.getId(), active, user.getId());
        assertThat(checkpoint).isNotNull();
        assertThat(checkpoint.tail()).extracting(AiChatMessage::getContent)
                .containsExactly("current request");
        assertThat(checkpoint.checkpointText()).doesNotContain("current request", "initial request");

        @SuppressWarnings("unchecked")
        List<Message> modelContext = ReflectionTestUtils.invokeMethod(chatService, "buildMessages",
                active, user.getId(), session.getId(), AiChatService.HistoryScope.GLOBAL);
        assertThat(modelContext).isNotNull();
        assertThat(modelContext.get(0).getText()).contains("<conversation-checkpoint>", "## Objective");
        assertThat(modelContext).filteredOn(message -> message.getText().contains("current request"))
                .as("kept tail must appear exactly once, not duplicated by recent-context")
                .hasSize(1);
        assertThat(modelContext).noneMatch(message -> message.getText().contains("initial request"));

        AiChatMessagePageVO page = chatService.getSessionMessagesPage(
                session.getId(), null, 2, user.getId());
        assertThat(page.getItems()).hasSize(2);
        assertThat(page.isHasMore()).isTrue();
        assertThat(page.getNextBeforeId()).isNotNull();

        assertThat(chatService.getSessionMessages(session.getId(), user.getId())).hasSize(3);
    }

    @Test
    void malformedUpdateKeepsTheLastCompletedCheckpointAndItsEntireTail() {
        var model = mock(ChatModel.class);
        var valid = new ChatResponse(List.of(new Generation(new AssistantMessage(SUMMARY))));
        var fenced = new AssistantMessage("invalid-update\n```markdown\n" + SUMMARY + "```");
        var invalid = new ChatResponse(List.of(new Generation(fenced)));
        when(model.call(any(Prompt.class))).thenReturn(valid, invalid, valid);
        when(chatModelFactory.resolveModel("p", null)).thenReturn(new ChatModelFactory.ResolvedModel(model, "p", "test"));
        String sid = session.getId();
        save("user", "initial request");
        save("assistant", "initial answer");
        var kept = save("user", "follow-up");
        var budget = new RequestWindow(40_000, 2_000, 0, 5_000, 50_000);
        var first = compaction.compactRequest(sid, user.getId(), "p", null, "127.0.0.1",
                contexts.activeMessages(sid, user.getId()), budget);
        assertThat(first).isNotNull();

        var answer = save("assistant", "follow-up answer");
        var current = save("user", "current request");
        var active = contexts.activeMessages(sid, user.getId());
        assertThat(compaction.compactRequest(sid, user.getId(), "p", null, "127.0.0.1", active, budget)).isNull();
        verify(model, times(2)).call(any(Prompt.class));
        var failed = compactions.findFirstBySessionIdOrderByIdDesc(sid).orElseThrow();
        assertThat(failed.getStatus()).isEqualTo("FAILED");
        assertThat(failed.getError()).doesNotContain("invalid-update");
        assertThat(failed.getSummary()).isNull();
        assertThat(failed.getNativePayload()).isNull();
        assertThat(failed.getCoveredToMessageId()).isNull();
        var replay = compaction.checkpointContext(sid, active, user.getId());
        assertThat(replay.checkpointText()).isEqualTo(first.checkpointText());
        assertThat(replay.tail()).extracting(AiChatMessage::getId)
                .containsExactly(kept.getId(), answer.getId(), current.getId());
    }

    @Test
    void materialAndSplitAnswersStayVisibleButCannotEnterEitherModelHistoryEvenAfterFork() {
        when(chatModelFactory.getContextWindowSize("p")).thenReturn(100_000);
        String sid = session.getId();
        var first = save("user", "search the runbook");
        var automatic = save("assistant", "WITHDRAWN_EXTERNAL");
        // No connector, cached excerpt or parseable card is required for a durable exclusion.
        evidence(automatic, "lookup", "KNOWLEDGE");
        save("user", "clarification");
        evidence(save("assistant", "WITHDRAWN_STEER"), "lookup", "TRACE");
        save("user", "more detail");
        var resumed = save("assistant", "WITHDRAWN_RESUME");
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(session_id,run_id,turn_id,attempt_no,status,assistant_message_id)
                VALUES (?,'lookup','material-turn',1,'SUSPENDED',?),(?,'successor','material-turn',2,'COMPLETED',?)
                """, sid, automatic.getId(), sid, resumed.getId());
        save("user", "local question");
        evidence(save("assistant", "WITHDRAWN_LOCAL"), "local", "BLOCK");
        save("user", "site question");
        evidence(save("assistant", "WITHDRAWN_SITE"), "site", "SITE");
        save("user", "open a record");
        evidence(save("assistant", "WITHDRAWN_DETAIL"), "record", "DETAIL");
        save("user", "last steer without a trace or attempt binding");
        var orphan = save("assistant", "WITHDRAWN_UNBOUND");
        orphan.setProcessData("{\"serverDisplayOnly\":true}");
        messages.save(orphan);
        save("user", "@block:local:kb_manual:12:" + "a".repeat(64) + ":1 legacy block");
        save("assistant", "WITHDRAWN_LEGACY");
        save("user", "legacy tool lookup");
        var lookup = save("tool", "WITHDRAWN_BODY");
        lookup.setToolName("searchKnowledge");
        messages.save(lookup);
        save("assistant", "WITHDRAWN_AFTER_TOOL");
        var ordinary = save("user", "ordinary question");
        var answer = save("assistant", "ordinary answer");
        evidence(answer, "ordinary", "TRACE");
        var latest = save("user", "current question");
        jdbc.update("""
                INSERT INTO ai_chat_compaction(session_id,status,reason,summary,covered_from_message_id,
                    covered_to_message_id,keep_from_message_id)
                VALUES (?,'COMPLETED','AUTO','WITHDRAWN_SUMMARY',?,?,?)
                """, sid, first.getId(), answer.getId(), latest.getId());
        var fork = contexts.fork(sid, new AiMessageContextRequests.ForkRequest(
                answer.getId(), AiMessageContextRequests.Boundary.THROUGH, 0),
                UUID.randomUUID().toString(), user.getId(), "127.0.0.1");
        for (String target : List.of(sid, fork.sessionId())) {
            var active = contexts.activeMessages(target, user.getId());
            assertThat(chatService.getSessionMessages(target, user.getId())).extracting(view -> view.getContent())
                    .contains("WITHDRAWN_EXTERNAL", "WITHDRAWN_LOCAL", "WITHDRAWN_SITE", "WITHDRAWN_DETAIL",
                            "WITHDRAWN_STEER", "WITHDRAWN_RESUME", "WITHDRAWN_UNBOUND", "WITHDRAWN_LEGACY",
                            "WITHDRAWN_AFTER_TOOL", "ordinary answer");
            assertThat(compaction.checkpointContext(target, active, user.getId())).isNull();
            List<Message> global = ReflectionTestUtils.invokeMethod(chatService, "buildMessages",
                    active, user.getId(), target, AiChatService.HistoryScope.GLOBAL);
            List<Message> bound = ReflectionTestUtils.invokeMethod(chatService, "buildMessages",
                    active, user.getId(), target, AiChatService.HistoryScope.BOUND);
            for (var model : List.of(global, bound)) {
                assertThat(model).extracting(Message::getText).contains("search the runbook", "clarification",
                        "legacy block", ordinary.getContent(), "ordinary answer")
                        .noneMatch(text -> text.contains("WITHDRAWN"));
                if (target.equals(sid)) assertThat(model.get(model.size() - 1).getText()).isEqualTo("current question");
            }
        }
    }

    private void evidence(AiChatMessage message, String run, String kind) {
        jdbc.update("""
                INSERT INTO ai_chat_evidence_ref(session_id,run_id,user_id,message_id,kind,card_json,answer_final)
                VALUES (?,?,?,?,?,'unavailable',FALSE)
                """, message.getSessionId(), run, user.getId(), message.getId(), kind);
    }

    private AiChatMessage save(String role, String content) {
        AiChatMessage message = new AiChatMessage();
        message.setSessionId(session.getId());
        message.setRole(role);
        message.setContent(content);
        return messages.save(message);
    }
}
