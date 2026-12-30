package com.easyshell.server.ai.service;

import com.easyshell.server.ai.ModelReply;
import com.easyshell.server.support.MigratedH2TestSupport;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatMessageVO;
import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * End-to-end persistence regression for P1 steer timeline ordering:
 * - Pre-steer assistant text + tool segments seal BEFORE the steer user message is persisted.
 * - STEER_ADMITTED fires before post-steer CONTENT; STEER_APPLIED remains strictly Phase B after model return.
 * - Refresh, multi-steer, and truncated run-event rings all preserve authoritative message & segment order.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class SteerTimelinePersistenceTest extends MigratedH2TestSupport {
    @MockitoBean private StringRedisTemplate stringRedisTemplate;
    @MockitoBean private ChatModelFactory chatModelFactory;

    @Autowired private UserRepository userRepository;
    @Autowired private AiChatSessionRepository sessionRepository;
    @Autowired private AiChatService chatService;
    @Autowired private ChatSteerService steerService;
    @Autowired private AiChatRuns runs;
    @Autowired private JdbcTemplate jdbc;

    private User activeUser;

    @BeforeEach
    void setUpUser() {
        User user = new User();
        user.setUsername("steer_p1_" + UUID.randomUUID().toString().substring(0, 8));
        user.setPassword("{noop}unused");
        user.setRole("USER");
        user.setStatus(1);
        activeUser = userRepository.save(user);
    }

    private AiChatSession createSession() {
        AiChatSession session = new AiChatSession();
        session.setId("chat_steer_" + UUID.randomUUID().toString().substring(0, 12));
        session.setUserId(activeUser.getId());
        session.setTitle("Steer order test");
        return sessionRepository.save(session);
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ChatResponse textAndToolResponse(String text, String callId, String toolName, String argsJson) {
        AssistantMessage message = AssistantMessage.builder()
                .content(text)
                .toolCalls(List.of(new AssistantMessage.ToolCall(callId, "function", toolName, argsJson)))
                .build();
        return ModelReply.completed(message);
    }

    private AiChatRuns.Snapshot waitForFinalized(String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            var snap = runs.snapshot(runId);
            if (snap.finalized()) return snap;
            Thread.sleep(30);
        }
        return runs.snapshot(runId);
    }

    @Test
    void steerSealsPreSteerAssistantAndToolsBeforeUserSteerAndPreservesPhaseBOrder() throws Exception {
        AiChatSession session = createSession();
        ChatModel model = mock(ChatModel.class);
        AtomicInteger calls = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            int step = calls.incrementAndGet();
            if (step == 1) {
                return Flux.just(textAndToolResponse(
                        "我先获取主机列表，看看各主机磁盘使用情况。",
                        "call-calc-1", "calculate", "{\"expression\":\"90+3.6\"}"));
            }
            if (step == 2) {
                // Simulate the user sending "Wait" while iteration 2 is running, just before iteration 3.
                AiChatRequest steerReq = new AiChatRequest();
                steerReq.setSessionId(session.getId());
                steerReq.setMessage("等下");
                steerService.offer(session.getId(), steerReq, activeUser.getId(), "127.0.0.1");
                return Flux.just(textAndToolResponse(
                        "两台主机磁盘都在 93.6%，我再拉一下历史趋势。",
                        "call-calc-2", "calculate", "{\"expression\":\"10+2\"}"));
            }
            Prompt prompt = inv.getArgument(0);
            assertThat(prompt.getInstructions().toString()).contains("等下");
            return Flux.just(textResponse("好的，我先停在这里，随时等你指示。"));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        when(chatModelFactory.getContextWindowSize(any())).thenReturn(32_000);

        AiChatRequest initial = new AiChatRequest();
        initial.setSessionId(session.getId());
        initial.setMessage("看一下磁盘占用");
        initial.setEnableTools(true);
        initial.setSkipPlanning(true);

        var started = chatService.startRun(initial, activeUser.getId(), "127.0.0.1");
        var finalSnap = waitForFinalized(started.runId());
        assertThat(finalSnap.status()).isEqualTo("COMPLETED");

        // Verify persisted message order matches authoritative cross-turn sequence:
        // U1 ("Check disk usage") -> A1 (pre-steer text and two tool segments) -> U2 ("Wait") -> A2 ("OK, I'll stop here for now...").
        List<AiChatMessageVO> history = chatService.getSessionMessages(session.getId(), activeUser.getId());
        assertThat(history).hasSize(4);
        assertThat(history).extracting(AiChatMessageVO::getRole)
                .containsExactly("user", "assistant", "user", "assistant");
        assertThat(history.get(0).getContent()).isEqualTo("看一下磁盘占用");
        assertThat(history.get(1).getContent()).contains("我先获取主机列表").contains("93.6%").doesNotContain("好的，我先停在这里");
        assertThat(history.get(1).getSegments()).isNotNull();
        assertThat(history.get(1).getSegments()).extracting(AiChatSegmentVO::getKind)
                .containsExactly("text", "tool", "text", "tool");
        assertThat(history.get(2).getContent()).isEqualTo("等下");
        assertThat(history.get(3).getContent()).isEqualTo("好的，我先停在这里，随时等你指示。");
        assertThat(history.get(1).getId()).isLessThan(history.get(2).getId());
        assertThat(history.get(2).getId()).isLessThan(history.get(3).getId());

        // Verify SSE event ordering: STEER_ADMITTED precedes post-steer CONTENT, while STEER_APPLIED follows it.
        int admittedIdx = -1;
        int postSteerContentIdx = -1;
        int appliedIdx = -1;
        for (int i = 0; i < finalSnap.events().size(); i++) {
            var ev = finalSnap.events().get(i).event();
            String type = ev.path("type").asText();
            if ("STEER_ADMITTED".equals(type)) admittedIdx = i;
            if ("CONTENT".equals(type) && ev.path("content").asText().contains("好的，我先停在这里")) postSteerContentIdx = i;
            if ("STEER_APPLIED".equals(type)) appliedIdx = i;
        }
        assertThat(admittedIdx).isGreaterThan(0);
        assertThat(postSteerContentIdx).isGreaterThan(admittedIdx);
        assertThat(appliedIdx).isGreaterThan(postSteerContentIdx);

        // Verify run.content was reset on STEER_ADMITTED so recovery snapshot only holds post-steer tail.
        assertThat(finalSnap.content()).isEqualTo("好的，我先停在这里，随时等你指示。");

        // Simulate ring truncation in DB snapshot: history reload MUST still retain A1's tool segments via serverSegments.
        jdbc.update("UPDATE ai_chat_run_snapshot SET oldest_sequence=latest_sequence, content_truncated=TRUE WHERE run_id=?",
                started.runId());
        List<AiChatMessageVO> reloadedAfterTruncation = chatService.getSessionMessages(session.getId(), activeUser.getId());
        assertThat(reloadedAfterTruncation).hasSize(4);
        assertThat(reloadedAfterTruncation).extracting(AiChatMessageVO::getActualModel)
                .containsExactly(null, "mock-model", null, "mock-model");
        assertThat(reloadedAfterTruncation.get(1).getSegments()).extracting(AiChatSegmentVO::getKind)
                .containsExactly("text", "tool", "text", "tool");
        assertThat(reloadedAfterTruncation.get(2).getContent()).isEqualTo("等下");
        assertThat(reloadedAfterTruncation.get(3).getContent()).isEqualTo("好的，我先停在这里，随时等你指示。");
    }

    @Test
    void multipleSteersInOneRunProduceOrderedAlternatingSegments() throws Exception {
        AiChatSession session = createSession();
        ChatModel model = mock(ChatModel.class);
        AtomicInteger calls = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(inv -> {
            int step = calls.incrementAndGet();
            if (step == 1) {
                AiChatRequest steer1 = new AiChatRequest();
                steer1.setSessionId(session.getId());
                steer1.setMessage("第一次插话");
                steerService.offer(session.getId(), steer1, activeUser.getId(), "127.0.0.1");
                return Flux.just(textAndToolResponse("第一段分析", "c1", "calculate", "{\"expression\":\"1+1\"}"));
            }
            if (step == 2) {
                AiChatRequest steer2 = new AiChatRequest();
                steer2.setSessionId(session.getId());
                steer2.setMessage("第二次插话");
                steerService.offer(session.getId(), steer2, activeUser.getId(), "127.0.0.1");
                return Flux.just(textResponse("收到第一次插话"));
            }
            return Flux.just(textResponse("收到第二次插话，结束。"));
        });
        when(chatModelFactory.resolveModel(any(), any()))
                .thenReturn(new ChatModelFactory.ResolvedModel(model, "mock", "mock-model"));
        when(chatModelFactory.getContextWindowSize(any())).thenReturn(32_000);

        AiChatRequest initial = new AiChatRequest();
        initial.setSessionId(session.getId());
        initial.setMessage("开始任务");
        initial.setEnableTools(true);
        initial.setSkipPlanning(true);

        var started = chatService.startRun(initial, activeUser.getId(), "127.0.0.1");
        var finalSnap = waitForFinalized(started.runId());
        assertThat(finalSnap.status()).isEqualTo("COMPLETED");

        List<AiChatMessageVO> history = chatService.getSessionMessages(session.getId(), activeUser.getId());
        assertThat(history).extracting(AiChatMessageVO::getRole)
                .containsExactly("user", "assistant", "user", "assistant", "user", "assistant");
        assertThat(history).extracting(AiChatMessageVO::getContent)
                .containsExactly("开始任务", "第一段分析", "第一次插话", "收到第一次插话", "第二次插话", "收到第二次插话，结束。");
        assertThat(history.get(1).getSegments()).extracting(AiChatSegmentVO::getKind)
                .containsExactly("text", "tool");
    }
}
