package com.easyshell.server.ai.risk;

import com.easyshell.server.ai.config.AgenticConfigService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

@DisplayName("Command risk built-in deployment overrides")
class CommandRiskEngineBuiltinOverrideTest {
    @Test
    void deploymentHighCommandReplacesCodeFallbackAndKeepsLayering() {
        var properties = new RiskBuiltinProperties();
        properties.setHighCommands(List.of("custom-danger"));
        var config = mock(AgenticConfigService.class);
        lenient().when(config.getStringSet(anyString(), any())).thenReturn(java.util.Set.of());
        lenient().when(config.getStringList(anyString(), any())).thenReturn(List.of());
        var engine = new CommandRiskEngine(config, properties);

        assertThat(engine.getDefaultHighCommands()).contains("custom-danger").doesNotContain("reboot");
        assertThat(engine.classifyCommand("custom-danger --now")).isEqualTo(RiskLevel.HIGH);
        assertThat(engine.builtinFromDeployment()).isTrue();
    }

    @Test
    void emptyDeploymentOverrideKeepsCodeDefaults() {
        var engine = new CommandRiskEngine(mock(AgenticConfigService.class), new RiskBuiltinProperties());
        assertThat(engine.getDefaultHighCommands()).contains("reboot");
        assertThat(engine.builtinFromDeployment()).isFalse();
    }
}
