package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.team.dto.TeamRequests;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

public final class TeamExecutionRequests {
    private TeamExecutionRequests() {}
    public static final class Cancel extends TeamRequests.StrictRequest {
        @JsonDeserialize(using = TeamRequests.RevisionString.class)
        private String expectedRevision;
        public String getExpectedRevision() { return expectedRevision; }
        public void setExpectedRevision(String value) { expectedRevision = value; }
    }
}
