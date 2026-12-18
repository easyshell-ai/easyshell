package com.easyshell.server.ai.resource;

import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.ClusterMembershipService;
import org.springframework.dao.DataAccessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.sql.Connection;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.easyshell.server.ai.resource.ResourceQualification.Reason.*;
import static com.easyshell.server.ai.resource.ResourceQualification.ResourceState.*;

@Service
public class ResourceAgentService {
    public static final String HOST_TEMPLATE_KEY = "resource-host";
    public static final String CLUSTER_TEMPLATE_KEY = "resource-cluster";

    private final ResourceAgentRepository resources;
    private final LiteUserAccess users;
    private final AgentRepository hosts;
    private final ClusterRepository clusters;
    private final ClusterMembershipService clusterMemberships;
    private final AgentDefinitionRepository templates;
    private final JdbcTemplate jdbc;
    private final ResourceHostScopes hostScopes;
    private final TransactionTemplate fresh;
    private final TransactionTemplate freshRead;
    private final TransactionTemplate joining;
    private final boolean resourceChatEnabled;

    public ResourceAgentService(ResourceAgentRepository resources, LiteUserAccess users, AgentRepository hosts,
                                ClusterRepository clusters,
                                AgentDefinitionRepository templates, JdbcTemplate jdbc,
                                PlatformTransactionManager transactionManager,
                                @Value("${easyshell.ai.resource-chat.enabled:false}") boolean resourceChatEnabled,
                                ClusterMembershipService clusterMemberships) {
        this.resources = resources;
        this.users = users;
        this.hosts = hosts;
        this.clusters = clusters;
        this.clusterMemberships = clusterMemberships;
        this.templates = templates;
        this.jdbc = jdbc;
        this.hostScopes = new ResourceHostScopes(jdbc);
        this.fresh = transaction(transactionManager, false);
        this.freshRead = transaction(transactionManager, true);
        this.joining = new TransactionTemplate(transactionManager);
        this.joining.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
        this.resourceChatEnabled = resourceChatEnabled;
    }

    private static TransactionTemplate transaction(PlatformTransactionManager manager, boolean readOnly) {
        var transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setReadOnly(readOnly);
        return transaction;
    }

    /** Server entry point: accepts authenticated user identity, never a model-supplied scope. */
    public ResourceAgentResolution resolveOrCreate(ResourceType type, String resourceId,
                                                    Authentication authentication, String sourceIp) {
        return fresh.execute(status -> create(type, resourceId, authentication, sourceIp));
    }

    /** Capture one ordered selection under the same ledger locks used for creation. */
    public List<ResourceScope> resolveHosts(List<String> ids, Authentication authentication, String sourceIp) {
        if (ids == null) throw new BusinessException(400, "Selected hosts required");
        if (ids.isEmpty()) return List.of();
        var sorted = new TreeSet<String>();
        for (String id : ids) {
            if (id == null || id.isBlank() || id.length() > 64 || !sorted.add(id)) {
                throw new BusinessException(400, "Invalid or duplicate selected host");
            }
        }
        return fresh.execute(status -> {
            if (sorted.size() == 1) {
                var resolved = create(ResourceType.HOST, sorted.first(), authentication, sourceIp);
                var scope = resolved.scope().orElseThrow(() -> new BusinessException(409, "Selected host scope unavailable"));
                if (!sorted.first().equals(scope.resourceId()) || !resolved.id().equals(scope.resourceAgentId())) {
                    throw new BusinessException(409, "Selected host identity mismatch");
                }
                return List.of(revalidate(scope));
            }
            Long actor = users.requireActive(authentication).getId();
            var scopes = hostScopes.resolve(List.copyOf(sorted), actor, sourceIp, true);
            requireCurrentUser(actor, 403);
            return scopes;
        });
    }

    private ResourceAgentResolution create(ResourceType type, String resourceId,
                                           Authentication authentication, String sourceIp) {
        Long userId = users.requireActive(authentication).getId();
        if (type == null || resourceId == null || resourceId.isBlank() || resourceId.length() > 64) {
            throw new BusinessException(400, "Invalid resource identity");
        }
        long generation;
        String name;
        if (type == ResourceType.HOST) {
            // Same permanent ledger lock used by registration/retirement; do not invent ledger rows.
            var identity = hostScopes.lockIdentity(resourceId);
            if (identity.isEmpty() || !identity.get().active() || identity.get().generation() <= 0) {
                throw new BusinessException(409, "Live host identity unavailable");
            }
            var host = hosts.findById(resourceId).orElseThrow(() -> new BusinessException(404, "Host not found"));
            generation = identity.get().generation();
            name = host.getHostname();
        } else {
            long clusterId = clusterId(resourceId);
            clusterMemberships.requireParent(clusterId);
            name = clusters.findById(clusterId).orElseThrow(() -> new BusinessException(404, "Cluster not found")).getName();
            generation = 0;
        }
        // READ_COMMITTED is essential here: the actor read happened before the parent lock.
        // After a competing creator commits, this lookup must see its identity, not an RR snapshot.
        var agent = resources.findByResourceTypeAndResourceIdAndResourceGeneration(type, resourceId, generation)
                .orElseGet(() -> resources.saveAndFlush(new ResourceAgent(type, resourceId, generation, name,
                        type == ResourceType.HOST ? HOST_TEMPLATE_KEY : CLUSTER_TEMPLATE_KEY)));
        return qualify(agent, userId, sourceIp);
    }

    /**
     * Trusted server-only binding boundary. The action must use REQUIRED persistence on the same
     * transaction manager; it must not start REQUIRES_NEW, dispatch work, or perform remote calls.
     * The resource locks cover action, flush and commit. An action failure rolls back the binding.
     */
    public <T> T withCurrentResource(String resourceAgentId, Authentication authentication, String sourceIp,
                                     Function<ResourceAgentResolution, T> action) {
        if (action == null) throw new IllegalArgumentException("Resource action required");
        return fresh.execute(status -> {
            Long userId = users.requireActive(authentication).getId();
            var agent = resources.findById(resourceAgentId)
                    .orElseThrow(() -> new BusinessException(404, "Resource agent not found"));
            // Do not lock resource_ai_agent before its parent: registration/retirement serialize
            // on the ledger, and cluster operations serialize on the cluster parent.
            if (agent.getResourceType() == ResourceType.HOST) {
                var live = hostScopes.lockIdentity(agent.getResourceId());
                if (live.isEmpty() || !live.get().active()
                        || live.get().generation() != agent.getResourceGeneration()) {
                    throw new BusinessException(409, "Current resource identity unavailable");
                }
            } else {
                if (clusterMemberships.lockRevision(clusterId(agent.getResourceId())).isEmpty())
                    throw new BusinessException(409, "Current cluster unavailable");
            }
            // Lock member ledgers in sorted order as well, so a member cannot retire during save.
            var qualified = qualify(agent, userId, sourceIp, true);
            if (qualified.qualification().resourceState() != ACTIVE || qualified.scope().isEmpty()) {
                throw new BusinessException(409, "Current resource scope unavailable");
            }
            return action.apply(qualified);
        });
    }

    /** Historical identity access only requires a current valid Lite user, not a live resource. */
    public ResourceAgentResolution read(String resourceAgentId, Authentication authentication, String sourceIp) {
        return readForActor(resourceAgentId, () -> users.requireActive(authentication).getId(), sourceIp);
    }

    /** Trusted server-only entry point for an already established actor ID; never accepts model identity. */
    public ResourceAgentResolution readForUserId(String resourceAgentId, Long userId, String sourceIp) {
        return readForActor(resourceAgentId, () -> users.requireActive(userId).getId(), sourceIp);
    }

    private ResourceAgentResolution readForActor(String resourceAgentId, Supplier<Long> requireActor, String sourceIp) {
        // Finish the historical read before probing live state. A failed probe/flush/commit cannot
        // mark the historical transaction rollback-only. No managed entities cross this boundary.
        var history = freshRead.execute(status -> {
            Long userId = requireActor.get();
            var agent = resources.findById(resourceAgentId)
                    .orElseThrow(() -> new BusinessException(404, "Resource agent not found"));
            return new Historical(view(agent, new ResourceQualification(true,
                    agent.isArchived() ? ARCHIVED : UNAVAILABLE, false, false,
                    agent.isArchived() ? RESOURCE_ARCHIVED : RESOURCE_LOOKUP_FAILED), Optional.empty()), userId);
        });
        try {
            return fresh.execute(status -> {
                users.requireActive(history.userId());
                var agent = resources.findById(resourceAgentId)
                        .orElseThrow(() -> new BusinessException(404, "Resource agent not found"));
                return qualify(agent, history.userId(), sourceIp);
            });
        } catch (DataAccessException | TransactionException e) {
            return history.view();
        }
    }

    /** Revalidate a server-frozen read scope without expanding it. This grants no execution authority. */
    public ResourceScope revalidateReadScope(ResourceScope frozen) {
        try {
            return fresh.execute(status -> {
                if (frozen == null) throw new BusinessException(409, "Resource scope required");
                users.requireActive(frozen.userId());
                return revalidate(frozen);
            });
        } catch (DataAccessException | TransactionException e) {
            throw new BusinessException(409, "Resource scope lookup unavailable");
        }
    }

    /** Independent tool checks must not inherit a caller's snapshot or managed entities. */
    public List<ResourceScope> revalidateReadScopes(List<ResourceScope> proofs) {
        var frozen = snapshot(proofs);
        if (frozen.isEmpty()) return List.of();
        if (frozen.size() == 1) return List.of(revalidateReadScope(frozen.get(0)));
        try {
            return fresh.execute(status -> revalidateHosts(frozen, false));
        } catch (DataAccessException | TransactionException e) {
            throw new BusinessException(409, "Resource scope lookup unavailable");
        }
    }

    /** Reenter the caller's writable READ COMMITTED transaction, retaining locks through commit. */
    public List<ResourceScope> requireExactReadScopesInCurrentTransaction(List<ResourceScope> proofs) {
        var frozen = snapshot(proofs);
        if (frozen.isEmpty()) return List.of();
        if (frozen.size() == 1) return List.of(requireExactReadScopeInCurrentTransaction(frozen.get(0)));
        return inCurrentTransaction(() -> revalidateHosts(frozen, true));
    }

    private static List<ResourceScope> snapshot(List<ResourceScope> proofs) {
        if (proofs == null || proofs.stream().anyMatch(Objects::isNull)) {
            throw new BusinessException(409, "Resource scope required");
        }
        return List.copyOf(proofs);
    }

    private List<ResourceScope> revalidateHosts(List<ResourceScope> frozen, boolean joiningCaller) {
        var first = frozen.get(0);
        var ids = new TreeSet<String>();
        var bindings = new HashSet<String>();
        for (var scope : frozen) {
            if (scope.resourceType() != ResourceType.HOST || scope.resourceId().length() > 64
                    || scope.resourceAgentId().length() > 64 || !first.userId().equals(scope.userId())
                    || !Objects.equals(first.sourceIp(), scope.sourceIp()) || !ids.add(scope.resourceId())
                    || !bindings.add(scope.resourceAgentId()) || scope.hosts().size() != 1
                    || !scope.resourceId().equals(scope.hosts().get(0).hostId())
                    || scope.resourceGeneration() != scope.hosts().get(0).generation()) {
                throw new BusinessException(409, "Invalid host proofs");
            }
        }
        requireCurrentUser(first.userId(), joiningCaller ? 401 : 403);
        var current = hostScopes.resolve(List.copyOf(ids), first.userId(), first.sourceIp(), false);
        requireCurrentUser(first.userId(), joiningCaller ? 401 : 403);
        if (!new HashSet<>(current).equals(new HashSet<>(frozen))) {
            throw new BusinessException(409, "Resource scope changed or unavailable");
        }
        return frozen;
    }

    private ResourceScope revalidate(ResourceScope frozen) {
        if (frozen == null) throw new BusinessException(409, "Resource scope required");
        var qualified = currentQualification(frozen.resourceAgentId(), frozen.userId(), frozen.sourceIp());
        return exactScope(frozen, qualified);
    }

    private ResourceScope exactScope(ResourceScope frozen, ResourceAgentResolution qualified) {
        if (qualified.qualification().reason() == TEMPLATE_UNAVAILABLE) {
            throw new BusinessException(409, "Resource scope template unavailable");
        }
        var current = qualified.scope();
        if (current.isEmpty() || !current.get().equals(frozen)) {
            throw new BusinessException(409, "Resource scope changed or unavailable");
        }
        return current.get();
    }

    /** Caller owns existing session/topic locks. Joins the same writable RC transaction/connection.
     * Never call the independent revalidateReadScope from inside this boundary. */
    public ResourceScope requireExactReadScopeInCurrentTransaction(ResourceScope frozen) {
        return inCurrentTransaction(() -> revalidate(frozen));
    }

    /** A direct resource conversation requires more than a readable selection. */
    public ResourceScope requireConversationScopeInCurrentTransaction(ResourceScope frozen) {
        return inCurrentTransaction(() -> {
            var current = currentQualification(frozen.resourceAgentId(), frozen.userId(), frozen.sourceIp());
            if (!current.qualification().conversationAvailable()) {
                throw new BusinessException(409, "Resource conversation unavailable");
            }
            return exactScope(frozen, current);
        });
    }

    /** Local DB work only; no remote calls, REQUIRES_NEW, or reverse existing session/user locks. */
    public <T> T withCurrentScopeInCurrentTransaction(ResourceScope frozen, Function<ResourceScope, T> action) {
        if (action == null) throw new IllegalArgumentException("Resource action required");
        return inCurrentTransaction(() -> {
            T result = action.apply(revalidate(frozen));
            revalidate(frozen);
            return result;
        });
    }

    /** Trusted binding ID loaded by the caller from authoritative storage, never client/model authority.
     * Resolves a fresh read scope; grants neither chat enablement nor dispatch authority. */
    public ResourceScope resolveCurrentReadScopeInCurrentTransaction(String binding, Long userId, String sourceIp) {
        return inCurrentTransaction(() -> {
            var qualified = currentQualification(binding, userId, sourceIp);
            if (qualified.qualification().reason() == TEMPLATE_UNAVAILABLE) {
                throw new BusinessException(409, "Resource scope template unavailable");
            }
            return qualified.scope().orElseThrow(() -> new BusinessException(409, "Resource scope unavailable"));
        });
    }

    private <T> T inCurrentTransaction(Supplier<T> action) {
        return joining.execute(status -> {
            if (!TransactionSynchronizationManager.isActualTransactionActive()
                    || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
                throw new BusinessException(409, "Writable resource transaction required");
            }
            int isolation = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Integer>) Connection::getTransactionIsolation);
            if (isolation != Connection.TRANSACTION_READ_COMMITTED) {
                throw new BusinessException(409, "Resource transaction requires READ COMMITTED");
            }
            return action.get();
        });
    }

    private ResourceAgentResolution currentQualification(String binding, Long userId, String sourceIp) {
        requireCurrentUser(userId);
        var initial = currentResource(binding);
        // Acquire parent/host locks first; a contender may have waited while qualifications changed.
        var qualified = qualify(initial, userId, sourceIp, false, true);
        requireCurrentUser(userId);
        var current = currentResource(binding);
        if (initial.getResourceType() != current.getResourceType()
                || !initial.getResourceId().equals(current.getResourceId())
                || initial.getResourceGeneration() != current.getResourceGeneration()
                || !initial.getTemplateKey().equals(current.getTemplateKey())
                || initial.isArchived() != current.isArchived()) {
            throw new BusinessException(409, "Resource identity changed");
        }
        return qualified;
    }

    private void requireCurrentUser(Long userId) {
        requireCurrentUser(userId, 401);
    }

    private void requireCurrentUser(Long userId, int inactiveCode) {
        if (userId == null || userId <= 0) throw new BusinessException(401, "Active user account required");
        var active = jdbc.query("SELECT status FROM sys_user WHERE id = ?", (rs, row) -> rs.getInt(1) == 1, userId);
        if (active.size() != 1 || !active.get(0)) throw new BusinessException(inactiveCode, "Active user account required");
    }

    private ResourceAgent currentResource(String binding) {
        if (binding == null || binding.isBlank() || binding.length() > 64) {
            throw new BusinessException(409, "Resource binding required");
        }
        // Projections bypass first-level cache without refresh/clear/flush of caller-owned mutations.
        // Eligibility uses persisted values, including this connection's own prior SQL/flushes.
        var views = jdbc.query("SELECT id,resource_type,resource_id,resource_generation,display_name,template_key,archived "
                        + "FROM resource_ai_agent WHERE id = ?", (rs, row) -> {
            String type = rs.getString(2);
            String template = rs.getString(6);
            if (!binding.equals(rs.getString(1)) || !(ResourceType.HOST.name().equals(type) && HOST_TEMPLATE_KEY.equals(template)
                    || ResourceType.CLUSTER.name().equals(type) && CLUSTER_TEMPLATE_KEY.equals(template))) {
                throw new BusinessException(409, "Resource scope identity unavailable");
            }
            return ResourceAgent.currentView(binding, ResourceType.valueOf(type), rs.getString(3), rs.getLong(4),
                    rs.getString(5), template, rs.getBoolean(7));
        }, binding);
        if (views.size() != 1) throw new BusinessException(409, "Resource scope identity unavailable");
        return views.get(0);
    }

    private ResourceAgentResolution qualify(ResourceAgent agent, Long userId, String sourceIp) {
        return qualify(agent, userId, sourceIp, true);
    }

    private ResourceAgentResolution qualify(ResourceAgent agent, Long userId, String sourceIp, boolean archive) {
        return qualify(agent, userId, sourceIp, archive, false);
    }

    private boolean hostExists(String id, boolean currentProjection) {
        return currentProjection
                ? hostScopes.allPresent(List.of(id))
                : hosts.existsById(id);
    }

    private ResourceAgentResolution qualify(ResourceAgent agent, Long userId, String sourceIp, boolean archive,
                                            boolean currentProjection) {
        if (agent.isArchived()) return unavailable(agent, ARCHIVED, RESOURCE_ARCHIVED);
            long membershipRevision = 0;
            List<ResourceScope.HostTarget> targets;
            if (agent.getResourceType() == ResourceType.HOST) {
                var identity = hostScopes.lockIdentity(agent.getResourceId());
                if (identity.isEmpty() || !identity.get().active() || identity.get().generation() <= 0
                        || !hostExists(agent.getResourceId(), currentProjection)) {
                    if (archive) agent.archive();
                    return unavailable(agent, ARCHIVED, HOST_IDENTITY_INVALID);
                }
                if (identity.get().generation() != agent.getResourceGeneration()) {
                    if (archive) agent.archive();
                    return unavailable(agent, ARCHIVED, HOST_GENERATION_CHANGED);
                }
                targets = List.of(new ResourceScope.HostTarget(agent.getResourceId(), agent.getResourceGeneration()));
            } else {
                long clusterId = clusterId(agent.getResourceId());
                var snapshot = clusterMemberships.snapshot(clusterId);
                if (snapshot.isEmpty()) {
                    if (archive) agent.archive();
                    return unavailable(agent, ARCHIVED, RESOURCE_MISSING);
                }
                membershipRevision = snapshot.get().revision();
                var relations = snapshot.get().members();
                targets = new ArrayList<>();
                var seen = new HashSet<String>();
                for (var relation : relations) {
                    String hostId = relation.getAgentId();
                    if (!Long.valueOf(clusterId).equals(relation.getClusterId()) || hostId == null
                            || hostId.isBlank() || !seen.add(hostId)) {
                        return unavailable(agent, UNAVAILABLE, CLUSTER_MEMBERSHIP_INVALID);
                    }
                }
                // Match dispatch/identity lock ordering. Never lock in relation insertion order.
                var ordered = seen.stream().sorted().toList();
                for (String hostId : ordered) {
                    var identity = hostScopes.lockIdentity(hostId);
                    if (identity.isEmpty() || !identity.get().active() || identity.get().generation() <= 0) {
                        return unavailable(agent, UNAVAILABLE, CLUSTER_MEMBERSHIP_INVALID);
                    }
                    targets.add(new ResourceScope.HostTarget(hostId, identity.get().generation()));
                }
                if (!hostScopes.allPresent(ordered)) {
                    return unavailable(agent, UNAVAILABLE, CLUSTER_MEMBERSHIP_INVALID);
                }
            }
            boolean templateAvailable = currentProjection
                    ? jdbc.queryForList("SELECT name FROM agent_definitions WHERE name = ? AND enabled = true",
                        String.class, agent.getTemplateKey()).equals(List.of(agent.getTemplateKey()))
                    : templates.findByNameAndEnabledTrue(agent.getTemplateKey()).isPresent();
            boolean conversationAvailable = templateAvailable && resourceChatEnabled;
            var reason = !templateAvailable ? TEMPLATE_UNAVAILABLE
                    : conversationAvailable ? READ_ONLY_AVAILABLE : P1_SCOPE_NOT_ENABLED;
            return view(agent, new ResourceQualification(true, ACTIVE, conversationAvailable, false, reason),
                    Optional.of(new ResourceScope(agent.getId(), agent.getResourceType(), agent.getResourceId(),
                            agent.getResourceGeneration(), userId, sourceIp, targets, membershipRevision)));
    }

    private long clusterId(String id) {
        try {
            long value = Long.parseLong(id);
            if (value > 0 && Long.toString(value).equals(id)) return value;
        } catch (NumberFormatException ignored) { }
        throw new BusinessException(400, "Invalid canonical cluster identity");
    }

    private ResourceAgentResolution unavailable(ResourceAgent agent, ResourceQualification.ResourceState state,
                                                ResourceQualification.Reason reason) {
        return view(agent, new ResourceQualification(true, state, false, false, reason), Optional.empty());
    }

    private ResourceAgentResolution view(ResourceAgent agent, ResourceQualification qualification, Optional<ResourceScope> scope) {
        return new ResourceAgentResolution(agent.getId(), agent.getResourceType(), agent.getResourceId(),
                agent.getResourceGeneration(), agent.getDisplayName(), agent.getTemplateKey(), qualification, scope);
    }

    private record Historical(ResourceAgentResolution view, Long userId) { }
}
