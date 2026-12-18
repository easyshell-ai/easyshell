package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorPassiveScope;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.conflict;
import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.digest;
import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.invalid;

/** The owner and exact collection semantics, never the display name or a plan, identify a slot. */
@Service
@RequiredArgsConstructor
@Transactional(isolation = Isolation.READ_COMMITTED)
public class MonitorPassiveSources {
    private final AiOpsStore store;

    public record Input(String targetType, String targetId, String metric, String aggregation,
                        int intervalSeconds, String name) {}
    public record Choice(String id, String name) {}
    public record Targets(List<Choice> agents, List<Choice> clusters) {}
    record Request(Input input, long generation) {}
    record Slot(Long id, boolean created, boolean paused) {}
    enum Lookup { PREVIEW, PINNED, CLAIM }
    private record Source(Input input, String kind, String agent, Long generation, String config, String contract,
                          String fingerprint) {}

    @Transactional(readOnly = true)
    public Targets targets(long actor) {
        active(actor);
        var agents = store.jdbc.query("""
                SELECT a.id,a.hostname,h.agent_id FROM host_identity h JOIN agent a ON a.id=h.agent_id
                WHERE h.active=1 AND h.generation>0 AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING')
                ORDER BY a.hostname,a.id
                """, (rs, n) -> rs.getString(1).equals(rs.getString(3))
                ? new Choice(rs.getString(1), rs.getString(2)) : null);
        var clusters = store.jdbc.query("""
                SELECT c.id,c.name FROM cluster c JOIN cluster_agent m ON m.cluster_id=c.id
                GROUP BY c.id,c.name HAVING COUNT(*) BETWEEN 1 AND ? ORDER BY c.name,c.id
                """, (rs, n) -> new Choice(rs.getString(1), rs.getString(2)), MonitorPassiveScope.MAX_MEMBERS);
        return new Targets(agents.stream().filter(Objects::nonNull).toList(), clusters);
    }

    @Transactional(readOnly = true)
    public Long find(long actor, Input input) {
        Source source = resolve(actor, input, false);
        var slot = slots(actor, List.of(source), Lookup.PREVIEW).get(input.targetId());
        return slot.paused() ? null : slot.id();
    }

    public long create(long actor, Input input) {
        Source source = resolve(actor, input, true);
        return slots(actor, List.of(source), Lookup.CLAIM).get(input.targetId()).id();
    }

    /** Prefer the requested cadence. These hints still have to pass the normal slot and identity checks. */
    List<Request> windowCandidates(long actor, List<Request> requests, Long pinned) {
        if (requests.isEmpty()) return requests;
        var byTarget = new HashMap<String, Request>();
        for (var request : requests) byTarget.put(request.input().targetId(), request);
        var matches = new HashMap<String, Request>();
        var first = requests.get(0).input();
        String kind = "cluster".equals(first.targetType()) ? "CLUSTER" : "HEARTBEAT";
        new NamedParameterJdbcTemplate(store.jdbc).query("""
                SELECT p.id,p.target,p.interval_seconds,s.fingerprint
                FROM monitor_passive_slot s JOIN monitor_probe p ON p.id=s.probe_id AND p.created_by=s.owner_id
                WHERE s.owner_id=:actor AND p.target IN (:targets) AND p.kind=:kind AND p.retired_at IS NULL
                    AND p.interval_seconds<=:maximum AND (p.enabled OR p.interval_seconds=:maximum OR p.id=:pinned)
                ORDER BY p.interval_seconds DESC,p.id
                """, Map.of("actor", actor, "targets", byTarget.keySet(), "kind", kind, "maximum", first.intervalSeconds(),
                "pinned", Objects.requireNonNullElse(pinned, 0L)), rs -> {
            String target = rs.getString("target");
            var request = byTarget.get(target);
            if (request == null || matches.containsKey(target) || pinned != null && pinned != rs.getLong("id")) return;
            var in = request.input();
            var candidate = new Input(in.targetType(), target, in.metric(), in.aggregation(), rs.getInt("interval_seconds"), in.name());
            boolean cluster = "CLUSTER".equals(kind);
            var expected = source(candidate, kind, cluster ? null : target, cluster ? null : request.generation());
            if (expected.fingerprint().equals(rs.getString("fingerprint"))) {
                matches.put(target, new Request(candidate, request.generation()));
            }
        });
        return requests.stream().map(r -> matches.getOrDefault(r.input().targetId(), r)).toList();
    }

    /** The caller supplies only the concrete targets in its current plan/session scope. */
    Map<String, Slot> forPlan(long actor, List<Request> requests, Lookup lookup) {
        if (requests.isEmpty() || lookup == Lookup.PINNED && requests.size() != 1) throw invalid("TARGET");
        if (requests.size() > AiOpsTargets.MAX_HOSTS) throw BusinessException.coded(409, "AI_OPS_TARGET_LIMIT");
        boolean lock = lookup != Lookup.PREVIEW;
        var first = requests.get(0);
        if (requests.size() == 1 && first.generation() == 0) {
            if (!"cluster".equals(first.input().targetType())) throw invalid("TARGET");
            return slots(actor, List.of(resolve(actor, first.input(), lock)), lookup);
        }
        active(actor);
        var expected = new TreeMap<String, Long>();
        for (var request : requests) {
            var input = request.input();
            validate(input);
            if (!"agent".equals(input.targetType()) || !"HOST".equals(input.aggregation())
                    || expected.put(input.targetId(), request.generation()) != null) throw invalid("TARGET");
        }
        // Take the same identity locks as standalone creation before discovering any shared slots.
        if (lock) {
            new NamedParameterJdbcTemplate(store.jdbc).queryForList("""
                    SELECT agent_id FROM host_identity WHERE agent_id IN (:ids) ORDER BY agent_id FOR UPDATE
                    """, Map.of("ids", expected.keySet()), String.class);
        }
        if (!expected.equals(hosts(expected.keySet(), lock))) throw conflict("TARGET_CHANGED");
        var sources = requests.stream()
                .map(r -> source(r.input(), "HEARTBEAT", r.input().targetId(), r.generation())).toList();
        return slots(actor, sources, lookup);
    }

    private long insert(long actor, Source source) {
        Input input = source.input();
        long created = store.insert("""
                INSERT INTO monitor_probe(name,kind,target,target_agent_id,target_generation,config_json,
                    result_contract_json,interval_seconds,timeout_seconds,created_by,next_run_at)
                VALUES(?,?,?,?,?,?,?,?,1,?,TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)))
                """, input.name().strip(), source.kind(), input.targetId(), source.agent(), source.generation(),
                source.config(), source.contract(), input.intervalSeconds(), actor, input.intervalSeconds());
        if (store.jdbc.update("UPDATE monitor_passive_slot SET probe_id=? WHERE owner_id=? AND fingerprint=?",
                created, actor, source.fingerprint()) != 1) throw conflict("PASSIVE_SLOT_CHANGED");
        return created;
    }

    private Map<String, Long> reservations(long actor, Set<String> keys, boolean lock) {
        var reserved = new HashMap<String, Long>();
        new NamedParameterJdbcTemplate(store.jdbc).query("""
                SELECT fingerprint,probe_id FROM monitor_passive_slot
                WHERE owner_id=:owner AND fingerprint IN (:keys) ORDER BY fingerprint
                """ + (lock ? " FOR UPDATE" : ""), Map.of("owner", actor, "keys", keys), rs -> {
            String key = rs.getString("fingerprint");
            if (!keys.contains(key)) throw conflict("PASSIVE_SLOT_CHANGED");
            reserved.put(key, rs.getObject("probe_id", Long.class));
        });
        return reserved;
    }

    private Map<String, Slot> slots(long actor, List<Source> sources, Lookup lookup) {
        boolean lock = lookup != Lookup.PREVIEW;
        boolean create = lookup == Lookup.CLAIM;
        var fingerprints = new TreeMap<String, Source>();
        for (var source : sources) {
            String name = source.input().name();
            if (lock && (name == null || name.isBlank() || name.length() > 128)) throw invalid("NAME");
            fingerprints.put(source.fingerprint(), source);
        }
        var reserved = reservations(actor, fingerprints.keySet(), lock);
        // Existing slots are already locked. Only reserve genuinely missing keys, never rewrite a replay.
        if (create && reserved.size() < fingerprints.size()) {
            var missing = new TreeSet<>(fingerprints.keySet());
            missing.removeAll(reserved.keySet());
            store.jdbc.batchUpdate("""
                    INSERT INTO monitor_passive_slot(owner_id,fingerprint) VALUES(?,?)
                    ON DUPLICATE KEY UPDATE probe_id=probe_id
                    """, missing.stream().map(key -> new Object[]{actor, key}).toList());
            reserved.putAll(reservations(actor, missing, true));
            if (reserved.size() != fingerprints.size()) throw conflict("PASSIVE_SLOT_CHANGED");
        }
        var byProbe = new TreeMap<Long, Source>();
        reserved.forEach((key, id) -> {
            if (id != null) byProbe.put(id, fingerprints.get(key));
        });
        var result = new HashMap<String, Slot>();
        if (!byProbe.isEmpty()) existing(actor, byProbe, lock, result);
        // Identity, slot or probe locks may have waited behind a concurrent account revocation.
        if (lock) active(actor);
        for (var source : sources) {
            result.computeIfAbsent(source.input().targetId(),
                    ignored -> new Slot(create ? insert(actor, source) : null, true, false));
        }
        return result;
    }

    private void existing(long actor, Map<Long, Source> byProbe, boolean lock, Map<String, Slot> result) {
        new NamedParameterJdbcTemplate(store.jdbc).query("""
                SELECT id,kind,target,target_agent_id,target_generation,config_json,result_contract_json,
                    interval_seconds,enabled,managed,trigger_mode,script_content IS NULL AS script_free,alert_json
                FROM monitor_probe WHERE id IN (:ids) AND created_by=:owner AND retired_at IS NULL ORDER BY id
                """ + (lock ? " FOR UPDATE" : ""), Map.of("ids", byProbe.keySet(), "owner", actor), rs -> {
            long id = rs.getLong("id");
            Source source = byProbe.get(id);
            Input input = source.input();
            if (rs.getBoolean("managed") || !"LEGACY".equals(rs.getString("trigger_mode"))
                    || !rs.getBoolean("script_free") || rs.getString("alert_json") != null
                    || !source.kind().equals(rs.getString("kind"))
                    || !input.targetId().equals(rs.getString("target"))
                    || !Objects.equals(source.agent(), rs.getString("target_agent_id"))
                    || !Objects.equals(source.generation(), rs.getObject("target_generation", Long.class))
                    || input.intervalSeconds() != rs.getInt("interval_seconds")
                    || !sameJson(source.config(), rs.getString("config_json"))
                    || !sameJson(source.contract(), rs.getString("result_contract_json"))) {
                throw conflict("PASSIVE_SLOT_CHANGED");
            }
            boolean paused = !rs.getBoolean("enabled");
            if (paused && lock) throw conflict("PROBE_PAUSED");
            result.put(input.targetId(), new Slot(id, false, paused));
        });
    }

    private boolean sameJson(String expected, String actual) {
        return store.read(expected, JsonNode.class).equals(store.read(actual, JsonNode.class));
    }

    private static void validate(Input input) {
        if (input == null || input.targetId() == null || input.targetId().isBlank()
                || input.targetId().length() > 64) throw invalid("TARGET");
        if (input.intervalSeconds() < 10 || input.intervalSeconds() > 86400) throw invalid("INTERVAL");
        if (!"cpu_percent".equals(input.metric()) && !"memory_percent".equals(input.metric())) throw invalid("METRIC");
    }

    private Map<String, Long> hosts(Set<String> ids, boolean lock) {
        var hosts = new HashMap<String, Long>();
        new NamedParameterJdbcTemplate(store.jdbc).query("""
                SELECT h.agent_id,h.generation,a.id FROM host_identity h JOIN agent a ON a.id=h.agent_id
                WHERE h.agent_id IN (:ids) AND h.active=1 AND h.generation>0
                    AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING')
                ORDER BY h.agent_id
                """ + (lock ? " FOR UPDATE" : ""), Map.of("ids", ids), rs -> {
            String id = rs.getString(1);
            if (!ids.contains(id) || !id.equals(rs.getString(3))) throw conflict("TARGET_CHANGED");
            hosts.put(id, rs.getLong(2));
        });
        return hosts;
    }

    private Source resolve(long actor, Input input, boolean lock) {
        active(actor);
        validate(input);
        String suffix = lock ? " FOR UPDATE" : "";
        if ("agent".equals(input.targetType()) && "HOST".equals(input.aggregation())) {
            String agent = input.targetId();
            Long generation = hosts(Set.of(agent), lock).get(agent);
            if (generation == null) throw conflict("TARGET_CHANGED");
            return source(input, "HEARTBEAT", agent, generation);
        } else if ("cluster".equals(input.targetType()) && ("ANY".equals(input.aggregation())
                || "AVERAGE".equals(input.aggregation()))) {
            long cluster = clusterId(input.targetId());
            if (store.jdbc.queryForList("SELECT id FROM cluster WHERE id=?" + suffix, Long.class, cluster).isEmpty()) {
                throw conflict("TARGET_CHANGED");
            }
            int size = store.jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id=? LIMIT ?",
                    String.class, cluster, MonitorPassiveScope.MAX_MEMBERS + 1).size();
            if (size == 0) throw conflict("TARGET_CHANGED");
            if (size > MonitorPassiveScope.MAX_MEMBERS) throw BusinessException.coded(409, "AI_OPS_TARGET_LIMIT");
            return source(input, "CLUSTER", null, null);
        } else {
            throw invalid("TARGET");
        }
    }

    private Source source(Input input, String kind, String agent, Long generation) {
        String fingerprint = digest(store.json(List.of(kind, input.targetId(), generation == null ? 0L : generation,
                input.metric(), input.aggregation(), input.intervalSeconds())));
        return new Source(input, kind, agent, generation, store.json(Map.of("aggregation", input.aggregation())),
                store.json(Map.of("metrics", List.of(Map.of("key", input.metric(), "unit", "%")))), fingerprint);
    }

    private static long clusterId(String value) {
        try {
            long id = Long.parseLong(value);
            if (id > 0 && Long.toString(id).equals(value)) return id;
        } catch (NumberFormatException ignored) {
            // Only canonical positive decimal IDs are addressable.
        }
        throw invalid("TARGET");
    }

    private void active(long actor) {
        if (actor <= 0 || store.jdbc.queryForList("SELECT id FROM sys_user WHERE id=? AND status=1",
                Long.class, actor).isEmpty()) throw new BusinessException(403, "ACCESS_DENIED");
    }
}
