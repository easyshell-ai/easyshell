package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

/** One source-selection boundary for human chat, previews of retrieval and block reads. */
@Service
@Slf4j
public class KnowledgeSearchService {
    private static final String EXTERNAL = "external";
    private final LocalKnowledge local;
    private final LiteUserAccess users;
    private final Map<String, KnowledgeSource> sources = new LinkedHashMap<>();

    public KnowledgeSearchService(JdbcTemplate jdbc, List<KnowledgeSource> sources) {
        this(jdbc, sources, null);
    }

    @Autowired
    public KnowledgeSearchService(JdbcTemplate jdbc, List<KnowledgeSource> sources, LiteUserAccess users) {
        this.local = new LocalKnowledge(jdbc);
        this.users = users;
        for (var source : sources) {
            String kind = source.kind();
            if (kind == null || !kind.matches("[a-z][a-z0-9_-]*") || LocalKnowledge.KIND.equals(kind)
                    || this.sources.putIfAbsent(kind, source) != null) {
                throw new IllegalArgumentException("Invalid or duplicate knowledge source namespace");
            }
        }
    }

    public Map<String, Object> retrieve(Long actor, String query, String baseId, int limit, String connectorId) {
        return retrieve(actor, query, baseId, limit, connectorId, false);
    }

    /** Legacy and noninteractive tools have no authority to include lessons or make outbound requests. */
    public Map<String, Object> retrieveLocal(Long actor, String query, String baseId, int limit) {
        return retrieve(actor, query, baseId, limit, null, true);
    }

    private Map<String, Object> retrieve(Long actor, String query, String baseId, int requested, String connectorId,
                                         boolean localOnly) {
        long start = System.nanoTime();
        checkScope(actor, baseId, connectorId);
        if (query == null || query.isBlank()) throw new BusinessException(400, "KNOWLEDGE_QUERY_REQUIRED");
        String text = query.strip();
        if (text.length() > KnowledgeBaseService.MAX_QUERY_LENGTH) {
            throw new BusinessException(400, "KNOWLEDGE_QUERY_TOO_LONG");
        }
        int limit = Math.min(requested <= 0 ? 5 : requested, 10);
        var results = new ArrayList<SourceResult>();
        if (!localOnly && baseId == null) {
            sources.forEach((kind, source) -> {
                if (EXTERNAL.equals(kind) != (connectorId != null)) return;
                results.add(search(kind, () -> {
                    var hits = source.search(actor, text, limit, connectorId).stream().limit(limit).toList();
                    for (var item : hits) checkReference(kind, item);
                    return new LocalKnowledge.Results(hits, false);
                }));
            });
        }
        if (connectorId == null) {
            results.add(search(LocalKnowledge.KIND, () -> local.search(text, baseId, limit)));
        } else if (results.isEmpty()) {
            results.add(new SourceResult(EXTERNAL, List.of(), true, 0, "SOURCE_UNAVAILABLE"));
        }
        var items = merge(results, text, limit);
        boolean partial = results.stream().anyMatch(SourceResult::partial);
        String coverage = !partial ? "COMPLETE" : results.stream().allMatch(r -> r.reason() != null)
                ? "UNAVAILABLE" : "PARTIAL";
        return Map.of("items", items, "status", status(items, partial), "coverage", coverage,
                "sources", results.stream().map(SourceResult::summary).toList(), "elapsedMs", elapsed(start));
    }

    private record SourceResult(String kind, List<Map<String, Object>> items, boolean partial,
                                long elapsedMs, String reason) {
        Map<String, Object> summary() {
            var result = new LinkedHashMap<String, Object>();
            result.put("source", kind);
            result.put("status", status(items, partial));
            result.put("coverage", reason != null ? "UNAVAILABLE" : partial ? "PARTIAL" : "COMPLETE");
            result.put("elapsedMs", elapsedMs);
            if (reason != null) result.put("reason", reason);
            return result;
        }
    }

    private static String status(List<?> items, boolean partial) {
        return !items.isEmpty() ? "HIT" : partial ? "UNAVAILABLE" : "NO_MATCH";
    }

    private static SourceResult search(String kind, Supplier<LocalKnowledge.Results> query) {
        long start = System.nanoTime();
        try {
            var result = query.get();
            return new SourceResult(kind, result.items(), result.partial(), elapsed(start), null);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException failure) {
            return new SourceResult(kind, List.of(), true, elapsed(start), reason(kind, failure));
        }
    }

    private static List<Map<String, Object>> merge(List<SourceResult> results, String query, int limit) {
        // Only ranks, never provider-specific scores, are comparable across the source lists.
        var items = new LinkedHashMap<String, Map<String, Object>>();
        var weights = new HashMap<String, Double>();
        String lower = query.toLowerCase(Locale.ROOT);
        boolean manual = lower.contains("官方手册") || lower.contains("official guide");
        boolean repair = lower.contains("上次修复") || lower.contains("last repair");
        for (var result : results) {
            int rank = 0;
            for (var item : result.items()) {
                String ref = (String) item.get("blockRef");
                items.putIfAbsent(ref, item);
                boolean preferred = manual && "SYSTEM".equals(item.get("source"))
                        || repair && "experience".equals(result.kind());
                weights.merge(ref, (preferred ? 1.25 : 1.0) / (60 + ++rank), Double::sum);
            }
        }
        return items.keySet().stream().sorted(Comparator.<String>comparingDouble(weights::get).reversed()
                        .thenComparing(ref -> !ref.startsWith("local:")))
                .limit(limit).map(items::get).toList();
    }

    public Map<String, Object> read(Long actor, String blockRef, String baseId, String direction, String cursor,
                                    String connectorId) {
        long start = System.nanoTime();
        checkScope(actor, baseId, connectorId);
        if (blockRef == null || blockRef.length() > 1024 || blockRef.indexOf(':') <= 0) {
            throw new BusinessException(400, "KNOWLEDGE_INVALID_BLOCK");
        }
        String kind = blockRef.substring(0, blockRef.indexOf(':'));
        if (baseId != null && !LocalKnowledge.KIND.equals(kind) || EXTERNAL.equals(kind) != (connectorId != null)) {
            throw new BusinessException(403, "KNOWLEDGE_SELECTION_MISMATCH");
        }
        String move = direction == null ? "CURRENT" : direction;
        if (!Set.of("CURRENT", "PREVIOUS", "NEXT").contains(move)
                || cursor != null && (!move.equals("CURRENT") || cursor.length() > 1024)) {
            throw new BusinessException(400, "KNOWLEDGE_INVALID_CURSOR");
        }
        try {
            Map<String, Object> data;
            if (LocalKnowledge.KIND.equals(kind)) {
                data = local.read(blockRef, baseId, move, cursor);
            } else {
                var source = sources.get(kind);
                if (source == null) throw new BusinessException(404, "KNOWLEDGE_SOURCE_NOT_FOUND");
                data = source.read(actor, blockRef, move, cursor, connectorId);
            }
            if (!"UNAVAILABLE".equals(data.get("status"))) {
                checkReference(kind, data);
                if ("CURRENT".equals(move) && !blockRef.equals(data.get("blockRef"))) {
                    throw new BusinessException(410, "KNOWLEDGE_VERSION_UNAVAILABLE");
                }
            }
            var result = new LinkedHashMap<>(data);
            result.putIfAbsent("status", "HIT");
            result.putIfAbsent("coverage", "UNAVAILABLE".equals(result.get("status")) ? "UNAVAILABLE" : "COMPLETE");
            result.put("elapsedMs", elapsed(start));
            return result;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException failure) {
            if (failure instanceof BusinessException ex && ex.getCode() <= 403) throw ex;
            return Map.of("status", "UNAVAILABLE", "coverage", "UNAVAILABLE", "reason", reason(kind, failure),
                    "elapsedMs", elapsed(start));
        }
    }

    public boolean permitsReuse(Long actor, String ref, String baseId, String connectorId) {
        checkScope(actor, baseId, connectorId);
        if (ref == null || ref.length() > 1024 || ref.indexOf(':') < 1) return false;
        String kind = ref.substring(0, ref.indexOf(':'));
        if (EXTERNAL.equals(kind) != (connectorId != null)) return false;
        if (LocalKnowledge.KIND.equals(kind)) {
            return ref.equals(local.read(ref, baseId, "CURRENT", null).get("blockRef"));
        }
        var source = sources.get(kind);
        return baseId == null && source != null && source.permitsReuse(actor, ref, connectorId);
    }

    private void checkScope(Long actor, String baseId, String connectorId) {
        if (actor == null || actor <= 0) throw new BusinessException(401, "User authentication required");
        if (users != null) users.requireActive(actor);
        if (baseId != null && (baseId.isBlank() || baseId.length() > 64 || connectorId != null)
                || connectorId != null && (connectorId.isBlank() || connectorId.length() > 128)) {
            throw new BusinessException(400, "INVALID_KNOWLEDGE_SOURCE");
        }
    }

    private static void checkReference(String kind, Map<String, Object> item) {
        if (!(item.get("blockRef") instanceof String ref) || !ref.startsWith(kind + ":") || ref.length() > 1024) {
            throw new BusinessException(502, "INVALID_KNOWLEDGE_REFERENCE");
        }
    }

    private static String reason(String kind, RuntimeException failure) {
        if (failure instanceof BusinessException ex) {
            String code = ex.getErrorCode() == null ? ex.getMessage() : ex.getErrorCode();
            if (code != null && code.matches("[A-Z][A-Z_0-9]{1,63}")) return code;
            if (ex.getCode() == 404 || ex.getCode() == 410) return "REFERENCE_UNAVAILABLE";
        }
        log.warn("Knowledge source {} unavailable: {}", kind, failure.getClass().getSimpleName());
        return "SOURCE_UNAVAILABLE";
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000L;
    }
}
