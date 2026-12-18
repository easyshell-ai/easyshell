package com.easyshell.server.service;

import com.easyshell.server.ai.config.AiConfigRefreshService;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.impl.SystemConfigServiceImpl;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("Setting presentation ownership")
class SettingCatalogPresentationTest {

    @Test
    void supportedMemoryKeysAreNotHiddenOrMissing() {
        var retrieval = SettingCatalog.definition("ai.memory.retrieval-top-k");
        assertThat(retrieval.supportStatus()).isEqualTo("SUPPORTED");
        assertThat(retrieval.ownerPage()).isEqualTo("memory");
        assertThat(retrieval.defaultValue()).isEqualTo("5");

        var budget = SettingCatalog.definition("ai.memory.token-budget-ratio");
        assertThat(budget.supportStatus()).isEqualTo("SUPPORTED");
        assertThat(budget.ownerPage()).isEqualTo("memory");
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
    void compactionExposesOperatorControlsAndHidesRecoveryInternals() {
        var enabled = SettingCatalog.definition("ai.compaction.enabled");
        assertThat(enabled.ownerPage()).isEqualTo("advanced");
        assertThat(enabled.visibility()).isEqualTo("advanced");
        assertThat(enabled.defaultValue()).isEqualTo("true");

        var keep = SettingCatalog.definition("ai.compaction.keep-tokens");
        assertThat(keep.visibility()).isEqualTo("advanced");
        assertThat(keep.defaultValue()).isEqualTo("15000");

        for (String key : List.of("ai.compaction.stale-minutes", "ai.compaction.failure-cooldown-minutes",
                "ai.compaction.provider", "ai.compaction.summary-input-max-chars")) {
            assertThat(SettingCatalog.definition(key).visibility()).as(key).isEqualTo("diagnostic");
        }
    }

    @Test
    void visibleDefaultsMatchRuntimeBehavior() {
        assertThat(SettingCatalog.known("ai.orchestrator.max-consecutive-errors")).isFalse();
        assertThat(SettingCatalog.definition("ai.sop.confidence-threshold").defaultValue()).isEqualTo("0.7");
        assertThat(SettingCatalog.definition("ai.context.tool-result-max-length").defaultValue()).isEqualTo("3000");
        assertThat(SettingCatalog.definition("ai.tool.output-max-lines").defaultValue()).isEqualTo("200");
        assertThat(SettingCatalog.definition("ai.compaction.enabled").defaultValue()).isEqualTo("true");
    }

    @Test
    void retiredChatAutomationHasNoCatalogEntriesOrSyntheticDefaults() {
        var repository = mock(SystemConfigRepository.class);
        when(repository.findAll()).thenReturn(List.of());
        var rows = new SystemConfigServiceImpl(repository, mock(AiConfigRefreshService.class)).findAll();
        var definitions = SettingCatalog.definitions();
        for (String prefix : List.of("ai.planning.", "ai.plan.", "ai.review.", "ai.dag.", "ai.adaptive.")) {
            assertThat(definitions).noneMatch(definition -> definition.key().startsWith(prefix));
            assertThat(rows).noneMatch(row -> row.getConfigKey().startsWith(prefix));
        }
    }

    @Test
    void compactionBufferAcceptsOnlyTokensOrAPercentage() {
        SettingCatalog.validate("ai.compaction.buffer", "15%");
        SettingCatalog.validate("ai.compaction.buffer", "24000");
        assertThatThrownBy(() -> SettingCatalog.validate("ai.compaction.buffer", "0%"))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        assertThatThrownBy(() -> SettingCatalog.validate("ai.compaction.buffer", "many"))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        assertThatThrownBy(() -> SettingCatalog.validate("ai.compaction.buffer", "101%"))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
    }

    @Test
    void legacyProviderSlotsAreCompatibilityOnly() {
        for (String key : List.of("ai.default.provider", "ai.openai.model", "ai.openai.api-key",
                "ai.anthropic.temperature", "ai.ollama.base-url", "ai.github-copilot.oauth-token")) {
            assertThat(SettingCatalog.definition(key).visibility()).as(key).isEqualTo("diagnostic");
        }
    }

    @Test
    void everyVisibleSettingHasAConcreteDefault() {
        for (var definition : SettingCatalog.definitions()) {
            if ("diagnostic".equals(definition.visibility())) continue;
            assertThat(definition.defaultValue()).as(definition.key()).isNotNull();
        }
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
            assertThat(row.getConfigKey()).isEqualTo("ai.compaction.keep-tokens");
            assertThat(row.getConfigValue()).isEqualTo("15000");
        });
        assertThat(rows).noneMatch(row -> row.getConfigKey().equals("ai.memory.retrieval-top-k"));
        assertThat(rows).noneMatch(row -> row.getConfigKey().equals("ai.openai.api-key"));
        assertThat(rows).noneMatch(row -> row.getConfigKey().startsWith("ai.channel."));
    }
}
