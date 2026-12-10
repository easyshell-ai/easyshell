package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.AgentHeartbeatRequest;
import com.easyshell.server.model.dto.AgentRegisterRequest;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.vo.AgentRegisterVO;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.security.JwtAuthenticationFilter;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.AgentService;
import com.easyshell.server.service.RegistrationAuthority;
import com.easyshell.server.service.SystemConfigService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostActionService;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/**
 * Agent-facing API.
 *
 * <p>Every endpoint requires agent credentials: a signed agent token whose subject is the
 * agentId being acted on. Registration additionally accepts an administrator token or the
 * configured registration secret so that a brand new agent can bootstrap its credential.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/agent")
@RequiredArgsConstructor
public class AgentController {

    private static final String REGISTER_SECRET_HEADER = "X-Agent-Register-Secret";

    // Leave room for JSON escaping of the Agent's 900 KiB output and 64 KiB resultPayload.
    private static final int MAX_JOB_RESULT_BODY_BYTES = 6 * 1024 * 1024;
    private static final ObjectReader JOB_RESULT_READER = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNestingDepth(64)
                            .maxTokenCount(8_192)
                            .build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build().readerFor(JobResultRequest.class);

    private final AgentService agentService;
    private final TaskService taskService;
    private final JobRepository jobRepository;
    private final SystemConfigService systemConfigService;
    private final JwtUtils jwtUtils;
    private final TaskRepository taskRepository;
    private final TaskTargetSnapshotRepository taskTargetSnapshotRepository;
    private final HostAclService hostAclService;
    private final com.easyshell.server.service.AgentBootstrapService agentBootstrapService;
    private final com.easyshell.server.service.AgentConfigService agentConfigService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.easyshell.server.service.provision.RegistrationPostProcessService registrationPostProcess;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.JobSendLedger jobSendLedger;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.AgentCredentialGate agentCredentialGate;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private HostActionService hostActionService;

    @Value("${easyshell.agent.register-secret:}")
    private String registerSecret;

    @PostMapping("/register")
    @Transactional
    public R<AgentRegisterVO> register(@Valid @RequestBody AgentRegisterRequest request,
                                       @CurrentUser(required = false) ActiveUser currentUser,
                                       Authentication auth,
                                       HttpServletRequest httpRequest) {
        if (Boolean.TRUE.equals(httpRequest.getAttribute(JwtAuthenticationFilter.ATTR_BOUND_AGENT_TOKEN))) {
            throw new BusinessException(403, "Bound agent credentials cannot register");
        }
        // An invalid or expired bearer must not be exchanged via the bootstrap secret either.
        String authorization = httpRequest.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")
                && (auth == null || !auth.isAuthenticated()
                    || auth instanceof org.springframework.security.authentication.AnonymousAuthenticationToken)) {
            throw new BusinessException(401, "Invalid bearer credential");
        }
        String principalAgentId = authenticatedAgentId(auth);
        boolean isAgentCredential = principalAgentId != null;

        RegistrationAuthority authority;
        String bootstrapToken = httpRequest.getHeader(com.easyshell.server.service.AgentBootstrapService.REGISTRATION_TOKEN_HEADER);
        if (isAgentCredential) {
            if (!principalAgentId.equals(request.getAgentId())) {
                throw new BusinessException(403, "Agent token does not match agentId");
            }
            agentCredentialGate.lockCurrent(com.easyshell.server.security.AgentCredentialContext.require(auth));
            // A valid persisted bearer is authoritative. If the Agent also presents a
            // bootstrap file (reinstall/migration), consume the session so it cannot be
            // replayed later, but never let a stale invalid file block a working bearer.
            if (bootstrapToken != null && !bootstrapToken.isBlank()) {
                agentBootstrapService.tryConsumeForLegacyRegistration(bootstrapToken, request.getAgentId());
            }
            authority = RegistrationAuthority.legacyToken();
        } else if (bootstrapToken != null && !bootstrapToken.isBlank()) {
            // Consume the one-time token in the registration transaction: a failed
            // registration must leave it usable, and a successful one must never be reusable.
            agentBootstrapService.consumeForLegacyRegistration(bootstrapToken, request.getAgentId());
            authority = RegistrationAuthority.bootstrap();
        } else if (currentUser != null) {
            authority = RegistrationAuthority.user(currentUser.id(), currentUser.username());
        } else if (hasValidRegisterSecret(httpRequest)) {
            authority = RegistrationAuthority.registerSecret();
        } else {
            throw new BusinessException(401, "Agent credentials required");
        }
        String clientIp = extractClientIp(httpRequest);
        AgentService.Registration registration = agentService.register(request, clientIp, authority);
        if (isAgentCredential || authority.kind() == RegistrationAuthority.Kind.BOOTSTRAP) {
            agentBootstrapService.acceptAuthenticatedReconnect(request.getAgentId(), registration.generation(),
                    "legacy", request.getReconnectProof());
            if (registrationPostProcess != null) {
                registrationPostProcess.enqueue(request.getAgentId(), registration.generation(),
                        request.getInstallationProof(), request.getReconnectProof());
            }
        }
        String agentToken = jwtUtils.generateAgentToken(request.getAgentId(), registration.generation());
        log.info("Issued agent token for {}", request.getAgentId());
        return R.ok(new AgentRegisterVO(registration.agent(), agentToken));
    }

    @PostMapping("/heartbeat")
    public R<Void> heartbeat(@Valid @RequestBody AgentHeartbeatRequest request,
                             Authentication auth,
                             HttpServletRequest httpRequest) {
        String agentId = requireAgent(auth);
        if (!agentId.equals(request.getAgentId())) {
            throw new BusinessException(403, "Agent token does not match agentId");
        }
        var credential = com.easyshell.server.security.AgentCredentialContext.require(auth);
        var observation = agentService.heartbeat(request, extractClientIp(httpRequest), credential);
        if (observation != null && hostActionService != null) {
            // The proxied heartbeat has committed and returned its JDBC connection.
            hostActionService.observeHeartbeat(credential, observation);
        }
        return R.ok();
    }

    @GetMapping("/jobs/pending/{agentId}")
    public R<List<Job>> getPendingJobs(@PathVariable String agentId, Authentication auth) {
        requireMatchingAgent(auth, agentId);
        // Polling has no connection-bound durable claim and cannot prove safe redelivery.
        // Old clients must use the generation-fenced WebSocket send protocol.
        throw new BusinessException(403, "Polling execution claims are disabled; use the authenticated WebSocket send protocol");
    }

    @PostMapping(value = "/jobs/result", consumes = {MediaType.APPLICATION_JSON_VALUE, "application/*+json"})
    public R<Void> reportJobResult(HttpServletRequest httpRequest, Authentication auth) {
        JobResultRequest request = readJobResult(httpRequest);
        requireMatchingAgent(auth, request.getAgentId());
        try {
            taskService.reportJobResult(request, request.getAgentId());
        } catch (DataAccessException | TransactionException unavailable) {
            throw new BusinessException(503, "Job result could not be recorded; retry");
        }
        return R.ok();
    }

    private static JobResultRequest readJobResult(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_JOB_RESULT_BODY_BYTES) {
            throw new BusinessException(413, "Job result body too large");
        }
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_JOB_RESULT_BODY_BYTES + 1);
            if (bytes.length > MAX_JOB_RESULT_BODY_BYTES) {
                throw new BusinessException(413, "Job result body too large");
            }
            JobResultRequest result = JOB_RESULT_READER.readValue(bytes);
            if (result == null) {
                throw new BusinessException(400, "Invalid job result JSON");
            }
            return result;
        } catch (IOException invalid) {
            // Jackson error details can contain fields and values from the body.
            throw new BusinessException(400, "Invalid job result JSON");
        }
    }

    @PostMapping("/jobs/log")
    public R<Void> reportJobLog(@RequestBody Map<String, String> body, Authentication auth) {
        String jobId = body.get("jobId");
        String log = body.get("log");
        if (jobId == null || log == null) {
            throw new BusinessException(400, "jobId and log are required");
        }
        String agentId = requireAgent(auth);
        try {
            if (!jobSendLedger.logHttp(jobId, agentId, log,
                    safeLog -> taskService.appendJobLog(jobId, safeLog, agentId))) {
                throw new BusinessException(403, "Job send evidence does not match authenticated installation");
            }
        } catch (DataAccessException | TransactionException unavailable) {
            throw new BusinessException(503, "Job log could not be recorded; retry");
        }
        return R.ok();
    }

    @GetMapping("/config")
    public R<Map<String, String>> getAgentConfig(Authentication auth) {
        requireAgent(auth);
        var credential = com.easyshell.server.security.AgentCredentialContext.require(auth);
        return R.ok(agentCredentialGate.configSnapshot(credential));
    }

    /** Versioned configuration: canonical values, stable hash, advertised URL and mode. */
    @GetMapping("/config/v2")
    @Transactional
    public R<com.easyshell.server.service.AgentConfigService.ConfigV2> getAgentConfigV2(Authentication auth) {
        String agentId = requireAgent(auth);
        var credential = com.easyshell.server.security.AgentCredentialContext.require(auth);
        agentCredentialGate.lockCurrent(credential);
        return R.ok(agentConfigService.configV2(agentId));
    }

    // ---------- helpers ----------

    private String authenticatedAgentId(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()
                || !(auth.getPrincipal() instanceof String principal) || principal.isBlank()
                || auth.getAuthorities().stream().noneMatch(a -> "ROLE_AGENT".equals(a.getAuthority()))) {
            return null;
        }
        return principal;
    }

    private boolean hasValidRegisterSecret(HttpServletRequest request) {
        if (registerSecret == null || registerSecret.isBlank()) {
            return false;
        }
        String provided = request.getHeader(REGISTER_SECRET_HEADER);
        if (provided == null || provided.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                registerSecret.getBytes(StandardCharsets.UTF_8));
    }

    private String requireAgent(Authentication auth) {
        String agentId = authenticatedAgentId(auth);
        if (agentId == null) {
            throw new BusinessException(401, "Agent credentials required");
        }
        return agentId;
    }

    private void requireMatchingAgent(Authentication auth, String agentId) {
        String principal = requireAgent(auth);
        if (agentId == null || !principal.equals(agentId)) {
            throw new BusinessException(403, "Agent token does not match agentId");
        }
    }

    /** Tomcat RemoteIpValve has already applied trusted X-Forwarded-For headers. */
    private String extractClientIp(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        if ("0:0:0:0:0:0:0:1".equals(remoteAddr)) {
            return "127.0.0.1";
        }
        return remoteAddr;
    }
}
