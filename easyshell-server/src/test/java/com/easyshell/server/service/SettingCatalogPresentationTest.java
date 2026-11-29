package com.easyshell.server.service;

import com.easyshell.server.ai.config.AiConfigRefreshService;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.impl.SystemConfigServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("Setting presentation ownership")
class SettingCatalogPresentationTest {

    @Test
    void supportedMemoryKeysAreNotHiddenOrMissing() {
        var retrieval = SettingCatalog.definition("ai.memory.retrieval-top-k");
        assertThat(retrieval.supportStatus()).isEqualTo("SUPPORTED");
        assertThat(retrieval.ownerPage()).isEqualTo("advanced");
        assertThat(retrieval.defaultValue()).isEqualTo("5");

        var budget = SettingCatalog.definition("ai.memory.token-budget-ratio");
        assertThat(budget.supportStatus()).isEqualTo("SUPPORTED");
        assertThat(budget.ownerPage()).isEqualTo("advanced");
        assertThat(budget.visibility()).isEqualTo("advanced");
    }

    @Test
    void everySupportedKeyHasOneNormalOwnerAndDiagnosticsAreExplicit() {
        for (var definition : SettingCatalog.definitions()) {
            assertThat(definition.ownerPage()).as(definition.key()).isNotBlank();
            assertThat(definition.visibility()).as(definition.key())
                    .isIn("normal", "advanced", "diagnostic");
            if (!"SUPPORTED".equals(definition.supportStatus())) {
                assertThat(definition.visibility()).as(definition.key()).isEqualTo("diagnostic");
            }
        }
        assertThat(SettingCatalog.definition("ai.risk.banned-commands").ownerPage()).isEqualTo("security");
        assertThat(SettingCatalog.definition("ai.channel.telegram.bot-token").ownerPage()).isEqualTo("channels");
        assertThat(SettingCatalog.definition("server.external-url").ownerPage()).isEqualTo("system");
    }

    @Test
    void compactionRecoveryKeysExposeSafeBounds() {
        var stale = SettingCatalog.definition("ai.compaction.stale-minutes");
        assertThat(stale.supportStatus()).isEqualTo("SUPPORTED");
        assertThat(stale.type()).isEqualTo("integer");
        assertThat(stale.minimum()).isEqualTo(1.0);

        var cooldown = SettingCatalog.definition("ai.compaction.failure-cooldown-minutes");
        assertThat(cooldown.supportStatus()).isEqualTo("SUPPORTED");
        assertThat(cooldown.type()).isEqualTo("integer");
        assertThat(cooldown.minimum()).isEqualTo(0.0);
    }

    @Test
    void genericListingMaterialisesCatalogDefaultsWithoutInventingSecrets() {
        var repository = mock(SystemConfigRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        var service = new SystemConfigServiceImpl(repository, mock(AiConfigRefreshService.class));

        var rows = service.findAll();

        assertThat(rows).anySatisfy(row -> {
            assertThat(row.getConfigKey()).isEqualTo("ai.memory.retrieval-top-k");
            assertThat(row.getConfigValue()).isEqualTo("5");
        });
        assertThat(rows).noneMatch(row -> row.getConfigKey().equals("ai.openai.api-key"));
        assertThat(rows).noneMatch(row -> row.getConfigKey().startsWith("ai.channel."));
    }
}
