package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.team.credential.AiTeamCredentialRepository;
import com.easyshell.server.ai.team.credential.AiTeamCredentialWriter;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.runtime.*;

import java.util.List;
import java.util.Optional;

/** Exact deployment configuration plus metadata-only credential checks. No default counter exists. */
public final class DeploymentTeamCatalog implements RuntimeTrustedCatalog {
    private final FixedRuntimeTrustedCatalog delegate;

    DeploymentTeamCatalog(TeamRuntimeSettings settings, TokenCounter trustedCounter,
                          AiTeamCredentialRepository credentials) {
        String counterId;
        try { counterId = trustedCounter == null ? null : trustedCounter.id(); }
        catch (RuntimeException invalid) { throw new IllegalStateException("TEAM_RUNTIME_COUNTER_UNAVAILABLE"); }
        if (settings.policy().budgetMode() == TeamBudgetMode.STRICT && !settings.counterId().equals(counterId)) {
            throw new IllegalStateException("TEAM_RUNTIME_COUNTER_UNAVAILABLE");
        }
        var entries = new java.util.ArrayList<FixedRuntimeTrustedCatalog.Entry>();
        entries.add(new FixedRuntimeTrustedCatalog.Entry(new Template(ProfessionalRegistration.TEMPLATE_REF,
                ProfessionalRegistration.TEMPLATE_VERSION,
                "You are the team coordinator. Answer using the supplied conversation only. You have no tools."),
                settings.model()));
        if (settings.consultationEnabled()) {
            for (var registration : List.of(ProfessionalRegistration.operations(), ProfessionalRegistration.security())) {
                entries.add(new FixedRuntimeTrustedCatalog.Entry(new Template(registration.templateRef(),
                        registration.templateVersion(), "You are the " + registration.registrationKey()
                        + " expert. Answer the supplied question using only supplied evidence. You have no tools."), settings.model()));
            }
        }
        delegate = new FixedRuntimeTrustedCatalog(entries, settings.policy().budgetMode() == TeamBudgetMode.ACTUAL_USAGE ? List.of() : List.of(new FixedRuntimeTrustedCatalog.VerifiedCounter(
                        c -> settings.model().equals(c) && settings.counterModels().contains(c.model()), trustedCounter)),
                settings.counterId(), reference -> credentials.findById(AiTeamCredentialWriter.OPENAI_KEY)
                        .filter(m -> AiTeamCredentialWriter.OPENAI_KEY.equals(m.getConfigKey())
                                && reference.opaqueReference().equals(m.getCredentialRef())
                                 && reference.version().equals(m.getCredentialVersion())).isPresent(), settings.policy().budgetMode());
        try {
            delegate.requireModelReadyRegistration();
        } catch (RuntimeException unavailable) {
            throw new IllegalStateException("TEAM_RUNTIME_CATALOG_UNAVAILABLE");
        }
    }

    @Override public ProfessionalRegistration requireModelReadyRegistration() { return delegate.requireModelReadyRegistration(); }
    @Override public TeamBudgetMode budgetMode() { return delegate.budgetMode(); }
    @Override public Optional<Template> template(String ref) { return delegate.template(ref); }
    @Override public Optional<FixedModelConfiguration> configuration(String ref) { return delegate.configuration(ref); }
    @Override public Optional<TokenCounter> counter(FixedModelConfiguration config) { return delegate.counter(config); }
    @Override public Optional<TokenCounter> counter(FixedModelConfiguration config, String id) { return delegate.counter(config, id); }
    @Override public boolean credentialAvailable(CredentialReference ref) { return ref != null && delegate.credentialAvailable(ref); }
}
