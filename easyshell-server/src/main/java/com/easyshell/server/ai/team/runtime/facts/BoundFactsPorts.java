package com.easyshell.server.ai.team.runtime.facts;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.tool.scope.*;
import java.util.function.Function;

/** Required owner adapters, no defaults. Production must use current-TX resource API and reader. */
public final class BoundFactsPorts {
    private BoundFactsPorts() {}
    public interface Resources {
        ResourceScope resolveCurrentReadScopeInCurrentTransaction(String binding, long user, String ip);
        void requireExactReadScopeInCurrentTransaction(ResourceScope scope);
        <T> T withCurrentScopeInCurrentTransaction(ResourceScope scope, Function<ResourceScope, T> action);
    }
}
