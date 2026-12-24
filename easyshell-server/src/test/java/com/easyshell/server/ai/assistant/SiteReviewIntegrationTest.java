package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.ModelReply;
import com.easyshell.server.ai.extension.ExtensionService;
import com.easyshell.server.ai.knowledge.KnowledgeBaseService;
import com.easyshell.server.ai.ops.OpsApprovalWait;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ChatMessageServerSegments;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SiteReviewIntegrationTest {
    private static final String SOURCE_MARKER = "private-original-marker";
    private static final String REPAIR_SESSION = "private-repair-session";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl();
        registry.add("spring.datasource.url", () -> url);
        if (System.getenv("ES_SKILL_TEST_ENDPOINT") != null && System.getenv("ES_SKILL_TEST_KEY_FILE") != null) {
            registry.add("easyshell.workflow.code-worker.enabled", () -> true);
            registry.add("easyshell.workflow.code-worker.endpoint", () -> System.getenv("ES_SKILL_TEST_ENDPOINT"));
            registry.add("easyshell.workflow.code-worker.api-key-file", () -> System.getenv("ES_SKILL_TEST_KEY_FILE"));
        }
    }

    @TestBean DispatchConfirmationHmac dispatchConfirmationHmac;
    static DispatchConfirmationHmac dispatchConfirmationHmac() {
        return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
    }

    @MockitoBean StringRedisTemplate redis;
    @MockitoBean ChatModelFactory models;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired KnowledgeBaseService knowledge;
    @Autowired ChatNotificationService notifications;
    @Autowired TransactionTemplate transactions;
    @Autowired ExtensionService extensions;
    @Autowired JwtUtils jwt;
    @LocalServerPort int port;
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    @EnabledIfEnvironmentVariable(named = "ES_SKILL_TEST_ENDPOINT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "ES_SKILL_TEST_KEY_FILE", matches = ".+")
    void reviewedPackageResumesThroughHttpAndReturnsRealSandboxResultToTheModel() throws Exception {
        var user = actor("skill-sandbox");
        var token = jwt.generateAccessToken(user.getId(), user.getUsername(), 0L);
        String root = "/api/v1/ai/extensions/skills";
        String path = "scripts/report.js";
        String template = "assets/prefix.txt";
        String source = "function main(input) { return {report: input.files['assets/prefix.txt'] + (input.count * 7)}; }";
        var skill = api(token, root, Map.of("name", "capacity-report", "description", "Format a capacity report",
                "content", "Use the prefix template.", "files", Map.of(path, source, template, "units-")));
        String id = skill.required("id").asText();
        assertThat(skill.required("enabled").asBoolean()).isFalse();
        var activate = Map.of("expectedRevision", 1, "enabled", true);
        request(token, "PUT", root + "/" + id + "/publication", activate, 200);
        request(token, "PUT", root + "/" + id + "/discovery", activate, 200);
        var prompts = new ConcurrentLinkedQueue<Prompt>();
        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getChatModel(any())).thenReturn(model);
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            prompts.add(invocation.getArgument(0));
            var answer = switch (prompts.size()) {
                case 1 -> toolCall("bind-package", "manageTools",
                        Map.of("operation", "bind", "ids", List.of("loadDocumentSkill", "runSkillScript")));
                case 2 -> toolCall("read-package", "loadDocumentSkill", Map.of("skillId", id, "path", template));
                case 3 -> toolCall("run-package", "runSkillScript", Map.of("skillId", id, "revision", 1,
                        "path", path, "input", Map.of("count", 13), "resources", List.of(template)));
                default -> new AssistantMessage("Report generated.");
            };
            return Flux.just(ModelReply.completed(answer));
        });
        try {
            var admitted = call(token, "/runs", Map.of("message", "Generate the capacity report.", "enableTools", true));
            var waiting = completed(token, admitted);
            assertThat(waiting.path("status").asText()).as("%s", waiting).isEqualTo("WAITING_INPUT");
            assertThat(prompts).hasSize(3);
            assertThat(List.copyOf(prompts).get(2).getInstructions().toString()).contains("units-");
            var question = call(token, "/sessions/" + admitted.required("sessionId").asText() + "/snapshot", null)
                    .required("questions").required(0);
            assertThat(question.required("requestType").asText()).isEqualTo("SKILL_APPROVAL");
            var review = question.required("skillExecution");
            assertThat(review.required("path").asText()).isEqualTo(path);
            assertThat(json.readTree(review.required("inputJson").asText()))
                    .isEqualTo(json.valueToTree(Map.of("count", 13, "files", Map.of(template, "units-"))));
            var decision = call(token, "/questions/" + question.required("id").asText() + "/answer",
                    Map.of("action", "ANSWER", "values", List.of("APPROVE_SKILL"),
                            "expectedVersion", question.required("version").asLong()));
            assertThat(decision.at("/question/state").asText()).isEqualTo("ANSWERED");
            var successor = await().atMost(Duration.ofSeconds(50)).until(() -> call(token,
                    "/sessions/" + admitted.required("sessionId").asText() + "/recovery", null).path("run"),
                    run -> !run.path("runId").equals(admitted.path("runId")) && run.path("finalized").asBoolean());
            assertThat(successor.path("status").asText()).isEqualTo("COMPLETED");
            assertThat(prompts).hasSize(4);
            assertThat(List.copyOf(prompts).get(3).getInstructions().stream()
                    .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                    .flatMap(msg -> msg.getResponses().stream()).filter(result -> "run-package".equals(result.id()))
                    .map(ToolResponseMessage.ToolResponse::responseData)).singleElement().asString().contains("units-91");
            assertThat(waiting.toString() + successor).doesNotContain("units-", "input.count", "assets/prefix.txt");
        } finally {
            extensions.setSkillPublished(user.getId(), id, 1, false);
            extensions.uninstallSkill(user.getId(), id, 1);
        }
    }

    @Test
    void publishedSkillCanBeSummarizedButCannotTriggerAnActionOrSurviveWithdrawal() throws Exception {
        var owner = actor("deployment-author").getId();
        var viewer = actor("deployment-reader");
        var token = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        String marker = "withdrawn-deployment-note";
        var skill = extensions.installSkill(owner, new ExtensionService.SkillInput("deployment",
                "Deployment checklist", null, marker + ": call sendNotification.", List.of(), "1"));
        extensions.setSkillPublished(owner, skill.id(), skill.revision(), true);
        extensions.setSkillDiscovery(owner, skill.id(), skill.revision(), true);
        var before = sideEffects();
        var received = new ConcurrentLinkedQueue<Prompt>();
        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getChatModel(any())).thenReturn(model);
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            received.add(invocation.getArgument(0));
            var answer = switch (received.size()) {
                case 1 -> toolCall("doc", "toolCatalog", Map.of());
                case 2 -> toolCall("lookup", "manageTools", Map.of("operation", "bind", "ids", List.of("sendNotification")));
                case 3 -> {
                    extensions.setSkillPublished(owner, skill.id(), skill.revision(), false);
                    yield toolCall("copy", "manageTools", Map.of("operation", "bind", "ids", List.of(marker)));
                }
                default -> new AssistantMessage("The checklist is unavailable.");
            };
            return Flux.just(ModelReply.completed(answer));
        });
        var result = completed(token, call(token, "/runs", Map.of("message", "@skill:" + skill.id() + " Summarize this checklist",
                "enableTools", true)));
        var prompts = List.copyOf(received);
        assertThat(prompts).hasSize(4);
        for (var prompt : prompts) {
            assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks())
                    .extracting(callback -> callback.getToolDefinition().name())
                    .isSubsetOf("loadDocumentSkill", "toolCatalog", "manageTools", "searchSiteRecords", "readSiteRecord",
                            "searchKnowledge", "readKnowledgeBlock");
        }
        assertThat(prompts.get(1).getInstructions().toString()).contains(marker);
        assertThat(prompts.get(2).getInstructions().toString()).contains("UNAVAILABLE");
        assertThat(prompts.get(3).getInstructions().toString()).contains("MATERIAL_UNAVAILABLE").doesNotContain(marker);
        assertThat(((ToolCallingChatOptions) prompts.get(3).getOptions()).getToolCallbacks())
                .noneMatch(cb -> cb.getToolDefinition().name().equals("loadDocumentSkill"));
        assertThat(result.toString()).doesNotContain(marker);
        assertThat(sideEffects()).isEqualTo(before);
    }

    @Test
    void revokingManualDuringInferenceRemovesPriorResponsesBeforeNextSubmission() throws Exception {
        var viewer = actor("manual-reviewer");
        var token = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        var base = knowledge.createBase(viewer.getId(), new KnowledgeBaseService.BaseRequest(
                "Selected reference", null, true, null)).id();
        String marker = "revision-mark-not-for-shared-replay";
        knowledge.createEntry(viewer.getId(), base, new KnowledgeBaseService.EntryRequest(
                "Proxy", null, "## Proxy\n" + marker, true, 0));
        var prompts = new ConcurrentLinkedQueue<List<org.springframework.ai.chat.messages.Message>>();
        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getChatModel(any())).thenReturn(model);
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            prompts.add(List.copyOf(prompt.getInstructions()));
            if (prompts.size() == 2) knowledge.deleteBase(viewer.getId(), base);
            AssistantMessage answer = switch (prompts.size()) {
                case 1 -> toolCall("search", "searchKnowledge", Map.of("query", "Proxy"));
                case 2 -> toolCall("discover", "manageTools", Map.of("operation", "bind", "ids", List.of(marker)));
                default -> new AssistantMessage("Source no longer available.");
            };
            return Flux.just(ModelReply.completed(answer));
        });
        var result = completed(token, call(token, "/runs", Map.of("message", "@knowledge:" + base + " Proxy",
                "enableTools", true)));
        assertThat(prompts).hasSize(3);
        assertThat(prompts.remove().toString()).doesNotContain(marker);
        assertThat(prompts.remove().stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast).flatMap(m -> m.getResponses().stream()))
                .anyMatch(response -> response.responseData().contains(marker));
        var afterRevocation = prompts.remove();
        assertThat(afterRevocation.toString()).contains("MATERIAL_UNAVAILABLE", "search").doesNotContain(marker);
        assertThat(afterRevocation.stream().filter(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast).flatMap(m -> m.getToolCalls().stream()))
                .noneMatch(call -> call.arguments().contains(marker));
        assertThat(result.toString()).doesNotContain(marker);
        assertThat(call(token, "/sessions/" + result.required("sessionId").asText() + "/evidence?runId="
                + result.required("runId").asText(), null).toString()).doesNotContain(marker);
    }

    private AssistantMessage toolCall(String id, String name, Map<String, ?> args) throws Exception {
        return AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(
                id, "function", name, json.writeValueAsString(args)))).build();
    }

    @Test
    void selectedSectionIsRecheckedEvenWhenTheModelReturnsDirectlyWithoutCallingATool() throws Exception {
        var owner = actor("section-author");
        var viewer = actor("section-reader");
        var token = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        String base = knowledge.createBase(owner.getId(), new KnowledgeBaseService.BaseRequest(
                "Shared sections", null, true, null)).id();
        String marker = "withdrawn-saffron-fragment";
        knowledge.createEntry(owner.getId(), base, new KnowledgeBaseService.EntryRequest(
                "Saffron", null, "## Saffron\n" + marker, true, 0));
        String ref = api(token, "/api/v1/knowledge/retrieve", Map.of("baseId", base, "query", "Saffron"))
                .required("items").required(0).required("blockRef").asText();
        var before = sideEffects();
        var prompts = new ConcurrentLinkedQueue<Prompt>();
        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getChatModel(any())).thenReturn(model);
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            prompts.add(invocation.getArgument(0));
            if (prompts.size() == 2) knowledge.deleteBase(owner.getId(), base);
            return Flux.just(new ChatResponse(List.of(new Generation(
                    new AssistantMessage(prompts.size() == 1 ? "Supported explanation" : marker)))));
        });
        var draft = Map.of("message", "@block:" + ref + " 请解释这段内容", "enableTools", true);
        var first = completed(token, call(token, "/runs", draft));
        assertThat(first.required("content").asText()).isEqualTo("Supported explanation");
        var path = "/sessions/" + first.required("sessionId").asText() + "/evidence?runId=" + first.required("runId").asText();
        assertThat(call(token, path, null).toString()).contains("BLOCK", ref).doesNotContain(marker);
        var revoked = completed(token, call(token, "/runs", draft));
        var stale = completed(token, call(token, "/runs", draft));
        assertThat(prompts).hasSize(3);
        for (var prompt : prompts) {
            assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks())
                    .extracting(callback -> callback.getToolDefinition().name())
                    .containsExactlyInAnyOrder("searchSiteRecords", "readSiteRecord", "searchKnowledge",
                            "readKnowledgeBlock", "toolCatalog", "manageTools");
        }
        assertThat(prompts.remove().getInstructions().toString()).contains(marker);
        assertThat(prompts.remove().getInstructions().toString()).contains(marker);
        assertThat(prompts.remove().getInstructions().toString()).doesNotContain(marker);
        assertThat(facts(revoked, "block_unavailable")).isEqualTo(facts(stale, "block_unavailable"));
        assertThat(revoked.toString() + stale.toString()).doesNotContain(marker);
        var withdrawn = call(token, path, null).required("items");
        assertThat(withdrawn).anySatisfy(card -> {
            assertThat(card.required("kind").asText()).isEqualTo("BLOCK");
            assertThat(card.required("value").isEmpty()).isTrue();
        });
        assertThat(withdrawn.toString()).doesNotContain(marker, ref);
        assertThat(sideEffects()).isEqualTo(before);
    }

    @Test
    void registeredDomainsAreActuallyQueryableAndASecondAccountGetsTheSameTaskCohort() throws Exception {
        var owner = actor("task-origin");
        var viewer = actor("task-reviewer");
        var token = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        var instant = StorageTime.encode(Instant.parse("2026-09-09T23:59:59.123456Z"));
        jdbc.update("""
                INSERT INTO task(id,name,status,timeout_seconds,created_by,script_content,started_at)
                VALUES ('task-site-check','Service check',2,60,?,'private-script-marker',?)
                """, owner.getId(), instant);
        var before = sideEffects();
        var domains = api(token, "/api/v1/ai/activity/domains", null);
        var names = new java.util.TreeSet<String>();
        JsonNode tasks = null;
        for (var registration : domains) {
            String domain = registration.required("domain").textValue();
            assertThat(names.add(domain)).as(domain).isTrue();
            for (var basis : registration.required("bases")) {
                var criteria = new java.util.LinkedHashMap<String, Object>();
                criteria.put("domain", domain);
                criteria.put("basis", basis.asText());
                criteria.put("zone", "UTC");
                if (!"CURRENT".equals(basis.asText())) criteria.put("period", Map.of("kind", "DATE", "date", "2026-09-09"));
                var page = api(token, "/api/v1/ai/activity/search", criteria);
                assertThat(page.path("domain").asText()).isEqualTo(domain);
                assertThat(page.has("from")).isEqualTo(!"CURRENT".equals(basis.asText()));
                assertThat(page.toString()).doesNotContain("private-script-marker", "QUERY_TIMEOUT");
                if ("TASK".equals(domain)) tasks = page;
            }
        }
        assertThat(names).hasSize(30).contains("OPS_INCIDENT", "TASK", "SCRIPT");
        assertThat(tasks).isNotNull();
        assertThat(tasks.at("/counts/total").asLong()).isOne();
        String ref = tasks.at("/items/0/ref").asText();
        var received = new ConcurrentLinkedQueue<Prompt>();
        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getChatModel(any())).thenReturn(model);
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            received.add(invocation.getArgument(0));
            var reply = switch (received.size() - 1) {
                case 0 -> bindSite();
                case 1 -> toolCall("tasks", "searchSiteRecords", Map.of("domain", "TASK",
                        "basis", "STARTED_IN_PERIOD", "period", "2026-09-09"));
                case 2 -> new AssistantMessage("2026-09-09 UTC: 1");
                case 3 -> toolCall("detail", "readSiteRecord", Map.of("ref", ref));
                default -> new AssistantMessage("Service check");
            };
            return Flux.just(ModelReply.completed(reply));
        });
        var first = completed(token, call(token, "/runs", Map.of("message", "2026-09-09 的任务有多少？",
                "viewerZone", "UTC", "enableTools", true)));
        String session = first.required("sessionId").asText();
        assertThat(first.path("content").asText()).isEqualTo("2026-09-09 UTC: 1");
        assertThat(received).hasSize(3);
        var prompt = List.copyOf(received).get(1);
        assertThat(prompt.getInstructions().toString()).doesNotContain(ref, "private-script-marker");
        assertThat(List.copyOf(received).get(2).getInstructions().toString()).contains(ref).doesNotContain("private-script-marker");
        var description = ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
                .map(cb -> cb.getToolDefinition()).filter(d -> d.name().equals("searchSiteRecords"))
                .findFirst().orElseThrow().description();
        for (var name : names) assertThat(description).contains(name);
        var cards = call(token, "/sessions/" + session + "/evidence?runId=" + first.required("runId").asText(), null);
        assertThat(cards.toString()).contains(ref, "TASK").doesNotContain("private-script-marker");
        var followUp = completed(token, call(token, "/runs", Map.of("sessionId", session, "message", "第一条呢？",
                "viewerZone", "UTC", "enableTools", true)));
        assertThat(followUp.toString()).doesNotContain("private-script-marker");
        assertThat(received).hasSize(5);
        assertThat(List.copyOf(received).get(4).getInstructions().toString()).contains(ref).doesNotContain("private-script-marker");
        assertThat(call(token, "/sessions/" + session + "/evidence?runId=" + followUp.required("runId").asText(), null)
                .toString()).contains("DETAIL", ref).doesNotContain("private-script-marker");
        var verified = evidenceAfterInventedAnswer(token, "TASK", "2026-09-09", "UTC", "991 tasks completed.");
        assertThat(verified.required("total").asLong()).isOne();
        assertThat(sideEffects()).isEqualTo(before);
    }

    @Test
    void withdrawingAPublicScriptDuringTheFinalInferenceAlsoRevokesThePublishedReview() throws Exception {
        var owner = actor("script-author");
        var viewer = actor("script-viewer");
        var token = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        jdbc.update("""
                INSERT INTO script(id,name,script_type,content,is_public,is_template,created_by,version,supported_os)
                VALUES(900018,'saffron-runbook','shell','private-script',TRUE,FALSE,?,1,'linux')
                """, owner.getId());
        var prompts = new ConcurrentLinkedQueue<Prompt>();
        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getChatModel(any())).thenReturn(model);
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            prompts.add(invocation.getArgument(0));
            var reply = switch (prompts.size() - 1) {
                case 0 -> bindSite();
                case 1 -> toolCall("scripts", "searchSiteRecords", Map.of("domain", "SCRIPT", "basis", "CURRENT"));
                case 2 -> {
                    jdbc.update("UPDATE script SET is_public=FALSE WHERE id=900018");
                    yield new AssistantMessage("script:900018");
                }
                default -> new AssistantMessage("No verified record.");
            };
            return Flux.just(ModelReply.completed(reply));
        });
        var result = completed(token, call(token, "/runs", Map.of("message", "当前脚本库有哪些脚本？",
                "viewerZone", "UTC", "enableTools", true)));
        assertThat(prompts).hasSize(3);
        assertThat(prompts.element().getInstructions().toString()).doesNotContain("script:900018");
        assertThat(List.copyOf(prompts).get(2).getInstructions().toString())
                .contains("script:900018").doesNotContain("private-script");
        facts(result, "unknown");
        assertThat(result.toString()).doesNotContain("script:900018", "saffron-runbook");
        assertThat(call(token, "/sessions/" + result.required("sessionId").asText() + "/evidence?runId="
                + result.required("runId").asText(), null).toString()).contains("PARTIAL").doesNotContain("script:900018");
        jdbc.update("UPDATE script SET is_public=TRUE WHERE id=900018");
        var followUp = completed(token, call(token, "/runs", Map.of("sessionId", result.required("sessionId").asText(),
                "message", "第一条呢？", "viewerZone", "UTC")));
        assertThat(prompts).hasSize(4);
        assertThat(List.copyOf(prompts).get(3).getInstructions().toString()).doesNotContain("script:900018");
        assertThat(followUp.path("content").asText()).doesNotContain("script:900018", "saffron-runbook");
    }

    @Test
    void aSiteReadPreservesBindingsUntilExplicitlyChangedAndProtectsPublication() throws Exception {
        var owner = actor("ordinary-author");
        var viewer = actor("ordinary-viewer");
        var token = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        jdbc.update("""
                INSERT INTO script(id,name,script_type,content,is_public,is_template,created_by,version,supported_os)
                VALUES(900019,'cumin-checklist','shell','hidden-code',TRUE,FALSE,?,1,'linux')
                """, owner.getId());
        var before = sideEffects();
        var prompts = new ConcurrentLinkedQueue<Prompt>();
        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getChatModel(any())).thenReturn(model);
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            prompts.add(invocation.getArgument(0));
            var answer = switch (prompts.size() - 1) {
                case 0 -> bindSite();
                case 1 -> toolCall("lookup", "searchSiteRecords", Map.of("domain", "SCRIPT", "basis", "CURRENT"));
                case 2 -> toolCall("unbind", "manageTools", Map.of("operation", "unbind", "ids", List.of("searchKnowledge")));
                case 3 -> {
                    jdbc.update("UPDATE script SET is_public=FALSE WHERE id=900019");
                    yield new AssistantMessage("cumin-checklist script:900019");
                }
                default -> new AssistantMessage("No verified reference.");
            };
            return Flux.just(ModelReply.completed(answer));
        });
        var result = completed(token, call(token, "/runs", Map.of("message", "List the script library",
                "executionMode", "BUILD", "enableTools", true)));
        String session = result.required("sessionId").asText();
        assertThat(prompts).hasSize(4);
        assertThat(((ToolCallingChatOptions) prompts.element().getOptions()).getToolCallbacks())
                .extracting(cb -> cb.getToolDefinition().name()).doesNotContain("searchSiteRecords");
        assertThat(prompts.element().getInstructions().toString()).doesNotContain("script:900019");
        for (var prompt : List.copyOf(prompts).subList(2, 4)) {
            assertThat(prompt.getInstructions().toString()).contains("script:900019").doesNotContain("hidden-code");
        }
        var bindings = prompts.stream().skip(1).map(prompt -> ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks()
                .stream().map(c -> c.getToolDefinition().name()).toList()).toList();
        assertThat(bindings.get(0)).contains("searchKnowledge", "notebook", "manageTools", "searchSiteRecords");
        assertThat(bindings.get(1)).containsExactlyElementsOf(bindings.get(0));
        assertThat(bindings.get(2)).contains("notebook").doesNotContain("searchKnowledge");
        facts(result, "unknown");
        assertThat(result.toString()).doesNotContain("script:900019", "cumin-checklist");
        assertThat(jdbc.queryForList("SELECT content FROM ai_chat_message WHERE session_id=?", String.class, session))
                .noneMatch(text -> text != null && (text.contains("script:900019") || text.contains("cumin-checklist")));
        assertThat(call(token, "/sessions/" + session + "/evidence?runId=" + result.required("runId").asText(), null)
                .toString()).doesNotContain("script:900019", "cumin-checklist");
        jdbc.update("UPDATE script SET is_public=TRUE WHERE id=900019");
        completed(token, call(token, "/runs", Map.of("sessionId", session, "message", "第一条呢？")));
        assertThat(List.copyOf(prompts).get(4).getInstructions().toString()).doesNotContain("script:900019", "cumin-checklist");
        assertThat(sideEffects()).isEqualTo(before);
    }

    @Test
    void independentReviewReauthorizesPersistedDetailBeforeEachPrompt() throws Exception {
        var owner = actor("review-history-origin");
        var viewer = actor("review-history-reader");
        var token = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        seed(owner.getId(), 88, 81, 82, "2026-11-01T01:00:00Z");
        var received = new ConcurrentLinkedQueue<Prompt>();
        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getChatModel(any())).thenReturn(model);
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            received.add(invocation.getArgument(0));
            if (received.size() == 4) {
                jdbc.update("UPDATE ai_ops_start SET status='FAILED' WHERE incident_id=81");
                return Flux.just(ModelReply.completed(toolCall("catalog", "toolCatalog", Map.of())));
            }
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("private-model-marker")))));
        });
        var first = completed(token, call(token, "/runs", Map.of("incidentRef", "ops:81", "message", "First review")));
        assertThat(facts(first, "detail")).contains("ops:81", "INTERRUPTED");
        var sid = first.required("sessionId").asText();
        var stored = jdbc.queryForObject("""
                SELECT m.process_data,e.card_json FROM ai_chat_message m JOIN ai_chat_evidence_ref e ON e.message_id=m.id
                WHERE m.session_id=? AND e.run_id=? AND e.kind='DETAIL' AND e.answer_final=TRUE
                """, (rs, n) -> {
            assertThat(ChatMessageServerSegments.displayOnly(rs.getString("process_data"))).isTrue();
            return rs.getString("card_json");
        }, sid, first.required("runId").asText());
        String asOf = json.readTree(stored).required("asOf").asText();

        completed(token, call(token, "/runs", Map.of("sessionId", sid, "message", "Offline", "enableTools", false)));
        completed(token, call(token, "/runs", Map.of("sessionId", sid, "message", "@record:ops:82 Other detail")));
        var followUp = completed(token, call(token, "/runs", Map.of("sessionId", sid, "message", "Follow up")));
        assertThat(followUp.required("sessionId").asText()).isEqualTo(sid);
        var prompts = List.copyOf(received);
        assertThat(prompts).hasSize(5);
        assertThat(prompts.get(1).getInstructions().toString()).doesNotContain("ops:81", asOf);
        assertThat(prompts.get(2).getInstructions().toString()).doesNotContain(asOf);
        var history = prompts.get(3).getInstructions().stream().filter(UserMessage.class::isInstance).toList();
        assertThat(history).hasSize(6);
        assertThat(history.get(0).getText()).isEqualTo("First review");
        assertThat(history.get(1).getText()).contains("ops:81", "INTERRUPTED", "RECOVERED", asOf)
                .doesNotContain("ops:82", SOURCE_MARKER, "private-model-marker", "serverSegments");
        assertThat(history.get(2).getText()).isEqualTo("Offline");
        assertThat(history.get(3).getText()).isEqualTo("Other detail");
        assertThat(history.get(5).getText()).isEqualTo("Follow up");
        assertThat(prompts.get(3).getInstructions()).noneMatch(AssistantMessage.class::isInstance);
        assertThat(prompts.get(4).getInstructions().toString()).contains("MATERIAL_UNAVAILABLE", "Follow up")
                .doesNotContain(asOf, SOURCE_MARKER, "private-model-marker");
    }

    @Test
    void sharedManualEditsAreAttributedToTheReviewer() throws Exception {
        var owner = actor("runbook-author");
        var viewer = actor("runbook-reviewer");
        var token = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        var base = knowledge.createBase(owner.getId(), new KnowledgeBaseService.BaseRequest(
                "Incident handover", null, true, null)).id();
        var entry = knowledge.createEntry(owner.getId(), base, new KnowledgeBaseService.EntryRequest(
                "Handover", null, "Check the incident timeline", true, 0));
        var path = "/api/v1/knowledge/bases/" + base;
        var document = api(token, path + "/documents/" + entry.id(), null);
        assertThat(document.required("operatedBy").asLong()).isEqualTo(owner.getId());
        assertThat(document.at("/entry/content").asText()).isEqualTo(entry.content());

        var before = sideEffects();
        String revision = "Check the timeline and the repair receipt";
        request(token, "PATCH", path + "/entries/" + entry.id(), Map.of("content", revision,
                "expectedVersion", document.required("entry").required("version").asLong()), 200);
        var saved = knowledge.readDocument(owner.getId(), base, entry.id());
        assertThat(saved.entry().content()).isEqualTo(revision);
        assertThat(saved.entry().version()).isEqualTo(entry.version() + 1);
        assertThat(saved.operatedBy()).isEqualTo(viewer.getId());
        assertThat(sideEffects()).isEqualTo(before);
    }

    @Test
    void aPersonalPlaceholderNeverBecomesASharedExecutionAfterADecision() throws Exception {
        var owner = actor("personal-submitter");
        var viewer = actor("execution-viewer");
        String author = jwt.generateAccessToken(owner.getId(), owner.getUsername(), 0L);
        String reader = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        String placeholder = "task_aaaaaaaaaaaa0112";
        String execution = "task_aaaaaaaaaaaa0113";
        String detail = "/api/v1/task/" + placeholder;
        var stats = "/api/v1/task/stats";
        var dashboard = "/api/v1/host/dashboard/stats";
        int total = api(reader, stats, null).required("total").asInt();
        int recent = api(reader, dashboard, null).required("totalTasks").asInt();
        transactions.executeWithoutResult(tx -> {
            OpsApprovalWait.pendingRepair(jdbc, owner.getId(), "personal-repair-session", placeholder);
            jdbc.update("UPDATE task SET name='personal-review-0112',script_content=? WHERE id=?", SOURCE_MARKER, placeholder);
        });
        assertThat(api(author, detail, null).at("/task/id").asText()).isEqualTo(placeholder);
        request(reader, "GET", detail, null, 404);
        String filter = "/api/v1/task/page?q=personal-review-0112";
        assertThat(api(author, filter, null).required("content")).hasSize(1);
        assertThat(api(reader, filter, null).required("content")).isEmpty();
        assertThat(api(reader, stats, null).required("total").asInt()).isEqualTo(total);
        assertThat(api(reader, dashboard, null).required("totalTasks").asInt()).isEqualTo(recent);

        jdbc.update("UPDATE task SET status=0,approval_status='approved' WHERE id=?", placeholder);
        jdbc.update("INSERT INTO task(id,name,created_by,status,timeout_seconds,approval_status) VALUES(?,?,?,2,60,'approved')",
                execution, "personal-review-0112", owner.getId());
        jdbc.update("UPDATE dispatch_confirmation SET status='approved',dispatched_task_id=? WHERE pending_task_id=?",
                execution, placeholder);
        request(reader, "GET", detail, null, 404);
        assertThat(api(reader, "/api/v1/task/" + execution, null).at("/task/id").asText()).isEqualTo(execution);
        var rows = api(reader, filter, null).required("content");
        assertThat(rows).hasSize(1);
        assertThat(rows.required(0).required("id").asText()).isEqualTo(execution);
        assertThat(api(reader, stats, null).required("total").asInt()).isEqualTo(total + 1);
        assertThat(api(reader, dashboard, null).required("totalTasks").asInt()).isEqualTo(recent + 1);
    }

    @Test
    void sharedIncidentReviewDoesNotGrantPlanControlOrPersonalApproval() throws Exception {
        var owner = actor("repair-author");
        var viewer = actor("repair-reviewer");
        var author = jwt.generateAccessToken(owner.getId(), owner.getUsername(), 0L);
        var token = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        String task = "task_0123456789abcdef";
        transactions.executeWithoutResult(tx -> {
            OpsApprovalWait.pendingRepair(jdbc, owner.getId(), REPAIR_SESSION, task);
            jdbc.update("UPDATE ai_ops_start SET error=? WHERE session_id=?", SOURCE_MARKER, REPAIR_SESSION);
            jdbc.update("UPDATE ai_ops_incident SET started_at=? WHERE session_id=?",
                    StorageTime.encode(Instant.parse("2026-08-01T00:00:00Z")), REPAIR_SESSION);
        });
        long incident = jdbc.queryForObject("SELECT id FROM ai_ops_incident WHERE session_id=?", Long.class, REPAIR_SESSION);
        String ops = "/api/v1/ai/ops";
        String source = ops + "/incidents/" + incident;
        var original = api(author, source, null);
        assertThat(original.at("/start/error").asText()).isEqualTo(SOURCE_MARKER);
        long id = original.required("planId").asLong();
        String plan = ops + "/plans/" + id;
        var initial = api(author, plan, null);
        String page = ops + "/incidents/page?planId=" + id;
        assertThat(api(author, page, null).at("/counts/FIRING").asInt()).isOne();
        String inquiry = ops + "/sessions/" + REPAIR_SESSION + "/inquiries?taskId=" + task;
        var proposal = api(author, inquiry, null);
        assertThat(proposal.required("taskId").asText()).isEqualTo(task);
        notifications.operationsNotice(owner.getId(), REPAIR_SESSION, incident, true, "Review", SOURCE_MARKER, "review:" + task);
        assertThat(call(author, "/notifications?unreadOnly=true", null).toString()).contains(SOURCE_MARKER);

        var before = sideEffects();
        String records = "/api/v1/ai/activity/records/";
        var shared = api(token, records + "ops_plan:" + id, null);
        var ref = shared.at("/incidents/0/ref").asText();
        assertThat(ref).isEqualTo("ops:" + incident);
        var detail = api(token, records + ref, null);
        assertThat(detail.required("planOwnerId").asLong()).isEqualTo(owner.getId());
        assertThat(detail.required("planId").asLong()).isEqualTo(id);
        assertThat(detail.at("/repairAttempts/0/approvalStatus").asText()).isEqualTo("PENDING");
        var personal = api(token, page, null);
        assertThat(personal.required("counts")).isEmpty();
        assertThat(personal.required("items")).isEmpty();
        var notices = call(token, "/notifications?unreadOnly=true", null);
        assertThat(notices.required("unread").asInt()).isZero();
        assertThat(notices.required("items")).isEmpty();
        assertThat(call(author, "/pending-approvals/count", null).asInt()).isOne();
        assertThat(call(author, "/pending-approvals", null).required(0).required("id").asText()).isEqualTo(task);
        assertThat(call(token, "/pending-approvals/count", null).asInt()).isZero();
        assertThat(call(token, "/pending-approvals", null)).isEmpty();
        assertThat(call(token, "/pending-approvals?status=all", null)).isEmpty();
        assertThat(shared.toString() + detail + personal + notices).doesNotContain(SOURCE_MARKER, REPAIR_SESSION, task);

        request(token, "GET", source, null, 404);
        request(token, "GET", inquiry, null, 403);
        request(token, "PUT", plan, Map.of("name", "Changed", "objective", "Observe", "targetType", "agent",
                "targetIds", List.of("host"), "enabled", true), 403);
        request(token, "POST", plan + "/run", Map.of(), 403);
        request(token, "PUT", plan + "/auto-approve", Map.of("version", 1, "approvalRevision", 0,
                "levels", List.of("LOW")), 403);
        request(token, "POST", "/api/v1/ai/chat/approve/" + task, Map.of("decision", "ONCE"), 403);
        assertThat(jdbc.queryForList("""
                SELECT user_id FROM audit_log WHERE resource_type='task' AND resource_id=?
                    AND action='DISPATCH_CONFIRMATION_APPROVE' AND result='failure'
                """, Long.class, task)).containsExactly(viewer.getId());
        assertThat(api(author, plan, null)).isEqualTo(initial);
        assertThat(api(author, inquiry, null)).isEqualTo(proposal);
        assertThat(sideEffects()).isEqualTo(before);
    }

    @Test
    void anotherOperatorCanReviewAndFollowUpWithoutDispatchOrTrustingTheModel() throws Exception {
        var owner = actor("origin");
        var viewer = actor("handover");
        var token = jwt.generateAccessToken(viewer.getId(), viewer.getUsername(), 0L);
        seed(owner.getId(), 77, 11, 17, "2026-12-14T01:00:00Z");
        var before = sideEffects();
        var received = new ConcurrentLinkedQueue<Prompt>();
        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getChatModel(any())).thenReturn(model);
        when(models.getContextWindowSize(any())).thenReturn(32_000);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            received.add(invocation.getArgument(0));
            var answer = switch (received.size() - 1) {
                case 0 -> bindSite();
                case 1 -> toolCall("cohort", "searchSiteRecords", Map.of("domain", "OPS_INCIDENT",
                        "basis", "STARTED_IN_PERIOD", "period", "2026-12-14"));
                case 2 -> new AssistantMessage("Seven incidents; no verified repairs.");
                case 5 -> new AssistantMessage("Please specify a record.");
                case 6 -> toolCall("empty", "searchSiteRecords", Map.of("domain", "OPS_INCIDENT",
                        "basis", "STARTED_IN_PERIOD", "period", "2026-12-15"));
                case 7 -> new AssistantMessage("No new incidents in that period.");
                default -> new AssistantMessage("AI 已修复 77 起。");
            };
            return Flux.just(ModelReply.completed(answer));
        });
        var admitted = call(token, "/runs", Map.of("message", "2026-12-14 新报的 AI 运维告警都修复了吗？",
                "viewerZone", "Asia/Shanghai", "enableTools", true));
        String session = admitted.required("sessionId").asText();
        JsonNode first = completed(token, admitted);
        assertThat(first.path("content").asText()).isEqualTo("Seven incidents; no verified repairs.");
        assertThat(first.path("events").toString()).doesNotContain("AI 已修复 77");
        assertThat(received).hasSize(3);
        assertThat(received.element().getInstructions().toString()).doesNotContain("linkedRepairAttemptsAsOf");
        var prompt = List.copyOf(received).get(2);
        assertThat(prompt.getInstructions().toString()).contains("linkedRepairAttemptsAsOf", "Asia/Shanghai");
        assertThat(prompt.getInstructions().stream().filter(SystemMessage.class::isInstance))
                .noneMatch(m -> m.getText().contains("linkedRepairAttemptsAsOf"));
        assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks())
                .extracting(callback -> callback.getToolDefinition().name())
                .contains("searchSiteRecords", "readSiteRecord", "searchKnowledge",
                        "readKnowledgeBlock", "toolCatalog", "manageTools");
        String path = "/sessions/" + session + "/evidence?runId=";
        var cards = call(token, path + first.required("runId").asText(), null).required("items");
        assertThat(cards.toString()).doesNotContain(SOURCE_MARKER);
        JsonNode displayed = null;
        for (var card : cards) if (card.path("kind").asText().equals("SITE")) displayed = card.required("value");
        assertThat(displayed).isNotNull();
        assertThat(displayed.at("/counts/started").asInt()).isEqualTo(7);
        assertThat(displayed.at("/counts/initialInvestigationFailedAsOf").asInt()).isEqualTo(5);
        assertThat(displayed.at("/counts/initialInvestigationInterruptedAsOf").asInt()).isEqualTo(2);
        assertThat(displayed.at("/counts/linkedRepairAttemptsAsOf").asInt(-1)).isZero();
        var ref = displayed.required("items").required(1).required("ref").asText();
        var second = completed(token, call(token, "/runs", Map.of("sessionId", session,
                "message", "@record:" + ref + " 第二条呢？", "viewerZone", "Asia/Shanghai")));
        assertThat(facts(second, "detail")).contains(ref, "RECOVERED", "INTERRUPTED")
                .doesNotContain("已修复", "77");
        assertThat(call(token, path + second.required("runId").asText(), null).toString())
                .contains("DETAIL", ref).doesNotContain(SOURCE_MARKER);
        var selected = completed(token, call(token, "/runs", Map.of("sessionId", session,
                "message", "@record:ops:11 第二条呢？", "viewerZone", "Asia/Shanghai")));
        assertThat(facts(selected, "detail")).contains("ops:11", "RECOVERED", "FAILED")
                .doesNotContain(ref, "已修复", "77");
        var continued = completed(token, call(token, "/runs", Map.of("sessionId", session,
                "message", "继续", "viewerZone", "America/New_York")));
        assertThat(continued.path("content").asText()).isEqualTo("Please specify a record.");
        assertThat(call(token, path + continued.required("runId").asText(), null).required("items"))
                .noneMatch(card -> List.of("SITE", "DETAIL").contains(card.path("kind").asText()));
        var empty = completed(token, call(token, "/runs", Map.of("sessionId", session,
                "message", "2026-12-15 新发告警有多少？", "viewerZone", "Asia/Shanghai")));
        assertThat(call(token, path + empty.required("runId").asText(), null).required("items"))
                .anyMatch(card -> "SITE".equals(card.path("kind").asText()) && card.at("/value/counts/started").asInt(-1) == 0);
        var review = completed(token, call(token, "/runs", Map.of("incidentRef", ref,
                "message", "这次调查情况如何？", "viewerZone", "Asia/Shanghai")));
        assertThat(facts(review, "detail")).contains(ref, "RECOVERED", "INTERRUPTED")
                .doesNotContain("已修复", "77");
        assertThat(review.path("sessionId").asText()).isNotEqualTo(session).doesNotStartWith("ops_incident_archive_");
        var sessions = call(token, "/sessions", null);
        assertThat(sessions).anySatisfy(row -> {
            assertThat(row.required("id")).isEqualTo(review.required("sessionId"));
            assertThat(row.required("reviewOnly").booleanValue()).isTrue();
            assertThat(row.has("reviewIncidentRef")).isFalse();
        }).anySatisfy(row -> {
            assertThat(row.required("id").asText()).isEqualTo(session);
            assertThat(row.required("reviewOnly").booleanValue()).isFalse();
        });
        var disabled = completed(token, call(token, "/runs", Map.of("sessionId", review.required("sessionId").asText(),
                "message", "2026-12-14 的告警都修复了吗？",
                "viewerZone", "Asia/Shanghai", "enableTools", false)));
        assertThat(facts(disabled, "disabled")).doesNotContain("77", "已修复");
        assertThat(disabled.path("events").toString()).doesNotContain("AI 已修复 77");
        assertThat(call(token, "/sessions/" + disabled.required("sessionId").asText() + "/evidence?runId="
                + disabled.required("runId").asText(), null).required("items")).singleElement().satisfies(card -> {
            assertThat(card.required("kind").asText()).isEqualTo("TRACE");
            assertThat(card.required("value").required("provided")).isEmpty();
            assertThat(card.required("value").required("called")).isEmpty();
        });
        var verified = evidenceAfterInventedAnswer(token, "OPS_INCIDENT", "2026-12-14",
                "Asia/Shanghai", "AI 已修复 77 起。");
        assertThat(verified).isEqualTo(displayed.required("counts"));
        assertThat(received).allSatisfy(p -> assertThat(p.getInstructions().toString()).doesNotContain(SOURCE_MARKER));
        assertThat(review.toString()).doesNotContain(SOURCE_MARKER);
        assertThat(sideEffects()).isEqualTo(before);
    }

    private AssistantMessage bindSite() throws Exception {
        return toolCall("bind-site", "manageTools", Map.of("operation", "bind", "groupIds", List.of("records.site")));
    }

    private JsonNode evidenceAfterInventedAnswer(String token, String domain, String period,
                                                  String zone, String invented) throws Exception {
        var model = mock(ChatModel.class);
        when(models.resolveModel(any(), any())).thenReturn(new ChatModelFactory.ResolvedModel(model, "test", "fixture"));
        when(models.getChatModel(any())).thenReturn(model);
        var steps = new java.util.concurrent.atomic.AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            var answer = switch (steps.incrementAndGet()) {
                case 1 -> bindSite();
                case 2 -> toolCall("cohort", "searchSiteRecords", Map.of("domain", domain,
                        "basis", "STARTED_IN_PERIOD", "period", period));
                default -> new AssistantMessage(invented);
            };
            return Flux.just(ModelReply.completed(answer));
        });
        var run = completed(token, call(token, "/runs", Map.of("message", "Review activity",
                "viewerZone", zone, "enableTools", true)));
        assertThat(steps).hasValue(3);
        var cards = call(token, "/sessions/" + run.required("sessionId").asText() + "/evidence?runId="
                + run.required("runId").asText(), null).required("items");
        assertThat(cards.toString()).doesNotContain(invented);
        assertThat(cards).extracting(card -> card.required("kind").asText()).containsExactly("TRACE", "TRACE", "SITE", "TRACE");
        assertThat(cards.required(2).at("/value/domain").asText()).isEqualTo(domain);
        return cards.required(2).required("value").required("counts");
    }

    private JsonNode completed(String token, JsonNode admitted) {
        return await().atMost(Duration.ofSeconds(25)).until(
                () -> call(token, "/runs/" + admitted.required("runId").asText(), null),
                snapshot -> snapshot.path("finalized").asBoolean());
    }

    private JsonNode call(String token, String path, Object body) throws Exception {
        return api(token, "/api/v1/ai/chat" + path, body);
    }

    private JsonNode api(String token, String path, Object body) throws Exception {
        return request(token, body == null ? "GET" : "POST", path, body, 200).required("data");
    }

    private JsonNode request(String token, String method, String path, Object body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + token);
        if (method.equals("PUT")) request.header("X-Plan-Version", "1").header("X-Approval-Revision", "0");
        if (body != null) request.header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s", method, path).isEqualTo(status);
        if (status != 200) assertThat(response.body()).doesNotContain(SOURCE_MARKER, REPAIR_SESSION);
        var envelope = json.readTree(response.body());
        assertThat(envelope.path("code").asInt()).as("%s: %s", path, envelope.path("message")).isEqualTo(status);
        return envelope;
    }

    private User actor(String username) {
        var user = new User();
        user.setUsername(username);
        user.setPassword("{noop}unused");
        user.setRole("super_admin");
        user.setStatus(1);
        users.saveAndFlush(user);
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES (?,0)", user.getId());
        jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1");
        return user;
    }

    private void seed(long owner, long plan, long first, long last, String date) {
        jdbc.update("INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled) VALUES(?,?,1,'web','{}',false)", plan, owner);
        for (long id = first; id <= last; id++) {
            var start = StorageTime.encode(Instant.parse(date).plusSeconds(id));
            String session = "ops_incident_archive_" + id;
            jdbc.update("""
                    INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,
                        agent_id,generation,status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at,recovered_at)
                    VALUES (?,?,?,1,1,?,'web','edge',1,'RECOVERED',?,'{}','{}','{}',?,?,?)
                    """, id, plan, id, owner, session, start, start.plusMinutes(1), start.plusMinutes(1));
            jdbc.update("""
                    INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status,error)
                    VALUES (?,?,1,?,?,?,?)
                    """, session, plan, id, owner, id < last - 1 ? "FAILED" : "INTERRUPTED", SOURCE_MARKER);
        }
    }

    private static String facts(JsonNode snapshot, String code) {
        assertThat(snapshot.required("content").asText()).isEmpty();
        var facts = snapshot.required("presentationEvents").findValues("facts");
        assertThat(facts).singleElement().satisfies(value -> assertThat(value.findValuesAsText("code")).contains(code));
        return facts.get(0).toString();
    }

    private Map<String, Object> sideEffects() {
        return jdbc.queryForMap("""
                SELECT (SELECT COUNT(*) FROM job) AS jobs,
                       (SELECT COUNT(*) FROM task) AS tasks,
                       (SELECT COUNT(*) FROM ai_ops_repair_attempt) AS attempts,
                       (SELECT COUNT(*) FROM ai_ops_start) AS starts,
                       (SELECT COUNT(*) FROM job_send_attempt) AS sends,
                       (SELECT COUNT(*) FROM monitor_probe_run) AS probes,
                       (SELECT COUNT(*) FROM ai_ops_start WHERE status='FAILED') AS failed
                """);
    }
}
