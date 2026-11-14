package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.model.TeamModelAdapter;
import com.easyshell.server.ai.team.model.FixedModelConfiguration;
import java.util.List;
import java.util.Optional;

/** Deployment-controlled local catalogue; no network, mutable defaults, tools or raw credentials. */
public interface RuntimeTrustedCatalog {
    default com.easyshell.server.ai.team.model.TeamBudgetMode budgetMode() { return com.easyshell.server.ai.team.model.TeamBudgetMode.STRICT; }
    /** Called only for creation after the central model policy enabled check. No store-only fallback. */
    ProfessionalRegistration requireModelReadyRegistration();

    Optional<Template> template(String templateRef);
    Optional<FixedModelConfiguration> configuration(String templateRef);

    /** Verified model/protocol-specific estimator. Return empty for unsupported counters/models. */
    Optional<TokenCounter> counter(FixedModelConfiguration configuration);

    /** Exact persisted counter version, never a best-effort replacement after restart. */
    Optional<TokenCounter> counter(FixedModelConfiguration configuration, String counterId);

    /** Metadata-only exact version availability. MUST NOT decrypt, hash, or return credential material. */
    boolean credentialAvailable(com.easyshell.server.ai.team.model.CredentialReference reference);

    record Template(String ref, String version, String nonSensitiveSystemPrompt) {}

    interface TokenCounter {
        String id();
        /** Full protocol input upper bound including system/role/framing overhead; never chars/4. */
        long upperBound(FixedModelConfiguration configuration, String systemPrompt,
                        List<TeamModelAdapter.Turn> turns);
    }
}
