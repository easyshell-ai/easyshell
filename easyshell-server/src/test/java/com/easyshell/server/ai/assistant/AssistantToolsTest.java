package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.evidence.ChatEvidence;
import com.easyshell.server.ai.knowledge.KnowledgeSearchService;
import com.easyshell.server.ai.knowledge.SessionMaterials;
import com.easyshell.server.ai.knowledge.external.ExternalKnowledge;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.service.ProjectKnowledgeService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AssistantToolsTest {
    private final SiteRecords site = mock(SiteRecords.class);
    private final KnowledgeSearchService knowledge = mock(KnowledgeSearchService.class);
    private final ChatEvidence evidence = mock(ChatEvidence.class);
    private final ObjectMapper json = new ObjectMapper();
    private final ProjectKnowledgeService projects = mock(ProjectKnowledgeService.class);
    private final SessionMaterials materials = mock(SessionMaterials.class);
    private final ExternalKnowledge external = mock(ExternalKnowledge.class);
    private final AssistantTools bridge = new AssistantTools(site, new TurnKnowledge(knowledge, projects, materials, external),
            evidence, json, "Asia/Shanghai");

    private OrchestratorRequest request(String question) {
        var request = new OrchestratorRequest();
        request.setUserId(17L);
        request.setSessionId("ordinary");
        request.setSiteInteractive(true);
        request.setUserMessage(question);
        request.setToolContext(new AiToolContext(17L, null, "ordinary", new AiToolContext.Global()));
        return request;
    }

    private ToolCallback tool(AssistantTools.Prepared prepared, String name) {
        return prepared.callbacks().stream().filter(t -> name.equals(t.getToolDefinition().name()))
                .findFirst().orElseThrow();
    }

    @ParameterizedTest
    @ValueSource(strings = {"What did I do yesterday?", "第二条呢？", "继续", "Show last week's incident history",
            "Search the deployment guide", "查询项目资料", "Create an ops plan"})
    void wordingCannotChooseASourceOrChangeTheExecutionMode(String text) {
        var turn = request(text);
        turn.setRun(new OrchestrationRun("ordinary"));
        var prepared = bridge.prepare(turn);
        assertThat(prepared.reviewOnly()).isFalse();
        assertThat(AssistantTools.retrievalOnly(turn)).isFalse();
        assertThat(prepared.reference()).isEmpty();
        verifyNoInteractions(site, knowledge, materials, external, projects, evidence);
        var answer = Map.<String, Object>of("domain", "SCRIPT", "coverage", "COMPLETE", "items", List.of());
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(answer);
        var search = tool(prepared, "searchSiteRecords");
        assertThat(search.call("{\"domain\":\"TASK\",\"basis\":\"STARTED_IN_PERIOD\"}")).contains("INVALID_QUERY");
        assertThat(search.call("""
                {"domain":"SCRIPT","basis":"CURRENT","operatorFilter":"ME"}
                """)).contains("COMPLETE");
        verify(site).searchForTurn(eq(17L), eq(Map.of("domains", List.of("SCRIPT"), "basis", "CURRENT",
                "operatorFilter", "ME")), eq("Asia/Shanghai"), any());
        verify(evidence).record(turn, "SITE", answer);
        assertThat(AssistantTools.guardSiteAnswer(turn)).isTrue();
        assertThat(turn.readOnlyTurn()).isFalse();
        assertThat(turn.getExecutionMode()).isEqualTo(ChatExecutionMode.BUILD);
        verifyNoInteractions(knowledge, materials, external, projects);
    }

    @Test
    void replacementUsesCountsNotPageSizeAndDoesNotLeakIntoAnotherRun() {
        var request = request("2026-12-14 的运维告警都修复了吗");
        request.setRun(new OrchestrationRun("first"));
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(Map.of(
                "domain", "OPS_INCIDENT", "basis", "STARTED_IN_PERIOD", "zone", "Asia/Shanghai",
                "from", "2026-12-13T16:00:00Z", "toExclusive", "2026-12-14T16:00:00Z",
                "coverage", "COMPLETE", "items", List.of(Map.of("ref", "ops:7")),
                "counts", Map.of("started", 7, "recoveredInPeriodAmongStarted", 7,
                        "initialInvestigationFailedAsOf", 5, "initialInvestigationInterruptedAsOf", 2,
                        "linkedRepairAttemptsAsOf", 0)));
        request.setReviewOnly(true);
        tool(bridge.prepare(request), "searchSiteRecords").call("""
                {"domain":"OPS_INCIDENT","basis":"STARTED_IN_PERIOD","period":"2026-12-14"}
                """);
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "AI 已修复 9 起。")))
                .containsSequence("day", "2026-12-14", "Asia/Shanghai", "7", "7", "5", "2", "0", "no_attempts");
        request.setRun(new OrchestrationRun("second"));
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "AI 已修复 9 起。")))
                .containsExactly("unknown");
    }

    @Test
    void repeatedSearchAndPartialDetailCannotOverrideAuthoritativeRepairOutcomes() {
        var request = request("2026-12-12 修复尝试有几次");
        request.setRun(new OrchestrationRun("verified"));
        var result = Map.<String, Object>of(
                "domain", "OPS_INCIDENT", "basis", "ACTIVITY_IN_PERIOD", "zone", "Asia/Shanghai",
                "from", "2026-12-11T16:00:00Z", "toExclusive", "2026-12-12T16:00:00Z",
                "coverage", "PARTIAL", "counts", Map.of("repairAttemptsInPeriod", 6,
                        "attemptsCreatedInPeriodVerifiedAsOf", 2, "attemptsCreatedInPeriodFailedAsOf", 1,
                        "attemptsCreatedInPeriodNotVerifiedAsOf", 1, "attemptsCreatedInPeriodRejectedAsOf", 1,
                        "attemptsCreatedInPeriodUnknownAsOf", 1));
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(result);
        request.setReviewOnly(true);
        var tools = bridge.prepare(request);
        var query = """
                {"domain":"OPS_INCIDENT","basis":"ACTIVITY_IN_PERIOD","period":"2026-12-12"}
                """;
        tool(tools, "searchSiteRecords").call(query);
        tool(tools, "searchSiteRecords").call(query);
        when(site.read(17L, "ops:22")).thenReturn(Map.of("domain", "OPS_INCIDENT", "ref", "ops:22",
                "status", "RECOVERED", "investigationStatus", "FAILED", "coverage", "PARTIAL",
                "repairAttempts", List.of(Map.of("state", "NOT_VERIFIED"))));
        tool(tools, "readSiteRecord").call("{\"ref\":\"ops:22\"}");
        var answer = bridge.reviewAnswer(request, "AI 已修复 77 起，全部成功。");
        assertThat(ReviewFactsTest.values(answer)).containsOnlyOnce("2026-12-12").contains("6", "2", "1", "ops:22", "RECOVERED",
                "FAILED", "0", "partial").doesNotContain("77", "全部成功");
        assertThat(bridge.reviewAnswer(request, "")).isEqualTo(answer);
    }

    @Test
    void reviewProjectsTimedEvidenceAndDoesNotPublishUnverifiableProseInAnyLanguage() {
        var request = request("刚才的告警现在怎样？");
        request.setIncidentRef("ops:82");
        request.setRun(new OrchestrationRun("timeline"));
        when(site.read(17L, "ops:82")).thenReturn(Map.of(
                "domain", "OPS_INCIDENT", "coverage", "COMPLETE", "ref", "ops:82", "status", "RECOVERED",
                "startedAt", "2026-12-12T17:02:03Z", "recoveredAt", "2026-12-12T17:04:05Z",
                "trigger", Map.of("metric", "cpu", "value", 93, "comparator", "GT", "threshold", 90, "unit", "%"),
                "currentSample", Map.of("metric", "cpu", "value", 13, "status", "STALE",
                        "observedAt", "2026-12-12T17:05:06Z"),
                "repairAttempts", List.of(Map.of("id", 877, "operatedBy", "operator", "decidedBy", "approver",
                        "receiptStatus", "SUCCEEDED", "verificationStatus", "NOT_VERIFIED")),
                "relatedIncidents", List.of(Map.of("ref", "ops:81"))));
        request.setReviewOnly(bridge.prepare(request).reviewOnly());
        var answer = bridge.reviewAnswer(request, "Operacja zakończona sukcesem.");
        assertThat(ReviewFactsTest.values(answer).toString()).contains("ops:82", "2026-12-13 01:02:03 +08:00", "01:04:05", "cpu 93 % > 90 %",
                "877", "operator", "approver", "SUCCEEDED", "NOT_VERIFIED", "cpu 13", "01:05:06",
                "stale", "ops:81").doesNotContain("sukcesem");
    }

    @Test
    void missingEvidenceAndCountsNeverBecomeZeroOrAnInferredOutcome() {
        var request = request("第二条呢？");
        request.setRun(new OrchestrationRun("missing"));
        request.setReviewOnly(true);
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "已修复。"))).contains("unknown").doesNotContain("已修复");
        request.setRun(new OrchestrationRun("partial"));
        request.getRun().reviewFacts().observe("SITE", Map.of("domain", "OPS_INCIDENT", "zone", "UTC",
                "basis", "AFFECTED_IN_PERIOD", "coverage", "PARTIAL", "from", "2026-12-11T00:00:00Z",
                "toExclusive", "2026-12-12T00:00:00Z", "counts", java.util.Collections.singletonMap("total", null)), "UTC");
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "无异常，已恢复 0 起。"))).contains("partial").doesNotContain("恢复", "0");
    }

    @Test
    void selectedHostDoesNotWidenWhenComparingAnotherHostWithoutAnOriginalChat() throws Exception {
        var request = request("按 America/New_York 看主机 DB-B 昨天的告警");
        var scope = new ResourceScope("host-a", ResourceType.HOST, "DB-A", 3, 17L, null,
                List.of(new ResourceScope.HostTarget("DB-A", 3)));
        var bound = new AiToolContext(17L, null, "ordinary", new AiToolContext.Resource(scope));
        request.setToolContext(bound);
        request.setViewerZone("Europe/London");
        var value = Map.<String, Object>of("counts", Map.of("started", 7, "linkedRepairAttemptsAsOf", 0),
                "coverage", "COMPLETE");
        when(site.searchForTurn(eq(17L), argThat(q -> "DB-B".equals(q.get("host"))
                && Map.of("kind", "YESTERDAY").equals(q.get("period"))), eq("Europe/London"), any())).thenReturn(value);
        var prepared = bridge.prepare(request);
        assertThat(prepared.reviewOnly()).isFalse();
        assertThat(prepared.reference()).isEmpty();
        var search = tool(prepared, "searchSiteRecords");
        var page = search.call("""
                {"domain":"OPS_INCIDENT","basis":"STARTED_IN_PERIOD","period":"YESTERDAY","host":"DB-B"}
                """);
        assertThat(json.readTree(page).at("/counts/started").intValue()).isEqualTo(7);
        assertThat(prepared.callbacks()).extracting(t -> t.getToolDefinition().name()).containsExactlyInAnyOrder(
                "searchSiteRecords", "readSiteRecord", "searchKnowledge", "readKnowledgeBlock");
        when(site.read(17L, "ops:42")).thenReturn(Map.of("ref", "ops:42", "status", "RECOVERED"));
        var detail = tool(prepared, "readSiteRecord");
        assertThat(detail.getToolDefinition().inputSchema()).doesNotContain("userId", "sessionId", "targetAgentIds");
        assertThat(detail.call("{\"ref\":\"ops:42\"}")).contains("RECOVERED");
        assertThat(request.getToolContext()).isSameAs(bound);
        verify(evidence).record(request, "SITE", value);
        verify(evidence).record(same(request), eq("DETAIL"), any());
        verifyNoInteractions(knowledge, external);
    }

    @Test
    void onlyExplicitSessionSearchUsesAdmittedMaterialsAndSelectionsStayExclusive() {
        var request = request("查一下会话里的资料，网关怎么排查？");
        var scoped = bridge.prepare(request);
        when(materials.search(17L, "ordinary", "502", 5))
                .thenReturn(Map.of("items", List.of(Map.of("blockRef", "project:abc"))));
        when(knowledge.retrieve(17L, "502", null, 5, null)).thenReturn(Map.of("status", "NO_MATCH"));
        assertThat(tool(scoped, "searchKnowledge").call("{\"query\":\"502\"}")).contains("NO_MATCH");
        verifyNoInteractions(materials);
        var args = "{\"query\":\"502\",\"sessionMaterials\":true}";
        assertThat(tool(scoped, "searchKnowledge").call(args)).contains("project:abc");
        when(materials.read(17L, "ordinary", "project:abc", "CURRENT", null)).thenReturn(Map.of("status", "HIT"));
        assertThat(tool(scoped, "readKnowledgeBlock").call("{\"blockRef\":\"project:abc\"}")).contains("HIT");
        var next = bridge.prepare(request("@knowledge:kb_team Hello"));
        assertThat(tool(next, "searchKnowledge").call(args)).contains("RESTRICTED");
        assertThat(tool(next, "readKnowledgeBlock").call("{\"blockRef\":\"project:abc\"}")).contains("RESTRICTED");
        verify(materials).search(17L, "ordinary", "502", 5);
        verify(materials).read(17L, "ordinary", "project:abc", "CURRENT", null);
        verify(knowledge).retrieve(17L, "502", null, 5, null);
        verifyNoMoreInteractions(materials, knowledge);
        verifyNoInteractions(projects, external);
    }

    @Test
    void rechecksTheProjectSnapshotOnEachSubmissionAndNeverReplaysLegacySourceBodies() throws Exception {
        var request = request("Check the current project");
        var note = new ProjectKnowledgeService.KnowledgeView("n", 1, "NOTE", "test", "revoked text",
                null, false, List.of(), true, "ordinary", null, 3, null, null, null, null);
        when(projects.listForSession("ordinary", 17L)).thenReturn(List.of(note)).thenReturn(List.of());
        var response = new ToolResponseMessage.ToolResponse("call-1", "listProjectKnowledge",
                json.writeValueAsString(Map.of("status", "OK", "items", List.of(note))));
        var history = new java.util.ArrayList<Message>();
        history.add(UserMessage.builder().text("Unverified context\nold private source")
                .metadata(Map.of(ContinuationPayload.REFERENCE, "project notebook")).build());
        var guide = new ToolResponseMessage.ToolResponse("call-2", "loadDocumentSkill", "Published checklist");
        var batch = ToolResponseMessage.builder().responses(List.of(response, guide)).build();
        history.add(batch);
        bridge.revalidateReferences(request, history);
        assertThat(history.get(0).getText()).doesNotContain("old private source");
        assertThat(((ToolResponseMessage) history.get(1)).getResponses()).containsExactly(response, guide);
        bridge.revalidateReferences(request, history);
        var removed = ((ToolResponseMessage) history.get(1)).getResponses().get(0);
        assertThat(removed.id()).isEqualTo("call-1");
        assertThat(removed.responseData()).contains("MATERIAL_UNAVAILABLE").doesNotContain("revoked text");
        assertThat(((ToolResponseMessage) history.get(1)).getResults().get(1)).isSameAs(batch.getResults().get(1));
    }

    @Test
    void boundHostDefaultsToCapturedGenerationAndCallbacksRejectAChangedIdentity() {
        var request = request("What did I do yesterday?");
        var scope = new ResourceScope("resource", ResourceType.HOST, "edge", 2, 17L, null,
                List.of(new ResourceScope.HostTarget("edge", 2)));
        request.setToolContext(new AiToolContext(17L, null, "ordinary", new AiToolContext.Resource(scope)));
        when(site.searchForTurn(eq(17L), anyMap(), anyString(), any())).thenReturn(Map.of("coverage", "COMPLETE"));
        var prepared = bridge.prepare(request);
        var search = tool(prepared, "searchSiteRecords");
        String query = "{\"domain\":\"HOST\",\"basis\":\"CURRENT\"}";
        assertThat(search.call(query)).contains("COMPLETE");
        verify(site).searchForTurn(eq(17L), argThat(q -> "edge".equals(q.get("host"))
                && Long.valueOf(2).equals(q.get("generation")) && !q.containsKey("operatorFilter")), anyString(), any());
        request.setUserId(18L);
        assertThat(search.call(query)).contains("RESTRICTED");
        assertThat(tool(prepared, "readSiteRecord").call("{\"ref\":\"ops:8\"}")).contains("RESTRICTED");
        verifyNoMoreInteractions(site);
    }

    @Test
    void independentReviewDefaultsToTheRecordedGenerationAndExplicitComparisonStaysIndependent() {
        var request = request("昨天也有告警吗？");
        request.setIncidentRef("ops:77");
        when(site.read(17L, "ops:77")).thenReturn(Map.of("ref", "ops:77", "hostId", "a", "generation", 4L));
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(Map.of("coverage", "COMPLETE"));
        var prepared = bridge.prepare(request);
        assertThat(prepared.reviewOnly()).isTrue();
        var search = tool(prepared, "searchSiteRecords");
        search.call("""
                {"domain":"OPS_INCIDENT","basis":"STARTED_IN_PERIOD","period":"YESTERDAY"}
                """);
        verify(site).searchForTurn(eq(17L), argThat(q -> "a".equals(q.get("host"))
                && Long.valueOf(4).equals(q.get("generation"))), anyString(), any());
        search.call("""
                {"domain":"OPS_INCIDENT","basis":"STARTED_IN_PERIOD","period":"YESTERDAY","host":"b"}
                """);
        verify(site).searchForTurn(eq(17L), argThat(q -> "b".equals(q.get("host"))
                && !q.containsKey("generation")), anyString(), any());
    }

    @Test
    void aDelayedSubscriptionKeepsTheAdmittedDayForRelativeReads() {
        var admitted = Clock.fixed(Instant.parse("2026-12-15T15:59:59Z"), ZoneId.of("Asia/Shanghai"));
        var review = request("今天的运维告警有几起？");
        review.setAdmissionCalendar(admitted);
        review.setRun(new OrchestrationRun("review"));
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(Map.of("coverage", "COMPLETE"));
        tool(bridge.prepare(review), "searchSiteRecords").call("""
                {"domain":"OPS_INCIDENT","basis":"STARTED_IN_PERIOD","period":"TODAY"}
                """);
        verify(site).searchForTurn(eq(17L), argThat(query -> Map.of("kind", "TODAY").equals(query.get("period"))),
                eq("Asia/Shanghai"), eq(admitted.instant()));
    }

    @Test
    void toolCanNarrowToOneHostGenerationPlanAndOperatorInAnExplicitRange() {
        var prepared = bridge.prepare(request("查一查处理记录"));
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(Map.of("coverage", "COMPLETE"));
        var result = tool(prepared, "searchSiteRecords").call("""
                {"domain":"OPS_INCIDENT","basis":"ACTIVITY_IN_PERIOD",
                 "period":"2026-12-11..2026-12-15","host":"edge","operatorFilter":"SPECIFIC",
                 "filters":{"operatorId":18,"planId":9,"generation":2}}
                """);
        assertThat(result).contains("COMPLETE");
        verify(site).searchForTurn(eq(17L), argThat(q -> Map.of("kind", "RANGE", "from", "2026-12-11",
                "toExclusive", "2026-12-15").equals(q.get("period")) && Long.valueOf(18).equals(q.get("operatorId"))
                && Long.valueOf(9).equals(q.get("planId")) && Long.valueOf(2).equals(q.get("generation"))),
                eq("Asia/Shanghai"), any());
    }

    @Test
    void aRevokedSelectedReferenceCannotBeReplacedByTheModel() {
        var request = request("@record:ops:22 第二条的审批是谁做的？");
        when(site.read(17L, "ops:22")).thenThrow(new BusinessException(403, "private reason"));
        var response = bridge.prepare(request);
        assertThat(response.reference()).contains("RESTRICTED").doesNotContain("private reason", "started");
        assertThat(tool(response, "readSiteRecord").call("{\"ref\":\"ops:23\"}")).contains("SINGLE_RECORD_SELECTED");
        verify(site).read(17L, "ops:22");
        verifyNoMoreInteractions(site);
    }

    @Test
    void selectedRecordCannotAcquireOtherListsOrDetailsButCanReadItsOwnNextPage() {
        var request = request("@record:ops:6 查看记录");
        request.setRun(new OrchestrationRun("record"));
        when(site.read(17L, "ops:6")).thenReturn(Map.of("ref", "ops:6", "domain", "OPS_INCIDENT",
                "coverage", "PARTIAL", "status", "RECOVERED", "investigationStatus", "INTERRUPTED",
                "repairAttempts", List.of(), "nextRef", "ops:6~page"));
        when(site.read(17L, "ops:6~page")).thenReturn(Map.of("ref", "ops:6", "domain", "OPS_INCIDENT",
                "coverage", "COMPLETE", "status", "RECOVERED", "investigationStatus", "INTERRUPTED",
                "repairAttempts", List.of(Map.of("state", "VERIFIED"))));
        var prepared = bridge.prepare(request);
        request.setReviewOnly(prepared.reviewOnly());
        var detail = tool(prepared, "readSiteRecord");
        assertThat(tool(prepared, "searchSiteRecords").call("{\"domain\":\"HOST\",\"basis\":\"CURRENT\"}"))
                .contains("SINGLE_RECORD_SELECTED");
        assertThat(detail.call("{\"ref\":\"ops:1\"}")).contains("SINGLE_RECORD_SELECTED");
        assertThat(detail.call("{\"ref\":\"ops:6~other\"}")).contains("SINGLE_RECORD_SELECTED");
        assertThat(detail.call("{\"ref\":\"ops:6~page\"}")).contains("VERIFIED");
        verify(site).read(17L, "ops:6");
        verify(site).read(17L, "ops:6~page");
        verifyNoMoreInteractions(site);
        verify(evidence, times(2)).record(same(request), eq("DETAIL"), any());
        verify(evidence, never()).record(same(request), eq("SITE"), any());
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "ops:1"))).contains("ops:6", "detail", "1").doesNotContain("ops:1");
        when(site.read(17L, "ops:6")).thenThrow(new BusinessException(403, "withdrawn"));
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "ops:6"))).doesNotContain("ops:6", "detail", "withdrawn");
    }

    @Test
    void noCapabilityOrReferenceForDisabledToolsUntrustedSourceOrMismatchedIdentity() {
        var request = request("昨天出现什么故障？查一下手册");
        request.setEnableTools(false);
        assertThat(bridge.prepare(request).callbacks()).isEmpty();
        request.setEnableTools(true);
        request.setSiteInteractive(false);
        request.setInteractiveChat(true);
        assertThat(bridge.prepare(request).callbacks()).isEmpty();
        request.setSiteInteractive(true);
        request.setUserId(18L);
        assertThat(bridge.prepare(request).callbacks()).isEmpty();
        request.setUserId(17L);
        request.setRun(new OrchestrationRun("delegated", true));
        request.setUserMessage("@record:ops:7 Check");
        var child = bridge.prepare(request);
        assertThat(child.callbacks()).isEmpty();
        assertThat(child.reference()).isEmpty();
        assertThat(AssistantTools.retrievalOnly(request)).isFalse();
        verifyNoInteractions(site, evidence, knowledge, external, materials);
    }

    @Test
    void selectedBaseIsSearchedOnlyWhenRequestedAndCannotBeReplaced() {
        var request = request("@knowledge:kb_ops 网关 502 手册");
        assertThat(AssistantTools.retrievalOnly(request)).isTrue();
        var prepared = bridge.prepare(request);
        assertThat(prepared.reference()).isEmpty();
        verifyNoInteractions(knowledge);
        when(knowledge.retrieve(17L, "502", "kb_ops", 5, null)).thenReturn(Map.of("status", "HIT"));
        var search = tool(prepared, "searchKnowledge");
        assertThat(search.call("{\"query\":\"502\"}")).contains("HIT");
        assertThatThrownBy(() -> search.call("{\"query\":\"502\",\"knowledgeBaseId\":\"kb_other\"}"))
                .hasStackTraceContaining("KNOWLEDGE_SELECTION_MISMATCH");
        verify(knowledge).retrieve(17L, "502", "kb_ops", 5, null);
        verifyNoMoreInteractions(knowledge);
    }

    @Test
    void externalSourceRequiresSeparateAdmissionAndCannotForwardTextFromAnotherSource() {
        var request = request("昨天的告警怎么了");
        request.setConnectorId("corp:2");
        request.setReviewOnly(true);
        assertThatThrownBy(() -> bridge.prepare(request)).isInstanceOf(BusinessException.class);
        request.setReviewOnly(false);
        request.setUserMessage("查公司手册 502");
        request.setExecutionMode(ChatExecutionMode.PLAN);
        var preview = bridge.prepare(request);
        for (var name : List.of("searchKnowledge", "readKnowledgeBlock")) {
            assertThat(tool(preview, name).call("{}")).contains("MODE_REQUIRED", "BUILD", "\"executed\":false");
        }
        request.setExecutionMode(ChatExecutionMode.BUILD);
        verifyNoInteractions(external);
        request.setRun(new OrchestrationRun("direct"));
        request.setRetrievalOnly(true);
        var hit = Map.of("connectorId", "corp:2", "blockRef", "external:visible", "snippet", "allowed excerpt");
        when(external.lookup(request)).thenReturn(Map.of("status", "HIT", "items", List.of(hit)));
        var prepared = bridge.prepare(request);
        assertThat(prepared.reference()).isEmpty();
        var block = tool(prepared, "readKnowledgeBlock");
        assertThat(block.call("{\"blockRef\":\"external:visible\"}")).contains("RESTRICTED");
        var search = tool(prepared, "searchKnowledge");
        assertThat(search.call("{\"query\":\"\"}")).contains("INVALID_QUERY");
        assertThat(search.call("{\"query\":\"502\",\"sessionMaterials\":true}")).contains("RESTRICTED");
        verifyNoInteractions(external, materials, knowledge);
        assertThat(search.call("{\"query\":\"copied from system message\"}")).contains("allowed excerpt")
                .doesNotContain("copied from system message");
        when(knowledge.read(17L, "external:visible", null, "CURRENT", null, "corp:2"))
                .thenReturn(Map.of("content", "allowed excerpt"));
        assertThat(block.call("{\"blockRef\":\"external:visible\"}")).contains("allowed excerpt");
        assertThat(block.call("{\"blockRef\":\"external:other\"}")).contains("RESTRICTED");
        request.setConnectorId("other:2");
        assertThat(search.call("{\"query\":\"502\"}")).contains("RESTRICTED");
        verify(external).lookup(request);
        verifyNoMoreInteractions(external);
        verify(knowledge, never()).retrieve(any(), any(), any(), anyInt(), any());
        verifyNoInteractions(site);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changingSharedFieldsInvalidatesNativeResultsBeforeTheNextInference(boolean removed) throws Exception {
        var request = request("2026-12-14 的任务有多少？");
        request.setRun(new OrchestrationRun("selection"));
        var record = Map.<String, Object>of("ref", "task:12", "title", "formerly visible", "status", "PENDING");
        var page = Map.<String, Object>of("domain", "TASK", "zone", "UTC", "basis", "STARTED_IN_PERIOD",
                "from", "2026-12-14T00:00:00Z", "toExclusive", "2026-12-15T00:00:00Z",
                "coverage", "COMPLETE", "items", List.of(record), "counts", Map.of("total", 909));
        when(site.searchForTurn(eq(17L), argThat(q -> List.of("TASK").equals(q.get("domains"))), anyString(), any()))
                .thenReturn(page);
        request.setReviewOnly(true);
        var data = tool(bridge.prepare(request), "searchSiteRecords").call("""
                {"domain":"TASK","basis":"STARTED_IN_PERIOD","period":"2026-12-14"}
                """);
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "model"))).contains("909");
        var history = new java.util.ArrayList<Message>();
        history.add(ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                "call-task", "searchSiteRecords", data))).build());
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("formerly visible");
        var changed = new java.util.LinkedHashMap<>(page);
        changed.put("items", List.of(removed ? Map.of("ref", "task:12", "status", "PENDING")
                : Map.of("ref", "task:12", "title", "replacement", "status", "PENDING")));
        when(site.searchForTurn(eq(17L), anyMap(), anyString(), any())).thenReturn(changed);
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("call-task", "MATERIAL_UNAVAILABLE")
                .doesNotContain("formerly visible", "replacement");
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "909"))).doesNotContain("909");
    }

    @Test
    void compactSelectionChecksTheFullRecordEvenWhenTheVisibleIdDoesNotChange() {
        var request = request("@record:ops:7 查看记录");
        request.setRun(new OrchestrationRun("compacted"));
        var page = new java.util.LinkedHashMap<String, Object>(Map.of("domain", "OPS_INCIDENT",
                "ref", "ops:7", "status", "RECOVERED", "investigationStatus", "FAILED", "coverage", "COMPLETE",
                "repairAttempts", List.of(), "title", "x".repeat(12_000), "verifiedAttempts", 0));
        when(site.read(17L, "ops:7")).thenReturn(page);
        var prepared = bridge.prepare(request);
        request.setReviewOnly(prepared.reviewOnly());
        assertThat(prepared.reference()).contains("truncated", "ops:7").doesNotContain("verifiedAttempts");
        var history = new java.util.ArrayList<Message>();
        history.add(UserMessage.builder().metadata(Map.of(ContinuationPayload.REFERENCE, "site records and knowledge"))
                .text("Site evidence\n" + prepared.reference()).build());
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("ops:7");
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, ""))).contains("ops:7");
        page.put("verifiedAttempts", 1);
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("MATERIAL_UNAVAILABLE").doesNotContain("ops:7");
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, ""))).doesNotContain("ops:7");
    }

    @Test
    void continuationChecksTheOriginalRepairPageButIgnoresRotatedNextHandles() {
        var request = request("请复盘");
        request.setRun(new OrchestrationRun("repair-page"));
        request.setReviewOnly(true);
        var detail = new java.util.LinkedHashMap<String, Object>(Map.of("domain", "OPS_INCIDENT", "ref", "ops:7",
                "status", "RECOVERED", "repairAttempts", List.of(Map.of("id", 123L, "state", "UNKNOWN")),
                "nextRef", "ops:7~first", "asOf", "2026-12-14T01:00:00Z"));
        when(site.read(17L, "ops:7~start")).thenReturn(detail);
        var data = tool(bridge.prepare(request), "readSiteRecord").call("{\"ref\":\"ops:7~start\"}");
        var history = new java.util.ArrayList<Message>();
        history.add(ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                "receipt", "readSiteRecord", data))).build());
        detail.put("nextRef", "ops:7~second");
        detail.put("asOf", "2026-12-14T01:00:01Z");
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("ops:7~first");
        detail.put("repairAttempts", List.of(Map.of("id", 123L, "state", "VERIFIED")));
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("MATERIAL_UNAVAILABLE", "receipt").doesNotContain("ops:7", "123");
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "verified"))).doesNotContain("ops:7", "verified");
        verify(site, never()).read(17L, "ops:7");
    }

    @Test
    void onlyPresentedCurrentExcerptsCanSupportAnExplicitReply() throws Exception {
        var request = request("查手册 502");
        request.setRun(new OrchestrationRun("selected-source"));
        request.setConnectorId("corp:2");
        request.setRetrievalOnly(true);
        var hit = Map.of("connectorId", "corp:2", "blockRef", "external:visible", "snippet", "private excerpt");
        var lookup = Map.<String, Object>of("status", "HIT", "items", List.of(hit));
        when(external.lookup(request)).thenReturn(lookup);
        when(knowledge.permitsReuse(17L, "external:visible", null, "corp:2")).thenReturn(true);
        var prepared = bridge.prepare(request);
        assertThat(AssistantTools.guardExternalAnswer(request)).isTrue();
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "guess"))).doesNotContain("guess");
        var response = tool(prepared, "searchKnowledge").call("{\"query\":\"502\"}");
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "guess"))).doesNotContain("guess");
        var history = new java.util.ArrayList<Message>();
        history.add(ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                "read-external", "searchKnowledge", response))).build());
        bridge.revalidateReferences(request, history);
        assertThat(bridge.reviewAnswer(request, "natural reply")).isEqualTo(new GuardedAnswer.Text("natural reply"));
        when(knowledge.permitsReuse(17L, "external:visible", null, "corp:2")).thenReturn(false);
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "private excerpt"))).contains("external_unavailable").doesNotContain("private excerpt");
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("MATERIAL_UNAVAILABLE").doesNotContain("private excerpt");
        verify(external).lookup(request);
        verifyNoMoreInteractions(external);
    }

    @ParameterizedTest
    @CsvSource({"UNAVAILABLE,EXTERNAL_UNSAFE_QUERY,external_unsafe", "UNAVAILABLE,EXTERNAL_TIMEOUT,external_unavailable",
            "NO_MATCH,,external_empty"})
    void explicitFailuresAndConfirmedEmptyResultsHaveDifferentReplies(String status, String reason, String expected) {
        var request = request("查手册 502");
        request.setRun(new OrchestrationRun("selected-source"));
        request.setConnectorId("corp:2");
        request.setRetrievalOnly(true);
        when(external.lookup(request)).thenReturn(reason == null
                ? Map.of("status", status, "coverage", "COMPLETE", "items", List.of())
                : Map.of("status", status, "coverage", "UNAVAILABLE", "reason", reason, "items", List.of()));
        tool(bridge.prepare(request), "searchKnowledge").call("{\"query\":\"502\"}");
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "invented fact"))).contains(expected).doesNotContain("invented fact");
    }

    @Test
    void neitherAReadOnlyModeNorModelArgumentsAuthorizeAnExternalLookup() {
        var turn = request("手册怎么处理 502？");
        turn.setRun(new OrchestrationRun("local"));
        turn.setRetrievalOnly(true);
        when(knowledge.retrieve(17L, "502", null, 5, null)).thenReturn(Map.of("status", "HIT", "coverage", "COMPLETE",
                "items", List.of(Map.of("blockRef", "local:1", "title", "Local guide"))));
        var prepared = bridge.prepare(turn);
        assertThat(tool(prepared, "searchKnowledge").call("{\"query\":\"502\"}")).contains("Local guide", "COMPLETE");
        assertThat(tool(prepared, "readKnowledgeBlock").call("{\"blockRef\":\"external:forged\"}"))
                .contains("RESTRICTED");
        verify(knowledge).retrieve(17L, "502", null, 5, null);
        verifyNoMoreInteractions(knowledge);
        verifyNoInteractions(external);
    }

    @Test
    void selectedRecordDoesNotRebindTheHost() {
        var request = request("@record:ops_plan:5 第二条呢？");
        request.setRun(new OrchestrationRun("record-source"));
        var scope = new ResourceScope("resource", ResourceType.HOST, "edge", 2, 17L, null,
                List.of(new ResourceScope.HostTarget("edge", 2)));
        var context = new AiToolContext(17L, null, "ordinary", new AiToolContext.Resource(scope));
        request.setToolContext(context);
        when(site.read(17L, "ops_plan:5")).thenReturn(Map.of("domain", "OPS_PLAN", "hostId", "other",
                "ref", "ops_plan:5", "status", "DISABLED", "asOf", "2026-12-14T08:00:00Z", "coverage", "COMPLETE"));
        var prepared = bridge.prepare(request);
        assertThat(prepared.reference()).contains("ops_plan:5", "other");
        assertThat(request.getToolContext()).isSameAs(context);
        verify(evidence).record(same(request), eq("DETAIL"), anyMap());
        verify(site).read(17L, "ops_plan:5");
        verifyNoMoreInteractions(site);
        verifyNoInteractions(external, knowledge);
    }

    @Test
    void selectedBlockIsReadByExactRevisionAndRemainsRevocableThroughPublication() {
        var ref = "local:kbe_runbook:2:" + "b".repeat(64) + ":2";
        var request = request("@block:" + ref + " 查手册 502");
        request.setRun(new OrchestrationRun("fixed-block"));
        request.setRetrievalOnly(true);
        assertThat(AssistantTools.guardSelectedBlock(request)).isTrue();
        when(knowledge.read(17L, ref, null, "CURRENT", null, null)).thenReturn(Map.of(
                "blockRef", ref, "content", "Unique section", "status", "HIT", "coverage", "COMPLETE"));
        when(knowledge.permitsReuse(17L, ref, null, null)).thenReturn(true);
        var prepared = bridge.prepare(request);
        assertThat(prepared.reference()).contains(ref, "Unique section");
        assertThat(prepared.reviewOnly()).isFalse();
        var history = new java.util.ArrayList<Message>();
        history.add(UserMessage.builder().metadata(Map.of(ContinuationPayload.REFERENCE, "site records and knowledge"))
                .text("Selected section\n" + prepared.reference()).build());
        bridge.revalidateReferences(request, history);
        assertThat(bridge.reviewAnswer(request, "supported answer")).isEqualTo(new GuardedAnswer.Text("supported answer"));
        when(knowledge.permitsReuse(17L, ref, null, null)).thenReturn(false);
        assertThat(ReviewFactsTest.values(bridge.reviewAnswer(request, "stale excerpt"))).doesNotContain("stale excerpt");
        assertThat(tool(prepared, "readKnowledgeBlock").call("{\"blockRef\":\"local:other\"}")).contains("RESTRICTED");
        verify(knowledge, never()).retrieve(any(), any(), any(), anyInt(), any());
        verifyNoInteractions(external, site);
    }

    @Test
    void cancelledTurnCannotStartOrPublishARead() {
        var request = request("昨天有告警吗");
        var run = new OrchestrationRun();
        request.setRun(run);
        run.cancel();
        assertThatThrownBy(() -> bridge.prepare(request)).isInstanceOf(CancellationException.class);
        verifyNoInteractions(knowledge, site, evidence);
    }
}
