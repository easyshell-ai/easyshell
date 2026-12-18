package com.easyshell.server.ai.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class SensitiveDataFilterTest {
    private final SensitiveDataFilter filter = new SensitiveDataFilter();
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void masksJsonRecursivelyAndKeepsItValid() throws Exception {
        String result = filter.filter("{\"password\":\"short\",\"nested\":[{\"apiKey\":7,\"sk-abcdefghijklmnopqrst\":\"ok\"}],\"text\":\"token=abc\"}");
        assertThat(result).doesNotContain("short", "abcdefghijklmnopqrst", "abc");
        assertThat(mapper.readTree(result).get("password").asText()).isEqualTo("***");
        assertThat(mapper.readTree(result).get("nested").get(0).get("apiKey").asText()).isEqualTo("***");
    }

    @Test
    void nestedFailuresInvalidateEvidenceButDeliberateFieldRedactionDoesNot() {
        var lost = filter.evidence("[\"[WARN] disk full\"]");
        assertThat(lost.text()).isEqualTo("[\"***\"]");
        assertThat(lost.retained()).isFalse();
        assertThat(filter.evidence("{\"results\":[{\"value\":\"{bad\"}]}").retained()).isFalse();
        var retained = filter.evidence("{\"results\":[{\"password\":\"{bad\",\"cpu\":52}]}");
        assertThat(retained.retained()).isTrue();
        assertThat(retained.text()).contains("52").doesNotContain("{bad");
    }

    @Test
    void collisionsAndMalformedJsonFailClosed() throws Exception {
        String input = "{\"sk-abcdefghijklmnopqrst\":1,\"sk-abcdefghijklmnopqrstu\":2}";
        assertThat(filter.filter(input)).isEqualTo("***");
        assertThatThrownBy(() -> filter.filterJson(mapper.readValue(input, Object.class)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("abcdefghijkl");
        assertThat(filter.filter("{\"password\":\"short\"")).isEqualTo("***");
        assertThat(filter.filter("{\"password\":\"short\",\"password\":\"other\"}")).isEqualTo("***");
    }

    @Test
    void masksRsaEcDsaOpenSshAndPkcs8PrivateKeyBlocks() {
        for (String label : new String[]{"", "RSA ", "EC ", "DSA ", "OPENSSH "}) {
            String key = "-----BEGIN " + label + "PRIVATE KEY-----\n"
                    + "c2VjcmV0LWtleS1tYXRlcmlhbA==\n"
                    + "-----END " + label + "PRIVATE KEY-----";
            assertThat(filter.filter("before\n" + key + "\nafter"))
                    .contains("before", "after", "***")
                    .doesNotContain("c2VjcmV0LWtleS1tYXRlcmlhbA==");
        }
    }

    @Test
    void ordinaryTextStillMasks() {
        assertThat(filter.filter("hello password=short world")).contains("hello", "world", "***").doesNotContain("short");
    }

    @Test
    void masksQuotedJsonFieldsInPlainPrefixAndFencedText() {
        String json = "{\"password\":\"short value\",\"nested\":{\"apiKey\":\"short-key\"},\"message\":\"hello\"}";
        for (String text : new String[]{json, "Result: " + json, "```json\n" + json + "\n```"}) {
            assertThat(filter.filter(text)).contains("hello", "***")
                    .doesNotContain("short value", "short-key");
        }
    }

    @Test
    void quotedFieldsUseExistingSensitiveNamePolicyAndHandleEscapes() {
        String text = "Result: {\"db_password\":\"a \\\"quoted\\\" value\","
                + "\"private-key\":\"line\\nvalue\",\"credential\":\"short\","
                + "\"pass\\u0077ord\":\"escaped-key-value\",\"message\":\"hello\"}";
        assertThat(filter.filter(text)).contains("hello", "***")
                .doesNotContain("quoted", "line\\nvalue", "short", "escaped-key-value");
    }

    @Test
    void masksFieldsAfterStreamingChunksAreMerged() {
        String merged = String.join("", "Result: ```json\n{\"pass", "word\":\"split-", "value\"}\n```");
        assertThat(filter.filter(merged)).contains("***").doesNotContain("split-", "value");
    }

    @Test
    void leavesUnknownQuotedFieldsAndOrdinaryProseAlone() {
        String text = "Result: {\"unknownField\":\"ordinary value\"} and ordinary prose";
        assertThat(filter.filter(text)).isEqualTo(text);
    }

    @Test
    void masksAllNonNullSensitiveValueTypesInPrefixAndFence() throws Exception {
        String json = "{\"password\":123456,\"credential\":{\"value\":\"plain-secret\"},"
                + "\"token\":[\"plain-secret\"],\"secret\":true,\"privateKey\":false,"
                + "\"apiKey\":null,\"ordinary\":17}";
        for (String prefix : new String[]{"Result:", "```json\n"}) {
            String suffix = prefix.startsWith("```") ? "\n```" : "";
            String result = filter.filter(prefix + json + suffix);
            assertThat(result).startsWith(prefix).endsWith(suffix)
                    .doesNotContain("123456", "plain-secret");
            var parsed = mapper.readTree(result.substring(prefix.length(), result.length() - suffix.length()));
            for (String key : new String[]{"password", "credential", "token", "secret", "privateKey"}) {
                assertThat(parsed.get(key).asText()).isEqualTo("***");
            }
            assertThat(parsed.get("apiKey").isNull()).isTrue();
            assertThat(parsed.get("ordinary").asInt()).isEqualTo(17);
        }
    }

    @Test
    void scansEscapedQuotesAndNestedDelimitersWithoutTruncatingMask() {
        String text = "Result:{\"cred\\u0065ntial\":{\"value\":[\"a\\\"}],[b\","
                + "{\"x\":\"backslash\\\\\"}]},\"ordinary\":\"visible\"}";
        assertThat(filter.filter(text)).isEqualTo(
                "Result:{\"cred\\u0065ntial\":\"***\",\"ordinary\":\"visible\"}");
    }

    @Test
    void malformedSensitiveValuesDiscardUntrustworthyTail() {
        for (String value : new String[]{"{\"value\":\"hidden\"", "[\"hidden\"}", "\"hidden\\", ""}) {
            for (String prefix : new String[]{"Result:", "```json\n"}) {
                assertThat(filter.filter(prefix + "{\"credential\":" + value))
                        .isEqualTo(prefix + "{\"credential\":\"***\"");
            }
        }
    }

    @Test
    void malformedStructuredInputNeverReturnsTheRawSecret() {
        String filtered = filter.filter("{\"token\":\"raw-secret-value\"");
        assertThat(filtered).doesNotContain("raw-secret-value");
    }

    @Test
    void masksConnectionStringsAndExportsLinearly() {
        assertThat(filter.filter("mysql://user:secret@host/db"))
                .contains("mysql://user:***@host/db").doesNotContain("secret");
        assertThat(filter.filter("postgresql://u:p@h/db"))
                .contains("postgresql://u:***@h/db");
        assertThat(filter.filter("export API_KEY=secret"))
                .contains("export API_KEY=***").doesNotContain("secret");
        assertThat(filter.filter("prefix export db_password=secret suffix"))
                .contains("export db_password=***").doesNotContain("secret");
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            filter.filter("jdbc://9:!".repeat(50_000));
            String exports = "export key=value\n".repeat(50_000);
            assertThat(filter.filter(exports)).doesNotContain("value");
        });
    }

    @Test
    void incompletePrivateKeyHeadersAreMaskedWithinTheTimeBudget() {
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            String hostile = "-----BEGIN PRIVATE KEY-----\n".repeat(50_000);
            String filtered = filter.filter(hostile);
            assertThat(filtered).hasSizeLessThan(200);
            assertThat(filtered).contains("***");
        });
    }

    @Test
    void hostileDepthAndLongUnterminatedStringsAreBounded() {
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            String nested = "Result:{\"token\":" + "[".repeat(100_000) + "hidden";
            assertThat(filter.filter(nested)).isEqualTo("Result:{\"token\":\"***\"");
            String escaped = "Result:{\"password\":\"" + "\\\\".repeat(100_000) + "hidden";
            assertThat(filter.filter(escaped)).isEqualTo("Result:{\"password\":\"***\"");
            String hugeKey = "Result:{\"" + "x".repeat(100_000) + "\":\"hidden\"}";
            assertThat(filter.filter(hugeKey)).isEqualTo("***");
        });
    }
}
