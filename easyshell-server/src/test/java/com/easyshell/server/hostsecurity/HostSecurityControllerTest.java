package com.easyshell.server.hostsecurity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.hostsecurity.controller.HostSecurityController;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingDetailVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityOverviewVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanSummaryVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanVO;
import com.easyshell.server.hostsecurity.report.HostSecurityReportService;
import com.easyshell.server.hostsecurity.service.HostSecurityAccess;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.hostsecurity.service.HostSecurityScriptService;
import com.easyshell.server.model.entity.User;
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
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("H-1 security controller — read access, filters, disposition and 404")
class HostSecurityControllerTest {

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
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(7L, null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"))));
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
    @DisplayName("authenticated account can create a scan with Idempotency-Key")
    void createScan() throws Exception {
        HostSecurityScan scan = scan(11L);
        when(scanService.create(any(), eq("scan-submission-key-0001"), any(ActiveUser.class), anyString()))
                .thenReturn(scan);
        when(queryService.scanDetail(scan)).thenReturn(scanVO(scan));

        mvc.perform(post("/api/v1/security/scans")
                        .header("Idempotency-Key", "scan-submission-key-0001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"aiSessionId":"session-1","objective":"Investigate","targetAgentIds":["host-1"]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(11))
                .andExpect(jsonPath("$.data.aiSessionId").value("session-1"))
                .andExpect(jsonPath("$.data.status").value("PENDING"));

        verify(scanService).create(any(), eq("scan-submission-key-0001"), any(ActiveUser.class), anyString());
    }

    @Test
    @DisplayName("missing Idempotency-Key surfaces the service's 400")
    void missingIdempotencyKey() throws Exception {
        when(scanService.create(any(), nullable(String.class), any(ActiveUser.class), anyString()))
                .thenThrow(new BusinessException(400, "A valid Idempotency-Key header is required"));

        mvc.perform(post("/api/v1/security/scans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"aiSessionId":"session-1","objective":"Investigate","targetAgentIds":["host-1"]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    @DisplayName("unauthenticated controller access is 401 at the resolver layer")
    void unauthenticatedIs401AtControllerLayer() throws Exception {
        SecurityContextHolder.clearContext();

        mvc.perform(get("/api/v1/security/overview"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(queryService);
    }

    @Test
    @DisplayName("another valid account has the same read access")
    void anotherValidAccountCanRead() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(8L, null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"))));
        when(queryService.findings(isNull(), isNull(), isNull(), isNull(), isNull(), eq(0), eq(20)))
                .thenReturn(new HostSecurityFindingPageVO(List.of(), 0, 20, 0, 0));

        mvc.perform(get("/api/v1/security/findings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0));
        verify(access).requireUser(argThat(user -> user != null && user.id().equals(8L)));
    }

    @Test
    @DisplayName("finding list forwards severity/status/host/keyword/scan/page filters")
    void findingListFiltersAndPaging() throws Exception {
        when(queryService.findings("HIGH", "OPEN", "host-1", "nginx", 3L, 2, 500))
                .thenReturn(new HostSecurityFindingPageVO(List.of(), 2, 200, 0, 0));

        mvc.perform(get("/api/v1/security/findings")
                        .param("severity", "HIGH")
                        .param("status", "OPEN")
                        .param("host", "host-1")
                        .param("keyword", "nginx")
                        .param("scanId", "3")
                        .param("page", "2")
                        .param("size", "500"))
                .andExpect(status().isOk());
        verify(queryService).findings("HIGH", "OPEN", "host-1", "nginx", 3L, 2, 500);
    }

    @Test
    @DisplayName("scan list returns a bounded summary page to any active account")
    void listScans() throws Exception {
        when(queryService.scans(null, 0, 20)).thenReturn(new HostSecurityScanPageVO(
                List.of(scanSummary()), 0, 20, 1, 1));

        mvc.perform(get("/api/v1/security/scans"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].id").value(11))
                .andExpect(jsonPath("$.data.items[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.items[0].targetCount").value(2))
                .andExpect(jsonPath("$.data.items[0].findingCount").value(3))
                .andExpect(jsonPath("$.data.total").value(1));
        verify(access).requireUser(any(ActiveUser.class));
        verify(queryService).scans(null, 0, 20);
    }

    @Test
    @DisplayName("scan list forwards status and paging and accepts an empty page")
    void listScansFiltersAndEmpty() throws Exception {
        when(queryService.scans("COMPLETED", 2, 500)).thenReturn(new HostSecurityScanPageVO(
                List.of(), 2, 200, 0, 0));

        mvc.perform(get("/api/v1/security/scans")
                        .param("status", "COMPLETED")
                        .param("page", "2")
                        .param("size", "500"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0))
                .andExpect(jsonPath("$.data.total").value(0));
        verify(queryService).scans("COMPLETED", 2, 500);
    }

    @Test
    @DisplayName("invalid scan status surfaces the query service's 400")
    void listScansInvalidStatus() throws Exception {
        when(queryService.scans(eq("BOGUS"), anyInt(), anyInt()))
                .thenThrow(new BusinessException(400, "Unsupported status filter"));

        mvc.perform(get("/api/v1/security/scans").param("status", "BOGUS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    @DisplayName("scan detail resolves through HostSecurityAccess")
    void scanDetail() throws Exception {
        HostSecurityScan scan = scan(11L);
        when(access.requireScan(eq(11L), any(ActiveUser.class))).thenReturn(scan);
        when(queryService.scanDetail(scan)).thenReturn(scanVO(scan));

        mvc.perform(get("/api/v1/security/scans/11"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(11));
        verify(access).requireScan(eq(11L), any(ActiveUser.class));
    }

    @Test
    @DisplayName("scan actor can finish with COMPLETED or CANCELLED")
    void finishScan() throws Exception {
        HostSecurityScan scan = scan(11L);
        HostSecurityScan finished = scan(11L);
        finished.setStatus(HostSecurityScanStatus.COMPLETED);
        when(access.requireScan(eq(11L), any(ActiveUser.class))).thenReturn(scan);
        when(scanService.finish(eq(11L), any(ActiveUser.class), eq(HostSecurityScanStatus.COMPLETED), anyString()))
                .thenReturn(finished);
        when(queryService.scanDetail(finished)).thenReturn(scanVO(finished));

        mvc.perform(post("/api/v1/security/scans/11/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"COMPLETED"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMPLETED"));
        verify(scanService).finish(eq(11L), any(ActiveUser.class),
                eq(HostSecurityScanStatus.COMPLETED), anyString());
    }

    @Test
    @DisplayName("another account cannot finish someone else's scan")
    void finishRequiresScanActor() throws Exception {
        when(access.requireScan(eq(11L), any(ActiveUser.class))).thenReturn(scan(11L));
        when(scanService.finish(eq(11L), any(ActiveUser.class), eq(HostSecurityScanStatus.CANCELLED), anyString()))
                .thenThrow(new BusinessException(403, "SCAN_ACTOR_MISMATCH"));

        mvc.perform(post("/api/v1/security/scans/11/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"CANCELLED"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    @DisplayName("finishing a terminal scan is a 409 and invalid status is a 400")
    void finishConflicts() throws Exception {
        when(access.requireScan(eq(11L), any(ActiveUser.class))).thenReturn(scan(11L));
        when(scanService.finish(eq(11L), any(ActiveUser.class), eq(HostSecurityScanStatus.COMPLETED), anyString()))
                .thenThrow(new BusinessException(409, "SCAN_ALREADY_FINISHED"));

        mvc.perform(post("/api/v1/security/scans/11/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"COMPLETED"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));

        mvc.perform(post("/api/v1/security/scans/11/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"DONE"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    @DisplayName("missing scan is a 404")
    void missingScanIs404() throws Exception {
        when(access.requireScan(eq(99L), any(ActiveUser.class)))
                .thenThrow(new BusinessException(404, "SCAN_NOT_FOUND"));

        mvc.perform(get("/api/v1/security/scans/99"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    @DisplayName("finding detail returns observations and state events")
    void findingDetail() throws Exception {
        HostSecurityFinding finding = finding(100L);
        when(access.requireFinding(eq(100L), any(ActiveUser.class))).thenReturn(finding);
        when(queryService.findingDetail(finding)).thenReturn(detail(finding));

        mvc.perform(get("/api/v1/security/findings/100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(100))
                .andExpect(jsonPath("$.data.severity").value("LOW"))
                .andExpect(jsonPath("$.data.type").value("INFORMATION"))
                .andExpect(jsonPath("$.data.verification").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.remediation").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.references").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.observations.length()").value(0));
    }

    @Test
    @DisplayName("user disposition requires actor, reason and expectedVersion and returns new version")
    void disposeFinding() throws Exception {
        HostSecurityFinding finding = finding(100L);
        when(access.requireFinding(eq(100L), any(ActiveUser.class))).thenReturn(finding);
        when(findingService.dispose(eq(100L), any(), any(ActiveUser.class), eq("127.0.0.1"))).thenReturn(finding);
        when(queryService.findingDetail(finding)).thenReturn(detail(finding));

        mvc.perform(post("/api/v1/security/findings/100/disposition")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"disposition":"ACCEPTED","reason":"business accepted","expectedVersion":2}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(100));

        verify(findingService).dispose(eq(100L), argThat(request ->
                        "ACCEPTED".equals(request.getDisposition())
                                && "business accepted".equals(request.getReason())
                                && Long.valueOf(2L).equals(request.getExpectedVersion())),
                any(ActiveUser.class), eq("127.0.0.1"));
    }

    @Test
    @DisplayName("finishing a missing scan is a 404")
    void finishMissingScanIs404() throws Exception {
        when(access.requireScan(eq(99L), any(ActiveUser.class)))
                .thenThrow(new BusinessException(404, "SCAN_NOT_FOUND"));

        mvc.perform(post("/api/v1/security/scans/99/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"CANCELLED"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    @DisplayName("missing finding is a 404")
    void missingFindingIs404() throws Exception {
        when(access.requireFinding(eq(99L), any(ActiveUser.class)))
                .thenThrow(new BusinessException(404, "FINDING_NOT_FOUND"));

        mvc.perform(get("/api/v1/security/findings/99"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("overview totals are available to any active account")
    void overview() throws Exception {
        when(queryService.overview()).thenReturn(new HostSecurityOverviewVO(3, 2, 1,
                Map.of("HIGH", 1L, "MEDIUM", 1L, "LOW", 1L),
                Map.of("OPEN", 2L, "RESOLVED", 1L)));

        mvc.perform(get("/api/v1/security/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalFindings").value(3))
                .andExpect(jsonPath("$.data.unresolvedFindings").value(2))
                .andExpect(jsonPath("$.data.bySeverity.LOW").value(1));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"/api/v1/security/scans/11/start", "/api/v1/security/scans/11/stop"})
    @DisplayName("start/stop path endpoints enforce 401 unauthenticated, 403 disabled account, and 404 missing scan")
    void startAndStopEnforceAuthActiveUserAnd404(String path) throws Exception {
        // 1) Controller layer without ActiveUser -> 401
        SecurityContextHolder.clearContext();
        mvc.perform(post(path))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        // 2) Disabled account -> 403 from CurrentUserArgumentResolver
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(999L, null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"))));
        when(users.requireActive(999L)).thenThrow(new BusinessException(403, "Account disabled"));
        mvc.perform(post(path))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));

        // 3) Missing scan -> 404 from centralized HostSecurityAccess
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(7L, null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"))));
        when(access.requireScan(eq(11L), any(ActiveUser.class)))
                .thenThrow(new BusinessException(404, "SCAN_NOT_FOUND"));
        mvc.perform(post(path))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    @DisplayName("start requires scan actor and fail-closes on target generation mismatch; stop allows any active account")
    void startActorAndGenerationRulesVsSharedStop() throws Exception {
        HostSecurityScan scan = scan(11L);
        when(access.requireScan(eq(11L), any(ActiveUser.class))).thenReturn(scan);

        // Another valid account (bob=8L): rejected on start (403), allowed on stop (200)
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(8L, null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"))));
        when(scanService.start(eq(11L), argThat(u -> u != null && u.id().equals(8L)), anyString()))
                .thenThrow(new BusinessException(403, "SCAN_ACTOR_MISMATCH"));
        mvc.perform(post("/api/v1/security/scans/11/start"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));

        HostSecurityScan cancelled = scan(11L);
        cancelled.setStatus(HostSecurityScanStatus.CANCELLED);
        when(scanService.stop(eq(11L), argThat(u -> u != null && u.id().equals(8L)), anyString()))
                .thenReturn(cancelled);
        when(queryService.scanDetail(cancelled)).thenReturn(scanVO(cancelled));
        mvc.perform(post("/api/v1/security/scans/11/stop"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));

        // Scan actor (alice=7L) with target generation mismatch on start -> 409 fail-closed
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(7L, null,
                        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER"))));
        when(scanService.start(eq(11L), argThat(u -> u != null && u.id().equals(7L)), anyString()))
                .thenThrow(new BusinessException(409, "TARGET_GENERATION_CHANGED: host-1"));
        mvc.perform(post("/api/v1/security/scans/11/start"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));
    }

    private static HostSecurityScanSummaryVO scanSummary() {
        return new HostSecurityScanSummaryVO(11L, HostSecurityScanType.MANUAL, 7L,
                HostSecurityScanStatus.COMPLETED, "NOT_STARTED",
                LocalDateTime.now().minusMinutes(5), LocalDateTime.now().minusMinutes(4),
                LocalDateTime.now(), 2L, 3L);
    }

    private static HostSecurityScan scan(Long id) {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(id);
        scan.setAiSessionId("session-1");
        scan.setActorUserId(7L);
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setStatus(HostSecurityScanStatus.PENDING);
        scan.setCoverage("NOT_STARTED");
        scan.setVersion(0L);
        return scan;
    }

    private static HostSecurityScanVO scanVO(HostSecurityScan scan) {
        return HostSecurityScanVO.builder().id(scan.getId()).scanType(scan.getScanType())
                .actorUserId(scan.getActorUserId()).aiSessionId(scan.getAiSessionId())
                .status(scan.getStatus()).coverage(scan.getCoverage()).targets(List.of())
                .version(scan.getVersion()).build();
    }

    private static HostSecurityFinding finding(Long id) {
        HostSecurityFinding finding = new HostSecurityFinding();
        finding.setId(id);
        finding.setTitle("Listening port");
        finding.setSeverity(HostSecuritySeverity.LOW);
        finding.setType(com.easyshell.server.hostsecurity.model.HostSecurityFindingType.INFORMATION);
        finding.setDisposition(HostSecurityDisposition.OPEN);
        finding.setVersion(2L);
        finding.setCreatedBy(7L);
        finding.setFirstSeenAt(LocalDateTime.now());
        finding.setLastSeenAt(LocalDateTime.now());
        return finding;
    }

    private static HostSecurityFindingDetailVO detail(HostSecurityFinding finding) {
        return HostSecurityFindingDetailVO.builder().id(finding.getId()).title(finding.getTitle())
                .severity(finding.getSeverity()).type(finding.getType()).disposition(finding.getDisposition())
                .version(finding.getVersion()).observations(List.of()).stateEvents(List.of()).build();
    }
}
