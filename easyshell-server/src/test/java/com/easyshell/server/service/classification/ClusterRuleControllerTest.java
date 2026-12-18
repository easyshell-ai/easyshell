package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.config.WebMvcConfig;
import com.easyshell.server.controller.ClusterRuleController;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUserArgumentResolver;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AgentConnectionProbe;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.HostTagMemberships;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.service.TaskPreparation;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.service.facts.HostFactsView;
import com.easyshell.server.service.impl.ClusterServiceImpl;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static com.easyshell.server.service.classification.RuleModels.*;

class ClusterRuleControllerTest {
    private static final String PATH = "/api/v1/cluster";
    private static final String PROPERTIES = """
            "rule":{"operator":"ALL","conditions":[{"type":"UBUNTU"}]},
            "schedule":{"frequency":"DAILY","time":"03:00","zone":"UTC"}
            """;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private AnnotationConfigApplicationContext context;
    private JdbcTemplate jdbc;
    private MockMvc mvc;
    private ClusterRuleController controller;
    private HostFactsService facts;

    @BeforeEach
    void setUp() {
        var ds = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(ds);
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(1,'one','hash','USER',1),"
                + "(2,'two','hash','USER',1)");
        UserRepository users = mock(UserRepository.class);
        for (long id : List.of(1L, 2L)) {
            when(users.findById(id)).thenAnswer(ignored -> {
                var user = new User();
                user.setId(id);
                user.setUsername("user" + id);
                user.setStatus(jdbc.queryForObject("SELECT status FROM sys_user WHERE id=?", Integer.class, id));
                return Optional.of(user);
            });
        }
        facts = mock(HostFactsService.class);
        var lite = new LiteUserAccess(users);
        var identities = new HostIdentityService(jdbc, mock(AgentRepository.class));
        context = new AnnotationConfigApplicationContext();
        context.registerBean(JdbcTemplate.class, () -> jdbc);
        context.registerBean(ObjectMapper.class, () -> json);
        context.registerBean(LiteUserAccess.class, () -> lite);
        context.registerBean(HostAclService.class, () -> new HostAclService(identities, users));
        context.registerBean(HostFactsService.class, () -> facts);
        context.registerBean(HostTagMemberships.class, () -> mock(HostTagMemberships.class));
        context.registerBean(AgentConnectionProbe.class, () -> mock(AgentConnectionProbe.class));
        context.registerBean(TaskService.class, () -> mock(TaskService.class));
        context.registerBean(ClusterAgentRepository.class, () -> mock(ClusterAgentRepository.class));
        context.registerBean(AgentRepository.class, () -> mock(AgentRepository.class));
        context.registerBean(ClusterRepository.class, () -> {
            ClusterRepository clusters = mock(ClusterRepository.class);
            doAnswer(call -> jdbc.update("DELETE FROM cluster WHERE id=?", call.getArgument(0, Long.class)))
                    .when(clusters).deleteById(anyLong());
            return clusters;
        });
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(ds));
        context.register(TransactionConfiguration.class, RuleRepository.class, ClusterCustomFieldService.class,
                ClusterMembershipService.class, ClusterServiceImpl.class, RuleMembershipCommitter.class, RulePreviewBasis.class,
                 RuleService.class, RuleShellService.class, RuleTemplateService.class, ClusterRuleController.class);
        context.refresh();
        controller = context.getBean(ClusterRuleController.class);
        var resolver = new CurrentUserArgumentResolver(lite);
        List<HttpMessageConverter<?>> converters = new ArrayList<>();
        new WebMvcConfig(resolver).extendMessageConverters(converters);
        mvc = MockMvcBuilders.standaloneSetup(controller).setCustomArgumentResolvers(resolver)
                .setMessageConverters(converters.toArray(HttpMessageConverter<?>[]::new))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void previewsFactConditionsAndRejectsApprovalWhenAnAssignedTagWasRenamed() throws Exception {
        insertHost("tagged", null);
        insertHost("unknown", null);
        jdbc.update("INSERT INTO tag(id,name) VALUES(31,'PostgreSQL ready')");
        jdbc.update("INSERT INTO agent_tag(tag_id,agent_id) VALUES(31,'tagged')");
        String draft = """
                {"name":"Database fleet","rule":{"operator":"ANY","conditions":[
                  {"type":"SOFTWARE_TAG","fact":{"text":"postgresql"}},
                  {"type":"DISK_TOTAL","fact":{"comparison":"AT_LEAST","amount":512.5}}]},
                  "schedule":{"frequency":"DAILY","time":"03:00","zone":"UTC"}}
                """;
        var impact = preview(null, draft);
        assertThat(impact.path("counts").path("add").asInt()).isEqualTo(1);
        assertThat(impact.path("counts").path("unknown").asInt()).isEqualTo(1);
        String token = impact.path("previewId").asText();
        jdbc.update("UPDATE tag SET name='PostgreSQL available' WHERE id=31");
        mvc.perform(post(PATH + "/rules").principal(actor(1)).contentType(MediaType.APPLICATION_JSON).content(confirm(token)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("RULE_PREVIEW_CHANGED"));

        var published = publish(null, preview(null, draft).path("previewId").asText());
        mvc.perform(get(PATH + "/{id}/rule", published.path("clusterId").asLong()).principal(actor(1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rule.conditions[0].fact.text").value("postgresql"))
                .andExpect(jsonPath("$.data.rule.conditions[1].fact.amount").value(512.5));
        verifyNoInteractions(context.getBean(TaskService.class));
    }

    @AfterEach
    void close() {
        if (context != null) context.close();
    }

    @Test
    void customTemplatesAreOwnedByTheirCreatorAndDoNotCreateACluster() throws Exception {
        String draft = """
                {"name":"Ready nodes","rule":{"operator":"ALL","conditions":[
                  {"type":"SHELL","shell":{"script":"echo ready","comparison":"CONTAINS","expected":"ready"}}]}}
                """;
        var created = mvc.perform(post(PATH + "/rules/templates").contentType(MediaType.APPLICATION_JSON)
                        .content(draft).principal(actor(1))).andExpect(status().isOk()).andReturn();
        var id = json.readTree(created.getResponse().getContentAsString()).path("data").path("id").asText();
        mvc.perform(get(PATH + "/rules/templates").principal(actor(2)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
        mvc.perform(put(PATH + "/rules/templates/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .content(draft).principal(actor(2))).andExpect(status().isNotFound());
        mvc.perform(delete(PATH + "/rules/templates/{id}", id).principal(actor(2))).andExpect(status().isNotFound());
        mvc.perform(put(PATH + "/rules/templates/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .content(draft.replace("Ready nodes", "Updated")).principal(actor(1))).andExpect(status().isOk());
        mvc.perform(get(PATH + "/rules/templates").principal(actor(1)))
                .andExpect(jsonPath("$.data[0].name").value("Updated"))
                .andExpect(jsonPath("$.data[0].rule.conditions[0].shell.expected").value("ready"));
        mvc.perform(delete(PATH + "/rules/templates/{id}", id).principal(actor(1))).andExpect(status().isOk());
        assertThat(count("cluster")).isZero();
        verifyNoInteractions(context.getBean(TaskService.class));
    }

    @Test
    void newPreviewIsReadOnlyForRosterAndApprovalIsAccountBoundAndIdempotentAfterExpiry() throws Exception {
        insertHost("ubuntu", "ubuntu");
        insertHost("unknown", null);
        String draft = "{\"name\":\"New rule\"," + PROPERTIES + ",\"customFields\":["
                + "{\"key\":\"owner\",\"label\":\"Owner\",\"type\":\"text\",\"required\":true}],"
                + "\"autoAddFieldValues\":{\"owner\":\" Ops \"}}";
        JsonNode preview = preview(null, draft);
        String token = preview.path("previewId").asText();
        assertThat(preview.path("counts").path("add").asInt()).isEqualTo(1);
        assertThat(preview.path("counts").path("unknown").asInt()).isEqualTo(1);
        assertThat(count("cluster")).isZero();
        assertThat(count("cluster_agent")).isZero();
        assertThat(count("cluster_rule_batch")).isZero();

        mvc.perform(get(PATH + "/rules/previews/{id}/hosts", token).param("impact", "UNKNOWN").principal(actor(1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].agentId").value("unknown"))
                .andExpect(jsonPath("$.data.items[0].member").value(false))
                .andExpect(jsonPath("$.data.total").value(1));
        mvc.perform(get(PATH + "/rules/previews/{id}/hosts", token).param("impact", "ADD").principal(actor(2)))
                .andExpect(status().isNotFound());
        mvc.perform(post(PATH + "/rules").contentType(MediaType.APPLICATION_JSON)
                        .content(confirm(token)).principal(actor(2))).andExpect(status().isNotFound());

        JsonNode published = publish(null, token);
        long id = published.path("clusterId").asLong();
        long fieldId = jdbc.queryForObject("SELECT id FROM cluster_custom_field WHERE cluster_id=?", Long.class, id);
        mvc.perform(get(PATH + "/{id}/rule", id).principal(actor(1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.activeBatch.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.autoAddFieldValues." + fieldId).value("Ops"))
                .andExpect(jsonPath("$.data.membershipRevision").value(1));
        jdbc.update("UPDATE cluster_rule_preview SET expires_at=DATEADD('MINUTE',-1,CURRENT_TIMESTAMP) WHERE id=?", token);
        assertThat(publish(null, token)).isEqualTo(published);
        assertThat(count("cluster")).isEqualTo(1);
        assertThat(count("cluster_rule_version")).isEqualTo(1);
        assertThat(count("cluster_rule_batch")).isEqualTo(1);
        assertThat(count("cluster_agent")).isZero();
    }

    @Test
    void appearanceIsCreatedWithRuleAndPublicationReplayDoesNotOverwriteASeparateEdit() throws Exception {
        String token = preview(null, "{\"name\":\"Styled cluster\"," + PROPERTIES + "}").path("previewId").asText();
        String invalid = "{\"previewId\":\"" + token + "\",\"appearance\":{\"icon\":\"external\",\"color\":\"teal\"}}";
        mvc.perform(post(PATH + "/rules").contentType(MediaType.APPLICATION_JSON).content(invalid).principal(actor(1)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("INVENTORY_APPEARANCE_INVALID"));
        assertThat(count("cluster")).isZero();

        String styled = "{\"previewId\":\"" + token + "\",\"appearance\":{\"icon\":\"database\",\"color\":\"teal\"}}";
        mvc.perform(post(PATH + "/rules").contentType(MediaType.APPLICATION_JSON).content(styled).principal(actor(1)))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT appearance_icon FROM cluster", String.class)).isEqualTo("database");
        assertThat(jdbc.queryForObject("SELECT appearance_color FROM cluster", String.class)).isEqualTo("teal");
        jdbc.update("UPDATE cluster SET appearance_color='blue' WHERE name='Styled cluster'");
        mvc.perform(post(PATH + "/rules").contentType(MediaType.APPLICATION_JSON).content(styled).principal(actor(1)))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT appearance_color FROM cluster", String.class)).isEqualTo("blue");
        assertThat(count("cluster_rule_version")).isEqualTo(1);
        assertThat(count("cluster_rule_batch")).isEqualTo(1);
    }

    @Test
    void legacyEditRetainsThePublishedRegionAndBothOffsets() throws Exception {
        String initial = """
                {"name":"Eastern","rule":{"operator":"ALL","conditions":[{"type":"UBUNTU"}]},
                 "schedule":{"frequency":"DAILY","time":"01:30","zone":"America/New_York","overlapPolicy":"BOTH"}}
                """;
        long id = publish(null, preview(null, initial).path("previewId").asText()).path("clusterId").asLong();
        String edit = """
                {"name":"Eastern","rule":{"operator":"ALL","conditions":[{"type":"UBUNTU"}]},
                 "schedule":{"frequency":"DAILY","time":"01:45"},"baseRuleVersion":1,"execution":"KEEP"}
                """;
        publish(id, preview(id, edit).path("previewId").asText());
        mvc.perform(get(PATH + "/{id}/rule", id).principal(actor(1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.schedule.time").value("01:45"))
                .andExpect(jsonPath("$.data.schedule.zone").value("America/New_York"))
                .andExpect(jsonPath("$.data.schedule.overlapPolicy").value("BOTH"));
    }

    @Test
    void draftEditReconcilesFieldsAtomicallyAndKeepsValuesForUntouchedDefinitions() throws Exception {
        insertHost("existing", "debian");
        String initial = "{\"name\":\"Fields\"," + PROPERTIES + ",\"customFields\":["
                + "{\"key\":\"keep\",\"label\":\"Keep\",\"type\":\"text\",\"required\":true},"
                + "{\"key\":\"drop\",\"label\":\"Drop\",\"type\":\"text\"}],\"autoAddFieldValues\":{\"keep\":\"default\"}}";
        long id = publish(null, preview(null, initial).path("previewId").asText()).path("clusterId").asLong();
        long kept = fieldId(id, "Keep");
        long dropped = fieldId(id, "Drop");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(?,'existing')", id);
        jdbc.update("INSERT INTO cluster_agent_field(cluster_id,agent_id,field_id,value_json,updated_at) "
                        + "VALUES(?,'existing',?,'\"existing\"',CURRENT_TIMESTAMP),"
                        + "(?,'existing',?,'\"obsolete\"',CURRENT_TIMESTAMP)",
                id, kept, id, dropped);

        String edit = "{\"name\":\"Edited\"," + PROPERTIES + ",\"baseRuleVersion\":1,\"execution\":\"KEEP\","
                + "\"customFields\":[{\"key\":\"keep\",\"label\":\"Renamed\",\"type\":\"text\",\"id\":" + kept
                + ",\"required\":true},{\"key\":\"add\",\"label\":\"Added\",\"type\":\"text\",\"required\":true}],"
                + "\"autoAddFieldValues\":{\"keep\":\"new default\",\"add\":\"value\"}}";
        mvc.perform(post(PATH + "/{id}/rule/preview", id).principal(actor(1)).contentType(MediaType.APPLICATION_JSON)
                        .content(edit.replace("\"id\":" + kept, "\"id\":999999")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("RULE_FIELDS_INVALID"));
        JsonNode preview = preview(id, edit);
        assertThat(preview.path("counts").path("remove").asInt()).isEqualTo(1);
        assertThat(count("cluster_custom_field")).isEqualTo(2);
        assertThat(fieldId(id, "Keep")).isEqualTo(kept);
        assertThat(count("cluster_agent_field")).isEqualTo(2);
        JsonNode result = publish(id, preview.path("previewId").asText());
        assertThat(result.path("ruleVersion").asInt()).isEqualTo(2);
        assertThat(fieldId(id, "Renamed")).isEqualTo(kept);
        assertThat(fieldId(id, "Added")).isNotEqualTo(dropped);
        assertThat(jdbc.queryForList("SELECT value_json FROM cluster_agent_field", String.class))
                .containsExactly("\"existing\"");
        assertThat(count("cluster_agent")).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT status FROM cluster_rule_batch ORDER BY id", String.class))
                .containsExactly("SUPERSEDED", "QUEUED");

        long added = fieldId(id, "Added");
        String preserve = "{\"name\":\"Edited\"," + PROPERTIES + ",\"baseRuleVersion\":2,\"execution\":\"KEEP\","
                + "\"autoAddFieldValues\":{\"" + kept + "\":\"new default\",\"" + added + "\":\"value\"}}";
        assertThat(publish(id, preview(id, preserve).path("previewId").asText()).path("ruleVersion").asInt())
                .isEqualTo(3);
        assertThat(count("cluster_custom_field")).isEqualTo(2);
        String clear = "{\"name\":\"Edited\"," + PROPERTIES + ",\"baseRuleVersion\":3,\"execution\":\"KEEP\","
                + "\"customFields\":[]}";
        assertThat(publish(id, preview(id, clear).path("previewId").asText()).path("ruleVersion").asInt())
                .isEqualTo(4);
        assertThat(count("cluster_custom_field")).isZero();
        assertThat(count("cluster_agent_field")).isZero();
        assertThat(count("cluster_agent")).isEqualTo(1);
    }

    @Test
    void generationChangeRejectsSavedPagesAndConfirmationWithoutCreatingCluster() throws Exception {
        insertHost("host", "ubuntu");
        String token = preview(null, "{\"name\":\"Race\"," + PROPERTIES + "}").path("previewId").asText();
        jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id='host'");
        mvc.perform(get(PATH + "/rules/previews/{token}/hosts", token).principal(actor(1)).param("impact", "RETAIN"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("RULE_PREVIEW_CHANGED"));
        mvc.perform(post(PATH + "/rules").principal(actor(1)).contentType(MediaType.APPLICATION_JSON).content(confirm(token)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("RULE_PREVIEW_CHANGED"));
        assertThat(count("cluster")).isZero();
        assertThat(count("cluster_rule_batch")).isZero();
    }

    @Test
    void deletingHostIsUnknownEvenWithMatchingTagsAndChangingStateInvalidatesApproval() throws Exception {
        insertHost("deleting", null);
        jdbc.update("INSERT INTO tag(id,name) VALUES(19,'eligible')");
        jdbc.update("INSERT INTO agent_tag(agent_id,tag_id) VALUES('deleting',19)");
        String draft = "{\"name\":\"Lifecycle\"," + PROPERTIES.replace("\"type\":\"UBUNTU\"", "\"type\":\"TAG\",\"tagId\":19") + "}";
        String token = preview(null, draft).path("previewId").asText();
        jdbc.update("UPDATE agent SET lifecycle_state='DELETING' WHERE id='deleting'");
        mvc.perform(post(PATH + "/rules").principal(actor(1)).contentType(MediaType.APPLICATION_JSON).content(confirm(token)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.errorCode").value("RULE_PREVIEW_CHANGED"));
        assertThat(count("cluster")).isZero();

        jdbc.update("UPDATE agent SET lifecycle_state=NULL WHERE id='deleting'");
        long id = publish(null, preview(null, draft).path("previewId").asText()).path("clusterId").asLong();
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(?,'deleting')", id);
        jdbc.update("UPDATE agent SET lifecycle_state='DELETING' WHERE id='deleting'");
        var updated = preview(id, draft.substring(0, draft.length() - 1) + ",\"baseRuleVersion\":1,\"execution\":\"KEEP\"}");
        assertThat(updated.path("counts").path("unknown").asInt()).isEqualTo(1);
        assertThat(updated.path("counts").path("remove").asInt()).isZero();
        mvc.perform(get(PATH + "/rules/previews/{token}/hosts", updated.path("previewId").asText())
                        .principal(actor(1)).param("impact", "UNKNOWN"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].agentId").value("deleting"))
                .andExpect(jsonPath("$.data.items[0].reason").value("HOST_DELETING"))
                .andExpect(jsonPath("$.data.items[0].member").value(true));
    }

    @Test
    void pauseInvalidatesQueuedWorkAndResumeDoesNotChangeExecutor() throws Exception {
        long id = publish(null, preview(null, "{\"name\":\"Plan\"," + PROPERTIES + "}").path("previewId").asText())
                .path("clusterId").asLong();
        mvc.perform(post(PATH + "/{id}/rule/pause", id).principal(actor(2))).andExpect(status().isOk());
        mvc.perform(post(PATH + "/{id}/rule/refresh", id).principal(actor(2))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("RULE_REFRESH_PAUSED"));
        assertThat(jdbc.queryForObject("SELECT pause_epoch FROM cluster_rule_current", Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM cluster_rule_batch", String.class)).isEqualTo("CANCELLED");
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=1");
        mvc.perform(post(PATH + "/{id}/rule/resume", id).principal(actor(2))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("RULE_EXECUTOR_UNAVAILABLE"));
        assertThat(jdbc.queryForObject("SELECT executor_id FROM cluster_rule_current", Long.class)).isEqualTo(1);
        jdbc.update("UPDATE sys_user SET status=1 WHERE id=1");
        mvc.perform(post(PATH + "/{id}/rule/resume", id).principal(actor(2))).andExpect(status().isOk());
        mvc.perform(post(PATH + "/{id}/rule/refresh", id).principal(actor(2))).andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT status FROM cluster_rule_batch ORDER BY id", String.class))
                .containsExactly("CANCELLED", "QUEUED");
    }

    @Test
    void overviewReadsCurrentVisiblePinsImmediatelyAfterPinAndUnpin() throws Exception {
        insertHost("z-host", null);
        insertHost("a-host", null);
        long id = publish(null, preview(null, "{\"name\":\"Pins\"," + PROPERTIES + "}").path("previewId").asText())
                .path("clusterId").asLong();
        mvc.perform(get(PATH + "/{id}/rule", id).principal(actor(1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.pinnedAgentIds").isEmpty());
        for (String agentId : List.of("z-host", "a-host")) {
            mvc.perform(put(PATH + "/{id}/rule/pins/{agentId}", id, agentId).principal(actor(1))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"expectedGeneration\":1}"))
                    .andExpect(status().isOk());
        }
        mvc.perform(get(PATH + "/{id}/rule", id).principal(actor(1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.pinnedAgentIds[0]").value("a-host"))
                .andExpect(jsonPath("$.data.pinnedAgentIds[1]").value("z-host"));
        mvc.perform(delete(PATH + "/{id}/rule/pins/{agentId}", id, "a-host").principal(actor(1))
                        .param("expectedGeneration", "1"))
                .andExpect(status().isOk());
        assertThat(count("cluster_agent")).isEqualTo(2);
        mvc.perform(get(PATH + "/{id}/rule", id).principal(actor(1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.pinnedAgentIds.length()").value(1))
                .andExpect(jsonPath("$.data.pinnedAgentIds[0]").value("z-host"));
        jdbc.update("UPDATE host_identity SET active=FALSE WHERE agent_id='z-host'");
        mvc.perform(get(PATH + "/{id}/rule", id).principal(actor(1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.pinnedAgentIds").isEmpty());
    }

    @Test
    void aiPublicationUsesStoredActorVersionScopeAndDeadline() throws Exception {
        RuleService rules = context.getBean(RuleService.class);
        var ubuntu = new RuleNode(Operator.ALL, List.of(new RuleNode(null, null, ConditionType.UBUNTU, null)), null, null);
        var schedule = new Schedule(Frequency.DAILY, "01:30", null, "America/New_York",
                com.easyshell.server.common.time.ScheduleCalendar.Overlap.BOTH);
        var preview = rules.previewForAi(null, 1, "AI Ubuntu", "Observed", ubuntu, schedule, null).preview();
        assertThat(count("cluster")).isZero();
        Instant deadline = Instant.now().plusSeconds(30);
        assertThatThrownBy(() -> rules.publish(null, 1, preview.previewId()))
                .isInstanceOf(BusinessException.class).hasMessageContaining("preview not found");
        assertThatThrownBy(() -> rules.previewHosts(1, preview.previewId(), Impact.ADD, 1, 10))
                .isInstanceOf(BusinessException.class).hasMessageContaining("preview not found");
        assertThatThrownBy(() -> rules.publishForAi(null, 2, preview.previewId(), deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("preview not found");
        assertThatThrownBy(() -> rules.publishForAi(null, 1, preview.previewId(), Instant.now().minusSeconds(1)))
                .isInstanceOf(BusinessException.class).hasMessageContaining("expired");
        long id = rules.publishForAi(null, 1, preview.previewId(), deadline).clusterId();
        assertThat(context.getBean(RuleRepository.class).findVersion(id, 1).storedFactsOnly()).isTrue();
        assertThatThrownBy(() -> rules.publishForAi(null, 1, preview.previewId(), deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("already published");
        assertThat(rules.listForAi(1, 1, 10).items()).singleElement().satisfies(item -> {
            assertThat(item.clusterId()).isEqualTo(id);
            assertThat(item.visibleMembers()).isZero();
        });
        assertThatThrownBy(() -> rules.previewForAi(id, 2, "Wrong executor", null, ubuntu, schedule, 1L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("manual rule editor");
        var edit = rules.previewForAi(id, 1, "Renamed", null, ubuntu, schedule, 1L).preview();
        insertHost("newly-visible", null);
        assertThatThrownBy(() -> rules.publishForAi(id, 1, edit.previewId(), deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("preview changed");
        var renewed = rules.previewForAi(id, 1, "Renamed", null, ubuntu,
                new Schedule(Frequency.DAILY, "01:30", null, null), 1L).preview();
        assertThat(rules.publishForAi(id, 1, renewed.previewId(), deadline).ruleVersion()).isEqualTo(2);
        assertThat(rules.getForAi(id, 1).schedule()).isEqualTo(schedule);
        assertThat(rules.getForAi(id, 1).description()).isEqualTo("Observed");
        assertThat(rules.getForAi(id, 1).executorId()).isEqualTo(1);
        rules.pause(id, 1);
        assertThatThrownBy(() -> rules.previewForAi(id, 1, "Renamed", null, ubuntu, schedule, 2L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("manual rule editor");
    }

    @Test
    void aiDeletionChecksVersionRevisionAndVisibilityBeforeReusingManualDelete() {
        RuleService rules = context.getBean(RuleService.class);
        var ubuntu = new RuleNode(Operator.ALL, List.of(new RuleNode(null, null, ConditionType.UBUNTU, null)), null, null);
        var schedule = new Schedule(Frequency.DAILY, "03:00", null, "UTC");
        Instant deadline = Instant.now().plusSeconds(30);
        String token = rules.previewForAi(null, 1, "AI Ubuntu", null, ubuntu, schedule, null).preview().previewId();
        long id = rules.publishForAi(null, 1, token, deadline).clusterId();
        var deletion = rules.previewDeletionForAi(id, 1, 1);
        assertThatThrownBy(() -> rules.deleteForAi(2, deletion, deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("preview not found");
        insertHost("private-id", null);
        context.getBean(RuleMembership.class).pin(id, 1, "private-id", 1, null);
        assertThatThrownBy(() -> rules.deleteForAi(1, deletion, deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("preview changed");
        var second = rules.previewDeletionForAi(id, 1, 1);
        jdbc.update("UPDATE host_identity SET active=FALSE WHERE agent_id='private-id'");
        assertThat(rules.getForAi(id, 1).visibleMembers()).isZero();
        assertThatThrownBy(() -> rules.deleteForAi(1, second, deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("manual cluster controls");
        jdbc.update("UPDATE host_identity SET active=TRUE WHERE agent_id='private-id'");
        token = rules.previewForAi(id, 1, "AI Ubuntu", null, ubuntu, schedule, 1L).preview().previewId();
        rules.publishForAi(id, 1, token, deadline);
        assertThatThrownBy(() -> rules.deleteForAi(1, second, deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("preview changed");
        var latest = rules.previewDeletionForAi(id, 1, 2);
        rules.deleteForAi(1, latest, deadline);
        assertThat(count("cluster")).isZero();
        assertThat(count("cluster_rule_current")).isZero();
        assertThat(count("agent")).isOne();
        assertThatThrownBy(() -> rules.deleteForAi(1, latest, deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("Cluster not found");
    }

    @Test
    void aiCannotInspectOrMutateShellEvenUsingAManualPreview() throws Exception {
        RuleService rules = context.getBean(RuleService.class);
        var ubuntu = new RuleNode(Operator.ALL, List.of(new RuleNode(null, null, ConditionType.UBUNTU, null)), null, null);
        var shell = new RuleNode(Operator.ANY, List.of(ubuntu, new RuleNode(null, null, ConditionType.SHELL, null,
                new ShellCondition("echo frozen-contents", "frozen-name", ShellComparison.EQUALS, "frozen-expected"))),
                null, null);
        var schedule = new Schedule(Frequency.DAILY, "03:00", null, "UTC");
        Instant deadline = Instant.now().plusSeconds(30);
        assertThatThrownBy(() -> rules.previewForAi(null, 1, "Shell", null, shell, schedule, null))
                .isInstanceOf(BusinessException.class).hasMessageContaining("manual rule editor");
        var tasks = context.getBean(TaskService.class);
        when(tasks.prepare(any(), eq(1L))).thenAnswer(call ->
                new TaskPreparation(call.getArgument(0), RiskAssessment.of(RiskLevel.LOW, List.of())));
        var draft = new Draft("Shell", null, shell, schedule, null, null, null, null);
        String token = rules.preview(null, 1, draft).previewId();
        assertThatThrownBy(() -> rules.publishForAi(null, 1, token, deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("preview not found");
        long id = rules.publish(null, 1, token).clusterId();
        assertThat(context.getBean(RuleRepository.class).findVersion(id, 1).storedFactsOnly()).isFalse();
        assertThat(json.writeValueAsString(rules.getForAi(id, 1)))
                .contains("\"hasShell\":true").doesNotContain("frozen-contents", "frozen-name", "frozen-expected");
        assertThat(json.writeValueAsString(rules.overview(id, 1))).contains("echo frozen-contents");
        assertThatThrownBy(() -> rules.previewForAi(id, 1, "Replacement", null, ubuntu, schedule, 1L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("manual rule editor");
        assertThatThrownBy(() -> rules.previewDeletionForAi(id, 1, 1))
                .isInstanceOf(BusinessException.class).hasMessageContaining("manual rule editor");
        var clusters = context.getBean(ClusterService.class);
        assertThatThrownBy(() -> clusters.deleteManual(id))
                .isInstanceOf(BusinessException.class).hasMessageContaining("Rule cluster");
        clusters.delete(id);
        assertThat(count("cluster")).isZero();

        String initial = rules.previewForAi(null, 1, "Initially observational", null, ubuntu, schedule, null)
                .preview().previewId();
        long changed = rules.publishForAi(null, 1, initial, deadline).clusterId();
        String aiEdit = rules.previewForAi(changed, 1, "AI edit", null, ubuntu, schedule, 1L).preview().previewId();
        var aiDelete = rules.previewDeletionForAi(changed, 1, 1);
        String manualEdit = rules.preview(changed, 1,
                new Draft("Switched to Shell", null, shell, schedule, null, 1L, Execution.KEEP, null)).previewId();
        rules.publish(changed, 1, manualEdit);
        assertThatThrownBy(() -> rules.publishForAi(changed, 1, aiEdit, deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("manual rule editor");
        assertThatThrownBy(() -> rules.deleteForAi(1, aiDelete, deadline))
                .isInstanceOf(BusinessException.class).hasMessageContaining("manual rule editor");
        assertThat(rules.getForAi(changed, 1).hasShell()).isTrue();
        verify(tasks, never()).createAndDispatch(any(), anyLong());
    }

    @Test
    void rejectsDuplicateKeysTrailingDocumentsAndUnboundedChunkedBodyBeforeWriting() throws Exception {
        for (String unsafe : List.of("{\"previewId\":\"a\",\"previewId\":\"b\"}", "{\"previewId\":1}",
                "{\"previewId\":\"a\"} {}", "{\"previewId\":\"a\",\"draft\":{}}")) {
            mvc.perform(post(PATH + "/rules").principal(actor(1)).contentType(MediaType.APPLICATION_JSON).content(unsafe))
                    .andExpect(status().isBadRequest());
        }
        var reads = new AtomicInteger();
        var chunked = new MockHttpServletRequest() {
            @Override
            public long getContentLengthLong() { return -1; }

            @Override
            public ServletInputStream getInputStream() {
                return new ServletInputStream() {
                    @Override public boolean isFinished() { return false; }
                    @Override public boolean isReady() { return true; }
                    @Override public void setReadListener(ReadListener listener) { }
                    @Override public int read() { reads.incrementAndGet(); return ' '; }
                };
            }
        };
        assertThatThrownBy(() -> controller.publishNew(new ActiveUser(1L, "user1"), chunked))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(413));
        assertThat(reads).hasValue(256 * 1024 + 1);
        assertThat(count("cluster_rule_preview")).isZero();
    }

    private JsonNode preview(Long id, String draft) throws Exception {
        var request = id == null ? post(PATH + "/rules/preview") : post(PATH + "/{id}/rule/preview", id);
        return json.readTree(mvc.perform(request.principal(actor(1)).contentType(MediaType.APPLICATION_JSON).content(draft))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
    }

    private JsonNode publish(Long id, String token) throws Exception {
        var request = id == null ? post(PATH + "/rules") : put(PATH + "/{id}/rule", id);
        return json.readTree(mvc.perform(request.principal(actor(1)).contentType(MediaType.APPLICATION_JSON)
                        .content(confirm(token))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data");
    }

    private static String confirm(String token) { return "{\"previewId\":\"" + token + "\"}"; }

    private static UsernamePasswordAuthenticationToken actor(long id) {
        return new UsernamePasswordAuthenticationToken(id, null, List.of());
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private long fieldId(long id, String label) {
        return jdbc.queryForObject("SELECT id FROM cluster_custom_field WHERE cluster_id=? AND label=?",
                Long.class, id, label);
    }

    private void insertHost(String id, String distribution) {
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,'127.0.0.1',1)", id, id);
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,TRUE)", id);
        if (distribution != null) {
            Instant observed = Instant.now().minusSeconds(60);
            var os = new HostFactsView.Section("OS", "COMPLETE", observed, observed, null,
                    Map.of("distributionId", distribution));
            when(facts.readMany(argThat(targets -> targets.containsKey(id))))
                    .thenReturn(Map.of(id, new HostFactsView(id, 1, null, List.of(os))));
        }
    }

    @EnableTransactionManagement
    static class TransactionConfiguration {}
}
