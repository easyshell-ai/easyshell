package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScriptAttempt;
import com.easyshell.server.hostsecurity.entity.HostSecurityScriptVersion;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptApplyState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptExecutionState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationEvent;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScriptAttemptRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScriptVersionRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Consumes only the H-2A structured result payload (job.result_payload), never output text or
 * OS exit codes as a business result. The finding revision prepared by the attempt is the
 * expected version for every automatic disposition change.
 */
@Slf4j
@Service
public class HostSecurityScriptResultService {
    private static final int MAX_SUMMARY = 4000;
    private static final Map<Integer, String> RESULTS = Map.of(
            0, "ISSUE_PRESENT",
            1, "ISSUE_NOT_FOUND",
            2, "INCONCLUSIVE");
    private static final ObjectMapper PAYLOAD_JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final HostSecurityFindingRepository findings;
    private final HostSecurityScriptVersionRepository versions;
    private final HostSecurityScriptAttemptRepository attempts;
    private final HostSecurityObservationRepository observations;
    private final HostSecurityStateEventRepository stateEvents;
    private final JdbcTemplate jdbc;
    private final DispatchConfirmationRepository confirmations;
    private final SensitiveDataFilter sensitive;
    private final AuditLogService audit;
    private final TransactionTemplate transactions;
    private ApplicationEventPublisher events;

    public HostSecurityScriptResultService(HostSecurityFindingRepository findings,
                                           HostSecurityScriptVersionRepository versions,
                                           HostSecurityScriptAttemptRepository attempts,
                                           HostSecurityObservationRepository observations,
                                           HostSecurityStateEventRepository stateEvents,
                                           JdbcTemplate jdbc,
                                           DispatchConfirmationRepository confirmations,
                                           SensitiveDataFilter sensitive,
                                           AuditLogService audit,
                                           PlatformTransactionManager transactionManager) {
        this.findings = findings;
        this.versions = versions;
        this.attempts = attempts;
        this.observations = observations;
        this.stateEvents = stateEvents;
        this.jdbc = jdbc;
        this.confirmations = confirmations;
        this.sensitive = sensitive;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEvents(ApplicationEventPublisher events) {
        this.events = events;
    }

    /** Bounded polling keeps looking only at not-yet-final attempts; UNKNOWN is terminal. */
    @Scheduled(fixedDelayString = "${easyshell.host-security.script-poll-interval-ms:10000}")
    public void poll() {
        List<HostSecurityScriptAttempt> candidates = attempts.findTop50ByExecutionStateInOrderByIdAsc(
                List.of(HostSecurityScriptExecutionState.PREPARED,
                        HostSecurityScriptExecutionState.DISPATCHED));
        for (HostSecurityScriptAttempt candidate : candidates) processSafely(candidate.getId());
        // If H-2A later reconciled an UNKNOWN send to a terminal result, consume that one
        // authoritative payload. UNKNOWN itself is never resent and never becomes FAILED.
        for (HostSecurityScriptAttempt late : attempts.findLateResultReady(
                HostSecurityScriptExecutionState.UNKNOWN, HostSecurityScriptApplyState.PENDING)) {
            processSafely(late.getId());
        }
    }

    private void processSafely(Long attemptId) {
        try {
            transactions.executeWithoutResult(status -> process(attemptId));
        } catch (RuntimeException failure) {
            log.warn("Security script attempt {} was not applied in this poll: {}",
                    attemptId, failure.getMessage());
        }
    }

    @Transactional
    public void process(Long attemptId) {
        // Lock order is finding -> attempt, matching execute(), so polling can never invert
        // the lock order against a concurrent execute request.
        HostSecurityScriptAttempt hint = attempts.findById(attemptId).orElse(null);
        if (hint == null) return;
        HostSecurityFinding finding = findings.lockById(hint.getFindingId()).orElse(null);
        HostSecurityScriptAttempt attempt = attempts.lockById(attemptId).orElse(null);
        if (attempt == null) return;
        if (finding == null) {
            if (terminal(attempt.getExecutionState())) return;
            attempt.setExecutionState(HostSecurityScriptExecutionState.FAILED);
            attempt.setApplyState(HostSecurityScriptApplyState.REJECTED);
            attempt.setResultSummary("Finding no longer exists");
            attempt.setAppliedAt(LocalDateTime.now());
            attempts.save(attempt);
            return;
        }
        if (attempt.getExecutionState() == HostSecurityScriptExecutionState.UNKNOWN) {
            if (attempt.getApplyState() != HostSecurityScriptApplyState.PENDING) return;
            ScriptJob job = job(attempt);
            if (job == null || job.status() != 2 || job.payload() == null || job.payload().isBlank()) return;
            processDispatched(attempt, finding, job);
            return;
        }
        if (terminal(attempt.getExecutionState())) return;
        if (attempt.getExecutionState() == HostSecurityScriptExecutionState.PREPARED
                && !resolvePrepared(attempt)) return;
        if (attempt.getExecutionState() != HostSecurityScriptExecutionState.DISPATCHED) return;
        processDispatched(attempt, finding, job(attempt));
    }

    /**
     * A pending confirmation is never bypassed. Rejected/expired confirmations become a
     * terminal FAILED/REJECTED attempt; approved ones only expose the existing dispatched task.
     */
    private boolean resolvePrepared(HostSecurityScriptAttempt attempt) {
        if (attempt.getConfirmationId() == null && attempt.getTaskId() != null) {
            confirmations.findByPendingTaskId(attempt.getTaskId())
                    .ifPresent(confirmation -> attempt.setConfirmationId(confirmation.getId()));
        }
        if (attempt.getConfirmationId() != null) {
            DispatchConfirmation confirmation = confirmations.findById(attempt.getConfirmationId()).orElse(null);
            if (confirmation == null || !Objects.equals(attempt.getTaskId(), confirmation.getPendingTaskId())) {
                fail(attempt, "Confirmation evidence is missing");
                return true;
            }
            LocalDateTime now = LocalDateTime.now();
            if ("pending".equals(confirmation.getStatus())) {
                if (confirmation.getExpiresAt() != null && confirmation.getExpiresAt().isAfter(now)) return false;
                fail(attempt, "Confirmation expired before execution");
                return true;
            }
            if ("rejected".equals(confirmation.getStatus()) || "expired".equals(confirmation.getStatus())) {
                fail(attempt, "Confirmation " + confirmation.getStatus());
                return true;
            }
            if (!"approved".equals(confirmation.getStatus()) || confirmation.getDispatchedTaskId() == null
                    || confirmation.getConsumedAt() == null) {
                return false;
            }
            attempt.setTaskId(confirmation.getDispatchedTaskId());
            attempt.setExecutionState(HostSecurityScriptExecutionState.DISPATCHED);
            attempts.save(attempt);
            return true;
        }
        if (attempt.getTaskId() == null) return false;
        captureJob(attempt);
        return attempt.getExecutionState() == HostSecurityScriptExecutionState.DISPATCHED;
    }

    private void processDispatched(HostSecurityScriptAttempt attempt, HostSecurityFinding finding, ScriptJob job) {
        if (job == null) return;
        HostSecurityScriptVersion version = versions.findById(attempt.getScriptVersionId()).orElse(null);
        String conflict = conflict(attempt, finding, version, job);
        if (conflict != null) {
            if (attempt.getExecutionState() != HostSecurityScriptExecutionState.UNKNOWN) {
                attempt.setExecutionState(HostSecurityScriptExecutionState.FAILED);
            }
            attempt.setApplyState(HostSecurityScriptApplyState.CONFLICT);
            attempt.setResultSummary("CONFLICT: " + conflict);
            attempt.setReceivedAt(LocalDateTime.now());
            attempt.setAppliedAt(LocalDateTime.now());
            attempts.save(attempt);
            return;
        }
        attempt.setJobId(job.id());
        int status = job.status();
        if (status == 0 || status == 1) return;
        if (status == 6) {
            // UNKNOWN means the remote side may have executed. It is terminal, never retried
            // and never reinterpreted as a trusted business result.
            attempt.setExecutionState(HostSecurityScriptExecutionState.UNKNOWN);
            attempt.setResultSummary("Execution outcome unknown; not retried");
            attempt.setReceivedAt(LocalDateTime.now());
            attempt.setApplyState(HostSecurityScriptApplyState.PENDING);
            attempts.save(attempt);
            return;
        }
        if (status == 5) {
            fail(attempt, "execution cancelled");
            return;
        }
        ParsedResult parsed = parse(job.payload());
        if (status == 3 || status == 4) {
            attempt.setExecutionState(HostSecurityScriptExecutionState.FAILED);
            if (parsed != null) {
                // Non-zero/timeout cannot justify resolution, but the observed payload remains
                // useful history and is explicitly marked INCONCLUSIVE.
                appendInconclusive(attempt, finding, parsed, status == 4 ? "execution timed out"
                        : "script exited non-zero");
            } else {
                attempt.setResultSummary(status == 4
                        ? "INCONCLUSIVE: execution timed out" : "INCONCLUSIVE: script exited non-zero");
                attempt.setApplyState(HostSecurityScriptApplyState.REJECTED);
                attempt.setAppliedAt(LocalDateTime.now());
            }
            attempts.save(attempt);
            return;
        }
        if (status != 2) return;

        attempt.setExecutionState(HostSecurityScriptExecutionState.COMPLETED);
        attempt.setReceivedAt(LocalDateTime.now());
        if (parsed == null) {
            appendInconclusive(attempt, finding, null, "missing or invalid security result payload");
            attempts.save(attempt);
            return;
        }
        applyParsed(attempt, finding, version, job, parsed);
        attempts.save(attempt);
    }

    private void applyParsed(HostSecurityScriptAttempt attempt, HostSecurityFinding finding,
                             HostSecurityScriptVersion version, ScriptJob job, ParsedResult parsed) {
        attempt.setResultCode(parsed.code);
        long revision = finding.getVersion() == null ? 0L : finding.getVersion();
        if (revision != attempt.getFindingRevision()) {
            appendObservation(attempt, finding, parsed.code, parsed.summary, true);
            finish(attempt, parsed, HostSecurityScriptApplyState.LATE,
                    "LATE: " + parsed.summary + " (finding revision changed)");
            return;
        }

        // A valid payload is still evidence even when the output receipt cannot support a decision.
        if (parsed.code != 2 && !job.complete()) {
            appendInconclusive(attempt, finding, parsed, "successful complete execution not established");
            return;
        }
        if (parsed.code == 0) {
            appendObservation(attempt, finding, 0, parsed.summary, false);
            HostSecurityDisposition before = finding.getDisposition();
            String reason = switch (before) {
                case ACCEPTED -> {
                    // A valid "still present" result is a material condition change for an
                    // accepted risk: keep the decision history but require a human review.
                    transition(finding, HostSecurityDisposition.NEEDS_REVIEW, attempt,
                            "Verification still finds the issue; accepted risk needs review");
                    yield "Verification still finds the issue";
                }
                case RESOLVED, FALSE_POSITIVE -> {
                    transition(finding, HostSecurityDisposition.REOPENED, attempt,
                            "Verification finds the issue again");
                    yield "Verification finds the issue again";
                }
                default -> "Verification still finds the issue";
            };
            finish(attempt, parsed, HostSecurityScriptApplyState.APPLIED, reason);
            return;
        }
        if (parsed.code == 1) {
            appendObservation(attempt, finding, 1, parsed.summary, false);
            if (version.getKind() != HostSecurityScriptKind.VERIFY) {
                // Remediation success only means the operation completed; it does not prove
                // the issue is gone. A later verification script or the user decides.
                finish(attempt, parsed, HostSecurityScriptApplyState.APPLIED,
                        "REMEDIATE completed; verification required");
                return;
            }
            // Coverage is declared by the script author. Execution approval does not attest
            // that this pinned version is sufficient to support any disposition decision.
            finish(attempt, parsed, HostSecurityScriptApplyState.APPLIED,
                    "Verification did not find the issue; review the evidence and disposition manually");
            return;
        }
        appendObservation(attempt, finding, 2, parsed.summary, false);
        finish(attempt, parsed, HostSecurityScriptApplyState.APPLIED,
                "INCONCLUSIVE: " + parsed.summary);
    }

    private void appendInconclusive(HostSecurityScriptAttempt attempt, HostSecurityFinding finding,
                                    ParsedResult parsed, String reason) {
        String summary = inconclusive(parsed == null ? "no trusted result" : parsed.summary, reason);
        appendObservation(attempt, finding, parsed == null ? null : parsed.code, summary, false);
        attempt.setResultCode(parsed == null ? null : parsed.code);
        attempt.setResultSummary(bound(summary));
        attempt.setReceivedAt(LocalDateTime.now());
        attempt.setAppliedAt(LocalDateTime.now());
        attempt.setApplyState(HostSecurityScriptApplyState.APPLIED);
    }

    private void finish(HostSecurityScriptAttempt attempt, ParsedResult parsed,
                        HostSecurityScriptApplyState applyState, String summary) {
        attempt.setResultCode(parsed.code);
        attempt.setResultSummary(bound(summary));
        attempt.setReceivedAt(LocalDateTime.now());
        attempt.setAppliedAt(LocalDateTime.now());
        attempt.setApplyState(applyState);
    }

    private void fail(HostSecurityScriptAttempt attempt, String summary) {
        attempt.setExecutionState(HostSecurityScriptExecutionState.FAILED);
        attempt.setApplyState(HostSecurityScriptApplyState.REJECTED);
        attempt.setResultSummary(bound("INCONCLUSIVE: " + summary));
        attempt.setReceivedAt(LocalDateTime.now());
        attempt.setAppliedAt(LocalDateTime.now());
        attempts.save(attempt);
    }

    private void transition(HostSecurityFinding finding, HostSecurityDisposition next,
                            HostSecurityScriptAttempt attempt, String reason) {
        HostSecurityDisposition before = finding.getDisposition();
        if (before == next) return;
        LocalDateTime now = LocalDateTime.now();
        finding.setDisposition(next);
        finding.setLastSeenAt(now);
        finding.setResolvedAt(next == HostSecurityDisposition.RESOLVED ? now : null);
        finding.setAcceptedUntil(null);
        findings.saveAndFlush(finding);
        HostSecurityStateEvent event = new HostSecurityStateEvent();
        event.setFindingId(finding.getId());
        event.setFromDisposition(before);
        event.setToDisposition(next);
        event.setActorUserId(null);
        event.setSource(HostSecurityObservationSource.VERIFY);
        event.setReason(reason);
        event.setExpectedVersion(attempt.getFindingRevision());
        stateEvents.save(event);
        audit.logSync(null, null, "SECURITY_SCRIPT_RESULT_APPLIED", "host_security_finding",
                String.valueOf(finding.getId()), "attempt=" + attempt.getId() + ";from=" + before
                        + ";to=" + next + ";result=" + attempt.getResultCode(), null, "success");
        publishDisposition(finding, next);
    }

    private void publishDisposition(HostSecurityFinding finding, HostSecurityDisposition next) {
        if (events == null) return;
        String eventType = switch (next) {
            case OPEN -> HostSecurityNotificationEvent.FINDING_NEW;
            case REOPENED -> HostSecurityNotificationEvent.FINDING_REOPENED;
            case NEEDS_REVIEW -> HostSecurityNotificationEvent.NEEDS_REVIEW;
            case RESOLVED -> HostSecurityNotificationEvent.FINDING_RESOLVED;
            default -> null;
        };
        if (eventType == null) return;
        long version = finding.getVersion() == null ? 0L : finding.getVersion();
        Long scanId = observations.findTopByFindingIdAndScanIdIsNotNullOrderByIdDesc(finding.getId())
                .map(HostSecurityObservation::getScanId)
                .orElse(null);
        String eventId = "finding:" + finding.getId() + ":" + eventType.toLowerCase(java.util.Locale.ROOT)
                + ":" + version;
        String summary = switch (next) {
            case REOPENED -> "风险复发 " + finding.getSeverity() + ": " + finding.getTitle();
            case NEEDS_REVIEW -> "风险需复核 " + finding.getSeverity() + ": " + finding.getTitle();
            case RESOLVED -> "风险已解决: " + finding.getTitle();
            default -> "风险仍存在 " + finding.getSeverity() + ": " + finding.getTitle();
        };
        events.publishEvent(HostSecurityNotificationEvent.finding(eventId, eventId, scanId,
                finding.getId(), finding.getSeverity(), eventType,
                summary + " (主机 " + finding.getAgentId() + ")", null));
    }

    private void appendObservation(HostSecurityScriptAttempt attempt, HostSecurityFinding finding,
                                   Integer resultCode, String summary, boolean late) {
        HostSecurityObservation observation = new HostSecurityObservation();
        observation.setFindingId(finding.getId());
        observation.setSource(HostSecurityObservationSource.VERIFY);
        observation.setTaskId(attempt.getTaskId());
        observation.setJobId(attempt.getJobId());
        observation.setEvidenceSummary(bound(summary));
        LocalDateTime now = LocalDateTime.now();
        observation.setObservedAt(now);
        observation.setReceivedAt(now);
        observation.setLate(late);
        observation.setFindingRevision(attempt.getFindingRevision());
        observation.setResultCode(resultCode);
        observations.save(observation);
    }

    private record ScriptJob(String id, String taskId, String agentId, Long generation, int status,
                             String payload, boolean complete) {}

    private ScriptJob job(HostSecurityScriptAttempt attempt) {
        String jobId = attempt.getJobId();
        if (jobId == null && attempt.getTaskId() == null) return null;
        // Read both projections together. Never read output text or derive the payload from it.
        var matches = jdbc.query("""
                SELECT j.id,j.task_id,j.agent_id,j.target_generation,j.status,j.result_payload,
                       a.job_id,a.task_id AS receipt_task,a.agent_id AS receipt_agent,
                       a.result_coverage,a.result_payload AS receipt_payload
                  FROM job j LEFT JOIN job_send_attempt a ON a.job_id=j.id AND a.task_id=j.task_id
                       AND a.agent_id=j.agent_id AND a.generation=j.target_generation
                       AND (a.auth_kind='BOUND' OR (a.auth_kind='LEGACY' AND j.bound_required=0))
                       AND a.state='RESULT' AND a.finished_at IS NOT NULL AND a.result_status=2 AND a.result_exit_code=0
                       AND j.status=2 AND j.exit_code=0 AND j.finished_at IS NOT NULL AND a.result_output IS NOT NULL
                """ + (jobId == null ? " WHERE j.task_id=? LIMIT 2" : " WHERE j.id=?"), (rs, row) -> {
            String id = rs.getString("id");
            String task = rs.getString("task_id");
            String agent = rs.getString("agent_id");
            String payload = rs.getString("result_payload");
            boolean complete = "COMPLETE".equals(rs.getString("result_coverage"))
                    && id.equals(rs.getString("job_id")) && task.equals(rs.getString("receipt_task"))
                    && agent.equals(rs.getString("receipt_agent"))
                    && payload != null && payload.equals(rs.getString("receipt_payload"));
            return new ScriptJob(id, task, agent, rs.getObject("target_generation", Long.class),
                    rs.getInt("status"), payload, complete);
        }, jobId == null ? attempt.getTaskId() : jobId);
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private void captureJob(HostSecurityScriptAttempt attempt) {
        ScriptJob job = job(attempt);
        if (job == null) return;
        // Terminal job status is interpreted by processDispatched, which can see the payload,
        // exit code and truncation evidence. Keeping DISPATCHED lets 3/4/5/6 reach it.
        attempt.setExecutionState(HostSecurityScriptExecutionState.DISPATCHED);
        attempts.save(attempt);
    }

    private String conflict(HostSecurityScriptAttempt attempt, HostSecurityFinding finding,
                            HostSecurityScriptVersion version, ScriptJob job) {
        if (version == null || !Objects.equals(version.getFindingId(), finding.getId())) {
            return "script version missing";
        }
        if (!Objects.equals(version.getSha256(), attempt.getScriptSha256())
                || !HostSecurityJson.sha256(version.getContent()).equals(attempt.getScriptSha256())) {
            return "script content changed";
        }
        if (!Objects.equals(finding.getAgentId(), attempt.getAgentId())
                || !Objects.equals(finding.getGeneration(), attempt.getGeneration())) {
            return "finding target changed";
        }
        if (attempt.getTaskId() == null || !Objects.equals(job.taskId(), attempt.getTaskId())
                || job.id() == null || (attempt.getJobId() != null && !attempt.getJobId().equals(job.id()))
                || !Objects.equals(job.agentId(), attempt.getAgentId())
                || !Objects.equals(job.generation(), attempt.getGeneration())) {
            return "job task or target generation mismatch";
        }
        return null;
    }

    private static ParsedResult parse(String payload) {
        if (payload == null || payload.isBlank()) return null;
        try {
            JsonNode root = PAYLOAD_JSON.readTree(payload);
            if (root == null || !root.isObject()) return null;
            JsonNode version = root.get("schemaVersion");
            JsonNode code = root.get("resultCode");
            JsonNode result = root.get("result");
            JsonNode summary = root.get("summary");
            JsonNode evidence = root.get("evidence");
            if (version == null || !version.isIntegralNumber() || !version.canConvertToInt() || version.asInt() != 1
                    || code == null || !code.isIntegralNumber() || !code.canConvertToInt() || !RESULTS.containsKey(code.asInt())
                    || result == null || !result.isTextual()
                    || !RESULTS.get(code.asInt()).equals(result.asText())
                    || summary == null || !summary.isTextual()
                    || summary.asText().codePointCount(0, summary.asText().length()) > 2000
                    || evidence == null || !evidence.isObject()) {
                return null;
            }
            return new ParsedResult(code.asInt(), result.asText(), summary.asText());
        } catch (Exception invalid) {
            return null;
        }
    }

    private static boolean terminal(HostSecurityScriptExecutionState state) {
        return state == HostSecurityScriptExecutionState.UNKNOWN
                || state == HostSecurityScriptExecutionState.COMPLETED
                || state == HostSecurityScriptExecutionState.FAILED;
    }

    private String bound(String summary) {
        String filtered = summary == null ? null : sensitive.filter(summary);
        if (filtered == null || filtered.isBlank()) filtered = "No summary";
        return filtered.length() > MAX_SUMMARY ? filtered.substring(0, MAX_SUMMARY) : filtered;
    }

    private static String inconclusive(String summary, String reason) {
        String text = summary == null || summary.isBlank() ? "no trusted result" : summary;
        return "INCONCLUSIVE: " + reason + " - " + text;
    }

    private record ParsedResult(int code, String result, String summary) {
    }
}
