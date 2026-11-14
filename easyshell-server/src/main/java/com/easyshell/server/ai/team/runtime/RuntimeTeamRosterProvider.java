package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.model.FixedModelConfigurationDigest;
import com.easyshell.server.ai.team.service.ModelExecutionPolicy;
import com.easyshell.server.ai.team.service.ModelTeamRegistrationProvider;
import com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode;
import java.util.List;
import java.util.Objects;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;

/** Creation-only public roster descriptor; service persists mode and seats atomically. */
public final class RuntimeTeamRosterProvider implements ModelTeamRegistrationProvider {
    private final ModelExecutionPolicy models;
    private final ConsultationRuntimePolicy consultation;
    private final RuntimeTrustedCatalog catalog;
    public RuntimeTeamRosterProvider(ModelExecutionPolicy models, ConsultationRuntimePolicy consultation, RuntimeTrustedCatalog catalog) {
        this.models = Objects.requireNonNull(models); this.consultation = Objects.requireNonNull(consultation);
        this.catalog = Objects.requireNonNull(catalog);
    }
    public Roster requireRoster(RuntimeMode mode) {
        require(models.enabled(), "TEAM_EXECUTION_DISABLED"); Objects.requireNonNull(mode);
        if (mode == RuntimeMode.CONSULTATION_V1) consultation.requireEnabled();
        var coordinator = participant(ProfessionalRegistration.coordinator(), RosterRole.COORDINATOR, "team.coordinator");
        return new Roster(mode, mode == RuntimeMode.ROOT_ONLY ? List.of(coordinator) : List.of(coordinator,
                participant(ProfessionalRegistration.operations(), RosterRole.OPERATIONS, "team.operations"),
                participant(ProfessionalRegistration.security(), RosterRole.SECURITY, "team.security")));
    }
    @Override public CoordinatorRegistration requireCoordinator() {
        require(models.enabled(), "TEAM_EXECUTION_DISABLED");
        return participant(ProfessionalRegistration.coordinator(), RosterRole.COORDINATOR, "team.coordinator").registration();
    }
    private RosterParticipant participant(ProfessionalRegistration registration, RosterRole role, String display) {
        var template = catalog.template(registration.templateRef()).orElseThrow(() -> failure("TEMPLATE_UNAVAILABLE"));
        require(template.ref().equals(registration.templateRef()) && template.version().equals(registration.templateVersion())
                && template.nonSensitiveSystemPrompt() != null && !template.nonSensitiveSystemPrompt().isBlank(), "TEMPLATE_UNAVAILABLE");
        var config = catalog.configuration(template.ref()).orElseThrow(() -> failure("FIXED_CONFIGURATION_UNAVAILABLE"));
        FixedModelConfigurationDigest.requireValid(config);
        require(!"default".equalsIgnoreCase(config.model()) && config.chatCompletionsPath().endsWith("/chat/completions")
                && (catalog.budgetMode() == com.easyshell.server.ai.team.model.TeamBudgetMode.ACTUAL_USAGE || catalog.counter(config).isPresent()) && catalog.credentialAvailable(config.credential()), "MODEL_CATALOG_UNAVAILABLE");
        return new RosterParticipant(new CoordinatorRegistration(registration.identityId(), registration.registrationKey(),
                registration.templateRef(), registration.templateVersion(), display), role);
    }
}
