package com.easyshell.server.ai.team.service;

import com.easyshell.server.common.exception.BusinessException;

/** Fixed reasons only: never append request content, identifiers or SQL exceptions. */
public final class TeamFailure extends BusinessException {
    public TeamFailure(int status, String reason) { super(status, reason); }
}
