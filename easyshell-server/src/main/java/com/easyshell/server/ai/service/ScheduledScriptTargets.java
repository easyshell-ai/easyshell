package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskTargetSnapshot.Target;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Full, generation-bound coverage for ordinary scripts. The scheduled intent owns actor authorization. */
@Service
public class ScheduledScriptTargets {
    private static final int MAX_HOSTS = 50;
    private static final int MAX_SELECTOR_LENGTH = 4096;
    private static final String LOCK = " FOR UPDATE";
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public ScheduledScriptTargets(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    public record Snapshot(String type, List<String> selectors, List<Target> targets,
                           List<String> missing, String fingerprint) {
        public Snapshot {
            selectors = List.copyOf(selectors);
            targets = List.copyOf(targets);
            missing = List.copyOf(missing);
        }

        public boolean complete() {
            return missing.isEmpty() && !selectors.isEmpty() && !targets.isEmpty()
                    && targets.size() <= MAX_HOSTS && fingerprint != null && !fingerprint.isBlank();
        }

        public List<String> agents() {
            return targets.stream().map(Target::agentId).toList();
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Snapshot capture(AiScheduledTask task) {
        String type = Objects.toString(task.getTargetType(), "");
        var missing = new TreeSet<String>();
        var selectors = selectors(type, task.getTargetIds(), missing);
        // A joined transaction may already have opened a MySQL repeatable-read snapshot.
        boolean lock = TransactionSynchronizationManager.isActualTransactionActive() && !readCommitted();
        Long actor = task.executionActor();
        if (task.isSecurityScan() || task.requiresCreatorReview() || actor == null || actor <= 0
                || !jdbc.queryForList("SELECT status FROM sys_user WHERE id=?" + (lock ? LOCK : ""),
                Integer.class, actor).equals(List.of(1))) {
            missing.add("INVALID_ACTOR");
            return snapshot(type, selectors, List.of(), missing, List.of());
        }
        if (selectors.isEmpty()) return snapshot(type, selectors, List.of(), missing, List.of());
        return resolve(type, selectors, missing, null, lock, lock ? LOCK : "");
    }

    /** Lock order after the occurrence: cluster parents, sorted ledgers, then tag parents. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireCurrent(Snapshot snapshot) {
        if (!valid(snapshot) || !snapshot.equals(resolve(snapshot.type(), snapshot.selectors(),
                new TreeSet<>(), snapshot.agents(), true, LOCK))) {
            throw BusinessException.coded(409, "SCHEDULE_TARGETS_CHANGED");
        }
    }

    /** The socket fence holds an identity on another connection. Never try to reacquire it here. */
    public boolean current(Snapshot snapshot) {
        if (!valid(snapshot) || !TransactionSynchronizationManager.isActualTransactionActive()) return false;
        try {
            if (!readCommitted()) return false;
            // Shared locks let sibling jobs in one wave validate the same group concurrently on MySQL.
            String groupLock = "agent".equals(snapshot.type()) ? "" : jdbc.execute((ConnectionCallback<String>) c ->
                    "MySQL".equals(c.getMetaData().getDatabaseProductName()) ? " FOR SHARE NOWAIT" : " FOR UPDATE NOWAIT");
            return snapshot.equals(resolve(snapshot.type(), snapshot.selectors(), new TreeSet<>(),
                    snapshot.agents(), false, groupLock));
        } catch (DataAccessException unavailable) {
            return false;
        }
    }

    private boolean readCommitted() {
        Integer isolation = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
        if (isolation == null) isolation = jdbc.execute((ConnectionCallback<Integer>) Connection::getTransactionIsolation);
        return Integer.valueOf(Connection.TRANSACTION_READ_COMMITTED).equals(isolation);
    }

    private static boolean valid(Snapshot snapshot) {
        if (snapshot == null || !snapshot.complete()) return false;
        var gaps = new TreeSet<String>();
        var selectors = selectors(snapshot.type(), String.join(",", snapshot.selectors()), gaps);
        var agents = snapshot.agents();
        return gaps.isEmpty() && selectors.equals(snapshot.selectors())
                && agents.equals(List.copyOf(new TreeSet<>(agents)));
    }

    private static List<String> selectors(String type, String csv, Set<String> missing) {
        if (!"agent".equals(type) && !"cluster".equals(type) && !"tag".equals(type)) {
            missing.add("INVALID_TYPE");
            return List.of();
        }
        if (csv == null || csv.isBlank() || csv.length() > MAX_SELECTOR_LENGTH) {
            missing.add("INVALID_SELECTORS");
            return List.of();
        }
        var agents = new TreeSet<String>();
        var groups = new TreeSet<Long>();
        for (String field : csv.split(",", -1)) {
            String id = field.trim();
            if (id.isBlank()) {
                missing.add("EMPTY_SELECTOR");
            } else if ("agent".equals(type)) {
                if (id.length() > 64) missing.add("INVALID_AGENT");
                else agents.add(id);
            } else {
                try {
                    long group = Long.parseLong(id);
                    if (group > 0 && Long.toString(group).equals(id)) groups.add(group);
                    else missing.add("INVALID_SELECTOR:" + id);
                } catch (NumberFormatException invalid) {
                    missing.add("INVALID_SELECTOR:" + id);
                }
            }
        }
        return "agent".equals(type) ? List.copyOf(agents) : groups.stream().map(String::valueOf).toList();
    }

    private Snapshot resolve(String type, List<String> selectors, Set<String> missing,
                             List<String> expected, boolean lockHosts, String groupLock) {
        Map<String, Host> pinned = null;
        if (lockHosts && "cluster".equals(type)) {
            lockParents("cluster", selectors, missing);
        } else if (lockHosts && "tag".equals(type)) {
            // Tag writers take the identity first. Only a joined RR claim needs a discovery hint;
            // an admission already knows exactly which identities it can lock.
            var candidates = expected != null ? expected : agents(type, selectors, members(type, selectors, ""));
            pinned = candidates.size() > MAX_HOSTS ? Map.of() : hosts(candidates, true);
            lockParents("tag", selectors, missing);
        }

        // Never expand the set of identity locks after locking tags, even if a host has just joined.
        var members = members(type, selectors, groupLock);
        var ids = agents(type, selectors, members);
        if (!"agent".equals(type)) {
            var uncovered = new TreeSet<>(selectors);
            for (Member member : members) {
                if (member.revision() > 0) uncovered.remove(Long.toString(member.selector()));
            }
            for (String id : uncovered) missing.add(type + ":" + id);
        }
        if (ids.isEmpty()) missing.add("EMPTY_TARGETS");
        if (ids.size() > MAX_HOSTS) {
            missing.add("TARGET_LIMIT");
            return snapshot(type, selectors, List.of(), missing, List.of());
        }
        if (expected != null && !expected.equals(ids)) {
            missing.add("MEMBERSHIP_CHANGED");
            return snapshot(type, selectors, List.of(), missing, members);
        }
        var hosts = pinned != null ? pinned : hosts(ids, lockHosts);
        var targets = new ArrayList<Target>();
        for (String id : ids) {
            Host host = hosts.get(id);
            // Preserve the generation of offline members in the evidence. No gap is dispatchable.
            if (host == null || id.isBlank() || id.length() > 64 || host.generation() <= 0) {
                missing.add(id);
                continue;
            }
            targets.add(new Target(id, host.generation()));
            if (!host.available()) missing.add(id);
        }
        return snapshot(type, selectors, targets, missing, members);
    }

    private void lockParents(String table, List<String> selectors, Set<String> missing) {
        for (String id : selectors) {
            if (jdbc.queryForList("SELECT id FROM " + table + " WHERE id=? FOR UPDATE",
                    Long.class, Long.parseLong(id)).isEmpty()) missing.add(table + ":" + id);
        }
    }

    private record Member(long selector, long revision, String agent, LocalDateTime joined) {}

    private List<Member> members(String type, List<String> selectors, String lock) {
        if ("agent".equals(type)) return List.of();
        String sql = "cluster".equals(type) ? """
                SELECT c.id,c.membership_revision,m.agent_id,m.created_at
                FROM cluster c JOIN cluster_agent m ON m.cluster_id=c.id WHERE c.id IN (:ids)
                """ : """
                SELECT t.id,t.membership_revision,m.agent_id,m.created_at
                FROM tag t JOIN agent_tag m ON m.tag_id=t.id WHERE t.id IN (:ids)
                """;
        // Bound edges, not live hosts. Fifty hosts can each belong to every selected group.
        var rows = named.query(sql + " LIMIT :limit" + lock, Map.of(
                "ids", selectors.stream().map(Long::valueOf).toList(), "limit", selectors.size() * MAX_HOSTS + 1),
                (rs, n) -> new Member(rs.getLong(1), rs.getLong(2), rs.getString(3),
                        rs.getObject(4, LocalDateTime.class)));
        rows.sort(Comparator.comparingLong(Member::selector).thenComparing(Member::agent));
        return rows;
    }

    private static List<String> agents(String type, List<String> selectors, List<Member> members) {
        return "agent".equals(type) ? selectors : members.stream().map(Member::agent).distinct().sorted().toList();
    }

    private record Host(long generation, boolean available) {}

    private Map<String, Host> hosts(List<String> ids, boolean lock) {
        if (ids.isEmpty()) return Map.of();
        var hosts = new HashMap<String, Host>();
        if (!lock) {
            named.query("""
                    SELECT h.agent_id,h.generation,h.active,a.id,a.status,a.lifecycle_state
                    FROM host_identity h JOIN agent a ON a.id=h.agent_id WHERE h.agent_id IN (:ids)
                    """, Map.of("ids", ids), rs -> {
                // Check both stored spellings against the requested ID even on case-insensitive storage.
                String id = rs.getString(1);
                if (id.equals(rs.getString(4))) hosts.put(id, new Host(rs.getLong(2),
                        rs.getInt(3) == 1 && rs.getInt(5) == 1 && rs.getString(6) == null));
            });
            return hosts;
        }

        // Lock ledgers in exactly the Java order used by TaskService and retirement, independent of
        // the database collation or join plan. A missing identity is never created by validation.
        var ledgers = new HashMap<String, Host>();
        for (String id : ids) {
            jdbc.query("SELECT agent_id,generation,active FROM host_identity WHERE agent_id=? FOR UPDATE", rs -> {
                if (id.equals(rs.getString(1))) ledgers.put(id, new Host(rs.getLong(2), rs.getInt(3) == 1));
            }, id);
        }
        named.query("SELECT id,status,lifecycle_state FROM agent WHERE id IN (:ids) FOR UPDATE",
                Map.of("ids", ids), rs -> {
            String id = rs.getString(1);
            var ledger = ledgers.get(id);
            if (ledger != null) {
                hosts.put(id, new Host(ledger.generation(),
                        ledger.available() && rs.getInt(2) == 1 && rs.getString(3) == null));
            }
        });
        return hosts;
    }

    private static Snapshot snapshot(String type, List<String> selectors, List<Target> targets,
                                     Set<String> missing, List<Member> members) {
        // Include every edge, even if another selector covers the same host. The group revision
        // and each attachment time distinguish a leave/rejoin from uninterrupted membership.
        var key = new StringBuilder(type);
        for (String id : selectors) key.append("|s").append(id.length()).append(':').append(id);
        for (Member member : members) {
            key.append("|m").append(member.selector()).append(':').append(member.revision()).append(':')
                    .append(member.agent().length()).append(':').append(member.agent()).append(':').append(member.joined());
        }
        for (Target target : targets) key.append("|h").append(target.agentId().length()).append(':')
                .append(target.agentId()).append(':').append(target.generation());
        for (String gap : missing) key.append("|x").append(gap.length()).append(':').append(gap);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.toString().getBytes(StandardCharsets.UTF_8));
            return new Snapshot(type, selectors, targets, List.copyOf(missing), HexFormat.of().formatHex(hash));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
