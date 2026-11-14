package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.resource.ResourceScope;

/** Same-transaction current-resource proof for a bound USER transcript append. */
@FunctionalInterface
public interface UserSubmissionScopeVerifier {
    ResourceScope requireExactReadScopeInCurrentTransaction(ResourceScope expected);
}
