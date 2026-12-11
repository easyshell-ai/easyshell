package com.easyshell.server.ai.service;

import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.DispatchEvidenceVerifier;
import com.easyshell.server.service.facts.HostFactsProbe;
import com.easyshell.server.service.inventory.HostInventoryProbe;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Evidence verifier for {@link DispatchAuthority#BUILTIN_READONLY_SCRIPT}.
 *
 * <p>Authorize only content that matches a built-in detection script byte for byte. Classification probes also require a pinned version reference.</p>
 */
@Service
public class BuiltinDetectionScriptVerifier implements DispatchEvidenceVerifier {
    private static final String CLASSIFICATION_V1_SHA256 =
            "36d69741957c37ba4f8e13b4af43691bdcabb5f7e8e0a556dbc30af0b8907e62";
    private static final String CLASSIFICATION_V2_SHA256 =
            "44ed3ba570b9f623532bbc83d88b283325dc35a17301a25b7c839c577420bcec";
    private static final String CLASSIFICATION_V3_SHA256 =
            "00b7047b10d91a4a79edebb85c6af98b4a1e339f5a8a7728661bf895c5ddfff0";
    private static final String HOST_INVENTORY_V1_SHA256 =
            "7fb1b4e59aac180576d15cd86eb83825f2af19c43f96c9000a5ec2a771caa672";

    public BuiltinDetectionScriptVerifier() {
        // A change to a shipped probe needs a new version and fingerprint, not
        // an implicit change to what an existing evidence reference authorizes.
        requireFingerprint(HostFactsProbe.SCRIPT, HostFactsProbe.EVIDENCE_REF, CLASSIFICATION_V1_SHA256);
        requireFingerprint(HostFactsProbe.SCRIPT_V2, HostFactsProbe.EVIDENCE_REF_V2, CLASSIFICATION_V2_SHA256);
        requireFingerprint(HostFactsProbe.SCRIPT_V3, HostFactsProbe.EVIDENCE_REF_V3, CLASSIFICATION_V3_SHA256);
        requireFingerprint(HostInventoryProbe.SCRIPT, HostInventoryProbe.EVIDENCE_REF, HOST_INVENTORY_V1_SHA256);
    }

    private static void requireFingerprint(String script, String reference, String expected) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(script.getBytes(StandardCharsets.UTF_8));
            if (!expected.equals(HexFormat.of().formatHex(digest))) {
                throw new IllegalStateException("Fingerprint mismatch for " + reference);
            }
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    @Override
    public DispatchAuthority supports() {
        return DispatchAuthority.BUILTIN_READONLY_SCRIPT;
    }

    @Override
    public String verify(String evidenceRef, String scriptContent, Long userId) {
        if (HostFactsProbe.EVIDENCE_REF.equals(evidenceRef)) {
            return HostFactsProbe.SCRIPT.equals(scriptContent) ? HostFactsProbe.EVIDENCE_REF : null;
        }
        if (HostFactsProbe.EVIDENCE_REF_V2.equals(evidenceRef)) {
            return HostFactsProbe.SCRIPT_V2.equals(scriptContent) ? HostFactsProbe.EVIDENCE_REF_V2 : null;
        }
        if (HostFactsProbe.EVIDENCE_REF_V3.equals(evidenceRef)) {
            return HostFactsProbe.SCRIPT_V3.equals(scriptContent) ? HostFactsProbe.EVIDENCE_REF_V3 : null;
        }
        if (HostInventoryProbe.EVIDENCE_REF.equals(evidenceRef)) {
            return HostInventoryProbe.SCRIPT.equals(scriptContent) ? HostInventoryProbe.EVIDENCE_REF : null;
        }
        return HostIntelligenceService.isBuiltinDetectionScript(scriptContent) ? "builtin:detection" : null;
    }
}
