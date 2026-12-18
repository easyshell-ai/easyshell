package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.WebFetchTool;
import com.easyshell.server.ai.tool.WebToolOutcome;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityScriptAttempt;
import com.easyshell.server.hostsecurity.entity.HostSecurityScriptVersion;
import com.easyshell.server.hostsecurity.model.FindingScriptRef;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptApplyState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptExecutionState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptExecuteRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptFetchRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptVersionCreateRequest;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptAttemptPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptAttemptVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptExecutionVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptFetchVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptPreviewVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptVersionVO;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScriptAttemptRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScriptVersionRepository;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;

/**
 * Fixed script versions and their execution through the existing TaskService chokepoint.
 * This class never dispatches a job directly and never creates a second command gate.
 */
@Service
public class HostSecurityScriptService {
    private static final int MAX_CONTENT_LENGTH = 200_000;
    private static final int SECURITY_SCRIPT_TIMEOUT_SECONDS = 300;
    private static final int MAX_PAGE_SIZE = 200;

    private final HostSecurityFindingRepository findings;
    private final HostSecurityScriptVersionRepository versions;
    private final HostSecurityScriptAttemptRepository attempts;
    private final HostIdentityService identities;
    private final LiteUserAccess users;
    private final CommandRiskEngine riskEngine;
    private final TaskService tasks;
    private final JobRepository jobs;
    private final SensitiveDataFilter sensitive;
    private final AuditLogService audit;
    private final ObjectMapper json;
    private final WebFetchTool webFetch;

    @org.springframework.beans.factory.annotation.Autowired
    private HostSecurityEditHistory editHistory;

    @org.springframework.beans.factory.annotation.Autowired
    private FindingGenerations generations;

    public HostSecurityScriptService(HostSecurityFindingRepository findings,
                                     HostSecurityScriptVersionRepository versions,
                                     HostSecurityScriptAttemptRepository attempts,
                                     HostIdentityService identities,
                                     LiteUserAccess users,
                                     CommandRiskEngine riskEngine,
                                     TaskService tasks,
                                     JobRepository jobs,
                                     SensitiveDataFilter sensitive,
                                     AuditLogService audit,
                                     ObjectMapper json,
                                     WebFetchTool webFetch) {
        this.findings = findings;
        this.versions = versions;
        this.attempts = attempts;
        this.identities = identities;
        this.users = users;
        this.riskEngine = riskEngine;
        this.tasks = tasks;
        this.jobs = jobs;
        this.sensitive = sensitive;
        this.audit = audit;
        this.json = json;
        this.webFetch = webFetch;
    }

    /**
     * Material preparation only. The existing {@link WebFetchTool} supplies the outbound
     * policy, private-address blocking, redirect, timeout and size limits; this method adds no
     * HTTP client, never creates a version, never dispatches a task and never stores content.
     */
    @Transactional(readOnly = true)
    public HostSecurityScriptFetchVO fetchContent(Long findingId, HostSecurityScriptFetchRequest request) {
        if (request == null || request.getUrl() == null || request.getUrl().isBlank()) {
            throw new BusinessException(400, "url is required");
        }
        findings.findById(findingId).orElseThrow(() -> new BusinessException(404, "FINDING_NOT_FOUND"));
        String sourceUrl = request.getUrl().trim();
        WebToolOutcome outcome = webFetch.fetch(sourceUrl);
        if (!outcome.succeeded()) {
            throw new BusinessException(400, outcome.text());
        }
        String fetched = outcome.text() == null ? "" : outcome.text();
        return new HostSecurityScriptFetchVO(bodyOnly(fetched), sourceUrl,
                fetched.contains("[内容已截断"));
    }

    @Transactional
    public HostSecurityScriptVersionVO createGeneratedVersion(FindingScriptRef ref,
            HostSecurityScriptVersionCreateRequest request, ActiveUser actor, String clientIp,
            String sessionId, String runId, String invocationId) {
        if (ref == null || actor == null || actor.id() == null || actor.id() != ref.actorId()
                || request == null || request.getKind() != ref.kind()) {
            throw BusinessException.coded(409, "GENERATION_BINDING_CONFLICT");
        }
        generations.lockForSave(ref, sessionId, runId, invocationId);
        var saved = createVersion(ref.findingId(), request, actor, clientIp);
        generations.record(ref, sessionId, runId, invocationId, saved);
        return saved;
    }

    @Transactional
    public HostSecurityScriptVersionVO createVersion(Long findingId,
                                                     HostSecurityScriptVersionCreateRequest request,
                                                     ActiveUser actor, String clientIp) {
        return createVersion(findingId, request, actor, clientIp, null, null);
    }

    @Transactional
    public HostSecurityScriptVersionVO createVersion(Long findingId,
                                                     HostSecurityScriptVersionCreateRequest request,
                                                     ActiveUser actor, String clientIp,
                                                     com.easyshell.server.hostsecurity.entity.HostSecurityScan investigation,
                                                     String toolCallId) {
        if (actor == null || actor.id() == null || actor.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        var user = users.requireActive(actor.id());
        if (request == null) throw new BusinessException(400, "Script version request is required");
        if (request.getKind() == null) throw new BusinessException(400, "kind is required");
        if (request.getCoverage() == null) throw new BusinessException(400, "coverage is required");
        String content = request.getContent();
        if (content == null || content.isBlank()) throw new BusinessException(400, "content is required");
        if (content.length() > MAX_CONTENT_LENGTH) throw new BusinessException(400, "content is too long");
        String resultContract = contract(request.getResultContract());

        // The finding row lock makes version numbering deterministic and keeps the unique
        // (finding_id, kind, version) key as the final guard.
        HostSecurityFinding finding = findings.lockById(findingId)
                .orElseThrow(() -> new BusinessException(404, "FINDING_NOT_FOUND"));
        int next = versions.findFirstByFindingIdAndKindOrderByVersionDesc(finding.getId(), request.getKind())
                .map(existing -> existing.getVersion() + 1).orElse(1);
        List<HostSecurityScriptVersion> previous = versions
                .findByFindingIdAndKindAndActiveTrue(finding.getId(), request.getKind());
        for (HostSecurityScriptVersion old : previous) old.setActive(false);
        if (!previous.isEmpty()) versions.saveAll(previous);

        String sha256 = HostSecurityJson.sha256(content);
        HostSecurityScriptVersion version = new HostSecurityScriptVersion();
        version.setFindingId(finding.getId());
        version.setKind(request.getKind());
        version.setVersion(next);
        version.setContent(content);
        version.setSha256(sha256);
        version.setPurpose(clean(request.getPurpose(), 2000));
        version.setPreconditions(clean(request.getPreconditions(), 16_000));
        version.setImpact(clean(request.getImpact(), 16_000));
        version.setCoverage(request.getCoverage());
        version.setResultContractJson(resultContract);
        version.setCreatedBy(actor.id());
        version.setActive(true);
        versions.saveAndFlush(version);

        if (investigation != null) {
            var before = previous.isEmpty() ? null : scriptReference(previous.get(0));
            editHistory.append(investigation.getId(), finding.getId(), actor.id(), investigation.getAiSessionId(),
                    toolCallId, "SCRIPT", previous.isEmpty() ? null : previous.get(0).getVersion().longValue(),
                    (long) next, "Script version saved", before, scriptReference(version));
        }

        audit.logSync(actor.id(), user.getUsername(), "SECURITY_SCRIPT_VERSION_CREATED",
                "host_security_script_version", String.valueOf(version.getId()),
                "finding=" + finding.getId() + ";kind=" + version.getKind()
                        + ";version=" + version.getVersion() + ";sha256=" + sha256,
                clientIp, "success");
        return HostSecurityScriptVersionVO.from(version,
                HostSecurityJson.readTree(json, version.getResultContractJson()));
    }

    private JsonNode scriptReference(HostSecurityScriptVersion version) {
        return json.createObjectNode().put("versionId", version.getId()).put("kind", version.getKind().name())
                .put("version", version.getVersion()).put("sha256", version.getSha256());
    }

    @Transactional(readOnly = true)
    public List<HostSecurityScriptVersionVO> versions(Long findingId) {
        return versions.findByFindingIdOrderByKindAscVersionDesc(findingId).stream()
                .map(version -> HostSecurityScriptVersionVO.from(version,
                        HostSecurityJson.readTree(json, version.getResultContractJson())))
                .toList();
    }

    @Transactional(readOnly = true)
    public HostSecurityScriptPreviewVO preview(Long findingId, Long versionId) {
        HostSecurityScriptVersion version = versions.findByIdAndFindingId(versionId, findingId)
                .orElseThrow(() -> new BusinessException(404, "SCRIPT_VERSION_NOT_FOUND"));
        return new HostSecurityScriptPreviewVO(version.getId(), version.getFindingId(), version.getKind(),
                version.getVersion(), version.getSha256(), version.getCoverage(),
                sensitive.filter(version.getPurpose()), sensitive.filter(version.getPreconditions()),
                sensitive.filter(version.getImpact()), sensitive.filter(version.getContent()),
                filterContract(version.getResultContractJson()), version.isActive());
    }

    /**
     * Executes exactly the stored version through {@link TaskService#createAndDispatch}. A
     * MEDIUM/HIGH script is transferred to the existing personal confirmation path; this
     * method never dispatches directly and never accepts a target from the request.
     */
    @Transactional
    public HostSecurityScriptExecutionVO execute(Long findingId, Long versionId,
                                                 HostSecurityScriptExecuteRequest request,
                                                 String idempotencyKey, ActiveUser actor, String clientIp) {
        if (actor == null || actor.id() == null || actor.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        var user = users.requireActive(actor.id());
        String key = idempotencyKey == null ? "" : idempotencyKey.trim();
        if (key.isEmpty()) throw new BusinessException(400, "A valid Idempotency-Key header is required");
        if (key.length() > 128) throw new BusinessException(400, "Idempotency-Key is too long");

        HostSecurityFinding finding = findings.lockById(findingId)
                .orElseThrow(() -> new BusinessException(404, "FINDING_NOT_FOUND"));
        var existing = attempts.findByFindingIdAndIdempotencyKey(finding.getId(), key);
        if (existing.isPresent()) {
            HostSecurityScriptAttempt attempt = existing.get();
            if (!attempt.getScriptVersionId().equals(versionId)) {
                throw new BusinessException(409, "IDEMPOTENCY_KEY_REUSED");
            }
            return new HostSecurityScriptExecutionVO(HostSecurityScriptAttemptVO.from(attempt),
                    confirmation(attempt));
        }

        HostSecurityScriptVersion version = versions.findByIdAndFindingId(versionId, finding.getId())
                .orElseThrow(() -> new BusinessException(404, "SCRIPT_VERSION_NOT_FOUND"));
        if (!version.isActive()) {
            throw new BusinessException(409, "SCRIPT_VERSION_INACTIVE");
        }
        // Remediation is deliberately manual: the user reviews the script in a terminal
        // and presses Enter themselves. The platform must never dispatch repair commands.
        if (version.getKind() == HostSecurityScriptKind.REMEDIATE) {
            throw new BusinessException(409, "REMEDIATE_MANUAL_ONLY");
        }
        String actualHash = HostSecurityJson.sha256(version.getContent());
        String expectedHash = request == null || request.getExpectedSha256() == null
                ? null : request.getExpectedSha256().trim().toLowerCase(Locale.ROOT);
        if (!actualHash.equals(version.getSha256())
                || (expectedHash != null && !expectedHash.equals(actualHash))) {
            throw new BusinessException(409, "内容已变化，请重新预览");
        }

        // Target host/generation come only from the frozen finding identity. Holding the
        // identity lock through TaskService keeps the job on that same generation.
        var identity = identities.lock(finding.getAgentId());
        if (!identity.active() || identity.generation() != finding.getGeneration()) {
            throw new BusinessException(409, "TARGET_GENERATION_CHANGED");
        }

        HostSecurityScriptAttempt attempt = new HostSecurityScriptAttempt();
        attempt.setFindingId(finding.getId());
        attempt.setFindingRevision(revision(finding));
        attempt.setScriptVersionId(version.getId());
        attempt.setScriptSha256(version.getSha256());
        attempt.setAgentId(finding.getAgentId());
        attempt.setGeneration(finding.getGeneration());
        attempt.setExecutionState(HostSecurityScriptExecutionState.PREPARED);
        attempt.setApplyState(HostSecurityScriptApplyState.PENDING);
        attempt.setIdempotencyKey(key);
        attempts.saveAndFlush(attempt);

        TaskCreateRequest taskRequest = new TaskCreateRequest();
        taskRequest.setName("[Security " + version.getKind() + "] finding " + finding.getId()
                + " v" + version.getVersion());
        taskRequest.setScriptContent(version.getContent());
        taskRequest.setScriptType("shell");
        taskRequest.setAgentIds(List.of(finding.getAgentId()));
        taskRequest.setTimeoutSeconds(SECURITY_SCRIPT_TIMEOUT_SECONDS);

        // Routing only. LOW still goes through the unique chokepoint; non-LOW goes to the
        // existing personal confirmation, which itself executes through that same chokepoint
        // after the user approves. This mirrors AiExecutionService and does not add a second
        // command whitelist or authorization path.
        RiskLevel risk = riskEngine.assessScript(version.getContent()).getOverallRisk();
        if (risk == RiskLevel.LOW) {
            Task dispatched = tasks.createAndDispatch(taskRequest, actor.id());
            attempt.setTaskId(dispatched.getId());
            captureJob(attempt);
        } else {
            Task pending = tasks.submitForConfirmation(taskRequest, actor.id(), "security_script", clientIp);
            attempt.setTaskId(pending.getId());
            attempt.setExecutionState(HostSecurityScriptExecutionState.PREPARED);
            try {
                TaskDetailVO.Confirmation confirmation = tasks.confirmationSummary(pending.getId());
                if (confirmation != null) attempt.setConfirmationId(confirmation.id());
            } catch (RuntimeException unavailable) {
                // The pending task still exists; confirmation id is filled on the next read.
            }
        }
        attempts.save(attempt);

        audit.logSync(actor.id(), user.getUsername(), "SECURITY_SCRIPT_EXECUTE",
                "host_security_script_attempt", String.valueOf(attempt.getId()),
                "finding=" + finding.getId() + ";version=" + version.getId()
                        + ";sha256=" + version.getSha256() + ";task=" + attempt.getTaskId()
                        + ";confirmation=" + attempt.getConfirmationId()
                        + ";state=" + attempt.getExecutionState(),
                clientIp, "success");
        return new HostSecurityScriptExecutionVO(HostSecurityScriptAttemptVO.from(attempt),
                confirmation(attempt));
    }

    @Transactional(readOnly = true)
    public HostSecurityScriptAttemptPageVO attempts(Long findingId, int page, int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        Page<HostSecurityScriptAttempt> result = attempts.findByFindingId(findingId,
                PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "id")));
        return new HostSecurityScriptAttemptPageVO(result.getContent().stream()
                .map(HostSecurityScriptAttemptVO::from).toList(),
                result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages());
    }

    @Transactional(readOnly = true)
    public HostSecurityScriptAttemptVO attempt(Long findingId, Long attemptId) {
        return HostSecurityScriptAttemptVO.from(attempts.findByIdAndFindingId(attemptId, findingId)
                .orElseThrow(() -> new BusinessException(404, "SCRIPT_ATTEMPT_NOT_FOUND")));
    }

    private void captureJob(HostSecurityScriptAttempt attempt) {
        if (attempt.getTaskId() == null) {
            attempt.setExecutionState(HostSecurityScriptExecutionState.FAILED);
            return;
        }
        List<Job> taskJobs = jobs.findByTaskId(attempt.getTaskId());
        if (taskJobs.size() != 1) {
            attempt.setExecutionState(HostSecurityScriptExecutionState.DISPATCHED);
            return;
        }
        Job job = taskJobs.get(0);
        attempt.setJobId(job.getId());
        // Terminal job status is interpreted by the result poller, which has the payload,
        // exit code and truncation evidence. Do not freeze a "dispatch failed" summary here.
        attempt.setExecutionState(HostSecurityScriptExecutionState.DISPATCHED);
    }

    /** The existing summary API is keyed by the pending task id, not by confirmation id. */
    private TaskDetailVO.Confirmation confirmation(HostSecurityScriptAttempt attempt) {
        if (attempt.getConfirmationId() == null || attempt.getTaskId() == null) return null;
        try {
            return tasks.confirmationSummary(attempt.getTaskId());
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private JsonNode filterContract(String contractJson) {
        JsonNode tree = HostSecurityJson.readTree(json, contractJson);
        if (tree == null) return null;
        try {
            Object converted = json.convertValue(tree, Object.class);
            return json.valueToTree(sensitive.filterJson(converted));
        } catch (RuntimeException invalid) {
            return TextNode.valueOf("***");
        }
    }

    private String contract(Object contract) {
        if (contract == null) {
            var defaults = json.createObjectNode();
            defaults.put("0", "ISSUE_PRESENT");
            defaults.put("1", "ISSUE_NOT_FOUND");
            defaults.put("2", "INCONCLUSIVE");
            return HostSecurityJson.toJson(json, defaults);
        }
        if (contract instanceof JsonNode node && !node.isObject()) {
            throw new BusinessException(400, "resultContract must be a JSON object");
        }
        if (!(contract instanceof JsonNode) && !(contract instanceof java.util.Map<?, ?>)) {
            throw new BusinessException(400, "resultContract must be a JSON object");
        }
        String encoded = HostSecurityJson.toJson(json, contract);
        if (encoded == null || encoded.length() > HostSecurityJson.MAX_JSON_LENGTH) {
            throw new BusinessException(400, "resultContract is too large");
        }
        return encoded;
    }

    private static long revision(HostSecurityFinding finding) {
        return finding.getVersion() == null ? 0L : finding.getVersion();
    }

    /** Drop the tool's title/source header; the source URL is returned as its own field. */
    private static String bodyOnly(String fetched) {
        String marker = "【正文内容】";
        int index = fetched.indexOf(marker);
        return index >= 0 ? fetched.substring(index + marker.length()).stripLeading() : fetched;
    }

    private static String clean(String value, int max) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }
}
