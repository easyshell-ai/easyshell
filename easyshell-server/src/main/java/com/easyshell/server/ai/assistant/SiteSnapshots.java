package com.easyshell.server.ai.assistant;

import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** One run's original read criteria and fingerprints. Never reconstruct a query from provider text. */
final class SiteSnapshots {
    private static final int MAX_READS = 32;
    private static final ObjectMapper JSON = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final TypeReference<Map<String, Object>> FIELDS = new TypeReference<>() {};

    sealed interface Lookup {
        Map<String, Object> read(SiteRecords site, long actor);
    }

    record Search(Map<String, Object> criteria, String zone, Instant anchor) implements Lookup {
        Search {
            criteria = Map.copyOf(criteria);
        }

        @Override public Map<String, Object> read(SiteRecords site, long actor) {
            return site.searchForTurn(actor, criteria, zone, anchor);
        }
    }

    record Detail(String ref) implements Lookup {
        @Override public Map<String, Object> read(SiteRecords site, long actor) {
            return site.read(actor, ref);
        }
    }

    private final Map<Lookup, String> reads = new LinkedHashMap<>();
    private final Set<String> views = new HashSet<>();
    private Long actor;
    private boolean revoked;

    synchronized boolean hasReads() {
        return revoked || !reads.isEmpty();
    }

    synchronized void remember(long user, Lookup lookup, Map<String, Object> result) {
        if (revoked || !result.containsKey("domain")) return;
        if (actor == null) actor = user;
        if (actor != user || reads.size() >= MAX_READS && !reads.containsKey(lookup)) {
            revoked = true;
            return;
        }
        String full = fingerprint(result);
        String prior = reads.putIfAbsent(lookup, full);
        if (prior != null && !prior.equals(full)) {
            revoked = true;
            return;
        }
        views.add(full);
        views.add(fingerprint(AssistantTools.compact(result)));
    }

    synchronized boolean recognizes(JsonNode data) {
        return !revoked && views.contains(fingerprint(data));
    }

    synchronized boolean current(SiteRecords site, OrchestratorRequest request) {
        if (revoked) return false;
        if (reads.isEmpty()) return true;
        if (!request.isEnableTools() || !request.isSiteInteractive() || !actor.equals(request.getUserId())) return false;
        try {
            for (var entry : reads.entrySet()) {
                if (request.getRun().isCancelled()) throw new CancellationException();
                var fresh = entry.getKey().read(site, actor);
                if (fresh == null || !entry.getValue().equals(fingerprint(fresh))) {
                    revoked = true;
                    return false;
                }
            }
            return true;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException unavailable) {
            revoked = true;
            return false;
        }
    }

    private static String fingerprint(Object data) {
        var fields = JSON.convertValue(data, FIELDS);
        fields.remove("asOf");
        fields.remove("queryRef");
        // Re-reading a page rotates opaque handles. The existence of a following page is still evidence.
        for (String key : new String[]{"nextCursor", "nextRef"}) {
            if (fields.remove(key) != null) fields.put(key, true);
        }
        try {
            var bytes = JSON.writeValueAsBytes(fields);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Cannot fingerprint a site projection", impossible);
        }
    }
}
