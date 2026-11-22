package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanCreateRequest;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationEvent;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.TreeSet;

/**
 * Scan admission. Manual idempotency is actor-scoped: the same Idempotency-Key and canonical
 * request returns the same scan; a different request under the same key is a conflict. Manual
 * target generations are resolved once here and frozen into host_security_scan_target. Scheduled
 * admission (H-3) uses a stable occurrence key, freezes the occurrence's target snapshot and
 * reserves one active scan per plan.
 */
@Service
public class HostSecurityScanService {
    static final int MAX_TARGETS = 50;
    private static final int MAX_OBJECTIVE = 2000;
    private static final int MAX_SCOPE = 2000;

    private final HostSecurityScanRepository scans;
    private final HostSecurityScanTargetRepository targets;
    private final HostIdentityService identities;
    private final HostSecurityScanAdmissionWriter writer;
    private final ObjectMapper json;
    private final LiteUserAccess users;
    private final AuditLogService audit;
    private final AiChatSessionRepository sessions;
    private ApplicationEventPublisher events;

    public HostSecurityScanService(HostSecurityScanRepository scans,
                                   HostSecurityScanTargetRepository targets,
                                   HostIdentityService identities,
                                   HostSecurityScanAdmissionWriter writer,
                                   ObjectMapper json,
                                   LiteUserAccess users,
                                   AuditLogService audit,
                                   AiChatSessionRepository sessions) {
        this.scans = scans;
        this.targets = targets;
        this.identities = identities;
        this.writer = writer;
        this.json = json;
        this.users = users;
        this.audit = audit;
        this.sessions = sessions;
    }

    /** Optional in unit tests; production publishes after-commit notification events. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEvents(ApplicationEventPublisher events) {
        this.events = events;
    }

    public HostSecurityScan create(HostSecurityScanCreateRequest request, String idempotencyKey,
                                   ActiveUser actor, String clientIp) {
        if (actor == null || actor.id() == null || actor.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (request == null) throw new BusinessException(400, "Scan request is required");
        String sessionId = required(request.getAiSessionId(), "aiSessionId", 64);
        requireOwnedSession(sessionId, actor.id());
        String objective = required(request.getObjective(), "objective", MAX_OBJECTIVE);
        String scope = optional(request.getScope(), "scope", MAX_SCOPE);
        List<String> agentIds = normalizeTargets(request.getTargetAgentIds());

        String keyDigest = submissionDigest(idempotencyKey);
        Map<String, Object> requestSnapshot = new LinkedHashMap<>();
        requestSnapshot.put("schemaVersion", 1);
        requestSnapshot.put("objective", objective);
        requestSnapshot.put("scope", scope);
        requestSnapshot.put("targetAgentIds", agentIds);
        String requestJson = HostSecurityJson.toJson(json, requestSnapshot);
        String requestDigest = HostSecurityJson.sha256(requestJson);

        var idempotent = scans.findByActorUserIdAndSubmissionKeyDigest(actor.id(), keyDigest);
        if (idempotent.isPresent()) {
            return replay(idempotent.get(), requestDigest);
        }
        var sessionConflict = scans.findByActiveSessionId(sessionId);
        if (sessionConflict.isPresent()) {
            throw new BusinessException(409, "SESSION_ALREADY_SCANNING");
        }

        List<HostSecurityScanAdmissionWriter.TargetGeneration> frozen = new ArrayList<>();
        List<Map<String, Object>> targetSnapshots = new ArrayList<>();
        for (String agentId : agentIds) {
            OptionalLong generation = identities.activeGeneration(agentId);
            if (generation.isEmpty()) {
                throw new BusinessException(400, "TARGET_NOT_ACTIVE: " + agentId);
            }
            frozen.add(new HostSecurityScanAdmissionWriter.TargetGeneration(agentId, generation.getAsLong()));
            Map<String, Object> target = new LinkedHashMap<>();
            target.put("agentId", agentId);
            target.put("generation", generation.getAsLong());
            targetSnapshots.add(target);
        }
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("schemaVersion", 1);
        definition.put("scanType", HostSecurityScanType.MANUAL.name());
        definition.put("toolPolicy", "HOST_SECURITY_H1");
        definition.put("targets", targetSnapshots);
        String definitionJson = HostSecurityJson.toJson(json, definition);

        HostSecurityScan scan = new HostSecurityScan();
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setActorUserId(actor.id());
        scan.setAiSessionId(sessionId);
        scan.setActiveSessionId(sessionId);
        scan.setSubmissionKeyDigest(keyDigest);
        scan.setRequestDigest(requestDigest);
        scan.setStatus(HostSecurityScanStatus.PENDING);
        scan.setCoverage("NOT_STARTED");
        scan.setRequestSnapshotJson(requestJson);
        scan.setDefinitionSnapshotJson(definitionJson);

        try {
            return writer.admit(scan, frozen, actor.username(), clientIp);
        } catch (DataIntegrityViolationException race) {
            var existing = scans.findByActorUserIdAndSubmissionKeyDigest(actor.id(), keyDigest);
            if (existing.isPresent()) return replay(existing.get(), requestDigest);
            if (scans.findByActiveSessionId(sessionId).isPresent()) {
                throw new BusinessException(409, "SESSION_ALREADY_SCANNING");
            }
            throw new BusinessException(409, "SCAN_ADMISSION_CONFLICT");
        }
    }

    public record ScheduledAdmission(HostSecurityScan scan, boolean created) { }

    /**
     * Scheduled admission uses the occurrence key as the idempotency key, freezes the target
     * generations resolved for that occurrence and reserves the schedule until a terminal event.
     * A concurrent occurrence of the same plan hits the unique active schedule key instead of
     * starting a second AI run.
     */
    public ScheduledAdmission admitScheduled(Long actorUserId, String actorName, String sessionId,
                                             Long scheduledTaskId, String occurrenceId,
                                             String occurrenceKey, String requestSnapshotJson,
                                             String definitionSnapshotJson,
                                             List<HostSecurityScanAdmissionWriter.TargetGeneration> frozenTargets,
                                             String clientIp) {
        if (actorUserId == null || actorUserId <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (scheduledTaskId == null || scheduledTaskId <= 0) {
            throw new BusinessException(400, "scheduledTaskId is required");
        }
        String stableKey = required(occurrenceKey, "occurrenceKey", 96);
        String session = required(sessionId, "aiSessionId", 64);
        String occurrence = required(occurrenceId, "occurrenceId", 64);
        if (requestSnapshotJson == null || definitionSnapshotJson == null) {
            throw new BusinessException(400, "Scan snapshots are required");
        }
        requireOwnedSession(session, actorUserId);
        String keyDigest = submissionDigest(stableKey);
        String requestDigest = HostSecurityJson.sha256(requestSnapshotJson);

        var idempotent = scans.findByActorUserIdAndSubmissionKeyDigest(actorUserId, keyDigest);
        if (idempotent.isPresent()) {
            return new ScheduledAdmission(replay(idempotent.get(), requestDigest), false);
        }
        if (scans.findByActiveSessionId(session).isPresent()) {
            throw new BusinessException(409, "SCAN_OVERLAP");
        }
        if (frozenTargets == null || frozenTargets.isEmpty()) {
            throw new BusinessException(400, "Scheduled scan requires at least one frozen target");
        }
        if (frozenTargets.size() > MAX_TARGETS) {
            throw new BusinessException(400, "At most 50 targets are allowed");
        }

        HostSecurityScan scan = new HostSecurityScan();
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setActorUserId(actorUserId);
        scan.setAiSessionId(session);
        scan.setActiveSessionId(session);
        scan.setSubmissionKeyDigest(keyDigest);
        scan.setRequestDigest(requestDigest);
        scan.setStatus(HostSecurityScanStatus.PENDING);
        scan.setCoverage("NOT_STARTED");
        scan.setRequestSnapshotJson(requestSnapshotJson);
        scan.setDefinitionSnapshotJson(definitionSnapshotJson);
        scan.setScheduledTaskId(scheduledTaskId);
        scan.setOccurrenceId(occurrence);
        scan.setActiveScheduleKey(scheduleKey(scheduledTaskId));

        try {
            return new ScheduledAdmission(
                    writer.admit(scan, frozenTargets == null ? List.of() : frozenTargets,
                            actorName, clientIp), true);
        } catch (DataIntegrityViolationException race) {
            var existing = scans.findByActorUserIdAndSubmissionKeyDigest(actorUserId, keyDigest);
            if (existing.isPresent()) {
                return new ScheduledAdmission(replay(existing.get(), requestDigest), false);
            }
            if (scans.findByActiveSessionId(session).isPresent()) {
                throw new BusinessException(409, "SCAN_OVERLAP");
            }
            throw new BusinessException(409, "SCAN_OVERLAP");
        }
    }

    /** Scheduler starts the existing chat run after admission; this only moves scan/target state. */
    @Transactional
    public HostSecurityScan markScheduledRunning(Long scanId, Long actorUserId, String clientIp) {
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!Objects.equals(scan.getActorUserId(), actorUserId)) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (scan.getStatus() != null && scan.getStatus().terminal()) return scan;
        if (scan.getStatus() == HostSecurityScanStatus.WAITING) return scan;
        markRunning(scan, actorUserId, clientIp);
        setTargetState(scan.getId(), HostSecurityScanTargetState.RUNNING);
        return scan;
    }

    /** A run that ended in WAITING_INPUT keeps the schedule occupied and the session bound. */
    @Transactional
    public HostSecurityScan markWaiting(Long scanId, String clientIp) {
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (scan.getStatus() != null && scan.getStatus().terminal()) return scan;
        if (scan.getStatus() == HostSecurityScanStatus.WAITING) return scan;
        HostSecurityScanStatus before = scan.getStatus();
        scan.setStatus(HostSecurityScanStatus.WAITING);
        if (scan.getStartedAt() == null) scan.setStartedAt(LocalDateTime.now());
        scans.saveAndFlush(scan);
        setTargetState(scan.getId(), HostSecurityScanTargetState.WAITING);
        audit.log(scan.getActorUserId(), actorName(scan.getActorUserId()),
                "SECURITY_SCAN_WAITING", "host_security_scan", String.valueOf(scan.getId()),
                "from=" + before, clientIp, "success");
        return scan;
    }

    /**
     * Terminal scheduler projection. WAITING is not terminal; terminal events alone clear the
     * active session/schedule keys and record finished_at.
     */
    @Transactional
    public HostSecurityScan closeScheduled(Long scanId, HostSecurityScanStatus status,
                                           String reason, String clientIp) {
        if (status == null || !status.terminal()) {
            throw new BusinessException(400, "Only a terminal status may close a scan");
        }
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (scan.getStatus() != null && scan.getStatus().terminal()) return scan;

        HostSecurityScanStatus before = scan.getStatus();
        scan.setStatus(status);
        scan.setActiveSessionId(null);
        scan.setActiveScheduleKey(null);
        scan.setFinishedAt(LocalDateTime.now());
        scans.saveAndFlush(scan);
        HostSecurityScanTargetState targetState = switch (status) {
            case COMPLETED -> HostSecurityScanTargetState.COMPLETED;
            case PARTIAL -> HostSecurityScanTargetState.PARTIAL;
            case CANCELLED -> HostSecurityScanTargetState.CANCELLED;
            default -> HostSecurityScanTargetState.FAILED;
        };
        setTargetState(scan.getId(), targetState);
        audit.log(scan.getActorUserId(), actorName(scan.getActorUserId()),
                "SECURITY_SCAN_FINISH", "host_security_scan", String.valueOf(scan.getId()),
                "from=" + before + ";to=" + status + ";targets=" + targetState
                        + (reason == null || reason.isBlank() ? "" : ";reason=" + bounded(reason)),
                clientIp, "success");
        publishTerminal(scan, status, reason);
        return scan;
    }

    /**
     * Only scheduled scans emit lifecycle notifications. SCAN_COMPLETED is an internal fact in
     * the first policy contract; FAILED/PARTIAL/WAITING_EXPIRED are routable. The event is
     * published inside the transaction and consumed only after commit; a delivery failure can
     * never change or retry the scan.
     */
    private void publishTerminal(HostSecurityScan scan, HostSecurityScanStatus status, String reason) {
        if (events == null || scan.getScanType() != HostSecurityScanType.SCHEDULED) return;
        String eventType = switch (status) {
            case COMPLETED -> HostSecurityNotificationEvent.SCAN_COMPLETED;
            case FAILED -> HostSecurityNotificationEvent.SCAN_FAILED;
            case PARTIAL -> HostSecurityNotificationEvent.SCAN_PARTIAL;
            default -> null;
        };
        if (eventType == null) return;
        boolean waitingExpired = status == HostSecurityScanStatus.PARTIAL
                && reason != null && reason.startsWith("waiting-expired:");
        String suffix = waitingExpired ? "waiting-expired" : status.name().toLowerCase(java.util.Locale.ROOT);
        String eventId = "scan:" + scan.getId() + ":" + suffix;
        String summary = "扫描 #" + scan.getId() + " " + switch (status) {
            case COMPLETED -> "已完成";
            case FAILED -> "失败";
            case PARTIAL -> waitingExpired ? "等待确认过期，部分完成" : "部分完成";
            default -> status.name();
        };
        events.publishEvent(HostSecurityNotificationEvent.scan(eventId, eventId, scan.getId(),
                HostSecuritySeverity.HIGH, eventType, summary, scan.getActorUserId()));
    }

    private void setTargetState(Long scanId, HostSecurityScanTargetState state) {
        List<HostSecurityScanTarget> scanTargets = targets.findByScanId(scanId);
        if (scanTargets == null) scanTargets = List.of();
        scanTargets.forEach(target -> target.setState(state));
        targets.saveAll(scanTargets);
        targets.flush();
    }

    private String actorName(Long actorUserId) {
        try { return users.requireActive(actorUserId).getUsername(); }
        catch (RuntimeException unavailable) { return "account:" + actorUserId; }
    }

    private static String scheduleKey(Long scheduledTaskId) {
        return "scheduled_task:" + scheduledTaskId;
    }

    private static String bounded(String value) {
        return value.substring(0, Math.min(500, value.length()));
    }

    /**
     * First finding write starts the investigation. Repeated writes are idempotent and do not
     * duplicate the start audit. A terminal scan cannot be reopened implicitly.
     */
    @Transactional
    public HostSecurityScan markRunning(Long scanId, Long actorUserId, String clientIp) {
        if (actorUserId == null || actorUserId <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        return markRunning(scan, actorUserId, clientIp);
    }

    @Transactional
    public HostSecurityScan markRunning(HostSecurityScan scan, Long actorUserId, String clientIp) {
        if (actorUserId == null || actorUserId <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (scan == null) throw new BusinessException(404, "SCAN_NOT_FOUND");
        if (!Objects.equals(scan.getActorUserId(), actorUserId)) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (scan.getStatus() != null && scan.getStatus().terminal()) {
            throw new BusinessException(409, "SCAN_ALREADY_FINISHED");
        }
        if (scan.getStatus() == HostSecurityScanStatus.RUNNING) return scan;

        var actor = users.requireActive(actorUserId);
        HostSecurityScanStatus before = scan.getStatus();
        scan.setStatus(HostSecurityScanStatus.RUNNING);
        if (scan.getStartedAt() == null) scan.setStartedAt(LocalDateTime.now());
        scans.save(scan);
        audit.logSync(actorUserId, actor.getUsername(), "SECURITY_SCAN_START",
                "host_security_scan", String.valueOf(scan.getId()), "from=" + before, clientIp, "success");
        return scan;
    }

    /**
     * User-driven investigation end. Only the admitted scan actor may finish it; completing or
     * cancelling releases the one-active-scan-per-session binding without deleting history.
     */
    @Transactional
    public HostSecurityScan finish(Long scanId, ActiveUser actor, HostSecurityScanStatus status, String clientIp) {
        if (actor == null || actor.id() == null || actor.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (status != HostSecurityScanStatus.COMPLETED && status != HostSecurityScanStatus.CANCELLED) {
            throw new BusinessException(400, "Only COMPLETED or CANCELLED may finish a scan");
        }
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityScan scan = scans.findById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!Objects.equals(scan.getActorUserId(), actor.id())) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        if (scan.getStatus() != null && scan.getStatus().terminal()) {
            throw new BusinessException(409, "SCAN_ALREADY_FINISHED");
        }

        HostSecurityScanStatus before = scan.getStatus();
        scan.setStatus(status);
        scan.setActiveSessionId(null);
        scan.setActiveScheduleKey(null);
        scan.setFinishedAt(LocalDateTime.now());
        // H-1 has no script-coverage measurement; coverage stays NOT_STARTED rather than
        // claiming a full or partial script pass. Target states close the business run only.
        HostSecurityScanTargetState targetState = status == HostSecurityScanStatus.COMPLETED
                ? HostSecurityScanTargetState.COMPLETED : HostSecurityScanTargetState.CANCELLED;
        List<HostSecurityScanTarget> scanTargets = targets.findByScanId(scan.getId());
        if (scanTargets == null) scanTargets = List.of();
        scanTargets.forEach(target -> target.setState(targetState));
        targets.saveAll(scanTargets);
        scans.saveAndFlush(scan);
        audit.logSync(actor.id(), actor.username(), "SECURITY_SCAN_FINISH",
                "host_security_scan", String.valueOf(scan.getId()),
                "from=" + before + ";to=" + status + ";targets=" + targetState,
                clientIp, "success");
        return scan;
    }

    /**
     * A scan is bound to one chat session. Missing and foreign sessions share the same 404 so
     * callers cannot probe whether another account's session exists.
     */
    private void requireOwnedSession(String sessionId, Long actorUserId) {
        sessions.findById(sessionId)
                .filter(candidate -> Objects.equals(candidate.getUserId(), actorUserId))
                .orElseThrow(() -> new BusinessException(404, "SESSION_NOT_FOUND"));
    }

    private static HostSecurityScan replay(HostSecurityScan scan, String requestDigest) {
        if (!requestDigest.equals(scan.getRequestDigest())) {
            throw new BusinessException(409, "IDEMPOTENCY_CONFLICT");
        }
        return scan;
    }

    private static List<String> normalizeTargets(List<String> raw) {
        if (raw == null || raw.isEmpty()) throw new BusinessException(400, "targetAgentIds is required");
        var unique = new LinkedHashSet<String>();
        for (String value : raw) {
            String agentId = required(value, "targetAgentIds", 64);
            unique.add(agentId);
        }
        if (unique.isEmpty()) throw new BusinessException(400, "targetAgentIds is required");
        if (unique.size() > MAX_TARGETS) throw new BusinessException(400, "At most 50 targets are allowed");
        return List.copyOf(new TreeSet<>(unique));
    }

    private static String required(String value, String field, int max) {
        if (value == null || value.isBlank()) throw new BusinessException(400, field + " is required");
        String normalized = value.trim();
        if (normalized.length() > max) throw new BusinessException(400, field + " is too long");
        return normalized;
    }

    private static String optional(String value, String field, int max) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim();
        if (normalized.length() > max) throw new BusinessException(400, field + " is too long");
        return normalized;
    }

    private static String submissionDigest(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{16,128}")) {
            throw new BusinessException(400,
                    "A valid Idempotency-Key header is required (16-128 ASCII token characters)");
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
