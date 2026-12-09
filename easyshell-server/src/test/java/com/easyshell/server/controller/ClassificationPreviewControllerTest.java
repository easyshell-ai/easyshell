package com.easyshell.server.controller;

import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.config.WebMvcConfig;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.CurrentUserArgumentResolver;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.ClusterMembershipService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.classification.ClassificationPreviewService;
import com.easyshell.server.service.classification.RuleShellService;
import com.easyshell.server.service.classification.RuleTemplateService;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.service.facts.HostFactsView;
import com.easyshell.server.service.facts.HostFactsView.Section;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ClassificationPreviewControllerTest {
    private static final String PATH = "/api/v1/cluster/9/classification-preview";
    private static final Instant OBSERVED = Instant.now().minusSeconds(60);
    private final HostFactsService facts = mock(HostFactsService.class);
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        var dataSource = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        var users = mock(UserRepository.class);
        when(users.findById(1L)).thenReturn(Optional.of(user(1L, 1)));
        when(users.findById(2L)).thenReturn(Optional.of(user(2L, 0)));
        var lite = new LiteUserAccess(users);
        var identities = new HostIdentityService(jdbc, mock(AgentRepository.class));
        var service = new ClassificationPreviewService(jdbc, lite, new HostAclService(identities, users), facts,
                mock(RuleTemplateService.class), mock(RuleShellService.class));
        var resolver = new CurrentUserArgumentResolver(lite);
        List<HttpMessageConverter<?>> converters = new ArrayList<>();
        new WebMvcConfig(resolver).extendMessageConverters(converters);
        mvc = MockMvcBuilders.standaloneSetup(new ClassificationPreviewController(service))
                .setCustomArgumentResolvers(resolver)
                .setMessageConverters(converters.toArray(HttpMessageConverter<?>[]::new))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void activeCandidatesArePagedAndCountedIndependentlyFromMembershipAndWithoutWrites() throws Exception {
        jdbc.update("INSERT INTO cluster (id, name, membership_revision) VALUES (9, 'preview', 7)");
        insertHost("z-match", 1L, true);
        insertHost("b-old-proof", 2L, true);
        insertHost("a-miss", 1L, true);
        insertHost("retired", 2L, false);
        insertHost("unbound", null, false);
        addMember("a-miss");
        addMember("b-old-proof");
        addMember("retired");
        addMember("unbound");
        jdbc.update("""
                INSERT INTO host_software_inventory (agent_id, software_name, software_type,
                    is_docker_container, detected_at)
                VALUES ('b-old-proof', 'MySQL Server', 'database', FALSE, CURRENT_TIMESTAMP)
                """);

        Map<String, Long> expected = Map.of("a-miss", 1L, "b-old-proof", 2L, "z-match", 1L);
        when(facts.readMany(expected)).thenReturn(Map.of(
                "a-miss", proof("a-miss", 1, "false"),
                "b-old-proof", proof("b-old-proof", 1, "false"),
                "z-match", proof("z-match", 1, "true"),
                "retired", proof("retired", 2, "true")));

        mvc.perform(get(PATH).param("template", "MYSQL_SYSTEM_PACKAGE").principal(principal(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.template").value("MYSQL_SYSTEM_PACKAGE"))
                .andExpect(jsonPath("$.data.evaluatedAt").isString())
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.size").value(20))
                .andExpect(jsonPath("$.data.total").value(3))
                .andExpect(jsonPath("$.data.membershipRevision").value(7))
                .andExpect(jsonPath("$.data.counts.match").value(1))
                .andExpect(jsonPath("$.data.counts.miss").value(1))
                .andExpect(jsonPath("$.data.counts.unknown").value(1))
                .andExpect(jsonPath("$.data.counts.members").value(2))
                .andExpect(jsonPath("$.data.items.length()").value(3))
                .andExpect(jsonPath("$.data.items[0].agentId").value("a-miss"))
                .andExpect(jsonPath("$.data.items[0].hostname").value("host-a-miss"))
                .andExpect(jsonPath("$.data.items[0].member").value(true))
                .andExpect(jsonPath("$.data.items[0].decision").value("MISS"))
                .andExpect(jsonPath("$.data.items[0].reason").value("MYSQL_SERVER_NOT_INSTALLED"))
                .andExpect(jsonPath("$.data.items[0].source").value("DPKG"))
                .andExpect(jsonPath("$.data.items[0].observedAt").value(OBSERVED.toString()))
                .andExpect(jsonPath("$.data.items[1].agentId").value("b-old-proof"))
                .andExpect(jsonPath("$.data.items[1].generation").value(2))
                .andExpect(jsonPath("$.data.items[1].member").value(true))
                .andExpect(jsonPath("$.data.items[1].decision").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.items[1].reason").value("EVIDENCE_UNAVAILABLE"))
                .andExpect(jsonPath("$.data.items[1].source").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.items[2].agentId").value("z-match"))
                .andExpect(jsonPath("$.data.items[2].member").value(false))
                .andExpect(jsonPath("$.data.items[2].decision").value("MATCH"));

        mvc.perform(get(PATH).param("template", "MYSQL_SYSTEM_PACKAGE").param("page", "2").param("size", "1")
                        .principal(principal(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].agentId").value("b-old-proof"))
                .andExpect(jsonPath("$.data.counts.members").value(2))
                .andExpect(jsonPath("$.data.total").value(3));
        mvc.perform(get(PATH).param("template", "MYSQL_SYSTEM_PACKAGE").param("page", "2147483647").param("size", "100")
                        .principal(principal(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty());
        verify(facts, times(3)).readMany(expected);
        verifyNoMoreInteractions(facts);

        assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id = 9", Long.class)).isEqualTo(7);
        assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id = 9", String.class))
                .containsExactlyInAnyOrder("a-miss", "b-old-proof", "retired", "unbound");

        var writer = new ClusterMembershipService(jdbc);
        transactions.executeWithoutResult(status -> {
            writer.addAgents(9L, List.of("z-match"));
            // The other connection must see the old roster and revision while the writer holds its locks.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                    mvc.perform(get(PATH).param("template", "MYSQL_SYSTEM_PACKAGE").principal(principal(1L)))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.data.membershipRevision").value(7))
                            .andExpect(jsonPath("$.data.counts.members").value(2))
                            .andExpect(jsonPath("$.data.items[2].member").value(false)));
        });
        mvc.perform(get(PATH).param("template", "MYSQL_SYSTEM_PACKAGE").principal(principal(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.membershipRevision").value(8))
                .andExpect(jsonPath("$.data.counts.members").value(3))
                .andExpect(jsonPath("$.data.items[2].member").value(true));
    }

    @Test
    void anonymousAndDisabledAccountsCannotReadThePreviewOrLearnClusterExistence() throws Exception {
        jdbc.update("INSERT INTO cluster (id, name) VALUES (10, 'another cluster')");
        mvc.perform(get(PATH).param("template", "UBUNTU")).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).param("template", "UBUNTU").principal(principal(2L)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.data.total").doesNotExist());
        mvc.perform(get("/api/v1/cluster/10/classification-preview").param("template", "UBUNTU").principal(principal(2L)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.data.membershipRevision").doesNotExist());
        mvc.perform(get(PATH).param("template", "UBUNTU").principal(principal(1L)))
                .andExpect(status().isNotFound());
        verifyNoInteractions(facts);
    }

    @Test
    void confirmedManualAddRollsBackWhenOnePreviewGenerationIsNoLongerCurrent() {
        jdbc.update("INSERT INTO cluster (id, name, membership_revision) VALUES (9, 'preview', 7)");
        insertHost("a-current", 1L, true);
        insertHost("b-replaced", 2L, true);
        var writer = new ClusterMembershipService(jdbc);
        var targets = List.of("a-current", "b-replaced");
        assertThatThrownBy(() -> transactions.executeWithoutResult(status ->
                writer.addAgents(9L, targets, Map.of("a-current", 1L, "b-replaced", 1L))))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("CLUSTER_CANDIDATE_CHANGED"));
        assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id = 9", String.class)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id = 9", Long.class)).isEqualTo(7);
        transactions.executeWithoutResult(status ->
                writer.addAgents(9L, targets, Map.of("a-current", 1L, "b-replaced", 2L)));
        assertThat(jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id = 9", String.class))
                .containsExactlyInAnyOrder("a-current", "b-replaced");
        assertThat(jdbc.queryForObject("SELECT membership_revision FROM cluster WHERE id = 9", Long.class)).isEqualTo(8);
    }

    @Test
    void emptyRosterAndInvalidParametersRespectTheGetContract() throws Exception {
        jdbc.update("INSERT INTO cluster (id, name) VALUES (9, 'empty')");
        mvc.perform(get(PATH).param("template", "UBUNTU").principal(principal(1L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.membershipRevision").value(1))
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.items").isEmpty());
        mvc.perform(get(PATH).param("template", "MYSQL").principal(principal(1L)))
                .andExpect(status().isBadRequest());
        mvc.perform(get(PATH).param("template", "UBUNTU").param("page", "0").principal(principal(1L)))
                .andExpect(status().isBadRequest());
        mvc.perform(get(PATH).param("template", "UBUNTU").param("size", "101").principal(principal(1L)))
                .andExpect(status().isBadRequest());
        verify(facts, never()).readMany(anyMap());
    }

    private void insertHost(String id, Long generation, boolean active) {
        jdbc.update("INSERT INTO agent (id, hostname, ip, status) VALUES (?, ?, '192.0.2.3', 0)", id, "host-" + id);
        if (generation != null) {
            jdbc.update("INSERT INTO host_identity (agent_id, generation, active) VALUES (?, ?, ?)", id, generation, active);
        }
    }

    private void addMember(String id) {
        jdbc.update("INSERT INTO cluster_agent (cluster_id, agent_id) VALUES (9, ?)", id);
    }

    private static User user(long id, int status) {
        var user = new User();
        user.setId(id);
        user.setStatus(status);
        user.setUsername("operator");
        return user;
    }

    private static UsernamePasswordAuthenticationToken principal(long id) {
        return UsernamePasswordAuthenticationToken.authenticated(id, null, List.of());
    }

    private static HostFactsView proof(String id, long generation, String installed) {
        return new HostFactsView(id, generation, null, List.of(new Section("PACKAGES", "COMPLETE",
                OBSERVED, OBSERVED, null, Map.of("mysqlServerInstalled", installed))));
    }
}
