package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.ClusterCustomFieldRequest;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;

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
