package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Tag;
import com.easyshell.server.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.TreeSet;

/** Owns host-tag writes and the tag locks shared with classification. */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class HostTagMemberships {
    private final JdbcTemplate jdbc;
    private final HostIdentityService identities;
    private final TagRepository tags;

    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    public OptionalLong currentGeneration(String hostId) {
        return identities.activeGeneration(hostId);
    }

    public void lockActiveHost(String hostId, long expectedGeneration) {
        var current = lockIdentity(hostId);
        if (expectedGeneration <= 0 || current.isEmpty() || current.getAsLong() != expectedGeneration) {
            throw new BusinessException(409, "CLUSTER_CANDIDATE_CHANGED", "Host identity changed while applying tags");
        }
    }

    public void addById(String hostId, long tagId) {
        addById(hostId, tagId, null);
    }

    public void addById(String hostId, long tagId, String expectedName) {
        long expected = currentGeneration(hostId)
                .orElseThrow(() -> new BusinessException(404, "Agent not found"));
        lockActiveHost(hostId, expected);
        if (expectedName != null) requireRegisteredHost(hostId);
        String currentName = requireTag(tagId);
        if (expectedName != null && !expectedName.equals(currentName)) {
            throw new BusinessException(409, "TAG_NAME_CHANGED", "Tag name changed; confirm the current name");
        }
        attach(hostId, tagId);
    }

    public void removeById(String hostId, long tagId) {
        var expected = currentGeneration(hostId);
        var current = lockIdentity(hostId);
        if (expected.isPresent() && !expected.equals(current)) {
            throw new BusinessException(409, "CLUSTER_CANDIDATE_CHANGED", "Host identity changed while removing a tag");
        }
        requireTag(tagId);
        // An inactive ledger can still own an old relation. If a new identity has
        // just appeared, the original request has no authority over its tags.
        if (current.isPresent() && (expected.isPresent() || current.getAsLong() == 0)) detach(hostId, tagId);
    }

    public boolean addByName(String hostId, long expectedGeneration, String name, String color) {
        return addByName(hostId, expectedGeneration, Map.of(name, color)) > 0;
    }

    public record NamedAttachment(long tagId, boolean added) {}

    /**
     * Returns empty when the database's name lookup matches a tag whose locked name
     * differs from the confirmed name. A concurrent insert may require a fresh transaction.
     */
    public Optional<NamedAttachment> addByExactName(String hostId, long expectedGeneration, String name, String color) {
        lockActiveHost(hostId, expectedGeneration);
        var existing = tags.findByName(name);
        long tagId;
        if (existing.isPresent()) {
            tagId = existing.get().getId();
            var names = jdbc.queryForList("SELECT name FROM tag WHERE id=? FOR UPDATE NOWAIT", String.class, tagId);
            if (names.isEmpty()) throw new BusinessException(409, "Tag changed during update");
            if (!name.equals(names.get(0))) return Optional.empty();
        } else {
            tagId = createTag(name, color);
        }
        return Optional.of(new NamedAttachment(tagId, attach(hostId, tagId)));
    }

    public int addByName(String hostId, long expectedGeneration, Map<String, String> colors) {
        if (colors.isEmpty()) return 0;
        lockActiveHost(hostId, expectedGeneration);
        var existing = new TreeMap<Long, String>();
        var missing = new TreeMap<String, String>();
        colors.forEach((name, color) -> {
            var candidate = tags.findByName(name);
            if (candidate.isPresent()) {
                var tag = candidate.get();
                existing.put(tag.getId(), tag.getName());
            } else {
                missing.put(name, color);
            }
        });
        var locked = lockTags(existing.keySet());
        if (!locked.equals(existing)) throw new BusinessException(409, "Tag changed during update");

        // New rows have increasing ids and are locked by their insert. Resolve all
        // existing ids first, and create missing names in the same order across writers.
        var addIds = new TreeSet<>(existing.keySet());
        missing.forEach((name, color) -> addIds.add(createTag(name, color)));
        int changed = 0;
        for (long id : addIds) if (attach(hostId, id)) changed++;
        return changed;
    }

    public Removal removeByName(String hostId, long expectedGeneration, String name) {
        lockActiveHost(hostId, expectedGeneration);
        var candidate = tags.findByName(name);
        if (candidate.isEmpty()) return Removal.TAG_MISSING;
        var tag = candidate.get();
        if (!tag.getName().equals(requireTag(tag.getId()))) {
            throw new BusinessException(409, "Tag changed during update");
        }
        return detach(hostId, tag.getId()) ? Removal.REMOVED : Removal.NOT_ATTACHED;
    }

    public enum Removal { TAG_MISSING, NOT_ATTACHED, REMOVED }

    public Map<Long, String> lockTags(Collection<Long> tagIds) {
        var locked = new TreeMap<Long, String>();
        for (long id : new TreeSet<>(tagIds)) {
            List<String> names = jdbc.queryForList("SELECT name FROM tag WHERE id=? FOR UPDATE", String.class, id);
            if (!names.isEmpty()) locked.put(id, names.get(0));
        }
        return locked;
    }

    public void deleteTag(long tagId) {
        requireTag(tagId);
        // The bulk delete is a current write even if authorization used an older RR snapshot.
        jdbc.update("DELETE FROM agent_tag WHERE tag_id=?", tagId);
        jdbc.update("DELETE FROM tag WHERE id=?", tagId);
    }

    /** Lifecycle has already locked the retiring identity. */
    public void deleteRetiredHostTags(String hostId) {
        var tagIds = jdbc.queryForList("SELECT tag_id FROM agent_tag WHERE agent_id=? ORDER BY tag_id", Long.class, hostId);
        lockTags(tagIds);
        for (long id : tagIds) detach(hostId, id);
    }

    private OptionalLong lockIdentity(String hostId) {
        var generations = jdbc.query("SELECT generation,active FROM host_identity WHERE agent_id=? FOR UPDATE",
                (rs, row) -> rs.getBoolean(2) ? rs.getLong(1) : 0L, hostId);
        return generations.isEmpty() ? OptionalLong.empty() : OptionalLong.of(generations.get(0));
    }

    private String requireTag(long tagId) {
        String name = lockTags(List.of(tagId)).get(tagId);
        if (name == null) throw new BusinessException(404, "Tag not found");
        return name;
    }

    private void requireRegisteredHost(String hostId) {
        boolean available = Boolean.TRUE.equals(jdbc.query("""
                SELECT lifecycle_state, registered_at, last_heartbeat, agent_version FROM agent
                WHERE id=? FOR UPDATE
                """, rs -> rs.next() && !"DELETING".equals(rs.getString("lifecycle_state"))
                && Agent.hasRegistrationEvidence(rs.getObject("registered_at") != null,
                        rs.getObject("last_heartbeat") != null, rs.getString("agent_version")), hostId));
        if (!available) throw new BusinessException(409, "TAG_HOST_CHANGED", "Host is no longer registered and available");
    }

    private long createTag(String name, String color) {
        Tag tag = new Tag();
        tag.setName(name);
        tag.setColor(color);
        return tags.save(tag).getId();
    }

    private boolean attach(String hostId, long tagId) {
        if (!jdbc.queryForList("SELECT tag_id FROM agent_tag WHERE tag_id=? AND agent_id=? FOR UPDATE",
                Long.class, tagId, hostId).isEmpty()) return false;
        jdbc.update("INSERT INTO agent_tag(tag_id,agent_id,created_at) VALUES(?,?,CURRENT_TIMESTAMP(6))", tagId, hostId);
        advanceMembership(tagId);
        return true;
    }

    private boolean detach(String hostId, long tagId) {
        if (jdbc.update("DELETE FROM agent_tag WHERE tag_id=? AND agent_id=?", tagId, hostId) == 0) return false;
        advanceMembership(tagId);
        return true;
    }

    private void advanceMembership(long tagId) {
        // The tag lock is held by the caller. A no-op must not invalidate a pending confirmation.
        jdbc.update("UPDATE tag SET membership_revision=membership_revision+1 WHERE id=?", tagId);
    }
}
