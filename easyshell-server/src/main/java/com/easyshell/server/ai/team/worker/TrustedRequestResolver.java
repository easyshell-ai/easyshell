package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.team.execution.TeamExecutionTypes.Lease;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.ModelPermit;
import com.easyshell.server.ai.team.model.TeamModelAdapter;
import com.easyshell.server.ai.team.model.TeamBudgetMode;
import java.util.Objects;

/** State/model owners implement this boundary; it never sends a provider request or constructs scope. */
public interface TrustedRequestResolver {
    /** Resolve trusted coordinator/template/history from DB; persist immutable bounded input and digest.
     * No client-authored role/scope, resource lookup, tools, consultation or global runner fallback.
     * Reservation must cover trusted input tokens plus output cap. No model/network work in a DB TX.
     */
    Prepared prepare(Lease lease);

    /** Re-resolve/verify exact admitted refs/digest/config, root deadline and output-token cap.
     * Must fail closed until the adapter can enforce permit.maxOutputTokens at the provider boundary.
     * Returns only the admitted snapshot, never fresh mutable conversation history.
     */
    TeamModelAdapter.Request resolve(ModelPermit permit);

    record Prepared(String modelConfigurationRef, String inputRef, String inputDigest,
                    long reservedTokens, long maxOutputTokens, TeamBudgetMode budgetMode) {
        public Prepared(String modelConfigurationRef, String inputRef, String inputDigest,
                        long reservedTokens, long maxOutputTokens) {
            this(modelConfigurationRef, inputRef, inputDigest, reservedTokens, maxOutputTokens, TeamBudgetMode.STRICT);
        }
        public Prepared {
            Objects.requireNonNull(budgetMode);
            for (String value : new String[]{modelConfigurationRef, inputRef, inputDigest}) {
                if (Objects.requireNonNull(value).isBlank()) throw new IllegalArgumentException();
            }
            if (maxOutputTokens < 1 || (budgetMode == TeamBudgetMode.STRICT
                    ? reservedTokens < 1 || maxOutputTokens > reservedTokens : reservedTokens != 0)) {
                throw new IllegalArgumentException();
            }
        }
    }
}
