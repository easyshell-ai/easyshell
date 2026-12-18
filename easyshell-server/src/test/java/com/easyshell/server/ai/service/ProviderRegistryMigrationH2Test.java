package com.easyshell.server.ai.service;

import db.support.ProviderRegistrySchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Provider registry schema and repository")
class ProviderRegistryMigrationH2Test {
    private ProviderConnectionRepository repository;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:provider_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa", "");
        try (var connection = dataSource.getConnection()) {
            ProviderRegistrySchema.install(connection);
        }
        repository = new ProviderConnectionRepository(new JdbcTemplate(dataSource));
    }

    @Test
    void connectionRevisionAndModelCatalogSurviveDiscoveryWithoutOverwritingOverrides() {
        repository.insertConnection("conn_1", "Primary", "openai", "OPENAI_CHAT_COMPATIBLE",
                "API_KEY", "https://primary.example/v1", "cipher", 9L);
        var inserted = repository.findConnection("conn_1").orElseThrow();
        assertThat(inserted.revision()).isEqualTo(1);

        assertThat(repository.updateConnection("conn_1", 1, "Renamed", "https://new.example/v1",
                null, true, false)).isEqualTo(1);
        var updated = repository.findConnection("conn_1").orElseThrow();
        assertThat(updated.displayName()).isEqualTo("Renamed");
        assertThat(updated.baseUrl()).isEqualTo("https://new.example/v1");
        assertThat(updated.revision()).isEqualTo(2);
        assertThat(repository.updateConnection("conn_1", 1, "Stale", null, null, null, false)).isZero();

        repository.upsertDiscoveredModel("conn_1", "model-a", "Model A", "{\"imageInput\":true}");
        var manual = repository.findModel("conn_1", "model-a").orElseThrow();
        repository.updateModel(manual.id(), true, "Custom A", 64000, null, "{\"temperature\":0.3}");
        repository.upsertDiscoveredModel("conn_1", "model-a", "Provider A", "{\"imageInput\":false}");
        var preserved = repository.findModel("conn_1", "model-a").orElseThrow();
        assertThat(preserved.displayName()).isEqualTo("Custom A");
        assertThat(preserved.contextWindow()).isEqualTo(64000);
        assertThat(preserved.capabilitiesJson()).isEqualTo("{\"imageInput\":false}");
        assertThat(preserved.paramsJson()).contains("0.3");
        assertThat(repository.lockDiscoveryTarget("conn_1", 1)).isFalse();
        assertThat(repository.lockDiscoveryTarget("conn_1", 2)).isTrue();
        repository.addModel("conn_1", "manual", "Custom", "MANUAL", true, null, 4096, null, null);
        repository.invalidateDiscovery("conn_1");
        var reset = repository.findModel("conn_1", "model-a").orElseThrow();
        assertThat(reset.missing()).isTrue();
        assertThat(repository.listModels("conn_1", false))
                .extracting(ProviderConnectionRepository.ModelRow::modelId).containsExactly("manual");
        assertThat(reset.capabilitiesJson()).isNull();
        assertThat(reset.contextWindow()).isEqualTo(64000);
        assertThat(reset.paramsJson()).isEqualTo(preserved.paramsJson());
        repository.upsertDiscoveredModel("conn_1", "model-a", "Model A", null);
        assertThat(repository.findModel("conn_1", "model-a").orElseThrow().missing()).isFalse();

        repository.upsertDiscoveredModel("conn_1", "model-b", "Model B", null);
        repository.markMissingExcept("conn_1", List.of("model-b"));
        assertThat(repository.findModel("conn_1", "model-a").orElseThrow().missing()).isTrue();
        var discovered = repository.findModel("conn_1", "model-b").orElseThrow();
        assertThat(discovered.missing()).isFalse();
        assertThat(discovered.enabled()).isTrue();
        repository.updateModel(discovered.id(), true, null, null, null, null);
        assertThat(repository.listModels("conn_1", false))
                .extracting(ProviderConnectionRepository.ModelRow::modelId).containsExactly("manual", "model-b");
    }
}
