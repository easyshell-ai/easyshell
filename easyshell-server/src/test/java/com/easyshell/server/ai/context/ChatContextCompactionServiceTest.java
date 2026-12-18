package com.easyshell.server.ai.context;

import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.entity.AiChatCompaction;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatCompactionVO;
import com.easyshell.server.ai.orchestrator.TokenEstimator;
import com.easyshell.server.ai.orchestrator.RequestWindow;
import com.easyshell.server.ai.repository.AiChatCompactionRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ModelCapabilities;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatContextCompactionServiceTest {

    private static final String SUMMARY = """
            ## Objective
            - Deploy nginx

            ## Requirements
            - Keep exact path /etc/nginx/nginx.conf

            ## Decisions
            - Use the existing config

            ## Work State

            ### Completed
            - Package installed

            ### Active
            - Verify service

            ### Blocked
            - none

            ## Next Move
            1. Run `systemctl status nginx`

            ## Relevant Files
            - `/etc/nginx/nginx.conf`: main config

            ## Important Context
            - host id h-123
            """;

    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final AiChatCompactionRepository compactions = mock(AiChatCompactionRepository.class);
    private final AiMessageContextService contextMessages = mock(AiMessageContextService.class);
    private final ModelHistory modelHistory = mock(ModelHistory.class);
    private final ChatModelFactory chatModels = mock(ChatModelFactory.class);
    private final AgenticConfigService config = mock(AgenticConfigService.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AiSessionAccess sessionAccess = mock(AiSessionAccess.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final TrackingTransactions transactions = new TrackingTransactions();
    private final Map<Long, AiChatCompaction> rows = new HashMap<>();
    private final AtomicLong ids = new AtomicLong();
    private final ChatModel chatModel = mock(ChatModel.class);

    private final SensitiveDataFilter filter = new SensitiveDataFilter();
    private TokenEstimator tokenEstimator;
    private ChatContextCompactionService service;
    private AiChatSession session;
    private List<AiChatMessage> messages;

    @BeforeEach
    void setUp() {
        tokenEstimator = new TokenEstimator(config);
        service = new ChatContextCompactionService(sessions, compactions, contextMessages, chatModels,
                tokenEstimator, config, filter, audit, sessionAccess, users, transactions, modelHistory);

        session = new AiChatSession();
        session.setId("s");
        session.setUserId(1L);
        session.setProvider("p");
        when(sessions.findById("s")).thenReturn(Optional.of(session));
        when(sessionAccess.requireReadable("s", 1L)).thenReturn(session);
        var user = new User();
        user.setUsername("actor");
        when(users.requireActive(1L)).thenReturn(user);

        when(config.getBoolean(eq("ai.compaction.enabled"), anyBoolean())).thenReturn(true);
        when(config.getBoolean(eq("ai.compaction.auto"), anyBoolean())).thenReturn(true);
        when(config.getInt(eq("ai.compaction.keep-tokens"), anyInt())).thenReturn(15_000);
        when(config.getInt(eq("ai.compaction.stale-minutes"), anyInt())).thenReturn(10);
        when(config.getInt(eq("ai.compaction.failure-cooldown-minutes"), anyInt())).thenReturn(10);
        when(config.getInt(eq("ai.compaction.summary-input-max-chars"), anyInt())).thenReturn(48_000);
        when(config.getInt(eq("ai.compaction.summary-message-max-chars"), anyInt())).thenReturn(4_000);
        when(config.get(eq("ai.compaction.provider"), anyString())).thenReturn("");
        when(config.get(eq("ai.compaction.model"), anyString())).thenReturn("");
        when(config.get(eq("ai.compaction.buffer"), anyString())).thenReturn("15%");
        when(config.getDouble(eq("ai.context.chars-per-token"), anyDouble())).thenReturn(3.0);
        when(config.getDouble(eq("ai.context.response-reserve-ratio"), anyDouble())).thenReturn(0.3);

        when(chatModels.resolveModel("p", null)).thenReturn(new ChatModelFactory.ResolvedModel(chatModel, "p", "test"));
        when(chatModel.call(any(Prompt.class))).thenReturn(response(SUMMARY));

        when(compactions.save(any())).thenAnswer(call -> {
            AiChatCompaction row = call.getArgument(0);
            if (row.getId() == null) row.setId(ids.incrementAndGet());
            rows.put(row.getId(), row);
            return row;
        });
        when(compactions.findById(anyLong())).thenAnswer(call ->
                Optional.ofNullable(rows.get(call.getArgument(0, Long.class))));
        when(compactions.findFirstBySessionIdOrderByIdDesc(anyString())).thenAnswer(call ->
                latest(call.getArgument(0), null));
        when(compactions.findFirstBySessionIdAndStatusOrderByIdDesc(anyString(), anyString()))
                .thenAnswer(call -> latest(call.getArgument(0), call.getArgument(1)));

        messages = conversation();
        when(contextMessages.activeMessages("s", 1L)).thenReturn(messages);
    }

    private AiChatCompactionVO compact() {
        var admitted = contextMessages.activeMessages("s", 1L);
        var visible = ModelHistory.select(modelHistory, admitted).messages();
        long tokens = visible.stream().mapToLong(row -> tokenEstimator.estimate(row.getContent()) + 4).sum();
        return service.compact("s", 1L, "p", null, "ip", admitted, new RequestWindow(tokens, 600, 0, 2_000, 8_000));
    }

    @Test
    void automaticCompactionStoresCheckpointRangeTokensAndFilteredSummary() {
        makeAutomaticCompactionDue();
        doAnswer(call -> {
            assertThat(transactions.active.get())
                    .as("the model call must not run inside a database transaction")
                    .isZero();
            return response(SUMMARY + "\n- password=super-secret\n");
        }).when(chatModel).call(any(Prompt.class));

        AiChatCompactionVO result = compact();

        assertThat(result).isNotNull();
        assertThat(result.getStatus()).isEqualTo("COMPLETED");
        assertThat(result.getReason()).isEqualTo("AUTO");
        assertThat(result.getProvider()).isEqualTo("p");
        assertThat(result.getKeepFromMessageId()).isEqualTo(3L);
        assertThat(result.getCoveredToMessageId()).isEqualTo(2L);
        assertThat(result.getTokensBefore()).isPositive();
        assertThat(result.getTokensAfter()).isPositive();
        assertThat(result.getSummary()).contains("## Objective", "password=***")
                .doesNotContain("password=super-secret");

        ArgumentCaptor<String> auditDetail = ArgumentCaptor.forClass(String.class);
        verify(audit).logSync(eq(1L), eq("actor"), eq("AI_CHAT_CONTEXT_COMPACT"),
                eq("ai_chat_session"), eq("s"), auditDetail.capture(), eq("ip"), eq("success"));
        assertThat(auditDetail.getValue()).contains("reason=AUTO", "status=COMPLETED", "tokensBefore=")
                .doesNotContain("## Objective", "password");
        // Full history is untouched: compaction only writes its own checkpoint row.
        assertThat(messages).extracting(AiChatMessage::getId)
                .containsExactly(1L, 2L, 3L);
    }

    @Test
    void rollingSummaryCoversEveryExchangeThroughItsLastCharacterBeforePublishing() {
        twoBatches();
        when(chatModel.call(any(Prompt.class))).thenReturn(response(SUMMARY + "\n- first-checkpoint"), response(SUMMARY));
        var result = compact();
        assertThat(result.getStatus()).isEqualTo("COMPLETED");
        assertThat(result.getCoveredToMessageId()).isEqualTo(5L);
        var prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel, times(2)).call(prompts.capture());
        assertThat(prompts.getAllValues()).allSatisfy(prompt -> assertThat(prompt.getSystemMessage().getText())
                .startsWith(BuiltinPrompt.COMPACTION.content() + "\n\n## Objective\n- ...")
                .endsWith("## Important Context\n- ..."));
        assertThat(promptText(prompts.getAllValues().get(0))).contains("old-start", "old-end", "tool-result", "old-answer")
                .doesNotContain("next-start", "current-request");
        assertThat(promptText(prompts.getAllValues().get(1))).contains("first-checkpoint", "next-start", "next-end", "next-answer")
                .doesNotContain("old-start", "current-request");
    }

    @Test
    void withdrawalBetweenBatchesStopsBeforeSendingADerivedCheckpoint() {
        twoBatches();
        doAnswer(call -> {
            when(modelHistory.excluded(messages)).thenReturn(Set.of(2L));
            return response(SUMMARY);
        }).when(chatModel).call(any(Prompt.class));
        var result = compact();
        assertThat(result.getStatus()).isEqualTo("FAILED");
        assertThat(result.getCoveredToMessageId()).isNull();
        assertThat(result.getSummary()).isNull();
        verify(chatModel).call(any(Prompt.class));
    }

    @Test
    void nextBatchMustFitWithTheRollingSummaryBeforeCallingAgain() {
        twoBatches();
        var limits = new ModelCapabilities(null, 6_000, 1000, null, null, null);
        when(chatModels.resolveModel("p", null)).thenReturn(new ChatModelFactory.ResolvedModel(chatModel, "p", "test", limits));
        when(chatModel.call(any(Prompt.class))).thenReturn(response(SUMMARY + "- " + "z".repeat(9_000)));
        var result = compact();
        assertThat(result.getError()).isEqualTo("MODEL_CONTEXT_WINDOW_EXCEEDED");
        assertThat(result.getSummary()).isNull();
        assertThat(result.getCoveredToMessageId()).isNull();
        verify(chatModel).call(any(Prompt.class));
    }

    private void twoBatches() {
        when(config.getInt(eq("ai.compaction.summary-input-max-chars"), anyInt())).thenReturn(12_000);
        messages = List.of(message(1, "user", "old-start" + "x".repeat(9_000) + "old-end"),
                message(2, "tool", "tool-result"), message(3, "assistant", "old-answer"),
                message(4, "user", "next-start" + "x".repeat(9_000) + "next-end"),
                message(5, "assistant", "next-answer"), message(6, "user", "current-request"));
        when(contextMessages.activeMessages("s", 1L)).thenReturn(messages);
    }

    private static Stream<ChatResponse> invalidResponses() {
        var truncated = ChatGenerationMetadata.builder().finishReasonCategory(FinishReasonCategory.TRUNCATED).build();
        var complete = new Generation(new AssistantMessage(SUMMARY));
        String headingsOnly = String.join("\n", SUMMARY.lines().filter(line -> line.startsWith("#")).toList());
        return Stream.of(null, response("   "), response("not a structured summary"),
                response(headingsOnly),
                response(SUMMARY.replace("- Deploy nginx", "")),
                response(SUMMARY.replace("- Package installed", "-  \t")),
                response(SUMMARY.replace("- Verify service", "- ...")),
                response(SUMMARY.replace("- host id h-123", "")),
                response(SUMMARY.replace("1. Run `systemctl status nginx`", "1. ")),
                response(SUMMARY.replace("1. Run", "2. Run")),
                response(SUMMARY.replace("## Work State", "## Work State\n- misplaced")),
                response(SUMMARY.replace("### Blocked", "- ### Blocked")),
                response("preamble\n" + SUMMARY),
                response("```markdown\n" + SUMMARY + "```"),
                response("unrelated prose\n~~~\n" + SUMMARY + "~~~\nmore prose"),
                response(SUMMARY.replace("- Deploy nginx", "- Deploy nginx\nstray text")),
                response(SUMMARY + "trailing commentary"),
                new ChatResponse(List.of(new Generation(new AssistantMessage(SUMMARY), truncated))),
                new ChatResponse(List.of(complete, complete)));
    }

    @ParameterizedTest
    @MethodSource("invalidResponses")
    void invalidResponseStopsBeforeRetryOrNextBatch(ChatResponse invalid) {
        twoBatches();
        when(chatModel.call(any(Prompt.class))).thenReturn(invalid, response(SUMMARY));

        AiChatCompactionVO result = compact();

        assertThat(result.getStatus()).isEqualTo("FAILED");
        assertThat(result.getSummary()).isNull();
        assertThat(result.getCoveredToMessageId()).isNull();
        assertThat(result.getKeepFromMessageId()).isNull();
        assertThat(rows.get(result.getId()).getNativePayload()).isNull();
        assertThat(result.getError()).doesNotContain("structured summary", "Deploy nginx");
        verify(chatModel).call(any(Prompt.class));
    }

    @Test
    void malformedSecondBatchDoesNotPublishTheFirstBatchOrRetry() {
        twoBatches();
        var incomplete = response(SUMMARY.replace("- none", ""));
        when(chatModel.call(any(Prompt.class))).thenReturn(response(SUMMARY), incomplete, response(SUMMARY));

        AiChatCompactionVO result = compact();

        assertThat(result.getStatus()).isEqualTo("FAILED");
        assertThat(result.getSummary()).isNull();
        assertThat(result.getCoveredToMessageId()).isNull();
        assertThat(result.getError()).contains("template").doesNotContain("Deploy nginx");
        assertThat(service.checkpointContext("s", messages, 1L)).isNull();
        verify(chatModel, times(2)).call(any(Prompt.class));
    }

    @Test
    void multipleItemsAndNumberedStepsWithCompactSpacingArePreserved() {
        makeAutomaticCompactionDue();
        String summary = SUMMARY.replace("- Deploy nginx", "- Deploy nginx\n- Verify deployment")
                .replace("## Relevant Files", "2. Inspect logs\n## Relevant Files")
                .replace("\n\n", "\n").replace("\n", "\r\n");
        when(chatModel.call(any(Prompt.class))).thenReturn(response(summary));

        var result = compact();

        assertThat(result.getStatus()).isEqualTo("COMPLETED");
        assertThat(result.getSummary()).isEqualTo(summary.trim());
        verify(chatModel).call(any(Prompt.class));
    }

    @Test
    void automaticCompactionSkipsWithoutACompactableHistory() {
        makeAutomaticCompactionDue();
        when(contextMessages.activeMessages("s", 1L)).thenReturn(List.of(message(1, "user", "only turn")));

        AiChatCompactionVO result = compact();

        assertThat(result).isNull();
        assertThat(rows).isEmpty();
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void automaticCompactionSkipsASingleExchange() {
        when(contextMessages.activeMessages("s", 1L)).thenReturn(List.of(
                message(1, "user", "x".repeat(20_000)),
                message(2, "assistant", "done")));

        AiChatCompactionVO result = compact();

        assertThat(result).isNull();
        assertThat(rows).isEmpty();
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void checkpointRebuildsSummaryPlusOnlyTheKeptTail() {
        rows.put(10L, completed(10, "s", 3L, 1L, 2L, "Old objective"));

        var checkpoint = service.checkpointContext("s", messages, 1L);

        assertThat(checkpoint).isNotNull();
        assertThat(checkpoint.tail()).extracting(AiChatMessage::getId)
                .containsExactly(3L, 4L, 5L);
        assertThat(checkpoint.checkpointText())
                .contains("<conversation-checkpoint>", "<summary>", "Old objective",
                        "</conversation-checkpoint>")
                .doesNotContain("<recent-context>", "now verify the service");
        assertThat(checkpoint.tail().get(checkpoint.tail().size() - 1).getContent())
                .isEqualTo("now verify the service");
    }

    @Test
    void persistedCheckpointNeverSerializesTheKeptTailTwice() {
        rows.put(10L, completed(10, "s", 3L, 1L, 2L, "Old objective"));

        var checkpoint = service.checkpointContext("s", messages, 1L);

        assertThat(checkpoint).isNotNull();
        // Design A: the checkpoint is summary-only; the caller appends the raw tail once.
        assertThat(checkpoint.checkpointText()).doesNotContain("now verify the service");
        assertThat(checkpoint.tail()).extracting(AiChatMessage::getContent)
                .containsExactly("write the config", "config written", "now verify the service");
    }

    @Test
    void staleCheckpointWithMissingKeepMessageIsIgnored() {
        rows.put(10L, completed(10, "s", 99L, 1L, 2L, "Old objective"));

        assertThat(service.checkpointContext("s", messages, 1L)).isNull();
    }

    @Test
    void legacyCheckpointCannotHideAnOmittedInteriorAnswerOrSurviveABranchChange() {
        rows.put(10L, completed(10, "s", 5L, 1L, 4L, "WITHDRAWN"));
        when(modelHistory.excluded(messages)).thenReturn(Set.of(2L));
        assertThat(service.checkpointContext("s", messages, 1L)).isNull();
        when(modelHistory.excluded(messages)).thenReturn(Set.of());
        when(modelHistory.changedBranch("s")).thenReturn(true);
        assertThat(service.checkpointContext("s", messages, 1L)).isNull();
    }

    @Test
    void omittedAnswerDoesNotCountTowardAutomaticCompaction() {
        messages = List.of(message(1, "user", "small request"),
                message(2, "assistant", "source".repeat(5_000)),
                message(3, "user", "current question"));
        when(contextMessages.activeMessages("s", 1L)).thenReturn(messages);
        when(modelHistory.excluded(messages)).thenReturn(Set.of(2L));

        assertThat(compact()).isNull();
        assertThat(rows).isEmpty();
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void cleanCompactionOmitsRevocableTextFromBothSummaryInputsAndReplayTail() {
        when(config.getInt(eq("ai.compaction.keep-tokens"), anyInt())).thenReturn(1000);
        messages = List.of(message(1, "user", "ordinary request"),
                message(2, "assistant", "REVOKED_PREFIX"),
                message(3, "user", "earlier question"),
                message(4, "assistant", "normal reply " + "x".repeat(20_000)),
                message(5, "user", "kept question"),
                message(6, "assistant", "REVOKED_TAIL"),
                message(7, "user", "current question"));
        when(contextMessages.activeMessages("s", 1L)).thenReturn(messages);
        when(modelHistory.excluded(messages)).thenReturn(Set.of(2L, 6L));
        rows.put(9L, completed(9, "s", 5L, 1L, 4L, "REVOKED_CHECKPOINT"));
        ids.set(9);
        var result = compact();
        assertThat(result.getStatus()).isEqualTo("COMPLETED");
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(prompt.capture());
        assertThat(promptText(prompt.getValue())).contains("normal reply", "ordinary request")
                .doesNotContain("REVOKED", "<previous-checkpoint>", "current question");
        assertThat(rows.get(result.getId()).getNativePayload()).doesNotContain("normal reply", "REVOKED");
        var checkpoint = service.checkpointContext("s", messages, 1L);
        assertThat(checkpoint.tail()).extracting(AiChatMessage::getContent)
                .containsExactly("kept question", "current question");
        assertThat(checkpoint.checkpointText()).contains("Deploy nginx");
        // A different covered prefix can have exactly the same endpoints and keep boundary.
        when(modelHistory.excluded(messages)).thenReturn(Set.of(6L));
        assertThat(service.checkpointContext("s", messages, 1L)).isNull();
        when(modelHistory.excluded(messages)).thenReturn(Set.of(2L, 6L));
        rows.get(result.getId()).setSummary("UNVERIFIED_REPLACEMENT");
        assertThat(service.checkpointContext("s", messages, 1L)).isNull();
    }

    @Test
    void staleCheckpointWithMissingCoveredMessageIsIgnored() {
        rows.put(10L, completed(10, "s", 5L, 1L, 99L, "Old objective"));

        assertThat(service.checkpointContext("s", messages, 1L)).isNull();
    }

    @Test
    void checkpointWithAnUncoveredGapIsIgnored() {
        // Covered [1,2] but keep starts at 4: message 3 would be silently omitted.
        rows.put(10L, completed(10, "s", 4L, 1L, 2L, "Old objective"));

        assertThat(service.checkpointContext("s", messages, 1L)).isNull();
    }

    @Test
    void checkpointThatDoesNotCoverFromTheOldestMessageIsIgnored() {
        // Covered [2,3] leaves message 1 outside both the summary and the tail.
        rows.put(10L, completed(10, "s", 4L, 2L, 3L, "Old objective"));

        assertThat(service.checkpointContext("s", messages, 1L)).isNull();
    }

    @Test
    void automaticCompactionRunsSynchronouslyAboveTheCeiling() {
        messages = List.of(
                message(1, "user", "x".repeat(20_000)),
                message(2, "assistant", "done"),
                message(3, "user", "current question"));
        when(contextMessages.activeMessages("s", 1L)).thenReturn(messages);

        AiChatCompactionVO result = compact();

        assertThat(result).isNotNull();
        assertThat(result.getStatus()).isEqualTo("COMPLETED");
        assertThat(result.getReason()).isEqualTo("AUTO");
        assertThat(result.getKeepFromMessageId()).isEqualTo(3L);
        assertThat(rows.values()).hasSize(1);
    }

    @Test
    void automaticCompactionSkipsBelowTheCeiling() {
        assertThat(compact()).isNull();
        verify(chatModel, never()).call(any(Prompt.class));
        assertThat(rows).isEmpty();
    }

    @Test
    void automaticCompactionFailureLeavesASafeFailedRowAndDoesNotThrow() {
        messages = List.of(
                message(1, "user", "x".repeat(20_000)),
                message(2, "assistant", "done"),
                message(3, "user", "current question"));
        when(contextMessages.activeMessages("s", 1L)).thenReturn(messages);
        when(chatModel.call(any(Prompt.class))).thenThrow(new IllegalStateException("provider password=secret"));

        AiChatCompactionVO result = compact();

        assertThat(result).isNotNull();
        assertThat(result.getStatus()).isEqualTo("FAILED");
        assertThat(result.getError()).doesNotContain("password=secret");
        assertThat(result.getSummary()).isNull();
    }

    @Test
    void lateSummaryCannotResurrectACheckpointReapedDuringInference() {
        makeAutomaticCompactionDue();
        doAnswer(call -> {
            var row = rows.values().iterator().next();
            row.setUpdatedAt(LocalDateTime.now().minusMinutes(11));
            assertThat(service.latest("s", 1L).getStatus()).isEqualTo("FAILED");
            return response(SUMMARY);
        }).when(chatModel).call(any(Prompt.class));
        var result = compact();
        assertThat(result.getStatus()).isEqualTo("FAILED");
        assertThat(result.getSummary()).isNull();
        assertThat(service.checkpointContext("s", messages, 1L)).isNull();
    }

    @Test
    void automaticCompactionReapsAStaleRunningRowAndProceeds() {
        AiChatCompaction stale = running(9, "s");
        stale.setUpdatedAt(LocalDateTime.now().minusMinutes(11));
        rows.put(9L, stale);
        ids.set(9);
        makeAutomaticCompactionDue();

        AiChatCompactionVO result = compact();

        assertThat(result).isNotNull();
        assertThat(result.getStatus()).isEqualTo("COMPLETED");
        assertThat(result.getId()).isNotEqualTo(9L);
        assertThat(rows.get(9L).getStatus()).isEqualTo("FAILED");
        assertThat(rows.get(9L).getError()).contains("timed out");
    }

    @Test
    void automaticCompactionSkipsDuringTheFailureCooldown() {
        AiChatCompaction failed = running(9, "s");
        failed.setStatus("FAILED");
        failed.setError("provider timeout");
        failed.setUpdatedAt(LocalDateTime.now().minusMinutes(2));
        rows.put(9L, failed);
        ids.set(9);
        makeAutomaticCompactionDue();

        assertThat(compact()).isNull();
        assertThat(rows).hasSize(1);
        verify(chatModel, never()).call(any(Prompt.class));
    }

    @Test
    void automaticCompactionRetriesAfterTheFailureCooldown() {
        AiChatCompaction failed = running(9, "s");
        failed.setStatus("FAILED");
        failed.setError("provider timeout");
        failed.setUpdatedAt(LocalDateTime.now().minusMinutes(11));
        rows.put(9L, failed);
        ids.set(9);
        makeAutomaticCompactionDue();

        AiChatCompactionVO result = compact();

        assertThat(result).isNotNull();
        assertThat(result.getStatus()).isEqualTo("COMPLETED");
        assertThat(result.getId()).isNotEqualTo(9L);
        assertThat(rows.get(9L).getStatus()).isEqualTo("FAILED");
    }

    @Test
    void aReapedStaleRunningRowDoesNotActivateTheFailureCooldown() {
        AiChatCompaction stale = running(9, "s");
        stale.setUpdatedAt(LocalDateTime.now().minusMinutes(11));
        rows.put(9L, stale);
        ids.set(9);

        assertThat(service.latest("s", 1L).getStatus()).isEqualTo("FAILED");
        assertThat(rows.get(9L).getStatus()).isEqualTo("FAILED");
        assertThat(rows.get(9L).getError()).contains("timed out");

        makeAutomaticCompactionDue();
        AiChatCompactionVO result = compact();

        assertThat(result).isNotNull();
        assertThat(result.getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    void automaticCompactionIgnoresAnOlderFailureWhenACompletedCheckpointIsNewer() {
        AiChatCompaction failed = running(9, "s");
        failed.setStatus("FAILED");
        failed.setError("provider timeout");
        failed.setUpdatedAt(LocalDateTime.now().minusMinutes(2));
        rows.put(9L, failed);
        rows.put(10L, completed(10, "s", 3L, 1L, 2L, "done " + "y".repeat(30_000)));
        ids.set(10);
        makeAutomaticCompactionDue();

        AiChatCompactionVO result = compact();

        assertThat(result).isNotNull();
        assertThat(result.getStatus()).isEqualTo("COMPLETED");
        assertThat(result.getId()).isNotEqualTo(9L);
    }

    @Test
    void automaticCompactionDoesNotStartWhenAnotherCompactionIsAlreadyRunning() {
        rows.put(7L, running(7, "s"));

        makeAutomaticCompactionDue();
        assertThat(compact()).isNull();
        assertThat(rows.get(7L).getStatus()).isEqualTo("RUNNING");
    }

    @Test
    void latestStatusReturnsTheNewestRowIncludingFailures() {
        rows.put(2L, completed(2, "s", 3L, 1L, 2L, "done"));
        AiChatCompaction failed = running(3, "s");
        failed.setStatus("FAILED");
        failed.setError("nope");
        rows.put(3L, failed);

        AiChatCompactionVO latest = service.latest("s", 1L);

        assertThat(latest.getId()).isEqualTo(3L);
        assertThat(latest.getStatus()).isEqualTo("FAILED");
        assertThat(latest.getError()).isEqualTo("nope");
    }

    @Test
    void allMessagesFitKeepBudgetSoOnlyTheLatestExchangeIsKept() {
        makeAutomaticCompactionDue();

        AiChatCompactionVO result = compact();

        assertThat(result).isNotNull();
        assertThat(result.getKeepFromMessageId()).isEqualTo(3L);
        assertThat(result.getCoveredToMessageId()).isEqualTo(2L);
    }

    @Test
    void stalePreviousSummaryIsNotCarriedIntoANewCompaction() {
        rows.put(9L, completed(9, "s", 99L, 1L, 2L, "REVERTED_FACT"));
        makeAutomaticCompactionDue();
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);

        AiChatCompactionVO result = compact();

        assertThat(result).isNotNull();
        assertThat(result.getStatus()).isEqualTo("COMPLETED");
        verify(chatModel).call(prompt.capture());
        assertThat(promptText(prompt.getValue())).doesNotContain("REVERTED_FACT", "<previous-checkpoint>");
    }

    @Test
    void validPreviousSummaryIsCarriedIntoTheNextCompaction() {
        rows.put(9L, completed(9, "s", 3L, 1L, 2L, "RETAINED_FACT " + "y".repeat(30_000)));
        makeAutomaticCompactionDue();
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);

        AiChatCompactionVO result = compact();

        assertThat(result).isNotNull();
        assertThat(result.getStatus()).isEqualTo("COMPLETED");
        verify(chatModel).call(prompt.capture());
        assertThat(promptText(prompt.getValue())).contains("<previous-checkpoint>", "RETAINED_FACT");
    }

    private static String promptText(Prompt prompt) {
        return prompt.getInstructions().stream()
                .map(org.springframework.ai.chat.messages.Message::getText)
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    private void makeAutomaticCompactionDue() {
        messages = List.of(
                message(1, "user", "x".repeat(20_000)),
                message(2, "assistant", "done"),
                message(3, "user", "current question"));
        when(contextMessages.activeMessages("s", 1L)).thenReturn(messages);
    }

    private Optional<AiChatCompaction> latest(String sessionId, String status) {
        return rows.values().stream()
                .filter(row -> sessionId.equals(row.getSessionId()))
                .filter(row -> status == null || status.equals(row.getStatus()))
                .max(Comparator.comparing(AiChatCompaction::getId));
    }

    private static AiChatCompaction completed(long id, String sessionId, Long keepFrom,
            Long coveredFrom, Long coveredTo, String summary) {
        AiChatCompaction row = running(id, sessionId);
        row.setStatus("COMPLETED");
        row.setSummary(summary);
        row.setKeepFromMessageId(keepFrom);
        row.setCoveredFromMessageId(coveredFrom);
        row.setCoveredToMessageId(coveredTo);
        return row;
    }

    private static AiChatCompaction running(long id, String sessionId) {
        AiChatCompaction row = new AiChatCompaction();
        row.setId(id);
        row.setSessionId(sessionId);
        row.setStatus("RUNNING");
        row.setReason("AUTO");
        row.setProvider("p");
        return row;
    }

    private static List<AiChatMessage> conversation() {
        return List.of(
                message(1, "user", "install nginx"),
                message(2, "assistant", "installed"),
                message(3, "user", "write the config"),
                message(4, "assistant", "config written"),
                message(5, "user", "now verify the service"));
    }

    private static AiChatMessage message(long id, String role, String content) {
        AiChatMessage message = new AiChatMessage();
        message.setId(id);
        message.setSessionId("s");
        message.setRole(role);
        message.setContent(content);
        return message;
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static final class TrackingTransactions implements PlatformTransactionManager {
        private final AtomicInteger active = new AtomicInteger();

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            active.incrementAndGet();
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
            active.decrementAndGet();
        }

        @Override
        public void rollback(TransactionStatus status) {
            active.decrementAndGet();
        }
    }
}
