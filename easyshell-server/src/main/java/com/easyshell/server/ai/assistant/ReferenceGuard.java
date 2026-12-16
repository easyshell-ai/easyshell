package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

/** One inference only. Validate the newest references first, with no network access or cross-step cache. */
final class ReferenceGuard {
    private static final String REMOVED = "{\"status\":\"MATERIAL_UNAVAILABLE\",\"coverage\":\"UNAVAILABLE\"}";
    private final Map<String, Boolean> checked = new HashMap<>();
    private final ObjectMapper json;
    private final SiteRecords site;
    private final TurnKnowledge knowledge;
    private JsonNode notebook;
    private final OrchestratorRequest request;
    private boolean siteVerified;

    ReferenceGuard(ObjectMapper json, SiteRecords site, TurnKnowledge knowledge, OrchestratorRequest request) {
        this.json = json;
        this.site = site;
        this.knowledge = knowledge;
        this.request = request;
    }

    void revalidate(List<Message> history) {
        siteVerified = request.getRun() != null && request.getRun().reviewFacts().snapshots.current(site, request);
        if (!siteVerified) invalidateSite();
        for (int i = history.size() - 1; i >= 0; i--) {
            var message = history.get(i);
            if (message instanceof ToolResponseMessage tools) {
                // Rebuilding unrelated results from flattened text would discard their provenance.
                var results = tools.getResults();
                var current = results.stream().map(this::verify).toList();
                if (!current.equals(results)) {
                    history.set(i, ToolResponseMessage.builder().results(current).build());
                }
            } else if (message instanceof UserMessage user) {
                Object source = user.getMetadata().get(ContinuationPayload.REFERENCE);
                if ("project notebook".equals(source)) {
                    // Legacy automatic context concatenated unversioned source bodies and project notes.
                    history.set(i, UserMessage.builder().text(REMOVED).metadata(user.getMetadata()).build());
                    continue;
                }
                if (!"site records and knowledge".equals(source)) continue;
                String text = user.getText();
                int start = text.indexOf('\n') + 1;
                if (start == 0 || !valid(text.substring(start), true)) {
                    history.set(i, UserMessage.builder().text(REMOVED).metadata(user.getMetadata()).build());
                }
            }
        }
    }

    private ToolResultPart verify(ToolResultPart response) {
        boolean available = switch (response.name()) {
            case "searchSiteRecords", "readSiteRecord" -> siteResult(response.toToolResponse().responseData());
            case "searchKnowledge", "readKnowledgeBlock" -> valid(response.toToolResponse().responseData(), false);
            case "listProjectKnowledge" -> currentProject(response.toToolResponse().responseData());
            default -> true;
        };
        return available ? response : ToolResultPart.of(new ToolResponse(response.id(), response.name(), REMOVED));
    }

    private boolean siteResult(String text) {
        try {
            if (text != null && text.length() <= 512_000) return siteCurrent(json.readTree(text));
        } catch (JsonProcessingException invalid) {
            // A truncated provider result cannot establish a reference.
        }
        return invalidateSite();
    }

    private boolean siteCurrent(JsonNode data) {
        try {
            if (data == null || !data.isObject()) return invalidateSite();
            if (!data.has("domain")) {
                return data.has("status") && !data.has("ref") && !data.has("items") || invalidateSite();
            }
            return siteVerified && request.getRun().reviewFacts().snapshots.recognizes(data) || invalidateSite();
        } catch (RuntimeException unavailable) {
            return invalidateSite();
        }
    }

    private boolean invalidateSite() {
        if (request.getRun() != null) request.getRun().reviewFacts().invalidateSiteEvidence();
        return false;
    }

    private boolean currentProject(String text) {
        if (!request.isEnableTools() || request.isReviewOnly()
                || request.getConnectorId() != null || request.getSelectedKnowledgeBaseId() != null
                || text == null || text.length() > 512_000) return false;
        try {
            var result = json.readTree(text);
            if (!"OK".equals(result.path("status").textValue()) || !result.path("items").isArray()) return false;
            if (notebook == null) {
                var visible = knowledge.projects().listForSession(request.getSessionId(), request.getUserId());
                notebook = json.readTree(json.writeValueAsString(visible));
            }
            return notebook.equals(result.get("items"));
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (JsonProcessingException | RuntimeException unavailable) {
            return false;
        }
    }

    private boolean valid(String text, boolean prefetch) {
        if (text == null || text.length() > 512_000) return false;
        try {
            var root = json.readTree(text);
            var shown = new ArrayList<String>();
            if (root == null || prefetch && !root.isArray()) return false;
            Iterable<JsonNode> entries = prefetch ? root : List.of(root);
            for (var data : entries) {
                if (prefetch && (data.has("domain") || data.has("ref"))) {
                    if (!siteCurrent(data)) return false;
                    continue;
                }
                if (prefetch && data.path("truncated").asBoolean()) {
                    for (var ref : data.path("refs")) if (!current(ref.textValue())) return false;
                    continue;
                }
                if (!available(data, shown)) return false;
            }
            if (!shown.isEmpty() && request.getRun() != null) request.getRun().materialAnswer().presented(shown);
            return true;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (JsonProcessingException | RuntimeException invalid) {
            return false;
        }
    }

    private boolean available(JsonNode data, List<String> shown) {
        if (data == null || !data.isObject()) return false;
        if (data.has("blockRef")) return block(data, shown);
        if (!data.path("items").isArray()) {
            return data.has("status") && !data.has("content") && !data.has("snippet");
        }
        for (var item : data.path("items")) if (!block(item, shown)) return false;
        return true;
    }

    private boolean block(JsonNode item, List<String> shown) {
        String ref = item.path("blockRef").textValue();
        if (!current(ref)) return false;
        if (!item.path("snippet").asText("").isBlank() || !item.path("content").asText("").isBlank()) shown.add(ref);
        return true;
    }

    private boolean current(String ref) {
        if (ref == null || ref.isBlank() || !request.isEnableTools()) return false;
        if (checked.containsKey(ref)) return checked.get(ref);
        if (checked.size() >= 32) return false;
        if (request.getRun() != null && request.getRun().isCancelled()) throw new CancellationException();
        boolean valid = knowledge.permitsReuse(request, ref);
        checked.put(ref, valid);
        return valid;
    }
}
