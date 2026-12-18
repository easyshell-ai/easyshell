package com.easyshell.server.service;

import com.easyshell.server.repository.AgentRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Permanent identity ledger. The pair (agentId, generation), never the IP, identifies a host. */
@Service
public class HostIdentityService {
    private static final int GENERATION_BATCH_SIZE = 500;
    private static final String LIVE_IDENTITY = " FROM host_identity i JOIN agent a ON a.id = i.agent_id "
            + "WHERE i.active = 1 AND i.generation > 0";

    private final JdbcTemplate jdbc;
    private final AgentRepository agents;
    private final ApplicationEventPublisher events;

    public record IdentityChanged(String agentId) {}

    public HostIdentityService(JdbcTemplate jdbc, AgentRepository agents) {
        this(jdbc, agents, event -> {});
    }

    @Autowired
    public HostIdentityService(JdbcTemplate jdbc, AgentRepository agents, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.agents = agents;
        this.events = events;
    }

    /** Acquire before reading or changing an agent; retained until the caller commits. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Identity lock(String agentId) {
        jdbc.update("INSERT INTO host_identity (agent_id, generation, active) VALUES (?, 0, 0) "
                + "ON DUPLICATE KEY UPDATE agent_id = agent_id", agentId);
        return lockExisting(agentId);
    }

    /** Credential traffic may only lock an existing ledger row. Missing identities are never allocated here. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Identity lockExisting(String agentId) {
        return jdbc.query("SELECT agent_id, generation, active FROM host_identity WHERE agent_id = ? FOR UPDATE",
                rs -> rs.next() ? new Identity(rs.getString(1), rs.getLong(2), rs.getBoolean(3)) : null, agentId);
    }

    /**
     * Rotate an existing live identity after an explicit human recovery. The old generation
     * stops validating immediately; the caller must also remove its bound keys in the same
     * transaction before issuing the new enrollment token.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Identity rotate(Identity locked) {
        if (locked == null || locked.generation() <= 0) {
            throw new IllegalArgumentException("Cannot rotate an identity that was never active");
        }
        return nextGeneration(locked);
    }

    /** Called under lock when an agent is present or is being created. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Identity activate(Identity locked) {
        if (locked.active()) return locked;
        return nextGeneration(locked);
    }

    private Identity nextGeneration(Identity locked) {
        long next = Math.addExact(locked.generation(), 1);
        jdbc.update("UPDATE host_identity SET generation = ?, active = 1 WHERE agent_id = ?", next, locked.agentId());
        events.publishEvent(new IdentityChanged(locked.agentId()));
        return new Identity(locked.agentId(), next, true);
    }

    /**
     * A retired identity is one that existed before (generation &gt; 0) but is not active.
     * The insert performed by {@link #lock(String)} leaves generation 0, so a never-seen id
     * is distinguishable from a host that was deleted in the console.
     */
    public boolean retired(Identity locked) {
        return locked != null && locked.generation() > 0 && !locked.active();
    }

    /** Retire without deleting the ledger row. Caller must hold the lock. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void retire(Identity locked) {
        jdbc.update("UPDATE host_identity SET active = 0 WHERE agent_id = ?", locked.agentId());
        if (locked.active()) events.publishEvent(new IdentityChanged(locked.agentId()));
    }

    /**
     * Backfill existing agents before any ACL migration. Sorted locks avoid batch deadlocks;
     * missing agents are skipped, and repeated calls preserve existing generations.
     * The caller must obtain candidate IDs from the agent table, not from IP addresses.
     */
    @Transactional
    public void initializeExisting(Collection<String> agentIds) {
        List<String> sorted = agentIds.stream().distinct().sorted().toList();
        for (String id : sorted) {
            Identity identity = lock(id);
            if (agents.existsById(id)) activate(identity);
        }
    }

    public record Identity(String agentId, long generation, boolean active) { }

    /** All hosts with a live identity; one query instead of one per host. */
    public java.util.Set<String> activeAgentIds() {
        var ids = new java.util.HashSet<String>();
        jdbc.query("SELECT i.agent_id,a.id" + LIVE_IDENTITY, rs -> {
            String id = rs.getString(1);
            if (id.equals(rs.getString(2))) ids.add(id);
        });
        return ids;
    }

    /** Capture the exact identity pair before loading a global inventory. */
    public Map<String, Long> liveInventory(Integer status) {
        var result = new java.util.LinkedHashMap<String, Long>();
        jdbc.query("SELECT i.agent_id,a.id,i.generation" + LIVE_IDENTITY
                + (status == null ? "" : " AND a.status=?") + " ORDER BY i.agent_id", rs -> {
            String id = rs.getString(1);
            if (id.equals(rs.getString(2))) result.put(id, rs.getLong(3));
        }, status == null ? new Object[0] : new Object[]{status});
        return Collections.unmodifiableMap(result);
    }

    /** Read projection only. Execution must independently revalidate the frozen identity. */
    @Transactional(readOnly = true)
    public Map<String, Long> activeGenerations(Collection<String> agentIds) {
        if (agentIds == null || agentIds.isEmpty()) return Map.of();
        List<String> ids = agentIds.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        Map<String, Long> generations = new HashMap<>();
        for (int start = 0; start < ids.size(); start += GENERATION_BATCH_SIZE) {
            List<String> batch = ids.subList(start, Math.min(start + GENERATION_BATCH_SIZE, ids.size()));
            String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
            var requested = new java.util.HashSet<>(batch);
            jdbc.query("SELECT i.agent_id, i.generation,a.id" + LIVE_IDENTITY + " AND i.agent_id IN (" + placeholders + ")",
                    rs -> {
                        String id = rs.getString(1);
                        if (requested.contains(id) && id.equals(rs.getString(3))) generations.put(id, rs.getLong(2));
                    }, batch.toArray());
        }
        return Map.copyOf(generations);
    }

    /** Read-only identity check for live sessions; grants no account or dispatch authority. */
    public java.util.OptionalLong activeGeneration(String agentId) {
        if (agentId == null || agentId.isBlank()) return java.util.OptionalLong.empty();
        return jdbc.query("SELECT i.agent_id,a.id,i.generation" + LIVE_IDENTITY + " AND i.agent_id = ?",
                rs -> rs.next() && agentId.equals(rs.getString(1)) && agentId.equals(rs.getString(2))
                        ? java.util.OptionalLong.of(rs.getLong(3)) : java.util.OptionalLong.empty(), agentId);
    }
}
