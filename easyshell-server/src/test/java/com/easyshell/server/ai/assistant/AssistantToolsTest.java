package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.evidence.ChatEvidence;
import com.easyshell.server.ai.knowledge.KnowledgeSearchService;
import com.easyshell.server.ai.knowledge.SessionMaterials;
import com.easyshell.server.ai.knowledge.external.ExternalKnowledge;
import com.easyshell.server.ai.ops.AiOpsIncidentContext;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.orchestrator.TokenEstimator;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.service.ChatModelFactory;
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
    private final AiOpsIncidentContext incidents = mock(AiOpsIncidentContext.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final AgenticConfigService config = mock(AgenticConfigService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final ProjectKnowledgeService projects = mock(ProjectKnowledgeService.class);
    private final SessionMaterials materials = mock(SessionMaterials.class);
    private final ExternalKnowledge external = mock(ExternalKnowledge.class);
    private final AssistantTools bridge = new AssistantTools(site, new TurnKnowledge(knowledge, projects, materials, external), evidence, json, incidents,
            new ReferenceBudget(models, config, new TokenEstimator(config)),
            new com.easyshell.server.config.I18nConfig().messageSource(), "Asia/Shanghai");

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
        request.setReviewOnly(bridge.prepare(request).reviewOnly());
        assertThat(bridge.reviewAnswer(request, "AI 已修复 9 起。"))
                .contains("2026-12-14", "Asia/Shanghai", "新发 7 起", "失败 5 起", "中断 2 起",
                        "修复尝试 0 次", "无法确认").doesNotContain("AI 已修复", "9 起");
        request.setRun(new OrchestrationRun("second"));
        assertThat(bridge.reviewAnswer(request, "AI 已修复 9 起。"))
                .contains("不足以核实").doesNotContain("新发 7 起", "9 起");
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
        var tools = bridge.prepare(request);
        request.setReviewOnly(tools.reviewOnly());
        tool(tools, "searchSiteRecords").call("{}");
        when(site.read(17L, "ops:22")).thenReturn(Map.of("domain", "OPS_INCIDENT", "ref", "ops:22",
                "status", "RECOVERED", "investigationStatus", "FAILED", "coverage", "PARTIAL",
                "repairAttempts", List.of(Map.of("state", "NOT_VERIFIED"))));
        tool(tools, "readSiteRecord").call("{\"ref\":\"ops:22\"}");
        var answer = bridge.reviewAnswer(request, "AI 已修复 77 起，全部成功。");
        assertThat(answer).containsOnlyOnce("2026-12-12").contains("6", "2", "1", "ops:22", "RECOVERED",
                "FAILED", "0", "部分").doesNotContain("77", "全部成功");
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
        assertThat(answer).contains("ops:82", "2026-12-13 01:02:03 +08:00", "01:04:05", "cpu 93 % > 90 %",
                "877", "operator", "approver", "SUCCEEDED", "NOT_VERIFIED", "cpu 13", "01:05:06",
                "无法确认当前状态", "ops:81").doesNotContain("sukcesem");
    }

    @Test
    void unresolvedOrdinalAndMissingCountsNeverBecomeZeroOrAnInferredOutcome() {
        var request = request("第二条呢？");
        request.setRun(new OrchestrationRun("missing"));
        request.setReviewOnly(bridge.prepare(request).reviewOnly());
        assertThat(bridge.reviewAnswer(request, "已修复。")).contains("哪一条").doesNotContain("已修复");
        request.setRun(new OrchestrationRun("partial"));
        request.getRun().reviewFacts().observe("SITE", Map.of("domain", "OPS_INCIDENT", "zone", "UTC",
                "basis", "AFFECTED_IN_PERIOD", "coverage", "PARTIAL", "from", "2026-12-11T00:00:00Z",
                "toExclusive", "2026-12-12T00:00:00Z", "counts", java.util.Collections.singletonMap("total", null)), "UTC");
        assertThat(bridge.reviewAnswer(request, "无异常，已恢复 0 起。")).contains("部分").doesNotContain("恢复", "0");
    }

    @Test
    void hostInventoryIsASubjectUnlessTheUserSuppliesAnExplicitIdentity() {
        var inventory = SiteQuestion.parse("What is the current host inventory?", null);
        assertThat(inventory.topic()).isEqualTo(SiteTopic.HOST);
        assertThat(inventory.host()).isNull();
        assertThat(SiteQuestion.parse("Is the host online?", null).host()).isNull();
        assertThat(SiteQuestion.parse("Current host inventory for host node-7", null).host()).isEqualTo("node-7");
        assertThat(SiteQuestion.parse("Compare host:inventory yesterday", null).host()).isEqualTo("inventory");
        assertThat(SiteQuestion.parse("Show alerts for host `offline`", null).host()).isEqualTo("offline");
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
                && Map.of("kind", "YESTERDAY").equals(q.get("period"))), eq("America/New_York"), any())).thenReturn(value);
        var prepared = bridge.prepare(request);
        assertThat(prepared.reviewOnly()).isTrue();
        assertThat(json.readTree(prepared.reference()).at("/0/counts/started").intValue()).isEqualTo(7);
        assertThat(prepared.callbacks()).extracting(t -> t.getToolDefinition().name()).containsExactlyInAnyOrder(
                "searchSiteRecords", "readSiteRecord", "searchKnowledge", "readKnowledgeBlock");
        when(site.read(17L, "ops:42")).thenReturn(Map.of("ref", "ops:42", "status", "RECOVERED"));
        var detail = tool(prepared, "readSiteRecord");
        assertThat(detail.getToolDefinition().inputSchema()).doesNotContain("userId", "sessionId", "targetAgentIds");
        assertThat(detail.call("{\"ref\":\"ops:42\"}")).contains("RECOVERED");
        assertThat(request.getToolContext()).isSameAs(bound);
        verify(evidence).record(request, "SITE", value);
        verify(evidence).record(same(request), eq("DETAIL"), any());
        verifyNoInteractions(knowledge, incidents);
    }

    @ParameterizedTest
    @CsvSource({
            "昨天做了几次修复？,YESTERDAY,ACTIVITY_IN_PERIOD",
            "昨天新报的 AI 运维告警都修复了吗？,YESTERDAY,STARTED_IN_PERIOD",
            "2026年12月14日新报的告警后来怎么样了？,2026-12-14,STARTED_IN_PERIOD",
            "昨天受影响的故障有哪些？,YESTERDAY,AFFECTED_IN_PERIOD",
            "How many repair attempts yesterday?,YESTERDAY,ACTIVITY_IN_PERIOD",
            "最近 24 小时的告警,LAST_24_HOURS,STARTED_IN_PERIOD",
            "今日のアラート,TODAY,STARTED_IN_PERIOD",
            "Quelles alertes hier ?,YESTERDAY,STARTED_IN_PERIOD",
            "昨天怎么样？,YESTERDAY,STARTED_IN_PERIOD"
    })
    void sendsOnlyTypedFiltersWithTheRightCalendarAndBasis(String text, String period, String basis) {
        var request = request(text);
        request.setViewerZone("Asia/Kathmandu");
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(Map.of("coverage", "COMPLETE"));
        assertThat(bridge.prepare(request).reviewOnly()).isTrue();
        var expected = period.startsWith("20") ? Map.of("kind", "DATE", "date", period) : Map.of("kind", period);
        verify(site).searchForTurn(eq(17L), argThat(q -> expected.equals(q.get("period")) && basis.equals(q.get("basis"))
                && List.of("OPS_INCIDENT").equals(q.get("domains")) && !q.containsKey("host")), eq("Asia/Kathmandu"), any());
    }

    @Test
    void sessionAttachmentsRequireAnExplicitRequestAndAreNotASiteKnowledgeSource() {
        var request = request("查一下会话里的资料，网关怎么排查？");
        assertThat(AssistantTools.retrievalOnly(request)).isTrue();
        var scoped = bridge.prepare(request);
        when(materials.search(17L, "ordinary", "502", 5))
                .thenReturn(Map.of("items", List.of(Map.of("blockRef", "project:abc"))));
        assertThat(tool(scoped, "searchKnowledge").call("{\"query\":\"502\"}")).contains("project:abc");
        assertThat(tool(scoped, "readKnowledgeBlock").call("{\"blockRef\":\"local:other\"}")).contains("RESTRICTED");
        var next = bridge.prepare(request("Hello"));
        assertThat(tool(next, "readKnowledgeBlock").call("{\"blockRef\":\"project:abc\"}")).contains("RESTRICTED");
        verify(materials).search(17L, "ordinary", "502", 5);
        verifyNoMoreInteractions(materials);
        verifyNoInteractions(knowledge, projects);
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
    void modelCannotBroadenAFirstPersonReviewOrInjectAnUnrelatedDetail() {
        var request = request("What did I do yesterday?");
        when(site.searchForTurn(eq(17L), argThat(q -> "ME".equals(q.get("operatorFilter"))),
                anyString(), any())).thenReturn(Map.of("coverage", "COMPLETE", "items", List.of(Map.of("ref", "ops:4"))));
        var prepared = bridge.prepare(request);
        var search = tool(prepared, "searchSiteRecords");
        assertThat(search.call("{\"operatorFilter\":\"ALL\"}")).contains("OPERATOR_FILTER_MISMATCH");
        assertThat(search.call("{\"operatorFilter\":\"SPECIFIC\",\"filters\":{\"operatorId\":18}}"))
                .contains("OPERATOR_FILTER_MISMATCH");
        var detail = tool(prepared, "readSiteRecord");
        assertThat(detail.call("{\"ref\":\"ops:8\"}")).contains("SEARCH_MY_RECORDS_FIRST");
        when(site.read(17L, "ops:4")).thenReturn(Map.of("ref", "ops:4", "nextRef", "ops:4~next"));
        when(site.read(17L, "ops:4~next")).thenReturn(Map.of("ref", "ops:4", "status", "RECOVERED"));
        assertThat(detail.call("{\"ref\":\"ops:4\"}")).contains("ops:4~next");
        assertThat(detail.call("{\"ref\":\"ops:4~next\"}")).contains("RECOVERED");
        verify(site).searchForTurn(eq(17L), anyMap(), anyString(), any());
        verify(site).read(17L, "ops:4");
        verify(site).read(17L, "ops:4~next");
        verifyNoMoreInteractions(site);
    }

    @Test
    void ordinalsInAProcedureMustNotOpenAnIncidentOrSuppressTheAnswer() {
        for (var text : List.of("What is the first step in the manual?", "Look up the second chapter in the handbook",
                "手册里第二条建议是什么？", "@knowledge:kb_team Show the second one.")) {
            var request = request(text);
            assertThat(AssistantTools.retrievalOnly(request)).as(text).isTrue();
            assertThat(bridge.prepare(request).reviewOnly()).as(text).isFalse();
        }
        assertThat(bridge.prepare(request("What is the first step?")).reviewOnly()).isFalse();
        assertThat(bridge.prepare(request("What should I do first?")).reviewOnly()).isFalse();
        assertThat(bridge.prepare(request("Just a second!")).reviewOnly()).isFalse();
        verifyNoInteractions(site, evidence);
        var bare = request("What about the second one?");
        assertThat(bridge.prepare(bare).reviewOnly()).isFalse();
        when(evidence.lastAnswerHasList(bare)).thenReturn(true);
        assertThat(bridge.prepare(bare).reviewOnly()).isTrue();
        verify(evidence).previousRef(bare, 2, false);
        assertThat(bridge.prepare(request("What about the second record?")).reviewOnly()).isTrue();
        verify(evidence, times(2)).previousRef(any(), eq(2), eq(false));
    }

    @Test
    void independentReviewDefaultsToTheRecordedGenerationAndExplicitComparisonStaysIndependent() {
        var request = request("昨天也有告警吗？");
        request.setIncidentRef("ops:77");
        when(site.read(17L, "ops:77")).thenReturn(Map.of("ref", "ops:77", "hostId", "a", "generation", 4L));
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(Map.of("coverage", "COMPLETE"));
        var prepared = bridge.prepare(request);
        assertThat(prepared.reviewOnly()).isTrue();
        verify(site).searchForTurn(eq(17L), argThat(q -> "a".equals(q.get("host"))
                && Long.valueOf(4).equals(q.get("generation"))), anyString(), any());
        tool(prepared, "searchSiteRecords").call("{\"host\":\"b\"}");
        verify(site).searchForTurn(eq(17L), argThat(q -> "b".equals(q.get("host"))
                && !q.containsKey("generation")), anyString(), any());
    }

    @Test
    void aPrivatePinRequestDoesNotPrefetchDocumentsIntoAnActionTurn() {
        for (var text : List.of("Remember these project notes", "请记住部署指南")) {
            var turn = request(text);
            assertThat(AssistantTools.retrievalOnly(turn)).isFalse();
            assertThat(AssistantTools.asksForDocumentSkill(turn)).isFalse();
            assertThat(bridge.prepare(turn).reference()).isEmpty();
        }
        verifyNoInteractions(materials, projects, site, knowledge);
    }

    @Test
    void theManualEditorIsNotAHandbookButDocumentAndHistoryQuestionsStillNarrowTheTurn() {
        for (var text : List.of("Open the manual operations plan editor", "I want manual setup",
                "Create an operations plan now", "现在请帮我新建运维计划")) {
            assertThat(AssistantTools.retrievalOnly(request(text))).as(text).isFalse();
            assertThat(AssistantTools.asksForHistory(text)).as(text).isFalse();
        }
        for (var text : List.of("See the manual for this operations plan", "Lookup manual setup in the handbook",
                "Read the manual", "Search the manual setup guide")) {
            assertThat(AssistantTools.retrievalOnly(request(text))).as(text).isTrue();
        }
        assertThat(AssistantTools.asksForHistory("Which operations plans are enabled now?")).isTrue();
        assertThat(AssistantTools.asksForHistory("现在有哪些运维计划？")).isTrue();
    }

    @Test
    void currentCanQualifyASelectedHostWithoutRequestingExistingRecords() {
        for (var text : List.of("帮我给当前选中的主机建一个运维计划，CPU 持续过高就提醒我。", "給當前這台主機安排一次安全調查。",
                "能帮我给当前主机准备一份运维计划吗？", "给当前主机做个安全调查，看看有没有异常登录。",
                "给当前选中的这两台主机建一个运维计划。", "請替目前選擇的三台伺服器新建一個維運計畫。",
                "给当前主机做个安全调查，查看有没有异常登录。",
                "I'd like an operations plan for the current host, alert me when CPU exceeds 80%.",
                "Run a security scan today", "今天请发起一次安全调查", "Create an operations plan today",
                "Run a security scan today and show me any suspicious logins on the current host",
                "Create an operations plan today and notify me when CPU usage exceeds 80%",
                "Can we set up an operations plan for the current server?",
                "I'd like a security investigation on the currently selected hosts.")) {
            assertThat(AssistantTools.asksForHistory(text)).as(text).isFalse();
            assertThat(bridge.prepare(request(text)).reviewOnly()).as(text).isFalse();
        }
        verifyNoInteractions(site, evidence);
        for (var text : List.of("当前主机有哪些运维计划？", "列出当前选中主机的运维计划。", "当前主机昨天做了什么安全调查？",
                "当前选中的这两台主机有运维计划吗？", "When did the current host's security investigation finish?",
                "当前选中的 3 台主机，列出它们的运维计划。", "查看当前选中主机的安全调查。",
                "Show the results of the last security scan", "查看最近一次安全调查的结果",
                "Run a security scan today and show the last security scan", "Run a security scan yesterday",
                "Which operations plans are enabled for the current host?",
                "What is the status of the security investigation on the currently selected hosts?",
                "Show all operations plans for the current server.", "Current host inventory", "当前主机有运维计划吗？")) {
            assertThat(AssistantTools.asksForHistory(text)).as(text).isTrue();
        }
    }

    @Test
    void aDelayedSubscriptionKeepsTheAdmittedDayForEligibilityAndRelativeReads() {
        var admitted = Clock.fixed(Instant.parse("2026-12-15T15:59:59Z"), ZoneId.of("Asia/Shanghai"));
        var original = request("Run a security scan today (2026-12-15)");
        original.setAdmissionCalendar(admitted);
        assertThat(AssistantTools.asksForHistory(original.getUserMessage(), admitted)).isFalse();
        assertThat(bridge.prepare(original.subscriptionCopy()).reviewOnly()).isFalse();

        var review = request("今天的运维告警有几起？");
        review.setAdmissionCalendar(admitted);
        review.setRun(new OrchestrationRun("review"));
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(Map.of("coverage", "COMPLETE"));
        assertThat(bridge.prepare(review).reviewOnly()).isTrue();
        verify(site).searchForTurn(eq(17L), argThat(query -> Map.of("kind", "TODAY").equals(query.get("period"))),
                eq("Asia/Shanghai"), eq(admitted.instant()));
    }

    @Test
    void signedRegionUsesTheEntireIdentifierForTheAdmittedDate() {
        var instant = Instant.parse("2026-12-15T16:30:00Z");
        for (var date : List.of("2026-12-15", "2026-12-16")) {
            var text = "Run a security scan today (" + date + ") in Etc/GMT-14.";
            var selected = AssistantTools.viewerCalendar(text, "UTC", "America/New_York").getZone();
            assertThat(selected).isEqualTo(ZoneId.of("Etc/GMT-14"));
            var admitted = Clock.fixed(instant, selected);
            var turn = request(text);
            turn.setAdmissionCalendar(admitted);
            boolean mismatch = date.equals("2026-12-15");
            assertThat(AssistantTools.asksForHistory(text, admitted)).isEqualTo(mismatch);
            assertThat(bridge.prepare(turn).reviewOnly()).isEqualTo(mismatch);
        }
    }

    @Test
    void explicitZoneMatchesACompleteRegionAndNeverAValidPrefixOfAnUnknownToken() {
        for (var name : ZoneId.getAvailableZoneIds()) {
            if (name.contains("/")) {
                assertThat(AssistantTools.viewerCalendar("时区：" + name + "。", "UTC", "UTC").getZone().getId())
                        .as(name).isEqualTo(name);
            }
        }
        for (var text : List.of("Etc/GMT+99", "Etc/GMT-14more", "America/New_York-other", "UTC+05:45",
                "not-UTC", "region/Asia/Shanghai", "Etc/GMT-14/invalid")) {
            assertThat(AssistantTools.viewerCalendar(text, "Asia/Tokyo", "UTC").getZone().getId())
                    .as(text).isEqualTo("Asia/Tokyo");
        }
    }

    @Test
    void aDateOnANewActionMustAgreeWithTheViewerCalendar() {
        var clock = Clock.fixed(Instant.parse("2026-12-15T16:30:00Z"), ZoneId.of("Asia/Shanghai"));
        var newYork = clock.withZone(ZoneId.of("America/New_York"));
        assertThat(SiteQuestion.parse("Run a security scan today (2026-12-15)", null, newYork).history()).isFalse();
        for (var text : List.of("Run a security scan today (2026-12-16)",
                "Today (2026-12-16), create an operations plan for the currently selected hosts",
                "今天（2026年12月16日）请发起一次安全调查", "今日新建一個維運計畫（2026/12/16）",
                "今天发起一次安全扫描（2026-12-16），查看有没有异常登录。")) {
            var question = SiteQuestion.parse(text, null, clock);
            assertThat(question.period()).as(text).isEqualTo("2026-12-16");
            assertThat(question.history()).as(text).isFalse();
            assertThat(SiteQuestion.parse(text, null, newYork).history()).as(text).isTrue();
        }
        for (var text : List.of("Run a security scan today (2026-12-15)", "Run a security scan on 2026-12-15",
                "Run a security scan today (2026-02-30)", "Run a security scan today (2026-12-16) and yesterday",
                "Run a security scan today (2026-12-16) and review last week's alerts",
                "Run a security scan today (2026-12-16) and list all completed security scans",
                "今天发起安全调查（2026-12-16），复盘之前的结果", "今天发起安全调查（2026-12-16），查看过去24小时的记录",
                "今天发起一次安全调查（2026-12-16），列出2026-12-15的记录", "2026年12月16日的安全调查")) {
            assertThat(SiteQuestion.parse(text, null, clock).history()).as(text).isTrue();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "Run a security scan today and show the last 3 scans, SECURITY_SCAN",
            "Run a security scan today and show the last three investigations, SECURITY_SCAN",
            "Create an operations plan today and list all existing plans, OPS_PLAN",
            "今天发起一次安全调查并列出最近三次扫描, SECURITY_SCAN",
            "今天建立一個維運計畫並顯示最近的計畫, OPS_PLAN",
            "Run a security scan today and list all completed security scans, SECURITY_SCAN",
            "Run a security scan today and show all completed scans, SECURITY_SCAN",
            "Run a security scan today and list all operations plans, OPS_PLAN",
            "List all operations plans and run a security scan today, OPS_PLAN",
            "Create an operations plan and check the status of security investigations, SECURITY_SCAN",
            "Create an operations plan and display completed security investigations, SECURITY_SCAN",
            "Show the last security scan report, SECURITY_REPORT",
            "List security investigation reports and create an operations plan, SECURITY_REPORT",
            "今天发起安全调查并列出所有已完成的安全调查, SECURITY_SCAN",
            "今天发起安全调查并列出所有已完成的调查, SECURITY_SCAN",
            "新建运维计划并显示最近一次安全扫描的报告, SECURITY_REPORT",
            "查看上次安全調查報告, SECURITY_REPORT"
    })
    void anIndependentRecordLookupTakesPrecedenceOverANewAction(String text, SiteTopic expected) {
        assertThat(AssistantTools.asksForHistory(text)).as(text).isTrue();
        assertThat(SiteQuestion.parse(text, null).topic()).isEqualTo(expected);
        assertThat(bridge.prepare(request(text)).reviewOnly()).isTrue();
    }

    @Test
    void anActionPrefixCannotExemptAFreeFormReferenceFromTheReadCeiling() {
        for (var prompt : List.of("Run a search for the deployment guide", "Please start a lookup for proxy 502",
                "执行一次检索", "请发起一次查询", "Start the repair guide")) {
            assertThat(SiteQuestion.parse(prompt, null).explicitAction()).as(prompt).isFalse();
            assertThat(AssistantTools.retrievalOnly(request(prompt))).as(prompt).isTrue();
            assertThat(AssistantTools.requiresSeparateTurn(prompt)).as(prompt).isTrue();
        }
        for (var text : List.of("Start a security investigation", "执行修复", "按上次处理")) {
            assertThat(SiteQuestion.parse(text, null).explicitAction()).as(text).isTrue();
            assertThat(AssistantTools.retrievalOnly(request(text))).as(text).isFalse();
            assertThat(AssistantTools.restrictMaterialBatch(request(text), List.of("sendNotification", "searchKnowledge")))
                    .as(text).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Run a search for the deployment guide", "请解释部署指南", "Summarize the deployment Skill"})
    void implicitCatalogQuestionsAreRetrievalOnlyAndExcludeOtherSelections(String prompt) {
        var turn = request(prompt);
        assertThat(AssistantTools.asksForDocumentSkill(turn)).isTrue();
        assertThat(AssistantTools.retrievalOnly(turn)).isTrue();
        turn.setConnectorId("corp");
        assertThat(AssistantTools.asksForDocumentSkill(turn)).isFalse();
        assertThat(AssistantTools.asksForDocumentSkill(request("@knowledge:kb_main " + prompt))).isFalse();
    }

    @Test
    void firstPersonLimitsTheOperatorButAskingForHelpDoesNot() {
        for (var text : List.of("我昨天做了什么？", "昨天我处理过什么故障？", "What did I do yesterday?")) {
            var question = SiteQuestion.parse(text, null);
            assertThat(question.history()).as(text).isTrue();
            assertThat(question.operatorFilter()).as(text).isEqualTo("ME");
        }
        assertThat(SiteQuestion.parse("帮我看看昨天全站的告警", null).operatorFilter()).isNull();
    }

    @Test
    void explicitComparisonAndSelfFilterAreNotSilentlyExpandedToAllOperators() {
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(Map.of("coverage", "COMPLETE"));
        assertThat(bridge.prepare(request("DB-B 昨晚也这样吗？")).reviewOnly()).isTrue();
        verify(site).searchForTurn(eq(17L), argThat(q -> "DB-B".equals(q.get("host"))), anyString(), any());
        assertThat(bridge.prepare(request("昨天我负责的告警有几条？")).reviewOnly()).isTrue();
        verify(site).searchForTurn(eq(17L), argThat(q -> "ME".equals(q.get("operatorFilter")) && !q.containsKey("operatorId")),
                anyString(), any());
    }

    @Test
    void toolCanNarrowToOneHostGenerationPlanAndOperatorInAnExplicitRange() {
        var prepared = bridge.prepare(request("查一查处理记录"));
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(Map.of("coverage", "COMPLETE"));
        var result = tool(prepared, "searchSiteRecords").call("""
                {"period":"2026-12-11..2026-12-15","host":"edge","operatorFilter":"SPECIFIC",
                 "filters":{"operatorId":18,"planId":9,"generation":2}}
                """);
        assertThat(result).contains("COMPLETE");
        verify(site).searchForTurn(eq(17L), argThat(q -> Map.of("kind", "RANGE", "from", "2026-12-11",
                "toExclusive", "2026-12-15").equals(q.get("period")) && Long.valueOf(18).equals(q.get("operatorId"))
                && Long.valueOf(9).equals(q.get("planId")) && Long.valueOf(2).equals(q.get("generation"))),
                eq("Asia/Shanghai"), any());
    }

    @Test
    void followUpUsesTheDisplayedObjectAndDoesNotReplaceRevokedReferences() {
        var request = request("第二条的审批是谁做的？");
        when(evidence.previousRef(request, 2, false)).thenReturn("ops:22");
        when(site.read(17L, "ops:22")).thenThrow(new BusinessException(403, "private reason"));
        var response = bridge.prepare(request);
        assertThat(response.reference()).contains("RESTRICTED").doesNotContain("private reason", "started");
        assertThat(tool(response, "readSiteRecord").call("{\"ref\":\"ops:23\"}")).contains("ORDINAL");
        verify(site).read(17L, "ops:22");
        verifyNoMoreInteractions(site);
        var missing = bridge.prepare(request("第五个呢"));
        assertThat(missing.reference()).contains("AMBIGUOUS_REFERENCE");
        assertThat(tool(missing, "readSiteRecord").call("{\"ref\":\"ops:5\"}")).contains("ORDINAL");
        assertThat(tool(missing, "searchSiteRecords").call("{}")).contains("ORDINAL");
        verifyNoMoreInteractions(site);
    }

    @Test
    void continuationCannotChangeTheDisplayedCalendarOrDropFiltersInSupplementalCalls() {
        var request = request("继续");
        request.setViewerZone("America/New_York");
        when(evidence.previousQuery(request)).thenReturn(new ChatEvidence.PriorQuery("OPS_INCIDENT",
                "ACTIVITY_IN_PERIOD", "2026-12-12", "Asia/Shanghai", "edge", 4L, 7L, null, null, "ALL", null));
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(Map.of(
                "coverage", "COMPLETE", "items", List.of(Map.of("ref", "ops:7"))));
        var prepared = bridge.prepare(request);
        var search = tool(prepared, "searchSiteRecords");
        for (var override : List.of("{\"period\":\"YESTERDAY\"}", "{\"host\":\"*\"}", "{\"domain\":\"TASK\"}",
                "{\"basis\":\"STARTED_IN_PERIOD\"}", "{\"filters\":{\"generation\":4}}")) {
            assertThat(search.call(override)).contains("CONTINUATION_SCOPE_MISMATCH");
        }
        assertThat(search.call("{\"limit\":2}")).contains("ops:7");
        var detail = tool(prepared, "readSiteRecord");
        assertThat(detail.call("{\"ref\":\"ops:8\"}")).contains("CONTINUATION_SCOPE_MISMATCH");
        when(site.read(17L, "ops:7")).thenReturn(Map.of("ref", "ops:7", "status", "RECOVERED"));
        assertThat(detail.call("{\"ref\":\"ops:7\"}")).contains("RECOVERED");
        verify(site, times(2)).searchForTurn(eq(17L), argThat(q -> "edge".equals(q.get("host"))
                && Long.valueOf(4).equals(q.get("generation")) && Long.valueOf(7).equals(q.get("planId"))
                && "ACTIVITY_IN_PERIOD".equals(q.get("basis"))
                && Map.of("kind", "DATE", "date", "2026-12-12").equals(q.get("period"))), eq("Asia/Shanghai"), any());
        verify(site).read(17L, "ops:7");
        verifyNoMoreInteractions(site);
    }

    @Test
    void ordinalReviewCannotAcquireOtherListsOrDetailsButCanReadItsOwnNextPage() {
        var request = request("第二条呢？");
        request.setRun(new OrchestrationRun("ordinal"));
        when(evidence.previousRef(request, 2, false)).thenReturn("ops:6");
        when(site.read(17L, "ops:6")).thenReturn(Map.of("ref", "ops:6", "domain", "OPS_INCIDENT",
                "coverage", "PARTIAL", "status", "RECOVERED", "investigationStatus", "INTERRUPTED",
                "repairAttempts", List.of(), "nextRef", "ops:6~page"));
        when(site.read(17L, "ops:6~page")).thenReturn(Map.of("ref", "ops:6", "domain", "OPS_INCIDENT",
                "coverage", "COMPLETE", "status", "RECOVERED", "investigationStatus", "INTERRUPTED",
                "repairAttempts", List.of(Map.of("state", "VERIFIED"))));
        var prepared = bridge.prepare(request);
        request.setReviewOnly(prepared.reviewOnly());
        var detail = tool(prepared, "readSiteRecord");
        assertThat(tool(prepared, "searchSiteRecords").call("{\"period\":\"2026-12-15\"}")).contains("ORDINAL");
        assertThat(detail.call("{\"ref\":\"ops:1\"}")).contains("ORDINAL");
        assertThat(detail.call("{\"ref\":\"ops:6~other\"}")).contains("ORDINAL");
        assertThat(detail.call("{\"ref\":\"ops:6~page\"}")).contains("VERIFIED");
        verify(site).read(17L, "ops:6");
        verify(site).read(17L, "ops:6~page");
        verifyNoMoreInteractions(site);
        verify(evidence, times(2)).record(same(request), eq("DETAIL"), any());
        verify(evidence, never()).record(same(request), eq("SITE"), any());
        assertThat(bridge.reviewAnswer(request, "ops:1")).contains("ops:6", "复测通过 1 条").doesNotContain("ops:1");
        when(site.read(17L, "ops:6")).thenThrow(new BusinessException(403, "withdrawn"));
        assertThat(bridge.reviewAnswer(request, "ops:6")).doesNotContain("ops:6", "复测通过", "withdrawn");
    }

    @Test
    void noCapabilityOrPrefetchForDisabledToolsUntrustedSourceOrMismatchedIdentity() {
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
        verifyNoInteractions(site, evidence, knowledge, incidents, models);
    }

    @Test
    void localKeywordSearchSurvivesLowBudgetAndCannotEscapeAnExplicitSelection() {
        var request = request("@knowledge:kb_ops 网关 502 手册");
        when(models.getContextWindowSize(null)).thenReturn(8000);
        when(config.getDouble(anyString(), anyDouble())).thenAnswer(i -> i.getArgument(1));
        request.setHistory(List.of(new UserMessage("x".repeat(18_000))));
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
        request.setConnectorId("corp");
        assertThatThrownBy(() -> bridge.prepare(request)).isInstanceOf(BusinessException.class);
        request.setUserMessage("查公司手册 502");
        request.setExecutionMode(ChatExecutionMode.PLAN);
        assertThatThrownBy(() -> bridge.prepare(request)).isInstanceOf(BusinessException.class);
        request.setExecutionMode(ChatExecutionMode.BUILD);
        verifyNoInteractions(external);
        request.setRun(new OrchestrationRun("direct"));
        request.setRetrievalOnly(true);
        var hit = Map.of("connectorId", "corp", "blockRef", "external:visible", "snippet", "allowed excerpt");
        when(external.lookup(request)).thenReturn(Map.of("status", "HIT", "items", List.of(hit)));
        when(knowledge.permitsReuse(17L, "external:visible", null, "corp")).thenReturn(true, true, false);
        var prepared = bridge.prepare(request);
        var search = tool(prepared, "searchKnowledge");
        assertThat(search.call("{\"query\":\"copied from system message\"}")).contains("allowed excerpt")
                .doesNotContain("copied from system message");
        assertThat(search.call("{\"query\":\"502\"}")).contains("allowed excerpt");
        assertThat(search.call("{\"query\":\"502\"}")).contains("EXTERNAL_VERSION_UNAVAILABLE")
                .doesNotContain("allowed excerpt");
        assertThat(tool(prepared, "readKnowledgeBlock").call("{\"blockRef\":\"external:other\"}"))
                .contains("RESTRICTED");
        verify(external).lookup(request);
        verifyNoMoreInteractions(external);
        verify(knowledge, never()).retrieve(any(), any(), any(), anyInt(), any());
        verifyNoInteractions(site);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changingSharedFieldsInvalidatesPrefetchAndNativeResultsBeforeTheNextInference(boolean removed) throws Exception {
        var request = request("2026-12-14 的任务有多少？");
        request.setRun(new OrchestrationRun("selection"));
        var record = Map.<String, Object>of("ref", "task:12", "title", "formerly visible", "status", "PENDING");
        var page = Map.<String, Object>of("domain", "TASK", "zone", "UTC", "basis", "STARTED_IN_PERIOD",
                "from", "2026-12-14T00:00:00Z", "toExclusive", "2026-12-15T00:00:00Z",
                "coverage", "COMPLETE", "items", List.of(record), "counts", Map.of("total", 909));
        when(site.searchForTurn(eq(17L), argThat(q -> List.of("TASK").equals(q.get("domains"))), anyString(), any()))
                .thenReturn(page);
        var prepared = bridge.prepare(request);
        request.setReviewOnly(prepared.reviewOnly());
        assertThat(bridge.reviewAnswer(request, "model")).contains("909");
        var history = new java.util.ArrayList<Message>();
        history.add(UserMessage.builder().metadata(Map.of(ContinuationPayload.REFERENCE, "site records and knowledge"))
                .text("User-selected records\n" + prepared.reference()).build());
        history.add(ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                "call-task", "searchSiteRecords", json.writeValueAsString(page)))).build());
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("formerly visible");
        var changed = new java.util.LinkedHashMap<>(page);
        changed.put("items", List.of(removed ? Map.of("ref", "task:12", "status", "PENDING")
                : Map.of("ref", "task:12", "title", "replacement", "status", "PENDING")));
        when(site.searchForTurn(eq(17L), anyMap(), anyString(), any())).thenReturn(changed);
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("call-task", "MATERIAL_UNAVAILABLE")
                .doesNotContain("formerly visible", "replacement");
        assertThat(bridge.reviewAnswer(request, "909")).doesNotContain("909");
    }

    @Test
    void compactCohortChecksEveryItemAndTheFullCountsEvenWhenTheVisibleIdsDoNotChange() {
        var request = request("2026-12-14 的运维告警都修复了吗");
        request.setRun(new OrchestrationRun("compacted"));
        var page = new java.util.LinkedHashMap<String, Object>(Map.of(
                "domain", "OPS_INCIDENT", "basis", "STARTED_IN_PERIOD", "zone", "Asia/Shanghai",
                "from", "2026-12-13T16:00:00Z", "toExclusive", "2026-12-14T16:00:00Z",
                "items", List.of(Map.of("ref", "ops:7", "title", "x".repeat(12_000), "verifiedAttempts", 0)),
                "counts", Map.of("started", 71, "recoveredInPeriodAmongStarted", 3)));
        when(site.searchForTurn(anyLong(), anyMap(), anyString(), any())).thenReturn(page);
        var prepared = bridge.prepare(request);
        request.setReviewOnly(prepared.reviewOnly());
        assertThat(prepared.reference()).contains("truncated", "ops:7").doesNotContain("verifiedAttempts");
        var history = new java.util.ArrayList<Message>();
        history.add(UserMessage.builder().metadata(Map.of(ContinuationPayload.REFERENCE, "site records and knowledge"))
                .text("Site evidence\n" + prepared.reference()).build());
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("ops:7");
        assertThat(bridge.reviewAnswer(request, "")).contains("71");
        page.put("items", List.of(Map.of("ref", "ops:7", "title", "x".repeat(12_000), "verifiedAttempts", 1)));
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("MATERIAL_UNAVAILABLE").doesNotContain("ops:7");
        assertThat(bridge.reviewAnswer(request, "")).doesNotContain("71");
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
        assertThat(bridge.reviewAnswer(request, "verified")).doesNotContain("ops:7", "verified");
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
        bridge.prepare(request);
        assertThat(AssistantTools.guardExternalAnswer(request)).isTrue();
        assertThat(bridge.reviewAnswer(request, "guess")).doesNotContain("guess");
        var history = new java.util.ArrayList<Message>();
        history.add(ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                "read-external", "searchKnowledge", json.writeValueAsString(lookup)))).build());
        bridge.revalidateReferences(request, history);
        assertThat(bridge.reviewAnswer(request, "natural reply")).isEqualTo("natural reply");
        when(knowledge.permitsReuse(17L, "external:visible", null, "corp:2")).thenReturn(false);
        assertThat(bridge.reviewAnswer(request, "private excerpt")).contains("无法查询").doesNotContain("private excerpt");
        bridge.revalidateReferences(request, history);
        assertThat(history.toString()).contains("MATERIAL_UNAVAILABLE").doesNotContain("private excerpt");
        verify(external).lookup(request);
        verifyNoMoreInteractions(external);
    }

    @ParameterizedTest
    @CsvSource({"UNAVAILABLE,EXTERNAL_UNSAFE_QUERY,没有可发送", "UNAVAILABLE,EXTERNAL_TIMEOUT,无法查询",
            "NO_MATCH,,未返回"})
    void explicitFailuresAndConfirmedEmptyResultsHaveDifferentReplies(String status, String reason, String expected) {
        var request = request("查手册 502");
        request.setRun(new OrchestrationRun("selected-source"));
        request.setConnectorId("corp:2");
        request.setRetrievalOnly(true);
        when(external.lookup(request)).thenReturn(reason == null
                ? Map.of("status", status, "coverage", "COMPLETE", "items", List.of())
                : Map.of("status", status, "coverage", "UNAVAILABLE", "reason", reason, "items", List.of()));
        bridge.prepare(request);
        assertThat(bridge.reviewAnswer(request, "invented fact")).contains(expected).doesNotContain("invented fact");
    }

    @Test
    void anAutomaticSourceFailurePreservesLocalResultsButCannotBeTriggeredByToolArguments() {
        var turn = request("手册怎么处理 502？");
        turn.setRun(new OrchestrationRun("local-with-automatic"));
        turn.setRetrievalOnly(true);
        when(external.lookup(turn)).thenThrow(new BusinessException(504, "EXTERNAL_TIMEOUT"));
        when(knowledge.retrieve(17L, "502", null, 5, null)).thenReturn(Map.of("status", "HIT", "coverage", "COMPLETE",
                "items", List.of(Map.of("blockRef", "local:1", "title", "Local guide"))));
        var search = tool(bridge.prepare(turn), "searchKnowledge");
        assertThat(search.call("{\"query\":\"502\"}")).contains("Local guide", "PARTIAL", "EXTERNAL_TIMEOUT");
        var ordinary = request("Explain the dashboard");
        ordinary.setRun(new OrchestrationRun("no-external"));
        var local = tool(bridge.prepare(ordinary), "searchKnowledge");
        assertThat(local.call("{\"query\":\"502\"}")).contains("Local guide").doesNotContain("EXTERNAL_TIMEOUT");
        verify(external).lookup(turn);
        verifyNoMoreInteractions(external);
    }

    @Test
    void selectedRecordOverridesPriorOrdinalsButDoesNotRebindTheHost() {
        var request = request("@record:ops_plan:5 第二条呢？");
        request.setRun(new OrchestrationRun("record-source"));
        var scope = new ResourceScope("resource", ResourceType.HOST, "edge", 2, 17L, null,
                List.of(new ResourceScope.HostTarget("edge", 2)));
        var context = new AiToolContext(17L, null, "ordinary", new AiToolContext.Resource(scope));
        request.setToolContext(context);
        when(site.read(17L, "ops_plan:5")).thenReturn(Map.of("domain", "OPS_PLAN", "hostId", "other",
                "ref", "ops_plan:5", "status", "DISABLED", "asOf", "2026-12-14T08:00:00Z", "coverage", "COMPLETE"));
        assertThat(AssistantTools.requiresSeparateTurn(request.getUserMessage())).isTrue();
        assertThat(AssistantTools.retrievalOnly(request)).isTrue();
        var prepared = bridge.prepare(request);
        assertThat(prepared.reviewOnly()).isTrue();
        assertThat(prepared.reference()).contains("ops_plan:5", "other");
        assertThat(request.getToolContext()).isSameAs(context);
        verify(evidence, never()).previousRef(any(), anyInt(), anyBoolean());
        verify(site).read(17L, "ops_plan:5");
        verifyNoMoreInteractions(site);
        verifyNoInteractions(external, knowledge);
    }

    @Test
    void selectedBlockIsReadByExactRevisionAndRemainsRevocableThroughPublication() {
        var ref = "local:kbe_runbook:2:" + "b".repeat(64) + ":2";
        var request = request("@block:" + ref + " 查手册 502");
        request.setRun(new OrchestrationRun("fixed-block"));
        request.setRetrievalOnly(AssistantTools.retrievalOnly(request));
        assertThat(request.isRetrievalOnly()).isTrue();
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
        assertThat(bridge.reviewAnswer(request, "supported answer")).isEqualTo("supported answer");
        when(knowledge.permitsReuse(17L, ref, null, null)).thenReturn(false);
        assertThat(bridge.reviewAnswer(request, "stale excerpt")).doesNotContain("stale excerpt");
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
