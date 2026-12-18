package com.easyshell.server.monitor;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.ops.AiOpsManagedProbeAccess;
import com.easyshell.server.model.dto.TaskTargetSnapshot.Target;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.repository.MonitorProbeRepository;
import com.easyshell.server.monitor.service.MonitorProbeEvidenceVerifier;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.easyshell.server.service.DispatchEvidenceVerifier.DispatchContext;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MonitorProbeEvidenceVerifierTest {
    private final MonitorProbeRepository probes = mock(MonitorProbeRepository.class);
    private final CommandRiskEngine risk = mock(CommandRiskEngine.class);
    private final MonitorProbeEvidenceVerifier verifier = new MonitorProbeEvidenceVerifier(probes, risk);

    @Test
    void boundedProbeScriptAndGenerationAreRequired() {
        String script = "echo '{\"value\":42}'";
        MonitorProbe probe = saved(script);
        String hash = MonitorProbeEvidenceVerifier.sha256(script);

        assertThat(verifier.verify("monitor_probe:7:host-a:4:" + hash, script, 3L)).isNotNull();
        assertThat(verifier.verify("monitor_probe:7:host-a:4:" + hash, script + " ", 3L)).isNull();
        assertThat(verifier.verify("monitor_probe:7:host-a:5:" + hash, script, 3L)).isNull();
        assertThat(verifier.verify("monitor_probe:7:host-a:4:" + hash, script, 9L)).isNull();
        String tampered = "echo unexpected";
        assertThat(verifier.verify(ref(tampered), tampered, 3L)).isNull();
        probe.setScriptContent(tampered);
        assertThat(verifier.verify(ref(script), script, 3L)).isNull();
    }

    @Test
    void checksActualScriptTargetInterpreterVersionAndRetirement() {
        String script = "echo 42";
        MonitorProbe probe = saved(script);

        assertThat(verifier.verifyAndConsume(null, ref(script), context(script, "shell", new Target("host-a", 4))))
                .isNotNull();
        assertThat(verifier.verifyAndConsume(null, ref(script), context(script, "shell", new Target("host-a", 5))))
                .isNull();
        assertThat(verifier.verifyAndConsume(null, ref(script), context(script, "shell", new Target("host-b", 4))))
                .isNull();
        assertThat(verifier.verifyAndConsume(null, ref(script),
                context(script, "shell", new Target("host-a", 4), new Target("host-b", 4)))).isNull();
        assertThat(verifier.verifyAndConsume(null, ref(script), context(script, "python", new Target("host-a", 4))))
                .isNull();

        probe.setVersion(3L);
        assertThat(verifier.verifyAndConsume(null, ref(script), context(script, "shell", new Target("host-a", 4))))
                .isNull();
        probe.setVersion(2L);
        probe.setRetiredAt(LocalDateTime.now());
        assertThat(verifier.verifyAndConsume(null, ref(script), context(script, "shell", new Target("host-a", 4))))
                .isNull();
    }

    @Test
    void managedCollectorRequiresTheCatalogueAndCurrentLowRisk() {
        String script = MonitorReadOnlyProbeScripts.script("DISK_ROOT_PERCENT");
        MonitorProbe probe = saved(script);
        probe.setManaged(true);
        DispatchContext dispatch = context(script, "shell", new Target("host-a", 4));
        var access = mock(AiOpsManagedProbeAccess.class);
        verifier.setManagedAccess(access);
        when(access.permits(7, 2, 3, "host-a", 4)).thenReturn(true);
        when(risk.assessScript(script)).thenReturn(RiskAssessment.of(RiskLevel.MEDIUM, List.of()));
        assertThat(verifier.verifyAndConsume(null, ref(script), dispatch)).isNull();
        when(risk.assessScript(script)).thenReturn(RiskAssessment.of(RiskLevel.LOW, List.of()));
        assertThat(verifier.verifyAndConsume(null, ref(script), dispatch)).isNotNull();
        when(access.permits(7, 2, 3, "host-a", 4)).thenReturn(false);
        assertThat(verifier.verifyAndConsume(null, ref(script), dispatch)).isNull();

        probe.setScriptContent("echo 42");
        when(access.permits(7, 2, 3, "host-a", 4)).thenReturn(true);
        assertThat(verifier.verifyAndConsume(null, ref("echo 42"), context("echo 42", "shell", new Target("host-a", 4))))
                .isNull();
    }

    @Test
    void catalogueScriptsUseTheDefaultLowRiskPath() {
        CommandRiskEngine defaults = new CommandRiskEngine(mock(AgenticConfigService.class));
        for (String collector : List.of("DISK_ROOT_PERCENT", "INODE_ROOT_PERCENT", "MEMORY_USED_PERCENT", "DOCKER_DATA_PERCENT",
                "LOAD_AVERAGE_1M", "SWAP_USED_PERCENT", "DISK_ROOT_AVAILABLE_GIB")) {
            assertThat(defaults.assessScript(MonitorReadOnlyProbeScripts.script(collector)).getOverallRisk())
                    .as(collector).isEqualTo(RiskLevel.LOW);
        }
    }

    @Test
    void disablingAQueuedProbeBlocksItButAnExplicitDraftTrialRemainsPossible() {
        String script = "echo 42";
        var probe = saved(script);
        var dispatch = context(script, "shell", new Target("host-a", 4));
        assertThat(verifier.verifyAndConsume(null, ref(script), dispatch)).isNotNull();

        probe.setEnabled(false);
        assertThat(verifier.verifyAndConsume(null, ref(script), dispatch)).isNull();
        assertThat(verifier.verifyAndConsume(null, ref(script) + ":trial", dispatch)).isNotNull();
        probe.setVersion(3L);
        assertThat(verifier.verifyAndConsume(null, ref(script) + ":trial", dispatch)).isNull();
    }

    private MonitorProbe saved(String script) {
        MonitorProbe probe = new MonitorProbe();
        probe.setId(7L);
        probe.setVersion(2L);
        probe.setKind("SHELL");
        probe.setTimeoutSeconds(10);
        probe.setEnabled(true);
        probe.setCreatedBy(3L);
        probe.setTargetAgentId("host-a");
        probe.setTargetGeneration(4L);
        probe.setScriptContent(script);
        when(probes.findById(7L)).thenReturn(Optional.of(probe));
        when(probes.findLocked(7L)).thenReturn(Optional.of(probe));
        return probe;
    }

    private static String ref(String script) {
        return "monitor_probe:7:host-a:4:" + MonitorProbeEvidenceVerifier.sha256(script) + ":2";
    }

    private static DispatchContext context(String script, String type, Target... targets) {
        return new DispatchContext(script, 3L, List.of(targets), 10, "task_1", type);
    }
}
