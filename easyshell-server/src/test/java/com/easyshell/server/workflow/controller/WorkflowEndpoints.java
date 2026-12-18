package com.easyshell.server.workflow.controller;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

/** Shared REST contract for Spring mapping checks and controller access tests. */
public final class WorkflowEndpoints {
    private static final String PREFIX = "/api/v1/workflow";
    private static final String AUTH = "isAuthenticated()";
    private static final String NO_ANNOTATION = "";
    private static final Map<String, String> EXPECTED = Map.ofEntries(
            entry("GET /page", NO_ANNOTATION),
            entry("POST /", AUTH),
            entry("GET /{id}", NO_ANNOTATION),
            entry("PUT /{id}", AUTH),
            entry("DELETE /{id}", AUTH),
            entry("GET /{id}/versions", NO_ANNOTATION),
            entry("GET /{id}/versions/{versionId}", NO_ANNOTATION),
            entry("PUT /{id}/versions/draft", AUTH),
            entry("POST /{id}/validate", AUTH),
            entry("POST /{id}/publish", AUTH),
            entry("POST /{id}/runs", AUTH),
            entry("POST /{id}/nodes/code/test", AUTH),
            entry("GET /runs", NO_ANNOTATION),
            entry("GET /runs/{runId}", NO_ANNOTATION),
            entry("POST /runs/{runId}/cancel", AUTH),
            entry("POST /runs/{runId}/nodes/{nodeKey}/test-run", AUTH),
            entry("GET /approvals", AUTH),
            entry("GET /approvals/pending", AUTH),
            entry("POST /approvals/{approvalId}/decision", AUTH));

    private WorkflowEndpoints() {}

    static Stream<String> withPathVariables() {
        return EXPECTED.keySet().stream().filter(path -> path.contains("{")).sorted();
    }

    public static void verify(RequestMappingHandlerMapping mappings) {
        var actual = new LinkedHashMap<String, String>();
        mappings.getHandlerMethods().forEach((info, handler) -> {
            for (String path : info.getPatternValues()) {
                if (!path.equals(PREFIX) && !path.startsWith(PREFIX + "/")) continue;
                String relative = path.equals(PREFIX) ? "/" : path.substring(PREFIX.length());
                var methods = info.getMethodsCondition().getMethods();
                assertThat(methods).as("HTTP methods for %s", path).isNotEmpty();
                var auth = handler.getMethodAnnotation(PreAuthorize.class);
                if (auth != null) assertThat(auth.value()).as("Authorization for %s", path).isNotBlank();
                for (var method : methods) {
                    String key = method + " " + relative;
                    assertThat(actual).doesNotContainKey(key);
                    actual.put(key, auth == null ? NO_ANNOTATION : auth.value());
                }
            }
        });
        assertThat(actual).containsExactlyInAnyOrderEntriesOf(EXPECTED);
    }
}
