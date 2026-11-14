package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.model.FixedModelConfigurationDigest;
import com.easyshell.server.ai.team.service.ModelExecutionPolicy;
import com.easyshell.server.ai.team.service.ModelTeamRegistrationProvider;
import java.util.Objects;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;

/** Service owner persists this descriptor; provider never registers or updates DB identities. */
public final class RuntimeModelTeamRegistrationProvider implements ModelTeamRegistrationProvider {
    private final ModelExecutionPolicy policy;
    private final RuntimeTrustedCatalog catalog;
    public RuntimeModelTeamRegistrationProvider(ModelExecutionPolicy policy, RuntimeTrustedCatalog catalog) {
        this.policy = Objects.requireNonNull(policy); this.catalog = Objects.requireNonNull(catalog);
    }
    @Override public CoordinatorRegistration requireCoordinator() {
        require(policy.enabled(), "TEAM_EXECUTION_DISABLED");
        var registration = catalog.requireModelReadyRegistration();
        require(ProfessionalRegistration.coordinator().equals(registration), "REGISTRATION_UNAVAILABLE");
        var template = catalog.template(registration.templateRef()).orElseThrow(() -> failure("TEMPLATE_UNAVAILABLE"));
        require(registration.templateRef().equals(template.ref()) && registration.templateVersion().equals(template.version())
                && template.nonSensitiveSystemPrompt() != null && !template.nonSensitiveSystemPrompt().isBlank(), "TEMPLATE_UNAVAILABLE");
        var config = catalog.configuration(registration.templateRef()).orElseThrow(() -> failure("FIXED_CONFIGURATION_UNAVAILABLE"));
        FixedModelConfigurationDigest.requireValid(config);
        require(!"default".equalsIgnoreCase(config.model()) && config.chatCompletionsPath().endsWith("/chat/completions")
                && catalog.credentialAvailable(config.credential()) && (catalog.budgetMode() == com.easyshell.server.ai.team.model.TeamBudgetMode.ACTUAL_USAGE || catalog.counter(config).isPresent()), "MODEL_CATALOG_UNAVAILABLE");
        return new CoordinatorRegistration(registration.identityId(), registration.registrationKey(), registration.templateRef(),
                registration.templateVersion(), "team.coordinator");
    }
    /** Existing ROOT_ONLY provider intentionally retains the service port's fail-closed consultation default.
     * B3 wiring replaces this bean with RuntimeTeamRosterProvider; never register both providers. */
}
