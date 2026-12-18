package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.ClusterCustomFieldRequest;
import com.easyshell.server.service.ClusterCustomFieldService.HostCustomFieldValue;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClusterCustomFieldServiceTest {

    private JdbcTemplate jdbc;
    private ClusterCustomFieldService service;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));
        jdbc.update("INSERT INTO cluster(id,name,membership_revision) VALUES(1,'prod',1)");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(1,'h1')");
        service = new ClusterCustomFieldService(jdbc, new ObjectMapper());
    }

    @AfterEach
    void close() {
        jdbc.execute("SHUTDOWN");
    }

    @Test
    void definitionsValuesAndHostReadsShareOneValidatedShape() {
        service.reconcile(1L, List.of(
                field(null, "Environment", "text", List.of(), true, 0),
                field(null, "Tier", "single_select", List.of("prod", "test"), false, 1),
                field(null, "Tags", "multi_select", List.of("a", "b"), false, 2)));

        var definitions = service.listFields(1L);
        assertThat(definitions).hasSize(3);
        assertThat(service.listAllFields().get(1L)).containsExactlyElementsOf(definitions);
        long env = definitions.get(0).getId();
        long tier = definitions.get(1).getId();
        long tags = definitions.get(2).getId();

        assertThatThrownBy(() -> service.validateValues(1L, Map.of()))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(400));

        var normalized = service.validateValues(1L, Map.of(
                String.valueOf(env), " production ",
                String.valueOf(tier), "prod",
                String.valueOf(tags), List.of("a", "b", "a")));
        assertThat(normalized.get(env)).isEqualTo("production");
        assertThat(normalized.get(tier)).isEqualTo("prod");
        assertThat(normalized.get(tags)).isEqualTo(List.of("a", "b"));
        service.saveValues(1L, List.of("h1"), normalized);

        var values = service.valuesByAgent(1L).get("h1");
        assertThat(values).containsEntry(String.valueOf(env), "production")
                .containsEntry(String.valueOf(tier), "prod")
                .containsEntry(String.valueOf(tags), List.of("a", "b"));
        assertThat(service.forAgent("h1")).hasSize(3)
                .allSatisfy(value -> assertThat(value.clusterName()).isEqualTo("prod"));
    }

    @Test
    void sharedMembershipsKeepEachHostsValuesAndOrderedDefinitions() {
        jdbc.update("INSERT INTO cluster(id,name,membership_revision) VALUES(2,'dev',1),(3,'empty',1)");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(1,'h2'),(2,'h1'),(3,'h3')");
        service.reconcile(1L, List.of(
                field(null, "Owner", "text", List.of(), false, 1),
                field(null, "Zone", "text", List.of(), false, 0),
                field(null, "Rack", "text", List.of(), false, 0)));
        service.reconcile(2L, List.of(field(null, "Owner", "text", List.of(), false, 0)));
        var prod = service.listFields(1L);
        long owner = prod.get(2).getId();
        long devOwner = service.listFields(2L).get(0).getId();
        service.saveValues(1L, List.of("h1"), Map.of(owner, "alice"));
        service.saveValues(1L, List.of("h2"), Map.of(owner, "bob"));
        service.saveValues(2L, List.of("h1"), Map.of(devOwner, "carol"));

        var result = service.forAgents(List.of("h2", "missing", "h1", "h3", "h2"));
        assertThat(result.keySet()).containsExactly("h2", "h1");
        var zone = new HostCustomFieldValue(1L, "prod", prod.get(0).getId(), "Zone", "text", null);
        var rack = new HostCustomFieldValue(1L, "prod", prod.get(1).getId(), "Rack", "text", null);
        assertThat(result.get("h1")).containsExactly(
                new HostCustomFieldValue(2L, "dev", devOwner, "Owner", "text", "carol"), zone, rack,
                new HostCustomFieldValue(1L, "prod", owner, "Owner", "text", "alice"));
        assertThat(result.get("h2")).containsExactly(zone, rack,
                new HostCustomFieldValue(1L, "prod", owner, "Owner", "text", "bob"));
        assertThat(service.forAgent("h1")).isEqualTo(result.get("h1"));
        assertThat(service.forAgent("h3")).isEmpty();
    }

    @Test
    void collationAliasesCannotSupplyMembershipsOrValuesEvenAcrossBatches() {
        jdbc.execute("ALTER TABLE cluster_agent ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        jdbc.execute("ALTER TABLE cluster_agent_field ALTER COLUMN agent_id VARCHAR_IGNORECASE(64) NOT NULL");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(1,'h2 ')");
        service.reconcile(1L, List.of(field(null, "Owner", "text", List.of(), false, 0)));
        long owner = service.listFields(1L).get(0).getId();
        service.saveValues(1L, List.of("H1"), Map.of(owner, "alias"));
        service.saveValues(1L, List.of("h2 "), Map.of(owner, "exact"));
        assertThat(jdbc.queryForObject("""
                SELECT v.agent_id FROM cluster_agent ca JOIN cluster_agent_field v
                    ON ca.cluster_id=v.cluster_id AND ca.agent_id=v.agent_id WHERE ca.agent_id='H1'
                """, String.class)).isEqualTo("H1");

        assertThat(service.forAgents(List.of("H1", "h1 ", "h2"))).isEmpty();
        assertThat(service.forAgent("H1")).isEmpty();
        var ids = new ArrayList<>(List.of("H1", "h2 "));
        IntStream.range(0, 498).forEach(i -> ids.add("missing-" + i));
        ids.add("h1");
        var result = service.forAgents(ids);
        assertThat(result.keySet()).containsExactly("h2 ", "h1");
        assertThat(result.get("h2 ")).containsExactly(new HostCustomFieldValue(1L, "prod", owner, "Owner", "text", "exact"));
        assertThat(result.get("h1")).containsExactly(new HostCustomFieldValue(1L, "prod", owner, "Owner", "text", null));
    }

    @Test
    void readsOncePerFiveHundredDistinctNonblankHosts() {
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) SELECT 1,CONCAT('h',x) FROM SYSTEM_RANGE(2,1001)");
        service.reconcile(1L, List.of(field(null, "Owner", "text", List.of(), false, 0)));
        var count = new HostBatchReadCount(jdbc);
        assertThat(service.forAgents(null)).isEmpty();
        assertThat(service.forAgents(List.of())).isEmpty();
        assertThat(service.forAgents(Arrays.asList(null, "", " "))).isEmpty();
        assertThat(count.reads()).isZero();

        for (int size : List.of(1, 499, 500, 501, 1000, 1001)) {
            var ids = IntStream.rangeClosed(1, size).mapToObj(i -> "h" + i).toList();
            var request = new ArrayList<>(ids);
            request.addAll(Arrays.asList("h1", null, " "));
            assertThat(service.forAgents(request).keySet()).containsExactlyElementsOf(ids);
            assertThat(count.reads()).as("distinct hosts: %s", size).isEqualTo((size + 499) / 500);
        }
    }

    @Test
    void onlySingleHostReadsKeepTheUnavailableTableFallback() {
        jdbc.execute("DROP TABLE cluster_agent_field");
        assertThatThrownBy(() -> service.forAgents(List.of("h1"))).isInstanceOf(DataAccessException.class);
        assertThat(service.forAgent("h1")).isEmpty();
    }

    @Test
    void unknownFieldsInvalidOptionsAndChangedTypesAreHandledSafely() {
        service.reconcile(1L, List.of(
                field(null, "Tier", "single_select", List.of("prod", "test"), true, 0)));
        long tier = service.listFields(1L).get(0).getId();
        assertThatThrownBy(() -> service.validateValues(1L, Map.of("999", "x")))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.validateValues(1L, Map.of(String.valueOf(tier), "dev")))
                .isInstanceOf(BusinessException.class);

        var validated = service.validateValues(1L, Map.of(String.valueOf(tier), "prod"));
        service.saveValues(1L, List.of("h1"), validated);
        assertThat(service.valuesByAgent(1L).get("h1")).containsEntry(String.valueOf(tier), "prod");

        // Changing the field type clears values that no longer satisfy the new definition.
        service.reconcile(1L, List.of(field(tier, "Tier", "text", List.of(), false, 0)));
        assertThat(service.listFields(1L).get(0).getType()).isEqualTo("text");
        assertThat(service.valuesByAgent(1L).get("h1")).isNull();
    }

    @Test
    void removingADefinitionOrMemberRemovesItsValues() {
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(1,'h2')");
        service.reconcile(1L, List.of(field(null, "Owner", "text", List.of(), false, 0)));
        long owner = service.listFields(1L).get(0).getId();
        service.saveValues(1L, List.of("h1", "h2"), Map.of(owner, "alice"));
        assertThat(service.valuesByAgent(1L)).containsOnlyKeys("h1", "h2");
        service.deleteMember(1L, "h1");
        assertThat(service.valuesByAgent(1L)).containsOnlyKeys("h2");

        service.reconcile(1L, List.of());
        assertThat(service.listFields(1L)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cluster_agent_field WHERE field_id=?",
                Integer.class, owner)).isZero();
    }

    private static ClusterCustomFieldRequest field(Long id, String label, String type, List<String> options,
                                                   boolean required, int sortOrder) {
        var request = new ClusterCustomFieldRequest();
        request.setId(id);
        request.setLabel(label);
        request.setType(type);
        request.setOptions(options);
        request.setRequired(required);
        request.setSortOrder(sortOrder);
        return request;
    }
}
