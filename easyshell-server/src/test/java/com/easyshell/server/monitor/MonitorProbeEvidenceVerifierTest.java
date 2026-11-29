package com.easyshell.server.monitor;

import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.repository.MonitorProbeRepository;
import com.easyshell.server.monitor.service.MonitorProbeEvidenceVerifier;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MonitorProbeEvidenceVerifierTest {
    private final MonitorProbeRepository probes = mock(MonitorProbeRepository.class);
    private final MonitorProbeEvidenceVerifier verifier = new MonitorProbeEvidenceVerifier(probes);

    @Test
    void boundedProbeScriptAndGenerationAreRequired() {
        String script = "echo '{\"value\":42}'";
        MonitorProbe probe = new MonitorProbe();
        probe.setId(7L);
        probe.setKind("SHELL");
        probe.setEnabled(true);
        probe.setCreatedBy(3L);
        probe.setTargetAgentId("host-a");
        probe.setTargetGeneration(4L);
        probe.setScriptContent(script);
        when(probes.findById(7L)).thenReturn(Optional.of(probe));
        String hash = MonitorProbeEvidenceVerifier.sha256(script);

        assertThat(verifier.verify("monitor_probe:7:host-a:4:" + hash, script, 3L)).isNotNull();
        assertThat(verifier.verify("monitor_probe:7:host-a:4:" + hash, script + " ", 3L)).isNull();
        assertThat(verifier.verify("monitor_probe:7:host-a:5:" + hash, script, 3L)).isNull();
        assertThat(verifier.verify("monitor_probe:7:host-a:4:" + hash, script, 9L)).isNull();
    }
}
