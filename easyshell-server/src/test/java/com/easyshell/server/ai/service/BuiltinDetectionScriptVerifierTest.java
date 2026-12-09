package com.easyshell.server.ai.service;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.facts.HostFactsProbe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DisplayName("BuiltinDetectionScriptVerifier — 内置脚本授权证据")
class BuiltinDetectionScriptVerifierTest {

    private final BuiltinDetectionScriptVerifier verifier = new BuiltinDetectionScriptVerifier();

    @Test
    @DisplayName("supports() = BUILTIN_READONLY_SCRIPT")
    void supportsBuiltinReadOnlyScript() {
        assertThat(verifier.supports()).isEqualTo(DispatchAuthority.BUILTIN_READONLY_SCRIPT);
    }

    @Test
    @DisplayName("与内置探测脚本逐字节一致 → 证据成立")
    void builtinScript_verifies() {
        assertThat(verifier.verify("builtin:detection", HostIntelligenceService.DETECTION_SCRIPT, 42L))
                .isEqualTo("builtin:detection");
        assertThat(verifier.verify(null, HostIntelligenceService.DETECTION_SCRIPT, 42L))
                .isEqualTo("builtin:detection");
    }

    @Test
    void classificationProbeRequiresItsExactReferenceAndBody() {
        assertThat(verifier.verify(HostFactsProbe.EVIDENCE_REF, HostFactsProbe.SCRIPT, 42L))
                .isEqualTo(HostFactsProbe.EVIDENCE_REF);
        assertThat(verifier.verify("builtin:detection", HostFactsProbe.SCRIPT, 42L)).isNull();
        assertThat(verifier.verify(null, HostFactsProbe.SCRIPT, 42L)).isNull();
        assertThat(verifier.verify(HostFactsProbe.EVIDENCE_REF, HostIntelligenceService.DETECTION_SCRIPT, 42L)).isNull();
        assertThat(verifier.verify(HostFactsProbe.EVIDENCE_REF, HostFactsProbe.SCRIPT + "\n", 42L)).isNull();
        assertThat(verifier.verify(HostFactsProbe.EVIDENCE_REF, null, 42L)).isNull();
    }

    @Test
    void classificationV2CannotUseTheV1OrLegacyReference() {
        assertThat(verifier.verify(HostFactsProbe.EVIDENCE_REF_V2, HostFactsProbe.SCRIPT_V2, 42L))
                .isEqualTo(HostFactsProbe.EVIDENCE_REF_V2);
        assertThat(verifier.verify(HostFactsProbe.EVIDENCE_REF_V3, HostFactsProbe.SCRIPT_V3, 42L))
                .isEqualTo(HostFactsProbe.EVIDENCE_REF_V3);
        assertThat(verifier.verify(HostFactsProbe.EVIDENCE_REF_V3, HostFactsProbe.SCRIPT_V2, 42L)).isNull();
        assertThat(verifier.verify(HostFactsProbe.EVIDENCE_REF, HostFactsProbe.SCRIPT_V2, 42L)).isNull();
        assertThat(verifier.verify("builtin:detection", HostFactsProbe.SCRIPT_V2, 42L)).isNull();
        assertThat(verifier.verify(HostFactsProbe.EVIDENCE_REF_V2, HostFactsProbe.SCRIPT, 42L)).isNull();
        assertThat(verifier.verify(HostFactsProbe.EVIDENCE_REF_V2, HostFactsProbe.SCRIPT_V2 + "\n", 42L)).isNull();
    }

    @Test
    void releasedProbeCanPassTheDefaultDispatchRiskGate() {
        var riskEngine = new CommandRiskEngine(mock(AgenticConfigService.class));
        assertThat(riskEngine.assessScript(HostFactsProbe.SCRIPT).getOverallRisk()).isNotEqualTo(RiskLevel.BANNED);
        assertThat(riskEngine.assessScript(HostFactsProbe.SCRIPT_V2).getOverallRisk()).isNotEqualTo(RiskLevel.BANNED);
        assertThat(riskEngine.assessScript(HostFactsProbe.SCRIPT_V3).getOverallRisk()).isNotEqualTo(RiskLevel.BANNED);
    }

    @Test
    @DisplayName("换一段脚本蹭授权 → 证据不成立（null → 门禁 449）")
    void swappedScript_failsVerification() {
        String tampered = HostIntelligenceService.DETECTION_SCRIPT + "\nrm -rf /tmp/x";
        assertThat(verifier.verify("builtin:detection", tampered, 42L)).isNull();
        assertThat(verifier.verify("builtin:detection", "echo hi", 42L)).isNull();
        assertThat(verifier.verify("builtin:detection", null, 42L)).isNull();
    }
}
