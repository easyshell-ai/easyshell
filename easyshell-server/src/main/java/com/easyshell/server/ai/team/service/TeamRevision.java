package com.easyshell.server.ai.team.service;

/** Revision zero is the initial state; only canonical unsigned decimal strings are accepted. */
public final class TeamRevision {
    private TeamRevision() {}

    public static long parse(String value) {
        if (value == null || !value.matches("0|[1-9][0-9]{0,18}")) {
            throw new TeamFailure(400, "INVALID_REVISION");
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new TeamFailure(400, "INVALID_REVISION");
        }
    }
}
