package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Decision;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.service.facts.HostFactsView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.easyshell.server.service.classification.RuleModels.*;

@Component
class RulePreviewBasis {
    static final int MAX_HOSTS = 1000;
    private static final int MAX_REFERENCES = 100;
    private static final int MAX_REFERENCE_SCAN = 2000;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final RuleRepository rules;
    private final HostFactsService facts;
    private final HostAclService acl;
    private final RuleShellService shell;

    RulePreviewBasis(JdbcTemplate jdbc, RuleRepository rules, HostFactsService facts, HostAclService acl,
                     RuleShellService shell) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.rules = rules;
        this.facts = facts;
        this.acl = acl;
        this.shell = shell;
    }

    List<Host> hosts(long actorId) {
        Set<String> visible = requireHostScope(actorId);
        if (visible.isEmpty()) return List.of();
        var hosts = named.query("""
                SELECT i.agent_id, i.generation, a.hostname, a.lifecycle_state
                FROM host_identity i JOIN agent a ON a.id=i.agent_id
                WHERE i.active=1 AND i.generation>0 AND i.agent_id IN (:ids)
                """, Map.of("ids", visible), (rs, row) ->
                new Host(rs.getString("agent_id"), rs.getLong("generation"), rs.getString("hostname"),
                        "DELETING".equals(rs.getString("lifecycle_state")))).stream()
                .filter(host -> visible.contains(host.agentId()))
                .sorted(java.util.Comparator.comparing(Host::agentId))
                .toList();
        if (hosts.size() != visible.size()) throw changed();
        return hosts;
    }

    Set<String> requireHostScope(long actorId) {
        Set<String> visible = visibleHostIds(actorId);
        if (visible.size() > MAX_HOSTS) {
            throw RuleService.conflict("RULE_SCOPE_TOO_LARGE", "Rule scope exceeds the supported host limit");
        }
        return visible;
    }

    Set<String> visibleHostIds(long actorId) {
        return acl.requireActiveAgentIds(actorId);
    }

    void lockIdentities(List<Host> hosts) {
        for (Host host : hosts) {
            List<Long> current = jdbc.queryForList("""
                    SELECT generation FROM host_identity
                    WHERE agent_id=? AND active=1 AND generation>0 FOR UPDATE
                    """, Long.class, host.agentId());
            if (!current.equals(List.of(host.generation()))) throw changed();
        }
    }

    void lockHostStates(List<Host> hosts) {
        // Managed uninstall can declare DELETING under its actor lock without rotating the identity.
        for (Host host : hosts) {
            var states = jdbc.query("SELECT lifecycle_state FROM agent WHERE id=? FOR UPDATE",
                    (rs, row) -> "DELETING".equals(rs.getString(1)), host.agentId());
            if (!states.equals(List.of(host.deleting()))) throw changed();
        }
    }

    String scopeFingerprint(List<Host> hosts) {
        return hash(rules.encode(hosts.stream()
                .map(host -> new Identity(host.agentId(), host.generation(), host.deleting())).toList()));
    }

    void requireTags(Set<Long> tags, boolean lock) {
        for (Long id : tags.stream().sorted().toList()) {
            if (jdbc.queryForList("SELECT id FROM tag WHERE id=?" + (lock ? " FOR UPDATE" : ""), Long.class, id).isEmpty()) {
                throw RuleService.conflict("RULE_TAG_MISSING", "A tag referenced by the rule no longer exists");
            }
        }
    }

    Snapshot snapshot(Long clusterId, long revision, Current current, Draft draft, List<Host> hosts, Instant now, long actor) {
        Set<String> members = clusterId == null ? Set.of() : new HashSet<>(jdbc.queryForList(
                "SELECT agent_id FROM cluster_agent WHERE cluster_id=?", String.class, clusterId));
        Set<String> pins = clusterId == null ? Set.of() : new HashSet<>(jdbc.queryForList(
                "SELECT agent_id FROM cluster_rule_pin WHERE cluster_id=?", String.class, clusterId));

        Map<String, Long> generations = new LinkedHashMap<>();
        for (Host host : hosts) generations.put(host.agentId(), host.generation());
        Set<Long> tags = RuleEvaluator.tagIds(draft.rule());
        Set<String> sections = RuleEvaluator.requiredSections(draft.rule());
        List<TagLink> links = tagLinks(generations.keySet(), tags);
        Map<String, Set<Long>> tagsByHost = new HashMap<>();
        for (TagLink link : links) {
            tagsByHost.computeIfAbsent(link.agentId(), ignored -> new HashSet<>()).add(link.tagId());
        }
        var namedLinks = RuleEvaluator.readsTagNames(draft.rule())
                ? RuleTagNames.read(named, generations.keySet(), false) : List.<RuleTagNames.Link>of();
        var namesByHost = RuleTagNames.byHost(namedLinks);

        Map<String, HostFactsView> views = sections.isEmpty() || generations.isEmpty()
                ? Map.of() : facts.readMany(generations);
        List<FactStamp> stamps = factStamps(generations, sections);
        var shellRuns = shell.previewRuns(actor, RuleEvaluator.shellChecks(draft.rule()), now);
        List<HostResult> outcomes = new ArrayList<>();
        Map<Impact, Integer> counts = new EnumMap<>(Impact.class);
        for (Host host : hosts) {
            boolean member = members.contains(host.agentId());
            boolean pinned = pins.contains(host.agentId());
            Evidence evidence = host.deleting() ? new Evidence(Decision.UNKNOWN, "HOST_DELETING", null, null)
                    : RuleEvaluator.evaluate(draft.rule(), host.agentId(), host.generation(),
                            views.get(host.agentId()), tagsByHost.getOrDefault(host.agentId(), Set.of()),
                            namesByHost.getOrDefault(host.agentId(), Map.of()).values(), now,
                            check -> RuleShellService.evidence(check, shellRuns.getOrDefault(host.agentId(), Map.of()), now));
            Impact impact = impact(evidence.decision(), member, pinned);
            outcomes.add(new HostResult(host.agentId(), host.hostname(), host.generation(), member, pinned,
                    evidence.decision(), impact, pinned && !host.deleting() ? "PINNED" : evidence.reason(), evidence.source(),
                    evidence.observedAt()));
            if (impact != null) counts.merge(impact, 1, Integer::sum);
        }
        List<HostResult> display = outcomes.stream().filter(row -> row.impact() != null).toList();
        Counts count = new Counts(counts.getOrDefault(Impact.ADD, 0), counts.getOrDefault(Impact.REMOVE, 0),
                counts.getOrDefault(Impact.RETAIN, 0), counts.getOrDefault(Impact.UNKNOWN, 0));
        TaskReferences references = references(clusterId);
        var fingerprint = new Fingerprint(revision, current == null ? null : current.status(),
                current == null ? null : current.pauseEpoch(), current == null ? null : current.executorId(),
                members.stream().sorted().toList(), pins.stream().sorted().toList(), outcomes, links, stamps,
                 fieldBasis(clusterId), references);
        // Keep the legacy fingerprint shape for previews already stored before this release.
        String encoded = rules.encode(fingerprint);
        if (RuleEvaluator.readsTagNames(draft.rule())) encoded += rules.encode(namedLinks);
        return new Snapshot(display, count, references, hash(encoded));
    }

    void lockTagNames(List<Host> hosts) {
        RuleTagNames.read(named, hosts.stream().map(Host::agentId).collect(Collectors.toSet()), true);
    }

    private List<TagLink> tagLinks(Set<String> hosts, Set<Long> tags) {
        if (hosts.isEmpty() || tags.isEmpty()) return List.of();
        return named.query("""
                SELECT agent_id,tag_id FROM agent_tag
                WHERE agent_id IN (:hosts) AND tag_id IN (:tags) ORDER BY agent_id,tag_id
                """, Map.of("hosts", hosts, "tags", tags),
                (rs, row) -> new TagLink(rs.getString("agent_id"), rs.getLong("tag_id")));
    }

    private List<FactStamp> factStamps(Map<String, Long> generations, Set<String> sections) {
        if (generations.isEmpty() || sections.isEmpty()) return List.of();
        return named.query("""
                SELECT f.agent_id,f.generation,f.section_code,f.attempt_run_id,f.complete_run_id,f.state,f.reason,
                       f.last_attempt_at,f.observed_at,f.complete_facts,f.attempt_facts
                FROM host_facts_section f JOIN host_identity i
                ON i.agent_id=f.agent_id AND i.generation=f.generation AND i.active=1
                WHERE f.agent_id IN (:hosts) AND f.section_code IN (:sections)
                ORDER BY f.agent_id,f.generation,f.section_code
                """, Map.of("hosts", generations.keySet(), "sections", sections), (rs, row) ->
                new FactStamp(rs.getString("agent_id"), rs.getLong("generation"), rs.getString("section_code"),
                        rs.getLong("attempt_run_id"), rs.getObject("complete_run_id", Long.class),
                        rs.getString("state"), rs.getString("reason"), RuleRepository.instant(rs, "last_attempt_at"),
                        RuleRepository.instant(rs, "observed_at"), nullableHash(rs.getString("complete_facts")),
                        nullableHash(rs.getString("attempt_facts")))).stream()
                .filter(stamp -> Long.valueOf(stamp.generation()).equals(generations.get(stamp.agentId())))
                .toList();
    }

    private List<?> fieldBasis(Long clusterId) {
        if (clusterId == null) return List.of();
        var definitions = jdbc.queryForList("""
                SELECT id,label,field_type,options_json,required,sort_order
                FROM cluster_custom_field WHERE cluster_id=? ORDER BY id
                """, clusterId);
        var values = jdbc.queryForList("""
                SELECT agent_id,field_id,value_json FROM cluster_agent_field
                WHERE cluster_id=? ORDER BY agent_id,field_id
                """, clusterId);
        return List.of(definitions, values);
    }

    TaskReferences references(Long clusterId) {
        if (clusterId == null) return new TaskReferences(true, List.of());
        var schedules = jdbc.query("""
                SELECT id,name,target_ids FROM ai_scheduled_task
                WHERE target_type='cluster' ORDER BY id LIMIT ?
                """, (rs, row) -> new ScheduledReference(rs.getLong("id"), rs.getString("name"),
                rs.getString("target_ids")), MAX_REFERENCE_SCAN);
        List<Reference> matches = schedules.stream()
                .filter(schedule -> targets(schedule.targets(), clusterId))
                .limit(MAX_REFERENCES)
                .map(schedule -> new Reference("SCHEDULED_TASK", Long.toString(schedule.id()), schedule.name()))
                .toList();
        // Workflows can construct targets at runtime; the schedules we can verify do not exhaust references.
        return new TaskReferences(false, matches);
    }

    private static boolean targets(String targetIds, long clusterId) {
        for (String value : targetIds.split(",")) {
            try {
                if (Long.parseLong(value.trim()) == clusterId) return true;
            } catch (NumberFormatException ignored) {
                // Same legacy CSV semantics as ScheduledTargetResolver.
            }
        }
        return false;
    }

    private static Impact impact(Decision decision, boolean member, boolean pinned) {
        if (pinned) return Impact.RETAIN;
        return switch (decision) {
            case MATCH -> member ? Impact.RETAIN : Impact.ADD;
            case MISS -> member ? Impact.REMOVE : null;
            case UNKNOWN -> Impact.UNKNOWN;
        };
    }

    private static String hash(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String nullableHash(String input) {
        return input == null ? null : hash(input);
    }

    static BusinessException changed() {
        return RuleService.conflict("RULE_PREVIEW_CHANGED", "The preview changed; review the current impact before confirming");
    }

    record Host(String agentId, long generation, String hostname, boolean deleting) {}
    record Snapshot(List<HostResult> hosts, Counts counts, TaskReferences references, String fingerprint) {}
    private record Identity(String agentId, long generation, boolean deleting) {}
    private record FactStamp(String agentId, long generation, String section, long attemptRunId, Long completeRunId,
                             String state, String reason, Instant lastAttemptAt, Instant observedAt,
                             String completeFactsDigest, String attemptFactsDigest) {}
    private record TagLink(String agentId, long tagId) {}
    private record ScheduledReference(long id, String name, String targets) {}
    private record Fingerprint(long membershipRevision, RuleStatus status, Long pauseEpoch, Long executorId,
                               List<String> members, List<String> pins, List<HostResult> outcomes, List<TagLink> tags,
                               List<FactStamp> facts, List<?> fields, TaskReferences references) {}
}
