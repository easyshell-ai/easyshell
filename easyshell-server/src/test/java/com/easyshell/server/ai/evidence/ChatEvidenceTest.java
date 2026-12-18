package com.easyshell.server.ai.evidence;

import com.easyshell.server.ai.action.BusinessDrafts;
import com.easyshell.server.ai.activity.SiteRecordReader.Host;
import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.assistant.AssistantTools;
import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.ai.context.AiMessageContextRepository.Entry;
import com.easyshell.server.ai.context.AiMessageContextRepository.State;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.knowledge.KnowledgeSearchService;
import com.easyshell.server.ai.knowledge.SessionMaterials;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Available;
import com.easyshell.server.ai.knowledge.external.ConnectorService;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.ContinuationResume;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceScope.HostTarget;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.service.ChatTurnService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ResourceSelection;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatEvidenceTest {
    private static final String EXTERNAL_REF = "external:0123456789abcdef0123456789abcdef.0";
    private static final String SELECTION = "docs_1:7";
    private static final String ACTION_KEY = "chat_scan_test_original_01";
    private static final String ACTION_DIGEST = "247cc1f422b8aca5f353fd58025a1c205b1ffd1777fdc24c12eb7bb851d41916";
    private final AiSessionAccess access = mock(AiSessionAccess.class);
    private final SiteRecords site = mock(SiteRecords.class);
    private final KnowledgeSearchService knowledge = mock(KnowledgeSearchService.class);
    private final SessionMaterials materials = mock(SessionMaterials.class);
    private final ConnectorService connectors = mock(ConnectorService.class);
    private final BusinessDrafts drafts = mock(BusinessDrafts.class);
    private final OrchestratorRequest request = new OrchestratorRequest();
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private AiMessageContextRepository branches;
    private ChatEvidence cards;

    @BeforeEach
    void init() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        branches = new AiMessageContextRepository(db);
        db.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count)
                VALUES('chat',7,'source',0),('fork',8,'branch',0)
                """);
        var messages = mock(AiChatMessageRepository.class);
        when(messages.findAllById(any())).thenAnswer(call -> db.query(
                "SELECT id,session_id,role,content,tool_call_id,tool_name FROM ai_chat_message", (rs, row) -> {
                    var message = new AiChatMessage();
                    message.setId(rs.getLong(1));
                    message.setSessionId(rs.getString(2));
                    message.setRole(rs.getString(3));
                    message.setContent(rs.getString(4));
                    message.setToolCallId(rs.getString(5));
                    message.setToolName(rs.getString(6));
                    return message;
                }));
        var contexts = new AiMessageContextService(null, messages, access, branches, new SessionMutationLease(),
                null, null, manager);
        cards = new ChatEvidence(db, new ObjectMapper(), access, contexts, site, knowledge, materials, connectors, drafts);
        request.setSessionId("chat");
        request.setUserId(7L);
        request.setSiteInteractive(true);
        request.setEnableTools(true);
        request.setRun(new OrchestrationRun("run"));
        new ChatTurnService(db, manager, mock(ApplicationEventPublisher.class))
                .onRunStarted("chat", 7L, "run", null, null, true);
        when(site.read(anyLong(), anyString())).thenAnswer(call ->
                Map.of("ref", call.getArgument(1, String.class), "title", "current", "script", "PRIVATE"));
    }

    @Test
    void onlyANewFinalAssistantAfterAnAskAndSteerCanPublish() {
        request.setResume(new ContinuationResume("continuation", "QUESTION", "call", "askUser",
                "{\"questionId\":\"q\",\"status\":\"ANSWERED\",\"answer\":{\"values\":[],\"text\":\"value\"}}",
                1, 1, List.of(), Map.of(), null, List.of(), null, null));
        var run = request.getRun();
        run.resetSegmentAfterSeal(10L);
        var answer = new AiChatMessage();
        answer.setSessionId("chat");
        answer.setRole("assistant");
        answer.setId(10L);
        cards.bind("chat", "run", 10L, true);
        cards.commit(request, () -> answer);
        verifyNoInteractions(drafts);

        answer.setId(12L);
        cards.commit(request, () -> answer);
        verify(drafts).publish(7L, "chat", "run", 12L);

        var failed = new OrchestrationRun("failed");
        failed.fail();
        var waiting = new OrchestrationRun("waiting");
        waiting.markWaitingInput();
        var cancelled = new OrchestrationRun("cancelled");
        cancelled.cancel();
        for (var incomplete : List.of(failed, waiting, cancelled)) {
            incomplete.resetSegmentAfterSeal(10L);
            request.setRun(incomplete);
            cards.commit(request, () -> answer);
        }
        verifyNoMoreInteractions(drafts);
    }

    @Test
    void workerTraceIncludesTheEntireOfferButDoesNotEnableSiteEvidence() {
        request.setSiteInteractive(false);
        request.setToolContext(new AiToolContext(7L, null, "chat", new AiToolContext.Global()));
        request.getRun().bindSession("chat", ignored -> {});
        var provided = java.util.stream.IntStream.range(0, 300).mapToObj(i -> "mcpLookup_" + i).toList();
        cards.record(request, "TRACE", Map.of("provided", provided, "called", List.of(), "args", "private"));
        cards.record(request, "SITE", current());
        var items = cards.read("chat", null, "run", 7L).items();
        assertThat(items).singleElement().satisfies(card -> {
            assertThat(card.kind()).isEqualTo("TRACE");
            assertThat(card.value().path("provided")).hasSize(300);
            assertThat(card.value().has("args")).isFalse();
        });
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void cancelledChildAndWorkerKeepOnlyTheAdmittedSessionsInferenceTrace(boolean child) {
        var run = new OrchestrationRun("run", child);
        request.setRun(run);
        request.setSiteInteractive(false);
        request.setToolContext(new AiToolContext(7L, null, "chat", new AiToolContext.Global()));
        var assistant = new AssistantTools(site, null, cards, new ObjectMapper(), "UTC");
        run.cancel();
        run.bindSession("fork", ignored -> {});
        assistant.trace(request, 1, List.of("wrongSession"), List.of(), Map.of(), 0, 0);
        run.bindSession("chat", ignored -> {});
        assistant.trace(request, 2, List.of("readFile", "toolCatalog"), List.of("readFile"),
                Map.of("readFile", "selected", "toolCatalog", "core"), 3, 91);
        cards.record(request, "TRACE", Map.of("provided", List.of("unproven")));
        request.setSiteInteractive(true);
        for (String kind : List.of("SITE", "DETAIL", "KNOWLEDGE", "BLOCK")) cards.record(request, kind, current());

        assertThat(cards.read("chat", null, "run", 7L).items()).singleElement().satisfies(card -> {
            assertThat(card.kind()).isEqualTo("TRACE");
            assertThat(card.value().path("iteration").asInt()).isEqualTo(2);
            assertThat(card.value().path("provided").toString()).isEqualTo("[\"readFile\",\"toolCatalog\"]");
            assertThat(card.value().path("called").toString()).isEqualTo("[\"readFile\"]");
            assertThat(card.value().at("/reasons/readFile").asText()).isEqualTo("selected");
            assertThat(card.value().path("elapsedMs").asLong()).isEqualTo(3);
            assertThat(card.value().path("schemaBytes").asInt()).isEqualTo(91);
        });
        assertThat(cards.hasDraft("chat", "run")).isFalse();
    }

    @Test
    void finalCardOrderSurvivesForkAndRevertAndNeverRenumbersRevokedRows() {
        var refs = Set.of("ops:9", "ops:2", "ops:5");
        var labels = Map.of("ops:9", "current", "ops:2", "current", "ops:5", "current");
        when(site.visibleTitles(7L, refs)).thenReturn(labels);
        when(site.visibleTitles(8L, refs)).thenReturn(labels, Map.of("ops:9", "current", "ops:5", "current"));
        recordList("ops:9", "ops:2", "ops:5");
        cards.record(request, "TRACE", Map.of("iteration", 1, "provided", List.of("readSiteRecord"),
                "called", List.of("readSiteRecord"), "args", "PRIVATE"));
        assertThat(cards.read("chat", null, "run", 8L).items()).isEmpty();
        assertThat(cards.read("chat", null, "run", 7L).items()).hasSize(2);
        assertThat(cards.previousRef(request, 2)).isNull();
        tx.executeWithoutResult(status -> {
            commit(10);
            status.setRollbackOnly();
        });
        assertThat(cards.hasDraft("chat", "run")).isTrue();
        tx.executeWithoutResult(status -> commit(10));
        assertThat(db.queryForObject("SELECT COUNT(turn_id) FROM ai_chat_evidence_ref", Integer.class)).isEqualTo(2);
        assertThat(db.queryForList("SELECT card_json FROM ai_chat_evidence_ref", String.class).toString())
                .doesNotContain("PRIVATE", "cursor", "title");
        var branch = new State("fork", 0, null, "chat", 10L, "THROUGH");
        branches.initialize(branch, List.of(new Entry("chat", 10)), 8, "FORK");
        request.setSessionId("fork");
        request.setUserId(8L);
        var visible = cards.read("fork", 10L, null, 8L);
        assertThat(visible.items()).extracting(ChatEvidence.Card::kind).containsExactly("SITE", "TRACE");
        assertThat(visible.items().get(0).value().at("/items/1/ref").asText()).isEqualTo("ops:2");
        assertThat(visible.items().get(0).value().at("/items/1/title").asText()).isEqualTo("current");
        assertThat(visible.toString()).doesNotContain("PRIVATE");
        assertThat(cards.lastAnswerHasList(request)).isTrue();
        assertThat(cards.previousRef(request, 2)).isEqualTo("ops:2");
        assertThat(cards.previousRef(request, 2, true)).isNull();
        verify(access, atLeastOnce()).requireReadable("chat", 8L);
        when(site.read(8L, "ops:2")).thenThrow(new BusinessException(404, "gone"));
        var partial = cards.read("fork", 10L, null, 8L).items().get(0).value();
        verify(site, times(2)).visibleTitles(8L, refs);
        assertThat(partial.has("counts")).isFalse();
        assertThat(partial.path("coverage").asText()).isEqualTo("PARTIAL");
        assertThat(partial.at("/items/1").isEmpty()).isTrue();
        assertThat(cards.previousRef(request, 2)).isNull();
        assertThat(cards.previousRef(request, 3)).isEqualTo("ops:5");
        branches.advance(branch, List.of(), 0L, 8, "REVERT");
        assertThat(cards.lastAnswerHasList(request)).isFalse();
        assertThat(cards.previousRef(request, 2)).isNull();
        assertThatThrownBy(() -> cards.read("fork", 10L, null, 8L)).isInstanceOf(BusinessException.class);
        assertThat(cards.read("fork", null, "run", 8L).items()).isEmpty();
    }

    @Test
    void oneLookupForFiftySlotsAndRepeatedDetailsWithNoContinuationReplay() {
        var refs = IntStream.rangeClosed(1, 50).mapToObj(id -> "ops:" + id).toList();
        recordList(refs.toArray(String[]::new));
        cards.record(request, "DETAIL", Map.of("ref", "ops:2", "status", "FIRING"));
        cards.record(request, "DETAIL", Map.of("ref", "ops:2~expired", "status", "RECOVERED"));
        when(site.visibleTitles(7L, Set.copyOf(refs))).thenReturn(refs.stream()
                .collect(Collectors.toMap(ref -> ref, ref -> "display " + ref)));
        var result = cards.read("chat", null, "run", 7L).items();
        assertThat(result.get(0).value().at("/items/49/title").asText()).isEqualTo("display ops:50");
        assertThat(result.get(0).value().has("counts")).isTrue();
        assertThat(result.get(1).value().path("title").asText()).isEqualTo("display ops:2");
        assertThat(result.get(1).value().path("status").asText()).isEqualTo("FIRING");
        assertThat(result.get(2).value().isEmpty()).isTrue();
        verify(site).visibleTitles(7L, Set.copyOf(refs));
        verifyNoMoreInteractions(site);
    }

    @Test
    void regeneratedAnswerReplacesOldOrdinalsAndMultipleGroupsAreAmbiguous() {
        recordList("ops:1", "ops:2");
        commit(1);
        var state = new State("chat", 0, null, null, null, null);
        branches.initialize(state, List.of(new Entry("chat", 1)), 7, "INITIAL");
        assertThat(cards.previousRef(request, 2)).isEqualTo("ops:2");
        request.setRun(new OrchestrationRun("replacement"));
        recordList("ops:3", "ops:4");
        recordList("ops:5", "ops:6");
        commit(2);
        branches.advance(state, List.of(new Entry("chat", 2)), null, 7, "APPEND");
        assertThat(cards.previousRef(request, 2)).isNull();
        assertThat(cards.previousRef(request, 3)).isNull();
        assertThat(cards.read("chat", null, "run", 7L).items()).isEmpty();
        assertThatThrownBy(() -> cards.read("chat", 2L, "replacement", 7L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> cards.read("chat", null, null, 7L)).isInstanceOf(BusinessException.class);
    }

    @Test
    void currentSearchKeepsItsExactScopeAndNonOpsOrdinalsAfterVisibilityChanges() {
        var query = current();
        query.putAll(Map.of("host", "ag-east", "generation", 5, "planId", 8, "probeId", 21,
                "operatorFilter", "SPECIFIC", "operatorId", 19, "statusFilter", "HEALTHY",
                "counts", Map.of("total", 2), "nextCursor", "PRIVATE",
                "items", List.of(Map.of("ref", "monitor_probe:21", "title", "PRIVATE"),
                        Map.of("ref", "monitor_probe:22", "status", "HEALTHY"))));
        cards.record(request, "SITE", query);
        cards.record(request, "DETAIL", Map.of("ref", "job:job-9.2", "title", "PRIVATE"));
        commit(1);
        branches.initialize(new State("chat", 0, null, null, null, null), List.of(new Entry("chat", 1)), 7, "INITIAL");
        request.setViewerZone("Asia/Shanghai");
        assertThat(cards.previousQuery(request)).isEqualTo(new ChatEvidence.PriorQuery("MONITOR_PROBE",
                "CURRENT", null, "UTC", "ag-east", 5L, 8L, 21L, "HEALTHY", "SPECIFIC", 19L));
        var refs = Set.of("monitor_probe:21", "monitor_probe:22", "job:job-9.2");
        when(site.visibleTitles(7L, refs)).thenReturn(
                Map.of("monitor_probe:21", "one", "monitor_probe:22", "two", "job:job-9.2", "job"),
                Map.of("monitor_probe:22", "renamed"));
        var visible = cards.read("chat", 1L, null, 7L).items();
        assertThat(visible.get(0).value().at("/counts/total").asInt()).isEqualTo(2);
        assertThat(visible.get(0).value().path("periodKind").asText()).isEqualTo("CURRENT");
        assertThat(visible.get(1).value().path("title").asText()).isEqualTo("job");
        assertThat(visible.toString()).doesNotContain("PRIVATE", "\"from\"", "toExclusive");
        assertThat(cards.previousRef(request, 1)).isEqualTo("monitor_probe:21");
        when(site.read(7L, "monitor_probe:21")).thenThrow(new BusinessException(403, "restricted"));
        var hidden = cards.read("chat", null, "run", 7L).items();
        var page = hidden.get(0).value();
        assertThat(page.path("coverage").asText()).isEqualTo("PARTIAL");
        assertThat(page.has("counts")).isFalse();
        assertThat(page.has("hasMore")).isFalse();
        assertThat(page.at("/items/0").isEmpty()).isTrue();
        assertThat(page.at("/items/1/title").asText()).isEqualTo("renamed");
        assertThat(hidden.get(1).value().isEmpty()).isTrue();
        assertThat(cards.previousRef(request, 1)).isNull();
        assertThat(cards.previousRef(request, 2)).isEqualTo("monitor_probe:22");
        verify(site, times(2)).visibleTitles(7L, refs);
    }

    @Test
    void unavailableMeasurementStillNeedsAReadableMetricRecord() {
        var metric = new LinkedHashMap<String, Object>(Map.of("domain", "MONITOR_METRIC", "ref", "monitor_metric:121",
                "coverage", "PARTIAL", "status", "UNAVAILABLE", "probeVersion", 3, "generation", 4,
                "missing", Map.of("value", "NUMERIC_METRIC_UNAVAILABLE"), "title", "PRIVATE"));
        cards.record(request, "DETAIL", metric);
        metric.put("ref", "monitor_metric:122");
        cards.record(request, "DETAIL", metric);
        for (var change : List.of(Map.of("coverage", "UNAVAILABLE"), Map.of("status", "RESTRICTED"),
                Map.of("domain", "MONITOR_PROBE"), Map.of("ref", "ops:121"), Map.of("ref", "monitor_metric:0"),
                Map.of("ref", "monitor_metric:broken"))) {
            var invalid = new LinkedHashMap<>(metric);
            invalid.put("ref", "monitor_metric:123");
            invalid.putAll(change);
            cards.record(request, "DETAIL", invalid);
        }
        commit(1);
        branches.initialize(new State("chat", 0, null, null, null, null), List.of(new Entry("chat", 1)), 7, "INITIAL");
        var refs = Set.of("monitor_metric:121", "monitor_metric:122");
        when(site.visibleTitles(8L, refs)).thenReturn(Map.of("monitor_metric:121", "Metric #121"));
        var result = cards.read("chat", 1L, null, 8L).items();
        var visible = result.get(0).value();
        assertThat(visible.path("ref").textValue()).isEqualTo("monitor_metric:121");
        assertThat(visible.path("title").textValue()).isEqualTo("Metric #121");
        assertThat(visible.path("domain").textValue()).isEqualTo("MONITOR_METRIC");
        assertThat(visible.path("coverage").textValue()).isEqualTo("PARTIAL");
        assertThat(visible.path("status").textValue()).isEqualTo("UNAVAILABLE");
        assertThat(visible.path("probeVersion").intValue()).isEqualTo(3);
        assertThat(result.get(1).value().isEmpty()).isTrue();
        assertThat(result.subList(2, result.size())).allSatisfy(card -> assertThat(card.value().has("ref")).isFalse());
        assertThat(result.toString()).doesNotContain("PRIVATE");
        verify(site).visibleTitles(8L, refs);
        verifyNoMoreInteractions(site);
    }

    @Test
    void ambiguousOpsHostsAreDisplayChoicesOnlyEvenWithBoundTargetsAndInjectedSearchResults() throws Exception {
        var scope = new ResourceScope("agent", ResourceType.HOST, "selected", 7, 7L, null,
                List.of(new HostTarget("selected", 7)));
        request.setToolContext(new AiToolContext(7L, null, "chat", new AiToolContext.Resource(scope)));
        var choices = IntStream.rangeClosed(1, 10).mapToObj(i -> new Host("ag-" + i, (long) i)).toList();
        var query = calendar();
        query.putAll(Map.of("coverage", "PARTIAL", "missing", Map.of("total", "AMBIGUOUS_HOST"),
                "hostCandidates", choices, "host", "unresolved", "generation", 5, "counts", Map.of("total", 1),
                "items", List.of(Map.of("ref", "ops:1")), "nextCursor", "PRIVATE",
                "operationTargets", List.of(new HostTarget("forged", 8)), "operationTargetCount", 1));
        cards.record(request, "SITE", query);
        commit(1);
        branches.initialize(new State("chat", 0, null, null, null, null), List.of(new Entry("chat", 1)), 7, "INITIAL");
        var json = new ObjectMapper();
        var expected = json.readTree(json.writeValueAsBytes(choices));
        var snapshot = json.readTree(db.queryForObject("SELECT card_json FROM ai_chat_evidence_ref", String.class));
        var visible = cards.read("chat", 1L, null, 8L).items().get(0).value();
        db.update("UPDATE ai_chat_evidence_ref SET card_json=?", json.writeValueAsString(query));
        var historical = cards.read("chat", null, "run", 7L).items().get(0).value();
        for (var page : List.of(snapshot, visible, historical)) {
            assertThat(page.path("hostCandidates")).isEqualTo(expected);
            assertThat(page.at("/missing/total").textValue()).isEqualTo("AMBIGUOUS_HOST");
            assertThat(page.path("items").isArray()).isTrue();
            assertThat(page.path("items").isEmpty()).isTrue();
            assertThat(page.toString()).doesNotContain("unresolved", "operationTarget", "counts", "hasMore",
                    "periodKind", "operatorFilter", "ops:1", "PRIVATE");
        }
        assertThat(cards.previousQuery(request)).isNull();
        assertThat(cards.previousRef(request, 1)).isNull();
        verifyNoInteractions(site);
    }

    @Test
    void malformedOrOutOfContextCandidatesCannotBecomeChoicesOnSnapshotOrReplay() {
        var json = new ObjectMapper();
        var first = new Host("h1", 1L);
        var query = calendar();
        query.put("coverage", "PARTIAL");
        query.put("missing", Map.of("total", "AMBIGUOUS_HOST"));
        query.put("hostCandidates", List.of(first, new Host("h2", 2L)));
        var changes = new ArrayList<Map<String, Object>>();
        for (Object invalid : List.of(new Host("h1", 2L), new Host("h2", null), new Host("h2", 0L),
                new Host("h2", Long.MAX_VALUE), new Host("token-host", 2L), new Host("bad/host", 2L),
                Map.of("id", "h2", "generation", "2"), Map.of("id", "h2", "generation", 1.5),
                Map.of("id", "h2", "generation", 2, "name", "PRIVATE"), Map.of("hostId", "h2", "generation", 2))) {
            changes.add(Map.of("hostCandidates", List.of(first, invalid)));
        }
        changes.addAll(List.<Map<String, Object>>of(Map.of("domain", "SECURITY_SCAN"), Map.of("coverage", "COMPLETE"),
                Map.of("status", "RESTRICTED"), Map.of("scope", "RESOURCE"),
                Map.of("missing", Map.of("host", "AMBIGUOUS_HOST")), Map.of("missing", Map.of("total", "QUERY_TIMEOUT")),
                Map.of("hostCandidates", first), Map.of("hostCandidates", List.of(first)),
                Map.of("hostCandidates", IntStream.rangeClosed(1, 11).mapToObj(i -> new Host("h" + i, 1L)).toList())));
        for (var change : changes) {
            var invalid = new LinkedHashMap<>(query);
            invalid.putAll(change);
            var data = json.valueToTree(invalid);
            assertThat(EvidenceProjection.snapshot(data, "SITE", request).has("hostCandidates")).as("%s", change).isFalse();
            assertThat(EvidenceProjection.stored(data, "SITE", true).has("hostCandidates")).as("%s", change).isFalse();
        }
    }

    @Test
    void crossHostCardsShowOnlyTheSubmittedSelectionBesideTheQueryAndRecordFocus() throws Exception {
        var parent = new ResourceScope("PRIVATE-agent", ResourceType.CLUSTER, "PRIVATE-cluster", 0, 7L, "PRIVATE-ip",
                List.of(new HostTarget("ag-a", 3), new HostTarget("ag-b", 5), new HostTarget("ag-c", 7),
                        new HostTarget("ag-d", 11), new HostTarget("ag-0-unselected", 13)), 23);
        var selected = ResourceSelection.select(parent, List.of("ag-b", "ag-d", "ag-c", "ag-a"));
        request.setToolContext(new AiToolContext(7L, "PRIVATE-ip", "chat", new AiToolContext.Selected(selected)));
        var query = current();
        query.putAll(Map.of("domain", "HOST", "host", "query-host", "generation", 17, "statusFilter", "ONLINE",
                "coverage", "PARTIAL", "missing", Map.of("lastHeartbeatAt", "NOT_RECORDED"),
                "counts", Map.of("total", 1), "items", List.of(Map.of("ref", "host:query-host"))));
        var forged = List.of(Map.of("hostId", "PRIVATE-forged", "generation", 33));
        query.put("operationTargets", forged);
        query.put("operationTargetCount", 1);
        cards.record(request, "SITE", query);
        cards.record(request, "DETAIL", Map.of("ref", "job:1", "hostId", "detail-host", "generation", 19,
                "operationTargets", forged, "operationTargetCount", 1, "grant", "PRIVATE"));
        commit(10);
        branches.initialize(new State("chat", 0, null, null, null, null), List.of(new Entry("chat", 10)), 7, "INITIAL");
        var stored = db.queryForList("SELECT card_json FROM ai_chat_evidence_ref", String.class);
        assertThat(stored.toString()).doesNotContain("PRIVATE", "unselected", "ag-d", "grant", "membershipRevision");

        request.setToolContext(new AiToolContext(7L, null, "chat", new AiToolContext.Global()));
        assertThat(cards.previousQuery(request)).isEqualTo(new ChatEvidence.PriorQuery("HOST", "CURRENT", null,
                "UTC", "query-host", 17L, null, null, "ONLINE", "ALL", null));
        var refs = Set.of("host:query-host", "job:1");
        when(site.visibleTitles(8L, refs)).thenReturn(Map.of("host:query-host", "current", "job:1", "job"), Map.of());
        var result = cards.read("chat", 10L, null, 8L).items();
        var preview = new ObjectMapper().readTree("""
                [{"hostId":"ag-a","generation":3},{"hostId":"ag-b","generation":5},{"hostId":"ag-c","generation":7}]
                """);
        assertThat(result).hasSize(2).allSatisfy(card -> {
            assertThat(card.value().path("operationTargets")).isEqualTo(preview);
            assertThat(card.value().path("operationTargetCount").intValue()).isEqualTo(4);
        });
        var page = result.get(0).value();
        assertThat(page.path("host").textValue()).isEqualTo("query-host");
        assertThat(page.path("generation").longValue()).isEqualTo(17);
        assertThat(page.path("periodKind").textValue()).isEqualTo("CURRENT");
        assertThat(page.path("statusFilter").textValue()).isEqualTo("ONLINE");
        assertThat(page.at("/missing/lastHeartbeatAt").textValue()).isEqualTo("NOT_RECORDED");
        assertThat(page.at("/counts/total").intValue()).isOne();
        assertThat(result.get(1).value().path("hostId").textValue()).isEqualTo("detail-host");
        assertThat(result.get(1).value().path("generation").longValue()).isEqualTo(19);
        var revoked = cards.read("chat", null, "run", 8L).items();
        assertThat(revoked.get(0).value().at("/items/0").isEmpty()).isTrue();
        assertThat(revoked.get(1).value().isEmpty()).isTrue();
        assertThat(revoked.toString()).doesNotContain("counts", "operationTarget", "detail-host");
        verify(site, times(2)).visibleTitles(8L, refs);
        verifyNoMoreInteractions(site);
    }

    @Test
    void operationLabelsNeverComeFromToolOutputRequestIdsOrAnotherContext() {
        var query = current();
        query.put("operationTargets", List.of(Map.of("hostId", "forged", "generation", 7)));
        query.put("operationTargetCount", 1);
        request.setTargetAgentIds(List.of("forged"));
        cards.record(request, "SITE", query);
        request.setToolContext(new AiToolContext(7L, null, "chat", new AiToolContext.Global()));
        cards.record(request, "SITE", query);
        var scope = new AiToolContext.Resource(new ResourceScope("agent", ResourceType.HOST, "original",
                3, 7L, null, List.of(new HostTarget("original", 3))));
        request.setToolContext(new AiToolContext(7L, null, "other", scope));
        cards.record(request, "SITE", query);
        request.setToolContext(new AiToolContext(7L, null, "chat", scope));
        request.setUserId(8L);
        cards.record(request, "SITE", query);
        request.setUserId(7L);
        cards.record(request, "TRACE", Map.of("provided", List.of(), "called", List.of()));
        assertThat(db.queryForList("SELECT card_json FROM ai_chat_evidence_ref", String.class)).hasSize(5)
                .allSatisfy(row -> assertThat(row).doesNotContain("forged", "original", "operationTarget"));

        cards.record(request, "SITE", query);
        commit(1);
        branches.initialize(new State("chat", 0, null, null, null, null), List.of(new Entry("chat", 1)), 7, "INITIAL");
        var last = cards.read("chat", 1L, null, 7L).items().get(5).value();
        assertThat(last.at("/operationTargets/0/hostId").textValue()).isEqualTo("original");
        assertThat(last.path("operationTargetCount").intValue()).isOne();
        assertThat(cards.previousQuery(request)).isEqualTo(new ChatEvidence.PriorQuery("MONITOR_PROBE",
                "CURRENT", null, "UTC", "*", null, null, null, null, "ALL", null));
    }

    @Test
    void invalidOrSensitiveTargetMetadataIsDroppedAsAUnitOnWriteAndHistoricalRead() {
        var mapper = new ObjectMapper();
        for (var unsafe : List.of("password-host", "sk-" + "a".repeat(24), "a/b", "x".repeat(65))) {
            var scope = new ResourceScope("agent", ResourceType.HOST, unsafe, 1, 7L, null, List.of(new HostTarget(unsafe, 1)));
            request.setToolContext(new AiToolContext(7L, null, "chat", new AiToolContext.Resource(scope)));
            cards.record(request, "DETAIL", Map.of("ref", "job:9", "hostId", unsafe));
        }
        assertThat(db.queryForList("SELECT card_json FROM ai_chat_evidence_ref", String.class)).hasSize(4)
                .allSatisfy(row -> assertThat(row).isEqualTo("{\"ref\":\"job:9\"}"));
        var valid = Map.of("hostId", "h1", "generation", 2);
        for (Object bad : List.of(Map.of("hostId", "token-host", "generation", 2),
                Map.of("hostId", "h2", "generation", 0), Map.of("hostId", "h2", "generation", "2"),
                Map.of("hostId", "h2", "generation", 9_007_199_254_740_992L),
                Map.of("hostId", "h2", "generation", 1.5), Map.of("hostId", "h2", "generation", 3, "grant", "PRIVATE"),
                Map.of("hostId", "h2"), Map.of("hostId", "h1", "generation", 9), "text")) {
            var row = mapper.valueToTree(Map.of("ref", "job:9", "hostId", "api-key",
                    "operationTargets", List.of(valid, bad), "operationTargetCount", 2));
            assertThat(EvidenceProjection.stored(row, "DETAIL", true).toString()).isEqualTo("{\"ref\":\"job:9\"}");
        }
        for (Object bad : List.of(0, -1, 2, "1", 1.5, Long.MAX_VALUE)) {
            var row = current();
            row.put("operationTargets", List.of(valid));
            row.put("operationTargetCount", bad);
            var card = EvidenceProjection.stored(mapper.valueToTree(row), "SITE", false);
            assertThat(card.toString()).doesNotContain("operationTarget");
            assertThat(card.path("periodKind").textValue()).isEqualTo("CURRENT");
        }
        var oversized = IntStream.rangeClosed(1, 4).mapToObj(i -> Map.of("hostId", "h" + i, "generation", i)).toList();
        var row = mapper.valueToTree(Map.of("ref", "job:9", "operationTargets", oversized, "operationTargetCount", 4));
        assertThat(EvidenceProjection.stored(row, "DETAIL", false).toString()).doesNotContain("operationTarget");
    }

    @Test
    void partialQueriesNeedProvenSiteScopeAndResolvedFiltersToContinue() throws Exception {
        var query = calendar();
        query.putAll(Map.of("coverage", "PARTIAL", "missing", Map.of("verifiedIncidentsInPeriod", "NOT_RECORDED"),
                "planId", 7, "probeId", 4, "host", "ag1", "generation", 3, "operatorFilter", "SPECIFIC",
                "operatorId", 9, "statusFilter", "RECOVERED"));
        cards.record(request, "SITE", query);
        commit(1);
        branches.initialize(new State("chat", 0, null, null, null, null), List.of(new Entry("chat", 1)), 7, "INITIAL");
        assertThat(cards.previousQuery(request)).isEqualTo(new ChatEvidence.PriorQuery("OPS_INCIDENT",
                "ACTIVITY_IN_PERIOD", "2026-03-08", "America/New_York", "ag1", 3L, 7L, 4L, "RECOVERED", "SPECIFIC", 9L));
        var mapper = new ObjectMapper();
        for (String missing : List.of("scope", "operatorFilter", "operatorId", "periodKind", "host", "missing")) {
            var invalid = new LinkedHashMap<>(query);
            invalid.remove(missing);
            db.update("UPDATE ai_chat_evidence_ref SET card_json=?", mapper.writeValueAsString(invalid));
            assertThat(cards.previousQuery(request)).as(missing).isNull();
        }
        var unscoped = current();
        unscoped.remove("scope");
        db.update("UPDATE ai_chat_evidence_ref SET card_json=?", mapper.writeValueAsString(unscoped));
        assertThat(cards.previousQuery(request)).isNull();
        for (String reason : List.of("HOST_NOT_RESOLVED", "AMBIGUOUS_HOST", "QUERY_TIMEOUT")) {
            var unresolved = current();
            unresolved.putAll(Map.of("coverage", "PARTIAL", "missing", Map.of("total", reason),
                    "counts", Map.of("total", 12), "hasMore", true));
            db.update("UPDATE ai_chat_evidence_ref SET card_json=?", mapper.writeValueAsString(unresolved));
            assertThat(cards.previousQuery(request)).as(reason).isNull();
            assertThat(cards.read("chat", 1L, null, 7L).items().get(0).value().toString())
                    .contains(reason).doesNotContain("counts", "hasMore");
        }
        db.update("UPDATE ai_chat_evidence_ref SET card_json=?", """
                {"coverage":"UNAVAILABLE","status":"RESTRICTED","counts":{"started":8},"hasMore":true}
                """);
        assertThat(cards.read("chat", 1L, null, 7L).items().get(0).value().toString())
                .contains("RESTRICTED").doesNotContain("counts", "hasMore");
    }

    @Test
    void invalidCurrentWindowsAndOldOrMalformedCriteriaNeverWidenThePreviousSearch() throws Exception {
        var query = current();
        query.put("operatorFilter", "ME");
        query.put("items", List.of(Map.of("ref", "monitor_probe:12")));
        cards.record(request, "SITE", query);
        commit(1);
        var state = new State("chat", 0, null, null, null, null);
        branches.initialize(state, List.of(new Entry("chat", 1)), 7, "INITIAL");
        assertThat(cards.previousQuery(request)).isEqualTo(new ChatEvidence.PriorQuery("MONITOR_PROBE",
                "CURRENT", null, "UTC", "*", null, null, null, null, "ME", null));
        assertThat(cards.previousRef(request, 1, true)).isEqualTo("monitor_probe:12");
        request.setUserId(8L);
        assertThat(cards.previousQuery(request)).isNull();
        assertThat(cards.previousRef(request, 1, true)).isNull();
        request.setUserId(7L);

        query.put("from", "PRIVATE");
        cards.record(request, "SITE", query);
        commit(2);
        branches.advance(state, List.of(new Entry("chat", 1), new Entry("chat", 2)), null, 7, "APPEND");
        assertThat(cards.previousQuery(request)).isNull();
        assertThat(db.queryForObject("SELECT card_json FROM ai_chat_evidence_ref WHERE message_id=2", String.class))
                .doesNotContain("PRIVATE");
        var json = new ObjectMapper();
        for (var change : List.<Map<String, Object>>of(
                Map.of("basis", "STARTED_IN_PERIOD"), Map.of("periodKind", "YESTERDAY"),
                Map.of("from", "2026-02-20T00:00:00Z"), Map.of("toExclusive", "2026-02-21T00:00:00Z"),
                Map.of("zone", "Missing/Zone"), Map.of("asOf", "2026-02-29T05:00:00Z"), Map.of("operatorFilter", "SELF"),
                Map.of("generation", 1), Map.of("operatorId", 2), Map.of("planId", "7"),
                Map.of("probeId", -1), Map.of("statusFilter", "not a code"), Map.of("host", "bad/host"),
                Map.of("groupBy", "UNKNOWN"), Map.of("status", "OLD_FILTER"))) {
            var stored = current();
            stored.putAll(change);
            db.update("UPDATE ai_chat_evidence_ref SET card_json=? WHERE message_id=2", json.writeValueAsString(stored));
            assertThat(cards.previousQuery(request)).as("stored criteria %s", change).isNull();
        }
        var old = current();
        old.remove("periodKind");
        for (var broken : List.of(json.writeValueAsString(old), "{", "[]", "null")) {
            db.update("UPDATE ai_chat_evidence_ref SET card_json=? WHERE message_id=2", broken);
            assertThat(cards.previousQuery(request)).isNull();
        }
    }

    private static Map<String, Object> current() {
        return new LinkedHashMap<>(Map.of("scope", "SITE", "domain", "MONITOR_PROBE", "basis", "CURRENT", "periodKind", "CURRENT",
                "zone", "UTC", "operatorFilter", "ALL", "coverage", "COMPLETE", "asOf", "2026-03-11T08:30:00Z"));
    }

    @Test
    void repeatedSearchKeepsTheFrozenDstDayAndAllFiltersWithoutDuplicatingOrdinalChoices() {
        var query = calendar();
        query.putAll(Map.of("host", "h1", "generation", 3, "planId", 41, "probeId", 92,
                "statusFilter", "RECOVERED", "operatorFilter", "SPECIFIC", "operatorId", 12,
                "nextCursor", "PRIVATE", "items", List.of(Map.of("ref", "ops:9"), Map.of("ref", "ops:4"))));
        cards.record(request, "SITE", query);
        query.put("queryRef", "another");
        cards.record(request, "SITE", query);
        commit(10);
        var branch = new State("fork", 0, null, "chat", 10L, "THROUGH");
        branches.initialize(branch, List.of(new Entry("chat", 10)), 8, "FORK");
        request.setSessionId("fork");
        request.setUserId(8L);
        request.setViewerZone("Asia/Shanghai");
        assertThat(cards.previousQuery(request)).isEqualTo(new ChatEvidence.PriorQuery("OPS_INCIDENT",
                "ACTIVITY_IN_PERIOD", "2026-03-08", "America/New_York", "h1", 3L, 41L, 92L,
                "RECOVERED", "SPECIFIC", 12L));
        assertThat(cards.previousRef(request, 2)).isEqualTo("ops:4");
        verify(site).read(8L, "ops:4");
        verify(access, times(2)).requireReadable("fork", 8L);
        verify(access, times(2)).requireReadableSources(List.of("chat"), 8L);
        when(site.visibleTitles(8L, Set.of("ops:9", "ops:4"))).thenReturn(Map.of("ops:9", "a", "ops:4", "b"));
        var display = cards.read("fork", 10L, null, 8L);
        assertThat(display.items()).hasSize(2).allSatisfy(card -> {
            assertThat(card.value().findValuesAsText("ref")).containsExactly("ops:9", "ops:4");
            assertThat(card.value().has("status")).isFalse();
            assertThat(card.value().get("statusFilter").asText()).isEqualTo("RECOVERED");
        });
        assertThat(display.toString()).doesNotContain("PRIVATE");
        branches.advance(branch, List.of(), 0L, 8, "REVERT");
        assertThat(cards.previousQuery(request)).isNull();
    }

    @Test
    void wholeSiteRangePreservesMeAndCannotBeReboundToAnotherActor() {
        var query = calendar();
        query.put("periodKind", "RANGE");
        query.put("toExclusive", "2026-03-11T04:00:00Z");
        query.put("operatorFilter", "ME");
        cards.record(request, "SITE", query);
        commit(1);
        branches.initialize(new State("chat", 0, null, null, null, null), List.of(new Entry("chat", 1)), 7, "INITIAL");
        assertThat(cards.previousQuery(request)).isEqualTo(new ChatEvidence.PriorQuery("OPS_INCIDENT",
                "ACTIVITY_IN_PERIOD", "2026-03-08..2026-03-11", "America/New_York", "*", null,
                null, null, null, "ME", null));
        request.setUserId(8L);
        assertThat(cards.previousQuery(request)).isNull();
        request.setUserId(7L);
        request.setEnableTools(false);
        assertThat(cards.previousQuery(request)).isNull();
        request.setEnableTools(true);
        request.setRun(new OrchestrationRun("child", true));
        assertThat(cards.previousQuery(request)).isNull();
        request.setRun(new OrchestrationRun("next"));
        when(access.requireReadable("chat", 7L)).thenThrow(new BusinessException(403, "disabled"));
        assertThatThrownBy(() -> cards.previousQuery(request)).isInstanceOf(BusinessException.class);
    }

    @Test
    void newerAmbiguousIncompleteOrRollingSearchNeverFallsBackToAnOlderOrWiderQuery() {
        cards.record(request, "SITE", calendar());
        commit(1);
        var state = new State("chat", 0, null, null, null, null);
        branches.initialize(state, List.of(new Entry("chat", 1)), 7, "INITIAL");
        assertThat(cards.previousQuery(request).period()).isEqualTo("2026-03-08");
        int id = 1;
        for (var change : List.<Map<String, Object>>of(
                Map.of("periodKind", "LAST_24_HOURS", "zone", "UTC", "from", "2026-03-08T00:00:00Z",
                        "toExclusive", "2026-03-09T00:00:00Z"),
                Map.of("basis", "CURRENT", "periodKind", "CURRENT"), Map.of("basis", "OLD_BASIS"),
                Map.of("periodKind", "CURRENT"), Map.of("from", "2026-02-29T05:00:00Z"),
                Map.of("asOf", "2026-03-07T12:00:00Z"), Map.of("toExclusive", "2026-03-08T05:00:00Z"),
                Map.of("periodKind", "RANGE", "toExclusive", "2026-04-09T04:00:00Z"),
                Map.of("from", "2026-03-08T05:00:01Z"), Map.of("coverage", "PARTIAL"),
                Map.of("operatorFilter", "SPECIFIC"), Map.of("host", "PRIVATE/host"),
                Map.of("planId", "PRIVATE"), Map.of("generation", 3), Map.of("zone", "Not/AZone"))) {
            var query = calendar();
            query.putAll(change);
            cards.record(request, "SITE", query);
            commit(++id);
            state = branches.advance(state, List.of(new Entry("chat", 1), new Entry("chat", id)), null, 7, "APPEND");
            assertThat(cards.previousQuery(request)).as("invalid criteria %s", change).isNull();
        }
        var query = calendar();
        cards.record(request, "SITE", query);
        query.put("probeId", 42);
        cards.record(request, "SITE", query);
        commit(++id);
        state = branches.advance(state, List.of(new Entry("chat", 1), new Entry("chat", id)), null, 7, "APPEND");
        assertThat(cards.previousQuery(request)).isNull();
        cards.record(request, "SITE", calendar());
        request.getRun().fail();
        commit(++id);
        branches.advance(state, List.of(new Entry("chat", 1), new Entry("chat", id)), null, 7, "APPEND");
        assertThat(cards.previousQuery(request)).isNull();
        assertThat(db.queryForList("SELECT card_json FROM ai_chat_evidence_ref", String.class).toString())
                .doesNotContain("PRIVATE");
    }

    private static Map<String, Object> calendar() {
        return new LinkedHashMap<>(Map.of("scope", "SITE", "domain", "OPS_INCIDENT", "basis", "ACTIVITY_IN_PERIOD",
                "zone", "America/New_York", "periodKind", "YESTERDAY", "from", "2026-03-08T05:00:00Z",
                "toExclusive", "2026-03-09T04:00:00Z", "operatorFilter", "ALL", "coverage", "COMPLETE"));
    }

    @Test
    void sessionMaterialRequiresALiveReferenceInTheViewingChat() {
        var block = Map.of("blockRef", "project:ref", "revision", "42", "title", "Note", "content", "PRIVATE");
        cards.record(request, "BLOCK", block);
        cards.record(request, "KNOWLEDGE", Map.of("items", List.of(block, block)));
        commit(1);
        branches.initialize(new State("chat", 0, null, null, null, null), List.of(new Entry("chat", 1)), 7, "INITIAL");
        branches.initialize(new State("fork", 0, null, "chat", 1L, "THROUGH"), List.of(new Entry("chat", 1)), 8, "FORK");
        when(materials.read(7L, "chat", "project:ref", "CURRENT", null))
                .thenReturn(Map.copyOf(block)).thenThrow(new BusinessException(404, "withdrawn"));
        when(materials.read(8L, "fork", "project:ref", "CURRENT", null)).thenThrow(new BusinessException(403, "denied"));
        var visible = cards.read("chat", 1L, null, 7L).items();
        var available = visible.get(0).value();
        assertThat(available.path("sessionId").textValue()).isEqualTo("chat");
        assertThat(available.toString()).contains("Note").doesNotContain("PRIVATE");
        assertThat(visible.get(1).value().at("/items/0")).isEqualTo(available);
        assertThat(visible.get(1).value().at("/items/1")).isEqualTo(available);
        for (var hidden : List.of(cards.read("fork", 1L, null, 8L), cards.read("chat", null, "run", 7L))) {
            assertThat(hidden.items().get(0).value().isEmpty()).isTrue();
            assertThat(hidden.items().get(1).value().path("coverage").textValue()).isEqualTo("UNAVAILABLE");
            assertThat(hidden.toString()).doesNotContain("Note", "project:ref", "sessionId");
        }
        verify(materials, times(2)).read(7L, "chat", "project:ref", "CURRENT", null);
        verify(materials).read(8L, "fork", "project:ref", "CURRENT", null);
        verifyNoMoreInteractions(materials);
        verifyNoInteractions(knowledge);
    }

    @Test
    void repeatedProofsShareOneLookupPerScopeAndRecheckBothGrantsAndDenialsOnTheNextRead() {
        var first = Map.of("blockRef", "local:ref", "baseId", "first", "revision", "42");
        var second = Map.of("blockRef", "local:ref", "baseId", "second", "revision", "42");
        cards.record(request, "BLOCK", first);
        cards.record(request, "KNOWLEDGE", Map.of("items", List.of(first, second, first, second,
                Map.of("blockRef", "local:ref", "baseId", "first"))));
        when(knowledge.read(7L, "local:ref", "first", "CURRENT", null, null))
                .thenReturn(Map.of("blockRef", "local:ref", "revision", "42", "title", "Original"))
                .thenReturn(Map.of("blockRef", "local:ref", "revision", "43", "title", "Replacement"));
        when(knowledge.read(7L, "local:ref", "second", "CURRENT", null, null))
                .thenThrow(new BusinessException(403, "denied"))
                .thenReturn(Map.of("blockRef", "local:ref", "revision", "42", "title", "Restored"));

        var initial = cards.read("chat", null, "run", 7L).items();
        assertThat(initial.get(0).value().path("title").textValue()).isEqualTo("Original");
        var page = initial.get(1).value();
        assertThat(page.path("coverage").textValue()).isEqualTo("PARTIAL");
        assertThat(page.at("/items/0")).isEqualTo(initial.get(0).value());
        assertThat(page.at("/items/2")).isEqualTo(initial.get(0).value());
        for (int index : List.of(1, 3, 4)) assertThat(page.path("items").get(index).isEmpty()).isTrue();
        verify(knowledge).read(7L, "local:ref", "first", "CURRENT", null, null);
        verify(knowledge).read(7L, "local:ref", "second", "CURRENT", null, null);

        var refreshed = cards.read("chat", null, "run", 7L).items();
        assertThat(refreshed.get(0).value().isEmpty()).isTrue();
        var items = refreshed.get(1).value().path("items");
        for (int index : List.of(0, 2, 4)) assertThat(items.get(index).isEmpty()).isTrue();
        for (int index : List.of(1, 3)) assertThat(items.get(index).path("title").textValue()).isEqualTo("Restored");
        verify(knowledge, times(2)).read(7L, "local:ref", "first", "CURRENT", null, null);
        verify(knowledge, times(2)).read(7L, "local:ref", "second", "CURRENT", null, null);
        verifyNoMoreInteractions(knowledge);
    }

    @Test
    void checksVersionInCurrentScopeAndNeverReplaysAnExternalRead() {
        request.setSelectedKnowledgeBaseId("base");
        cards.record(request, "KNOWLEDGE", Map.of("items", List.of(Map.of("blockRef", "local:ref",
                "snippet", "PRIVATE", "revision", "42", "title", "PRIVATE"))));
        request.setSelectedKnowledgeBaseId(null);
        request.setConnectorId("outbound");
        cards.record(request, "BLOCK", Map.of("blockRef", "external:ref", "revision", "1", "content", "PRIVATE"));
        when(knowledge.read(7L, "local:ref", "base", "CURRENT", null, null))
                .thenReturn(Map.of("blockRef", "local:ref", "revision", "42", "title", "current", "content", "PRIVATE"))
                .thenReturn(Map.of("blockRef", "local:ref", "revision", "43", "title", "replaced"));
        var read = cards.read("chat", null, "run", 7L).items();
        assertThat(read.get(0).value().at("/items/0/title").asText()).isEqualTo("current");
        assertThat(read.get(1)).isEqualTo(new ChatEvidence.Card("BLOCK", new ObjectMapper().createObjectNode()));
        assertThat(read.toString()).doesNotContain("PRIVATE");
        assertThat(cards.read("chat", null, "run", 7L).items().get(0).value().at("/items/0").isEmpty()).isTrue();
        verify(knowledge, times(2)).read(7L, "local:ref", "base", "CURRENT", null, null);
        verifyNoMoreInteractions(knowledge);
        verifyNoInteractions(connectors);
        when(access.requireReadable("chat", 7L)).thenThrow(new BusinessException(403, "disabled"));
        assertThatThrownBy(() -> cards.read("chat", null, "run", 7L)).isInstanceOf(BusinessException.class);
    }

    @Test
    void connectorNamesAreBatchedAfterReauthorizationAndNeverPersistOrFollowAChangedSelection() {
        String otherRef = "external:fedcba9876543210fedcba9876543210.0";
        String otherSelection = "docs_2:3";
        var other = externalHit();
        other.put("blockRef", otherRef);
        other.put("connectorId", otherSelection);
        var stale = externalHit();
        stale.put("revision", "r6");
        var switched = externalHit();
        switched.put("connectorId", otherSelection);
        var local = Map.of("blockRef", "local:doc", "revision", "1", "connectorName", "PRIVATE");
        cards.record(request, "BLOCK", externalHit());
        cards.record(request, "KNOWLEDGE", Map.of("items", List.of(externalHit(), other, stale, local, switched, switched)));
        verifyNoInteractions(connectors);
        when(knowledge.read(7L, EXTERNAL_REF, null, "CURRENT", null, SELECTION)).thenReturn(externalHit());
        when(knowledge.read(7L, EXTERNAL_REF, null, "CURRENT", null, otherSelection)).thenReturn(externalHit());
        when(knowledge.read(7L, otherRef, null, "CURRENT", null, otherSelection)).thenReturn(other);
        when(knowledge.read(7L, "local:doc", null, "CURRENT", null, null))
                .thenReturn(Map.of("blockRef", "local:doc", "revision", "1", "title", "Local"));
        var rotated = new Available("docs_1:8", "PRIVATE newer version", "PRIVATE");
        when(connectors.available(7L)).thenReturn(List.of(new Available(otherSelection, "Runbooks", "PRIVATE"),
                        new Available(SELECTION, "Manuals", "PRIVATE"), rotated))
                .thenReturn(List.of(rotated))
                .thenThrow(new BusinessException(404, "EXTERNAL_NOT_FOUND"));

        var result = cards.read("chat", null, "run", 7L).items();
        var order = inOrder(knowledge, connectors);
        order.verify(knowledge, times(5)).read(eq(7L), anyString(), isNull(), eq("CURRENT"), isNull(), nullable(String.class));
        order.verify(connectors).available(7L);
        verifyNoMoreInteractions(knowledge, connectors);
        assertThat(result.get(0).value().path("connectorName").textValue()).isEqualTo("Manuals");
        var page = result.get(1).value();
        assertThat(page.has("connectorName")).isFalse();
        assertThat(page.at("/items/0/connectorName").textValue()).isEqualTo("Manuals");
        assertThat(page.at("/items/1/connectorName").textValue()).isEqualTo("Runbooks");
        assertThat(page.at("/items/2").isEmpty()).isTrue();
        assertThat(page.at("/items/3/title").textValue()).isEqualTo("Local");
        assertThat(page.at("/items/3").has("connectorName")).isFalse();
        assertThat(page.at("/items/4").isEmpty()).isTrue();
        assertThat(page.at("/items/5").isEmpty()).isTrue();
        assertThat(result.toString()).doesNotContain("PRIVATE", "https:", "description");
        assertThat(db.queryForList("SELECT card_json FROM ai_chat_evidence_ref", String.class))
                .allSatisfy(row -> assertThat(row).doesNotContain("connectorName", "Manuals", "Runbooks", "PRIVATE", "url", "title"));

        for (String reason : List.of("rotated", "disappeared")) {
            var reread = cards.read("chat", null, "run", 7L);
            assertThat(reread.toString()).as(reason).contains(EXTERNAL_REF, otherRef)
                    .doesNotContain("connectorName", "PRIVATE", "Manuals", "Runbooks");
        }
        verify(connectors, times(3)).available(7L);
        verifyNoMoreInteractions(connectors);
    }

    @Test
    void explicitExternalCardKeepsOnlyPinnedMetadataAndRequiresTheExactLiveLocalHit() {
        request.setConnectorId(SELECTION);
        var hit = externalHit();
        cards.record(request, "BLOCK", hit);
        String stored = db.queryForObject("SELECT card_json FROM ai_chat_evidence_ref", String.class);
        assertThat(stored).contains(EXTERNAL_REF, SELECTION, "\"revision\":\"r7\"", "\"complete\":false")
                .doesNotContain("PRIVATE", "title", "snippet", "content", "url", "https:");

        var changed = externalHit();
        changed.put("revision", "r8");
        var switched = externalHit();
        switched.put("connectorId", "docs_1:8");
        var replaced = externalHit();
        replaced.put("blockRef", "external:0123456789abcdef0123456789abcdef.1");
        var cached = externalHit();
        cached.put("complete", true);
        when(knowledge.read(7L, EXTERNAL_REF, null, "CURRENT", null, SELECTION))
                .thenReturn(cached, changed, switched, replaced, Map.of("status", "UNAVAILABLE", "reason", "EXTERNAL_EXPIRED"))
                .thenThrow(new BusinessException(403, "PRIVATE"));
        var visible = cards.read("chat", null, "run", 7L).items().get(0).value();
        assertThat(visible.path("blockRef").textValue()).isEqualTo(EXTERNAL_REF);
        assertThat(visible.path("connectorId").textValue()).isEqualTo(SELECTION);
        assertThat(visible.path("source").textValue()).isEqualTo("external");
        assertThat(visible.required("complete").booleanValue()).isFalse();
        assertThat(visible.toString()).doesNotContain("PRIVATE", "title", "content", "snippet", "url", "https:");
        for (String reason : List.of("revision", "selection", "reference", "expired", "denied")) {
            assertThat(cards.read("chat", null, "run", 7L).items().get(0).value().isEmpty()).as(reason).isTrue();
        }
        verify(knowledge, times(6)).read(7L, EXTERNAL_REF, null, "CURRENT", null, SELECTION);
        verifyNoMoreInteractions(knowledge);
        verify(connectors).available(7L);
        verifyNoMoreInteractions(connectors);
        verifyNoInteractions(materials);
    }

    @Test
    void automaticExternalLookupUsesReturnedSelectionAndNeverSharesAnotherActorsCache() {
        cards.record(request, "KNOWLEDGE", Map.of("status", "HIT", "coverage", "COMPLETE",
                "items", List.of(externalHit())));
        commit(1);
        branches.initialize(new State("chat", 0, null, null, null, null), List.of(new Entry("chat", 1)), 7, "INITIAL");
        branches.initialize(new State("fork", 0, null, "chat", 1L, "THROUGH"), List.of(new Entry("chat", 1)), 8, "FORK");
        when(knowledge.read(7L, EXTERNAL_REF, null, "CURRENT", null, SELECTION))
                .thenReturn(externalHit()).thenThrow(new BusinessException(410, "EXTERNAL_EXPIRED"));
        when(connectors.available(7L)).thenReturn(List.of(new Available(SELECTION, "Manuals", "PRIVATE")));
        var result = cards.read("chat", 1L, null, 7L).items().get(0).value();
        assertThat(result.at("/items/0/connectorId").textValue()).isEqualTo(SELECTION);
        assertThat(result.at("/items/0/connectorName").textValue()).isEqualTo("Manuals");
        assertThat(result.at("/items/0/blockRef").textValue()).isEqualTo(EXTERNAL_REF);
        assertThat(result.toString()).doesNotContain("PRIVATE", "https:");
        for (var unavailable : List.of(cards.read("fork", 1L, null, 8L), cards.read("chat", null, "run", 8L),
                cards.read("chat", null, "run", 7L))) {
            var page = unavailable.items().get(0).value();
            assertThat(page.path("coverage").textValue()).isEqualTo("UNAVAILABLE");
            assertThat(page.path("status").textValue()).isEqualTo("UNAVAILABLE");
            assertThat(page.at("/items/0").isEmpty()).isTrue();
            assertThat(page.toString()).doesNotContain(EXTERNAL_REF, SELECTION, "r7", "PRIVATE", "connectorName", "Manuals");
        }
        verify(knowledge, times(2)).read(7L, EXTERNAL_REF, null, "CURRENT", null, SELECTION);
        verify(connectors).available(7L);
        verifyNoMoreInteractions(knowledge, connectors);
    }

    @Test
    void malformedMismatchedAndLegacyExternalRowsNeverReachAnyReader() {
        request.setConnectorId("docs_1:8");
        cards.record(request, "BLOCK", externalHit());
        request.setConnectorId(SELECTION);
        var missing = externalHit();
        missing.remove("connectorId");
        cards.record(request, "BLOCK", missing);
        request.setConnectorId(null);
        cards.record(request, "BLOCK", missing);
        for (var change : List.<Map<String, Object>>of(Map.of("blockRef", "local:other"),
                Map.of("blockRef", "external:https://PRIVATE"), Map.of("connectorId", "docs_1"),
                Map.of("connectorId", "docs_1:0"), Map.of("connectorId", "docs_1:7:8"),
                Map.of("revision", "https://PRIVATE"), Map.of("complete", "true"), Map.of("source", "local"))) {
            var malformed = externalHit();
            malformed.putAll(change);
            cards.record(request, "BLOCK", malformed);
        }
        request.setSelectedKnowledgeBaseId("local-only");
        cards.record(request, "BLOCK", externalHit());
        assertThat(db.queryForList("SELECT card_json FROM ai_chat_evidence_ref", String.class))
                .containsOnly("{}");
        db.update("""
                INSERT INTO ai_chat_evidence_ref(session_id,run_id,user_id,kind,card_json)
                VALUES('chat','run',7,'BLOCK',?),('chat','run',7,'KNOWLEDGE',?)
                """, """
                {"blockRef":"external:old","connectorId":"docs_1:7","revision":"r7","title":"PRIVATE","url":"https://PRIVATE"}
                """, """
                {"items":[{"blockRef":"project:ref","connectorId":"docs_1:7","revision":"r7","content":"PRIVATE"}]}
                """);
        var replay = cards.read("chat", null, "run", 7L);
        assertThat(replay.toString()).doesNotContain("PRIVATE", "https:", "blockRef", "connectorId", "revision");
        verifyNoInteractions(knowledge, materials, connectors);
    }

    @Test
    void externalFailuresExposeBoundedCodesAndNoProviderDetails() {
        request.setConnectorId(SELECTION);
        var failure = Map.of("source", "external", "status", "UNAVAILABLE", "coverage", "UNAVAILABLE",
                "reason", "EXTERNAL_TIMEOUT", "detail", "PRIVATE", "url", "https://PRIVATE");
        cards.record(request, "KNOWLEDGE", Map.of("sources", List.of(failure), "items", List.of(),
                "status", "UNAVAILABLE", "coverage", "UNAVAILABLE"));
        cards.record(request, "BLOCK", failure);
        cards.record(request, "BLOCK", Map.of("status", "EXTERNAL_DENIED", "reason", "EXTERNAL_PRIVATE: https://PRIVATE"));
        var result = cards.read("chat", null, "run", 7L).items();
        assertThat(result.get(0).value().at("/sources/0/reason").textValue()).isEqualTo("EXTERNAL_TIMEOUT");
        assertThat(result.get(0).value().path("reason").textValue()).isEqualTo("EXTERNAL_TIMEOUT");
        assertThat(result.get(1).value().path("reason").textValue()).isEqualTo("EXTERNAL_TIMEOUT");
        assertThat(result.get(2).value().path("status").textValue()).isEqualTo("EXTERNAL_DENIED");
        assertThat(result.toString()).doesNotContain("PRIVATE", "https:", "url", "detail", SELECTION);
        verifyNoInteractions(knowledge, materials, connectors);
    }

    private static Map<String, Object> externalHit() {
        return new LinkedHashMap<>(Map.of("blockRef", EXTERNAL_REF, "connectorId", SELECTION, "source", "external",
                "revision", "r7", "complete", false, "title", "PRIVATE", "snippet", "PRIVATE",
                "content", "PRIVATE", "url", "https://PRIVATE", "connectorName", "PRIVATE"));
    }

    @Test
    void cancelledAttemptWithoutAnswerRecoversOnlyTheOriginalAdmissionAndNeverBindsOrStartsIt() {
        var context = scanTurn(false);
        assertAction(cards.read("chat", 9L, null, 7L), "UNKNOWN", false);
        assertAction(cards.read("chat", null, "run", 7L), "UNKNOWN", false);
        scan(82, "a".repeat(64));
        assertAction(cards.read("chat", null, "run", 7L), "UNKNOWN", false);

        scan(83, ACTION_DIGEST);
        assertAction(cards.read("chat", null, "run", 7L), "RUNNING", true);
        assertAction(cards.read("chat", 9L, null, 7L), "RUNNING", true);
        assertAction(cards.read("chat", 9L, null, 8L), "RUNNING", false);
        assertThat(cards.read("chat", null, "another-run", 7L).items()).isEmpty();
        assertThat(db.queryForObject("SELECT scan_id FROM ai_chat_scan_action", Long.class)).isNull();
        assertThat(db.queryForObject("SELECT start_claimed FROM ai_chat_scan_action", Boolean.class)).isFalse();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM host_security_scan", Integer.class)).isEqualTo(2);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_evidence_ref", Integer.class)).isZero();
        branches.advance(context, List.of(), 0L, 7, "REVERT");
        assertThat(cards.read("chat", null, "run", 7L).items()).isEmpty();
        assertThatThrownBy(() -> cards.read("chat", 9L, null, 7L)).isInstanceOf(BusinessException.class);
    }

    @Test
    void partialAnswerResolvesOnlyTheSubmittedQuestionAndItsOwnAttemptInTheCurrentContext() {
        var context = scanTurn(true);
        scan(83, ACTION_DIGEST);
        db.update("UPDATE ai_chat_scan_action SET scan_id=83,start_claimed=TRUE");
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content)
                VALUES(11,'chat','assistant','security_scan:83'),(12,'chat','user','Run a security scan')
                """);
        db.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,assistant_message_id)
                SELECT 'resume',turn_id,session_id,2,'COMPLETED',11 FROM ai_chat_run_attempt WHERE run_id='run'
                """);
        var next = branches.advance(context, List.of(new Entry("chat", 9), new Entry("chat", 10),
                new Entry("chat", 11), new Entry("chat", 12)), null, 7, "APPEND");
        assertAction(cards.read("chat", 10L, null, 7L), "RUNNING", true);
        assertAction(cards.read("chat", 9L, null, 7L), "RUNNING", true);
        assertAction(cards.read("chat", null, "run", 8L), "RUNNING", false);
        assertThat(cards.read("chat", 11L, null, 7L).items()).isEmpty();
        assertThat(cards.read("chat", 12L, null, 7L).items()).isEmpty();
        assertThat(cards.read("chat", null, "resume", 7L).items()).isEmpty();
        branches.initialize(new State("fork", 0, null, "chat", 10L, "THROUGH"),
                List.of(new Entry("chat", 9), new Entry("chat", 10)), 8, "FORK");
        assertThat(cards.read("fork", 10L, null, 8L).items()).isEmpty();
        assertThat(cards.read("fork", null, "run", 8L).items()).isEmpty();
        for (String status : List.of("PENDING", "WAITING", "COMPLETED", "CANCELLED", "PARTIAL", "FAILED")) {
            db.update("UPDATE host_security_scan SET status=? WHERE id=83", status);
            assertAction(cards.read("chat", null, "run", 7L), status, Set.of("PENDING", "WAITING").contains(status));
        }
        branches.advance(next, List.of(new Entry("chat", 10)), 1L, 7, "REVERT");
        assertThat(cards.read("chat", 10L, null, 7L).items()).isEmpty();
        assertThat(cards.read("chat", null, "run", 7L).items()).isEmpty();
    }

    @Test
    void inconsistentScanIdActorSessionKeyOrTargetGenerationsCannotConferAReferenceOrStop() {
        scanTurn(true);
        scan(83, ACTION_DIGEST);
        db.update("UPDATE ai_chat_scan_action SET scan_id=83");
        assertAction(cards.read("chat", 10L, null, 7L), "RUNNING", true);
        for (String change : List.of(
                "UPDATE ai_chat_scan_action SET scan_id=84",
                "UPDATE ai_chat_scan_action SET action_id='another_original_action'",
                "UPDATE ai_chat_session SET user_id=8 WHERE id='investigation'",
                "UPDATE host_security_scan SET actor_user_id=8",
                "UPDATE host_security_scan SET ai_session_id='chat'",
                "UPDATE host_security_scan SET scan_type='SCHEDULED'",
                "UPDATE host_security_scan_target SET generation=4 WHERE agent_id='ag-a'",
                "DELETE FROM host_security_scan_target WHERE agent_id='ag-b'",
                "INSERT INTO host_security_scan_target(scan_id,agent_id,generation) VALUES(83,'ag-c',1)")) {
            tx.executeWithoutResult(status -> {
                status.setRollbackOnly();
                assertThat(db.update(change)).as(change).isOne();
                assertAction(cards.read("chat", 10L, null, 7L), "UNKNOWN", false);
                assertAction(cards.read("chat", 9L, null, 8L), "UNKNOWN", false);
            });
        }
        db.update("UPDATE ai_chat_scan_action SET scan_id=NULL");
        for (String targets : List.of("{}", "{", "{\"ag-a\":3,\"ag-b\":\"7\"}", "{\"ag-a\":3,\"ag-b\":8}",
                "{\"ag-a\":1,\"ag-a\":3,\"ag-b\":7}", "{\"ag-a\":3,\"ag-b\":7} {}")) {
            db.update("UPDATE ai_chat_scan_action SET targets_json=?", targets);
            assertAction(cards.read("chat", null, "run", 7L), "UNKNOWN", false);
        }
    }

    @Test
    void brokenSubmissionBindingsAndForgedEvidenceNeverCreateActions() {
        var forged = Map.of("domain", "SECURITY_SCAN", "status", "RUNNING", "ref", "security_scan:999", "canStop", true);
        cards.record(request, "ACTION", forged);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_evidence_ref", Integer.class)).isZero();
        db.update("""
                INSERT INTO ai_chat_evidence_ref(session_id,run_id,user_id,kind,card_json)
                VALUES('chat','run',7,'ACTION','{"ref":"security_scan:999","status":"RUNNING","canStop":true}')
                """);
        assertThat(cards.hasDraft("chat", "run")).isFalse();
        assertThat(cards.read("chat", null, "run", 7L).items()).isEmpty();
        scanTurn(true);
        scan(83, ACTION_DIGEST);
        assertAction(cards.read("chat", 10L, null, 7L), "RUNNING", true);
        for (String change : List.of(
                "UPDATE ai_chat_session SET user_id=8 WHERE id='chat'",
                "UPDATE ai_chat_turn SET user_id=8",
                "UPDATE ai_chat_human_turn SET actor_id=8",
                "UPDATE ai_chat_human_turn SET run_id='other'",
                "UPDATE ai_chat_human_turn SET turn_id='other'",
                "UPDATE ai_chat_human_turn SET message_id=10",
                "UPDATE ai_chat_message SET content='Edited question' WHERE id=9",
                "UPDATE ai_chat_message SET tool_call_id='call' WHERE id=9",
                "UPDATE ai_chat_message SET tool_name='tool' WHERE id=10",
                "UPDATE ai_chat_run_snapshot SET run_order=run_order+1",
                "UPDATE ai_chat_run_snapshot SET assistant_message_id=9",
                "UPDATE ai_chat_human_turn SET session_id='fork'",
                "UPDATE ai_chat_human_turn SET submission_digest=REPEAT('f',64)",
                "UPDATE ai_chat_run_attempt SET attempt_no=2",
                "UPDATE ai_chat_run_attempt SET session_id='fork'",
                "UPDATE ai_chat_scan_action SET step_key='SECURITY_SCAN_2'",
                "UPDATE ai_chat_scan_action SET actor_id=8",
                "DELETE FROM ai_chat_human_turn")) {
            tx.executeWithoutResult(status -> {
                status.setRollbackOnly();
                assertThat(db.update(change)).as(change).isOne();
                assertThat(cards.read("chat", null, "run", 7L).items()).as(change).isEmpty();
                assertThat(cards.read("chat", 10L, null, 7L).items()).as(change).isEmpty();
            });
        }
        when(access.requireReadable("chat", 7L)).thenThrow(new BusinessException(403, "disabled"));
        assertThatThrownBy(() -> cards.read("chat", 9L, null, 7L)).isInstanceOf(BusinessException.class);
    }

    private State scanTurn(boolean partialAnswer) {
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('investigation',7,'private',0)");
        db.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content,process_data)
                VALUES(9,'chat','user','Run a security scan','{"executionMode":"BUILD"}')
                """);
        request.getRun().cancel();
        if (partialAnswer) commit(10);
        Long answer = partialAnswer ? 10L : null;
        db.update("UPDATE ai_chat_turn SET status='CANCELLED',active_run_id=NULL WHERE session_id='chat'");
        db.update("UPDATE ai_chat_run_attempt SET status='CANCELLED',assistant_message_id=? WHERE run_id='run'", answer);
        db.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished,assistant_message_id)
                VALUES('run','chat','CANCELLED',1,0,'security_scan:999',FALSE,'[]',TRUE,?)
                """, answer);
        db.update("""
                INSERT INTO ai_chat_human_turn(run_id,run_order,turn_id,session_id,actor_id,submission_digest,
                    request_digest,message_id,message_digest)
                SELECT a.run_id,r.run_order,a.turn_id,a.session_id,7,?,?,9,?
                FROM ai_chat_run_attempt a JOIN ai_chat_run_snapshot r ON r.run_id=a.run_id WHERE a.run_id='run'
                """, "a".repeat(64), "b".repeat(64), "e2da8db891e4b0df30eaa2adba72383f740086d36dd3d0fd5a540d9cd140358c");
        db.update("""
                INSERT INTO ai_chat_scan_action(action_id,actor_id,submission_digest,step_key,session_id,turn_id,
                    message_id,input_digest,targets_json,investigation_session_id)
                SELECT ?,actor_id,submission_digest,'SECURITY_SCAN_1',session_id,turn_id,message_id,?,
                    '{"ag-a":3,"ag-b":7}','investigation' FROM ai_chat_human_turn WHERE run_id='run'
                """, ACTION_KEY, "c".repeat(64));
        var state = new State("chat", 0, null, null, null, null);
        branches.initialize(state, partialAnswer ? List.of(new Entry("chat", 9), new Entry("chat", 10))
                : List.of(new Entry("chat", 9)), 7, "INITIAL");
        return state;
    }

    private void scan(long id, String digest) {
        db.update("""
                INSERT INTO host_security_scan(id,scan_type,actor_user_id,ai_session_id,submission_key_digest,
                    request_digest,status,request_snapshot_json)
                VALUES(?,'MANUAL',7,'investigation',?,?,'RUNNING','PRIVATE')
                """, id, digest, "d".repeat(64));
        db.update("""
                INSERT INTO host_security_scan_target(scan_id,agent_id,generation) VALUES(?,'ag-b',7),(?,'ag-a',3)
                """, id, id);
    }

    private static void assertAction(ChatEvidence.Response result, String status, boolean canStop) {
        assertThat(result.items()).hasSize(1);
        var expected = new ObjectMapper().createObjectNode().put("domain", "SECURITY_SCAN").put("status", status)
                .put("coverage", "UNKNOWN".equals(status) ? "PARTIAL" : "COMPLETE").put("canStop", canStop);
        if (!"UNKNOWN".equals(status)) expected.put("ref", "security_scan:83");
        assertThat(result.items().get(0)).isEqualTo(new ChatEvidence.Card("ACTION", expected));
    }

    @Test
    void ambiguousDetailIsAnUnresolvedOrdinalAndCannotSubstituteAnUnverifiedReference() {
        cards.record(request, "DETAIL", Map.of("status", "AMBIGUOUS_REFERENCE", "ordinal", 2,
                "ref", "ops:99", "title", "PRIVATE"));
        var value = cards.read("chat", null, "run", 7L).items().get(0).value();
        assertThat(value.path("status").asText()).isEqualTo("AMBIGUOUS_REFERENCE");
        assertThat(value.path("ordinal").asInt()).isEqualTo(2);
        assertThat(value.has("ref")).isFalse();
        verifyNoInteractions(site);
    }

    @Test
    void automatedChildrenAndDisabledTurnsLeaveNoCardsAndFailedAnswersAreNotOrdinalSources() {
        request.setSiteInteractive(false);
        recordList("ops:2");
        request.setSiteInteractive(true);
        request.setEnableTools(false);
        recordList("ops:2");
        request.setEnableTools(true);
        request.setRun(new OrchestrationRun("child", true));
        recordList("ops:2");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_evidence_ref", Integer.class)).isZero();
        request.setRun(new OrchestrationRun("timeout"));
        recordList("ops:2");
        request.getRun().fail();
        commit(3);
        branches.initialize(new State("chat", 0, null, null, null, null), List.of(new Entry("chat", 3)), 7, "INITIAL");
        assertThat(cards.read("chat", 3L, null, 7L).items()).hasSize(1);
        assertThat(cards.previousRef(request, 1)).isNull();
    }

    private void recordList(String... refs) {
        cards.record(request, "SITE", Map.of("scope", "SITE", "coverage", "COMPLETE", "counts", Map.of("started", 17),
                "nextCursor", "PRIVATE", "items", java.util.Arrays.stream(refs)
                        .map(ref -> Map.of("ref", ref, "title", "PRIVATE", "body", "PRIVATE")).toList()));
    }

    private void commit(long id) {
        cards.commit(request, () -> {
            var message = new AiChatMessage();
            message.setId(id);
            db.update("""
                    INSERT INTO ai_chat_message(id,session_id,role,content,process_data)
                    VALUES(?,'chat','assistant','Model reversed the order','{"items":[{"ref":"ops:100"}]}')
                    """, id);
            return message;
        });
    }
}
