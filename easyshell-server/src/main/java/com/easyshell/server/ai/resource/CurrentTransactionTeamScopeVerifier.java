package com.easyshell.server.ai.resource;

import com.easyshell.server.ai.team.execution.ResourceScopeVerifier;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.BoundReadScope;

import java.util.Objects;

/** Explicitly wired adapter, not a Spring component. The caller owns session/topic locks and
 * persisted input/canonical digest validation. This verifies current resource scope only;
 * capture/facts metadata is preserved by value, not evidence that facts content was verified.
 * No dispatch authority, session/user locks, archival, or runtime dependency. */
public final class CurrentTransactionTeamScopeVerifier implements ResourceScopeVerifier {
    private final ResourceAgentService resources;

    public CurrentTransactionTeamScopeVerifier(ResourceAgentService resources) {
        this.resources = Objects.requireNonNull(resources);
    }

    @Override
    public Proof lockAndVerify(BoundReadScope frozen, Purpose purpose) {
        Objects.requireNonNull(frozen, "Frozen bound scope required");
        Objects.requireNonNull(purpose, "Read verification purpose required");
        long userId = Long.parseLong(frozen.initiator().userId());
        var expected = new ResourceScope(frozen.bindingResourceAgentId(), frozen.resourceType(),
                frozen.resourceId(), frozen.resourceGeneration(), userId, frozen.initiator().sourceIp(),
                frozen.hosts(), frozen.membershipRevision());
        resources.requireExactReadScopeInCurrentTransaction(expected);
        // Return the original frozen metadata, never replace it with a newly expanded scope.
        return new Proof(frozen);
    }
}
