package com.easyshell.server.ai.context;

import com.easyshell.server.ai.model.entity.AiChatCompaction;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatCompactionVO;
import com.easyshell.server.ai.model.vo.AiChatMessagePageVO;
import com.easyshell.server.ai.repository.AiChatCompactionRepository;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** End-to-end checkpoint persistence and reconstruction against the real chat repositories. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ChatCompactionIntegrationTest {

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
        when(chatModelFactory.getContextWindowSize("p")).thenReturn(50_000);
        when(chatModelFactory.getChatModel("p", null)).thenReturn(model);

        save("user", "initial request " + "x".repeat(60_000));
        save("assistant", "initial answer " + "y".repeat(60_000));
        save("user", "current request");

        AiChatCompactionVO auto = compaction.maybeCompactAutomatically(
                session.getId(), user.getId(), "p", null, "127.0.0.1");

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
                active, "p", user.getId(), session.getId());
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

    private void save(String role, String content) {
        AiChatMessage message = new AiChatMessage();
        message.setSessionId(session.getId());
        message.setRole(role);
        message.setContent(content);
        messages.save(message);
    }
}
