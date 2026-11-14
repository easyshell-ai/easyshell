package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgent;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.team.runtime.ProfessionalRegistration;
import com.easyshell.server.ai.team.dto.TeamRequests;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.entity.TeamTypes.*;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.vo.TeamViews;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** Non-model storage only. All mutation paths use the same session lock and policy. */
@Service
public class TeamService {
    private final EntityManager em;
    private final LiteUserAccess users;
    private final TeamFeaturePolicy policy;
    private final TeamDigests digests;
    private final SensitiveDataFilter filter;
    private final ObjectMapper json;
    private final AiTeamReceptionOperationRepository receptions;
    private final AiChatSessionRepository sessions;
    private final TeamCursor cursors;
    private final TeamTranscriptAppender transcript;
    private final ObjectProvider<ModelExecutionPolicy> modelPolicies;
    private final ObjectProvider<TeamMessageAcceptedHook> acceptedHooks;
    private final ObjectProvider<ModelTeamRegistrationProvider> registrationProviders;
    private final ObjectProvider<ModelTeamQualificationProvider> qualificationProviders;
    private final TransactionTemplate tx;
    private ObjectProvider<ResourceAgentService> resourceServices =
            new org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(ResourceAgentService.class);

    @org.springframework.beans.factory.annotation.Autowired
    public void setResourceServices(ObjectProvider<ResourceAgentService> services) { this.resourceServices = services; }
    private ObjectProvider<ConsultationPolicy> consultationPolicies =
            new org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(ConsultationPolicy.class);

    @org.springframework.beans.factory.annotation.Autowired
    public void setConsultationPolicies(ObjectProvider<ConsultationPolicy> policies) { this.consultationPolicies = policies; }

    // Controlled registry keys are independent of model templates; P3a never resolves a template.
    public static final List<String> PROFESSIONALS = List.of("team.coordinator", "team.operations", "team.security");

    @org.springframework.beans.factory.annotation.Autowired
    public TeamService(EntityManager em, LiteUserAccess users, TeamFeaturePolicy policy,
                       TeamDigests digests, SensitiveDataFilter filter, ObjectMapper json,
                       AiTeamReceptionOperationRepository receptions, AiChatSessionRepository sessions, TeamCursor cursors,
                       PlatformTransactionManager manager, TeamTranscriptAppender transcript,
                       ObjectProvider<ModelExecutionPolicy> modelPolicies,
                       ObjectProvider<TeamMessageAcceptedHook> acceptedHooks,
                       ObjectProvider<ModelTeamRegistrationProvider> registrationProviders,
                       ObjectProvider<ModelTeamQualificationProvider> qualificationProviders) {
        this.em = em; this.users = users; this.policy = policy; this.digests = digests;
        this.filter = filter; this.json = json; this.receptions = receptions;
        this.sessions = sessions;
        this.cursors = cursors;
        this.transcript = transcript;
        this.modelPolicies = modelPolicies; this.acceptedHooks = acceptedHooks;
        this.registrationProviders = registrationProviders;
        this.qualificationProviders = qualificationProviders;
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // Backlog admission holds its identity gate through commit and must see newly committed counts.
        // Never inherit an outer MySQL REPEATABLE_READ snapshot (including hook/capacity reads).
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** Existing isolated runtime fixtures default to no model qualification provider. */
    public TeamService(EntityManager em, LiteUserAccess users, TeamFeaturePolicy policy,
                       TeamDigests digests, SensitiveDataFilter filter, ObjectMapper json,
                       AiTeamReceptionOperationRepository receptions, AiChatSessionRepository sessions, TeamCursor cursors,
                       PlatformTransactionManager manager, TeamTranscriptAppender transcript,
                       ObjectProvider<ModelExecutionPolicy> modelPolicies, ObjectProvider<TeamMessageAcceptedHook> acceptedHooks,
                       ObjectProvider<ModelTeamRegistrationProvider> registrationProviders) {
        this(em, users, policy, digests, filter, json, receptions, sessions, cursors, manager, transcript,
                modelPolicies, acceptedHooks, registrationProviders,
                new org.springframework.beans.factory.support.DefaultListableBeanFactory().getBeanProvider(ModelTeamQualificationProvider.class));
    }

    public TeamViews.Reception create(TeamRequests.CreateSession request, String key, Authentication auth) {
        return create(request, key, auth, TeamMessageAcceptedHook.LEGACY_GLOBAL_SOURCE_IP);
    }

    public TeamViews.Reception create(TeamRequests.CreateSession request, String key, Authentication auth, String trustedSourceIp) {
        User user = users.requireActive(auth);
        if (request == null) throw invalid();
        text(request.getTitle(), 128);
        if (request.getMode() == null) throw invalid();
        // Freeze the mutable Jackson request before any transaction or digest calculation.
        var fields = new CreateFields(request.getTitle(), request.getMode());
        String binding = request.getResourceAgentId();
        boolean bound = binding != null;
        if (bound) {
            policy.requireCreate(binding);
            text(binding, 64);
            if (fields.mode() != SessionMode.GROUP) throw invalid();
            requireTrustedIp(trustedSourceIp);
        }
        int digestVersion = bound ? 2 : 1;
        String lookup = digests.lookup(key);
        // V2 is an explicit bound creation contract over the existing canonical keyed digest primitive.
        String digest = bound ? digests.request("CREATE_BOUND_SESSION_V2", "CREATE_SESSION",
                new BoundCreateFields(fields.title(), fields.mode(), binding, RuntimeMode.CONSULTATION_V1,
                        boundRosterContract(), ParticipantRole.RESOURCE_REPRESENTATIVE), 1) : digests.request("CREATE_SESSION", "CREATE_SESSION", fields, 1);
        var existing = tx.execute(status -> existingCreation(user.getId(), lookup, digest, digestVersion));
        if (existing != null) return existing;
        policy.requireCreate(binding);
        var mode = bound ? requireBoundRuntime() : runtimeMode();
        var registrations = registrations(mode);
        registerProfessionals(user.getId(), registrations);
        return tx.execute(status -> {
            // Fixed actor namespace, independent of the newly allocated session ID.
            if (em.find(User.class, user.getId(), LockModeType.PESSIMISTIC_WRITE) == null) throw invalid();
            users.requireActive(user.getId());
            var previous = em.createQuery("select r from AiTeamReceptionOperation r where r.requesterUserId = :actor "
                            + "and r.operationType = :operation and r.idempotencyKeyDigest = :digest", AiTeamReceptionOperation.class)
                    .setParameter("actor", user.getId()).setParameter("operation", OperationType.CREATE_SESSION)
                    .setParameter("digest", lookup).getResultList();
            if (previous.size() > 1) throw new TeamFailure(409, "RECEPTION_INTEGRITY_ERROR");
            if (!previous.isEmpty()) return replay(previous.get(0), digest, digestVersion);
            policy.requireCreate(binding);
            ResourceScope scope = bound ? resources().resolveCurrentReadScopeInCurrentTransaction(binding, user.getId(), trustedSourceIp) : null;
            if (bound) requireResolvedScope(scope, binding, user.getId(), trustedSourceIp);
            AiTeamIdentity representative = bound ? ensureResourceIdentity(scope) : null;
            if (bound) requireBoundRuntime();
            var now = now();
            var session = new AiChatSession();
            session.setId(id()); session.setUserId(user.getId()); session.setTitle(filter.filter(fields.title()));
            session.setCreatedAt(now); session.setUpdatedAt(now);
            session.setProvider("default"); session.setMode(fields.mode());
            session.setRuntimeMode(mode);
            session.setResourceAgentId(binding);
            em.persist(session); em.flush();
            String coordinator = null;
            for (var descriptor : registrations) {
                String registration = descriptor.registrationKey();
                var identity = em.createQuery("select i from AiTeamIdentity i where i.registrationKey = :key", AiTeamIdentity.class)
                        .setParameter("key", registration).getResultStream().findFirst()
                        .orElseThrow(() -> new TeamFailure(409, "IDENTITY_UNAVAILABLE"));
                requireRegistration(identity, descriptor);
                var participant = new AiTeamParticipant();
                participant.setId(id()); participant.setSessionId(session.getId());
                participant.setKind(ParticipantKind.AGENT); participant.setAgentIdentityId(identity.getId());
                participant.setAgentIdentityKind(IdentityKind.PROFESSIONAL); participant.setTemplateRef(identity.getTemplateRef());
                participant.setRole(coordinator == null ? ParticipantRole.COORDINATOR : ParticipantRole.EXPERT);
                participant.setState(ParticipantState.ACTIVE); participant.setDisplayNameSnapshot(filter.filter(identity.getDisplayName()));
                participant.setJoinedAt(now); em.persist(participant);
                if (coordinator == null) coordinator = participant.getId();
                event(session, null, "participant.changed", user,
                        new TeamViews.ParticipantChanged(participant.getId(), "0", ParticipantState.ACTIVE));
            }
            session.setCoordinatorParticipantId(coordinator);
            if (bound) {
                var p = new AiTeamParticipant(); p.setId(id()); p.setSessionId(session.getId());
                p.setKind(ParticipantKind.AGENT); p.setAgentIdentityId(representative.getId());
                p.setAgentIdentityKind(IdentityKind.RESOURCE); p.setResourceAgentId(binding);
                p.setTemplateRef(representative.getTemplateRef()); p.setRole(ParticipantRole.RESOURCE_REPRESENTATIVE);
                p.setState(ParticipantState.ACTIVE); p.setDisplayNameSnapshot(filter.filter(representative.getDisplayName()));
                p.setJoinedAt(now); em.persist(p);
                event(session, null, "participant.changed", user, new TeamViews.ParticipantChanged(p.getId(), "0", ParticipantState.ACTIVE));
            }
            var topic = new AiTeamTopic(); topic.setId(id()); topic.setSessionId(session.getId());
            topic.setTitle(session.getTitle()); topic.setCoordinatorParticipantId(coordinator);
            topic.setState(TopicState.OPEN); topic.setCreatedAt(now); topic.setUpdatedAt(now); em.persist(topic);
            session.setTeamSchemaVersion(1); session.setTeamEnabledAt(now);
            if (bound) requireBoundRoster(session, topic, registrations);
            event(session, topic.getId(), "topic.changed", user, new TeamViews.TopicChanged(topic.getId(), "0", TopicState.OPEN));
            var reception = accepted(session.getId(), user.getId(), OperationType.CREATE_SESSION, lookup, digest, digestVersion);
            applied(session, reception, user, new TeamViews.Result(session.getId(), null, topic.getId(), null, List.of()));
            em.flush();
            if (bound) resources().requireExactReadScopeInCurrentTransaction(scope);
            return view(reception);
        });
    }

    private TeamViews.Reception existingCreation(Long actor, String lookup, String digest, int digestVersion) {
        var rows = em.createQuery("select r from AiTeamReceptionOperation r where r.requesterUserId = :actor "
                        + "and r.operationType = :operation and r.idempotencyKeyDigest = :digest", AiTeamReceptionOperation.class)
                .setParameter("actor", actor).setParameter("operation", OperationType.CREATE_SESSION).setParameter("digest", lookup).getResultList();
        if (rows.size() > 1) throw new TeamFailure(409, "RECEPTION_INTEGRITY_ERROR");
        return rows.isEmpty() ? null : replay(rows.get(0), digest, digestVersion);
    }

    private RuntimeMode requireBoundRuntime() {
        if (!modelEnabled()) throw new TeamFailure(503, "BOUND_RUNTIME_UNAVAILABLE");
        var consultation = consultationPolicies.stream().toList();
        if (consultation.size() != 1 || !consultation.get(0).enabled()) throw new TeamFailure(503, "BOUND_RUNTIME_UNAVAILABLE");
        if (acceptedHooks.stream().count() != 1) throw new TeamFailure(503, "MODEL_ACCEPTANCE_HOOK_UNAVAILABLE");
        resources();
        return RuntimeMode.CONSULTATION_V1;
    }

    private ResourceAgentService resources() {
        var providers = resourceServices.stream().toList();
        if (providers.size() != 1) throw new TeamFailure(503, "BOUND_RESOURCE_SERVICE_UNAVAILABLE");
        return providers.get(0);
    }

    private static List<String> boundRosterContract() {
        var registrations = List.of(ProfessionalRegistration.coordinator(), ProfessionalRegistration.operations(), ProfessionalRegistration.security());
        var result = new ArrayList<String>();
        for (int n = 0; n < registrations.size(); n++) {
            var r = registrations.get(n);
            result.add(r.identityId() + ":" + r.registrationKey() + ":" + r.templateRef() + ":" + r.templateVersion()
                    + ":" + (n == 0 ? ParticipantRole.COORDINATOR : ParticipantRole.EXPERT));
        }
        return List.copyOf(result);
    }

    /** The common resource parent lock serializes this identity creation across new offices. */
    private AiTeamIdentity ensureResourceIdentity(ResourceScope scope) {
        var resource = em.find(ResourceAgent.class, scope.resourceAgentId());
        if (resource == null || resource.isArchived() || resource.getResourceType() != scope.resourceType()
                || !resource.getResourceId().equals(scope.resourceId()) || resource.getResourceGeneration() != scope.resourceGeneration()) {
            throw new TeamFailure(409, "RESOURCE_IDENTITY_UNAVAILABLE");
        }
        String registration = "resource:" + scope.resourceAgentId();
        var rows = em.createQuery("select i from AiTeamIdentity i where i.resourceAgentId = :binding", AiTeamIdentity.class)
                .setParameter("binding", scope.resourceAgentId()).getResultList();
        if (rows.size() > 1) throw new TeamFailure(409, "IDENTITY_REGISTRATION_CONFLICT");
        if (!rows.isEmpty()) {
            var identity = rows.get(0);
            if (identity.getKind() != IdentityKind.RESOURCE || identity.getState() != IdentityState.ACTIVE
                    || !registration.equals(identity.getRegistrationKey())
                    || !Objects.equals(resource.getTemplateKey(), identity.getTemplateRef())) {
                throw new TeamFailure(409, "IDENTITY_REGISTRATION_CONFLICT");
            }
            return identity;
        }
        var identity = new AiTeamIdentity(); identity.setId(id()); identity.setKind(IdentityKind.RESOURCE);
        identity.setRegistrationKey(registration); identity.setResourceAgentId(scope.resourceAgentId());
        identity.setTemplateRef(resource.getTemplateKey()); identity.setState(IdentityState.ACTIVE);
        identity.setDisplayName(filter.filter(resource.getDisplayName())); identity.setCreatedAt(now());
        em.persist(identity); em.flush(); return identity;
    }

    private void requireBoundRoster(AiChatSession session, AiTeamTopic topic,
                                    List<ModelTeamRegistrationProvider.CoordinatorRegistration> registrations) {
        if (session.getResourceAgentId() == null || session.getMode() != SessionMode.GROUP
                || session.getRuntimeMode() != RuntimeMode.CONSULTATION_V1 || registrations.size() != 3
                || !Objects.equals(session.getCoordinatorParticipantId(), topic.getCoordinatorParticipantId())) {
            throw new TeamFailure(409, "BOUND_ROSTER_INVALID");
        }
        em.flush();
        var seats = em.createQuery("select p from AiTeamParticipant p where p.sessionId = :session", AiTeamParticipant.class)
                .setParameter("session", session.getId()).getResultList();
        if (seats.size() != 4) throw new TeamFailure(409, "BOUND_ROSTER_INVALID");
        for (int n = 0; n < registrations.size(); n++) {
            var descriptor = registrations.get(n);
            var matching = seats.stream().filter(p -> descriptor.identityId().equals(p.getAgentIdentityId())).toList();
            if (matching.size() != 1) throw new TeamFailure(409, "BOUND_ROSTER_INVALID");
            var p = matching.get(0);
            requireRegistration(em.find(AiTeamIdentity.class, descriptor.identityId()), descriptor);
            if (p.getKind() != ParticipantKind.AGENT || p.getAgentIdentityKind() != IdentityKind.PROFESSIONAL
                    || p.getResourceAgentId() != null || p.getState() != ParticipantState.ACTIVE
                    || !Objects.equals(p.getTemplateRef(), descriptor.templateRef())
                    || p.getRole() != (n == 0 ? ParticipantRole.COORDINATOR : ParticipantRole.EXPERT)
                    || (n == 0 && !p.getId().equals(session.getCoordinatorParticipantId()))) {
                throw new TeamFailure(409, "BOUND_ROSTER_INVALID");
            }
        }
        var representatives = seats.stream().filter(p -> p.getAgentIdentityKind() == IdentityKind.RESOURCE).toList();
        if (representatives.size() != 1) throw new TeamFailure(409, "BOUND_ROSTER_INVALID");
        var p = representatives.get(0); var identity = em.find(AiTeamIdentity.class, p.getAgentIdentityId());
        if (p.getKind() != ParticipantKind.AGENT || p.getRole() != ParticipantRole.RESOURCE_REPRESENTATIVE
                || p.getState() != ParticipantState.ACTIVE || !session.getResourceAgentId().equals(p.getResourceAgentId())
                || identity == null || identity.getKind() != IdentityKind.RESOURCE || identity.getState() != IdentityState.ACTIVE
                || !session.getResourceAgentId().equals(identity.getResourceAgentId())
                || !Objects.equals(p.getTemplateRef(), identity.getTemplateRef())) throw new TeamFailure(409, "BOUND_ROSTER_INVALID");
    }

    private static void requireTrustedIp(String ip) {
        if (ip == null || ip.isBlank() || TeamMessageAcceptedHook.LEGACY_GLOBAL_SOURCE_IP.equals(ip)) {
            throw new TeamFailure(400, "TRUSTED_SOURCE_IP_REQUIRED");
        }
    }

    /** Called only after the authoritative session and topic have been locked. */
    private TeamAdmissionContext preacquire(AiChatSession session, User user, String ip) {
        if (session.getResourceAgentId() == null) return new TeamAdmissionContext.Global();
        requireTrustedIp(ip);
        policy.requireWrite(session.getResourceAgentId(), session.getArchivedAt() != null, session.getTeamEnabledAt() != null);
        if (session.getMode() != SessionMode.GROUP || session.getRuntimeMode() != RuntimeMode.CONSULTATION_V1
                || !Integer.valueOf(1).equals(session.getTeamSchemaVersion())) throw new TeamFailure(409, "BOUND_SESSION_REQUIRED");
        requireBoundRuntime();
        var scope = resources().resolveCurrentReadScopeInCurrentTransaction(session.getResourceAgentId(), user.getId(), ip);
        requireResolvedScope(scope, session.getResourceAgentId(), user.getId(), ip);
        return new TeamAdmissionContext.Bound(scope);
    }

    private static void requireResolvedScope(ResourceScope scope, String binding, Long user, String ip) {
        if (scope == null || !Objects.equals(binding, scope.resourceAgentId())
                || !Objects.equals(user, scope.userId()) || !Objects.equals(ip, scope.sourceIp())) {
            throw new TeamFailure(409, "BOUND_ADMISSION_CONTEXT_MISMATCH");
        }
    }

    private void exactProof(TeamAdmissionContext context) {
        if (context instanceof TeamAdmissionContext.Bound bound) resources().requireExactReadScopeInCurrentTransaction(bound.preacquiredScope());
    }

    private void requireSubmissionContext(AiChatSession session, AiTeamReceptionOperation reception,
                                          User user, String ip, TeamAdmissionContext context) {
        if (!session.getId().equals(reception.getSessionId())
                || !Objects.equals(user.getId(), reception.getRequesterUserId())
                || reception.getOperationType() != OperationType.SEND_MESSAGE) {
            throw new TeamFailure(409, "RECEPTION_INTEGRITY_ERROR");
        }
        if (context instanceof TeamAdmissionContext.Bound bound) {
            var scope = bound.preacquiredScope();
            if (!Objects.equals(session.getResourceAgentId(), scope.resourceAgentId())
                    || !Objects.equals(user.getId(), scope.userId()) || !Objects.equals(ip, scope.sourceIp())) {
                throw new TeamFailure(409, "BOUND_ADMISSION_CONTEXT_MISMATCH");
            }
        } else if (session.getResourceAgentId() != null) throw new TeamFailure(409, "BOUND_ADMISSION_CONTEXT_REQUIRED");
    }

    private RuntimeMode runtimeMode() {
        if (!modelEnabled()) return RuntimeMode.ROOT_ONLY;
        var policies = consultationPolicies.stream().toList();
        if (policies.size() > 1) throw new TeamFailure(503, "CONSULTATION_POLICY_AMBIGUOUS");
        return policies.size() == 1 && policies.get(0).enabled() ? RuntimeMode.CONSULTATION_V1 : RuntimeMode.ROOT_ONLY;
    }

    private List<ModelTeamRegistrationProvider.CoordinatorRegistration> registrations(RuntimeMode mode) {
        if (!modelEnabled()) return PROFESSIONALS.stream().map(key -> new ModelTeamRegistrationProvider.CoordinatorRegistration(
                "professional-" + key.substring("team.".length()), key, null, null, key)).toList();
        var providers = registrationProviders.stream().toList();
        if (providers.size() != 1) throw new TeamFailure(503, "MODEL_REGISTRATION_UNAVAILABLE");
        var roster = providers.get(0).requireRoster(mode);
        var roles = mode == RuntimeMode.ROOT_ONLY ? List.of(ModelTeamRegistrationProvider.RosterRole.COORDINATOR)
                : List.of(ModelTeamRegistrationProvider.RosterRole.COORDINATOR, ModelTeamRegistrationProvider.RosterRole.OPERATIONS,
                        ModelTeamRegistrationProvider.RosterRole.SECURITY);
        if (roster == null || roster.mode() != mode || roster.participants().size() != roles.size()) throw new TeamFailure(409, "MODEL_REGISTRATION_INVALID");
        var result = new ArrayList<ModelTeamRegistrationProvider.CoordinatorRegistration>();
        for (int n = 0; n < roles.size(); n++) {
            var entry = roster.participants().get(n); var descriptor = entry.registration();
            String name = roles.get(n).name().toLowerCase(java.util.Locale.ROOT);
            if (entry.role() != roles.get(n) || descriptor == null
                || !("professional-" + name + "-model-only-v1").equals(descriptor.identityId())
                || !("team." + name + ".model-only.v1").equals(descriptor.registrationKey())
                || !descriptor.registrationKey().equals(descriptor.templateRef())
                || descriptor.templateVersion() == null || descriptor.templateVersion().isBlank()
                || (mode == RuntimeMode.CONSULTATION_V1 && !"v1".equals(descriptor.templateVersion()))
                || descriptor.displayName() == null || descriptor.displayName().isBlank() || descriptor.displayName().length() > 128) {
            throw new TeamFailure(409, "MODEL_REGISTRATION_INVALID");
            }
            result.add(descriptor);
        }
        return List.copyOf(result);
    }

    private void requireRegistration(AiTeamIdentity identity, ModelTeamRegistrationProvider.CoordinatorRegistration descriptor) {
        if (!TeamProfessionalIdentity.allowed(identity) || identity.getState() != IdentityState.ACTIVE
                || !descriptor.identityId().equals(identity.getId()) || !descriptor.registrationKey().equals(identity.getRegistrationKey())
                || !Objects.equals(descriptor.templateRef(), identity.getTemplateRef())
                || !filter.filter(descriptor.displayName()).equals(identity.getDisplayName())) {
            throw new TeamFailure(409, "IDENTITY_REGISTRATION_CONFLICT");
        }
    }

    private void registerProfessionals(Long actor, List<ModelTeamRegistrationProvider.CoordinatorRegistration> registrations) {
        for (var descriptor : registrations) {
            String registration = descriptor.registrationKey();
            try {
                tx.executeWithoutResult(status -> {
                    em.find(User.class, actor, LockModeType.PESSIMISTIC_WRITE);
                    users.requireActive(actor);
                    var found = em.createQuery("select i from AiTeamIdentity i where i.registrationKey = :key", AiTeamIdentity.class)
                            .setParameter("key", registration).getResultList();
                    if (!found.isEmpty()) { requireRegistration(found.get(0), descriptor); return; }
                    var identity = new AiTeamIdentity();
                    identity.setId(descriptor.identityId()); identity.setTemplateRef(descriptor.templateRef());
                    identity.setRegistrationKey(registration); identity.setKind(IdentityKind.PROFESSIONAL);
                    identity.setState(IdentityState.ACTIVE); identity.setDisplayName(filter.filter(descriptor.displayName()));
                    identity.setCreatedAt(now()); em.persist(identity); em.flush();
                });
            } catch (RuntimeException failure) {
                // Another actor may have inserted the same stable identity. Only a committed exact match permits progress.
                boolean registered = Boolean.TRUE.equals(tx.execute(status -> {
                    var identity = em.find(AiTeamIdentity.class, descriptor.identityId());
                    if (identity == null) return false;
                    requireRegistration(identity, descriptor); return true;
                }));
                if (!registered) throw failure;
            }
        }
    }

    public TeamViews.Session convert(String sessionId, Authentication auth) {
        users.requireActive(auth);
        throw new TeamFailure(409, "CONVERSION_UNAVAILABLE");
    }

    public TeamViews.Session detail(String sessionId, Authentication auth) {
        var user = users.requireActive(auth);
        return tx.execute(status -> {
            var s = session(sessionId);
            var qualification = policy.qualification(s.getResourceAgentId(), s.getArchivedAt() != null, s.getTeamEnabledAt() != null);
            if (qualification.messageStoreAvailable() && modelEnabled()) {
                var providers = qualificationProviders.stream().toList();
                if (providers.size() == 1) {
                    var model = providers.get(0).qualify(sessionId, user.getId());
                    if (model != null) {
                        String reason = model.reason() != null && model.reason().matches("[A-Z][A-Z0-9_]{0,95}")
                                ? model.reason() : "MODEL_QUALIFICATION_UNAVAILABLE";
                        var executionPolicies = modelPolicies.stream().toList();
                        var budgetMode = executionPolicies.size() == 1 && executionPolicies.get(0).enabled()
                                ? executionPolicies.get(0).budgetMode() : null;
                        qualification = new TeamViews.Qualification(true, true, model.conversationAvailable(), false, reason, budgetMode);
                    }
                }
            }
            return new TeamViews.Session(s.getId(), s.getTitle(), s.getMode(), s.getResourceAgentId(),
                    s.getCoordinatorParticipantId(), s.getRevision().toString(),
                    s.getArchivedAt() == null ? null : s.getArchivedAt().toInstant(ZoneOffset.UTC),
                    qualification);
        });
    }

    public TeamViews.Reception send(String sessionId, String key, TeamRequests.SendMessage request, Authentication auth) {
        return send(sessionId, key, request, auth, TeamMessageAcceptedHook.LEGACY_GLOBAL_SOURCE_IP);
    }

    public TeamViews.Reception send(String sessionId, String key, TeamRequests.SendMessage request, Authentication auth, String trustedSourceIp) {
        User user = users.requireActive(auth);
        policy.requireCreate(null);
        var fields = freeze(request);
        String lookup = digests.lookup(key);
        String digest = digests.request("SEND_MESSAGE", sessionId, fields, 1);
        var prior = receptions.findByRequesterUserIdAndOperationTypeAndSessionIdAndIdempotencyKeyDigest(
                user.getId(), OperationType.SEND_MESSAGE, sessionId, lookup);
        if (prior.isPresent()) {
            rejectExpired(sessionId, prior.get().getId());
        }
        var accepted = tx.execute(status -> {
            var s = session(sessionId);
            var old = receptions.findByRequesterUserIdAndOperationTypeAndSessionIdAndIdempotencyKeyDigest(
                    user.getId(), OperationType.SEND_MESSAGE, sessionId, lookup);
            if (old.isPresent()) return new Admission(old.get().getId(), false, replay(old.get(), digest));
            writable(s, user); validate(s, fields);
            var context = preacquire(s, user, trustedSourceIp);
            var r = accepted(sessionId, user.getId(), OperationType.SEND_MESSAGE, lookup, digest);
            event(s, fields.topicId(), "reception.changed", user,
                    new TeamViews.ReceptionChanged(r.getId(), ReceptionStatus.ACCEPTED, null, null));
            em.flush(); exactProof(context);
            return new Admission(r.getId(), true, view(r));
        });
        if (!accepted.initial()) return rejectExpired(sessionId, accepted.id());
        // Only this initial request owns the in-memory DTO. Replays never call this block.
        return tx.execute(status -> {
            var s = session(sessionId);
            em.find(AiTeamTopic.class, fields.topicId(), LockModeType.PESSIMISTIC_WRITE);
            var context = preacquire(s, user, trustedSourceIp);
            var r = receptions.findBySessionIdAndIdForUpdate(sessionId, accepted.id()).orElseThrow();
            requireSubmissionContext(s, r, user, trustedSourceIp, context);
            if (r.getStatus() != ReceptionStatus.ACCEPTED) { exactProof(context); return view(r); }
            if (!now().isBefore(r.getApplyDeadlineAt())) {
                var result = reject(s, r, user); em.flush(); exactProof(context); return result;
            }
            try { writable(s, user); validate(s, fields); }
            catch (TeamFailure failure) {
                var result = reject(s, r, user, failure.getMessage()); em.flush(); exactProof(context); return result;
            }
            var appended = transcript.append(new TeamTranscriptAppender.MessageAppend(
                    new TeamTranscriptAppender.Target(sessionId, fields.topicId()),
                    new TeamTranscriptAppender.UserText(fields.content()), new TeamTranscriptAppender.UserSubmission(r.getId(), context),
                    fields.mentions().stream().map(TeamTranscriptAppender.Address::new).toList(), string(fields.replyId())));
            var workIds = admitAndFreeze(new TeamMessageAcceptedHook.AcceptedMessage(sessionId, fields.topicId(), r.getId(),
                    appended.messageId(), appended.messageSeq(), user.getId(), trustedSourceIp, context));
            applied(s, r, user, new TeamViews.Result(sessionId, appended.messageId(), fields.topicId(), null, workIds));
            requireSubmissionContext(s, r, user, trustedSourceIp, context);
            em.flush(); exactProof(context); return view(r);
        });
    }

    private List<String> admitAndFreeze(TeamMessageAcceptedHook.AcceptedMessage message) {
        if (!modelEnabled()) {
            if (message.context() instanceof TeamAdmissionContext.Bound) throw new TeamFailure(503, "BOUND_RUNTIME_UNAVAILABLE");
            return List.of();
        }
        var hooks = acceptedHooks.stream().toList();
        if (hooks.size() != 1) throw new TeamFailure(503, "MODEL_ACCEPTANCE_HOOK_UNAVAILABLE");
        var result = hooks.get(0).admitAndFreeze(message);
        if (result == null || result.workItemIds().size() != 1 || result.workItemIds().get(0).isBlank()) {
            throw new TeamFailure(503, "MODEL_ACCEPTANCE_RESULT_INVALID");
        }
        return result.workItemIds();
    }

    private boolean modelEnabled() {
        var policies = modelPolicies.stream().toList();
        if (policies.size() > 1) throw new TeamFailure(503, "MODEL_POLICY_AMBIGUOUS");
        return !policies.isEmpty() && policies.get(0).enabled();
    }

    public TeamViews.Reception rejectExpired(String sessionId, String receptionId) {
        return tx.execute(status -> {
            var s = session(sessionId);
            var r = receptions.findBySessionIdAndIdForUpdate(sessionId, receptionId)
                    .orElseThrow(() -> new TeamFailure(404, "RECEPTION_NOT_FOUND"));
            if (r.getStatus() == ReceptionStatus.ACCEPTED && !now().isBefore(r.getApplyDeadlineAt())) {
                return reject(s, r, null);
            }
            return view(r);
        });
    }

    public TeamViews.Reception reception(String sessionId, String receptionId, Authentication auth) {
        users.requireActive(auth);
        // Result lookup may commit deterministic expiry rejection; it never applies a request body.
        return rejectExpired(sessionId, receptionId);
    }

    public TeamViews.Reception receptionByKey(String sessionId, OperationType operation, String key, Authentication auth) {
        var user = users.requireActive(auth);
        if (operation == null || operation == OperationType.CREATE_SESSION) throw invalid();
        var r = receptions.findByRequesterUserIdAndOperationTypeAndSessionIdAndIdempotencyKeyDigest(
                user.getId(), operation, sessionId, digests.lookup(key))
                .orElseThrow(() -> new TeamFailure(404, "RECEPTION_NOT_FOUND"));
        var result = rejectExpired(sessionId, r.getId());
        expiry(r); return result;
    }

    public TeamViews.Reception creationByKey(String key, Authentication auth) {
        var user = users.requireActive(auth);
        var rows = em.createQuery("select r from AiTeamReceptionOperation r where r.requesterUserId = :actor "
                        + "and r.operationType = :operation and r.idempotencyKeyDigest = :digest", AiTeamReceptionOperation.class)
                .setParameter("actor", user.getId()).setParameter("operation", OperationType.CREATE_SESSION)
                .setParameter("digest", digests.lookup(key)).getResultList();
        if (rows.isEmpty()) throw new TeamFailure(404, "RECEPTION_NOT_FOUND");
        if (rows.size() != 1) throw new TeamFailure(409, "RECEPTION_INTEGRITY_ERROR");
        expiry(rows.get(0)); return view(rows.get(0));
    }

    public List<TeamViews.Participant> participants(String sessionId, Authentication auth) {
        users.requireActive(auth);
        return tx.execute(status -> {
            session(sessionId);
            return em.createQuery("select p from AiTeamParticipant p where p.sessionId = :session order by p.joinedAt, p.id", AiTeamParticipant.class)
                    .setParameter("session", sessionId).getResultList().stream().map(this::participant).toList();
        });
    }

    public List<TeamViews.Topic> topics(String sessionId, Authentication auth) {
        users.requireActive(auth);
        return tx.execute(status -> {
            session(sessionId);
            return em.createQuery("select t from AiTeamTopic t where t.sessionId = :session order by t.createdAt, t.id", AiTeamTopic.class)
                    .setParameter("session", sessionId).getResultList().stream().map(t ->
                            new TeamViews.Topic(t.getId(), sessionId, t.getTitle(), t.getCoordinatorParticipantId(),
                                    t.getState(), t.getRevision().toString())).toList();
        });
    }

    public TeamViews.Page<TeamViews.Message> history(String sessionId, String topicId, String cursor,
                                                    int limit, Authentication auth) {
        users.requireActive(auth); limit(limit);
        return tx.execute(status -> {
            var s = session(sessionId);
            boolean legacy = s.getTeamEnabledAt() == null;
            if (legacy && topicId != null) throw new TeamFailure(400, "INVALID_TOPIC_FILTER");
            String kind = legacy ? "legacy-messages" : "messages";
            String order = legacy ? "m.id" : "m.messageSeq";
            long high = legacy ? em.createQuery("select coalesce(max(m.id), 0) from AiChatMessage m where m.sessionId = :session", Long.class)
                    .setParameter("session", sessionId).getSingleResult() : s.getLastMessageSeq();
            long eventHigh = s.getLastEventSeq();
            Long before = null;
            if (cursor != null) {
                var p = cursors.decode(cursor, kind, sessionId, topicId);
                high = p.high(); before = p.position(); eventHigh = p.eventHigh();
            }
            var query = em.createQuery("select m from AiChatMessage m where m.sessionId = :session "
                            + "and " + order + " <= :high " + (before == null ? "" : "and " + order + " < :before ")
                            + (topicId == null ? "" : "and m.topicId = :topic ") + "order by " + order + " desc", AiChatMessage.class)
                    .setParameter("session", sessionId).setParameter("high", high)
                    .setMaxResults(limit + 1);
            if (before != null) query.setParameter("before", before);
            if (topicId != null) query.setParameter("topic", topicId);
            var rows = new ArrayList<>(query.getResultList()); boolean more = rows.size() > limit;
            if (more) rows.remove(rows.size() - 1);
            String next = more ? cursors.encode(new TeamCursor.Position(kind, sessionId, topicId,
                    high, legacy ? rows.get(rows.size() - 1).getId() : rows.get(rows.size() - 1).getMessageSeq(), eventHigh)) : null;
            Collections.reverse(rows);
            String snapshot = cursors.encode(new TeamCursor.Position("events", sessionId, topicId,
                    eventHigh, eventHigh));
            return new TeamViews.Page<>(rows.stream().map(this::message).toList(), next, more, snapshot);
        });
    }

    /** Replay only. An events cursor from history fixes the initial event position without missing later commits. */
    public TeamViews.Page<TeamViews.Event> events(String sessionId, String topicId, String cursor,
                                                 int limit, Authentication auth) {
        users.requireActive(auth); limit(limit);
        return tx.execute(status -> {
            var s = session(sessionId); long after = 0;
            if (cursor != null) after = cursors.decode(cursor, "events", sessionId, topicId).position();
            var query = em.createQuery("select e from AiTeamEvent e where e.sessionId = :session "
                            + "and e.seq > :after and e.seq <= :high "
                            + (topicId == null ? "" : "and (e.topicId = :topic or e.topicId is null) ")
                            + "order by e.seq", AiTeamEvent.class)
                    .setParameter("session", sessionId).setParameter("after", after)
                    .setParameter("high", s.getLastEventSeq()).setMaxResults(limit + 1);
            if (topicId != null) query.setParameter("topic", topicId);
            var rows = new ArrayList<>(query.getResultList()); boolean more = rows.size() > limit;
            if (more) rows.remove(rows.size() - 1);
            long last = rows.isEmpty() ? after : rows.get(rows.size() - 1).getSeq();
            String next = cursors.encode(new TeamCursor.Position("events", sessionId, topicId, s.getLastEventSeq(), last));
            return new TeamViews.Page<>(rows.stream().map(this::eventView).toList(), next, more, next);
        });
    }

    private TeamViews.Message message(AiChatMessage m) {
        var mentions = em.createQuery("select x from AiTeamMessageMention x where x.sessionId = :session "
                        + "and x.messageId = :message order by x.ordinal", AiTeamMessageMention.class)
                .setParameter("session", m.getSessionId()).setParameter("message", m.getId()).getResultList()
                .stream().map(x -> new TeamViews.Mention(x.getParticipantId(), x.getPurpose())).toList();
        boolean legacy = m.getProvenanceType() == null || m.getProvenanceType() == ProvenanceType.LEGACY_UNATTRIBUTED;
        var actor = legacy ? null : new TeamViews.Actor(m.getSenderKind(), string(m.getSenderUserId()),
                m.getSenderParticipantId(), m.getSenderAgentIdentityId(), m.getSenderProducer(), m.getSenderDisplayNameSnapshot());
        var provenance = legacy ? new TeamViews.Provenance(ProvenanceType.LEGACY_UNATTRIBUTED, null, null, null, m.getId().toString())
                : new TeamViews.Provenance(m.getProvenanceType(), m.getReceptionOperationId(), m.getSourceEventId(), m.getSenderProducer(), null,
                        m.getWorkItemId(), m.getRunId(), m.getCallId());
        return new TeamViews.Message(m.getId().toString(), m.getSessionId(), string(m.getMessageSeq()), m.getTopicId(), actor,
                m.getKind() == null ? MessageKind.TEXT : m.getKind(), filter.filter(m.getContent()), mentions,
                string(m.getReplyToMessageId()), m.getCreatedAt().toInstant(ZoneOffset.UTC), provenance);
    }

    private TeamViews.Event eventView(AiTeamEvent e) {
        Class<? extends TeamViews.EventPayload> type = switch (e.getType()) {
            case "message.created" -> TeamViews.MessageCreated.class;
            case "participant.changed" -> TeamViews.ParticipantChanged.class;
            case "topic.changed" -> TeamViews.TopicChanged.class;
            case "reception.changed" -> TeamViews.ReceptionChanged.class;
            case "work_item.changed" -> TeamViews.WorkItemChanged.class;
            case "run.changed" -> TeamViews.RunChanged.class;
            case "call.changed" -> TeamViews.CallChanged.class;
            default -> throw new TeamFailure(503, "EVENT_SCHEMA_UNAVAILABLE");
        };
        return new TeamViews.Event(e.getSchemaVersion(), e.getId(), e.getSessionId(), e.getSeq().toString(),
                e.getOccurredAt().toInstant(ZoneOffset.UTC), e.getType(), e.getTopicId(),
                new TeamViews.Actor(e.getActorKind(), string(e.getActorUserId()), e.getActorParticipantId(),
                        e.getActorAgentIdentityId(), e.getActorProducer(), e.getActorDisplayNameSnapshot()), read(e.getPayloadJson(), type));
    }

    private static String string(Long value) { return value == null ? null : value.toString(); }
    private static void limit(int limit) { if (limit < 1 || limit > 200) throw invalid(); }

    /** Invitations resolve only the three deployment-controlled identities. */
    public TeamViews.Reception invite(String sessionId, String key, TeamRequests.Invite request, Authentication auth) {
        var user = users.requireActive(auth);
        if (request == null || !PROFESSIONALS.contains(request.getRegisteredIdentityRef())) throw invalid();
        String registration = request.getRegisteredIdentityRef(); long revision = TeamRevision.parse(request.getExpectedRevision());
        return mutate(sessionId, key, OperationType.INVITE_PARTICIPANT, List.of(registration, Long.toString(revision)), user, s -> {
            revision(s.getRevision(), revision);
            var identity = em.createQuery("select i from AiTeamIdentity i where i.registrationKey = :key", AiTeamIdentity.class)
                    .setParameter("key", registration).getResultStream().findFirst()
                    .orElseThrow(() -> new TeamFailure(409, "IDENTITY_UNAVAILABLE"));
            if (identity.getKind() != IdentityKind.PROFESSIONAL || identity.getState() != IdentityState.ACTIVE
                    || identity.getResourceAgentId() != null) throw new TeamFailure(409, "IDENTITY_UNAVAILABLE");
            var seats = em.createQuery("select p from AiTeamParticipant p where p.sessionId = :session "
                            + "and p.agentIdentityId = :identity and p.state <> :left", AiTeamParticipant.class)
                    .setParameter("session", sessionId).setParameter("identity", identity.getId())
                    .setParameter("left", ParticipantState.LEFT).getResultList();
            if (!seats.isEmpty()) throw new TeamFailure(409, "PARTICIPANT_ALREADY_PRESENT");
            var p = new AiTeamParticipant(); p.setId(id()); p.setSessionId(sessionId); p.setKind(ParticipantKind.AGENT);
            p.setAgentIdentityId(identity.getId()); p.setAgentIdentityKind(IdentityKind.PROFESSIONAL);
            p.setTemplateRef(identity.getTemplateRef()); p.setRole(ParticipantRole.EXPERT); p.setState(ParticipantState.ACTIVE);
            p.setDisplayNameSnapshot(filter.filter(identity.getDisplayName())); p.setJoinedAt(now()); em.persist(p);
            s.setMode(SessionMode.GROUP); s.setRevision(Math.addExact(s.getRevision(), 1));
            event(s, null, "participant.changed", user, new TeamViews.ParticipantChanged(p.getId(), "0", p.getState()));
            return new TeamViews.Result(sessionId, null, null, p.getId(), List.of());
        });
    }

    public TeamViews.Reception leave(String sessionId, String participantId, String key,
                                     TeamRequests.Revision request, Authentication auth) {
        var user = users.requireActive(auth); if (request == null) throw invalid();
        long revision = TeamRevision.parse(request.getExpectedRevision()); text(participantId, 64);
        return mutate(sessionId, key, OperationType.LEAVE_PARTICIPANT, List.of(participantId, Long.toString(revision)), user, s -> {
            var p = em.find(AiTeamParticipant.class, participantId);
            if (p == null || !sessionId.equals(p.getSessionId())) throw new TeamFailure(404, "PARTICIPANT_NOT_FOUND");
            revision(p.getRevision(), revision);
            if (participantId.equals(s.getCoordinatorParticipantId()) || !em.createQuery(
                            "select t.id from AiTeamTopic t where t.sessionId = :session and t.coordinatorParticipantId = :participant", String.class)
                    .setParameter("session", sessionId).setParameter("participant", participantId).setMaxResults(1).getResultList().isEmpty()) {
                throw new TeamFailure(409, "COORDINATOR_HANDOFF_REQUIRED");
            }
            if (p.getState() == ParticipantState.LEFT) throw new TeamFailure(409, "PARTICIPANT_UNAVAILABLE");
            p.setState(ParticipantState.LEFT); p.setLeftAt(now()); p.setRevision(Math.addExact(p.getRevision(), 1));
            s.setRevision(Math.addExact(s.getRevision(), 1));
            event(s, null, "participant.changed", user,
                    new TeamViews.ParticipantChanged(p.getId(), p.getRevision().toString(), p.getState()));
            return new TeamViews.Result(sessionId, null, null, p.getId(), List.of());
        });
    }

    public TeamViews.Reception createTopic(String sessionId, String key, TeamRequests.CreateTopic request, Authentication auth) {
        var user = users.requireActive(auth); if (request == null) throw invalid();
        text(request.getTitle(), 128); String title = request.getTitle(); long revision = TeamRevision.parse(request.getExpectedRevision());
        return mutate(sessionId, key, OperationType.CREATE_TOPIC, List.of(title, Long.toString(revision)), user, s -> {
            revision(s.getRevision(), revision);
            var coordinator = em.find(AiTeamParticipant.class, s.getCoordinatorParticipantId());
            if (coordinator == null || !sessionId.equals(coordinator.getSessionId()) || coordinator.getKind() != ParticipantKind.AGENT
                    || coordinator.getState() != ParticipantState.ACTIVE) throw new TeamFailure(409, "COORDINATOR_UNAVAILABLE");
            var t = new AiTeamTopic(); t.setId(id()); t.setSessionId(sessionId); t.setTitle(filter.filter(title));
            t.setCoordinatorParticipantId(coordinator.getId()); t.setState(TopicState.OPEN); t.setCreatedAt(now()); t.setUpdatedAt(now());
            em.persist(t); s.setRevision(Math.addExact(s.getRevision(), 1));
            event(s, t.getId(), "topic.changed", user, new TeamViews.TopicChanged(t.getId(), "0", t.getState()));
            return new TeamViews.Result(sessionId, null, t.getId(), null, List.of());
        });
    }

    private TeamViews.Reception mutate(String sessionId, String key, OperationType operation, Object fields, User user,
                                       java.util.function.Function<AiChatSession, TeamViews.Result> mutation) {
        policy.requireCreate(null);
        String lookup = digests.lookup(key); String digest = digests.request(operation.name(), sessionId, fields, 1);
        return tx.execute(status -> {
            var s = session(sessionId);
            var prior = receptions.findByRequesterUserIdAndOperationTypeAndSessionIdAndIdempotencyKeyDigest(user.getId(), operation, sessionId, lookup);
            if (prior.isPresent()) return replay(prior.get(), digest);
            writable(s, user);
            var result = mutation.apply(s);
            var r = accepted(sessionId, user.getId(), operation, lookup, digest);
            applied(s, r, user, result); em.flush(); return view(r);
        });
    }

    private static void revision(Long actual, long expected) {
        if (actual == null || actual != expected) throw new TeamFailure(409, "REVISION_CONFLICT");
    }

    private TeamViews.Participant participant(AiTeamParticipant p) {
        return new TeamViews.Participant(p.getId(), p.getSessionId(), p.getKind(),
                p.getUserId() == null ? null : p.getUserId().toString(), p.getAgentIdentityId(),
                p.getRole(), p.getState(), p.getDisplayNameSnapshot(), p.getJoinedAt().toInstant(ZoneOffset.UTC),
                p.getLeftAt() == null ? null : p.getLeftAt().toInstant(ZoneOffset.UTC), p.getRevision().toString());
    }

    private AiChatSession session(String id) {
        if (id == null || id.isBlank()) throw invalid();
        return sessions.findByIdForUpdate(id).orElseThrow(() -> new TeamFailure(404, "SESSION_NOT_FOUND"));
    }
    private void writable(AiChatSession s, User user) {
        users.requireActive(user.getId());
        policy.requireWrite(s.getResourceAgentId(), s.getArchivedAt() != null, s.getTeamEnabledAt() != null);
    }
    private void validate(AiChatSession s, SendFields fields) {
        var topic = em.find(AiTeamTopic.class, fields.topicId(), LockModeType.PESSIMISTIC_WRITE);
        if (topic == null || !s.getId().equals(topic.getSessionId())) throw new TeamFailure(404, "TOPIC_NOT_FOUND");
        if (!Objects.equals(topic.getRevision(), fields.revision())) throw new TeamFailure(409, "REVISION_CONFLICT");
        if (topic.getState() != TopicState.OPEN) throw new TeamFailure(409, "TOPIC_UNAVAILABLE");
        if (fields.replyId() != null) {
            var reply = em.find(AiChatMessage.class, fields.replyId());
            if (reply == null || !s.getId().equals(reply.getSessionId())) throw new TeamFailure(400, "INVALID_REPLY");
        }
        for (String id : fields.mentions()) {
            var p = em.find(AiTeamParticipant.class, id);
            if (p == null || !s.getId().equals(p.getSessionId()) || p.getState() != ParticipantState.ACTIVE
                    || p.getResourceAgentId() != null) throw new TeamFailure(400, "INVALID_MENTION");
            if (p.getKind() == ParticipantKind.AGENT) {
                var identity = em.find(AiTeamIdentity.class, p.getAgentIdentityId());
                if (identity == null || identity.getKind() != IdentityKind.PROFESSIONAL
                        || identity.getState() != IdentityState.ACTIVE || !TeamProfessionalIdentity.allowed(identity)) {
                    throw new TeamFailure(400, "INVALID_MENTION");
                }
            } else users.requireActive(p.getUserId());
        }
    }
    private SendFields freeze(TeamRequests.SendMessage r) {
        if (r == null) throw invalid();
        text(r.getTopicId(), 64); text(r.getContent(), 16000);
        long revision = TeamRevision.parse(r.getExpectedTopicRevision());
        if (r.getMentions() == null || r.getMentions().size() > 4) throw invalid();
        var ids = new ArrayList<String>();
        for (var mention : r.getMentions()) {
            if (mention == null || mention.getPurpose() != MentionPurpose.ADDRESS) throw invalid();
            text(mention.getParticipantId(), 64);
            if (ids.contains(mention.getParticipantId())) throw new TeamFailure(400, "INVALID_MENTION");
            ids.add(mention.getParticipantId());
        }
        Long reply = null;
        if (r.getReplyToMessageId() != null) {
            try { reply = Long.valueOf(r.getReplyToMessageId()); if (reply <= 0) throw invalid(); }
            catch (NumberFormatException e) { throw invalid(); }
        }
        return new SendFields(r.getTopicId(), r.getContent(), List.copyOf(ids), reply, revision);
    }
    private AiTeamReceptionOperation accepted(String session, Long user, OperationType operation, String lookup, String digest) {
        return accepted(session, user, operation, lookup, digest, 1);
    }

    private AiTeamReceptionOperation accepted(String session, Long user, OperationType operation, String lookup, String digest, int digestVersion) {
        var r = new AiTeamReceptionOperation(); var now = now(); r.setId(id()); r.setSessionId(session);
        r.setRequesterUserId(user); r.setOperationType(operation); r.setIdempotencyKeyDigest(lookup);
        r.setLookupDigestVersion(1); r.setRequestDigest(digest); r.setRequestDigestVersion(digestVersion);
        r.setStatus(ReceptionStatus.ACCEPTED); r.setCreatedAt(now); r.setUpdatedAt(now);
        r.setApplyDeadlineAt(now.plusSeconds(30)); r.setIdempotencyExpiresAt(now.plusHours(24)); em.persist(r); return r;
    }
    private void applied(AiChatSession s, AiTeamReceptionOperation r, User user, TeamViews.Result result) {
        r.setStatus(ReceptionStatus.APPLIED); r.setResultSchemaVersion(1); r.setResultJson(write(result));
        r.setUpdatedAt(now()); r.setRevision(r.getRevision() + 1);
        event(s, result.topicId(), "reception.changed", user,
                new TeamViews.ReceptionChanged(r.getId(), ReceptionStatus.APPLIED, result, null));
    }
    private TeamViews.Reception reject(AiChatSession s, AiTeamReceptionOperation r, User user) {
        return reject(s, r, user, "REQUEST_NOT_APPLIED_BEFORE_DEADLINE");
    }
    private TeamViews.Reception reject(AiChatSession s, AiTeamReceptionOperation r, User user, String reason) {
        var error = new TeamViews.Error(reason, false); r.setStatus(ReceptionStatus.REJECTED);
        r.setResultSchemaVersion(1); r.setErrorJson(write(error)); r.setUpdatedAt(now()); r.setRevision(r.getRevision() + 1);
        event(s, null, "reception.changed", user, new TeamViews.ReceptionChanged(r.getId(), ReceptionStatus.REJECTED, null, error));
        return view(r);
    }
    private void event(AiChatSession s, String topic, String type, User user, TeamViews.EventPayload payload) {
        TeamTranscriptAppender.TranscriptEvent change;
        TeamTranscriptAppender.EventActorSource actor;
        if (payload instanceof TeamViews.ReceptionChanged r) {
            change = new TeamTranscriptAppender.ReceptionChanged(r.receptionOperationId());
            actor = user == null ? new TeamTranscriptAppender.SessionServiceActor()
                    : new TeamTranscriptAppender.ReceptionActor(r.receptionOperationId());
        } else if (payload instanceof TeamViews.ParticipantChanged p) {
            change = new TeamTranscriptAppender.ParticipantChanged(p.participantId());
            actor = new TeamTranscriptAppender.ActiveUserActor(user.getId());
        } else if (payload instanceof TeamViews.TopicChanged t) {
            change = new TeamTranscriptAppender.TopicChanged(t.topicId());
            actor = new TeamTranscriptAppender.ActiveUserActor(user.getId());
        } else throw new TeamFailure(400, "INVALID_TRANSCRIPT_APPEND");
        transcript.appendEvent(new TeamTranscriptAppender.EventAppend(s.getId(), actor, change));
    }
    private TeamViews.Reception replay(AiTeamReceptionOperation r, String digest) {
        return replay(r, digest, 1);
    }

    private TeamViews.Reception replay(AiTeamReceptionOperation r, String digest, int digestVersion) {
        expiry(r);
        if (r.getLookupDigestVersion() != 1 || (r.getRequestDigestVersion() != 1 && r.getRequestDigestVersion() != 2)) throw new TeamFailure(503, "DIGEST_VERSION_UNAVAILABLE");
        if (r.getRequestDigestVersion() != digestVersion) throw new TeamFailure(409, "IDEMPOTENCY_CONFLICT");
        if (!Objects.equals(r.getRequestDigest(), digest)) throw new TeamFailure(409, "IDEMPOTENCY_CONFLICT");
        return view(r);
    }
    private void expiry(AiTeamReceptionOperation r) {
        if (!now().isBefore(r.getIdempotencyExpiresAt())) throw new TeamFailure(410, "IDEMPOTENCY_RECORD_EXPIRED");
    }
    private TeamViews.Reception view(AiTeamReceptionOperation r) {
        return new TeamViews.Reception(r.getId(), r.getSessionId(), r.getRequesterUserId().toString(), r.getOperationType(),
                r.getStatus(), r.getCreatedAt().toInstant(ZoneOffset.UTC), r.getUpdatedAt().toInstant(ZoneOffset.UTC),
                r.getIdempotencyExpiresAt().toInstant(ZoneOffset.UTC), read(r.getResultJson(), TeamViews.Result.class),
                read(r.getErrorJson(), TeamViews.Error.class));
    }
    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception e) { throw new TeamFailure(503, "SERIALIZATION_UNAVAILABLE"); }
    }
    private <T> T read(String value, Class<T> type) {
        if (value == null) return null;
        try { return json.readValue(value, type); }
        catch (Exception e) { throw new TeamFailure(503, "RECEPTION_INTEGRITY_ERROR"); }
    }
    private static void text(String value, int max) { if (value == null || value.isBlank() || value.length() > max) throw invalid(); }
    private static TeamFailure invalid() { return new TeamFailure(400, "INVALID_REQUEST"); }
    private static String id() { return UUID.randomUUID().toString(); }
    /** Match DATETIME(6) before persistence so initial and replay receptions have identical timestamps. */
    private static LocalDateTime now() {
        return LocalDateTime.ofInstant(java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS), ZoneOffset.UTC);
    }
    private record CreateFields(String title, SessionMode mode) {}
    private record BoundCreateFields(String title, SessionMode mode, String resourceAgentId, RuntimeMode runtimeMode,
                                     List<String> roster, ParticipantRole resourceRole) {}
    private record SendFields(String topicId, String content, List<String> mentions, Long replyId, Long revision) {}
    private record Admission(String id, boolean initial, TeamViews.Reception view) {}
}
