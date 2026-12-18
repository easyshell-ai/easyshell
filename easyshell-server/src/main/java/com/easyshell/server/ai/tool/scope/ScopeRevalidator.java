package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;
import java.util.List;

/** Each call verifies the complete frozen selection in a fresh transaction. */
@FunctionalInterface
public interface ScopeRevalidator {
    List<ResourceScope> revalidateReadScopes(List<ResourceScope> expected);
}
