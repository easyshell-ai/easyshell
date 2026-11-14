package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.resource.ResourceScope;

/**
 * Server-only, transaction-local admission input; never a client DTO or execution authority.
 * Consumers must verify the locked session binding and revalidate the scope in the same transaction.
 */
public sealed interface TeamAdmissionContext permits TeamAdmissionContext.Global, TeamAdmissionContext.Bound {
    record Global() implements TeamAdmissionContext {}

    /** Scope locks must already be held by the caller in the current writable transaction. */
    record Bound(ResourceScope preacquiredScope) implements TeamAdmissionContext {
        public Bound {
            if (preacquiredScope == null || preacquiredScope.sourceIp() == null
                    || preacquiredScope.sourceIp().isBlank()
                    || TeamMessageAcceptedHook.LEGACY_GLOBAL_SOURCE_IP.equals(preacquiredScope.sourceIp())) {
                throw new IllegalArgumentException("INVALID_BOUND_ADMISSION_CONTEXT");
            }
        }
    }
}
