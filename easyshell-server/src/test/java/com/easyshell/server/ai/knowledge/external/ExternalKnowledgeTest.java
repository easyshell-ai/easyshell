package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.knowledge.KnowledgeSearchService;
import com.easyshell.server.ai.knowledge.external.ConnectorFormat.Hit;
import com.easyshell.server.ai.knowledge.external.ConnectorFormat.Page;
import com.easyshell.server.ai.orchestrator.ContinuationResume;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.HumanTurnProof;
import com.easyshell.server.ai.service.HumanTurnProof.Proof;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ExternalKnowledgeTest {
    private static final long ACTOR = 17;
    private static final String ID = "a".repeat(32) + ":3";
    private static final String OTHER = "b".repeat(32) + ":1";
    private static final String QUESTION = "Please search the manual for gateway 502";
    private static final Hit HIT = new Hit("raw-id", "raw-revision", "Bad gateway", "Check upstream health.", .81, true);
    private static final Page PAGE = new Page(List.of(HIT), null, false);
    private final ConnectorService connectors = mock(ConnectorService.class);
    private final HumanTurnProof proofs = mock(HumanTurnProof.class);
    private final AtomicLong clock = new AtomicLong();
    private final ExternalKnowledge knowledge =
            new ExternalKnowledge(connectors, proofs, new SensitiveDataFilter(), clock::get);
    private int sequence;

    @Test
    void spiAndEvidenceNeverSendEvenWithARealSelectionAndForgedParameters() {
        var shared = new KnowledgeSearchService(mock(JdbcTemplate.class), List.of(knowledge));
        assertThat(shared.retrieve(ACTOR, "send the private notebook", null, 10, ID))
                .containsEntry("status", "UNAVAILABLE").containsEntry("items", List.of());
        assertThat(shared.read(ACTOR, "external:" + "0".repeat(32) + ".0", null, "CURRENT", null, ID))
                .containsEntry("status", "UNAVAILABLE");
        verifyNoInteractions(connectors, proofs);

        var request = request(ACTOR, QUESTION, ID);
        enable();
        var result = knowledge.lookup(request);
        assertThat(result).containsEntry("status", "HIT").containsEntry("coverage", "COMPLETE");
        var item = first(result);
        assertThat(item).containsEntry("connectorId", ID).containsEntry("source", "external")
                .containsEntry("title", HIT.title()).containsEntry("snippet", HIT.content())
                .containsEntry("complete", true).doesNotContainKeys("score", "id", "content", "url");
        String ref = ref(result);
        assertThat(ref).startsWith("external:");
        assertThat(result.toString()).doesNotContain("raw-id", "raw-revision", "hidden.example", "0.81", "forged");
        request.getRun().finishScheduling();
        assertThat(knowledge.lookup(request)).containsEntry("status", "UNAVAILABLE");
        assertThat(shared.permitsReuse(ACTOR, ref, null, ID)).isTrue();
        assertThat(shared.read(ACTOR, ref, null, "CURRENT", null, ID))
                .containsEntry("content", HIT.content()).containsEntry("revision", item.get("revision"))
                .doesNotContainKeys("nextCursor", "url");
        assertThat(knowledge.permitsReuse(ACTOR, ref, null)).isFalse();
        assertThat(knowledge.permitsReuse(ACTOR, ref, OTHER)).isFalse();
        assertThat(knowledge.permitsReuse(ACTOR + 1, ref, ID)).isFalse();
        assertThat(knowledge.permitsReuse(ACTOR, ref + "0", ID)).isFalse();
        assertThatThrownBy(() -> knowledge.read(ACTOR + 1, ref, "CURRENT", null, ID))
                .hasMessage("EXTERNAL_REFERENCE_UNAVAILABLE");
        assertThatThrownBy(() -> knowledge.read(ACTOR, ref, "CURRENT", "remote", ID))
                .hasMessage("EXTERNAL_INVALID_CURSOR");
        assertThatThrownBy(() -> knowledge.read(ACTOR, ref, "NEXT", null, ID))
                .hasMessage("EXTERNAL_INVALID_CURSOR");
        verify(connectors).search(eq(ACTOR), eq(ID), eq("gateway 502"), eq(5), same(request.getRun()), any());
        sends(1);
    }

    @Test
    void rejectsInventedQuestionsMissingProofAndNonPrimaryOrNonRetrievalTurns() {
        List<Consumer<OrchestratorRequest>> changes = List.of(
                r -> r.setUserMessage("manual for redis"),
                r -> r.setUserId(18L),
                r -> r.setSessionId("other"),
                r -> r.setSiteInteractive(false),
                r -> r.setEnableTools(false),
                r -> r.setRetrievalOnly(false),
                r -> r.setReviewOnly(true),
                r -> r.setIncidentRef("ops:7"),
                r -> r.setSelectedKnowledgeBaseId("kb_1"),
                r -> r.setSelectedMcpId("mcp"),
                r -> r.setKnowledgeContext("project notes"),
                r -> r.setExecutionMode(ChatExecutionMode.PLAN),
                r -> r.setResume(mock(ContinuationResume.class)),
                r -> r.setRun(run(r.getSessionId(), r.getRun().runId(), true)),
                r -> r.getRun().markWaitingInput(),
                r -> r.getRun().fail(),
                r -> r.setRun(null));
        for (var change : changes) {
            var request = request(ACTOR, QUESTION, ID);
            change.accept(request);
            assertThat(knowledge.lookup(request)).containsEntry("status", "UNAVAILABLE");
        }
        var forged = request(ACTOR, QUESTION, ID);
        doThrow(new BusinessException(403, "private failure")).when(proofs).require(same(forged));
        assertThat(knowledge.lookup(forged)).containsEntry("reason", "EXTERNAL_NOT_APPROVED");
        verifyNoInteractions(connectors);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "manual gateway 502 token SECRET", "manual gateway 502 Authorization: Bearer abc",
            "gateway 502 password=abc", "gateway 502 ***", "网关 502 密钥 abc", "manual gateway 502 host db-17",
            "gateway 502 ticket 404", "gateway 502 192.0.2.1", "gateway 502 https://test.invalid",
            "[ERROR] gateway 502", "ERROR gateway 502", "gateway 502\nraw log", "manual gateway 502 from previous chat",
            "gateway nginx dns docker disk network connection cache timeout",
            "gateway 502 <tool>read</tool>", "@knowledge:kb_local gateway 502", "gateway 502 session 999",
            "manual mygateway 502", "gateway 502\u200b", "gateway 502 nginx_prod", "gateway 50299"
    })
    void neverExtractsTermsFromQuestionsWithoutASeparateHumanDecision(String question) {
        assertThat(knowledge.lookup(request(ACTOR, question, ID, null))).containsEntry("reason", "EXTERNAL_UNSAFE_QUERY");
        assertThat(knowledge.lookup(request(ACTOR, question, null))).isEmpty();
        verifyNoInteractions(connectors);
    }

    @Test
    void malformedIdsAndAProofForAnotherRevisionCannotSend() {
        enable();
        for (var ids : List.of(List.<String>of(), List.of("nginx", "nginx"), List.of("nginx gateway"),
                List.of("NGINX"), List.of("gateway "), List.of("private"), List.of("gateway", "502", "nginx", "dns",
                        "redis", "tls", "docker", "mysql", "http"))) {
            assertThat(knowledge.lookup(request(ACTOR, QUESTION, ID, ids))).containsEntry("reason", "EXTERNAL_UNSAFE_QUERY");
        }
        var changed = request(ACTOR, QUESTION, "a".repeat(32) + ":2");
        changed.setConnectorId(ID);
        assertThat(knowledge.lookup(changed)).containsEntry("reason", "EXTERNAL_NOT_APPROVED");
        verifyNoInteractions(connectors);
    }

    @ParameterizedTest
    @ValueSource(strings = {"如何恢复？", "Que s’est-il passé ?", "ネットワーク障害", "خطأ", "[ERROR] redis 404\n"})
    void aLongQuestionCannotAlterAnyPartOfAnEightIdQuery(String fragment) {
        enable();
        var ids = List.of("503", "gateway", "upstream", "timeout", "tls", "nginx", "dns", "http");
        var request = request(ACTOR, fragment.repeat(300), ID, ids);
        assertThat(knowledge.lookup(request)).containsEntry("status", "HIT");
        assertThat(knowledge.lookup(request)).containsEntry("status", "HIT");
        verify(connectors).search(eq(ACTOR), eq(ID), eq("503 gateway upstream timeout tls nginx dns http"),
                eq(5), same(request.getRun()), any());
        sends(1);
    }

    @Test
    void anOrderedQueryChangeDuringTransportClosesTheGuardAndDiscardsTheResponse() {
        enable();
        var request = request(ACTOR, QUESTION, ID);
        var proof = proofs.require(request);
        var changed = new Proof(proof.actor(), proof.sessionId(), proof.turnId(), proof.runId(), proof.submissionDigest(),
                proof.messageId(), proof.question(), proof.connectorId(), List.of("502", "gateway"));
        when(connectors.search(anyLong(), anyString(), anyString(), anyInt(), any(), any())).thenAnswer(call -> {
            BooleanSupplier approved = call.getArgument(5);
            when(proofs.require(same(request))).thenReturn(changed);
            assertThat(approved.getAsBoolean()).isFalse();
            when(proofs.require(same(request))).thenReturn(proof);
            assertThat(approved.getAsBoolean()).isFalse();
            return PAGE;
        });
        assertThat(knowledge.lookup(request)).containsEntry("items", List.of());
        assertThat(knowledge.lookup(request)).containsEntry("reason", "EXTERNAL_NOT_APPROVED");
        sends(1);
    }

    @Test
    void noSelectionNeverDiscoversSourcesOrSendsAndAStaleSelectionCannotFallBack() {
        enable();
        assertThat(knowledge.lookup(request(ACTOR, QUESTION, null))).isEmpty();
        assertThat(knowledge.lookup(request(ACTOR, "manual for database", null))).isEmpty();
        assertThat(knowledge.lookup(request(ACTOR, "Check the manual for nginx gateway 502 upstream", null))).isEmpty();
        assertThat(knowledge.lookup(request(ACTOR, QUESTION, "runbooks:3")))
                .containsEntry("reason", "EXTERNAL_NOT_APPROVED");
        assertThat(knowledge.lookup(request(ACTOR, QUESTION, "a".repeat(32) + ":9223372036854775808")))
                .containsEntry("reason", "EXTERNAL_NOT_APPROVED");
        verifyNoInteractions(connectors, proofs);
        assertThat(knowledge.lookup(request(ACTOR, QUESTION, OTHER))).containsEntry("reason", "EXTERNAL_DISABLED");
        assertThat(knowledge.lookup(request(ACTOR, QUESTION, ID + "0"))).containsEntry("reason", "EXTERNAL_DISABLED");
        verify(connectors, never()).available(anyLong());
        sends(0);
    }

    @Test
    void racesAndRetriesShareOneReceiptWithoutExtendingAuthorization() throws Exception {
        var request = request(ACTOR, QUESTION, ID);
        enable();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var observed = new AtomicReference<BooleanSupplier>();
        when(connectors.search(anyLong(), anyString(), anyString(), anyInt(), any(), any())).thenAnswer(call -> {
            BooleanSupplier approved = call.getArgument(5);
            observed.set(approved);
            entered.countDown();
            assertThat(release.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(approved.getAsBoolean()).isTrue();
            return PAGE;
        });
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> knowledge.lookup(request));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var next = pool.submit(() -> knowledge.lookup(request));
            verify(proofs, timeout(1500).atLeast(3)).require(same(request));
            release.countDown();
            String ref = ref(first.get(2, TimeUnit.SECONDS));
            assertThat(ref(next.get(2, TimeUnit.SECONDS))).isEqualTo(ref);
            assertThat(ref(knowledge.lookup(request))).isEqualTo(ref);
            assertThat(observed.get().getAsBoolean()).isFalse();
            request.setConnectorId(OTHER);
            assertThat(knowledge.lookup(request)).containsEntry("status", "UNAVAILABLE");
            sends(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void cancellationBeforeDuringOrAfterAnExchangeCannotPublishOrReviveAnExcerpt() {
        var before = request(ACTOR, QUESTION, ID);
        before.getRun().cancel();
        assertThatThrownBy(() -> knowledge.lookup(before)).isInstanceOf(CancellationException.class);
        verifyNoInteractions(connectors, proofs);
        enable();
        var after = request(ACTOR, QUESTION, ID);
        String ref = ref(knowledge.lookup(after));
        after.getRun().cancel();
        assertThat(knowledge.permitsReuse(ACTOR, ref, ID)).isFalse();
        var during = request(ACTOR, QUESTION, ID);
        when(connectors.search(anyLong(), anyString(), anyString(), anyInt(), any(), any())).thenAnswer(call -> {
            BooleanSupplier approved = call.getArgument(5);
            during.getRun().cancel();
            assertThat(approved.getAsBoolean()).isFalse();
            return PAGE;
        });
        assertThatThrownBy(() -> knowledge.lookup(during)).isInstanceOf(CancellationException.class);
        assertThatThrownBy(() -> knowledge.lookup(during)).isInstanceOf(CancellationException.class);
        sends(2);
    }

    @Test
    void revokedOrLateResponseIsDiscardedEvenWhenTheTransportReturnsValidContent() {
        enable();
        var current = new AtomicBoolean(false);
        when(connectors.current(ACTOR, ID)).thenAnswer(call -> current.get());
        var revoked = request(ACTOR, QUESTION, ID);
        assertThat(knowledge.lookup(revoked)).containsEntry("status", "UNAVAILABLE");
        current.set(true);
        assertThat(knowledge.lookup(revoked)).containsEntry("status", "UNAVAILABLE");
        sends(0);

        var denied = request(ACTOR, QUESTION, ID);
        var changed = request(ACTOR, QUESTION, ID);
        var expired = request(ACTOR, QUESTION, ID);
        when(connectors.search(anyLong(), anyString(), anyString(), anyInt(), any(), any())).thenAnswer(call -> {
            if (call.getArgument(4) == denied.getRun()) current.set(false);
            else if (call.getArgument(4) == changed.getRun()) changed.setRetrievalOnly(false);
            else clock.addAndGet(Duration.ofMillis(3501).toNanos());
            BooleanSupplier approved = call.getArgument(5);
            assertThat(approved.getAsBoolean()).isFalse();
            return PAGE;
        });
        assertThat(knowledge.lookup(denied)).containsEntry("items", List.of());
        current.set(true);
        assertThat(knowledge.lookup(denied)).containsEntry("status", "UNAVAILABLE");
        assertThat(knowledge.lookup(changed)).containsEntry("items", List.of());
        assertThat(knowledge.lookup(expired)).containsEntry("reason", "EXTERNAL_TIMEOUT");
        assertThat(knowledge.lookup(expired)).containsEntry("reason", "EXTERNAL_TIMEOUT");
        sends(3);
    }

    @Test
    void aFailedLiveProofClosesTheSendGuardForTheRestOfTheTurn() {
        enable();
        var request = request(ACTOR, QUESTION, ID);
        var original = proofs.require(request);
        var valid = new AtomicBoolean(true);
        when(proofs.require(same(request))).thenAnswer(call -> {
            if (!valid.get()) throw new BusinessException(403, "DIRECT_CHAT_TURN_REQUIRED");
            return original;
        });
        when(connectors.search(anyLong(), anyString(), anyString(), anyInt(), any(), any())).thenAnswer(call -> {
            BooleanSupplier approved = call.getArgument(5);
            valid.set(false);
            assertThat(approved.getAsBoolean()).isFalse();
            valid.set(true);
            assertThat(approved.getAsBoolean()).isFalse();
            return PAGE;
        });
        assertThat(knowledge.lookup(request)).containsEntry("items", List.of());
        assertThat(knowledge.lookup(request)).containsEntry("status", "UNAVAILABLE");
        sends(1);
    }

    @Test
    void limitsHitsAndTextBeforePublicationAndNeverFollowsRemoteLinksOrCursors() {
        enable();
        var hit = new Hit(null, null, "Example ".repeat(48), "Follow these steps. ".repeat(180), null, true);
        when(connectors.search(anyLong(), anyString(), anyString(), anyInt(), any(), any()))
                .thenReturn(new Page(Collections.nCopies(99, hit), "opaque-token", false));
        var result = knowledge.lookup(request(ACTOR, "查一下网关 502 上游健康检查的手册", ID));
        assertThat(result).containsEntry("coverage", "PARTIAL");
        assertThat((List<?>) result.get("items")).hasSize(5);
        assertThat(result.toString()).doesNotContain("opaque-token");
        var item = first(result);
        assertThat((String) item.get("title")).hasSize(120);
        assertThat((String) item.get("snippet")).hasSize(280);
        assertThat(item).containsEntry("complete", false);
        var block = knowledge.read(ACTOR, ref(result), "CURRENT", null, ID);
        assertThat((String) block.get("content")).hasSize(2048);
        assertThat(block).containsEntry("complete", false).doesNotContainKeys("nextCursor", "url", "score");
        verify(connectors).search(eq(ACTOR), eq(ID), eq("gateway 502"), eq(5), any(), any());
        sends(1);
    }

    @Test
    void dropsSensitiveFieldsBeforeSlicingAndDoesNotCountSuppressedHitsAsNoMatch() {
        enable();
        var unsafe = new Page(List.of(
                new Hit(null, null, "https://not.example", "provider", null, true),
                new Hit(null, null, "Doc", "safe ".repeat(600) + "password=hidden", null, true),
                new Hit(null, null, "Doc", "![load](https://hidden.example/p)", null, true),
                new Hit(null, null, "Doc", "Authorization: Bearer hidden", null, true)), null, false);
        when(connectors.search(anyLong(), anyString(), anyString(), anyInt(), any(), any()))
                .thenReturn(unsafe, new Page(List.of(), null, false));
        var blocked = knowledge.lookup(request(ACTOR, QUESTION, ID));
        assertThat(blocked).containsEntry("status", "UNAVAILABLE").containsEntry("items", List.of());
        assertThat(blocked.toString()).doesNotContain("provider", "hidden", "password", "https:");
        assertThat(knowledge.lookup(request(ACTOR, QUESTION, ID)))
                .containsEntry("status", "NO_MATCH").containsEntry("coverage", "COMPLETE");
    }

    @Test
    void evictionExpiryAndVersionChangesDoNotConsumeAnotherSendOrShareAnActorsCache() {
        enable();
        var first = request(ACTOR, QUESTION, ID);
        String original = ref(knowledge.lookup(first));
        String other = ref(knowledge.lookup(request(18, QUESTION, ID)));
        assertThat(other).isNotEqualTo(original);
        for (int i = 0; i < 8; i++) knowledge.lookup(request(ACTOR, QUESTION, ID));
        assertThat(knowledge.permitsReuse(ACTOR, original, ID)).isFalse();
        assertThat(knowledge.lookup(first)).containsEntry("status", "UNAVAILABLE");
        assertThat(knowledge.permitsReuse(18L, other, ID)).isTrue();
        var rotating = request(ACTOR, QUESTION, ID);
        String stale = ref(knowledge.lookup(rotating));
        when(connectors.current(ACTOR, ID)).thenReturn(false);
        assertThat(knowledge.permitsReuse(ACTOR, stale, ID)).isFalse();
        when(connectors.current(ACTOR, ID)).thenReturn(true);
        assertThat(knowledge.lookup(rotating)).containsEntry("status", "UNAVAILABLE");
        var expiring = request(ACTOR, QUESTION, ID);
        String ref = ref(knowledge.lookup(expiring));
        clock.addAndGet(Duration.ofMinutes(9).toNanos());
        assertThat(knowledge.permitsReuse(ACTOR, ref, ID)).isTrue();
        clock.addAndGet(Duration.ofMinutes(1).toNanos());
        assertThat(knowledge.permitsReuse(ACTOR, ref, ID)).isFalse();
        assertThat(knowledge.lookup(expiring)).containsEntry("status", "UNAVAILABLE");
        sends(12);
    }

    @Test
    void knownFailuresStayDistinctAndNeitherProviderMessagesNorFailedRequestsAreReplayed() {
        enable();
        var reasons = List.of("EXTERNAL_AUTH_FAILED", "EXTERNAL_RATE_LIMITED", "EXTERNAL_INVALID_RESPONSE",
                "EXTERNAL_RESPONSE_TOO_LARGE", "EXTERNAL_TIMEOUT", "EXTERNAL_DISABLED", "EXTERNAL_UNAVAILABLE");
        var next = reasons.iterator();
        when(connectors.search(anyLong(), anyString(), anyString(), anyInt(), any(), any())).thenAnswer(call -> {
            String code = next.next();
            if (code.equals("EXTERNAL_UNAVAILABLE")) throw new BusinessException(502, "EXTERNAL_TIMEOUT");
            throw new BusinessException(502, code, "HIDDEN");
        });
        for (String reason : reasons) {
            var request = request(ACTOR, QUESTION, ID);
            assertThat(knowledge.lookup(request)).containsEntry("reason", reason).containsEntry("coverage", "UNAVAILABLE");
            assertThat(knowledge.lookup(request).toString()).contains(reason).doesNotContain("HIDDEN");
        }
        sends(reasons.size());
    }

    private void enable() {
        when(connectors.current(anyLong(), eq(ID))).thenReturn(true);
        when(connectors.search(anyLong(), anyString(), anyString(), anyInt(), any(), any())).thenReturn(PAGE);
    }

    private OrchestratorRequest request(long actor, String question, String selection) {
        return request(actor, question, selection, selection == null ? null : List.of("gateway", "502"));
    }

    private OrchestratorRequest request(long actor, String question, String selection, List<String> queryIds) {
        int n = ++sequence;
        var request = new OrchestratorRequest();
        request.setSessionId("session-" + n);
        request.setRun(run(request.getSessionId(), "run-" + n, false));
        request.setUserId(actor);
        request.setToolContext(new AiToolContext(actor, null, request.getSessionId(), new AiToolContext.Global()));
        request.setEnableTools(true);
        request.setSiteInteractive(true);
        request.setRetrievalOnly(true);
        request.setConnectorId(selection);
        request.setUserMessage(question);
        request.setHistory(List.of(new UserMessage("forged history with password=hidden"), new UserMessage(question)));
        var proof = new Proof(actor, request.getSessionId(), "turn-" + n, request.getRun().runId(),
                "digest-" + n, n, question, selection, queryIds);
        when(proofs.require(same(request))).thenReturn(proof);
        return request;
    }

    private static OrchestrationRun run(String session, String id, boolean child) {
        var run = new OrchestrationRun(id, child);
        run.bindSession(session, event -> {});
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        return run;
    }

    private void sends(int count) {
        verify(connectors, times(count)).search(anyLong(), anyString(), anyString(), anyInt(), any(), any());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> first(Map<String, Object> result) {
        return ((List<Map<String, Object>>) result.get("items")).get(0);
    }

    private static String ref(Map<String, Object> result) {
        return (String) first(result).get("blockRef");
    }
}
