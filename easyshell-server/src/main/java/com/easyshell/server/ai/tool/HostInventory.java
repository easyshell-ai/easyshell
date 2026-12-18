package com.easyshell.server.ai.tool;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.AgentTagRepository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Inventory loaders accept only prequalified IDs. Callers revalidate their scope before disclosure. */
public final class HostInventory {
    public static final int BATCH_SIZE = 500;

    private HostInventory() {}

    public static Map<String, Agent> exactBatch(AgentRepository hosts, List<String> ids) {
        var found = new HashMap<String, Agent>();
        for (Agent host : hosts.findAllById(ids)) {
            if (found.put(host.getId(), host) != null) throw unavailable();
        }
        if (found.size() != ids.size() || !found.keySet().containsAll(ids)) throw unavailable();
        return found;
    }

    public static Map<String, List<String>> labels(AgentTagRepository tags, List<String> ids, boolean scoped) {
        var result = new HashMap<String, List<String>>();
        for (int start = 0; start < ids.size(); start += BATCH_SIZE) {
            var batch = ids.subList(start, Math.min(start + BATCH_SIZE, ids.size()));
            var requested = new HashSet<>(batch);
            for (var row : tags.labels(batch)) {
                String id = row.getAgentId();
                String name = row.getName();
                if (!requested.contains(id) || scoped && name == null) throw unavailable();
                result.computeIfAbsent(id, ignored -> new ArrayList<>()).add(name == null ? "unknown" : name);
            }
        }
        return result;
    }

    static BusinessException unavailable() {
        return BusinessException.coded(409, "HOST_INVENTORY_CHANGED");
    }
}
