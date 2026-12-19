package com.easyshell.server.hostsecurity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.hostsecurity.controller.HostSecurityController;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptApplyState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptExecutionState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptAttemptPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptAttemptVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptExecutionVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptFetchVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptPreviewVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptVersionVO;
import com.easyshell.server.hostsecurity.report.HostSecurityReportService;
import com.easyshell.server.hostsecurity.service.HostSecurityAccess;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.hostsecurity.service.HostSecurityScriptService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUserArgumentResolver;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("H-2 script version/attempt controller — access, 404, 409, paging and execution response")
class HostSecurityScriptControllerTest {

    private final HostSecurityScanService scanService = mock(HostSecurityScanService.class);
    private final HostSecurityFindingService findingService = mock(HostSecurityFindingService.class);
    private final HostSecurityQueryService queryService = mock(HostSecurityQueryService.class);
    private final HostSecurityAccess access = mock(HostSecurityAccess.class);
    private final HostSecurityScriptService scriptService = mock(HostSecurityScriptService.class);
    private final HostSecurityReportService reportService = mock(HostSecurityReportService.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        authenticate(7L);
        User alice = new User();
        alice.setId(7L);
        alice.setUsername("alice");
        alice.setStatus(1);
        when(users.requireActive(7L)).thenReturn(alice);
        User bob = new User();
        bob.setId(8L);
        bob.setUsername("bob");
        bob.setStatus(1);
        when(users.requireActive(8L)).thenReturn(bob);
        HostSecurityFinding finding = finding(100L);
        when(access.requireFinding(eq(100L), any(ActiveUser.class))).thenReturn(finding);
        var controller = new HostSecurityController(scanService, findingService, queryService,
                access, scriptService, reportService);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(new CurrentUserArgumentResolver(users))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("fetch material resolves the finding and never returns a version or attempt")
    void fetchMaterial() throws Exception {
        when(scriptService.fetchContent(eq(100L), any())).thenReturn(new HostSecurityScriptFetchVO(
                "echo fixed", "https://example.test/fix.sh", true));

        mvc.perform(post("/api/v1/security/findings/100/script-versions/fetch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.test/fix.sh\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content").value("echo fixed"))
                .andExpect(jsonPath("$.data.sourceUrl").value("https://example.test/fix.sh"))
                .andExpect(jsonPath("$.data.truncated").value(true))
                .andExpect(jsonPath("$.data.id").doesNotExist());
        verify(access).requireFinding(eq(100L), any(ActiveUser.class));
        verify(scriptService).fetchContent(eq(100L), any());
    }

    @Test
    @DisplayName("fetch rejects invalid URLs and exposes only structured failure codes")
    void fetchRejections() throws Exception {
        for (String body : List.of("{}", "{\"url\":null}", "{\"url\":\"\"}", "{\"url\":\"  \"}",
                "{\"url\":\"" + "x".repeat(4097) + "\"}")) {
            mvc.perform(post("/api/v1/security/findings/100/script-versions/fetch")
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errorCode").value("WEB_FETCH_INVALID_URL"));
        }
        verifyNoInteractions(scriptService);
        when(scriptService.fetchContent(eq(100L), any()))
                .thenThrow(BusinessException.coded(400, "WEB_FETCH_BLOCKED"));

        mvc.perform(post("/api/v1/security/findings/100/script-versions/fetch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"http://127.0.0.1/secret\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("WEB_FETCH_BLOCKED"));
    }

    @Test
    @DisplayName("create version resolves the finding centrally and forwards the actor")
    void createVersion() throws Exception {
        when(scriptService.createVersion(eq(100L), any(), any(ActiveUser.class), eq("127.0.0.1")))
                .thenReturn(versionVO());

        mvc.perform(post("/api/v1/security/findings/100/script-versions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"kind":"VERIFY","content":"id -u\\n","coverage":"FINDING",
                                 "purpose":"confirm uid","resultContract":{"0":"present","1":"absent","2":"unknown"}}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(31))
                .andExpect(jsonPath("$.data.kind").value("VERIFY"))
                .andExpect(jsonPath("$.data.sha256").value("a".repeat(64)));
        verify(access).requireFinding(eq(100L), any(ActiveUser.class));
        verify(scriptService).createVersion(eq(100L), any(), any(ActiveUser.class), eq("127.0.0.1"));
    }

    @Test
    @DisplayName("list and preview return metadata only through the resource check")
    void listAndPreview() throws Exception {
        when(scriptService.versions(100L)).thenReturn(List.of(versionVO()));
        when(access.requireScriptVersion(eq(100L), eq(31L), any(ActiveUser.class))).thenReturn(null);
        when(scriptService.preview(100L, 31L)).thenReturn(new HostSecurityScriptPreviewVO(
                31L, 100L, HostSecurityScriptKind.VERIFY, 1, "a".repeat(64),
                HostSecurityScriptCoverage.FINDING, "purpose", null, null,
                "id -u", null, true));

        mvc.perform(get("/api/v1/security/findings/100/script-versions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].version").value(1));
        mvc.perform(get("/api/v1/security/findings/100/script-versions/31/preview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sha256").value("a".repeat(64)))
                .andExpect(jsonPath("$.data.content").value("id -u"));
        verify(access).requireScriptVersion(eq(100L), eq(31L), any(ActiveUser.class));
    }

    @Test
    @DisplayName("execute returns the existing confirmation and requires an idempotency key")
    void executeReturnsConfirmation() throws Exception {
        TaskDetailVO.Confirmation confirmation = new TaskDetailVO.Confirmation(
                "conf-1", "pending", null, LocalDateTime.now().plusMinutes(15), true);
        when(scriptService.execute(eq(100L), eq(31L), any(), eq("exec-key-1"), any(ActiveUser.class), eq("127.0.0.1")))
                .thenReturn(new HostSecurityScriptExecutionVO(attemptVO(), confirmation));

        mvc.perform(post("/api/v1/security/findings/100/script-versions/31/execute")
                        .header("Idempotency-Key", "exec-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedSha256\":\"" + "a".repeat(64) + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.attempt.executionState").value("PREPARED"))
                .andExpect(jsonPath("$.data.attempt.confirmationId").value("conf-1"))
                .andExpect(jsonPath("$.data.confirmation.status").value("pending"))
                .andExpect(jsonPath("$.data.confirmation.confirmable").value(true));
        verify(access).requireScriptVersion(eq(100L), eq(31L), any(ActiveUser.class));
    }

    @Test
    @DisplayName("a missing Idempotency-Key or a stale hash surfaces 400/409")
    void executeErrors() throws Exception {
        when(scriptService.execute(eq(100L), eq(31L), any(), isNull(), any(ActiveUser.class), any()))
                .thenThrow(new BusinessException(400, "A valid Idempotency-Key header is required"));
        when(scriptService.execute(eq(100L), eq(31L), any(), eq("exec-key-2"), any(ActiveUser.class), any()))
                .thenThrow(new BusinessException(409, "内容已变化，请重新预览"));

        mvc.perform(post("/api/v1/security/findings/100/script-versions/31/execute")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/security/findings/100/script-versions/31/execute")
                        .header("Idempotency-Key", "exec-key-2")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("内容已变化，请重新预览"));
    }

    @Test
    @DisplayName("attempt list pages and detail resolves through HostSecurityAccess")
    void attempts() throws Exception {
        when(scriptService.attempts(100L, 0, 20)).thenReturn(
                new HostSecurityScriptAttemptPageVO(List.of(attemptVO()), 0, 20, 1, 1));
        when(access.requireAttempt(eq(100L), eq(44L), any(ActiveUser.class))).thenReturn(null);
        when(scriptService.attempt(100L, 44L)).thenReturn(attemptVO());

        mvc.perform(get("/api/v1/security/findings/100/attempts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].applyState").value("PENDING"));
        mvc.perform(get("/api/v1/security/findings/100/attempts/44"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.taskId").value("task-1"))
                .andExpect(jsonPath("$.data.jobId").value("job-1"));
        verify(access).requireAttempt(eq(100L), eq(44L), any(ActiveUser.class));
    }

    @Test
    @DisplayName("missing version/attempt is 404 and an unauthenticated call is 401")
    void missingAndUnauthenticated() throws Exception {
        when(access.requireScriptVersion(eq(100L), eq(99L), any(ActiveUser.class)))
                .thenThrow(new BusinessException(404, "SCRIPT_VERSION_NOT_FOUND"));
        when(access.requireAttempt(eq(100L), eq(99L), any(ActiveUser.class)))
                .thenThrow(new BusinessException(404, "SCRIPT_ATTEMPT_NOT_FOUND"));

        mvc.perform(get("/api/v1/security/findings/100/script-versions/99/preview"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/security/findings/100/attempts/99"))
                .andExpect(status().isNotFound());

        SecurityContextHolder.clearContext();
        mvc.perform(get("/api/v1/security/findings/100/script-versions"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/security/findings/100/script-versions/fetch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.test/fix.sh\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("another active account has the same script read/fetch access")
    void anotherAccountCanRead() throws Exception {
        authenticate(8L);
        when(scriptService.versions(100L)).thenReturn(List.of(versionVO()));
        when(scriptService.fetchContent(eq(100L), any())).thenReturn(new HostSecurityScriptFetchVO(
                "echo fixed", "https://example.test/fix.sh", false));
        mvc.perform(get("/api/v1/security/findings/100/script-versions"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/security/findings/100/script-versions/fetch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.test/fix.sh\"}"))
                .andExpect(status().isOk());
        verify(access, atLeastOnce()).requireFinding(eq(100L),
                argThat(user -> user != null && user.id().equals(8L)));
    }

    private static void authenticate(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId, null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"))));
    }

    private static HostSecurityFinding finding(Long id) {
        HostSecurityFinding finding = new HostSecurityFinding();
        finding.setId(id);
        finding.setTitle("uid 0");
        finding.setSeverity(HostSecuritySeverity.MEDIUM);
        finding.setType(HostSecurityFindingType.CONFIGURATION);
        finding.setDisposition(HostSecurityDisposition.OPEN);
        finding.setVersion(2L);
        return finding;
    }

    private static HostSecurityScriptVersionVO versionVO() {
        return new HostSecurityScriptVersionVO(31L, 100L, HostSecurityScriptKind.VERIFY, 1,
                "a".repeat(64), "confirm uid", null, null, HostSecurityScriptCoverage.FINDING,
                null, true, 7L, LocalDateTime.now());
    }

    private static HostSecurityScriptAttemptVO attemptVO() {
        return new HostSecurityScriptAttemptVO(44L, 100L, 2L, 31L, "a".repeat(64),
                "host-1", 3L, "task-1", "job-1", "conf-1",
                HostSecurityScriptExecutionState.PREPARED, null, null,
                null, null, HostSecurityScriptApplyState.PENDING, LocalDateTime.now());
    }
}
