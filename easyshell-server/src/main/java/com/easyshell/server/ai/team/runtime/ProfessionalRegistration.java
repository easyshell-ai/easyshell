package com.easyshell.server.ai.team.runtime;

/** Creation-only registration. Legacy identities/seats must never be rewritten to match this descriptor. */
public record ProfessionalRegistration(String identityId, String registrationKey, String templateRef,
        String templateVersion) {
    public static final String IDENTITY_ID = "professional-coordinator-model-only-v1";
    public static final String REGISTRATION_KEY = "team.coordinator.model-only.v1";
    public static final String TEMPLATE_REF = "team.coordinator.model-only.v1";
    public static final String TEMPLATE_VERSION = "v1";

    public ProfessionalRegistration {
        boolean coordinator = IDENTITY_ID.equals(identityId) && REGISTRATION_KEY.equals(registrationKey);
        boolean operations = "professional-operations-model-only-v1".equals(identityId)
                && "team.operations.model-only.v1".equals(registrationKey);
        boolean security = "professional-security-model-only-v1".equals(identityId)
                && "team.security.model-only.v1".equals(registrationKey);
        if (!(coordinator || operations || security) || !registrationKey.equals(templateRef)
                || !TEMPLATE_VERSION.equals(templateVersion)) {
            throw new IllegalArgumentException("UNSUPPORTED_PROFESSIONAL_REGISTRATION");
        }
    }
    public static ProfessionalRegistration coordinator() {
        return new ProfessionalRegistration(IDENTITY_ID, REGISTRATION_KEY, TEMPLATE_REF, TEMPLATE_VERSION);
    }
    public static ProfessionalRegistration operations() {
        return new ProfessionalRegistration("professional-operations-model-only-v1", "team.operations.model-only.v1",
                "team.operations.model-only.v1", "v1");
    }
    public static ProfessionalRegistration security() {
        return new ProfessionalRegistration("professional-security-model-only-v1", "team.security.model-only.v1",
                "team.security.model-only.v1", "v1");
    }
}
