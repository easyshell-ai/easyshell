package com.easyshell.server.monitor.service;

import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.ops.AiOpsManagedProbeAccess;
import com.easyshell.server.ai.ops.AiOpsCollectorApprovals;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.repository.MonitorProbeRepository;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.DispatchEvidenceVerifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Durable authorization for scheduled shell probes. The evidence binds the enabled probe id,
 * target agent, target generation and the exact script hash; changing any of them invalidates
 * every future scheduled dispatch until the owner edits and re-authorizes the probe.
 */
@Service
public class MonitorProbeEvidenceVerifier implements DispatchEvidenceVerifier {
    private static final Pattern REF = Pattern.compile(
            "monitor_probe:(\\d+):(.+):(\\d+):([0-9a-f]{64})(?::(\\d+)(:trial)?)?(?::run:(\\d+))?");
    private final MonitorProbeRepository probes;
    private final CommandRiskEngine riskEngine;
    private AiOpsManagedProbeAccess managedAccess;
    private AiOpsCollectorApprovals collectorApprovals;

    public MonitorProbeEvidenceVerifier(MonitorProbeRepository probes, CommandRiskEngine riskEngine) {
        this.probes = probes;
        this.riskEngine = riskEngine;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setManagedAccess(AiOpsManagedProbeAccess access) {
        this.managedAccess = access;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCollectorApprovals(AiOpsCollectorApprovals approvals) {
        this.collectorApprovals = approvals;
    }

    boolean permitsCollector(MonitorProbe probe) {
        String script = probe.getScriptContent();
        boolean fixed = MonitorReadOnlyProbeScripts.contains(script);
        boolean compiled = MonitorCustomReadOnlyScript.accepts(script);
        if (!fixed && !compiled && collectorApprovals == null) return false;
        RiskLevel risk = riskEngine.assessScript(script).getOverallRisk();
        if (fixed) return risk == RiskLevel.LOW;
        if (compiled && risk == RiskLevel.LOW) return true;
        return collectorApprovals != null && collectorApprovals.permits(probe, risk);
    }

    @Override
    public DispatchAuthority supports() {
        return DispatchAuthority.MONITOR_PROBE;
    }

    @Override
    public String verify(String evidenceRef, String scriptContent, Long userId) {
        Evidence evidence = Evidence.parse(evidenceRef);
        if (evidence == null) return null;
        MonitorProbe probe = probes.findById(evidence.probeId()).orElse(null);
        return matches(evidence, probe, scriptContent, userId) && !probe.isManaged() ? evidence.auditRef() : null;
    }

    @Override
    @Transactional
    public String verifyAndConsume(PreparedEvidence prepared, String evidenceRef, DispatchContext context) {
        return verifyTarget(evidenceRef, context, false);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public String verifyAtSend(String evidenceRef, DispatchContext context) {
        return verifyTarget(evidenceRef, context, true);
    }

    private String verifyTarget(String evidenceRef, DispatchContext context, boolean sending) {
        Evidence evidence = Evidence.parse(evidenceRef);
        if (evidence == null || !"shell".equals(context.scriptType()) || context.targets().size() != 1) return null;
        var target = context.targets().get(0);
        if (!evidence.agentId().equals(target.agentId()) || evidence.generation() != target.generation()) return null;
        MonitorProbe probe = probes.findLocked(evidence.probeId()).orElse(null);
        if (!matches(evidence, probe, context.scriptContent(), context.userId())
                || context.timeoutSeconds() != Math.max(5, probe.getTimeoutSeconds())) return null;
        if (probe.isManaged() && (evidence.version() == null
                || managedAccess == null
                || !(sending ? managedAccess.permitsAtSend(evidence.probeId(), evidence.version(), context.userId(),
                            target.agentId(), target.generation())
                        : managedAccess.permits(evidence.probeId(), evidence.version(), context.userId(),
                            target.agentId(), target.generation()))
                 || !permitsCollector(probe))) {
            return null;
        }
        return evidence.auditRef();
    }

    private static boolean matches(Evidence evidence, MonitorProbe probe, String scriptContent, Long userId) {
        return probe != null && probe.getRetiredAt() == null && "SHELL".equals(probe.getKind())
                && (probe.isEnabled() != evidence.trial())
                && userId != null && userId.equals(probe.getCreatedBy())
                && evidence.agentId().equals(probe.getTargetAgentId())
                && Objects.equals(probe.getTargetGeneration(), evidence.generation())
                && (evidence.version() == null || Objects.equals(evidence.version(), probe.getVersion()))
                && scriptContent != null && scriptContent.equals(probe.getScriptContent())
                && evidence.scriptHash().equals(sha256(scriptContent));
    }

    static String reference(MonitorProbe probe, long runId) {
        return "monitor_probe:" + probe.getId() + ":" + probe.getTargetAgentId() + ":"
                + probe.getTargetGeneration() + ":" + sha256(probe.getScriptContent()) + ":" + probe.getVersion()
                + (probe.isEnabled() ? "" : ":trial") + ":run:" + runId;
    }

    record Evidence(long probeId, String agentId, long generation, String scriptHash, Long version,
                    boolean trial, Long runId) {
        static Evidence parse(String ref) {
            if (ref == null) return null;
            var match = REF.matcher(ref);
            if (!match.matches()) return null;
            try {
                return new Evidence(Long.parseLong(match.group(1)), match.group(2), Long.parseLong(match.group(3)),
                        match.group(4), match.group(5) == null ? null : Long.valueOf(match.group(5)),
                        match.group(6) != null, match.group(7) == null ? null : Long.valueOf(match.group(7)));
            } catch (NumberFormatException invalid) {
                return null;
            }
        }

        String auditRef() {
            return "monitor_probe:" + probeId + ":" + agentId + ":" + generation
                    + (version == null ? "" : ":" + version) + (runId == null ? "" : ":run:" + runId);
        }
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
