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
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingCommand;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingDispositionRequest;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationEvent;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;

import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Objects;

/**
 * Server-owned finding writes. The AI tool may describe a finding, but actor, scan, frozen
 * host generation, evidence task identity and timestamps are checked/injected here.
 */
@Service
public class HostSecurityFindingService {
    private static final int MAX_EVIDENCE_SUMMARY = 16_000;

    private final HostSecurityScanRepository scans;
    private final HostSecurityScanTargetRepository targets;
    private final HostSecurityFindingRepository findings;
    private final HostSecurityObservationRepository observations;
    private final HostSecurityStateEventRepository stateEvents;
    private final HostSecurityEvidence scopedEvidence;
    private final HostIdentityService identities;
    private final LiteUserAccess users;
    private final SensitiveDataFilter sensitive;
    private final AuditLogService audit;
    private final ObjectMapper json;
    private ApplicationEventPublisher events;
    private HostSecurityEditHistory editHistory;

    @org.springframework.beans.factory.annotation.Autowired
    public void setEditHistory(HostSecurityEditHistory editHistory) {
        this.editHistory = editHistory;
    }

    public HostSecurityFindingService(HostSecurityScanRepository scans,
                                      HostSecurityScanTargetRepository targets,
                                      HostSecurityFindingRepository findings,
                                      HostSecurityObservationRepository observations,
                                      HostSecurityStateEventRepository stateEvents,
                                      HostSecurityEvidence scopedEvidence,
                                      HostIdentityService identities,
                                      LiteUserAccess users,
                                      SensitiveDataFilter sensitive,
                                      AuditLogService audit,
                                      ObjectMapper json) {
        this.scans = scans;
        this.targets = targets;
        this.findings = findings;
        this.observations = observations;
        this.stateEvents = stateEvents;
        this.scopedEvidence = scopedEvidence;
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

    // The scan lock does not serialize different scans on the same Agent. Under MySQL's
    // default repeatable read, a snapshot opened before the Agent lock can miss its winner.
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public HostSecurityFindingUpsertResult createOrUpdate(HostSecurityFindingCommand command) {
        validateCommand(command);
        HostSecurityScan scan = scans.lockById(command.scanId())
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (!java.util.Objects.equals(scan.getActorUserId(), command.actorUserId())) {
            throw new BusinessException(403, "SCAN_ACTOR_MISMATCH");
        }
        var actor = users.requireActive(command.actorUserId());
        HostSecurityScanTarget target = targets.findFrozenTarget(scan.getId(), command.agentId())
                .orElseThrow(() -> new BusinessException(404, "SCAN_TARGET_NOT_FOUND"));
        // Serialize finding upserts for this installation identity. The unique key remains the
        // final guard, but the lock keeps firstSeen/lastSeen and revision ordering deterministic.
        boolean active = scan.getStatus() == HostSecurityScanStatus.RUNNING && scan.getAiRunId() != null
                && scan.getAiSessionId() != null && Objects.equals(scan.getActiveSessionId(), scan.getAiSessionId());
        var identity = active ? identities.lock(target.getId().getAgentId()) : null;

        String fingerprint = command.findingKey() == null ? null : HostSecurityJson.sha256("v2\n" + command.findingKey());
        HostSecurityFinding finding = command.existingFindingId() == null
                ? findings.findByAgentIdAndGenerationAndFingerprint(command.agentId(), target.getId().getGeneration(), fingerprint)
                        .orElse(null)
                : findings.findById(command.existingFindingId())
                        .filter(row -> command.agentId().equals(row.getAgentId())
                                && target.getId().getGeneration().equals(row.getGeneration()))
                        .orElseThrow(() -> new BusinessException(404, "FINDING_NOT_FOUND"));
        if (finding != null) {
            var previous = committedObservation(finding, scan, evidenceTaskId(command), clean(command.jobId(), 64));
            if (previous.isPresent()) return new HostSecurityFindingUpsertResult(finding, previous.get().getId(), false, true);
        }
        if (!active) throw new BusinessException(409, "SCAN_NOT_RUNNING");
        if (!identity.active() || identity.generation() != target.getId().getGeneration()) {
            throw new BusinessException(409, "TARGET_GENERATION_CHANGED");
        }
        var binding = scopedEvidence.find(scan, targets.findByScanId(scan.getId()), target.getId(),
                        evidenceTaskId(command), clean(command.jobId(), 64))
                .orElseThrow(() -> new BusinessException(400, "EVIDENCE_NOT_SCOPED"));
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

            HostSecurityObservation observation = observation(command, scan, finding.getId(), evidence, now, 0L, binding);
            observations.save(observation);
            if (source(command) == HostSecurityObservationSource.AI) {
                recordEdit(scan, finding, command.actorUserId(), command.toolCallId(), null,
                        "Finding registered", null);
            }
            stateEvents.save(event(finding.getId(), null, HostSecurityDisposition.OPEN,
                    command.actorUserId(), source(command), "Finding registered", null));
            touchTarget(target, binding.taskId(), now);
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
        var beforeEdit = snapshot(finding);
        // Observation is appended before any finding state change; it records the revision it
        // observed. The finding's optimistic version later identifies whether that state won.
        HostSecurityObservation observation = observation(command, scan, finding.getId(), evidence, now, revision, binding);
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
        finding.setType(command.type());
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
            reopened = true;
            publishFinding(scan, finding, HostSecurityNotificationEvent.FINDING_REOPENED,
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
        if (source(command) == HostSecurityObservationSource.AI) {
            recordEdit(scan, finding, command.actorUserId(), command.toolCallId(), revision,
                    "Scan observation", beforeEdit);
        }
        touchTarget(target, binding.taskId(), now);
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

    private java.util.Optional<HostSecurityObservation> committedObservation(HostSecurityFinding finding,
            HostSecurityScan scan, String taskId, String jobId) {
        if (jobId != null) {
            return observations.findFirstByFindingIdAndScanIdAndSessionIdAndTaskIdAndSourceAndJobIdOrderByIdAsc(
                    finding.getId(), scan.getId(), scan.getAiSessionId(), taskId, HostSecurityObservationSource.AI, jobId);
        }
        var matches = observations.findTop2ByFindingIdAndScanIdAndSessionIdAndTaskIdAndSourceAndJobIdIsNotNullOrderByIdAsc(
                finding.getId(), scan.getId(), scan.getAiSessionId(), taskId, HostSecurityObservationSource.AI);
        return matches.size() == 1 ? java.util.Optional.of(matches.get(0)) : java.util.Optional.empty();
    }

    @Transactional
    public HostSecurityFinding reviseFromInvestigation(String sessionId, Long actorId, Long findingId,
            Long expectedVersion, String title, String description, String severityRationale, String reason) {
        return reviseFromInvestigation(sessionId, actorId, findingId, expectedVersion, title, description,
                severityRationale, null, null, null, null, null, reason, null);
    }

    @Transactional
    public HostSecurityFinding reviseFromInvestigation(String sessionId, Long actorId, Long findingId,
            Long expectedVersion, String title, String description, String severityRationale,
            HostSecuritySeverity severity, HostSecurityConfidence confidence, HostSecurityDisposition disposition,
            HostSecurityFindingType type, String attackScenario, String reason, String toolCallId) {
        var actor = users.requireActive(actorId);
        if (disposition != null) throw new BusinessException(400, "FINDING_DISPOSITION_REQUIRES_HUMAN_REVIEW");
        if (findingId == null || findingId <= 0 || expectedVersion == null || expectedVersion < 0
                || reason == null || reason.isBlank() || reason.length() > 1000
                || (title == null && description == null && severityRationale == null && severity == null
                && confidence == null && type == null && attackScenario == null)) {
            throw new BusinessException(400, "Invalid finding revision");
        }
        var scan = scans.findFirstByAiSessionIdOrderByIdDesc(sessionId)
                .filter(row -> java.util.Objects.equals(row.getActorUserId(), actorId))
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (scan.getStatus() == null || !scan.getStatus().terminal()
                || !observations.existsByScanIdAndFindingId(scan.getId(), findingId)) {
            throw new BusinessException(404, "FINDING_NOT_FOUND");
        }
        var finding = findings.findById(findingId)
                .orElseThrow(() -> new BusinessException(404, "FINDING_NOT_FOUND"));
        if (!expectedVersion.equals(finding.getVersion())) {
            throw new BusinessException(409, "FINDING_VERSION_CONFLICT");
        }
        if (title != null && (title.isBlank() || title.length() > 255)
                || description != null && description.length() > HostSecurityJson.MAX_TEXT_LENGTH
                || severityRationale != null && severityRationale.length() > HostSecurityJson.MAX_TEXT_LENGTH
                || attackScenario != null && attackScenario.length() > HostSecurityJson.MAX_TEXT_LENGTH) {
            throw new BusinessException(400, "Invalid finding revision text");
        }
        var beforeEdit = snapshot(finding);
        if (title != null) {
            finding.setTitle(sensitive.filter(title.trim()));
        }
        if (description != null) {
            finding.setDescription(sensitive.filter(description));
        }
        if (severityRationale != null) {
            finding.setSeverityRationale(sensitive.filter(severityRationale));
        }
        if (severity != null) finding.setSeverity(severity);
        if (confidence != null) finding.setConfidence(confidence);
        if (type != null) finding.setType(type);
        if (attackScenario != null) finding.setAttackScenario(sensitive.filter(attackScenario));
        if (beforeEdit.equals(snapshot(finding))) return finding;
        try {
            findings.saveAndFlush(finding);
        } catch (OptimisticLockingFailureException conflict) {
            throw new BusinessException(409, "FINDING_VERSION_CONFLICT");
        }
        recordEdit(scan, finding, actorId, toolCallId, expectedVersion, sensitive.filter(reason), beforeEdit);
        audit.logSync(actorId, actor.getUsername(), "SECURITY_FINDING_REVISED", "host_security_finding",
                findingId.toString(), "scan=" + scan.getId() + ";previousVersion=" + expectedVersion, null, "success");
        return finding;
    }

    @Transactional
    public HostSecurityScan saveInvestigationSummary(Long scanId, String sessionId, Long actorId,
            Long expectedVersion, String summary, String reason, String toolCallId) {
        return saveInvestigationSummary(scanId, sessionId, actorId, expectedVersion, summary, reason, toolCallId, false);
    }

    @Transactional
    public HostSecurityScan saveInvestigationSummary(Long scanId, String sessionId, Long actorId,
            Long expectedVersion, String summary, String reason, String toolCallId, boolean planning) {
        var actor = users.requireActive(actorId);
        if (summary == null || summary.isBlank() || summary.length() > 8000 || reason == null
                || reason.isBlank() || reason.length() > 1000) {
            throw new BusinessException(400, "Invalid investigation summary");
        }
        var scan = scans.lockById(scanId)
                .filter(row -> java.util.Objects.equals(row.getActorUserId(), actorId)
                        && sessionId.equals(row.getAiSessionId()))
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
        if (planning && (!sessionId.equals(scan.getActiveSessionId()) || scan.getStatus() == null
                || scan.getStatus().terminal() || !HostSecurityScanService.isPlanningOnly(scan, json))) {
            throw new BusinessException(409, "SCAN_NOT_ACTIVE");
        }
        if (expectedVersion != null && !expectedVersion.equals(scan.getVersion())
                || scan.getStatus() != null && scan.getStatus().terminal() && expectedVersion == null) {
            throw new BusinessException(409, "SCAN_VERSION_CONFLICT");
        }
        var newSummary = sensitive.filter(summary.trim());
        if (java.util.Objects.equals(scan.getAiSummary(), newSummary)) return scan;
        var before = json.createObjectNode().put("aiSummary", scan.getAiSummary());
        Long previousVersion = scan.getVersion();
        scan.setAiSummary(newSummary);
        scans.saveAndFlush(scan);
        if (editHistory != null) {
            editHistory.append(scanId, null, actorId, sessionId, clean(toolCallId, 128), "SUMMARY",
                    previousVersion, scan.getVersion(), sensitive.filter(reason), before,
                    json.createObjectNode().put("aiSummary", newSummary));
        }
        audit.logSync(actorId, actor.getUsername(), "SECURITY_SCAN_SUMMARY_EDITED", "host_security_scan",
                scanId.toString(), "previousVersion=" + previousVersion, null, "success");
        return scan;
    }

    private void recordEdit(HostSecurityScan scan, HostSecurityFinding finding, Long actorId,
            String toolCallId, Long previousVersion, String reason, com.fasterxml.jackson.databind.JsonNode before) {
        var after = snapshot(finding);
        if (editHistory != null && !after.equals(before)) {
            editHistory.append(scan.getId(), finding.getId(), actorId, scan.getAiSessionId(), clean(toolCallId, 128),
                    "FINDING", previousVersion, finding.getVersion(), reason, before, after);
        }
    }

    private com.fasterxml.jackson.databind.JsonNode snapshot(HostSecurityFinding finding) {
        var value = json.createObjectNode();
        value.put("title", sensitive.filter(finding.getTitle()));
        value.put("description", sensitive.filter(finding.getDescription()));
        value.put("attackScenario", sensitive.filter(finding.getAttackScenario()));
        value.put("severityRationale", sensitive.filter(finding.getSeverityRationale()));
        value.put("assetKey", sensitive.filter(finding.getAssetKey()));
        value.put("location", sensitive.filter(finding.getLocation()));
        value.put("verification", sensitive.filter(finding.getVerificationJson()));
        value.put("remediation", sensitive.filter(finding.getRemediationJson()));
        value.put("references", sensitive.filter(finding.getReferencesJson()));
        value.put("severity", java.util.Objects.toString(finding.getSeverity(), null));
        value.put("type", java.util.Objects.toString(finding.getType(), null));
        value.put("confidence", java.util.Objects.toString(finding.getConfidence(), null));
        value.put("disposition", java.util.Objects.toString(finding.getDisposition(), null));
        value.put("resolvedAt", java.util.Objects.toString(finding.getResolvedAt(), null));
        value.put("acceptedUntil", java.util.Objects.toString(finding.getAcceptedUntil(), null));
        return value;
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
        if (evidenceTaskId == null || evidenceTaskId.length() > 64) {
            throw new BusinessException(400, "EVIDENCE_TASK_REQUIRED");
        }
        if (command.jobId() != null && (command.jobId().isBlank() || command.jobId().length() > 64)) {
            throw new BusinessException(400, "Invalid jobId");
        }
        if ((command.existingFindingId() == null) == (command.findingKey() == null)
                || command.existingFindingId() != null && command.existingFindingId() <= 0
                || command.findingKey() != null && !command.findingKey().matches("[a-z0-9][a-z0-9._:/-]{1,190}")) {
            throw new BusinessException(400, "Supply exactly one valid findingKey or findingId");
        }
        if (command.evidenceSummary() == null || command.evidenceSummary().isBlank()) {
            throw new BusinessException(400, "evidenceSummary is required");
        }
        if (command.resultCode() != null || source(command) != HostSecurityObservationSource.AI) {
            throw new BusinessException(400, "Only AI observations of scoped investigation jobs are accepted");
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

    private HostSecurityObservation observation(HostSecurityFindingCommand command, HostSecurityScan scan,
                                                Long findingId, String evidence,
                                                LocalDateTime now, long revision,
                                                HostSecurityEvidence.Evidence binding) {
        HostSecurityObservation observation = new HostSecurityObservation();
        observation.setFindingId(findingId);
        observation.setScanId(scan.getId());
        observation.setSource(source(command));
        observation.setTaskId(binding.taskId());
        observation.setJobId(binding.jobId());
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
