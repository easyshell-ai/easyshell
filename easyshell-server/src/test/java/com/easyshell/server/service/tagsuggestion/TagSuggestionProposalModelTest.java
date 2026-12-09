package com.easyshell.server.service.tagsuggestion;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal.Evidence;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal.Kind;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TagSuggestionProposalModelTest {
    private static final Evidence PROOF = new Evidence(Kind.NAME_CLUE, "hostname", "db", "HOSTNAME", null);
    private static final Map<String, Map<String, Evidence>> SCOPE = Map.of("h1", Map.of("h1-e1", PROOF));
    private final TagSuggestionProposalModel model = new TagSuggestionProposalModel(null, null, new ObjectMapper());

    @ParameterizedTest
    @ValueSource(strings = {
            "not JSON",
            "{\"candidates\":[]} {}",
            "{\"candidates\":[],\"candidates\":[]}",
            "{\"candidates\":[],\"other\":true}",
            "{\"candidates\":[{\"name\":25,\"hosts\":[]}]}",
            "{\"candidates\":[{\"name\":\"DB\",\"hosts\":[{\"hostRef\":\"h1\"}]}]}",
            "{\"candidates\":[{\"name\":\"DB\",\"hosts\":[{\"hostRef\":\"h1\",\"evidenceRefs\":[]}]}]}",
            "{\"candidates\":[{\"name\":\"DB\",\"hosts\":[{\"hostRef\":\"h2\",\"evidenceRefs\":[\"h1-e1\"]}]}]}",
            "{\"candidates\":[{\"name\":\"DB\",\"hosts\":[{\"hostRef\":\"h1\",\"evidenceRefs\":[\"h1-e9\"]}]}]}",
            "{\"candidates\":[{\"name\":\"DB\",\"hosts\":[{\"hostRef\":\"h1\",\"evidenceRefs\":[\"h1-e1\",\"h1-e1\"]}]}]}",
            "{\"candidates\":[{\"name\":\"DB\",\"hosts\":[{\"hostRef\":\"h1\",\"evidenceRefs\":[1]}]}]}",
            "{\"candidates\":[{\"name\":\"DB\",\"hosts\":[{\"hostRef\":\"h1\",\"evidenceRefs\":[\"h1-e1\"],\"value\":\"invented\"}]}]}"
    })
    void rejectsInvalidOrUnscopedContent(String raw) {
        assertInvalid(response(new AssistantMessage(raw)));
    }

    @Test
    void rejectsToolsAndOversizedText() {
        var output = AssistantMessage.builder().content("{\"candidates\":[]}").toolCalls(List.of(
                new AssistantMessage.ToolCall("test-id", "function", "unexpected", "{}"))).build();
        assertInvalid(response(output));
        assertInvalid(response(new AssistantMessage("{\"candidates\":[]}" + " ".repeat(32_768))));
    }

    @Test
    void referencesResolveToTheSameServerEvidenceObject() {
        var parsed = model.parse(response(new AssistantMessage("""
                {"candidates":[{"name":"数据库","hosts":[{"hostRef":"h1","evidenceRefs":["h1-e1"]}]}]}""")), SCOPE);
        assertThat(parsed).hasSize(1);
        assertThat(parsed.get(0).name()).isEqualTo("数据库");
        assertThat(parsed.get(0).hosts().get(0).evidence().get(0)).isSameAs(PROOF);
    }

    @Test
    void allowsExactlyEightCandidatesAndRejectsNine() {
        var candidates = IntStream.rangeClosed(1, 9).mapToObj(index -> """
                {"name":"Database %d","hosts":[{"hostRef":"h1","evidenceRefs":["h1-e1"]}]}""".formatted(index))
                .toList();
        String eight = candidates.subList(0, 8).stream().collect(Collectors.joining(",", "{\"candidates\":[", "]}"));
        assertThat(model.parse(response(new AssistantMessage(eight)), SCOPE)).hasSize(8);
        assertInvalid(response(new AssistantMessage("{\"candidates\":[" + String.join(",", candidates) + "]}")));
    }

    @Test
    void countsRepeatedHostsInDifferentCandidatesAgainstTheConfirmationLimit() throws Exception {
        var json = new ObjectMapper();
        var scope = IntStream.rangeClosed(1, 20).boxed().collect(Collectors.toMap(
                index -> "h" + index, index -> Map.of("e" + index, PROOF)));
        var hosts = IntStream.rangeClosed(1, 20).mapToObj(index ->
                Map.of("hostRef", "h" + index, "evidenceRefs", List.of("e" + index))).toList();
        var candidates = new java.util.ArrayList<Map<String, Object>>();
        for (int index = 1; index <= 4; index++) {
            candidates.add(Map.of("name", "Database " + index, "hosts", hosts));
        }
        var exact = response(new AssistantMessage(json.writeValueAsString(Map.of("candidates", candidates))));
        assertThat(model.parse(exact, scope)).extracting(candidate -> candidate.hosts().size()).containsExactly(20, 20, 20, 20);

        candidates.add(Map.of("name", "Database overflow", "hosts", hosts.subList(0, 1)));
        var above = response(new AssistantMessage(json.writeValueAsString(Map.of("candidates", candidates))));
        assertThatThrownBy(() -> model.parse(above, scope))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("TAG_SUGGESTIONS_INVALID_RESPONSE"));
    }

    private void assertInvalid(ChatResponse response) {
        assertThatThrownBy(() -> model.parse(response, SCOPE))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(502);
                    assertThat(error.getErrorCode()).isEqualTo("TAG_SUGGESTIONS_INVALID_RESPONSE");
                });
    }

    private static ChatResponse response(AssistantMessage output) {
        return new ChatResponse(List.of(new Generation(output)));
    }
}
