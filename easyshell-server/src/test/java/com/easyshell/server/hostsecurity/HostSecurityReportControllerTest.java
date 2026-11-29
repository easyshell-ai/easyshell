package com.easyshell.server.hostsecurity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.exception.GlobalExceptionHandler;
import com.easyshell.server.hostsecurity.controller.HostSecurityController;
import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityReportDetailVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityReportVO;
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
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("H-4 report controller — generate/list/detail/download, 404 and no-store headers")
class HostSecurityReportControllerTest {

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
    @DisplayName("POST generates a report and returns its detail metadata")
    void generateReport() throws Exception {
        HostSecurityScan scan = scan(42L);
        HostSecurityReport report = report(10L, HostSecurityReportStatus.READY);
        when(access.requireScan(eq(42L), any(ActiveUser.class))).thenReturn(scan);
        when(reportService.generate(eq(scan), any(ActiveUser.class), any(), eq(false)))
                .thenReturn(report);

        mvc.perform(post("/api/v1/security/scans/42/reports"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(10))
                .andExpect(jsonPath("$.data.scanId").value(42))
                .andExpect(jsonPath("$.data.reportVersion").value(1))
                .andExpect(jsonPath("$.data.status").value("READY"))
                .andExpect(jsonPath("$.data.downloadable").value(true));

        verify(reportService).generate(eq(scan), any(ActiveUser.class), any(), eq(false));
    }

    @Test
    @DisplayName("an explicit supplement request asks the service for a new version")
    void explicitSupplement() throws Exception {
        HostSecurityScan scan = scan(42L);
        HostSecurityReport report = report(11L, HostSecurityReportStatus.READY);
        report.setReportVersion(2);
        when(access.requireScan(eq(42L), any(ActiveUser.class))).thenReturn(scan);
        when(reportService.generate(eq(scan), any(ActiveUser.class), any(), eq(true)))
                .thenReturn(report);

        mvc.perform(post("/api/v1/security/scans/42/reports")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"supplement\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reportVersion").value(2));

        verify(reportService).generate(eq(scan), any(ActiveUser.class), any(), eq(true));
    }

    @Test
    @DisplayName("GET scan reports and GET report detail expose bounded metadata and immutable snapshot")
    void listAndDetail() throws Exception {
        HostSecurityScan scan = scan(42L);
        HostSecurityReport report = report(10L, HostSecurityReportStatus.READY);
        when(access.requireScan(eq(42L), any(ActiveUser.class))).thenReturn(scan);
        when(reportService.list(42L)).thenReturn(List.of(HostSecurityReportVO.from(report)));
        ObjectMapper json = new ObjectMapper();
        when(access.requireReport(eq(10L), any(ActiveUser.class))).thenReturn(report);
        when(reportService.detail(report)).thenReturn(HostSecurityReportDetailVO.from(report,
                json.readTree(report.getSnapshotJson())));

        mvc.perform(get("/api/v1/security/scans/42/reports"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(10))
                .andExpect(jsonPath("$.data[0].snapshotSha256").value("a".repeat(64)));

        mvc.perform(get("/api/v1/security/reports/10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(10))
                .andExpect(jsonPath("$.data.snapshotSha256").value("a".repeat(64)));
        assertThat(reportService.detail(report)).isNotNull();
    }

    @Test
    @DisplayName("download returns application/pdf, attachment name, no-store and exact bytes")
    void download() throws Exception {
        HostSecurityReport report = report(10L, HostSecurityReportStatus.READY);
        byte[] pdf = "%PDF-1.7 report".getBytes(StandardCharsets.UTF_8);
        when(access.requireReport(eq(10L), any(ActiveUser.class))).thenReturn(report);
        when(reportService.download(eq(report), any(ActiveUser.class), any()))
                .thenReturn(new HostSecurityReportService.Download(
                        "security-report-42-v1.pdf", pdf));

        mvc.perform(get("/api/v1/security/reports/10/download"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_PDF))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("security-report-42-v1.pdf")))
                .andExpect(content().bytes(pdf));
    }

    @Test
    @DisplayName("unknown report is 404 and a non-ready report is 409")
    void notFoundAndNotReady() throws Exception {
        when(access.requireReport(eq(99L), any(ActiveUser.class)))
                .thenThrow(new BusinessException(404, "REPORT_NOT_FOUND"));
        mvc.perform(get("/api/v1/security/reports/99"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/security/reports/99/download"))
                .andExpect(status().isNotFound());

        HostSecurityReport pending = report(10L, HostSecurityReportStatus.PENDING);
        when(access.requireReport(eq(10L), any(ActiveUser.class))).thenReturn(pending);
        when(reportService.download(eq(pending), any(ActiveUser.class), any()))
                .thenThrow(new BusinessException(409, "REPORT_NOT_READY"));
        mvc.perform(get("/api/v1/security/reports/10/download"))
                .andExpect(status().isConflict());
    }

    private static HostSecurityScan scan(long id) {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(id);
        return scan;
    }

    private static HostSecurityReport report(long id, HostSecurityReportStatus status) {
        HostSecurityReport report = new HostSecurityReport();
        report.setId(id);
        report.setScanId(42L);
        report.setReportVersion(1);
        report.setStatus(status);
        report.setSnapshotSha256("a".repeat(64));
        report.setRendererVersion("h4-pdfbox-2.0.37-1");
        report.setMime("application/pdf");
        report.setSizeBytes(17L);
        report.setFileKey("scan-42-v1.pdf");
        report.setPdfSha256("b".repeat(64));
        report.setCreatedAt(LocalDateTime.of(2026, 11, 22, 10, 0));
        report.setSnapshotJson("{\"schemaVersion\":1,\"report\":{\"version\":1},"
                + "\"scan\":{\"id\":42},\"summary\":{},\"targets\":[],\"findings\":[],"
                + "\"limitations\":[]}");
        return report;
    }
}
