package com.easyshell.server.ai.team.execution;

import org.junit.jupiter.api.Test;
import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;
import static org.junit.jupiter.api.Assertions.*;

class TeamCoordinatorDecisionParserTest {
    private final TeamCoordinatorDecisionParser parser = new TeamCoordinatorDecisionParser();
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"answer", "resourceQuestion", "safetyQuestion"})
    void rejectsUnpairedSurrogatesInEveryDecisionField(String field) {
        for (String escaped : new String[]{"\\uD800", "\\uDC00", "\\uD800x", "x\\uDC00", "\\uD800\\uD800", "\\uDC00\\uD800"}) {
            String text = field.equals("answer") ? "{\"type\":\"DIRECT\",\"answer\":\"" + escaped + "\"}"
                    : "{\"type\":\"CONSULT\",\"resourceQuestion\":\"" + (field.equals("resourceQuestion") ? escaped : "resource")
                    + "\",\"safetyQuestion\":\"" + (field.equals("safetyQuestion") ? escaped : "safety") + "\"}";
            assertThrows(IllegalArgumentException.class, () -> parser.parse(text));
        }
        assertDoesNotThrow(() -> parser.parse("{\"type\":\"DIRECT\",\"answer\":\"\\uD83D\\uDE00\"}"));
        assertThrows(IllegalArgumentException.class, () -> new Direct(String.valueOf((char) 0xD800)));
        assertThrows(IllegalArgumentException.class, () -> new Consult("resource", String.valueOf((char) 0xDC00)));
    }
    @Test void parsesExactlyTwoFixedQuestionsAndStableDigest() {
        var a = parser.parse("{\"type\":\"CONSULT\",\"resourceQuestion\":\"capacity?\",\"safetyQuestion\":\"risk?\"}");
        var b = parser.parse("{\"safetyQuestion\":\"risk?\",\"type\":\"CONSULT\",\"resourceQuestion\":\"capacity?\"}");
        assertEquals(new Consult("capacity?", "risk?"), a.decision()); assertEquals(a.decisionDigest(), b.decisionDigest());
        assertEquals(new Direct("answer"), parser.parse("{\"type\":\"DIRECT\",\"answer\":\"answer\"}").decision());
    }

    @Test void workerOutcomeCarriesRawTextRatherThanTrustedDecisionDigest() {
        var work = new TeamExecutionTypes.WorkRef("s", "t", "w");
        var run = new TeamExecutionTypes.RunRef(work, "r");
        var lease = new TeamExecutionTypes.Lease(run, "worker", 1, 2, java.time.Instant.parse("2090-01-01T00:00:00Z"));
        var source = new StageSource(com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase.PLANNING, "input", null, null);
        var command = new CommitCoordinatorOutcome(new TeamExecutionTypes.CallRef(run, "c"), lease, 0, 2, source,
                new TeamExecutionCommands.AnswerUnknownUsage("not valid JSON"));
        assertInstanceOf(TeamExecutionCommands.AnswerUnknownUsage.class, command.modelResult());
        assertThrows(IllegalArgumentException.class, () -> parser.parse("not valid JSON"));
    }
    @Test void refusesTextMentionsUnknownFactsDuplicateFieldsCoercionAndTrailingJson() {
        for (String text : new String[]{"@security consult", "{\"type\":\"CONSULT\",\"resourceQuestion\":\"one\"}",
                "{\"type\":\"DIRECT\",\"answer\":\"a\",\"allowedFacts\":[]}",
                "{\"type\":\"DIRECT\",\"answer\":1}", "{\"type\":\"DIRECT\",\"answer\":\"a\",\"answer\":\"b\"}",
                "{\"type\":\"DIRECT\",\"answer\":\"a\"} {}"}) {
            assertThrows(IllegalArgumentException.class, () -> parser.parse(text));
        }
        assertThrows(IllegalArgumentException.class, () -> new Consult("x".repeat(MAX_QUESTION_CHARS + 1), "safe?"));
    }

    @Test void exactOverallUtf8LimitAndOneByteOver() {
        String prefix = "{\"type\":\"DIRECT\",\"answer\":\"";
        String suffix = "\"}";
        int overhead = (prefix + suffix).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        int payload = MAX_DECISION_BYTES - overhead;
        String answer = "中".repeat(payload / 3) + "a".repeat(payload % 3);
        String exact = prefix + answer + suffix;
        assertEquals(MAX_DECISION_BYTES, exact.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        assertInstanceOf(Direct.class, parser.parse(exact).decision());
        assertThrows(IllegalArgumentException.class, () -> parser.parse(prefix + answer + "a" + suffix));
    }

    @Test void questionAndDirectLimitsApplyToCharsAndUtf8Bytes() {
        assertDoesNotThrow(() -> new Consult("中".repeat(4000), "safe"));
        assertThrows(IllegalArgumentException.class, () -> new Consult("中".repeat(4000) + "a", "safe"));
        assertDoesNotThrow(() -> new Direct("a".repeat(16000)));
        assertThrows(IllegalArgumentException.class, () -> new Direct("a".repeat(16001)));
        assertThrows(IllegalArgumentException.class, () -> new Direct("中".repeat(10923)));
        assertDoesNotThrow(() -> new Consult("😀".repeat(2000), "safe"));
        // Escaped JSON stays subject to the overall raw UTF-8 response limit.
        String escaped = "{\"type\":\"CONSULT\",\"resourceQuestion\":\"" + "\\u4e2d".repeat(4000)
                + "\",\"safetyQuestion\":\"" + "\\u4e2d".repeat(4000) + "\"}";
        assertThrows(IllegalArgumentException.class, () -> parser.parse(escaped));
    }
}
