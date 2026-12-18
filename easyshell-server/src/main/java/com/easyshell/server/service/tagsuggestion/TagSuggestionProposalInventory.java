package com.easyshell.server.service.tagsuggestion;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.facts.HostFactsProbe;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.service.facts.HostFactsService.ProbeEvidence;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal.Evidence;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal.ExistingTag;
import com.easyshell.server.service.tagsuggestion.TagSuggestionProposal.Kind;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Component
class TagSuggestionProposalInventory {
    private static final List<Fact> FACTS = List.of(
            new Fact("OS", "distributionId", "OS_RELEASE",
                    "almalinux|alpine|amzn|arch|centos|debian|fedora|linuxmint|ol|opensuse-leap|opensuse-tumbleweed"
                            + "|raspbian|rhel|rocky|sles|ubuntu"),
            new Fact("PACKAGES", "mysqlServerInstalled", "DPKG", "true|false"),
            new Fact("PACKAGES", "mariadbServerInstalled", "DPKG", "true|false"),
            new Fact("SERVICES", "mysqlServerRunning", "SYSTEMD", "true|false"),
            new Fact("CONTAINERS", "mysqlRunning", "DOCKER", "true|false"),
            new Fact("CONTAINERS", "mariadbRunning", "DOCKER", "true|false"));

    // Only whole words and explicit environment–role names qualify; unknown prefixes/suffixes can negate a clue.
    private static final String ENVIRONMENT = "(?:dev|prod|production|staging|test)";
    private static final String ROLE = "(?:api|app|backend|batch|cache|container|database|db|docker|edge|frontend"
            + "|gateway|k8s|kubernetes|linux|mariadb|monitoring|mysql|postgres|postgresql|proxy|queue|redis"
            + "|replica|storage|ubuntu|web|worker)";
    private static final Pattern HOST_CLUE = Pattern.compile(
            "(?<clue>" + ENVIRONMENT + "|" + ROLE + "|" + ENVIRONMENT + "-" + ROLE + ")(?:-?[0-9]{1,4})?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG_CLUE = Pattern.compile(
            ENVIRONMENT + "|" + ROLE + "|" + ENVIRONMENT + "[ -]" + ROLE, Pattern.CASE_INSENSITIVE);
    private static final int MAX_LINKED_TAGS_PER_HOST = 8;

    private final NamedParameterJdbcTemplate named;
    private final JdbcTemplate jdbc;
    private final LiteUserAccess users;
    private final HostAclService acl;
    private final HostFactsService facts;
    private final TagSuggestionApplicationStore authority;

    TagSuggestionProposalInventory(JdbcTemplate jdbc, LiteUserAccess users,
                                   HostAclService acl, HostFactsService facts, TagSuggestionApplicationStore authority) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.users = users;
        this.acl = acl;
        this.facts = facts;
        this.authority = authority;
    }

    Map<String, HostIdentity> authorizedHosts(long actorId, List<String> ids) {
        users.requireActive(actorId);
        Map<String, HostIdentity> rows = new LinkedHashMap<>();
        named.query("""
                SELECT a.id, a.hostname, i.agent_id, i.generation, a.lifecycle_state,
                       a.registered_at, a.last_heartbeat, a.agent_version
                FROM agent a JOIN host_identity i ON i.agent_id = a.id
                WHERE a.id IN (:ids) AND i.active = 1 AND i.generation > 0
                """, Map.of("ids", ids), rs -> {
            String id = rs.getString("id");
            if (id.equals(rs.getString("agent_id")) && registeredAndAvailable(rs)) {
                rows.put(id, new HostIdentity(rs.getString("hostname"), rs.getLong("generation")));
            }
        });
        Map<String, HostIdentity> authorized = new LinkedHashMap<>();
        Map<String, Long> generations = new LinkedHashMap<>();
        for (String id : ids) {
            // Exact match even when the database treats differently cased IDs as equal.
            var host = rows.get(id);
            if (host == null) throw hostChanged();
            authorized.put(id, host);
            generations.put(id, host.generation());
        }
        if (!acl.matchesGenerations(actorId, generations)) throw hostChanged();
        return authorized;
    }

    void requireUnchanged(long actorId, Map<String, HostIdentity> original) {
        var current = authorizedHosts(actorId, List.copyOf(original.keySet()));
        original.forEach((id, host) -> {
            if (current.get(id).generation() != host.generation()) throw hostChanged();
        });
    }

    // Lite grants host viewing to every active actor. This is the locking counterpart
    // of the preflight ACL, using the same lock order as confirmation.
    void lockUnchanged(long actorId, Map<String, HostIdentity> original) {
        var ids = original.keySet().stream().sorted().toList();
        for (String id : ids) {
            if (authority.lockCurrentGeneration(id) != original.get(id).generation()) throw hostChanged();
        }
        if (!authority.lockActiveActor(actorId)) throw new BusinessException(403, "Active user account required");
        for (String id : ids) {
            var allowed = jdbc.query("""
                    SELECT id, lifecycle_state, registered_at, last_heartbeat, agent_version
                    FROM agent WHERE id = ? FOR UPDATE NOWAIT
                    """, rs -> rs.next() && id.equals(rs.getString("id")) && registeredAndAvailable(rs), id);
            if (!Boolean.TRUE.equals(allowed)) throw hostChanged();
        }
    }

    private static boolean registeredAndAvailable(ResultSet rs) throws SQLException {
        return !"DELETING".equals(rs.getString("lifecycle_state"))
                && Agent.hasRegistrationEvidence(rs.getObject("registered_at") != null,
                rs.getObject("last_heartbeat") != null, rs.getString("agent_version"));
    }

    Map<String, List<Evidence>> evidence(Map<String, HostIdentity> hosts) {
        Map<String, Long> generations = new LinkedHashMap<>();
        hosts.forEach((id, host) -> generations.put(id, host.generation()));
        var observed = facts.readCurrentEvidence(generations);
        var tags = linkedTagNames(hosts.keySet());
        Map<String, List<Evidence>> result = new LinkedHashMap<>();
        hosts.forEach((id, host) -> {
            List<Evidence> evidence = new ArrayList<>();
            Map<String, ProbeEvidence> sections = observed.getOrDefault(id, Map.of());
            for (Fact fact : FACTS) {
                var section = sections.get(fact.section());
                if (section == null) continue;
                if ("SERVICES".equals(fact.section()) && !HostFactsProbe.hasCurrentServiceSchema(section.probeVersion())) continue;
                String value = section.facts().get(fact.key());
                if (value != null && fact.format().matcher(value).matches()) {
                    evidence.add(new Evidence(Kind.FACT, fact.key(), value, fact.source(), section.observedAt()));
                }
            }
            var match = HOST_CLUE.matcher(host.hostname());
            if (match.matches()) {
                evidence.add(new Evidence(Kind.NAME_CLUE, "hostname", match.group("clue").toLowerCase(Locale.ROOT),
                        "HOSTNAME", null));
            }
            tags.getOrDefault(id, Set.of()).forEach(name ->
                    evidence.add(new Evidence(Kind.EXISTING_TAG, "tag", name, "HOST_TAG", null)));
            result.put(id, List.copyOf(evidence));
        });
        return result;
    }

    Map<String, ExistingTag> existingTags(List<String> names) {
        if (names.isEmpty()) return Map.of();
        // The model supplies at most eight names. Let the column's collation match each original
        // candidate independently; the stored spelling may differ and must survive confirmation.
        String matches = String.join(", ", Collections.nCopies(names.size(), "name = ?"));
        String placeholders = String.join(", ", Collections.nCopies(names.size(), "?"));
        var args = new ArrayList<>(names);
        args.addAll(names);
        Map<String, ExistingTag> result = new LinkedHashMap<>();
        jdbc.query("SELECT id, name, color, " + matches + " FROM tag WHERE name IN (" + placeholders + ")", rs -> {
            var tag = new ExistingTag(rs.getLong("id"), rs.getString("name"), rs.getString("color"));
            for (int i = 0; i < names.size(); i++) {
                if (rs.getBoolean(4 + i)) result.put(names.get(i), tag);
            }
        }, args.toArray());
        return result;
    }

    private Map<String, Set<String>> linkedTagNames(Set<String> ids) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        named.query("""
                SELECT agent_id, name
                FROM (
                    SELECT link.agent_id, t.name, ROW_NUMBER() OVER (PARTITION BY link.agent_id ORDER BY t.id) AS tag_rank
                    FROM agent_tag link JOIN tag t ON t.id = link.tag_id
                    WHERE link.agent_id IN (:ids)
                ) ranked
                WHERE tag_rank <= :maxTags
                ORDER BY agent_id, tag_rank
                """, Map.of("ids", ids, "maxTags", MAX_LINKED_TAGS_PER_HOST), rs -> {
            String id = rs.getString("agent_id");
            String name = rs.getString("name");
            if (ids.contains(id) && TAG_CLUE.matcher(name).matches()) {
                result.computeIfAbsent(id, ignored -> new LinkedHashSet<>()).add(name);
            }
        });
        return result;
    }

    private static BusinessException hostChanged() {
        return new BusinessException(409, "TAG_SUGGESTIONS_HOST_CHANGED", "Selected host scope changed");
    }

    record HostIdentity(String hostname, long generation) {}

    private record Fact(String section, String key, String source, Pattern format) {
        Fact(String section, String key, String source, String format) {
            this(section, key, source, Pattern.compile(format));
        }
    }
}
