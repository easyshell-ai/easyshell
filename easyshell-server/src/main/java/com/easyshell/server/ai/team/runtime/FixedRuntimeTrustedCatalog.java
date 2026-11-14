package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.model.*;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.function.Predicate;
import static com.easyshell.server.ai.team.runtime.TeamRuntimePolicy.*;

/** Explicit deployment catalogue; never reads mutable default provider/model or instantiates a model. */
public final class FixedRuntimeTrustedCatalog implements RuntimeTrustedCatalog {
    private final Map<String, Entry> entries;
    private final List<VerifiedCounter> counters;
    private final String selectedCounterId;
    private final Predicate<CredentialReference> credentialVersions;
    private final TeamBudgetMode budgetMode;

    /** Predicate MUST check this exact model/protocol; no wildcard/unknown tokenizer production entries. */
    public record VerifiedCounter(Predicate<FixedModelConfiguration> supports, TokenCounter counter) {
        public VerifiedCounter { Objects.requireNonNull(supports); Objects.requireNonNull(counter); }
    }
    public record Entry(Template template, FixedModelConfiguration configuration) {}

    public FixedRuntimeTrustedCatalog(Template template, FixedModelConfiguration configuration,
            List<VerifiedCounter> counters, String selectedCounterId, Predicate<CredentialReference> credentialVersions) {
        this(List.of(new Entry(template, configuration)), counters, selectedCounterId, credentialVersions);
    }
    public FixedRuntimeTrustedCatalog(List<Entry> templates, List<VerifiedCounter> counters,
            String selectedCounterId, Predicate<CredentialReference> credentialVersions) {
        this(templates, counters, selectedCounterId, credentialVersions, TeamBudgetMode.STRICT);
    }
    public FixedRuntimeTrustedCatalog(List<Entry> templates, List<VerifiedCounter> counters,
            String selectedCounterId, Predicate<CredentialReference> credentialVersions, TeamBudgetMode budgetMode) {
        this.budgetMode = Objects.requireNonNull(budgetMode);
        this.counters = List.copyOf(counters); this.selectedCounterId = selectedCounterId;
        if (budgetMode == TeamBudgetMode.STRICT) Objects.requireNonNull(selectedCounterId);
        this.credentialVersions = Objects.requireNonNull(credentialVersions);
        var controlled = List.of(ProfessionalRegistration.coordinator(), ProfessionalRegistration.operations(), ProfessionalRegistration.security());
        Map<String, Entry> values = new LinkedHashMap<>();
        for (var entry : List.copyOf(templates)) {
            var template = Objects.requireNonNull(entry.template());
            var configuration = Objects.requireNonNull(entry.configuration());
            require(controlled.stream().anyMatch(r -> r.templateRef().equals(template.ref()) && r.templateVersion().equals(template.version()))
                    && template.nonSensitiveSystemPrompt() != null && !template.nonSensitiveSystemPrompt().isBlank(), "TEMPLATE_UNAVAILABLE");
            FixedModelConfigurationDigest.requireValid(configuration);
            require(!"default".equalsIgnoreCase(configuration.model())
                    && configuration.chatCompletionsPath().endsWith("/chat/completions"), "FIXED_CONFIGURATION_UNAVAILABLE");
            require(values.putIfAbsent(template.ref(), entry) == null, "TEMPLATE_DUPLICATE");
        }
        require(values.containsKey(ProfessionalRegistration.TEMPLATE_REF), "TEMPLATE_UNAVAILABLE");
        this.entries = Map.copyOf(values);
    }
    @Override public ProfessionalRegistration requireModelReadyRegistration() {
        var configuration = entries.get(ProfessionalRegistration.TEMPLATE_REF).configuration();
        require((budgetMode == TeamBudgetMode.ACTUAL_USAGE || counter(configuration).isPresent()) && credentialAvailable(configuration.credential()), "MODEL_CATALOG_UNAVAILABLE");
        return ProfessionalRegistration.coordinator();
    }
    @Override public Optional<Template> template(String ref) {
        return Optional.ofNullable(entries.get(ref)).map(Entry::template);
    }
    @Override public Optional<FixedModelConfiguration> configuration(String ref) {
        return Optional.ofNullable(entries.get(ref)).map(Entry::configuration);
    }
    @Override public Optional<TokenCounter> counter(FixedModelConfiguration config) { return counter(config, selectedCounterId); }
    @Override public TeamBudgetMode budgetMode() { return budgetMode; }
    @Override public Optional<TokenCounter> counter(FixedModelConfiguration config, String id) {
        FixedModelConfigurationDigest.requireValid(config);
        var matches = counters.stream().filter(c -> Objects.equals(id, c.counter().id()) && c.supports().test(config)).toList();
        return matches.size() == 1 ? Optional.of(matches.get(0).counter()) : Optional.empty();
    }
    @Override public boolean credentialAvailable(CredentialReference reference) { return credentialVersions.test(reference); }
}
