package com.easyshell.server.ai.team.runtime.facts;

import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceScope;
import java.util.Objects;
import java.util.function.Function;

/** Direct adapter to the resource owner's MANDATORY, same-connection authority. No fallback. */
public final class CurrentTransactionBoundResources implements BoundFactsPorts.Resources {
    private final ResourceAgentService resources;
    public CurrentTransactionBoundResources(ResourceAgentService resources) { this.resources = Objects.requireNonNull(resources); }
    @Override public ResourceScope resolveCurrentReadScopeInCurrentTransaction(String binding, long user, String ip) {
        return resources.resolveCurrentReadScopeInCurrentTransaction(binding, user, ip);
    }
    @Override public void requireExactReadScopeInCurrentTransaction(ResourceScope scope) {
        resources.requireExactReadScopeInCurrentTransaction(scope);
    }
    @Override public <T> T withCurrentScopeInCurrentTransaction(ResourceScope scope, Function<ResourceScope, T> action) {
        return resources.withCurrentScopeInCurrentTransaction(scope, action);
    }
}
