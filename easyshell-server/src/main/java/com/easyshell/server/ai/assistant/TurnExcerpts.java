package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.common.exception.BusinessException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

/** One server-selected lookup, before inference. Tool calls can only inspect that turn's cached hits. */
final class TurnExcerpts {
    private final Map<String, Object> result;
    private final Map<String, String> selections = new LinkedHashMap<>();

    private TurnExcerpts(Map<String, Object> result) {
        this.result = result;
        for (var value : list(result, "items")) {
            if (value instanceof Map<?, ?> hit && hit.get("blockRef") instanceof String ref
                    && ref.startsWith("external:") && hit.get("connectorId") instanceof String selection) {
                selections.put(ref, selection);
            }
        }
    }

    static TurnExcerpts prepare(TurnKnowledge knowledge, OrchestratorRequest request, boolean eligible) {
        if (!eligible) return new TurnExcerpts(Map.of());
        TurnExcerpts excerpts;
        try {
            excerpts = new TurnExcerpts(knowledge.external().lookup(request));
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException failure) {
            String code = failure instanceof BusinessException ex ? ex.getMessage() : null;
            excerpts = new TurnExcerpts(unavailable(code != null && code.matches("EXTERNAL_[A-Z_0-9]{1,54}")
                    ? code : "EXTERNAL_UNAVAILABLE"));
        }
        var result = excerpts.result;
        request.getRun().materialAnswer().bindExternal(excerpts.selections.keySet(), result.get("status"),
                result.get("coverage"), result.get("reason"));
        return excerpts;
    }

    private static Map<String, Object> unavailable(String reason) {
        return Map.of("coverage", "UNAVAILABLE", "status", "UNAVAILABLE", "reason", reason, "items", List.of(),
                "sources", List.of(Map.of("source", "external", "status", "UNAVAILABLE", "reason", reason)));
    }

    String selection(String ref) {
        String selection = selections.get(ref);
        if (selection == null) throw new BusinessException(403, "KNOWLEDGE_SELECTION_MISMATCH");
        return selection;
    }

    Map<String, Object> combine(Map<String, Object> local, int limit, TurnKnowledge knowledge, OrchestratorRequest request) {
        if (result.isEmpty()) return local != null ? local : unavailable("EXTERNAL_UNAVAILABLE");
        var remote = current(knowledge, request);
        var external = list(remote, "items");
        if (local == null) {
            var limited = new LinkedHashMap<>(remote);
            limited.put("items", external.stream().limit(limit).toList());
            return limited;
        }
        // Alternate within-source ranks. Scores from distinct providers are not comparable.
        var items = new ArrayList<Object>();
        var original = list(local, "items");
        for (int i = 0; items.size() < limit && i < Math.max(original.size(), external.size()); i++) {
            if (i < original.size()) items.add(original.get(i));
            if (items.size() < limit && i < external.size()) items.add(external.get(i));
        }
        var sources = new ArrayList<Object>(list(local, "sources"));
        sources.addAll(list(remote, "sources"));
        boolean complete = "COMPLETE".equals(local.get("coverage")) && "COMPLETE".equals(remote.get("coverage"));
        boolean unavailable = "UNAVAILABLE".equals(local.get("coverage")) && "UNAVAILABLE".equals(remote.get("coverage"));
        var mixed = new LinkedHashMap<>(local);
        mixed.put("items", items);
        mixed.put("sources", sources);
        mixed.put("coverage", unavailable ? "UNAVAILABLE" : complete ? "COMPLETE" : "PARTIAL");
        mixed.put("status", !items.isEmpty() ? "HIT" : complete ? "NO_MATCH" : "UNAVAILABLE");
        if (remote.get("reason") instanceof String reason) mixed.put("reason", reason);
        return mixed;
    }

    private Map<String, Object> current(TurnKnowledge knowledge, OrchestratorRequest request) {
        for (Object item : list(result, "items")) {
            if (!(item instanceof Map<?, ?> hit) || !(hit.get("blockRef") instanceof String ref)
                    || !selections.containsKey(ref) || !knowledge.permitsReuse(request, ref)) {
                return unavailable("EXTERNAL_VERSION_UNAVAILABLE");
            }
        }
        return result;
    }

    private static List<?> list(Map<String, Object> data, String key) {
        return data.get(key) instanceof List<?> rows ? rows : List.of();
    }
}
