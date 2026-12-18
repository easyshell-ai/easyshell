package com.easyshell.server.ai.capability;

import org.springframework.ai.tool.ToolCallback;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Provider options and dispatch always use the same ordered, immutable selection. */
public final class ToolSnapshot {
    private final Map<String, ToolCallback> dispatch;
    private final List<CapabilityRegistry.Identity> identities;
    private final Map<String, String> reasons;
    private final int schemaBytes;
    private final Long bindingRevision;
    private final Map<String, String> connections;

    ToolSnapshot(Map<CapabilityRegistry.Entry, String> selected, Long bindingRevision) {
        this.bindingRevision = bindingRevision;
        var tools = new LinkedHashMap<String, ToolCallback>();
        var why = new LinkedHashMap<String, String>();
        var sources = new LinkedHashMap<String, String>();
        selected.forEach((entry, reason) -> {
            if (tools.putIfAbsent(entry.name(), entry.callback()) != null) {
                throw new IllegalStateException("Conflicting callback: " + entry.name());
            }
            why.put(entry.name(), reason);
            if (entry.connectionId() != null) sources.put(entry.name(), entry.connectionId());
        });
        dispatch = Collections.unmodifiableMap(tools);
        identities = selected.keySet().stream().map(CapabilityRegistry.Entry::identity).toList();
        reasons = Collections.unmodifiableMap(why);
        connections = Map.copyOf(sources);
        schemaBytes = selected.keySet().stream().mapToInt(CapabilityRegistry.Entry::schemaBytes).sum();
    }

    public Map<String, ToolCallback> dispatch() { return dispatch; }
    public List<ToolCallback> callbacks() { return List.copyOf(dispatch.values()); }
    public List<String> names() { return List.copyOf(dispatch.keySet()); }
    public List<CapabilityRegistry.Identity> identities() { return identities; }
    /** Null for a transient catalog or a restored dispatch batch with no revision proof. */
    public Long bindingRevision() { return bindingRevision; }
    public String connectionId(String name) { return connections.get(name); }
    public boolean isRead(String name, String arguments) {
        if (dispatch.get(name) instanceof OperationTool operation) return operation.isRead(arguments);
        return identities.stream().anyMatch(id -> id.capabilityKey().equals(name)
                && id.effect() == CapabilityRegistry.Effect.READ);
    }
    public Map<String, String> reasons() { return reasons; }
    /** UTF-8 definition bytes, using the same accounting as the selection budget. */
    public int schemaBytes() { return schemaBytes; }
}
