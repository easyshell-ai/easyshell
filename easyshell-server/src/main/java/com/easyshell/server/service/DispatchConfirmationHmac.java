package com.easyshell.server.service;

import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.workflow.gate.DispatchIntentHmac;
import com.easyshell.server.common.exception.BusinessException;

/** Versioned, length-delimited intent signature. Never logs or exposes script bytes. */
@org.springframework.stereotype.Component
public final class DispatchConfirmationHmac {
    private final java.util.function.Supplier<DispatchIntentHmac> signerFactory;

    @org.springframework.beans.factory.annotation.Autowired
    public DispatchConfirmationHmac() { this.signerFactory = DispatchIntentHmac::fromEnvironment; }

    public DispatchConfirmationHmac(String key) { this.signerFactory = () -> new DispatchIntentHmac(key); }

    DispatchConfirmationHmac(java.util.function.Supplier<DispatchIntentHmac> signerFactory) {
        this.signerFactory = signerFactory;
    }

    public static DispatchConfirmationHmac fromEnvironment() {
        return new DispatchConfirmationHmac(System.getenv("EASYSHELL_DISPATCH_HMAC_KEY"));
    }

    public String sign(DispatchConfirmation c) {
        DispatchIntentHmac signer = configuredSigner();
        int version = c.getSignatureVersion() == null ? 0 : c.getSignatureVersion();
        if (version != 1 && version != 2) throw new IllegalArgumentException("Unsupported confirmation signature version");
        if (version == 1 && c.getProvenanceJson() != null) throw new IllegalArgumentException("Legacy confirmation cannot carry provenance");
        StringBuilder value = new StringBuilder();
        for (String field : new String[]{"easyshell.dispatch.confirmation.v" + version, c.getId(), c.getPendingTaskId(),
                String.valueOf(c.getSubmittedBy()), c.getSubmittedUsername(), c.getSource(), c.getScriptType(), c.getFinalScript(),
                c.getTargetsJson(), String.valueOf(c.getTimeoutSeconds()), c.getScriptPreview(), c.getRiskLevel(),
                c.getCreatedAt().toString(), c.getExpiresAt().toString()}) {
            if (field == null) throw new IllegalArgumentException("Missing confirmation intent");
            value.append(field.length()).append(':').append(field);
        }
        if (version == 2) {
            var provenance = new DispatchProvenanceCodec().decode(c.getProvenanceJson());
            if (!java.util.Objects.equals(provenance.actorUserId(), c.getSubmittedBy()))
                throw new IllegalArgumentException("Confirmation actor mismatch");
            String canonical = provenance.canonical();
            value.append(canonical.length()).append(':').append(canonical);
        }
        return signer.scriptHmac(value.toString());
    }

    private DispatchIntentHmac configuredSigner() {
        try {
            return signerFactory.get();
        } catch (IllegalArgumentException invalidConfiguration) {
            // Never include environment values or parser exceptions in API/log output.
            throw new BusinessException(503, "DISPATCH_CONFIRMATION_UNAVAILABLE: deployment signing key is missing or invalid");
        }
    }

    public boolean valid(DispatchConfirmation c) {
        try {
            return c != null && DispatchIntentHmac.matches(c.getIntentHmac(), sign(c));
        } catch (BusinessException unavailable) {
            throw unavailable;
        } catch (RuntimeException invalid) {
            return false;
        }
    }
}
