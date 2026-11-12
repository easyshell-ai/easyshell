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
        StringBuilder value = new StringBuilder();
        for (String field : new String[]{"easyshell.dispatch.confirmation.v1", c.getId(), c.getPendingTaskId(),
                String.valueOf(c.getSubmittedBy()), c.getSubmittedUsername(), c.getSource(), c.getScriptType(), c.getFinalScript(),
                c.getTargetsJson(), String.valueOf(c.getTimeoutSeconds()), c.getScriptPreview(), c.getRiskLevel(),
                c.getCreatedAt().toString(), c.getExpiresAt().toString()}) {
            if (field == null) throw new IllegalArgumentException("Missing confirmation intent");
            value.append(field.length()).append(':').append(field);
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
