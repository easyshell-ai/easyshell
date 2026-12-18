package com.easyshell.server.service;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.ops.AiOpsIncidentContext;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** Source locks precede all cluster parents, which precede sorted host ledgers.
 * Qualification only: neither assesses risk nor dispatches. */
@Service
public class DispatchProvenanceService {
    private final JdbcTemplate jdbc;
    private final ClusterMembershipService memberships;
    private final HostIdentityService identities;
    private final ObjectMapper json;
    private AiOpsIncidentContext operationsIncidents;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOperationsIncidents(AiOpsIncidentContext operationsIncidents) {
        this.operationsIncidents = operationsIncidents;
    }

    public DispatchProvenanceService(JdbcTemplate jdbc, ClusterMembershipService memberships,
                                    HostIdentityService identities, ObjectMapper json) {
        this.jdbc = jdbc; this.memberships = memberships; this.identities = identities;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public DispatchProvenance capture(DispatchSource source, Long actor, ResourceScope expectedScope) {
        if (source == null) throw invalid();
        var resolved = resolve(source, actor, false, expectedScope);
        check(Objects.equals(resolved.resourceScope(), expectedScope));
        return resolved;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public DispatchProvenance captureSelected(DispatchSource.Selection selection, Long actor) {
        check(selection != null && selection.source().type() == DispatchSource.Type.CHAT_SESSION);
        var source = selection.source();
        check(session(source.id()).binding() == null);
        var links = ChatSessionLinks.read(jdbc, source.id());
        check(links.reviewRef() == null && !links.configuration());
        var start = links.operations();
        var incident = selection.incident();
        check((start == null) == (incident == null));
        if (start != null) {
            check(Objects.equals(actor, start.actorId()) && start.origin().validFor(start.actorId(), start.incidentId())
                    && start.planId() == incident.planId() && Objects.equals(start.planVersion(), incident.planVersion())
                    && Objects.equals(start.incidentId(), incident.incidentId())
                    && incident.firstRunId().equals(start.firstRunId())
                    && operationsIncidents != null && operationsIncidents.permitsChatOperation(selection, actor));
        }
        try {
            return new DispatchProvenance(incident == null ? 2 : 3, DispatchProvenance.Mode.HOST_SELECTION, actor,
                    source, source.id(), null, null, null, null, 0, 0, null, selection.proofs(), incident);
        } catch (RuntimeException failure) { throw invalid(); }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void revalidateSource(DispatchProvenance frozen, Long actor) {
        check(frozen != null && Objects.equals(actor, frozen.actorUserId()));
        if (frozen.source() == null) {
            check(frozen.equals(DispatchProvenance.global(actor)));
            return;
        }
        if (frozen.mode() == DispatchProvenance.Mode.HOST_SELECTION) {
            var selection = new DispatchSource.Selection(frozen.source(), frozen.hostProofs(), frozen.incident());
            check(frozen.equals(captureSelected(selection, actor)));
        } else check(frozen.equals(resolve(frozen.source(), actor, true, frozen.resourceScope())));
    }

    private DispatchProvenance resolve(DispatchSource source, Long actor, boolean recovery, ResourceScope expected) {
        try {
            check(actor != null && actor > 0);
            if (source.type() == DispatchSource.Type.CHAT_SESSION) {
                var session = session(source.id());
                // Compare against the server-frozen scope; do not refresh and silently widen it.
                check((session.binding() == null) == (expected == null));
                if (expected != null) check(session.binding().equals(expected.resourceAgentId())
                        && actor.equals(expected.userId()) && Objects.equals(source.sourceIp(), expected.sourceIp()));
                if (!recovery && expected != null) check(expected.equals(currentChatScope(session.binding(),actor,source.sourceIp())));
                return new DispatchProvenance(1, expected == null ? DispatchProvenance.Mode.GLOBAL : DispatchProvenance.Mode.RESOURCE,
                        actor, source, session.id(), null, null, null, null, 0, 0, expected);
            }
            // Historical TEAM_WORK evidence remains readable, but cannot authorize new dispatch/recovery.
            throw invalid();
        } catch (BusinessException failure) { throw failure; }
        catch (RuntimeException invalid) { throw invalid(); }
    }

    private ResourceScope currentChatScope(String binding,Long actor,String ip) {
        var resources=jdbc.query("SELECT resource_type,resource_id,resource_generation,archived FROM resource_ai_agent WHERE id=?",
                (r,n)->new Object[]{r.getString(1),r.getString(2),r.getLong(3),r.getBoolean(4)},binding);
        check(resources.size()==1 && Boolean.FALSE.equals(resources.get(0)[3]));
        var row=resources.get(0); var type=ResourceType.valueOf((String)row[0]); String id=(String)row[1];
        long generation=(Long)row[2], revision=0;
        var hostIds=new TreeSet<String>();
        if(type==ResourceType.HOST) hostIds.add(id);
        else {
            var snapshot=memberships.snapshot(clusterId(id)).orElseThrow(DispatchProvenanceService::invalid);
            revision=snapshot.revision(); snapshot.members().forEach(m->hostIds.add(m.getAgentId()));
        }
        check(!hostIds.isEmpty()); var targets=new ArrayList<ResourceScope.HostTarget>();
        for(String host:hostIds) {
            var live=identities.lock(host); check(live.active() && live.generation()>0);
            targets.add(new ResourceScope.HostTarget(host,live.generation()));
        }
        return new ResourceScope(binding,type,id,generation,actor,ip,targets,revision);
    }
    /** All cluster locks are acquired before any ledger lock, including GLOBAL selectors. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<TaskTargetSnapshot.Target> lockTargets(TaskCreateRequest request, Long actor,
            DispatchProvenance provenance, ClusterService clusters, TagService tags, HostAclService hosts) {
        check(provenance != null && Objects.equals(actor, provenance.actorUserId()));
        var clusterIds = new TreeSet<Long>();
        if (request.getClusterIds() != null) {
            check(request.getClusterIds().stream().noneMatch(id -> id == null || id <= 0));
            clusterIds.addAll(request.getClusterIds());
        }
        var proofs = provenance.resourceProofs();
        if (provenance.resourceBound()) {
            check(clusterIds.isEmpty() && (request.getTagIds() == null || request.getTagIds().isEmpty()));
            for (var scope : proofs)
                if (scope.resourceType() == ResourceType.CLUSTER) clusterIds.add(clusterId(scope.resourceId()));
        }
        var membership = new TreeMap<Long, ClusterMembershipService.Snapshot>();
        for (Long id : clusterIds) membership.put(id, memberships.snapshot(id).orElseThrow(DispatchProvenanceService::invalid));
        var ids = new TreeSet<String>();
        if (request.getAgentIds() != null) {
            check(request.getAgentIds().stream().noneMatch(id -> id == null || id.isBlank() || id.length() > 64));
            check(new HashSet<>(request.getAgentIds()).size() == request.getAgentIds().size());
            ids.addAll(request.getAgentIds());
        }
        if (!provenance.resourceBound()) {
            for (var entry : membership.values()) for (var member : entry.members()) ids.add(member.getAgentId());
            if (request.getTagIds() != null && !request.getTagIds().isEmpty()) ids.addAll(tags.getAgentIdsByTagIds(request.getTagIds()));
        } else {
            check(!ids.isEmpty());
            var allowedIds = provenance.allowedTargets().stream().map(TaskTargetSnapshot.Target::agentId).toList();
            check(allowedIds.containsAll(ids));
            for (var scope : proofs) {
                if (scope.resourceType() == ResourceType.CLUSTER) {
                    var snapshot = membership.get(clusterId(scope.resourceId()));
                    check(snapshot.revision() == scope.membershipRevision());
                    var current = snapshot.members().stream().map(m -> m.getAgentId()).sorted().toList();
                    check(current.equals(scope.hosts().stream().map(ResourceScope.HostTarget::hostId).toList()));
                } else check(scope.hosts().size() == 1 && scope.hosts().get(0).hostId().equals(scope.resourceId())
                        && scope.hosts().get(0).generation() == scope.resourceGeneration());
            }
        }
        if (ids.isEmpty()) throw new BusinessException(400, "At least one agent must be specified");
        var allLedgers = new TreeSet<>(ids);
        proofs.forEach(scope -> scope.hosts().forEach(h -> allLedgers.add(h.hostId())));
        var live = new TreeMap<String, Long>();
        for (String id : allLedgers) {
            var identity = identities.lock(id);
            check(identity.active() && identity.generation() > 0);
            // A locking projection is a current read even in an established RR transaction.
            check(jdbc.query("SELECT id FROM agent WHERE id=? FOR UPDATE", (r,n) -> r.getString(1), id).size() == 1);
            if (!hosts.isActiveGeneration(actor, id, identity.generation()))
                throw new BusinessException(403, "Host execute permission required");
            live.put(id, identity.generation());
        }
        for (var scope : proofs) {
            for (var target : scope.hosts()) check(Objects.equals(live.get(target.hostId()), target.generation()));
            // Resource rows are read after parent/identity locks: retirement also uses ledger -> resource.
            var resources = jdbc.query("SELECT resource_type,resource_id,resource_generation,archived FROM resource_ai_agent WHERE id=? FOR UPDATE",
                    (r,n) -> new Object[]{r.getString(1),r.getString(2),r.getLong(3),r.getBoolean(4)}, scope.resourceAgentId());
            check(resources.size() == 1); var r = resources.get(0);
            check(scope.resourceType().name().equals(r[0]) && scope.resourceId().equals(r[1])
                    && Objects.equals(scope.resourceGeneration(), r[2]) && Boolean.FALSE.equals(r[3]));
        }
        return ids.stream().map(id -> new TaskTargetSnapshot.Target(id, live.get(id))).toList();
    }

    private Session session(String id) {
        var rows = jdbc.query("SELECT id,resource_agent_id,archived_at FROM ai_chat_session WHERE id=? FOR UPDATE",
                (r,n) -> new Session(r.getString(1),r.getString(2),r.getTimestamp(3) != null), id);
        check(rows.size() == 1 && id.equals(rows.get(0).id()) && !rows.get(0).archived());
        return rows.get(0);
    }

    private static long clusterId(String value) {
        try { long id = Long.parseLong(value); if (id > 0 && Long.toString(id).equals(value)) return id; }
        catch (NumberFormatException ignored) { }
        throw invalid();
    }
    private record Session(String id, String binding, boolean archived) { }
    private static void check(boolean valid) { if (!valid) throw invalid(); }
    public static final String SCOPE_CHANGED = "DISPATCH_SCOPE_CHANGED";
    private static BusinessException invalid() {
        return new BusinessException(409, SCOPE_CHANGED, "Dispatch source or resource scope changed or unavailable");
    }
}
