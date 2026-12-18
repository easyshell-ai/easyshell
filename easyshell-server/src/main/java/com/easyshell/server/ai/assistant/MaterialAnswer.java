package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.orchestrator.OrchestratorRequest;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

/** Per-run publication proof. Keep only opaque references, never provider text or a replayable query. */
public final class MaterialAnswer {
    private final Set<String> references = ConcurrentHashMap.newKeySet();
    private String selectedBlock;
    private String fallback = "unavailable";
    private volatile boolean presented;

    void selectBlock(String ref) {
        selectedBlock = ref;
    }

    void bindExternal(Map<String, Object> result, String connectorId) {
        if ("EXTERNAL_UNSAFE_QUERY".equals(result.get("reason"))) fallback = "unsafe";
        else if ("NO_MATCH".equals(result.get("status")) && "COMPLETE".equals(result.get("coverage"))
                && result.get("reason") == null) fallback = "empty";
        else fallback = "unavailable";
        if ("HIT".equals(result.get("status")) && result.get("items") instanceof List<?> items) {
            for (var item : items) {
                if (item instanceof Map<?, ?> hit && connectorId.equals(hit.get("connectorId"))
                        && hit.get("blockRef") instanceof String ref && ref.startsWith("external:")) references.add(ref);
            }
        }
    }

    boolean hasExternalRef(String ref) {
        return references.contains(ref);
    }

    boolean hasExternalHits() {
        return !references.isEmpty();
    }

    void presented(List<String> refs) {
        if (!presented && (selectedBlock != null ? refs.contains(selectedBlock)
                : refs.stream().anyMatch(references::contains))) presented = true;
    }

    String failure(OrchestratorRequest request, TurnKnowledge knowledge) {
        if (references.isEmpty() && selectedBlock == null) return fallback;
        if (!request.isRetrievalOnly() || !request.isEnableTools() || !request.isSiteInteractive()
                || request.getResume() != null || !presented) {
            return "unavailable";
        }
        try {
            if (selectedBlock != null && !knowledge.permitsReuse(request, selectedBlock)) return "unavailable";
            for (String ref : references) {
                if (!knowledge.permitsReuse(request, ref)) return "unavailable";
            }
            return null;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException unavailable) {
            return "unavailable";
        }
    }
}
