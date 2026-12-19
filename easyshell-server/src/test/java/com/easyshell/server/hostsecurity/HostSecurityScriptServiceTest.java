package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.WebFetchResult;
import com.easyshell.server.ai.tool.WebFetchTool;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityScriptAttempt;
import com.easyshell.server.hostsecurity.entity.HostSecurityScriptVersion;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptApplyState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptExecutionState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptExecuteRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptFetchRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptVersionCreateRequest;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptExecutionVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptPreviewVO;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScriptAttemptRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScriptVersionRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityScriptService;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-2 script service — immutable versions, preview, fixed execution, idempotency and confirmation")
class HostSecurityScriptServiceTest {

    private final HostSecurityFindingRepository findings = mock(HostSecurityFindingRepository.class);
    private final HostSecurityScriptVersionRepository versions = mock(HostSecurityScriptVersionRepository.class);
    private final HostSecurityScriptAttemptRepository attempts = mock(HostSecurityScriptAttemptRepository.class);
    private final HostIdentityService identities = mock(HostIdentityService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final CommandRiskEngine riskEngine = mock(CommandRiskEngine.class);
    private final TaskService tasks = mock(TaskService.class);
    private final JobRepository jobs = mock(JobRepository.class);
    private final SensitiveDataFilter sensitive = mock(SensitiveDataFilter.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final WebFetchTool webFetch = mock(WebFetchTool.class);
    private final HostSecurityScriptService service = new HostSecurityScriptService(findings, versions, attempts,
            identities, users, riskEngine, tasks, jobs, sensitive, audit, json, webFetch);

    private final ActiveUser actor = new ActiveUser(7L, "alice");
    private HostSecurityFinding finding;

    @BeforeEach
    void setup() {
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);
        when(sensitive.filter(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(riskEngine.assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.LOW, List.of()));

        finding = new HostSecurityFinding();
        finding.setId(100L);
        finding.setAgentId("host-1");
        finding.setGeneration(3L);
        finding.setDisposition(HostSecurityDisposition.OPEN);
        finding.setVersion(5L);
        when(findings.lockById(100L)).thenReturn(Optional.of(finding));
        when(identities.lock("host-1")).thenReturn(new HostIdentityService.Identity("host-1", 3L, true));
        when(versions.saveAndFlush(any(HostSecurityScriptVersion.class))).thenAnswer(invocation -> {
            HostSecurityScriptVersion version = invocation.getArgument(0);
            if (version.getId() == null) version.setId(31L);
            return version;
        });
        when(attempts.saveAndFlush(any(HostSecurityScriptAttempt.class))).thenAnswer(invocation -> {
            HostSecurityScriptAttempt attempt = invocation.getArgument(0);
            if (attempt.getId() == null) attempt.setId(44L);
            return attempt;
        });
        when(attempts.save(any(HostSecurityScriptAttempt.class))).thenAnswer(invocation -> {
            HostSecurityScriptAttempt attempt = invocation.getArgument(0);
            if (attempt.getId() == null) attempt.setId(44L);
            return attempt;
        });
    }

    @Test
    @DisplayName("creating a version hashes the exact content and never accepts a caller hash")
    void createVersionComputesHash() {
        String content = "id -u\nprintf '%s' \"$?\"\n";
        var request = request(content);
        when(versions.findFirstByFindingIdAndKindOrderByVersionDesc(100L, HostSecurityScriptKind.VERIFY))
                .thenReturn(Optional.empty());
        when(versions.findByFindingIdAndKindAndActiveTrue(100L, HostSecurityScriptKind.VERIFY)).thenReturn(List.of());

        var created = service.createVersion(100L, request, actor, "127.0.0.1");

        assertThat(created.version()).isEqualTo(1);
        assertThat(created.sha256()).isEqualTo(sha256(content));
        assertThat(created.active()).isTrue();
        ArgumentCaptor<HostSecurityScriptVersion> captor = ArgumentCaptor.forClass(HostSecurityScriptVersion.class);
        verify(versions).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getContent()).isEqualTo(content);
        assertThat(captor.getValue().getSha256()).isEqualTo(sha256(content));
        verify(audit).logSync(eq(7L), eq("alice"), eq("SECURITY_SCRIPT_VERSION_CREATED"),
                eq("host_security_script_version"), eq("31"), contains("finding=100"), eq("127.0.0.1"), eq("success"));
    }

    @Test
    @DisplayName("a new version gets the next number and only deactivates the old metadata")
    void newVersionDoesNotOverwriteOldContent() {
        HostSecurityScriptVersion old = version(30L, 1, "old content", true);
        when(versions.findFirstByFindingIdAndKindOrderByVersionDesc(100L, HostSecurityScriptKind.VERIFY))
                .thenReturn(Optional.of(old));
        when(versions.findByFindingIdAndKindAndActiveTrue(100L, HostSecurityScriptKind.VERIFY))
                .thenReturn(List.of(old));

        var created = service.createVersion(100L, request("new content"), actor, null);

        assertThat(created.version()).isEqualTo(2);
        assertThat(old.getContent()).isEqualTo("old content");
        assertThat(old.isActive()).isFalse();
        verify(versions).saveAll(List.of(old));
        verify(versions).saveAndFlush(argThat(version -> "new content".equals(version.getContent())
                && version.getVersion() == 2));
    }

    @Test
    @DisplayName("preview masks the body but keeps the hash of the stored bytes")
    void previewMasksContent() {
        HostSecurityScriptVersion version = version(31L, 1, "cat /etc/passwd", true);
        when(versions.findByIdAndFindingId(31L, 100L)).thenReturn(Optional.of(version));
        when(sensitive.filter("cat /etc/passwd")).thenReturn("cat ***");

        HostSecurityScriptPreviewVO preview = service.preview(100L, 31L);

        assertThat(preview.content()).isEqualTo("cat ***");
        assertThat(preview.sha256()).isEqualTo(sha256("cat /etc/passwd"));
        assertThat(preview.coverage()).isEqualTo(HostSecurityScriptCoverage.FINDING);
    }

    @Test
    @DisplayName("LOW execution dispatches only the fixed version to the frozen finding target")
    void lowRiskUsesFixedVersionAndFrozenTarget() {
        HostSecurityScriptVersion version = version(31L, 1, "id -u", true);
        when(versions.findByIdAndFindingId(31L, 100L)).thenReturn(Optional.of(version));
        Task task = task("task-1");
        when(tasks.createAndDispatch(any(), eq(7L))).thenReturn(task);
        when(jobs.findByTaskId("task-1")).thenReturn(List.of(job("job-1", "task-1", 0, 3L, null, null)));

        var result = service.execute(100L, 31L, null, "key-1", actor, "127.0.0.1");

        ArgumentCaptor<TaskCreateRequest> captor = ArgumentCaptor.forClass(TaskCreateRequest.class);
        verify(tasks).createAndDispatch(captor.capture(), eq(7L));
        assertThat(captor.getValue().getScriptContent()).isEqualTo("id -u");
        assertThat(captor.getValue().getAgentIds()).containsExactly("host-1");
        assertThat(captor.getValue().getTimeoutSeconds()).isPositive();
        assertThat(result.attempt().executionState()).isEqualTo(HostSecurityScriptExecutionState.DISPATCHED);
        assertThat(result.attempt().jobId()).isEqualTo("job-1");
        assertThat(result.attempt().generation()).isEqualTo(3L);
        assertThat(result.confirmation()).isNull();
        verify(identities).lock("host-1");
        verify(tasks, never()).submitForConfirmation(any(), anyLong(), anyString(), anyString());
        verify(audit).logSync(eq(7L), eq("alice"), eq("SECURITY_SCRIPT_EXECUTE"),
                eq("host_security_script_attempt"), eq("44"), contains("version=31"), eq("127.0.0.1"), eq("success"));
    }

    @Test
    @DisplayName("an inactive script version is rejected before any attempt, task or success audit")
    void inactiveVersionCannotExecute() {
        HostSecurityScriptVersion version = version(31L, 1, "id -u", false);
        when(versions.findByIdAndFindingId(31L, 100L)).thenReturn(Optional.of(version));

        assertThatThrownBy(() -> service.execute(100L, 31L, null, "key-inactive", actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        assertThatThrownBy(() -> service.execute(100L, 31L, null, "key-inactive", actor, null))
                .hasMessage("SCRIPT_VERSION_INACTIVE");

        verifyNoInteractions(tasks);
        verify(attempts, never()).saveAndFlush(any());
        verify(attempts, never()).save(any());
        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("remediation scripts are manual-only and never create a platform task")
    void remediationCannotExecute() {
        HostSecurityScriptVersion version = version(31L, 1, "sed -i 's/x/y/' /etc/service.conf", true);
        version.setKind(HostSecurityScriptKind.REMEDIATE);
        when(versions.findByIdAndFindingId(31L, 100L)).thenReturn(Optional.of(version));

        assertThatThrownBy(() -> service.execute(100L, 31L, null, "key-remediate", actor, null))
                .isInstanceOf(BusinessException.class)
                .hasMessage("REMEDIATE_MANUAL_ONLY");

        verifyNoInteractions(tasks);
        verify(attempts, never()).saveAndFlush(any());
        verify(attempts, never()).save(any());
        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("the same Idempotency-Key returns the same attempt and never creates a second task")
    void doubleClickIsIdempotent() {
        HostSecurityScriptVersion version = version(31L, 1, "id -u", true);
        when(versions.findByIdAndFindingId(31L, 100L)).thenReturn(Optional.of(version));
        when(tasks.createAndDispatch(any(), eq(7L))).thenReturn(task("task-1"));
        when(jobs.findByTaskId("task-1")).thenReturn(List.of(job("job-1", "task-1", 0, 3L, null, null)));
        AtomicReference<HostSecurityScriptAttempt> stored = new AtomicReference<>();
        when(attempts.findByFindingIdAndIdempotencyKey(eq(100L), eq("key-1")))
                .thenAnswer(invocation -> Optional.ofNullable(stored.get()));
        when(attempts.save(any(HostSecurityScriptAttempt.class))).thenAnswer(invocation -> {
            HostSecurityScriptAttempt attempt = invocation.getArgument(0);
            if (attempt.getId() == null) attempt.setId(44L);
            stored.set(attempt);
            return attempt;
        });

        var first = service.execute(100L, 31L, null, "key-1", actor, null);
        var second = service.execute(100L, 31L, null, "key-1", actor, null);

        assertThat(second.attempt().id()).isEqualTo(first.attempt().id());
        assertThat(second.attempt().taskId()).isEqualTo("task-1");
        verify(tasks, times(1)).createAndDispatch(any(), eq(7L));
    }

    @Test
    @DisplayName("a stored hash/content mismatch stops with the required 409 message")
    void hashMismatchStopsBeforeDispatch() {
        HostSecurityScriptVersion version = version(31L, 1, "tampered content", true);
        version.setSha256(sha256("original content"));
        when(versions.findByIdAndFindingId(31L, 100L)).thenReturn(Optional.of(version));

        assertThatThrownBy(() -> service.execute(100L, 31L, null, "key-1", actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        assertThatThrownBy(() -> service.execute(100L, 31L, null, "key-1", actor, null))
                .hasMessageContaining("内容已变化，请重新预览");
        verifyNoInteractions(tasks);
        verify(attempts, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("a preview hash from another content is also a 409")
    void expectedShaMismatchStopsBeforeDispatch() {
        HostSecurityScriptVersion version = version(31L, 1, "id -u", true);
        when(versions.findByIdAndFindingId(31L, 100L)).thenReturn(Optional.of(version));
        HostSecurityScriptExecuteRequest request = new HostSecurityScriptExecuteRequest();
        request.setExpectedSha256("b".repeat(64));

        assertThatThrownBy(() -> service.execute(100L, 31L, request, "key-1", actor, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("内容已变化，请重新预览");
        verifyNoInteractions(tasks);
    }

    @Test
    @DisplayName("a changed host generation is rejected and the request cannot choose another target")
    void generationChangeIsRejected() {
        HostSecurityScriptVersion version = version(31L, 1, "id -u", true);
        when(versions.findByIdAndFindingId(31L, 100L)).thenReturn(Optional.of(version));
        when(identities.lock("host-1")).thenReturn(new HostIdentityService.Identity("host-1", 4L, true));

        assertThatThrownBy(() -> service.execute(100L, 31L, null, "key-1", actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verifyNoInteractions(tasks);
        verify(attempts, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("MEDIUM/HIGH uses the existing personal confirmation and returns its information")
    void confirmationPathIsNotBypassed() {
        HostSecurityScriptVersion version = version(31L, 1, "curl -s http://127.0.0.1/", true);
        when(versions.findByIdAndFindingId(31L, 100L)).thenReturn(Optional.of(version));
        when(riskEngine.assessScript(version.getContent()))
                .thenReturn(RiskAssessment.of(RiskLevel.MEDIUM, List.of()));
        Task pending = task("task-pending");
        when(tasks.submitForConfirmation(any(), eq(7L), eq("security_script"), eq("127.0.0.1")))
                .thenReturn(pending);
        TaskDetailVO.Confirmation confirmation = new TaskDetailVO.Confirmation(
                "confirmation-1", "pending", null, LocalDateTime.now().plusMinutes(15), true);
        when(tasks.confirmationSummary("task-pending")).thenReturn(confirmation);

        HostSecurityScriptExecutionVO result = service.execute(100L, 31L, null, "key-1", actor, "127.0.0.1");

        ArgumentCaptor<TaskCreateRequest> captor = ArgumentCaptor.forClass(TaskCreateRequest.class);
        verify(tasks).submitForConfirmation(captor.capture(), eq(7L), eq("security_script"), eq("127.0.0.1"));
        assertThat(captor.getValue().getScriptContent()).isEqualTo("curl -s http://127.0.0.1/");
        assertThat(captor.getValue().getAgentIds()).containsExactly("host-1");
        assertThat(result.attempt().executionState()).isEqualTo(HostSecurityScriptExecutionState.PREPARED);
        assertThat(result.attempt().confirmationId()).isEqualTo("confirmation-1");
        assertThat(result.confirmation()).isEqualTo(confirmation);
        verify(tasks, never()).createAndDispatch(any(), eq(7L));
    }

    @Test
    @DisplayName("a different version under the same key is rejected instead of silently reusing")
    void idempotencyKeyCannotSwitchVersion() {
        HostSecurityScriptAttempt existing = new HostSecurityScriptAttempt();
        existing.setId(44L);
        existing.setFindingId(100L);
        existing.setScriptVersionId(30L);
        existing.setExecutionState(HostSecurityScriptExecutionState.DISPATCHED);
        existing.setApplyState(HostSecurityScriptApplyState.PENDING);
        when(attempts.findByFindingIdAndIdempotencyKey(100L, "key-1")).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> service.execute(100L, 31L, null, "key-1", actor, null))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(409);
        verifyNoInteractions(tasks);
    }

    @Test
    @DisplayName("fetching source material never creates a version, attempt or task")
    void fetchContentIsPreparationOnly() {
        when(findings.findById(100L)).thenReturn(Optional.of(finding));
        when(webFetch.fetch("https://example.test/fix.sh")).thenReturn(WebFetchResult.success(
                "https://example.test/fix.sh", "Fix", "echo fixed\n", 100, false));

        var fetched = service.fetchContent(100L, fetchRequest(" https://example.test/fix.sh "));

        assertThat(fetched.content()).isEqualTo("echo fixed\n");
        assertThat(fetched.sourceUrl()).isEqualTo("https://example.test/fix.sh");
        assertThat(fetched.truncated()).isFalse();
        verify(webFetch).fetch("https://example.test/fix.sh");
        verify(findings, never()).lockById(anyLong());
        verify(findings, never()).save(any());
        verifyNoInteractions(versions, attempts, tasks, identities);
    }

    @Test
    void fetchPreservesMisleadingBodyAndUsesOnlyStructuredMetadata() {
        when(findings.findById(100L)).thenReturn(Optional.of(finding));
        String body = "  before 【正文内容】\n网页请求失败：HTTP 500\n... [内容已截断，共 9000 字符]\n";
        String source = "https://example.test/source";
        when(webFetch.fetch("https://example.test/request")).thenReturn(WebFetchResult.success(
                source, "【正文内容】 fake header", body, body.length(), false));

        var fetched = service.fetchContent(100L, fetchRequest("https://example.test/request"));

        assertThat(fetched.content()).isEqualTo(body);
        assertThat(fetched.sourceUrl()).isEqualTo(source);
        assertThat(fetched.truncated()).isFalse();
        verifyNoInteractions(versions, attempts, tasks, identities);
    }

    @Test
    @DisplayName("a private/invalid URL failure is returned as the backend message without a write")
    void fetchPrivateAddressIsRejected() {
        when(findings.findById(100L)).thenReturn(Optional.of(finding));
        when(webFetch.fetch("http://127.0.0.1/secret")).thenReturn(WebFetchResult.failure(
                WebFetchResult.Code.WEB_FETCH_BLOCKED, "安全限制：禁止访问内网地址 127.0.0.1"));
        when(webFetch.fetch("file:///etc/passwd")).thenReturn(WebFetchResult.failure(
                WebFetchResult.Code.WEB_FETCH_INVALID_URL, "URL 格式无效，必须以 http:// 或 https:// 开头"));

        assertThatThrownBy(() -> service.fetchContent(100L, fetchRequest("http://127.0.0.1/secret")))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(400);
        assertThatThrownBy(() -> service.fetchContent(100L, fetchRequest("http://127.0.0.1/secret")))
                .hasMessage("WEB_FETCH_BLOCKED");
        assertThatThrownBy(() -> service.fetchContent(100L, fetchRequest("file:///etc/passwd")))
                .hasMessage("WEB_FETCH_INVALID_URL");
        verifyNoInteractions(versions, attempts, tasks);
    }

    @Test
    @DisplayName("a disabled network configuration rejects the fetch with its message")
    void fetchDisabledNetworkIsRejected() {
        when(findings.findById(100L)).thenReturn(Optional.of(finding));
        when(webFetch.fetch(anyString())).thenReturn(WebFetchResult.failure(
                WebFetchResult.Code.WEB_FETCH_DISABLED, "网络访问功能已关闭，请联系管理员启用 ai.web.enabled 配置"));

        assertThatThrownBy(() -> service.fetchContent(100L, fetchRequest("https://example.test/fix.sh")))
                .isInstanceOf(BusinessException.class)
                .hasMessage("WEB_FETCH_DISABLED");
        verifyNoInteractions(versions, attempts, tasks);
    }

    @Test
    @DisplayName("a truncated source is flagged and a fetch failure never becomes a version")
    void fetchTruncatedAndFailed() {
        when(findings.findById(100L)).thenReturn(Optional.of(finding));
        String source = "https://example.test/long.sh";
        when(webFetch.fetch(source)).thenReturn(
                WebFetchResult.success(source, "", "echo start here", 10, false),
                WebFetchResult.success(source, "", "echo start", 100, true));
        when(webFetch.fetch("https://example.test/down.sh")).thenReturn(WebFetchResult.failure(
                WebFetchResult.Code.WEB_FETCH_HTTP_FAILED, "HTTP 500 【正文内容】 success"));

        var fetched = service.fetchContent(100L, fetchRequest(source));

        assertThat(fetched.truncated()).isTrue();
        assertThat(fetched.content()).isEqualTo("echo start");
        assertThat(service.fetchContent(100L, fetchRequest(source))).isEqualTo(fetched);
        assertThatThrownBy(() -> service.fetchContent(100L, fetchRequest("https://example.test/down.sh")))
                .hasMessage("WEB_FETCH_HTTP_FAILED")
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(400);
                    assertThat(failure.getErrorCode()).isEqualTo("WEB_FETCH_HTTP_FAILED");
                });
        verifyNoInteractions(versions, attempts, tasks);
    }

    @Test
    void invalidSourceNeverReachesTheNetworkEvenOutsideMvc() {
        for (String url : new String[]{null, "", "  ", "x".repeat(4097)}) {
            assertThatThrownBy(() -> service.fetchContent(100L, fetchRequest(url)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            failure -> assertThat(failure.getErrorCode()).isEqualTo("WEB_FETCH_INVALID_URL"));
        }
        verifyNoInteractions(webFetch, versions, attempts, tasks);
    }

    @Test
    @DisplayName("a missing finding is 404 and no outbound request is made")
    void fetchMissingFinding() {
        when(findings.findById(100L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.fetchContent(100L, fetchRequest("https://example.test/fix.sh")))
                .isInstanceOf(BusinessException.class)
                .extracting(failure -> ((BusinessException) failure).getCode())
                .isEqualTo(404);
        verifyNoInteractions(webFetch, versions, attempts, tasks);
    }

    private HostSecurityScriptVersionCreateRequest request(String content) {
        HostSecurityScriptVersionCreateRequest request = new HostSecurityScriptVersionCreateRequest();
        request.setKind(HostSecurityScriptKind.VERIFY);
        request.setContent(content);
        request.setCoverage(HostSecurityScriptCoverage.FINDING);
        request.setPurpose("verify uid");
        request.setPreconditions("root shell");
        request.setImpact("read-only");
        request.setResultContract(java.util.Map.of(
                "0", "issue present", "1", "issue absent", "2", "unknown"));
        return request;
    }

    private HostSecurityScriptFetchRequest fetchRequest(String url) {
        HostSecurityScriptFetchRequest request = new HostSecurityScriptFetchRequest();
        request.setUrl(url);
        return request;
    }

    private HostSecurityScriptVersion version(Long id, int number, String content, boolean active) {
        HostSecurityScriptVersion version = new HostSecurityScriptVersion();
        version.setId(id);
        version.setFindingId(100L);
        version.setKind(HostSecurityScriptKind.VERIFY);
        version.setVersion(number);
        version.setContent(content);
        version.setSha256(sha256(content));
        version.setCoverage(HostSecurityScriptCoverage.FINDING);
        version.setPurpose("verify");
        version.setPreconditions("none");
        version.setImpact("read-only");
        version.setCreatedBy(7L);
        version.setActive(active);
        return version;
    }

    private static Task task(String id) {
        Task task = new Task();
        task.setId(id);
        task.setStatus(1);
        return task;
    }

    private static Job job(String id, String taskId, int status, long generation, Integer exitCode, String output) {
        Job job = new Job();
        job.setId(id);
        job.setTaskId(taskId);
        job.setAgentId("host-1");
        job.setTargetGeneration(generation);
        job.setStatus(status);
        job.setExitCode(exitCode);
        job.setOutput(output);
        return job;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
