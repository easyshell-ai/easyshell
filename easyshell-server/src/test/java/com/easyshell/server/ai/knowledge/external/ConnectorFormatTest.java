package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.ai.knowledge.external.ConnectorFormat.Hit;
import com.easyshell.server.ai.knowledge.external.ConnectorFormat.Mapping;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConnectorFormatTest {
    private static final String HTTP = "HTTP_JSON";
    private static final String DIFY = "DIFY";

    @Test
    void fixedEndpointsDoNotGuessVersionsOrAllowDatasetPathInjection() {
        String base = "https://knowledge.example/proxy/v1";
        assertThat(ConnectorFormat.endpoint(HTTP, base + "/search", null)).isEqualTo(base + "/search");
        for (String prefix : List.of(base, base + "/")) {
            assertThat(ConnectorFormat.endpoint(DIFY, prefix, "team_123-abc"))
                    .isEqualTo(base + "/datasets/team_123-abc/retrieve");
        }
        rejected("EXTERNAL_INVALID_DATASET", () -> ConnectorFormat.endpoint(HTTP, base, "unused"));
        rejected("EXTERNAL_INVALID_DATASET", () -> ConnectorFormat.endpoint(DIFY, base, null));
        for (String unsafe : List.of("", "../other", "a/b", "x?next=1", "x#id", "%2f", "a\\b")) {
            rejected("EXTERNAL_INVALID_DATASET", () -> ConnectorFormat.endpoint(DIFY, base, unsafe));
        }
        for (String unsafe : List.of("https://knowledge.example/api", base + "?key=hidden", base + "#v1",
                "https://user:password@knowledge.example/v1", base + "/../v1")) {
            rejected("EXTERNAL_INVALID_ENDPOINT", () -> ConnectorFormat.endpoint(DIFY, unsafe, "abc"));
        }
        rejected("EXTERNAL_INVALID_TYPE", () -> ConnectorFormat.validate("SCRIPT", null));
    }

    @Test
    void requestsUseExactJsonBytesTypedLimitsAndProviderSpecificQueryBounds() {
        assertThat(ConnectorFormat.request(HTTP, null, "网关 \"502\"\nA\\B", 100, null))
                .isEqualTo(bytes("{\"query\":\"网关 \\\"502\\\"\\nA\\\\B\",\"topK\":10}"));
        assertThat(ConnectorFormat.request(HTTP, null, "x".repeat(256), 3, null))
                .isEqualTo(bytes("{\"query\":\"" + "x".repeat(256) + "\",\"topK\":3}"));
        assertThat(ConnectorFormat.request(DIFY, null, "x".repeat(250), 9, null))
                .isEqualTo(bytes("{\"query\":\"" + "x".repeat(250) + "\"}"));
        rejected("EXTERNAL_QUERY_TOO_LONG", () -> ConnectorFormat.request(DIFY, null, "x".repeat(251), 1, null));
        rejected("EXTERNAL_QUERY_TOO_LONG", () -> ConnectorFormat.request(HTTP, null, "x".repeat(257), 1, null));
        rejected("EXTERNAL_INVALID_QUERY", () -> ConnectorFormat.request(HTTP, null, "\ud800", 1, null));
        rejected("EXTERNAL_INVALID_QUERY", () -> ConnectorFormat.request(HTTP, null, " ", 1, null));
        rejected("EXTERNAL_INVALID_LIMIT", () -> ConnectorFormat.request(HTTP, null, "q", 0, null));
        rejected("EXTERNAL_INVALID_CURSOR", () -> ConnectorFormat.request(DIFY, null, "q", 1, "next"));
        rejected("EXTERNAL_INVALID_CURSOR", () -> ConnectorFormat.request(HTTP, null, "q", 1, "https://other/"));
        rejected("EXTERNAL_INVALID_MAPPING", () -> ConnectorFormat.validate(DIFY, mapped()));
    }

    @Test
    void nestedPathsAndConstantsRoundTripOpaqueHttpPaginationWithoutReinterpretingStrings() {
        var mapping = mapped();
        byte[] response = bytes("""
                {"pages":[{"hits":[{"fields":{"key":42,"rev":8,"labels":["Runbook"],"body":"检查上游"},
                                    "rank":0.98,"full":true}]}],"paging":{"next":"page+2="}}
                """);
        var page = ConnectorFormat.parse(HTTP, mapping, response, 3);
        assertThat(page.items()).containsExactly(new Hit("42", "8", "Runbook", "检查上游", 0.98, true));
        assertThat(page.nextCursor()).isEqualTo("page+2=");
        assertThat(page.truncated()).isFalse();
        assertThat(ConnectorFormat.request(HTTP, mapping, "gateway", 3, page.nextCursor())).isEqualTo(bytes(
                "{\"input\":{\"text\":\"gateway\",\"limit\":3,\"after\":\"page+2=\"},"
                        + "\"filters\":{\"collection\":\"ops-handbook\",\"edition\":\"42\"}}"));
        assertThat(ConnectorFormat.parse(HTTP, null, bytes("{\"items\":[]}"), 10))
                .isEqualTo(new ConnectorFormat.Page(List.of(), null, false));
    }

    @Test
    void mappingRejectsExpressionsConflictsReservedKeysAndCredentialOrUrlConstants() {
        for (String path : List.of("$.items", "payload.*", "nested..field", "hits[0:1]", "hits[-1]", "hits[100]",
                "hits[01]", "hits[?(@.visible)]", "get()", "__proto__.items", "a.constructor",
                "x.".repeat(8) + "y", "x".repeat(49))) {
            var bad = new Mapping(null, null, null, path, null, null, null, null, null, null, null, null);
            rejected("EXTERNAL_INVALID_MAPPING", () -> ConnectorFormat.validate(HTTP, bad));
        }
        for (String path : List.of("topK", "cursor", "cursor.child", "input[0]", "input.${query}")) {
            var bad = new Mapping(path, null, null, null, null, null, null, null, null, null, null, null);
            rejected("EXTERNAL_INVALID_MAPPING", () -> ConnectorFormat.request(HTTP, bad, "q", 1, null));
        }
        for (var constants : List.of(Map.of("query", "rewrite"), Map.of("cursor.child", "rewrite"),
                Map.of("a", "one", "a.b", "two"), Map.of("headers.api_key", "hidden"),
                Map.of("auth", "hidden"), Map.of("filter", "Bearer hidden"), Map.of("filter", "sk-hidden"),
                Map.of("filter", "https://unsafe.example"), Map.of("filter", "${query}"))) {
            var bad = new Mapping(null, null, null, null, null, null, null, null, null, null, null, constants);
            rejected("EXTERNAL_INVALID_MAPPING", () -> ConnectorFormat.validate(HTTP, bad));
        }
        var constants = new LinkedHashMap<>(Map.of("filter", "public"));
        var frozen = new Mapping(null, null, null, null, null, null, null, null, null, null, null, constants);
        constants.put("filter", "changed");
        assertThat(frozen.constants()).containsEntry("filter", "public");
    }

    @Test
    void difyInternalAndExternalRecordsProjectOnlyTheDeclaredExcerptFields() {
        var page = ConnectorFormat.parse(DIFY, null, bytes("""
                {"records":[
                   {"segment":{"document":{"name":"Manual"},"id":"seg-7","content":"Internal"},"score":0.9},
                   {"title":"External","content":"From provider","metadata":{"id":"ext1","revision":"r2",
                       "url":"https://do-not-follow.example","private":"hidden"},"complete":true},
                   {"title":"Anonymous","content":"No stable identifier","score":0.99}
                ]}
                """), 10);
        assertThat(page.items()).containsExactly(
                new Hit("seg-7", null, "Manual", "Internal", 0.9, false),
                new Hit("ext1", "r2", "External", "From provider", null, false),
                new Hit(null, null, "Anonymous", "No stable identifier", 0.99, false));
        assertThat(page.nextCursor()).isNull();
        assertThat(page.truncated()).isFalse();
        assertThat(page.toString()).doesNotContain("Internal", "From provider");
        rejected("EXTERNAL_INVALID_RESPONSE", () -> ConnectorFormat.parse(DIFY, null,
                bytes("{\"records\":[{\"segment\":{},\"content\":\"ambiguous\"}]}"), 3));
    }

    @Test
    void localLimitAppliesEvenWhenProviderIgnoresTopKAndPartialTextIsNeverCalledComplete() {
        String rows = IntStream.range(0, 12).mapToObj(i -> "{\"id\":" + i + ",\"content\":\"body\"}")
                .collect(Collectors.joining(",", "{\"items\":[", "]}"));
        var ordered = ConnectorFormat.parse(HTTP, null, bytes(rows), 100);
        assertThat(ordered.items()).hasSize(10).extracting(Hit::id)
                .containsExactly("0", "1", "2", "3", "4", "5", "6", "7", "8", "9");
        assertThat(ordered.truncated()).isTrue();
        var ranked = ConnectorFormat.parse(HTTP, null, bytes("""
                {"items":[{"content":"last","score":0.1},
                          {"title":"Top","content":"See https://untrusted.example/x","complete":true,"score":0.9},
                          {"title":"Equal","content":"excerpt","score":0.9}]}
                """), 2);
        assertThat(ranked.items()).extracting(Hit::title).containsExactly("Top", "Equal");
        assertThat(ranked.items()).noneMatch(Hit::complete);
        assertThat(ranked.items().get(0).content()).isEqualTo("See [link]");
        assertThat(ranked.truncated()).isTrue();
    }

    @Test
    void rejectsMalformedJsonAmbiguousFieldsAndExcessiveBodiesWithoutEchoingPayloads() {
        for (String response : List.of("", "null", "[]", "{}", "{\"items\":null}", "{\"items\":{}}",
                "{\"items\":[]} {}", "{\"items\":[],\"items\":[]}", "{\"items\":[false]}",
                "{\"items\":[{\"content\":\"hidden\",\"content\":\"replacement\"}]}",
                "{\"items\":[{\"content\":\"ok\"},{}]}", "{\"items\":[{\"content\":42}]}",
                "{\"items\":[{\"content\":\"hidden\",\"complete\":\"true\"}]}",
                "{\"items\":[{\"content\":\"hidden\",\"score\":\"1.0\"}]}",
                "{\"items\":[{\"content\":\"hidden\",\"score\":1e10000}]}",
                "{\"items\":[{\"content\":\"\\uD800\"}]}",
                "{\"items\":[{\"content\":\"" + "x".repeat(16_001) + "\"}]}",
                "{\"items\":[],\"nextCursor\":\"https://untrusted.example\"}",
                "{\"items\":[],\"extra\":" + "[".repeat(18) + "0" + "]".repeat(18) + "}")) {
            rejected("EXTERNAL_INVALID_RESPONSE", () -> ConnectorFormat.parse(HTTP, null, bytes(response), 1));
        }
        rejected("EXTERNAL_INVALID_RESPONSE", () -> ConnectorFormat.parse(HTTP, null, new byte[]{(byte) 0xc3, 40}, 5));
        rejected("EXTERNAL_INVALID_RESPONSE", () -> ConnectorFormat.parse(HTTP, null,
                "{\"items\":[]}".getBytes(StandardCharsets.UTF_16), 5));
        rejected("EXTERNAL_RESPONSE_TOO_LARGE", () -> ConnectorFormat.parse(HTTP, null, new byte[524_289], 5));
    }

    private static Mapping mapped() {
        return new Mapping("input.text", "input.limit", "input.after", "pages[0].hits", "fields.key",
                "fields.rev", "fields.labels[0]", "fields.body", "rank", "full", "paging.next",
                Map.of("filters.edition", "42", "filters.collection", "ops-handbook"));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void rejected(String message, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOf(BusinessException.class).hasMessage(message).hasNoCause();
    }
}
