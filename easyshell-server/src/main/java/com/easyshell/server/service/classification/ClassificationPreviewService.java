package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.ClassificationPreviewVO;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Counts;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Item;
import com.easyshell.server.model.vo.ClassificationPreviewVO.Template;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.service.facts.HostFactsView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class ClassificationPreviewService {
    private static final int HOST_BATCH_SIZE = 500;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private final LiteUserAccess users;
    private final HostAclService hostAcl;
    private final HostFactsService facts;
    private final RuleTemplateService templates;
    private final RuleShellService shell;

    public ClassificationPreviewService(JdbcTemplate jdbc, LiteUserAccess users, HostAclService hostAcl,
                                        HostFactsService facts, RuleTemplateService templates, RuleShellService shell) {
        this.jdbc = jdbc;
        this.namedJdbc = new NamedParameterJdbcTemplate(jdbc);
        this.users = users;
        this.hostAcl = hostAcl;
        this.facts = facts;
        this.templates = templates;
        this.shell = shell;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ClassificationPreviewVO preview(Long clusterId, Long userId, String template, int page, int size) {
        if (page < 1 || size < 1 || size > 100) throw new BusinessException(400, "Invalid pagination");
        users.requireActive(userId);
        var custom = template.startsWith("custom:") ? templates.requireRule(userId, template.substring(7)) : null;
        Template builtIn;
        try {
            builtIn = custom == null ? Template.valueOf(template) : null;
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "Unknown classification template");
        }
        Set<String> visible = hostAcl.activeAgentIds(userId);
        if (custom != null && visible.size() > RulePreviewBasis.MAX_HOSTS) {
            throw new BusinessException(409, "RULE_SCOPE_TOO_LARGE", "Rule scope exceeds the supported host limit");
        }
        Roster roster = readRoster(clusterId, visible);
        List<Host> hosts = readActiveHosts(visible);
        Map<String, Long> activeTargets = new LinkedHashMap<>();
        for (Host host : hosts) activeTargets.put(host.agentId(), host.generation());
        Instant evaluatedAt = Instant.now();
        Map<String, HostFactsView> proofs = activeTargets.isEmpty()
                || custom != null && RuleEvaluator.requiredSections(custom).isEmpty() ? Map.of() : facts.readMany(activeTargets);
        var tags = custom == null ? Map.<String, Set<Long>>of()
                : readTags(activeTargets.keySet(), RuleEvaluator.tagIds(custom));
        var tagNames = custom != null && RuleEvaluator.readsTagNames(custom)
                ? RuleTagNames.byHost(RuleTagNames.read(namedJdbc, activeTargets.keySet(), false))
                : Map.<String, Map<Long, String>>of();
        var checks = custom == null ? Map.<String, Map<String, RuleShellService.Run>>of()
                : shell.previewRuns(userId, RuleEvaluator.shellChecks(custom), evaluatedAt);
        long first = (page - 1L) * size;
        long end = first + size;
        List<Item> items = new ArrayList<>();
        int match = 0;
        int miss = 0;
        int unknown = 0;
        int members = 0;
        for (int index = 0; index < hosts.size(); index++) {
            Host host = hosts.get(index);
            RuleModels.Evidence result;
            if (custom == null) {
                var evidence = PreviewEvidence.evaluate(builtIn, host.agentId(), host.generation(),
                        proofs.get(host.agentId()), evaluatedAt);
                result = new RuleModels.Evidence(evidence.decision(), evidence.reason().name(),
                        evidence.source() == null ? null : evidence.source().name(), evidence.observedAt());
            } else if (host.deleting()) {
                result = new RuleModels.Evidence(ClassificationPreviewVO.Decision.UNKNOWN, "HOST_DELETING", null, null);
            } else {
                result = RuleEvaluator.evaluate(custom, host.agentId(), host.generation(), proofs.get(host.agentId()),
                         tags.getOrDefault(host.agentId(), Set.of()),
                         tagNames.getOrDefault(host.agentId(), Map.of()).values(), evaluatedAt,
                        check -> RuleShellService.evidence(check, checks.getOrDefault(host.agentId(), Map.of()), evaluatedAt));
            }
            boolean member = roster.members().contains(host.agentId());
            switch (result.decision()) {
                case MATCH -> match++;
                case MISS -> miss++;
                case UNKNOWN -> unknown++;
            }
            if (member) members++;
            if (index >= first && index < end) {
                items.add(new Item(host.agentId(), host.hostname(), host.generation(), member,
                        result.decision(), result.reason(), result.source(), result.observedAt()));
            }
        }
        return new ClassificationPreviewVO(template, evaluatedAt, roster.revision(),
                new Counts(match, miss, unknown, members), List.copyOf(items), page, size, hosts.size());
    }

    private Roster readRoster(Long clusterId, Set<String> visible) {
        // Parent revision and relationships come from one non-locking statement.
        return jdbc.query("""
                SELECT c.membership_revision, m.agent_id AS member_id
                FROM cluster c LEFT JOIN cluster_agent m ON m.cluster_id = c.id
                WHERE c.id = ?
                """, rs -> {
            if (!rs.next()) throw new BusinessException(404, "Cluster not found");
            long revision = rs.getLong("membership_revision");
            if (revision <= 0) throw new BusinessException(409, "Invalid cluster membership revision");
            Set<String> members = new HashSet<>();
            do {
                String memberId = rs.getString("member_id");
                if (memberId != null && visible.contains(memberId)) members.add(memberId);
            } while (rs.next());
            return new Roster(revision, members);
        }, clusterId);
    }

    private List<Host> readActiveHosts(Set<String> visible) {
        List<String> ids = visible.stream().sorted().toList();
        List<Host> hosts = new ArrayList<>();
        for (int start = 0; start < ids.size(); start += HOST_BATCH_SIZE) {
            List<String> batch = ids.subList(start, Math.min(start + HOST_BATCH_SIZE, ids.size()));
            var loaded = namedJdbc.query("""
                    SELECT a.id, a.hostname, i.generation, a.lifecycle_state
                    FROM agent a JOIN host_identity i ON i.agent_id = a.id
                    WHERE a.id IN (:ids) AND i.active = 1 AND i.generation > 0
                    """, Map.of("ids", batch), (rs, row) ->
                    new Host(rs.getString("id"), rs.getString("hostname"), rs.getLong("generation"),
                            "DELETING".equals(rs.getString("lifecycle_state"))));
            // A DB collation may treat IDs as equal even when the ACL set does not.
            loaded.stream().filter(host -> visible.contains(host.agentId())).forEach(hosts::add);
        }
        hosts.sort(Comparator.comparing(Host::agentId));
        return hosts;
    }

    private record Roster(long revision, Set<String> members) {
    }

    private Map<String, Set<Long>> readTags(Set<String> hosts, Set<Long> ids) {
        var tags = new HashMap<String, Set<Long>>();
        if (!hosts.isEmpty() && !ids.isEmpty()) {
            namedJdbc.query("""
                    SELECT at.agent_id,at.tag_id FROM agent_tag at JOIN tag t ON t.id=at.tag_id
                    WHERE at.agent_id IN (:hosts) AND at.tag_id IN (:tags)
                    """, Map.of("hosts", hosts, "tags", ids), rs -> {
                var host = rs.getString(1);
                if (hosts.contains(host)) tags.computeIfAbsent(host, ignored -> new HashSet<>()).add(rs.getLong(2));
            });
        }
        return tags;
    }

    private record Host(String agentId, String hostname, long generation, boolean deleting) {
    }
}
