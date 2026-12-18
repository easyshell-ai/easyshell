package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.InventoryAppearance;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.ClusterCustomFieldVO;
import com.easyshell.server.model.vo.ClusterVO;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Read-side projections only. A catalog entry grants no authority to dispatch. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
public class ClusterCatalog {
    private static final int DETAIL_BATCH = 500;
    private static final ObjectReader FIELD_VALUE = new ObjectMapper().readerFor(Object.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String DETAIL_FILTER = " WHERE c.id=? AND EXISTS "
            + "(SELECT 1 FROM sys_user u WHERE u.id=? AND u.status=1) ";
    private static final String MEMBER_FILTER = " WHERE EXISTS (SELECT 1 FROM cluster_agent selected "
            + "WHERE selected.cluster_id=c.id AND selected.agent_id=?) ";
    private final JdbcTemplate jdbc;
    private final HostAclService access;
    private final ClusterCustomFieldService fields;
    private final AgentConnectionProbe connections;

    public record ChatTarget(long id, String name, String description, long membershipRevision, List<String> agentIds) {}
    public record ChatDetail(long id, String name, String description, List<ClusterCustomFieldVO> fields,
                             List<ChatMember> members) {}
    public record ChatMember(String id, String hostname, String ip, int status, Map<Long, Object> values) {}

    private record Member(long cluster, long revision, String id, Long generation, boolean active) {}
    private record Metrics(Double cpu, Double memory, Double disk) {}
    private record Group(ClusterVO summary, long revision, List<String> ids) {}
    private record Catalog(List<Group> groups, Map<String, Metrics> samples) {}

    public List<ChatTarget> chatTargets(long actor) {
        return load(actor, false, null).groups().stream().map(group -> {
            var row = group.summary();
            return new ChatTarget(row.getId(), row.getName(), row.getDescription(), group.revision(), List.copyOf(group.ids()));
        }).toList();
    }

    /** Both identity reads must see committed changes, even when invoked from a snapshot transaction. */
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED, propagation = Propagation.REQUIRES_NEW)
    public ChatDetail chatDetail(long actor, long cluster) {
        if (actor <= 0 || cluster <= 0) throw unavailable();
        Object[] scope = {cluster, actor};
        var before = membership(null, DETAIL_FILTER, scope);
        if (before.isEmpty() || before.get(0).revision() <= 0) throw unavailable();
        var generations = new LinkedHashMap<String, Long>();
        for (var member : before) {
            if (member.id() != null && member.generation() == null) throw unavailable();
            if (member.active()) generations.put(member.id(), member.generation());
        }
        if (!generations.isEmpty() && !access.matchesGenerations(actor, generations)) throw unavailable();

        var definitions = fields.listFields(cluster);
        var members = detailMembers(actor, cluster, generations, definitions);
        var rows = jdbc.query("SELECT name, description FROM cluster WHERE id=? AND membership_revision=?",
                (rs, row) -> new ChatDetail(cluster, rs.getString(1), rs.getString(2), definitions, members),
                cluster, before.get(0).revision());
        // Recheck the account and the entire membership, including retired and newly added hosts, together.
        if (rows.size() != 1 || !definitions.equals(fields.listFields(cluster))
                || !before.equals(membership(null, DETAIL_FILTER, scope))) throw unavailable();
        return rows.get(0);
    }

    private List<ChatMember> detailMembers(long actor, long cluster, Map<String, Long> generations,
                                           List<ClusterCustomFieldVO> definitions) {
        if (generations.isEmpty()) return List.of();
        var named = new NamedParameterJdbcTemplate(jdbc);
        var ids = List.copyOf(generations.keySet());
        var fieldIds = definitions.stream().map(ClusterCustomFieldVO::getId).toList();
        var members = new ArrayList<ChatMember>(ids.size());
        String sql = """
                SELECT m.agent_id, a.id, h.agent_id, h.generation, a.hostname, a.ip, a.status,
                       v.agent_id, v.field_id, v.value_json
                FROM cluster_agent m JOIN agent a ON a.id=m.agent_id
                JOIN host_identity h ON h.agent_id=a.id AND h.active=1
                LEFT JOIN cluster_agent_field v ON v.cluster_id=m.cluster_id AND v.agent_id=m.agent_id AND %s
                WHERE m.cluster_id=:cluster AND (h.agent_id,h.generation) IN (:pairs)
                  AND EXISTS (SELECT 1 FROM sys_user u WHERE u.id=:actor AND u.status=1)
                ORDER BY m.agent_id, v.field_id
                """.formatted(fieldIds.isEmpty() ? "1=0" : "v.field_id IN (:fields)");
        for (int start = 0; start < ids.size(); start += DETAIL_BATCH) {
            var batch = ids.subList(start, Math.min(start + DETAIL_BATCH, ids.size()));
            var pairs = batch.stream().map(id -> new Object[]{id, generations.get(id)}).toList();
            named.query(sql, Map.of("cluster", cluster, "actor", actor, "pairs", pairs, "fields", fieldIds), rs -> {
                boolean more = rs.next();
                for (String id : batch) {
                    // SQL collation may match aliases on any join. Accept only the exact ordered batch.
                    if (!more || !id.equals(rs.getString(1)) || !id.equals(rs.getString(2))
                            || !id.equals(rs.getString(3)) || generations.get(id) != rs.getLong(4)) throw unavailable();
                    String hostname = rs.getString(5);
                    String ip = rs.getString(6);
                    int status = rs.getInt(7);
                    var values = new HashMap<Long, Object>();
                    do {
                        String owner = rs.getString(8);
                        if (owner != null) {
                            if (!id.equals(owner) || values.put(rs.getLong(9), fieldValue(rs.getString(10))) != null) {
                                throw unavailable();
                            }
                        }
                        more = rs.next();
                    } while (more && id.equals(rs.getString(1)));
                    members.add(new ChatMember(id, hostname, ip, status, Map.copyOf(values)));
                }
                if (more) throw unavailable();
                return null;
            });
        }
        return List.copyOf(members);
    }

    private static Object fieldValue(String raw) {
        try {
            Object value = FIELD_VALUE.readValue(raw);
            if (value instanceof String) return value;
            if (value instanceof List<?> items && items.stream().allMatch(String.class::isInstance)) return List.copyOf(items);
        } catch (IOException invalid) {
            throw unavailable();
        }
        throw unavailable();
    }

    public List<ClusterVO> list(long actor) {
        return summaries(load(actor, true, null));
    }

    public List<ClusterVO> byAgent(long actor, String agentId) {
        if (agentId == null || agentId.isBlank()) throw BusinessException.coded(403, "HOST_ACCESS_DENIED");
        return summaries(load(actor, true, agentId));
    }

    private List<ClusterVO> summaries(Catalog catalog) {
        if (catalog.groups().isEmpty()) return List.of();
        var definitions = fields.listAllFields();
        var online = new HashMap<String, Boolean>();
        return catalog.groups().stream().map(group -> {
            var row = group.summary();
            row.setCustomFields(definitions.getOrDefault(row.getId(), List.of()));
            var totals = new Totals();
            for (var id : group.ids()) {
                if (online.computeIfAbsent(id, connections::isConnected)) totals.add(catalog.samples().get(id));
            }
            totals.apply(row, group.ids().size());
            return row;
        }).toList();
    }

    public static void summarize(ClusterVO cluster, List<Agent> agents, AgentConnectionProbe connections) {
        var totals = new Totals();
        for (var agent : agents) {
            if (connections.isConnected(agent.getId())) {
                totals.add(new Metrics(agent.getCpuUsage(), agent.getMemUsage(), agent.getDiskUsage()));
            }
        }
        totals.apply(cluster, agents.size());
    }

    private Catalog load(long actor, boolean metrics, String requiredMember) {
        var groups = new LinkedHashMap<Long, Group>();
        String scope = requiredMember == null ? "" : MEMBER_FILTER;
        Object[] args = requiredMember == null ? new Object[0] : new Object[]{requiredMember};
        jdbc.query("""
                SELECT id, name, description, membership_revision, created_by, created_at, updated_at,
                       appearance_icon, appearance_color FROM cluster c
                """ + scope + " ORDER BY c.id", rs -> {
            long id = rs.getLong("id");
            long revision = rs.getLong("membership_revision");
            if (id <= 0 || revision <= 0 || groups.containsKey(id)) throw unavailable();
            var summary = ClusterVO.builder().id(id).name(rs.getString("name")).description(rs.getString("description"))
                    .createdBy(rs.getObject("created_by", Long.class)).createdAt(rs.getObject("created_at", LocalDateTime.class))
                    .updatedAt(rs.getObject("updated_at", LocalDateTime.class))
                    .appearance(InventoryAppearance.fromStored(rs.getString("appearance_icon"), rs.getString("appearance_color")))
                    .build();
            groups.put(id, new Group(summary, revision, new ArrayList<>()));
        }, args);
        var samples = new HashMap<String, Metrics>();
        var before = membership(metrics ? samples : null, scope, args);
        Set<String> visible = access.requireActiveAgentIds(actor);
        if (requiredMember != null && !visible.contains(requiredMember)) {
            throw BusinessException.coded(403, "HOST_ACCESS_DENIED");
        }
        // A fresh scalar read detects replacements even if the new membership has the same size.
        if (!before.equals(membership(null, scope, args))) throw unavailable();
        for (var member : before) {
            var group = groups.get(member.cluster());
            if (group == null || group.revision() != member.revision()) throw unavailable();
            if (member.id() != null && member.active() && visible.contains(member.id())) group.ids().add(member.id());
        }
        if (before.stream().map(Member::cluster).distinct().count() != groups.size()) throw unavailable();
        return new Catalog(groups.values().stream()
                .filter(group -> requiredMember == null || group.ids().contains(requiredMember)).toList(), samples);
    }

    private List<Member> membership(Map<String, Metrics> samples, String scope, Object[] args) {
        String columns = samples == null ? "" : ", a.cpu_usage, a.mem_usage, a.disk_usage";
        return jdbc.query("""
                SELECT c.id, c.membership_revision, m.agent_id, a.id, h.generation, h.active, h.agent_id %s
                FROM cluster c LEFT JOIN cluster_agent m ON m.cluster_id=c.id
                LEFT JOIN agent a ON a.id=m.agent_id LEFT JOIN host_identity h ON h.agent_id=a.id
                %s ORDER BY c.id, m.agent_id
                """.formatted(columns, scope), rs -> {
            var result = new ArrayList<Member>();
            long previousCluster = -1;
            String previousId = null;
            while (rs.next()) {
                long cluster = rs.getLong(1);
                String id = rs.getString(3);
                String identity = rs.getString(7);
                if (id != null && (id.isBlank() || !id.equals(rs.getString(4))
                        || identity != null && !id.equals(identity)
                        || cluster == previousCluster && id.equals(previousId))) throw unavailable();
                Long generation = rs.getObject(5, Long.class);
                boolean active = generation != null && generation > 0 && rs.getInt(6) == 1;
                result.add(new Member(cluster, rs.getLong(2), id, generation, active));
                if (samples != null && active && !samples.containsKey(id)) {
                    samples.put(id, new Metrics(rs.getObject(8, Double.class), rs.getObject(9, Double.class),
                            rs.getObject(10, Double.class)));
                }
                previousCluster = cluster;
                previousId = id;
            }
            return result;
        }, args);
    }

    private static BusinessException unavailable() {
        return BusinessException.coded(503, "CLUSTER_MEMBERS_UNAVAILABLE");
    }

    private static final class Totals {
        private int online;
        private final Average cpu = new Average();
        private final Average memory = new Average();
        private final Average disk = new Average();

        void add(Metrics sample) {
            online++;
            cpu.add(sample.cpu());
            memory.add(sample.memory());
            disk.add(sample.disk());
        }

        void apply(ClusterVO row, int size) {
            row.setAgentCount(size);
            row.setOnlineAgentCount(online);
            row.setAvgCpuUsage(cpu.value());
            row.setAvgMemUsage(memory.value());
            row.setAvgDiskUsage(disk.value());
        }
    }

    private static final class Average {
        private double sum;
        private int count;

        void add(Double value) {
            if (value != null) { sum += value; count++; }
        }

        Double value() { return count == 0 ? null : Math.round(sum / count * 10d) / 10d; }
    }
}
