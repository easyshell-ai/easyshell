package com.easyshell.server.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityResultPayloadTest {
    private final SensitiveDataFilter filter = new SensitiveDataFilter();
    private final ObjectMapper json = new ObjectMapper();

    @Test void acceptsEachResultCodeAndCanonicalizes() throws Exception {
        for (int code = 0; code <= 2; code++) {
            String name = switch (code) {
                case 0 -> "ISSUE_PRESENT";
                case 1 -> "ISSUE_NOT_FOUND";
                default -> "INCONCLUSIVE";
            };
            String stored = SecurityResultPayload.sanitize(payload(code, name, "summary", "{}"), filter);
            assertThat(stored).isNotNull();
            JsonNode parsed = json.readTree(stored);
            assertThat(parsed.get("schemaVersion").asInt()).isEqualTo(1);
            assertThat(parsed.get("resultCode").asInt()).isEqualTo(code);
            assertThat(parsed.get("result").asText()).isEqualTo(name);
            assertThat(stored).startsWith("{\"schemaVersion\":1,\"resultCode\":" + code + ",");
        }
    }

    @Test void masksSensitiveFieldsAndFreeTextWithoutMaskingTheWholePayload() throws Exception {
        String raw = "{\"schemaVersion\":1,\"resultCode\":0,\"result\":\"ISSUE_PRESENT\","
                + "\"summary\":\"password=hunter2\",\"evidence\":{"
                + "\"token\":\"sk-abcdefghijklmnopqrstuvwxyz\","
                + "\"nested\":{\"api_key\":\"AKIAABCDEFGHIJKLMNOP\",\"note\":\"password=hunter2\"},"
                + "\"items\":[{\"secret\":\"x\"},{\"path\":\"/tmp/x\"}]}}";
        String stored = SecurityResultPayload.sanitize(raw, filter);
        assertThat(stored).isNotNull();
        JsonNode parsed = json.readTree(stored);
        assertThat(parsed.get("resultCode").asInt()).isZero();
        assertThat(parsed.get("result").asText()).isEqualTo("ISSUE_PRESENT");
        assertThat(parsed.get("summary").asText()).isEqualTo("password=***");
        assertThat(parsed.at("/evidence/token").asText()).isEqualTo("***");
        assertThat(parsed.at("/evidence/nested/api_key").asText()).isEqualTo("***");
        assertThat(parsed.at("/evidence/nested/note").asText()).isEqualTo("password=***");
        assertThat(parsed.at("/evidence/items/0/secret").asText()).isEqualTo("***");
        assertThat(parsed.at("/evidence/items/1/path").asText()).isEqualTo("/tmp/x");
        assertThat(stored).doesNotContain("hunter2").doesNotContain("sk-abcdefghijklmnopqrstuvwxyz")
                .doesNotContain("AKIAABCDEFGHIJKLMNOP").isNotEqualTo("\"***\"");
    }

    @Test void rejectsInvalidAmbiguousAndOversizedPayloads() {
        assertThat(SecurityResultPayload.sanitize(null, filter)).isNull();
        assertThat(SecurityResultPayload.sanitize("", filter)).isNull();
        assertThat(SecurityResultPayload.sanitize("{not json", filter)).isNull();
        assertThat(SecurityResultPayload.sanitize(payload(1, "ISSUE_PRESENT", "x", "{}"), filter)).isNull();
        assertThat(SecurityResultPayload.sanitize("{\"schemaVersion\":2,\"resultCode\":0,"
                + "\"result\":\"ISSUE_PRESENT\",\"summary\":\"x\",\"evidence\":{}}", filter)).isNull();
        assertThat(SecurityResultPayload.sanitize("{\"schemaVersion\":1.0,\"resultCode\":0,"
                + "\"result\":\"ISSUE_PRESENT\",\"summary\":\"x\",\"evidence\":{}}", filter)).isNull();
        assertThat(SecurityResultPayload.sanitize("{\"schemaVersion\":1,\"resultCode\":4294967296,"
                + "\"result\":\"ISSUE_PRESENT\",\"summary\":\"x\",\"evidence\":{}}", filter)).isNull();
        assertThat(SecurityResultPayload.sanitize("{\"schemaVersion\":1,\"resultCode\":0,"
                + "\"result\":\"ISSUE_PRESENT\",\"summary\":\"x\",\"evidence\":{},\"extra\":1}", filter)).isNull();
        assertThat(SecurityResultPayload.sanitize("{\"schemaVersion\":1,\"resultCode\":0,"
                + "\"result\":\"ISSUE_PRESENT\",\"summary\":\"x\"}", filter)).isNull();
        assertThat(SecurityResultPayload.sanitize(payload(0, "ISSUE_PRESENT", "x", "[]"), filter)).isNull();
        assertThat(SecurityResultPayload.sanitize("{\"schemaVersion\":1,\"schemaVersion\":1,"
                + "\"resultCode\":0,\"result\":\"ISSUE_PRESENT\",\"summary\":\"x\",\"evidence\":{}}", filter)).isNull();
        assertThat(SecurityResultPayload.sanitize(payload(0, "ISSUE_PRESENT", "x".repeat(2001), "{}"), filter)).isNull();
        assertThat(SecurityResultPayload.sanitize(payload(0, "ISSUE_PRESENT", "x", "{}").replace(
                "\"evidence\":{}", "\"evidence\":{\"blob\":\"" + "a".repeat(70 * 1024) + "\"}"), filter)).isNull();
        String deep = "{\"a\":".repeat(SecurityResultPayload.MAX_EVIDENCE_DEPTH + 2) + "0"
                + "}".repeat(SecurityResultPayload.MAX_EVIDENCE_DEPTH + 2);
        assertThat(SecurityResultPayload.sanitize(payload(0, "ISSUE_PRESENT", "x", deep), filter)).isNull();
    }

    @Test void acceptsSummaryAtBoundAndRejectsOneCodePointOver() {
        assertThat(SecurityResultPayload.sanitize(payload(2, "INCONCLUSIVE", "x".repeat(2000), "{}"), filter))
                .isNotNull();
        assertThat(SecurityResultPayload.sanitize(payload(2, "INCONCLUSIVE", "x".repeat(2001), "{}"), filter))
                .isNull();
    }

    private static String payload(int code, String result, String summary, String evidence) {
        return "{\"schemaVersion\":1,\"resultCode\":" + code + ",\"result\":\"" + result
                + "\",\"summary\":\"" + summary + "\",\"evidence\":" + evidence + "}";
    }
}
