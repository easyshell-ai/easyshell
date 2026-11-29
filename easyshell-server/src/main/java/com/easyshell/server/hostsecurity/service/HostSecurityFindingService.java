package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingCommand;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingDispositionRequest;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationEvent;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Locale;

/**
 * Server-owned finding writes. The AI tool may describe a finding, but actor, scan, frozen
 * host generation, evidence task identity and timestamps are checked/injected here.
 */
@Service
public class HostSecurityFindingService {
    private static final int MAX_EVIDENCE_SUMMARY = 16_000;

    private final HostSecurityScanRepository scans;
    private final HostSecurityScanService scanLifecycle;
    private final HostSecurityScanTargetRepository targets;
    private final HostSecurityFindingRepository findings;
    private final HostSecurityObservationRepository observations;
    private final HostSecurityStateEventRepository stateEvents;
    private final TaskTargetSnapshotRepository taskSnapshots;
    private final JobRepository jobs;
    private final HostIdentityService identities;
    private final LiteUserAccess users;
    private final SensitiveDataFilter sensitive;
    private final AuditLogService audit;
    private final ObjectMapper json;
    private ApplicationEventPublisher events;

    public HostSecurityFindingService(HostSecurityScanRepository scans,
                                      HostSecurityScanService scanLifecycle,
                                      HostSecurityScanTargetRepository targets,
                                      HostSecurityFindingRepository findings,
                                      HostSecurityObservationRepository observations,
                                      HostSecurityStateEventRepository stateEvents,
                                      TaskTargetSnapshotRepository taskSnapshots,
                                      JobRepository jobs,
                                      HostIdentityService identities,
                                      LiteUserAccess users,
                                      SensitiveDataFilter sensitive,
                                      AuditLogService audit,
                                      ObjectMapper json) {
        this.scans = scans;
        this.scanLifecycle = scanLifecycle;
        this.targets = targets;
        this.findings = findings;
        this.observations = observations;
        this.stateEvents = stateEvents;
        this.taskSnapshots = taskSnapshots;
        this.jobs = jobs;
        this.identities = identities;
        this.users = users;
        this.sensitive = sensitive;
        this.audit = audit;
        this.json = json;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEvents(ApplicationEventPublisher events) {
        this.events = events;
    }

    @Transactional
    public HostSecurityFindingUpsertResult createOrUpdate(HostSecurityFindingCommand command) {
        validateCommand(command);
        HostSecurityScan scan = scans.findById(command.scanId())
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!java.util.Objects.equals(scan.getActorUserId(), command.actorUserId())) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        var actor = users.requireActive(command.actorUserId());
        HostSecurityScanTarget target = targets.findFrozenTarget(scan.getId(), command.agentId())
                .orElseThrow(() -> new BusinessException(404, "SCAN_TARGET_NOT_FOUND"));
        validateEvidence(command, target);
        // The first accepted write starts the investigation; a failed write rolls this back.
        scanLifecycle.markRunning(scan, command.actorUserId(), null);

        // Serialize finding upserts for this installation identity. The unique key remains the
        // final guard, but the lock keeps firstSeen/lastSeen and revision ordering deterministic.
        identities.lock(target.getId().getAgentId());

        String fingerprint = fingerprint(command, target);
        HostSecurityFinding finding = findings
                .findByAgentIdAndGenerationAndFingerprint(command.agentId(), target.getId().getGeneration(), fingerprint)
                .orElse(null);
        LocalDateTime now = LocalDateTime.now();
        String evidence = boundedEvidence(command.evidenceSummary());

        if (finding == null) {
            finding = new HostSecurityFinding();
            finding.setFingerprint(fingerprint);
            finding.setAgentId(command.agentId());
            finding.setGeneration(target.getId().getGeneration());
            finding.setAssetKey(clean(command.assetKey(), 191));
            finding.setLocation(clean(command.location(), 512));
            finding.setSeverity(command.severity());
            finding.setType(command.type());
            finding.setConfidence(command.confidence() == null ? HostSecurityConfidence.NEEDS_REVIEW : command.confidence());
            finding.setDisposition(HostSecurityDisposition.OPEN);
            finding.setTitle(command.title().trim());
            finding.setDescription(clean(command.description(), HostSecurityJson.MAX_TEXT_LENGTH));
            finding.setAttackScenario(clean(command.attackScenario(), HostSecurityJson.MAX_TEXT_LENGTH));
            finding.setSeverityRationale(clean(command.severityRationale(), HostSecurityJson.MAX_TEXT_LENGTH));
            finding.setVerificationJson(HostSecurityJson.toJson(json, command.verification()));
            finding.setRemediationJson(HostSecurityJson.toJson(json, command.remediation()));
            finding.setReferencesJson(HostSecurityJson.toJson(json, command.references()));
            finding.setFirstSeenAt(now);
            finding.setLastSeenAt(now);
            finding.setCreatedBy(command.actorUserId());
            findings.saveAndFlush(finding);

            HostSecurityObservation observation = observation(command, scan, finding.getId(), evidence, now, 0L);
            observations.save(observation);
            stateEvents.save(event(finding.getId(), null, HostSecurityDisposition.OPEN,
                    command.actorUserId(), source(command), "Finding registered", null));
            touchTarget(target, command.evidenceTaskId(), now);
            audit.logSync(command.actorUserId(), actor.getUsername(), "SECURITY_FINDING_CREATED",
                    "host_security_finding", String.valueOf(finding.getId()),
                    "scan=" + scan.getId() + ";severity=" + finding.getSeverity()
                            + ";type=" + finding.getType(), null, "success");
            publishFinding(scan, finding, HostSecurityNotificationEvent.FINDING_NEW,
                    "finding:" + finding.getId() + ":new",
                    "finding:" + finding.getId() + ":new",
                    "新增风险 " + finding.getSeverity() + ": " + finding.getTitle(),
                    command.actorUserId());
            return new HostSecurityFindingUpsertResult(finding, observation.getId(), true);
        }

        long revision = finding.getVersion() == null ? 0L : finding.getVersion();
        // Observation is appended before any finding state change; it records the revision it
        // observed. The finding's optimistic version later identifies whether that state won.
        HostSecurityObservation observation = observation(command, scan, finding.getId(), evidence, now, revision);
        observations.save(observation);

        finding.setTitle(command.title().trim());
        finding.setDescription(clean(command.description(), HostSecurityJson.MAX_TEXT_LENGTH));
        finding.setAttackScenario(clean(command.attackScenario(), HostSecurityJson.MAX_TEXT_LENGTH));
        if (command.severityRationale() != null && !command.severityRationale().isBlank()) {
            finding.setSeverityRationale(clean(command.severityRationale(), HostSecurityJson.MAX_TEXT_LENGTH));
        }
        finding.setVerificationJson(HostSecurityJson.toJson(json, command.verification()));
        finding.setRemediationJson(HostSecurityJson.toJson(json, command.remediation()));
        finding.setReferencesJson(HostSecurityJson.toJson(json, command.references()));
        finding.setSeverity(command.severity());
        finding.setConfidence(command.confidence() == null ? HostSecurityConfidence.NEEDS_REVIEW : command.confidence());
        finding.setLastSeenAt(now);
        HostSecurityDisposition before = finding.getDisposition();
        boolean reopened = false;
        if (before == HostSecurityDisposition.RESOLVED || before == HostSecurityDisposition.FALSE_POSITIVE) {
            finding.setDisposition(HostSecurityDisposition.REOPENED);
            finding.setResolvedAt(null);
            finding.setAcceptedUntil(null);
            stateEvents.save(event(finding.getId(), before,
                    HostSecurityDisposition.REOPENED, command.actorUserId(), source(command),
                    "Re-observed by scan", revision));
            reopened = true;            publishFinding(scan, finding, HostSecurityNotificationEvent.FINDING_REOPENED,
                    "finding:" + finding.getId() + ":reopened:" + revision,
                    "finding:" + finding.getId() + ":reopened:" + revision,
                    "风险复发 " + finding.getSeverity() + ": " + finding.getTitle(),
                    command.actorUserId());
        }
        try {
            findings.saveAndFlush(finding);
        } catch (OptimisticLockingFailureException conflict) {
            throw new BusinessException(409, "FINDING_VERSION_CONFLICT");
        }
        touchTarget(target, command.evidenceTaskId(), now);
        audit.logSync(command.actorUserId(), actor.getUsername(), "SECURITY_FINDING_OBSERVED",
                "host_security_finding", String.valueOf(finding.getId()),
                "scan=" + scan.getId() + ";severity=" + finding.getSeverity()
                        + ";disposition=" + finding.getDisposition(), null, "success");
        if (!reopened) {
            // Repeated observation keeps the stable new-event identity: the notification table's
            // (dedupe_key, channel) key makes replay a no-op instead of a new alert.
            publishFinding(scan, finding, HostSecurityNotificationEvent.FINDING_NEW,
                    "finding:" + finding.getId() + ":new",
                    "finding:" + finding.getId() + ":new",
                    "风险观察 " + finding.getSeverity() + ": " + finding.getTitle(),
                    command.actorUserId());
        }
        return new HostSecurityFindingUpsertResult(finding, observation.getId(), false);
    }

    @Transactional
    public HostSecurityFinding dispose(Long findingId, HostSecurityFindingDispositionRequest request,
                                       ActiveUser actor, String clientIp) {
        if (actor == null || actor.id() == null || actor.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        var user = users.requireActive(actor.id());
        if (request == null) throw new BusinessException(400, "Disposition request is required");
        if (request.getDisposition() == null || request.getDisposition().isBlank()) {
            throw new BusinessException(400, "disposition is required");
        }
        HostSecurityDisposition next;
        try {
            next = HostSecurityDisposition.valueOf(request.getDisposition().trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException invalid) {
            throw new BusinessException(400, "Unsupported disposition");
        }
        String reason = request.getReason() == null ? "" : request.getReason().trim();
        if (reason.isEmpty()) throw new BusinessException(400, "reason is required");
        if (reason.length() > 2000) throw new BusinessException(400, "reason is too long");
        if (request.getExpectedVersion() == null || request.getExpectedVersion() < 0) {
            throw new BusinessException(400, "expectedVersion is required");
        }
        HostSecurityFinding finding = findings.findById(findingId)
                .orElseThrow(() -> new BusinessException(404, "FINDING_NOT_FOUND"));
        long current = finding.getVersion() == null ? 0L : finding.getVersion();
        if (current != request.getExpectedVersion()) {
            throw new BusinessException(409, "FINDING_VERSION_CONFLICT");
        }
        if (finding.getDisposition() == next) {
            throw new BusinessException(400, "DISPOSITION_UNCHANGED");
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime acceptedUntil = request.getAcceptedUntil();
        if (next == HostSecurityDisposition.ACCEPTED) {
            if (acceptedUntil != null && !acceptedUntil.isAfter(now)) {
                throw new BusinessException(400, "acceptedUntil must be in the future");
            }
        } else if (acceptedUntil != null) {
            throw new BusinessException(400, "acceptedUntil is only valid for ACCEPTED");
        }

        HostSecurityDisposition before = finding.getDisposition();
        finding.setDisposition(next);
        finding.setAcceptedUntil(next == HostSecurityDisposition.ACCEPTED ? acceptedUntil : null);
        finding.setResolvedAt(next == HostSecurityDisposition.RESOLVED || next == HostSecurityDisposition.FALSE_POSITIVE
                ? now : null);
        try {
            findings.saveAndFlush(finding);
        } catch (OptimisticLockingFailureException conflict) {
            throw new BusinessException(409, "FINDING_VERSION_CONFLICT");
        }
        stateEvents.save(event(finding.getId(), before, next, actor.id(),
                HostSecurityObservationSource.USER, reason, request.getExpectedVersion()));
        audit.logSync(actor.id(), user.getUsername(), "SECURITY_FINDING_DISPOSITION",
                "host_security_finding", String.valueOf(finding.getId()),
                "from=" + before + ";to=" + next + ";acceptedUntil=" + finding.getAcceptedUntil(),
                clientIp, "success");
        // A user re-opening a finding or asking for review is a routable security event.
        // Resolve the latest scan through the observation history, never from client input.
        if (next == HostSecurityDisposition.REOPENED || next == HostSecurityDisposition.NEEDS_REVIEW) {
            Long scanId = observations.findTopByFindingIdAndScanIdIsNotNullOrderByIdDesc(finding.getId())
                    .map(HostSecurityObservation::getScanId).orElse(null);
            if (scanId != null) {
                scans.findById(scanId).ifPresent(scan -> {
                    String eventType = next == HostSecurityDisposition.REOPENED
                            ? HostSecurityNotificationEvent.FINDING_REOPENED
                            : HostSecurityNotificationEvent.NEEDS_REVIEW;
                    String key = "finding:" + finding.getId() + ":disposition:"
                            + next.name().toLowerCase(Locale.ROOT) + ":" + finding.getVersion();
                    publishFinding(scan, finding, eventType, key, key,
                            "风险处置 " + next + ": " + finding.getTitle(), actor.id());
                });
            }
        }
        return finding;
    }

    private void validateCommand(HostSecurityFindingCommand command) {
        if (command == null) throw new BusinessException(400, "Finding command is required");
        if (command.actorUserId() == null || command.actorUserId() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        if (command.scanId() == null || command.scanId() <= 0) throw new BusinessException(400, "scanId is required");
        if (command.agentId() == null || command.agentId().isBlank() || command.agentId().length() > 64) {
            throw new BusinessException(400, "agentId is required");
        }
        if (command.title() == null || command.title().isBlank() || command.title().trim().length() > 255) {
            throw new BusinessException(400, "title is required and must be at most 255 characters");
        }
        if (command.severity() == null) throw new BusinessException(400, "severity is required");
        if (command.type() == null) throw new BusinessException(400, "type is required");
        String evidenceTaskId = evidenceTaskId(command);
        if (evidenceTaskId != null && evidenceTaskId.length() > 64) {
            throw new BusinessException(400, "evidenceTaskId is too long");
        }
        if (command.jobId() != null && command.jobId().length() > 64) {
            throw new BusinessException(400, "jobId is too long");
        }
        if (command.evidenceSummary() == null || command.evidenceSummary().isBlank()) {
            throw new BusinessException(400, "evidenceSummary is required");
        }
        if (command.resultCode() != null && (command.resultCode() < 0 || command.resultCode() > 2)) {
            throw new BusinessException(400, "resultCode must be 0, 1 or 2");
        }
        if (command.description() != null && command.description().length() > HostSecurityJson.MAX_TEXT_LENGTH) {
            throw new BusinessException(400, "description is too long");
        }
        if (command.attackScenario() != null && command.attackScenario().length() > HostSecurityJson.MAX_TEXT_LENGTH) {
            throw new BusinessException(400, "attackScenario is too long");
        }
        if (command.severityRationale() != null && command.severityRationale().length() > HostSecurityJson.MAX_TEXT_LENGTH) {
            throw new BusinessException(400, "severityRationale is too long");
        }
    }

    private void validateEvidence(HostSecurityFindingCommand command, HostSecurityScanTarget target) {
        String evidenceTaskId = evidenceTaskId(command);
        // Informational findings may have no Shell evidence at all. In that case there is no
        // task target to validate and no job may be attached implicitly.
        if (evidenceTaskId == null) return;
        TaskTargetSnapshot snapshot = taskSnapshots.findComplete(evidenceTaskId)
                .orElseThrow(() -> new BusinessException(400, "EVIDENCE_TASK_NOT_ELIGIBLE"));
        boolean targetMatches = snapshot.targets().stream().anyMatch(candidate ->
                target.getId().getAgentId().equals(candidate.agentId())
                        && target.getId().getGeneration() == candidate.generation());
        if (!targetMatches) {
            throw new BusinessException(400, "EVIDENCE_TARGET_MISMATCH");
        }
        if (command.jobId() != null && !command.jobId().isBlank()) {
            // Job ids are optional enrichment. Models sometimes echo an agent id here; the
            // authoritative binding is evidenceTaskId + frozen target generation. Keep a
            // referenced job only when it really belongs to that task and target.
            var job = jobs.findById(command.jobId()).orElse(null);
            if (job != null && (!evidenceTaskId.equals(job.getTaskId())
                    || !target.getId().getAgentId().equals(job.getAgentId())
                    || job.getTargetGeneration() == null
                    || !job.getTargetGeneration().equals(target.getId().getGeneration()))) {
                throw new BusinessException(400, "EVIDENCE_JOB_MISMATCH");
            }
        }
    }

    private static String fingerprint(HostSecurityFindingCommand command, HostSecurityScanTarget target) {
        String basis = "v1\n"
                + target.getId().getAgentId() + "\n"
                + target.getId().getGeneration() + "\n"
                + command.type() + "\n"
                + HostSecurityJson.normalize(command.assetKey()) + "\n"
                + HostSecurityJson.normalize(command.location()) + "\n"
                + HostSecurityJson.normalize(command.title());
        return HostSecurityJson.sha256(basis);
    }

    private HostSecurityObservation observation(HostSecurityFindingCommand command, HostSecurityScan scan,
                                                Long findingId, String evidence,
                                                LocalDateTime now, long revision) {
        String evidenceTaskId = evidenceTaskId(command);
        HostSecurityObservation observation = new HostSecurityObservation();
        observation.setFindingId(findingId);
        observation.setScanId(scan.getId());
        observation.setSource(source(command));
        observation.setTaskId(evidenceTaskId);
        observation.setJobId(evidenceTaskId == null || command.jobId() == null || command.jobId().isBlank()
                || jobs.findById(command.jobId()).isEmpty() ? null : command.jobId());
        observation.setSessionId(scan.getAiSessionId());
        observation.setToolCallId(clean(command.toolCallId(), 128));
        observation.setEvidenceSummary(evidence);
        observation.setObservedAt(now);
        observation.setReceivedAt(now);
        observation.setLate(scan.getStatus() != null && scan.getStatus().terminal());
        observation.setFindingRevision(revision);
        observation.setResultCode(command.resultCode());
        return observation;
    }

    private String boundedEvidence(String evidence) {
        String filtered = sensitive.filter(evidence);
        if (filtered == null || filtered.isBlank()) filtered = "";
        return filtered.length() > MAX_EVIDENCE_SUMMARY
                ? filtered.substring(0, MAX_EVIDENCE_SUMMARY) : filtered;
    }

    private static HostSecurityStateEvent event(Long findingId, HostSecurityDisposition from,
                                                HostSecurityDisposition to, Long actor,
                                                HostSecurityObservationSource source,
                                                String reason, Long expectedVersion) {
        HostSecurityStateEvent event = new HostSecurityStateEvent();
        event.setFindingId(findingId);
        event.setFromDisposition(from);
        event.setToDisposition(to);
        event.setActorUserId(actor);
        event.setSource(source);
        event.setReason(reason);
        event.setExpectedVersion(expectedVersion);
        return event;
    }

    private static HostSecurityObservationSource source(HostSecurityFindingCommand command) {
        return command.source() == null ? HostSecurityObservationSource.AI : command.source();
    }

    private void touchTarget(HostSecurityScanTarget target, String taskId, LocalDateTime seenAt) {
        if (taskId != null && !taskId.isBlank()) target.setLastTaskId(taskId);
        target.setLastSeenAt(seenAt);
        targets.save(target);
    }

    private void publishFinding(HostSecurityScan scan, HostSecurityFinding finding,
                                String eventType, String eventId, String dedupeKey,
                                String summary, Long actorUserId) {
        if (events == null) return;
        events.publishEvent(HostSecurityNotificationEvent.finding(eventId, dedupeKey,
                scan.getId(), finding.getId(), finding.getSeverity(), eventType,
                summary + " (主机 " + finding.getAgentId() + ")", actorUserId));
    }

    private static String evidenceTaskId(HostSecurityFindingCommand command) {
        if (command.evidenceTaskId() == null || command.evidenceTaskId().isBlank()) return null;
        return command.evidenceTaskId().trim();
    }

    private static String clean(String value, int max) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }
}
