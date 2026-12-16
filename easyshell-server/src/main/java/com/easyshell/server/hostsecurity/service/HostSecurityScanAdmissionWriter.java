package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.action.BusinessDrafts;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.dto.AiModelSelection;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.service.AiAutoApproveService;
import com.easyshell.server.ai.service.ChatModelAvailability;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanCreateRequest.AutoApprove;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Own transaction for one admission insert; callers retry reads after unique-key races. */
@Service
public class HostSecurityScanAdmissionWriter {
    private final HostSecurityScanRepository scans;
    private final HostSecurityScanTargetRepository targets;
    private final AuditLogService audit;
    private final AiScheduledTaskRepository schedules;
    private final HostIdentityService identities;
    private final SessionMutationLease leases;
    private final BusinessDrafts drafts;
    private final AiAutoApproveService approvals;
    private final JdbcTemplate jdbc;
    @PersistenceContext
    private EntityManager entityManager;

    /** Compatibility for isolated schedule callers that never bind manual targets. */
    public HostSecurityScanAdmissionWriter(HostSecurityScanRepository scans,
                                           HostSecurityScanTargetRepository targets,
                                           AuditLogService audit, AiScheduledTaskRepository schedules) {
        this(scans, targets, audit, schedules, null, null, null, null, null);
    }

    @Autowired
    public HostSecurityScanAdmissionWriter(HostSecurityScanRepository scans,
                                           HostSecurityScanTargetRepository targets,
                                           AuditLogService audit, AiScheduledTaskRepository schedules,
                                           HostIdentityService identities, SessionMutationLease leases,
                                           @Lazy BusinessDrafts drafts, @Lazy AiAutoApproveService approvals,
                                           JdbcTemplate jdbc) {
        this.scans = scans;
        this.targets = targets;
        this.audit = audit;
        this.schedules = schedules;
        this.identities = identities;
        this.leases = leases;
        this.drafts = drafts;
        this.approvals = approvals;
        this.jdbc = jdbc;
    }

    public record TargetGeneration(String agentId, long generation) { }
    public record ScheduleRef(long id, int version, boolean manual) { }
    public record Confirmation(String key, String draftId, Long draftVersion, AutoApprove autoApprove,
                               String newSessionTitle, AiModelSelection model) {
        public Confirmation {
            if ((draftId == null) != (draftVersion == null)
                    || draftId != null && (!draftId.equals(key) || draftVersion < 1)) {
                throw new BusinessException(400, "INVALID_SCAN_DRAFT");
            }
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public HostSecurityScan admitScheduled(ScheduleRef expected, HostSecurityScan scan,
                                            List<TargetGeneration> frozenTargets, String actorUsername, String clientIp) {
        // Serialize only admission with edits and stops. Target discovery and AI work stay outside this lock.
        var task = schedules.lockById(expected.id()).orElse(null);
        if (task == null || !task.isSecurityScan() || task.requiresCreatorReview()
                || !Objects.equals(expected.id(), scan.getScheduledTaskId())
                || !Objects.equals(expected.version(), task.getDefinitionVersion())
                || !Objects.equals(task.executionActor(), scan.getActorUserId())
                || !expected.manual() && !Boolean.TRUE.equals(task.getEnabled())) {
            throw new BusinessException(409, "SCHEDULE_DEFINITION_CHANGED", "SCHEDULE_DEFINITION_CHANGED");
        }
        insert(scan, frozenTargets);
        auditCreation(scan, frozenTargets.size(), actorUsername, clientIp);
        return scan;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public HostSecurityScan admit(HostSecurityScan scan, Map<String, Long> generations, Confirmation confirmation,
                                  String actorUsername, String clientIp) {
        if (scan.getId() != null || !HostSecurityJson.sha256(confirmation.key()).equals(scan.getSubmissionKeyDigest())) {
            throw new BusinessException(409, "SCAN_ADMISSION_CONFLICT");
        }
        var model = confirmation.model();
        if (model != null && !ChatModelAvailability.available(jdbc, model.provider(), model.model(), true)) {
            throw new BusinessException(400, "SCAN_MODEL_UNAVAILABLE");
        }
        if (confirmation.newSessionTitle() != null) createTranscript(scan, confirmation.newSessionTitle());
        reserveTranscript(scan);
        insert(scan, lockGenerations(generations));
        if (confirmation.draftId() != null) {
            drafts.accept(scan.getActorUserId(), "SECURITY_SCAN", confirmation.draftId(), confirmation.draftVersion(),
                    confirmation.key(), scan.getRequestDigest(), scan.getId(), generations);
        }
        // Resolve the investigation from the flushed scan. Even an omitted opt-in must retire
        // the empty transcript's previous ordinary policy and fence pending edits from that scope.
        var policy = confirmation.autoApprove();
        approvals.initialize(scan.getActorUserId(), scan.getAiSessionId(), policy == null ? null
                : new AiAutoApproveService.PolicyRequest(policy.mode(), policy.levels(), null));
        auditCreation(scan, generations.size(), actorUsername, clientIp);
        return scan;
    }

    static final class SessionReserved extends BusinessException {
        SessionReserved() { super(409, "SESSION_ALREADY_SCANNING"); }
    }

    private void createTranscript(HostSecurityScan scan, String title) {
        if (scan.getAiSessionId() != null || scan.getActiveSessionId() != null) {
            throw new BusinessException(409, "SCAN_ADMISSION_CONFLICT");
        }
        var session = new AiChatSession();
        session.setId("chat_" + UUID.randomUUID().toString().replace("-", ""));
        session.setUserId(scan.getActorUserId());
        session.setTitle(title);
        session.setProvider("default");
        // An assigned ID must only insert, never merge into an existing transcript on collision.
        entityManager.persist(session);
        entityManager.flush();
        scan.setAiSessionId(session.getId());
        scan.setActiveSessionId(session.getId());
    }

    private void reserveTranscript(HostSecurityScan scan) {
        String session = scan.getAiSessionId();
        Long actor = scan.getActorUserId();
        if (scan.getScanType() != HostSecurityScanType.MANUAL || scan.getScheduledTaskId() != null
                || session == null || !session.equals(scan.getActiveSessionId())) {
            throw new BusinessException(409, "SCAN_ADMISSION_CONFLICT");
        }
        scans.lockOwnedSession(session, actor).filter(session::equals)
                .orElseThrow(() -> new BusinessException(404, "SESSION_NOT_FOUND"));
        // A concurrent creator may already have committed and started. Resolve its key before
        // treating either its lease or its investigation messages as ordinary activity.
        if (scans.investigationSession(session) != 0) throw new SessionReserved();
        holdUntilCommit(session);
        if (session.startsWith("scan_") || session.startsWith("ops_config_") || session.startsWith("ops_incident_")
                || scans.emptyManualTranscript(session) != 1) {
            throw new BusinessException(409, "SCAN_SESSION_ALREADY_HAS_ACTIVITY");
        }
    }

    // Chat takes this non-blocking lease before registering a run, then rechecks the
    // reservation. Releasing it when this method returns would leave a gap before commit.
    private void holdUntilCommit(String session) {
        if (leases == null || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Manual admission requires a transactional session lease");
        }
        SessionMutationLease.Token lease;
        try {
            lease = leases.acquire(session);
        } catch (BusinessException busy) {
            if (busy.getCode() != 409) throw busy;
            throw new BusinessException(409, "SCAN_SESSION_ALREADY_HAS_ACTIVITY");
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) { lease.close(); }
        });
    }

    /** Held through the admission or pre-subscription binding commit, never through chat execution. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<TargetGeneration> lockGenerations(Map<String, Long> expected) {
        if (identities == null) throw new BusinessException(503, "HOST_IDENTITY_UNAVAILABLE");
        if (expected == null || expected.isEmpty() || expected.size() > HostSecurityScanService.MAX_TARGETS) {
            throw new BusinessException(409, "SCAN_TARGET_MISMATCH");
        }
        var frozen = expected.keySet().stream().sorted().map(id -> new TargetGeneration(id, expected.get(id))).toList();
        for (var target : frozen) {
            var identity = identities.lock(target.agentId());
            if (identity == null || !identity.active() || !target.agentId().equals(identity.agentId())
                    || identity.generation() != target.generation() || target.generation() <= 0) {
                throw new BusinessException(409, "TARGET_GENERATION_CHANGED");
            }
        }
        if (!scans.lockLiveTargets(expected.keySet()).containsAll(expected.keySet())) {
            throw new BusinessException(409, "TARGET_GENERATION_CHANGED");
        }
        return frozen;
    }

    private void insert(HostSecurityScan scan, List<TargetGeneration> frozenTargets) {
        scans.saveAndFlush(scan);
        for (TargetGeneration target : frozenTargets) {
            targets.save(new HostSecurityScanTarget(scan.getId(), target.agentId(), target.generation()));
        }
        targets.flush();
    }

    private void auditCreation(HostSecurityScan scan, int count, String actorUsername, String clientIp) {
        audit.logSync(scan.getActorUserId(), actorUsername, "SECURITY_SCAN_CREATE",
                "host_security_scan", String.valueOf(scan.getId()),
                "targetCount=" + count, clientIp, "success");
    }
}
