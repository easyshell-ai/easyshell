package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ProviderConnectionPlanReferenceTest {
    private static final String SELECTION = "{\"provider\":\"conn_a\",\"model\":\"chat\"}";
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));
    private final ProviderConnectionRepository repository = new ProviderConnectionRepository(jdbc);
    private final ProviderConnectionService service = new ProviderConnectionService(repository,
            mock(ProviderModelDiscoveryService.class), mock(SystemConfigRepository.class),
            mock(CryptoUtils.class), new ObjectMapper(), mock(ModelOutboundPolicy.class));
    private long selected;

    @BeforeEach
    void setup() {
        service.setJdbc(jdbc);
        repository.insertConnection("conn_a", "A", null, "OLLAMA", "NONE", null, null, 1L);
        selected = repository.addModel("conn_a", "chat", "Chat", "MANUAL", true, null, null, null, null);
    }

    @Test
    void disabledScriptStillUsesItsSelectedModel() {
        schedule("custom", "conn_a", "chat", null);
        assertSelectionProtected();
    }

    @Test
    void securityPolicyMatchesDecodedFieldsAfterMalformedRow() {
        schedule("SECURITY_SCAN", null, null, "{\"provider\":\"conn_a\",");
        schedule("SECURITY_SCAN", null, null,
                "{\"objective\":\"audit\",\"provider\":\" conn_\\u0061 \",\"model\":\" chat \"}");
        assertSelectionProtected();
    }

    @Test
    void operationsPlanIsFoundBeyondTheFirstBatchOfUnrelatedMentions() {
        jdbc.update("""
                INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled)
                SELECT 1,1,'Other','{"objective":"conn_a"}',FALSE FROM SYSTEM_RANGE(1, 65)
                """);
        plan(SELECTION, false);
        assertSelectionProtected();
    }

    @Test
    void unrelatedFieldsStaleColumnsMalformedJsonAndDeletedPlansDoNotBlockRemoval() {
        schedule("custom", "conn_ab", "chat", SELECTION);
        schedule("SECURITY_SCAN", "conn_a", "chat", "{\"notifyPolicy\":" + SELECTION + "}");
        plan(SELECTION + " trailing", false);
        plan(SELECTION, true);

        service.deleteModel("conn_a", selected);
        service.archive("conn_a", 1);
        assertThat(repository.findModelById(selected)).isEmpty();
        assertThat(repository.findConnection("conn_a").orElseThrow().archivedAt()).isNotNull();
    }

    private void assertSelectionProtected() {
        assertThatThrownBy(() -> service.archive("conn_a", 1))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> service.deleteModel("conn_a", selected))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        long other = repository.addModel("conn_a", "chat-v2", "Other", "MANUAL", true, null, null, null, null);
        service.deleteModel("conn_a", other);
        assertThat(repository.findModelById(other)).isEmpty();
        assertThat(repository.findModelById(selected)).isPresent();
        assertThat(repository.findConnection("conn_a").orElseThrow().archivedAt()).isNull();
    }

    private void schedule(String type, String provider, String model, String policy) {
        jdbc.update("""
                INSERT INTO ai_scheduled_task(name,task_type,target_type,target_ids,cron_expression,enabled,
                    ai_provider,ai_model,security_policy_json)
                VALUES('Task',?,'agent','node','0 0 * * * *',FALSE,?,?,?)
                """, type, provider, model, policy);
    }

    private void plan(String definition, boolean deleted) {
        jdbc.update("""
                INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled,deleted)
                VALUES(1,1,'Plan',?,FALSE,?)
                """, definition, deleted);
    }
}
