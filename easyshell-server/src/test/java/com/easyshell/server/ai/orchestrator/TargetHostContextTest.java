package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.service.HostAclService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TargetHostContextTest {
    private OrchestratorEngine engine() throws Exception {
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        var engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> mock(type)).toArray());
        var access = (HostAclService) ReflectionTestUtils.getField(engine, "hostAclService");
        when(access.allowed(anyLong(), anyString(), eq(HostAclService.Permission.VIEW))).thenReturn(true);
        return engine;
    }

    @Test void unknownInventoryRemainsUnknownAndRealZeroIsPreserved() throws Exception {
        var engine = engine();
        var host = new Agent();
        host.setId("host-id");
        host.setHostname("same-hostname");
        host.setIp("192.0.2.1");
        host.setStatus(null);
        host.setMemUsage(0.0);
        host.setDiskUsage(Double.NaN);
        var repository = (AgentRepository) ReflectionTestUtils.getField(engine, "agentRepository");
        when(repository.findAllById(any())).thenReturn(List.of(host));
        String context = engine.targetHostContext(List.of("host-id"), 1L);
        assertThat(context).contains("\"id\":\"host-id\"", "\"cpu\":\"unknown\"",
                "\"memory\":\"0.0%\"", "\"disk\":\"unknown\"", "\"status\":\"unknown\"");
        host.setStatus(99);
        assertThat(engine.targetHostContext(List.of("host-id"), 1L)).contains("\"status\":\"unknown\"");
        host.setStatus(0);
        assertThat(engine.targetHostContext(List.of("host-id"), 1L)).contains("\"status\":\"offline\"");
        host.setStatus(1);
        assertThat(engine.targetHostContext(List.of("host-id"), 1L)).contains("\"status\":\"online\"");
    }

    @Test void onlyProjectedInventoryReachesContextAndSensitiveTextIsMasked() throws Exception {
        var engine = engine();
        var host = new Agent();
        host.setId("host-id");
        host.setHostname("password=never-expose");
        var repository = (AgentRepository) ReflectionTestUtils.getField(engine, "agentRepository");
        when(repository.findAllById(any())).thenReturn(List.of(host));
        assertThat(engine.targetHostContext(List.of("host-id"), 1L))
                .contains("***", "\"id\":\"host-id\"").doesNotContain("never-expose", "credential", "privateKey");
    }

    @Test void explicitEmptyInvalidOrMissingTargetsNeverBecomeGlobal() throws Exception {
        var engine = engine();
        var repository = (AgentRepository) ReflectionTestUtils.getField(engine, "agentRepository");
        assertThat(engine.targetHostContext(null, 1L)).isNull();
        assertThatThrownBy(() -> engine.targetHostContext(List.of(), 1L)).hasMessageContaining("empty or invalid");
        assertThatThrownBy(() -> engine.targetHostContext(List.of(" "), 1L)).hasMessageContaining("empty or invalid");
        when(repository.findAllById(any())).thenReturn(List.of());
        assertThatThrownBy(() -> engine.targetHostContext(List.of("missing"), 1L)).hasMessageContaining("unavailable");
        var host = new Agent();
        host.setId("existing");
        when(repository.findAllById(any())).thenReturn(List.of(host));
        assertThatThrownBy(() -> engine.targetHostContext(List.of("existing", "missing"), 1L)).hasMessageContaining("unavailable");
    }
}
