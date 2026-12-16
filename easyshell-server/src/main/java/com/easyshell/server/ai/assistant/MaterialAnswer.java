package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.orchestrator.OrchestratorRequest;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** Per-run publication proof. Keep only opaque references, never provider text or a replayable query. */
public final class MaterialAnswer {
    private Set<String> references = Set.of();
    private String selectedBlock;
    private String fallback = "unavailable";
    private volatile boolean presented;

    void selectBlock(String ref) {
        selectedBlock = ref;
    }

    void bindExternal(Set<String> refs, Object status, Object coverage, Object reason) {
        if ("EXTERNAL_UNSAFE_QUERY".equals(reason)) fallback = "unsafe";
        else if ("NO_MATCH".equals(status) && "COMPLETE".equals(coverage) && reason == null) fallback = "empty";
        if ("HIT".equals(status)) references = Set.copyOf(refs);
    }

    boolean hasExternalHits() {
        return !references.isEmpty();
    }

    void presented(List<String> refs) {
        if (!presented && (selectedBlock != null ? refs.contains(selectedBlock)
                : refs.stream().anyMatch(references::contains))) presented = true;
    }

    String failure(OrchestratorRequest request, TurnKnowledge knowledge) {
        if (!hasExternalHits() && selectedBlock == null) return fallback;
        if (!request.isRetrievalOnly() || !request.isEnableTools() || !request.isSiteInteractive()
                || request.getResume() != null || !presented && (request.getConnectorId() != null || selectedBlock != null)) {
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
