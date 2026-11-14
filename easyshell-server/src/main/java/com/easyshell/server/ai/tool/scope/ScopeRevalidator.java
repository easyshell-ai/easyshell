package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.resource.ResourceScope;

/** Wire to ResourceAgentService::revalidateReadScope after domain review; no local identity SQL. */
@FunctionalInterface
public interface ScopeRevalidator {
    ResourceScope revalidateReadScope(ResourceScope expected);
}
