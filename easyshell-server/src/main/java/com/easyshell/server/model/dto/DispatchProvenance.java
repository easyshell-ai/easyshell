package com.easyshell.server.model.dto;

import com.easyshell.server.ai.resource.ResourceScope;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Frozen source identity, distinct from risk authority. No mutable entities or request objects. */
public record DispatchProvenance(int version, Mode mode, Long actorUserId, DispatchSource source,
        String sessionId, String rootWorkId, String parentWorkId, String scopeSnapshotId, String scopeDigest,
        long cancellationGeneration, long rootCancellationGeneration, ResourceScope resourceScope,
        List<ResourceScope> hostProofs, Incident incident) {
    public enum Mode { GLOBAL, RESOURCE, HOST_SELECTION }

    public record Incident(long planId, long planVersion, long incidentId, String firstRunId) {
        public Incident {
            if (planId <= 0 || planVersion <= 0 || incidentId <= 0 || firstRunId == null
                    || firstRunId.isBlank() || firstRunId.length() > 64) throw invalid();
        }
    }

    public DispatchProvenance(int version, Mode mode, Long actorUserId, DispatchSource source,
            String sessionId, String rootWorkId, String parentWorkId, String scopeSnapshotId, String scopeDigest,
            long cancellationGeneration, long rootCancellationGeneration, ResourceScope resourceScope,
            List<ResourceScope> hostProofs) {
        this(version, mode, actorUserId, source, sessionId, rootWorkId, parentWorkId, scopeSnapshotId, scopeDigest,
                cancellationGeneration, rootCancellationGeneration, resourceScope, hostProofs, null);
    }

    public DispatchProvenance(int version, Mode mode, Long actorUserId, DispatchSource source,
            String sessionId, String rootWorkId, String parentWorkId, String scopeSnapshotId, String scopeDigest,
            long cancellationGeneration, long rootCancellationGeneration, ResourceScope resourceScope) {
        this(version, mode, actorUserId, source, sessionId, rootWorkId, parentWorkId, scopeSnapshotId, scopeDigest,
                cancellationGeneration, rootCancellationGeneration, resourceScope, List.of());
    }

    public DispatchProvenance {
        if (mode == null || actorUserId == null || actorUserId <= 0
                || (version == 3) != (incident != null)
                || cancellationGeneration < 0 || rootCancellationGeneration < 0
                || ((mode == Mode.RESOURCE) != (resourceScope != null))) throw invalid();
        hostProofs = List.copyOf(Objects.requireNonNull(hostProofs));
        if (mode == Mode.HOST_SELECTION) {
            if ((version != 2 && version != 3) || hostProofs.isEmpty() || source == null
                    || incident != null && hostProofs.size() != 1
                    || source.type() != DispatchSource.Type.CHAT_SESSION) throw invalid();
            var ids = new java.util.HashSet<String>();
            for (var proof : hostProofs) {
                if (proof.resourceType() != com.easyshell.server.ai.resource.ResourceType.HOST
                        || !actorUserId.equals(proof.userId()) || !Objects.equals(source.sourceIp(), proof.sourceIp())
                        || proof.hosts().size() != 1 || !proof.resourceId().equals(proof.hosts().get(0).hostId())
                        || proof.resourceGeneration() != proof.hosts().get(0).generation()
                        || !ids.add(proof.resourceId())) throw invalid();
            }
            hostProofs = hostProofs.stream().sorted(Comparator.comparing(ResourceScope::resourceId)).toList();
        } else if (version != 1 || !hostProofs.isEmpty()) throw invalid();
        if (source == null) {
            if (mode != Mode.GLOBAL || sessionId != null || rootWorkId != null || parentWorkId != null
                    || scopeSnapshotId != null || scopeDigest != null || cancellationGeneration != 0
                    || rootCancellationGeneration != 0) throw invalid();
        } else {
            if (sessionId == null || sessionId.isBlank()) throw invalid();
            if (source.type() == DispatchSource.Type.TEAM_WORK) {
                if (rootWorkId == null || rootWorkId.isBlank() || scopeSnapshotId == null || scopeSnapshotId.isBlank()
                        || scopeDigest == null || !scopeDigest.matches("[0-9a-f]{64}")) throw invalid();
            } else if (!source.id().equals(sessionId) || rootWorkId != null || parentWorkId != null
                    || scopeSnapshotId != null || scopeDigest != null || cancellationGeneration != 0
                    || rootCancellationGeneration != 0) throw invalid();
        }
        if (resourceScope != null && (source == null || !actorUserId.equals(resourceScope.userId())
                || !Objects.equals(source.sourceIp(), resourceScope.sourceIp()) || resourceScope.hosts().isEmpty())) throw invalid();
    }

    public static DispatchProvenance global(Long actor) {
        return new DispatchProvenance(1, Mode.GLOBAL, actor, null, null, null, null, null, null, 0, 0, null);
    }

    public boolean resourceBound() { return mode != Mode.GLOBAL; }

    public List<ResourceScope> resourceProofs() {
        return mode == Mode.HOST_SELECTION ? hostProofs : resourceScope == null ? List.of() : List.of(resourceScope);
    }

    public List<TaskTargetSnapshot.Target> allowedTargets() {
        if (!resourceBound()) throw invalid();
        return resourceProofs().stream().flatMap(p -> p.hosts().stream())
                .map(h -> new TaskTargetSnapshot.Target(h.hostId(), h.generation())).toList();
    }

    /** Versioned length prefixes; independent of JSON object/property order. */
    public String canonical() {
        StringBuilder b = new StringBuilder();
        for (Object v : new Object[]{"easyshell.dispatch.provenance.v" + version, mode, actorUserId,
                source == null ? null : source.type(), source == null ? null : source.id(),
                source == null ? null : source.callId(), source == null ? null : source.sourceIp(),
                sessionId, rootWorkId, parentWorkId, scopeSnapshotId, scopeDigest,
                cancellationGeneration, rootCancellationGeneration}) append(b, v);
        if (incident != null) {
            append(b, incident.planId());
            append(b, incident.planVersion());
            append(b, incident.incidentId());
            append(b, incident.firstRunId());
        }
        if (mode == Mode.HOST_SELECTION) append(b, hostProofs.size());
        for (var resourceScope : resourceProofs()) {
            for (Object v : new Object[]{resourceScope.resourceAgentId(), resourceScope.resourceType(),
                    resourceScope.resourceId(), resourceScope.resourceGeneration(), resourceScope.membershipRevision(),
                    resourceScope.hosts().size()}) append(b, v);
            for (var h : resourceScope.hosts().stream().sorted(Comparator.comparing(ResourceScope.HostTarget::hostId)).toList()) {
                append(b, h.hostId()); append(b, h.generation());
            }
        }
        return b.toString();
    }

    private static void append(StringBuilder b, Object value) {
        if (value == null) b.append("-1:");
        else { String text = value.toString(); b.append(text.length()).append(':').append(text); }
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid dispatch provenance"); }
}
