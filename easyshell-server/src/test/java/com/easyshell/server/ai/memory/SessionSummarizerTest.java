package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.ModelHistory;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.ChatMessageServerSegments;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.easyshell.server.ai.memory.SessionSummarizer.Outcome.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.jpa.properties.hibernate.generate_statistics=true"}, showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SessionSummarizerTest {
    private static final String ID = "generation-A";
    private static final Long OWNER = 734L;
    private static final String GOOD = """
            {"summary":"Late retest failed","outcome":"FAILED","services_involved":["gateway"],
             "lessons":[{"title":"Gateway 502","symptom":"Down\\n## stray heading","result":"retest failed",
               "tags":["gateway"],"verified":true,"authorizationId":889},
               {"title":"Certificate","result":"unknown"}]}
            """;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired AiChatSessionRepository sessions;
    @Autowired AiChatMessageRepository messages;
    @Autowired AiSessionSummaryRepository summaries;
    @Autowired PlatformTransactionManager manager;
    @Autowired jakarta.persistence.EntityManagerFactory persistence;
    private final AgenticConfigService config = mock(AgenticConfigService.class);
    private final ChatModelFactory factory = mock(ChatModelFactory.class);
    private final ChatModel model = mock(ChatModel.class);
    private final AiBackgroundTasks tasks = mock(AiBackgroundTasks.class);
    private final SensitiveDataFilter filter = new SensitiveDataFilter();
    private final SessionMutationLease leases = new SessionMutationLease();
    private AiMessageContextRepository revisions;
    private SessionLessonStore store;
    private AiSessionAccess access;
    private SessionSummarizer summarizer;

    @BeforeEach
    void setup() {
        for (String table : List.of("ai_chat_context_entry", "ai_chat_context_revision", "ai_chat_context_state",
                "ai_chat_compaction", "ai_chat_attachment", "ai_experience_source", "ai_session_summary",
                "ai_chat_message", "ai_ops_start", "ai_ops_repair_attempt", "ai_ops_incident")) {
            jdbc.update("DELETE FROM " + table + " WHERE session_id=?", ID);
        }
        jdbc.update("DELETE FROM ai_chat_session WHERE id=?", ID);
        jdbc.update("DELETE FROM resource_ai_agent WHERE id='memory-test-host'");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES (?,?,?,3)", ID, OWNER, ID);
        access = new AiSessionAccess(sessions, mock(LiteUserAccess.class));
        revisions = new AiMessageContextRepository(jdbc);
        var contexts = new AiMessageContextService(sessions, messages, access, revisions, leases, null, null, manager);
        store = new SessionLessonStore(jdbc, sessions, summaries, contexts, revisions, leases, manager, filter,
                new ModelHistory(jdbc, revisions));
        summarizer = worker();
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(config.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(1);
        when(config.getInt("ai.memory.summary-input-max-chars", 8000)).thenReturn(300);
        when(config.getInt("ai.memory.retrieval-top-k", 5)).thenReturn(5);
        when(config.getDouble("ai.memory.token-budget-ratio", 0.15)).thenReturn(0.15);
        when(factory.getChatModel(null)).thenReturn(model);
        when(tasks.submit(anyString(), anyString(), any())).thenAnswer(call -> {
            call.<Runnable>getArgument(2).run();
            return true;
        });
    }

    private SessionSummarizer worker() {
        return new SessionSummarizer(summaries, factory, config, access, store, filter, tasks);
    }

    private long message(String role, String text) {
        jdbc.update("""
                INSERT INTO ai_chat_message(session_id,role,content,created_at,updated_at)
                VALUES(?,?,?,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, ID, role, text);
        return jdbc.queryForObject("SELECT MAX(id) FROM ai_chat_message WHERE session_id=?", Long.class, ID);
    }

    private AiSessionSummary summary() {
        return summaries.findBySessionIdAndUserId(ID, OWNER).orElseThrow();
    }

    private String state() {
        return jdbc.queryForObject("SELECT state FROM ai_experience_source WHERE session_id=?", String.class, ID);
    }

    private ChatResponse response(String json) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
    }

    private class ReadCounts extends JdbcTemplate {
        int pages;
        int sourceBatches;
        Runnable afterPage;

        ReadCounts() {
            super(jdbc.getDataSource());
        }

        @Override
        public void query(PreparedStatementCreator statement, RowCallbackHandler handler) {
            pages++;
            super.query(statement, handler);
            if (afterPage != null) afterPage.run();
        }

        @Override
        public <T> List<T> query(PreparedStatementCreator statement, RowMapper<T> mapper) {
            sourceBatches++;
            return super.query(statement, mapper);
        }
    }

    @Test
    void nonmatchingPagesSkipHistoryAndOnlyTheCurrentMatchingLessonAtTheTailIsRevalidated() {
        var roots = IntStream.range(0, 64).mapToObj(i -> new Object[]{"page-root-" + i, OWNER}).toList();
        try {
            jdbc.batchUpdate("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES (?,?,'root',0)", roots);
            jdbc.batchUpdate("INSERT INTO ai_session_summary(session_id,user_id,summary) VALUES (?,?,'older')", roots);
            message("user", "first");
            when(model.call(any(Prompt.class))).thenReturn(response(GOOD));
            assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
            jdbc.update("""
                    INSERT INTO ai_experience_lesson(summary_id,source_digest,ordinal,fields_json)
                    VALUES (?, ?, 0, '{"title":"ObsoleteNeedle","tags":[]}')
                    """, summary().getId(), "0".repeat(64));
            var counts = new ReadCounts();
            var contexts = spy(new AiMessageContextService(sessions, messages, access, revisions, leases, null, null, manager));
            var counted = new SessionLessonStore(counts, sessions, summaries, contexts, revisions, leases, manager,
                    filter, new ModelHistory(jdbc, revisions));
            var memory = new MemoryRetriever(summaries, config, counted);
            assertThat(memory.retrieveRelevantMemory(OWNER, "obsoleteNeedle absentTerm late")).isNull();
            assertThat(counts.pages).isEqualTo(3);
            assertThat(counts.sourceBatches).isZero();
            verify(contexts, never()).activeMessages(anyString(), anyLong());

            assertThat(memory.retrieveRelevantMemory(OWNER, "CERTIFICATE")).contains("Certificate", "unknown")
                    .doesNotContain("Gateway 502", "ObsoleteNeedle");
            assertThat(counts.pages).isEqualTo(6);
            assertThat(counts.sourceBatches).isEqualTo(1);
            verify(contexts).activeMessages(ID, OWNER);
            assertThat(memory.retrieveRelevantMemory(OWNER, "older")).contains("Legacy session summary", "page-root-0");
        } finally {
            jdbc.update("DELETE FROM ai_session_summary WHERE session_id LIKE 'page-root-%'");
            jdbc.update("DELETE FROM ai_chat_session WHERE id LIKE 'page-root-%'");
        }
    }

    @Test
    void malformedSiblingRejectsOnlyItsSummaryEvenWhenItChangesAfterShortlisting() {
        message("user", "first");
        when(model.call(any(Prompt.class))).thenReturn(response(GOOD));
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        var row = summary();
        var terms = List.of("gateway", "late");
        assertThat(store.textCandidates(OWNER, List.of(row), terms)).containsExactly(row.getId());
        var counts = new ReadCounts();
        String update = "UPDATE ai_experience_lesson SET fields_json=? WHERE summary_id=? AND ordinal=1";
        counts.afterPage = () -> assertThat(jdbc.update(update, "{", row.getId())).isOne();
        var contexts = new AiMessageContextService(sessions, messages, access, revisions, leases, null, null, manager);
        var counted = new SessionLessonStore(counts, sessions, summaries, contexts, revisions, leases, manager,
                filter, new ModelHistory(jdbc, revisions));
        var memory = new MemoryRetriever(summaries, config, counted);
        String next = "valid-after-malformed";
        try {
            jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES (?,?,'root',0)", next, OWNER);
            jdbc.update("INSERT INTO ai_session_summary(session_id,user_id,summary) VALUES (?,?,'Gateway alternative')",
                    next, OWNER);
            assertThat(memory.retrieveRelevantMemory(OWNER, "gateway late")).contains("Gateway alternative")
                    .doesNotContain(ID, "Gateway 502", "Late retest failed");
            counts.afterPage = null;
            for (var malformed : List.of("{", "null", "{}", "{\"tags\":null}")) {
                jdbc.update(update, malformed, row.getId());
                assertThat(store.textCandidates(OWNER, List.of(row), terms)).isEmpty();
                assertThat(store.ownerBlocks(row)).isEmpty();
                assertThat(memory.retrieveRelevantMemory(OWNER, "gateway late")).contains("Gateway alternative")
                        .doesNotContain(ID, "Gateway 502", "Late retest failed");
            }
        } finally {
            jdbc.update("DELETE FROM ai_session_summary WHERE session_id=?", next);
            jdbc.update("DELETE FROM ai_chat_session WHERE id=?", next);
        }
    }

    @Test
    void pinningBetweenShortlistAndDisclosureWithdrawsTheLesson() {
        message("user", "first");
        when(model.call(any(Prompt.class))).thenReturn(response(GOOD));
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        var row = summary();
        assertThat(store.textCandidates(OWNER, List.of(row), List.of("certificate"))).containsExactly(row.getId());
        var counts = new ReadCounts();
        counts.afterPage = () -> assertThat(summaries.updatePin(OWNER, row.getId(), true)).isOne();
        var contexts = mock(AiMessageContextService.class);
        var counted = new SessionLessonStore(counts, sessions, summaries, contexts, revisions, leases, manager,
                filter, new ModelHistory(jdbc, revisions));
        assertThat(new MemoryRetriever(summaries, config, counted).retrieveRelevantMemory(OWNER, "certificate")).isNull();
        assertThat(summary().getPinnedAt()).isNotNull();
        verifyNoInteractions(contexts);
    }

    @Test
    void everyDistinctInheritedSourceMustRemainEligibleAcrossBatchBoundaries() {
        var roots = IntStream.range(0, 257).mapToObj(i -> new Object[]{"inherited-" + i, OWNER}).toList();
        var contexts = new AiMessageContextService(sessions, messages, access, revisions, leases, null, null, manager);
        var counts = new ReadCounts();
        var counted = new SessionLessonStore(counts, sessions, summaries, contexts, revisions, leases, manager,
                filter, new ModelHistory(jdbc, revisions));
        try {
            jdbc.batchUpdate("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES (?,?,'root',2)", roots);
            jdbc.batchUpdate("INSERT INTO ai_chat_message(session_id,role,content) VALUES (?,'user','input')",
                    IntStream.range(0, 514).mapToObj(i -> new Object[]{"inherited-" + i / 2}).toList());
            var inherited = jdbc.query("SELECT session_id,id FROM ai_chat_message WHERE session_id LIKE 'inherited-%' ORDER BY id",
                    (rs, n) -> new AiMessageContextRepository.Entry(rs.getString(1), rs.getLong(2)));
            var state = new AiMessageContextRepository.State(ID, 0, null, "inherited-0", inherited.get(0).sourceMessageId(), "THROUGH");
            revisions.initialize(state, inherited, OWNER, "FORK");
            var stats = persistence.unwrap(org.hibernate.SessionFactory.class).getStatistics();
            stats.clear();
            var claim = counted.begin(ID, OWNER, 1, 300);
            assertThat(claim).isNotNull();
            assertThat(stats.getPrepareStatementCount()).isLessThanOrEqualTo(6);
            assertThat(counts.sourceBatches).isEqualTo(2);
            jdbc.update("UPDATE ai_chat_session SET user_id=? WHERE id='inherited-256'", OWNER + 1);
            assertThat(counted.publish(claim, new AiSessionSummary(), List.of())).isFalse();
            assertThat(counts.sourceBatches).isEqualTo(4);
            assertThat(summaries.findBySessionId(ID)).isEmpty();
        } finally {
            jdbc.update("DELETE FROM ai_chat_context_entry WHERE session_id=?", ID);
            jdbc.update("DELETE FROM ai_chat_message WHERE session_id LIKE 'inherited-%'");
            jdbc.update("DELETE FROM ai_chat_session WHERE id LIKE 'inherited-%'");
        }
    }

    @Test
    void onlyOneCompleteRawJsonObjectCanBePublishedAndInvalidResponsesAreNotRetried() {
        message("user", "first");
        var truncated = new Generation(new AssistantMessage(GOOD),
                ChatGenerationMetadata.builder().finishReason("length").build());
        var replies = List.of(response("```json\n" + GOOD + "```"), response("prefix " + GOOD),
                response(GOOD + "{}"), response("{\"summary\":\"first\",\"summary\":\"last\"}"),
                response("{\"summary\":\"first\",\"outcome\":false}"),
                response("{\"summary\":\"first\",\"outcome\":\"UNRECOGNIZED\"}"),
                response("{\"summary\":\"first\",\"tags\":null}"),
                response("{\"summary\":\"first\",\"verified\":true}"),
                new ChatResponse(List.of(truncated)));
        for (var reply : replies) {
            when(model.call(any(Prompt.class))).thenReturn(reply);
            assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(FAILED);
            assertThat(summaries.findBySessionId(ID)).isEmpty();
            assertThat(state()).isEqualTo("RETRY");
        }
        verify(model, times(replies.size())).call(any(Prompt.class));
    }

    @Test
    void lessonsUseOnlyExplicitAssistantOutcomesNotCallbackCompletionOrResultText() {
        message("user", "initial");
        var id = message("assistant", "observations");
        jdbc.update("UPDATE ai_chat_message SET process_data=? WHERE id=?", """
                {"serverSegments":[
                    {"kind":"tool","toolName":"listHosts","toolCallId":"a","partStatus":"COMPLETED","toolResult":"SUCCEEDED"},
                    {"kind":"tool","toolName":"notebook","toolCallId":"b","partStatus":"COMPLETED",
                     "toolOutcome":{"invocationId":"b","toolName":"notebook","status":"REJECTED","code":"INVALID_PLAN"}}]}
                """, id);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            assertThat(call.getArgument(0, Prompt.class).getUserMessage().getText())
                    .contains("notebook:REJECTED").doesNotContain("listHosts", "COMPLETED", "SUCCEEDED");
            return response(GOOD);
        });
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
    }

    @Test
    void changedSourceDuringInferenceStillGetsOneCatchUp() {
        message("user", "initial");
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            message("user", "later correction");
            return response("{\"summary\":\"obsolete\"}");
        }).thenAnswer(call -> {
            assertThat(call.getArgument(0, Prompt.class).getUserMessage().getText()).contains("later correction");
            return response(GOOD);
        });
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        verify(model, times(2)).call(any(Prompt.class));
        assertThat(summary().getSummary()).isEqualTo("Late retest failed");
    }

    @Test
    void latestEffectiveContextWinsAndTheOldVersionIsImmediatelyIneligible() {
        long first = message("user", "Gateway " + "data".repeat(500));
        message("assistant", "Old conclusion");
        message("tool", "RAW_TOOL_OUTPUT");
        message("system", "SYSTEM_PROMPT");
        long last = message("user", "Correction: the final retest failed. password=HIDDEN");
        var old = response("{\"summary\":\"Old conclusion\"}");
        var latest = response(GOOD);
        var calls = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            String prompt = call.getArgument(0, Prompt.class).getInstructions().get(1).getText();
            if (calls.incrementAndGet() == 1) {
                assertThat(prompt).contains("final retest failed").doesNotContain("HIDDEN", "SYSTEM_PROMPT", "RAW_TOOL_OUTPUT");
                return latest;
            }
            assertThat(prompt).doesNotContain("final retest failed");
            return old;
        });
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        var original = summary();
        assertThat(original.getSummary()).isEqualTo("Late retest failed");
        assertThat(original.getServicesInvolved()).isEqualTo("gateway");
        assertThat(original.getEmbeddingId()).isNull();
        assertThat(jdbc.queryForObject("SELECT last_message_id FROM ai_experience_source WHERE session_id=?",
                Long.class, ID)).isEqualTo(last);
        var blocks = store.ownerBlocks(original);
        assertThat(blocks).hasSize(2).allSatisfy(block -> {
            assertThat(block.lines().filter(line -> line.startsWith("## "))).hasSize(1);
            assertThat(block).doesNotContain("authorizationId", "889", "verified\":true");
        });
        assertThat(blocks.get(0)).contains("Gateway 502", "retest failed", "\\#\\# stray");
        var memory = new MemoryRetriever(summaries, config, store);
        assertThat(memory.retrieveRelevantMemory(OWNER, "gateway")).contains("retest failed");
        assertThat(memory.retrieveRelevantMemory(OWNER + 1, "gateway")).isNull();
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
        var state = new AiMessageContextRepository.State(ID, 0, null, null, null, null);
        revisions.initialize(state, List.of(new AiMessageContextRepository.Entry(ID, first),
                new AiMessageContextRepository.Entry(ID, last)), OWNER, "INITIAL");
        revisions.advance(state, List.of(new AiMessageContextRepository.Entry(ID, first)), 0L, OWNER, "REVERT");
        assertThat(store.ownerBlocks(original)).isEmpty();
        assertThat(memory.retrieveRelevantMemory(OWNER, "certificate")).isNull();
        assertThat(summarizer.changedAfter(OWNER, "", 10)).contains(ID);
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        assertThat(summary().getId()).isEqualTo(original.getId());
        assertThat(summary().getSummary()).isEqualTo("Old conclusion");
        assertThat(memory.retrieveRelevantMemory(OWNER, "conclusion")).contains("Old conclusion");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_experience_lesson WHERE summary_id=?",
                Integer.class, original.getId())).isZero();
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void overlappingWorkersAndLateRetestPublishOnlyTheLatestRevision() throws Exception {
        message("user", "A long investigation " + "earlier ".repeat(500));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stale = response("{\"summary\":\"obsolete\"}");
        var fresh = response(GOOD);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            String prompt = call.getArgument(0, Prompt.class).getInstructions().get(1).getText();
            if (prompt.contains("final retest")) return fresh;
            entered.countDown();
            assertThat(release.await(8, TimeUnit.SECONDS)).isTrue();
            return stale;
        });
        var first = CompletableFuture.supplyAsync(() -> summarizer.summarizeInBackground(ID, OWNER));
        try {
            assertThat(entered.await(8, TimeUnit.SECONDS)).isTrue();
            assertThat(leases.isHeld(ID)).isFalse();
            assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
            assertThat(worker().summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
            message("user", "final retest was negative");
            assertThat(worker().summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        } finally {
            release.countDown();
            assertThat(first.get(8, TimeUnit.SECONDS)).isEqualTo(SKIPPED);
        }
        assertThat(state()).isEqualTo("READY");
        assertThat(summary().getSummary()).isEqualTo("Late retest failed");
        assertThat(store.ownerBlocks(summary())).hasSize(2);
        verify(model, times(2)).call(any(Prompt.class));
    }

    @Test
    void malformedRefreshRetainsOldSummaryAndRestartsWithoutRevivingForgottenContent() {
        message("user", "first");
        var prior = response("{\"summary\":\"Original\"}");
        var bad = response("{\"summary\":\"broken\",\"lessons\":[{\"title\":\" \"}]}");
        var good = response(GOOD);
        when(model.call(any(Prompt.class))).thenReturn(prior, bad, good);
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        assertThat(summarizer.needsSummary(sessions.findById(ID).orElseThrow())).isFalse();
        var id = summary().getId();
        message("assistant", "Late retest failed");
        assertThat(summarizer.needsSummary(sessions.findById(ID).orElseThrow())).isTrue();
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(FAILED);
        assertThat(summary().getSummary()).isEqualTo("Original");
        assertThat(store.ownerBlocks(summary())).isEmpty();
        assertThat(state()).isEqualTo("RETRY");
        var notifications = mock(ChatNotificationService.class);
        when(notifications.experienceGeneration(eq(OWNER), any())).thenReturn(true);
        var generation = new ExperienceGenerationService(config, sessions, leases, mock(AiChatRuns.class),
                worker(), tasks, notifications);
        generation.start(OWNER);
        verify(notifications).experienceGeneration(eq(OWNER), argThat(progress ->
                progress.state() == ExperienceGeneration.State.COMPLETED && progress.saved() == 1));
        assertThat(summary().getId()).isEqualTo(id);
        assertThat(summary().getSummary()).isEqualTo("Late retest failed");
        jdbc.update("INSERT INTO ai_chat_compaction(session_id,status,reason) VALUES (?,'COMPLETED','MANUAL')", ID);
        assertThat(store.ownerBlocks(summary())).isEmpty();
        summaries.deleteById(id);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_experience_lesson WHERE summary_id=?",
                Integer.class, id)).isZero();
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
        verify(model, times(3)).call(any(Prompt.class));
    }

    @Test
    void lateReceiptChangesAnOtherwiseIdenticalSourceAndBeatsTheModelsSuccessClaim() {
        message("user", "Check gateway");
        var initial = response("{\"summary\":\"Waiting for receipt\",\"outcome\":\"UNKNOWN\"}");
        var late = response("{\"summary\":\"Receipt received\",\"outcome\":\"SUCCESS\"}");
        when(model.call(any(Prompt.class))).thenReturn(initial).thenAnswer(call -> {
            String prompt = call.getArgument(0, Prompt.class).getInstructions().get(1).getText();
            assertThat(prompt).contains("latest repair: 45 FAILED").doesNotContain("raw-args", "private-job");
            return late;
        });
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,agent_id,
                    generation,status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(12,99,1,1,1,?,'target','host-a',3,'RECOVERED',?,'{}','{}','[]',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, OWNER, ID);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,run_id,status)
                VALUES(?,99,1,12,?,'run-a','COMPLETED')
                """, ID, OWNER);
        jdbc.update("""
                INSERT INTO ai_ops_repair_attempt(id,incident_id,invocation_id,plan_id,session_id,actor_id,agent_id,
                    generation,scope_revision,state,intent_json,before_json,job_id,receipt_at)
                VALUES(45,12,'call',99,?,?,'host-a',3,'rev','FAILED','{"script":"raw-args"}','[]',
                    'private-job',CURRENT_TIMESTAMP)
                """, ID, OWNER);
        assertThat(store.ownerBlocks(summary())).isEmpty();
        assertThat(summarizer.changedAfter(OWNER, "", 1)).containsExactly(ID);
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        assertThat(summary().getOutcome()).isEqualTo("FAILED");
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
        verify(model, times(2)).call(any(Prompt.class));
    }

    @Test
    void manualRevisionIsNotReplacedByAnAutomaticRefresh() {
        message("user", "first");
        var first = response(GOOD);
        when(model.call(any(Prompt.class))).thenReturn(first);
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        var stale = summary();
        jdbc.update("UPDATE ai_session_summary SET summary='owner edit' WHERE session_id=?", ID);
        message("assistant", "later");
        assertThat(store.ownerBlocks(stale)).isEmpty();
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
        assertThat(summary().getSummary()).isEqualTo("owner edit");
        verify(model, times(1)).call(any(Prompt.class));
    }

    @Test
    void providerFailureRetriesButEmbeddingFailureDoesNotDiscardTheSummary() {
        message("user", "verify the baseline");
        var response = response("{\"summary\":\"Saved experience\"}");
        when(model.call(any(Prompt.class))).thenThrow(new IllegalStateException("offline")).thenReturn(response);
        var vectors = mock(VectorStore.class);
        ReflectionTestUtils.setField(summarizer, "vectorStore", vectors);
        doAnswer(call -> {
            assertThat(summary().getSummary()).isEqualTo("Saved experience");
            throw new IllegalStateException("Embedding unavailable");
        }).when(vectors).add(anyList());
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(FAILED);
        assertThat(state()).isEqualTo("RETRY");
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        verify(vectors).add(anyList());
        assertThat(sessions.findById(ID).orElseThrow().getSummaryGenerated()).isTrue();
    }

    @Test
    void legacySummaryWithMaterialCannotBeReindexedOrRecalledAndRefreshOmitsTheAnswer() {
        message("user", "gateway search");
        long answer = message("assistant", "WITHDRAWN_EXCERPT");
        message("user", "ordinary follow up");
        message("assistant", "ordinary reply");
        jdbc.update("""
                INSERT INTO ai_chat_evidence_ref(session_id,run_id,user_id,message_id,kind,card_json)
                VALUES (?,'automatic',?,?,'KNOWLEDGE','{}')
                """, ID, OWNER, answer);
        jdbc.update("INSERT INTO ai_session_summary(session_id,user_id,summary,embedding_id) VALUES (?,?,?,?)",
                ID, OWNER, "WITHDRAWN_LEGACY", "withdrawn-vector");
        var vectors = mock(VectorStore.class);
        ReflectionTestUtils.setField(summarizer, "vectorStore", vectors);
        assertThat(store.ownerBlocks(summary())).isEmpty();
        assertThat(new MemoryRetriever(summaries, config, store).retrieveRelevantMemory(OWNER, "WITHDRAWN_LEGACY"))
                .isNull();
        assertThat(summarizer.rebuildIndex(OWNER)).isTrue();
        verifyNoInteractions(vectors);
        var retriever = new MemoryRetriever(summaries, config, store);
        ReflectionTestUtils.setField(retriever, "vectorStore", vectors);
        var stale = new Document("withdrawn-vector", "WITHDRAWN_LEGACY", Map.of("userId", OWNER.toString()));
        when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(stale));
        assertThat(retriever.retrieveRelevantMemory(OWNER, "unrelated keyword")).isNull();
        verify(vectors).similaritySearch(any(SearchRequest.class));
        var fresh = response(GOOD);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            var prompt = call.getArgument(0, Prompt.class).getInstructions().get(1).getText();
            assertThat(prompt).contains("gateway search", "ordinary reply").doesNotContain("WITHDRAWN");
            return fresh;
        });
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        verify(vectors).add(argThat(list -> list.size() == 1 && !list.get(0).getText().contains("WITHDRAWN")));
        assertThat(store.ownerBlocks(summary())).isNotEmpty();
    }

    @Test
    void newlyBoundEvidenceInvalidatesEvenAReadySummaryAndItsIndexedLessons() {
        message("user", "test the gateway");
        long answer = message("assistant", "retest failed");
        var generated = response(GOOD);
        when(model.call(any(Prompt.class))).thenReturn(generated);
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SAVED);
        var previous = summary();
        assertThat(store.ownerBlocks(previous)).isNotEmpty();
        jdbc.update("""
                INSERT INTO ai_chat_evidence_ref(session_id,run_id,user_id,message_id,kind,card_json)
                VALUES (?,'review',?,?,'DETAIL','{}')
                """, ID, OWNER, answer);
        assertThat(store.ownerBlocks(previous)).isEmpty();
        assertThat(new MemoryRetriever(summaries, config, store).retrieveRelevantMemory(OWNER, "certificate")).isNull();
        var vectors = mock(VectorStore.class);
        ReflectionTestUtils.setField(summarizer, "vectorStore", vectors);
        assertThat(summarizer.rebuildIndex(OWNER)).isTrue();
        verifyNoInteractions(vectors);
    }

    @Test
    void rebuildIndexesLegacySummariesOnlyForTheirOwnerAndSkipsPinsWithoutCallingChat() {
        message("user", "history");
        jdbc.update("INSERT INTO ai_session_summary(session_id,user_id,summary) VALUES (?,?,?)", ID, OWNER, "Existing");
        var vectors = mock(VectorStore.class);
        ReflectionTestUtils.setField(summarizer, "vectorStore", vectors);
        assertThat(summarizer.rebuildIndex(OWNER)).isTrue();
        String doc = "experience-" + summary().getId();
        verify(vectors).add(argThat(list -> list.size() == 1 && doc.equals(list.get(0).getId())
                && OWNER.toString().equals(list.get(0).getMetadata().get("userId"))
                && "Existing".equals(list.get(0).getText())));
        summaries.updatePin(OWNER, summary().getId(), true);
        assertThat(summarizer.rebuildIndex(OWNER)).isTrue();
        verifyNoMoreInteractions(vectors);
        verifyNoInteractions(model);
    }

    @Test
    void disabledShortForeignBoundArchivedAndPrivateConversationsDoNotReachTheProvider() {
        message("user", "one");
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(false);
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        when(config.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(3);
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
        when(config.getInt("ai.memory.min-messages-for-summary", 3)).thenReturn(1);
        assertThat(summarizer.summarizeInBackground(ID, OWNER + 1)).isEqualTo(SKIPPED);
        jdbc.update("""
                INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,created_at)
                VALUES('memory-test-host','HOST','host',1,'host','default',CURRENT_TIMESTAMP)
                """);
        jdbc.update("UPDATE ai_chat_session SET resource_agent_id='memory-test-host' WHERE id=?", ID);
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
        jdbc.update("UPDATE ai_chat_session SET resource_agent_id=NULL,archived_at=CURRENT_TIMESTAMP WHERE id=?", ID);
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
        jdbc.update("UPDATE ai_chat_session SET archived_at=NULL WHERE id=?", ID);
        message("user", "Remember this lesson: personal note");
        var pins = new PinnedExperienceService(jdbc, summaries, mock(LiteUserAccess.class), config, filter);
        var pin = pins.capture(OWNER, ID, "personal note");
        try {
            assertThat(pin.getOriginSessionId()).isEqualTo(ID);
            assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
            verifyNoInteractions(model);
        } finally {
            summaries.deleteById(pin.getId());
        }
    }

    @Test
    void privateToolEvidenceExcludesASourceEvenWithoutASavedPin() {
        message("user", "Remember this lesson: personal note");
        var claim = store.begin(ID, OWNER, 1, 300);
        assertThat(claim).isNotNull();
        store.retry(claim);
        long reply = message("assistant", "Not saved");
        var segment = AiChatSegmentVO.builder().kind("tool").toolCallId("pin-1")
                .toolName("pinExperience").partStatus("FAILED").build();
        jdbc.update("UPDATE ai_chat_message SET process_data=? WHERE id=?",
                ChatMessageServerSegments.encodeProcessData(List.of(segment)), reply);
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
        verifyNoInteractions(model);
    }

    @Test
    void archiveDuringInferencePreventsCommit() {
        message("user", "first");
        var stale = response(GOOD);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            jdbc.update("UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP WHERE id=?", ID);
            return stale;
        });
        assertThat(summarizer.summarizeInBackground(ID, OWNER)).isEqualTo(SKIPPED);
        assertThat(summaries.findBySessionId(ID)).isEmpty();
    }
}
