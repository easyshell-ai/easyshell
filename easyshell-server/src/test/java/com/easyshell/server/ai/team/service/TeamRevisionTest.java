package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.team.dto.TeamRequests;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TeamRevisionTest {
    @Test void preservesFullLongRangeWithoutJavascriptNumbers() throws Exception {
        var request = new ObjectMapper().readValue("{\"expectedRevision\":\"9223372036854775807\"}", TeamRequests.Revision.class);
        assertEquals(Long.MAX_VALUE, TeamRevision.parse(request.getExpectedRevision()));
        assertEquals(9007199254740993L, TeamRevision.parse("9007199254740993"));
        assertEquals(0L, TeamRevision.parse("0"));
    }

    @Test void rejectsOverflowAndNoncanonicalRepresentations() {
        for (String value : new String[]{null, "", "00", "01", "-1", "+1", " 1", "1 ", "1.0", "1e3",
                "9223372036854775808", "99999999999999999999"}) {
            assertThrows(TeamFailure.class, () -> TeamRevision.parse(value));
        }
    }

    @Test void refusesNumericWireRevisionsEvenIfTheyWouldFit() {
        var mapper = new ObjectMapper();
        assertThrows(Exception.class, () -> mapper.readValue("{\"expectedRevision\":1}", TeamRequests.Revision.class));
        assertThrows(Exception.class, () -> mapper.readValue("{\"expectedTopicRevision\":9007199254740993}", TeamRequests.SendMessage.class));
    }
}
