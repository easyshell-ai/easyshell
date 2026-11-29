package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.ClusterCustomFieldRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import db.support.ClusterCustomFieldSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClusterCustomFieldServiceTest {

    private JdbcTemplate jdbc;
    private ClusterCustomFieldService service;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:cluster_fields_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE cluster (id BIGINT PRIMARY KEY, name VARCHAR(128) NOT NULL, "
                + "membership_revision BIGINT NOT NULL)");
        jdbc.execute("CREATE TABLE cluster_agent (cluster_id BIGINT NOT NULL, agent_id VARCHAR(64) NOT NULL, "
                + "PRIMARY KEY (cluster_id, agent_id))");
        ClusterCustomFieldSchema.install(dataSource.getConnection());
        jdbc.update("INSERT INTO cluster(id,name,membership_revision) VALUES(1,'prod',1)");
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(1,'h1')");
        service = new ClusterCustomFieldService(jdbc, new ObjectMapper());
    }

    @Test
    void definitionsValuesAndHostReadsShareOneValidatedShape() {
        service.reconcile(1L, List.of(
                field(null, "Environment", "text", List.of(), true, 0),
                field(null, "Tier", "single_select", List.of("prod", "test"), false, 1),
                field(null, "Tags", "multi_select", List.of("a", "b"), false, 2)));

        var definitions = service.listFields(1L);
        assertThat(definitions).hasSize(3);
        long env = definitions.get(0).getId();
        long tier = definitions.get(1).getId();
        long tags = definitions.get(2).getId();

        assertThatThrownBy(() -> service.validateValues(1L, Map.of()))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getMessage()).contains("Environment"));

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

        service.validateValues(1L, Map.of(String.valueOf(tier), "prod"))
                .forEach((key, value) -> service.saveValues(1L, List.of("h1"), Map.of(key, value)));
        assertThat(service.valuesByAgent(1L).get("h1")).containsKey(String.valueOf(tier));

        // Changing the field type clears values that no longer satisfy the new definition.
        service.reconcile(1L, List.of(field(tier, "Tier", "text", List.of(), false, 0)));
        assertThat(service.listFields(1L).get(0).getType()).isEqualTo("text");
        assertThat(service.valuesByAgent(1L).get("h1")).isNull();
    }

    @Test
    void removingADefinitionOrMemberRemovesItsValues() {
        service.reconcile(1L, List.of(field(null, "Owner", "text", List.of(), false, 0)));
        long owner = service.listFields(1L).get(0).getId();
        service.saveValues(1L, List.of("h1"), Map.of(owner, "alice"));
        service.deleteMember(1L, "h1");
        assertThat(service.valuesByAgent(1L)).isEmpty();

        service.reconcile(1L, List.of());
        assertThat(service.listFields(1L)).isEmpty();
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
