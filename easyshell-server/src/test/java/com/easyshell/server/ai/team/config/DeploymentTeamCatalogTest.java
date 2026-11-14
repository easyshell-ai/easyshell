package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.runtime.ProfessionalRegistration;
import com.easyshell.server.ai.team.runtime.RuntimeTrustedCatalog;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class DeploymentTeamCatalogTest {
    @Test void actualUsageSettingsNeedNoCounterOrTokenEnvelopes() {
        var env = environment("http://127.0.0.1:1");
        env.setProperty("easyshell.ai.team.execution.budget-mode", "ACTUAL_USAGE");
        env.setProperty("easyshell.ai.team.execution.counter-id", "");
        env.setProperty("easyshell.ai.team.execution.counter-models", "");
        env.setProperty("easyshell.ai.team.consultation.enabled", "true");
        var settings = TeamRuntimeSettings.read(env);
        assertThat(settings.policy().budgetMode()).isEqualTo(TeamBudgetMode.ACTUAL_USAGE);
        assertThat(settings.counterId()).isNull(); assertThat(settings.counterModels()).isEmpty();
        assertThat(settings.envelopes().resourceTokens()).isZero();
        assertThat(settings.envelopes().safetyTokens()).isZero();
        assertThat(settings.envelopes().summaryTokens()).isZero();
        var credentials = org.mockito.Mockito.mock(com.easyshell.server.ai.team.credential.AiTeamCredentialRepository.class);
        var metadata = new com.easyshell.server.ai.team.credential.AiTeamCredentialMetadata();
        metadata.setConfigKey("ai.openai.api-key"); metadata.setCredentialRef(settings.model().credential().opaqueReference());
        metadata.setCredentialVersion(settings.model().credential().version());
        org.mockito.Mockito.when(credentials.findById("ai.openai.api-key")).thenReturn(java.util.Optional.of(metadata));
        var catalog = new DeploymentTeamCatalog(settings, null, credentials);
        assertThat(catalog.requireModelReadyRegistration()).isEqualTo(ProfessionalRegistration.coordinator());
        assertThat(catalog.counter(settings.model())).isEmpty();
        assertThatThrownBy(() -> new DeploymentTeamCatalog(TeamRuntimeSettings.read(environment("http://127.0.0.1:1")), null, credentials))
                .hasMessage("TEAM_RUNTIME_COUNTER_UNAVAILABLE");
    }

    @Test void fixedCatalogAndRealAdapterSendOneCappedToolFreeRequestToExactSyntheticEndpoint() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var payload = new AtomicReference<String>();
        var requests = new AtomicInteger();
        server.createContext("/fixed/chat/completions", exchange -> {
            requests.incrementAndGet();
            payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String response = "data: {\"id\":\"test\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"synthetic-chat-v1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"answer\"},\"finish_reason\":null}]}\n\n"
                    + "data: {\"id\":\"test\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"synthetic-chat-v1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            var graph = new TeamRuntimeConfigurationTest();
            graph.syntheticHttpGraph(endpoint).run(application -> {
                assertThat(application).hasNotFailed();
                var settings = application.getBean(TeamRuntimeSettings.class);
                var catalog = application.getBean(RuntimeTrustedCatalog.class);
                var config = catalog.configuration(ProfessionalRegistration.TEMPLATE_REF).orElseThrow();
                var turns = List.of(new TeamModelAdapter.Turn(TeamModelAdapter.Role.USER, "hello"));
                assertThat(catalog.counter(config).orElseThrow().upperBound(config, "Coordinator", turns)).isEqualTo(200);
                assertThat(catalog.counter(config, "unknown-version")).isEmpty();
                assertThat(catalog.configuration("unknown-template")).isEmpty();
                var adapter = application.getBean(TeamModelAdapter.class);
                var result = adapter.generate(new TeamModelAdapter.Request(config, "Coordinator", turns,
                        TeamModelAdapter.Limits.defaults()), new OrchestrationRun());
                assertThat(result.status()).isEqualTo(ModelResult.Status.SUCCESS);
                assertThat(result.text()).isEqualTo("answer");
                assertThat(requests).hasValue(1);
                var json = new ObjectMapper().readTree(payload.get());
                assertThat(json.path("model").asText()).isEqualTo("synthetic-chat-v1");
                assertThat(json.path("max_tokens").asInt()).isEqualTo(settings.model().maxOutputTokens());
                assertThat(json.has("tools")).isFalse();
                assertThat(json.has("tool_choice")).isFalse();
                graph.verifySyntheticHttpBoundary();
            });
        } finally { server.stop(0); }
    }

    @Test void settingsAreFrozenAndSyntheticCounterRejectsAnotherEndpoint() {
        var env = environment("http://127.0.0.1:1");
        var settings = TeamRuntimeSettings.read(env);
        env.setProperty("easyshell.ai.team.execution.model", "changed-after-snapshot");
        env.setProperty("ai.default.provider", "github-copilot");
        assertThat(settings.model().model()).isEqualTo("synthetic-chat-v1");
        assertThatThrownBy(() -> settings.counterModels().add("new-model")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> TeamRuntimeConfigurationTest.counter("http://127.0.0.1:2")
                .upperBound(settings.model(), "Coordinator", List.of()))
                .hasMessage("SYNTHETIC_COUNTER_CONFIGURATION_MISMATCH");
    }

    @Test void settingsRejectUnknownCounterModelAndUnsupportedProviderWithoutEchoingValues() {
        var env = environment("http://127.0.0.1:1");
        env.setProperty("easyshell.ai.team.execution.counter-models", "other-model");
        assertThatThrownBy(() -> TeamRuntimeSettings.read(env)).hasMessage("TEAM_RUNTIME_CONFIGURATION_INVALID").hasNoCause();
        var unsupported = environment("http://127.0.0.1:1");
        unsupported.setProperty("easyshell.ai.team.execution.provider", "github-copilot");
        assertThatThrownBy(() -> TeamRuntimeSettings.read(unsupported)).hasMessage("TEAM_RUNTIME_CONFIGURATION_INVALID").hasNoCause();
    }

    @Test void consultationEnvelopesRejectZeroAndOverflowWhileRootOnlyIgnoresThem() {
        var env = environment("http://127.0.0.1:1");
        env.setProperty("easyshell.ai.team.consultation.operations-tokens", "invalid-unused");
        assertThat(TeamRuntimeSettings.read(env).consultationEnabled()).isFalse();
        env.setProperty("easyshell.ai.team.consultation.enabled", "true");
        env.setProperty("easyshell.ai.team.consultation.operations-tokens", "0");
        env.setProperty("easyshell.ai.team.consultation.security-tokens", "12000");
        env.setProperty("easyshell.ai.team.consultation.summary-tokens", "24000");
        assertThatThrownBy(() -> TeamRuntimeSettings.read(env)).hasMessage("TEAM_RUNTIME_CONFIGURATION_INVALID").hasNoCause();
        env.setProperty("easyshell.ai.team.consultation.operations-tokens", "9223372036854775807");
        assertThatThrownBy(() -> TeamRuntimeSettings.read(env)).hasMessage("TEAM_RUNTIME_CONFIGURATION_INVALID").hasNoCause();
    }

    static MockEnvironment environment(String endpoint) {
        var env = new MockEnvironment();
        for (String property : TeamRuntimeConfigurationTest.properties(endpoint)) {
            int equals = property.indexOf('=');
            env.setProperty(property.substring(0, equals), property.substring(equals + 1));
        }
        return env;
    }
}
