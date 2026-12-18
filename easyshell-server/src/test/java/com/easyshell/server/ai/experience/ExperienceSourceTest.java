package com.easyshell.server.ai.experience;

import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.assistant.AssistantTools;
import com.easyshell.server.ai.assistant.TurnKnowledge;
import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.evidence.ChatEvidence;
import com.easyshell.server.ai.knowledge.KnowledgeBaseService;
import com.easyshell.server.ai.knowledge.KnowledgeSearchService;
import com.easyshell.server.ai.ops.OpsStartOrigin;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.InvestigationRef;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ExperienceSourceTest {
    private JdbcTemplate jdbc;
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AgenticConfigService config = mock(AgenticConfigService.class);
    private ExperienceSource source;
    private KnowledgeSearchService knowledge;

    @BeforeEach
    void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        var filter = new SensitiveDataFilter();
        when(config.getBoolean("ai.memory.enabled", true)).thenReturn(true);
        source = new ExperienceSource(users, config, new RepairExperienceReader(jdbc, filter),
                new ChatLessonReader(jdbc, filter));
        knowledge = new KnowledgeSearchService(jdbc, List.of(source));
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count,summary_generated)
                VALUES('ops-a',7,'personal title',1,TRUE)
                """);
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES('ops-a','assistant','personal chat')");
        jdbc.update("""
                INSERT INTO ai_session_summary(session_id,user_id,summary,pinned_at,origin_session_id)
                VALUES ('ops-a',7,'personal summary',NULL,NULL),('pin_1',7,'personal pin',CURRENT_TIMESTAMP,'ops-a')
                """);
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled)
                VALUES(99,7,1,'Gateway 网关','{"objective":"personal objective"}',TRUE)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,agent_id,
                    generation,status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(12,99,1,1,1,7,'https://test/?token=do-not-return','host-a',3,'RECOVERED','ops-a',
                    '{"metric":"status_code","value":502,"secret":"raw-evidence"}','{}','[]',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,run_id,status)
                VALUES('ops-a',99,1,12,7,'run-a','FAILED')
                """);
        jdbc.update("""
                INSERT INTO ai_ops_repair_asset(id,digest,execution_digest,execution_json,library_version)
                VALUES(55,'digest','execution','{"script":"raw-script","parameters":{"value":"private-arg"}}',4)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_repair_attempt(id,incident_id,invocation_id,plan_id,session_id,actor_id,agent_id,
                    generation,scope_revision,state,intent_json,before_json,after_json,authorization_id,
                    asset_id,job_id,receipt_at)
                VALUES(45,12,'call',99,'ops-a',7,'host-a',3,'rev','VERIFIED','{"cause":"private-arg"}','[]',
                    '[{"runId":101,"sourceKey":"private-source","target":"do-not-return"}]',733311,55,
                    'private-job',CURRENT_TIMESTAMP)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_repair_authorization(id,originating_attempt_id,actor_id,agent_id,generation,state,asset_id)
                VALUES(733311,45,7,'host-a',3,'ACTIVE',55)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_repair_experience(origin_attempt_id,verified_attempt_id,scope_kind,cluster_id,title,summary)
                VALUES(45,45,'HOST',NULL,'Gateway 网关 502','Check upstream; password=do-not-return'),
                    (45,NULL,'CLUSTER',88,'Gateway cluster','Cluster review'),
                    (45,NULL,'GENERAL',NULL,'Proxy health','General review')
                """);
    }

    @Test
    void sharedKeywordSearchGroupsPromotionsAndKeepsFailureDistinctFromOriginalRetest() {
        var hits = source.search(8L, "怎么查网关５０２", 10, null);
        assertThat(hits).hasSize(2).allSatisfy(hit -> assertThat(hit).containsEntry("eventRef", "ops:12"));
        assertThat(hits).isEqualTo(source.search(7L, "怎么查网关５０２", 10, null));
        var repair = item(hits, "repair");
        assertThat(repair).containsEntry("repairStatus", "VERIFIED")
                .containsEntry("verification", "ORIGINAL_HOST_ONLY")
                .containsEntry("verifiedHostIds", List.of("host-a")).containsEntry("generation", 3L)
                .containsEntry("recommendationScopes", List.of("HOST", "CLUSTER", "GENERAL"))
                .containsEntry("clusterIds", List.of(88L)).containsEntry("scriptVersion", 55L)
                .containsEntry("sampleRunIds", List.of(101L));
        assertThat(item(hits, "chat")).containsEntry("investigationStatus", "FAILED")
                .containsEntry("verification", "UNVERIFIED");
        for (var item : hits) {
            String ref = (String) item.get("blockRef");
            var read = knowledge.read(8L, ref, null, "CURRENT", null, null);
            assertThat(read).containsEntry("complete", true).containsEntry("status", "HIT")
                    .containsEntry("revision", item.get("revision"));
            assertThat(read.get("content").toString()).startsWith("## ");
            assertPublicLesson(read + " " + item);
        }
        assertThat(source.search(8L, "Proxy", 10, null)).containsExactly(repair);
        verify(users, atLeastOnce()).requireActive(8L);
    }

    @Test
    void interactiveKnowledgeCallbacksShareBothLessonsAndRespectSelectedBaseAcrossContexts() throws Exception {
        var json = new ObjectMapper();
        var site = mock(SiteRecords.class);
        when(site.read(8L, "ops:12")).thenReturn(Map.of("ref", "ops:12", "domain", "OPS_INCIDENT", "status", "RECOVERED"));
        var tools = new AssistantTools(site, new TurnKnowledge(knowledge, null, null, null),
                mock(ChatEvidence.class), json, "UTC");
        var base = new KnowledgeBaseService(jdbc).createBase(8L,
                new KnowledgeBaseService.BaseRequest("Empty library", null, true, null));
        var expected = source.search(8L, "Gateway", 5, null);
        assertThat(expected).extracting(hit -> hit.get("experienceKind")).containsExactlyInAnyOrder("chat", "repair");
        var expectedItems = json.readTree(json.writeValueAsString(expected));
        String query = "{\"query\":\"Gateway\"}";
        for (var context : interactiveContexts()) {
            var turn = new OrchestratorRequest();
            turn.setSiteInteractive(true);
            turn.setUserId(context.userId());
            turn.setSessionId(context.sessionId());
            turn.setToolContext(context);
            turn.setExecutionMode(context.executionMode());
            turn.setIncidentRef(context.links().incidentRef());
            turn.setReviewOnly(turn.getIncidentRef() != null);
            turn.setUserMessage("Gateway");
            var shared = tools.prepare(turn);
            var selected = turn.subscriptionCopy();
            selected.setSelectedKnowledgeBaseId(base.id());
            var scoped = tools.prepare(selected);

            var result = tool(shared, "searchKnowledge").call(query);
            assertPublicLesson(result);
            var items = json.readTree(result).required("items");
            assertThat(items).as(context.sessionId()).isEqualTo(expectedItems);
            var limited = json.readTree(tool(scoped, "searchKnowledge").call(query));
            assertThat(limited.required("status").asText()).as(context.sessionId()).isEqualTo("NO_MATCH");
            assertThat(limited.required("items")).isEmpty();
            for (var hit : items) {
                String input = json.writeValueAsString(Map.of("blockRef", hit.required("blockRef")));
                var block = json.readTree(tool(shared, "readKnowledgeBlock").call(input));
                assertPublicLesson(block.toString());
                assertThat(block.required("blockRef")).as(context.sessionId()).isEqualTo(hit.get("blockRef"));
                assertThat(block.required("content").asText()).startsWith(hit.required("snippet").asText());
                var denied = json.readTree(tool(scoped, "readKnowledgeBlock").call(input));
                assertThat(denied.required("status").asText()).as(context.sessionId()).isEqualTo("RESTRICTED");
                assertThat(denied.has("content")).isFalse();
            }
        }
        verify(site, times(2)).read(8L, "ops:12");
    }

    private static List<AiToolContext> interactiveContexts() {
        var host = new ResourceScope("agent-b", ResourceType.HOST, "host-b", 4, 8L, null,
                List.of(new ResourceScope.HostTarget("host-b", 4)));
        var hosts = new AiToolContext.Hosts(new HostSelection(List.of(host)));
        var global = new AiToolContext.Global();
        var scan = ChatSessionLinks.forScan(new InvestigationRef(11, 8, HostSecurityScanType.MANUAL, null, null));
        var setup = new ChatSessionLinks.Operations(100, 1L, 8, null, "initial",
                new OpsStartOrigin(OpsStartOrigin.Kind.MANUAL_RUN, 8L, null));
        return List.of(
                new AiToolContext(8L, null, "ordinary", global),
                new AiToolContext(8L, null, "explicit-host", hosts),
                new AiToolContext(8L, null, "investigation", hosts).withLinks(scan),
                new AiToolContext(8L, null, "configuration", global).withLinks(new ChatSessionLinks(setup, null, false)),
                new AiToolContext(8L, null, "follow-up", global, ChatExecutionMode.PLAN,
                        new ChatSessionLinks(null, "ops:12", false)));
    }

    private static ToolCallback tool(AssistantTools.Prepared prepared, String name) {
        return prepared.callbacks().stream().filter(t -> name.equals(t.getToolDefinition().name())).findFirst().orElseThrow();
    }

    private static void assertPublicLesson(String data) {
        assertThat(data).doesNotContain("personal", "private-", "raw-", "do-not-return",
                "authorization", "733311", "execution_json", "ACTIVE");
    }

    @Test
    void selectedSourcesDoNotFallThroughAndPrivateOrRestrictedTermsCannotFindAHit() {
        String ref = (String) item(source.search(8L, "Gateway", 10, null), "repair").get("blockRef");
        assertThat(knowledge.retrieve(8L, "Gateway", null, 10, null).get("items").toString())
                .contains("experience:chat:", "experience:repair:");
        assertThat(knowledge.retrieve(8L, "Gateway", "explicit-unavailable", 10, null).get("items"))
                .isEqualTo(List.of());
        assertThat(knowledge.retrieveLocal(8L, "Gateway", null, 10).get("items").toString()).doesNotContain("experience:");
        assertThat(knowledge.retrieve(8L, "Gateway", null, 10, "connector").get("items")).isEqualTo(List.of());
        assertThat(source.search(8L, "personal", 10, null)).isEmpty();
        assertThat(source.search(7L, "private-arg", 10, null)).isEmpty();
        assertThatThrownBy(() -> knowledge.read(8L, ref, "explicit", null, null, null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> source.read(8L, ref, "NEXT", null, null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> source.read(8L, ref, "CURRENT", null, "connector"))
                .isInstanceOf(BusinessException.class);
        doThrow(new BusinessException(403, "inactive")).when(users).requireActive(8L);
        assertThatThrownBy(() -> source.read(8L, ref, "CURRENT", null, null)).isInstanceOf(BusinessException.class);
    }

    @Test
    void onlyAFinalActiveReviewCanContributeAnOtherwiseUninvestigatedIncident() {
        jdbc.update("DELETE FROM ai_ops_start WHERE session_id='ops-a'");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES ('review',8,'personal note',1)");
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES ('review','assistant','personal reply')");
        jdbc.update("""
                INSERT INTO ai_chat_evidence_ref(session_id,run_id,user_id,message_id,kind,card_json)
                SELECT 'review','run-b',8,id,'DETAIL','{"ref":"ops:12","status":"FORGED","note":"personal evidence"}'
                  FROM ai_chat_message WHERE session_id='review'
                """);
        assertThat(source.search(9L, "Gateway", 10, null)).hasSize(1);
        jdbc.update("UPDATE ai_chat_evidence_ref SET answer_final=TRUE WHERE session_id='review'");
        var hit = item(source.search(9L, "Gateway", 10, null), "chat");
        assertThat(hit).containsEntry("investigationStatus", "NOT_RECORDED")
                .containsEntry("incidentStatus", "RECOVERED");
        String ref = (String) hit.get("blockRef");
        assertThat(source.read(9L, ref, "CURRENT", null, null).toString()).doesNotContain("personal", "FORGED");
        jdbc.update("INSERT INTO ai_chat_context_state(session_id,revision) VALUES ('review',1)");
        assertThat(source.search(9L, "Gateway", 10, null)).hasSize(1);
        assertThatThrownBy(() -> source.read(9L, ref, "CURRENT", null, null)).isInstanceOf(BusinessException.class);
    }

    @Test
    void lateEvidenceAndWithdrawalInvalidateReferencesWithoutPromotingAttempts() {
        var hits = source.search(8L, "Gateway", 10, null);
        String repair = (String) item(hits, "repair").get("blockRef");
        String chat = (String) item(hits, "chat").get("blockRef");
        jdbc.update("UPDATE ai_ops_repair_attempt SET state='FAILED' WHERE id=45");
        assertThat(knowledge.read(8L, repair, null, "CURRENT", null, null)).containsEntry("status", "UNAVAILABLE");
        assertThat(knowledge.read(8L, chat, null, "CURRENT", null, null)).containsEntry("status", "UNAVAILABLE");
        for (String status : List.of("FAILED", "NOT_VERIFIED", "UNKNOWN", "REJECTED")) {
            jdbc.update("UPDATE ai_ops_repair_attempt SET state=? WHERE id=45", status);
            assertThat(source.search(8L, "Gateway", 10, null)).singleElement().satisfies(item ->
                    assertThat(item).containsEntry("experienceKind", "chat").containsEntry("repairStatus", status)
                            .containsEntry("verification", "UNVERIFIED"));
        }
        jdbc.update("UPDATE ai_ops_repair_attempt SET state='VERIFIED',after_json='[]' WHERE id=45");
        assertThat(source.search(8L, "Gateway", 10, null)).hasSize(1);
        jdbc.update("DELETE FROM ai_session_summary WHERE session_id='ops-a'");
        assertThat(source.search(8L, "Gateway", 10, null)).isEmpty();
    }

    private static Map<String, Object> item(List<Map<String, Object>> hits, String kind) {
        return hits.stream().filter(hit -> kind.equals(hit.get("experienceKind"))).findFirst().orElseThrow();
    }
}
