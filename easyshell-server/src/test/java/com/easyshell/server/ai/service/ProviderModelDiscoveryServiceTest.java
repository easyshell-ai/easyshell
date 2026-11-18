package com.easyshell.server.ai.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Provider model discovery URLs")
class ProviderModelDiscoveryServiceTest {

    @Test
    void rootOpenAiBaseGetsVersionedModelsPath() {
        assertThat(ProviderModelDiscoveryService.modelsUrl("https://api.openai.com", null))
                .isEqualTo("https://api.openai.com/v1/models");
    }

    @Test
    void existingVersionPathIsNotDuplicated() {
        assertThat(ProviderModelDiscoveryService.modelsUrl("https://gateway.example.com/v1", null))
                .isEqualTo("https://gateway.example.com/v1/models");
        assertThat(ProviderModelDiscoveryService.modelsUrl("https://gateway.example.com/v1/", null))
                .isEqualTo("https://gateway.example.com/v1/models");
    }

    @Test
    void geminiCompatibleBaseUsesItsOwnVersionPath() {
        assertThat(ProviderModelDiscoveryService.modelsUrl(
                "https://generativelanguage.googleapis.com/v1beta/openai/", null))
                .isEqualTo("https://generativelanguage.googleapis.com/v1beta/openai/models");
    }

    @Test
    void explicitModelsPathIsKept() {
        assertThat(ProviderModelDiscoveryService.modelsUrl("https://example.test/custom/models", null))
                .isEqualTo("https://example.test/custom/models");
    }

    @Test
    void plainGatewayPathStillGetsV1Models() {
        assertThat(ProviderModelDiscoveryService.modelsUrl("https://example.test/openai", null))
                .isEqualTo("https://example.test/openai/v1/models");
    }

    @Test
    void missingBaseWithoutDefaultFailsClosed() {
        assertThatThrownBy(() -> ProviderModelDiscoveryService.modelsUrl(" ", null))
                .hasMessageContaining("base-url");
    }
}
