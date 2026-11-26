package com.easyshell.server.monitor.service;

import com.easyshell.server.monitor.repository.MonitorProbeRepository;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.DispatchEvidenceVerifier;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Durable authorization for scheduled shell probes. The evidence binds the enabled probe id,
 * target agent, target generation and the exact script hash; changing any of them invalidates
 * every future scheduled dispatch until the owner edits and re-authorizes the probe.
 */
@Service
public class MonitorProbeEvidenceVerifier implements DispatchEvidenceVerifier {
    private final MonitorProbeRepository probes;

    public MonitorProbeEvidenceVerifier(MonitorProbeRepository probes) {
        this.probes = probes;
    }

    @Override
    public DispatchAuthority supports() {
        return DispatchAuthority.MONITOR_PROBE;
    }

    @Override
    public String verify(String evidenceRef, String scriptContent, Long userId) {
        if (evidenceRef == null || evidenceRef.isBlank() || userId == null) return null;
        String[] parts = evidenceRef.split(":");
        if (parts.length != 5 || !"monitor_probe".equals(parts[0])) return null;
        Long id;
        long generation;
        try {
            id = Long.valueOf(parts[1]);
            generation = Long.parseLong(parts[3]);
        } catch (NumberFormatException invalid) {
            return null;
        }
        var probe = probes.findById(id).orElse(null);
        if (probe == null || !"SHELL".equals(probe.getKind())
                || !userId.equals(probe.getCreatedBy())
                || !parts[2].equals(probe.getTargetAgentId())
                || probe.getTargetGeneration() == null || probe.getTargetGeneration() != generation
                || probe.getScriptContent() == null || scriptContent == null
                || !parts[4].equals(sha256(scriptContent))) {
            return null;
        }
        return "monitor_probe:" + id + ":" + probe.getTargetAgentId() + ":" + generation;
    }

    public static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }
}
