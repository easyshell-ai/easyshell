package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.team.dto.TeamRequests;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.MapperFeature;
import com.easyshell.server.ai.team.entity.TeamTypes.MentionPurpose;
import com.easyshell.server.ai.team.entity.TeamTypes.SessionMode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TeamRequestsTest {
    private final ObjectMapper json = new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    @Test void refusesServerFieldsEvenWhenApplicationMapperIgnoresUnknownProperties() {
        for (String field : new String[]{"sender", "provenance", "kind", "workItemId", "runId", "callId", "initiatorUserId"}) {
            assertThrows(Exception.class, () -> json.readValue("{\"" + field + "\":null}", TeamRequests.SendMessage.class));
        }
    }

    @Test void nestedMentionsRefuseUnknownAndConsult() {
        assertThrows(Exception.class, () -> json.readValue(
                "{\"mentions\":[{\"participantId\":\"p\",\"purpose\":\"ADDRESS\",\"sender\":null}]}", TeamRequests.SendMessage.class));
        assertThrows(Exception.class, () -> json.readValue(
                "{\"mentions\":[{\"participantId\":\"p\",\"purpose\":\"CONSULT\"}]}", TeamRequests.SendMessage.class));
    }

    @Test void modeRequiresExactStringEnumEvenWithPermissiveMapper() throws Exception {
        var permissive = json.copy().enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
                .enable(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
                .enable(DeserializationFeature.UNWRAP_SINGLE_VALUE_ARRAYS);
        for (String value : new String[]{"0", "1", "\"0\"", "\"1\"", "\"group\"", "\"Group\"",
                "\"UNKNOWN\"", "\" GROUP\"", "\"GROUP \"", "\"\"", "true", "null", "[\"GROUP\"]", "{}"}) {
            assertThrows(Exception.class, () -> permissive.readValue("{\"mode\":" + value + "}",
                    TeamRequests.CreateSession.class), value);
        }
        for (SessionMode mode : SessionMode.values()) {
            assertEquals(mode, permissive.readValue("{\"mode\":\"" + mode.name() + "\"}",
                    TeamRequests.CreateSession.class).getMode());
        }
        assertEquals(SessionMode.DIRECT, permissive.readValue("{}", TeamRequests.CreateSession.class).getMode());
    }

    @Test void nestedPurposeRequiresExactStringEnumEvenWithPermissiveMapper() throws Exception {
        var permissive = json.copy().enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
                .enable(DeserializationFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
                .enable(DeserializationFeature.UNWRAP_SINGLE_VALUE_ARRAYS);
        for (String value : new String[]{"0", "1", "\"0\"", "\"1\"", "\"address\"", "\"Address\"",
                "\"CONSULT\"", "\"UNKNOWN\"", "\" ADDRESS\"", "\"ADDRESS \"", "\"\"", "false", "null",
                "[\"ADDRESS\"]", "{}"}) {
            assertThrows(Exception.class, () -> permissive.readValue(
                    "{\"mentions\":[{\"participantId\":\"p\",\"purpose\":" + value + "}]}",
                    TeamRequests.SendMessage.class), value);
        }
        assertEquals(MentionPurpose.ADDRESS, permissive.readValue(
                "{\"mentions\":[{\"participantId\":\"p\",\"purpose\":\"ADDRESS\"}]}",
                TeamRequests.SendMessage.class).getMentions().get(0).getPurpose());
    }
}
