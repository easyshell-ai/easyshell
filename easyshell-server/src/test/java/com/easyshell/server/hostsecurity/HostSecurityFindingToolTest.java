package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.HostSecurityFindingTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.InvestigationRef;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingCommand;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingSummaryVO;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingUpsertResult;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.tool.ToolCallback;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("H-1 finding AI tool — bounded reads and scan-bound writes")
class HostSecurityFindingToolTest {

    private final HostSecurityFindingService findingService = mock(HostSecurityFindingService.class);
    private final HostSecurityQueryService queryService = mock(HostSecurityQueryService.class);
    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityFindingRepository findingRepository = mock(HostSecurityFindingRepository.class);
    private final HostSecurityObservationRepository observations = mock(HostSecurityObservationRepository.class);
    private final HostSecurityStateEventRepository stateEvents = mock(HostSecurityStateEventRepository.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);

    private final HostSecurityFindingTool tool = new HostSecurityFindingTool(findingService, queryService,
            scans, findingRepository, observations, stateEvents, sessions, users,
            new SensitiveDataFilter(), new ObjectMapper().findAndRegisterModules());

    private final AiToolContext context = new AiToolContext(7L, "127.0.0.1", "session-1",
            new AiToolContext.Global()).withLinks(ChatSessionLinks.forScan(
                    new InvestigationRef(11, 7, HostSecurityScanType.MANUAL, null, null)));
    private HostSecurityScan scan;

    @BeforeEach
    void setup() {
        User user = new User();
        user.setId(7L);
        user.setUsername("alice");
        user.setStatus(1);
        when(users.requireActive(7L)).thenReturn(user);
        when(sessions.findById("session-1")).thenReturn(Optional.of(session("session-1", null)));
        scan = scan(11L, HostSecurityScanStatus.RUNNING);
        when(scans.sessionBindings("session-1")).thenReturn(List.of(scan));
    }

    @Test
    @DisplayName("list is read-only, uses the session actor and caps page size")
    void listIsBounded() {
        var summary = summary(100L, "Suspicious process");
        when(queryService.findings("HIGH", "OPEN", "host-1", "nginx", null, 0, 50))
                .thenReturn(new HostSecurityFindingPageVO(List.of(summary), 0, 50, 1, 1));

        String result = invoke(read("listSecurityFindings"),
                "{\"severity\":\"HIGH\",\"status\":\"OPEN\",\"host\":\"host-1\",\"keyword\":\"nginx\",\"page\":0,\"size\":1000}");

        assertThat(result).contains("Suspicious process");
        verify(queryService).findings("HIGH", "OPEN", "host-1", "nginx", null, 0, 50);
        verifyNoInteractions(findingService);
    }

    @Test
    @DisplayName("get returns bounded detail and never returns scripts or full evidence")
    void getIsBoundedAndOmitsScripts() {
        HostSecurityFinding finding = finding(100L);
        finding.setDescription("d".repeat(6_000));
        finding.setVerificationJson("{\"script\":\"rm -rf /secret\"}");
        finding.setRemediationJson("{\"script\":\"curl evil.example\"}");
        when(findingRepository.findById(100L)).thenReturn(Optional.of(finding));

        List<HostSecurityObservation> recent = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            HostSecurityObservation observation = new HostSecurityObservation();
            observation.setId((long) (200 + i));
            observation.setSource(HostSecurityObservationSource.AI);
            observation.setEvidenceSummary("e".repeat(5_000));
            observation.setObservedAt(LocalDateTime.now());
            observation.setReceivedAt(LocalDateTime.now());
            observation.setFindingRevision(1L);
            recent.add(observation);
        }
        when(observations.findTop5ByFindingIdOrderByReceivedAtDescIdDesc(100L)).thenReturn(recent);
        HostSecurityStateEvent event = new HostSecurityStateEvent();
        event.setId(300L);
        event.setFromDisposition(HostSecurityDisposition.OPEN);
        event.setToDisposition(HostSecurityDisposition.ACCEPTED);
        event.setSource(HostSecurityObservationSource.USER);
        event.setReason("r".repeat(5_000));
        event.setCreatedAt(LocalDateTime.now());
        when(stateEvents.findTop10ByFindingIdOrderByCreatedAtDescIdAsc(100L)).thenReturn(List.of(event));

        String result = invoke(read("getSecurityFinding"), "{\"id\":100}");

        assertThat(result).contains("\"id\":100", "\"hasVerification\":true", "\"hasRemediation\":true");
        assertThat(result).doesNotContain("rm -rf /secret", "curl evil.example",
                "d".repeat(4_001), "e".repeat(1_001), "r".repeat(1_001));
        assertThat(count(result, "evidenceSummary")).isEqualTo(5);
    }

    @Test
    @DisplayName("get rejects a missing finding without leaking repository details")
    void getMissingFindingIsRejected() {
        when(findingRepository.findById(99L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> invoke(read("getSecurityFinding"), "{\"id\":99}"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("FINDING_NOT_FOUND");
    }

    @Test
    @DisplayName("createOrUpdate injects actor and scan and records the server tool call id")
    void createInjectsServerContext() {
        HostSecurityFinding finding = finding(100L);
        when(findingService.createOrUpdate(any())).thenReturn(
                new HostSecurityFindingUpsertResult(finding, 200L, true));

        String result = invoke(write("createOrUpdateSecurityFinding"), """
                {"title":"Suspicious process","description":"Process matched","severity":"HIGH",
                 "type":"SUSPICIOUS_BEHAVIOR","confidence":"LIKELY","agentId":"host-1",
                 "location":"/usr/bin/example","evidenceSummary":"ps output matched",
                 "evidenceTaskId":"task-1","jobId":"job-1","findingKey":"process:example",
                 "verification":{"purpose":"check identity"},"remediation":{"action":"review"},
                 "references":[{"label":"CVE","url":"https://example.test/cve","note":"context"}]}
                """);

        ArgumentCaptor<HostSecurityFindingCommand> command = ArgumentCaptor.forClass(HostSecurityFindingCommand.class);
        verify(findingService).createOrUpdate(command.capture());
        assertThat(command.getValue().actorUserId()).isEqualTo(7L);
        assertThat(command.getValue().scanId()).isEqualTo(11L);
        assertThat(command.getValue().agentId()).isEqualTo("host-1");
        assertThat(command.getValue().source()).isEqualTo(HostSecurityObservationSource.AI);
        assertThat(command.getValue().toolCallId()).isEqualTo("call-1");
        assertThat(command.getValue().evidenceTaskId()).isEqualTo("task-1");
        assertThat(command.getValue().jobId()).isEqualTo("job-1");
        assertThat(command.getValue().findingKey()).isEqualTo("process:example");
        assertThat(result).contains("\"findingId\":100", "\"created\":true", "\"observationId\":200");
    }

    @Test
    void anUnboundContextCannotAcquireTheCurrentInvestigationsWrites() {
        var ordinary = new AiToolContext(7L, "127.0.0.1", "session-1", new AiToolContext.Global());
        assertThat(tool.writeCallbacks(ordinary)).isEmpty();
        assertThat(tool.writeCallbacks(ordinary.withLinks(new ChatSessionLinks(null, null, true)))).isEmpty();
    }

    @Test
    void retainedSummaryCannotReadOrWriteAReplacementInvestigation() {
        var read = write("getInvestigationSummary");
        var save = write("summarizeSecurityInvestigation");
        assertThat(invoke(read, "{}")).contains("\"scanId\":11");
        var replacement = scan(12L, HostSecurityScanStatus.RUNNING);
        when(scans.sessionBindings("session-1")).thenReturn(List.of(replacement));
        assertThatThrownBy(() -> invoke(read, "{}")).hasMessageContaining("SCAN_NOT_FOUND");
        assertThatThrownBy(() -> invoke(save, "{\"summary\":\"updated\",\"reason\":\"revision\"}"))
                .hasMessageContaining("SCAN_NOT_FOUND");
        assertThat(tool.writeCallbacks(context)).isEmpty();
        verifyNoInteractions(findingService);
    }

    @Test
    void planningCanOnlySubmitTheActiveScheduledConclusion() {
        var plan = context.withExecutionMode(com.easyshell.server.ai.context.ChatExecutionMode.PLAN);
        assertThat(tool.planningSummaryCallbacks(plan)).isEmpty();
        scan.setScanType(HostSecurityScanType.SCHEDULED);
        scan.setScheduledTaskId(5L);
        scan.setOccurrenceId("occurrence");
        scan.setDefinitionSnapshotJson("{\"securityPolicy\":{\"executionMode\":\"PLAN\"}}");
        assertThat(tool.planningSummaryCallbacks(plan)).isEmpty();
        plan = plan.withLinks(ChatSessionLinks.forScan(
                new InvestigationRef(11, 7, HostSecurityScanType.SCHEDULED, 5L, "occurrence")));
        var callbacks = tool.planningSummaryCallbacks(plan);
        assertThat(callbacks).extracting(callback -> callback.getToolDefinition().name())
                .containsExactlyInAnyOrder("getInvestigationSummary", "summarizeSecurityInvestigation");
        assertThat(tool.writeCallbacks(plan)).isEmpty();
        assertThat(tool.scriptCallbacks(plan)).isEmpty();
        scan.setStatus(HostSecurityScanStatus.PARTIAL);
        var save = Arrays.stream(callbacks).filter(callback -> callback.getToolDefinition().name()
                .equals("summarizeSecurityInvestigation")).findFirst().orElseThrow();
        assertThatThrownBy(() -> invoke(save, "{\"summary\":\"Read-only conclusion\",\"reason\":\"PLAN assessment\"}"))
                .hasMessageContaining("SCAN_NOT_FOUND");
        verifyNoInteractions(findingService);
    }

    @Test
    @DisplayName("no active scan hides writes and a stale callback fails with the business message")
    void noScanIsRejected() {
        when(scans.sessionBindings("session-1")).thenReturn(List.of());
        assertThat(tool.writeCallbacks(context)).isEmpty();
        assertThat(tool.readCallbacks(context)).hasSize(2);

        when(scans.sessionBindings("session-1")).thenReturn(List.of(scan));
        ToolCallback callback = write("createOrUpdateSecurityFinding");
        when(scans.sessionBindings("session-1")).thenReturn(List.of());

        assertThatThrownBy(() -> invoke(callback, createJson("LOW", "INFORMATION", null)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("先发起安全扫描");
        verifyNoInteractions(findingService);
    }

    @Test
    @DisplayName("even informational findings require evidence")
    void informationalFindingsRequireEvidence() {
        assertThatThrownBy(() -> invoke(write("createOrUpdateSecurityFinding"),
                createJson("LOW", "INFORMATION", null)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("EVIDENCE_TASK_REQUIRED");
        verifyNoInteractions(findingService);
    }

    @Test
    @DisplayName("service evidence-task validation is not bypassed")
    void evidenceTaskValidationPropagates() {
        when(findingService.createOrUpdate(any()))
                .thenThrow(new BusinessException(400, "EVIDENCE_TASK_NOT_ELIGIBLE"));

        assertThatThrownBy(() -> invoke(write("createOrUpdateSecurityFinding"),
                createJson("HIGH", "SUSPICIOUS_BEHAVIOR", "task-outside-target")))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("EVIDENCE_TASK_NOT_ELIGIBLE");
    }

    @Test
    @DisplayName("delegated child sessions receive no callbacks and cannot invoke a stale callback")
    void delegatedChildIsDenied() {
        AiToolContext child = new AiToolContext(7L, "127.0.0.1", "child-1", new AiToolContext.Global());
        when(sessions.findById("child-1")).thenReturn(Optional.of(session("child-1", "session-1")));
        assertThat(tool.readCallbacks(child)).isEmpty();
        assertThat(tool.writeCallbacks(child)).isEmpty();

        ToolCallback callback = read("getSecurityFinding");
        when(sessions.findById("session-1")).thenReturn(Optional.of(session("session-1", "parent")));
        assertThatThrownBy(() -> invoke(callback, "{\"id\":100}"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("SECURITY_TOOL_DELEGATED_SESSION_DENIED");
    }

    @Test
    @DisplayName("model cannot smuggle actor, scan or generation fields into a tool call")
    void modelCannotInjectServerFields() {
        for (String extra : List.of("\"scanId\":999", "\"actorUserId\":8", "\"generation\":99",
                "\"source\":\"USER\"", "\"sessionId\":\"other\"")) {
            String json = createJson("HIGH", "SUSPICIOUS_BEHAVIOR", "task-1")
                    .replace("}", "," + extra + "}");
            assertThatThrownBy(() -> invoke(write("createOrUpdateSecurityFinding"), json))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("Invalid security tool arguments");
        }
        assertThatThrownBy(() -> invoke(read("listSecurityFindings"), "{\"host\":\"host-1\",\"scanId\":999}"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Invalid security tool arguments");
        verifyNoInteractions(findingService);
    }

    private ToolCallback read(String name) {
        return Arrays.stream(tool.readCallbacks(context))
                .filter(callback -> callback.getToolDefinition().name().equals(name))
                .findFirst().orElseThrow();
    }

    private ToolCallback write(String name) {
        return Arrays.stream(tool.writeCallbacks(context))
                .filter(callback -> callback.getToolDefinition().name().equals(name))
                .findFirst().orElseThrow();
    }

    private static String invoke(ToolCallback callback, String json) {
        return ServerToolInvocation.call("call-1", () -> callback.call(json));
    }

    private static String createJson(String severity, String type, String evidenceTaskId) {
        String task = evidenceTaskId == null ? "" : ",\"evidenceTaskId\":\"" + evidenceTaskId + "\"";
        return "{\"title\":\"Finding\",\"description\":\"Observed\",\"severity\":\"" + severity
                + "\",\"type\":\"" + type + "\",\"confidence\":\"LIKELY\",\"agentId\":\"host-1\""
                + ",\"evidenceSummary\":\"bounded evidence\"" + task + "}";
    }

    private static int count(String value, String needle) {
        int count = 0;
        int index = 0;
        while ((index = value.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    private static AiChatSession session(String id, String parent) {
        AiChatSession session = new AiChatSession();
        session.setId(id);
        session.setUserId(7L);
        session.setParentSessionId(parent);
        session.setTitle("session");
        return session;
    }

    private static HostSecurityScan scan(Long id, HostSecurityScanStatus status) {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(id);
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setActorUserId(7L);
        scan.setAiSessionId("session-1");
        scan.setActiveSessionId("session-1");
        scan.setStatus(status);
        return scan;
    }

    private static HostSecurityFinding finding(Long id) {
        HostSecurityFinding finding = new HostSecurityFinding();
        finding.setId(id);
        finding.setAgentId("host-1");
        finding.setGeneration(3L);
        finding.setSeverity(HostSecuritySeverity.HIGH);
        finding.setType(HostSecurityFindingType.SUSPICIOUS_BEHAVIOR);
        finding.setConfidence(HostSecurityConfidence.LIKELY);
        finding.setDisposition(HostSecurityDisposition.OPEN);
        finding.setTitle("Suspicious process");
        finding.setFirstSeenAt(LocalDateTime.now());
        finding.setLastSeenAt(LocalDateTime.now());
        finding.setVersion(1L);
        return finding;
    }

    private static HostSecurityFindingSummaryVO summary(Long id, String title) {
        return new HostSecurityFindingSummaryVO(id, "f".repeat(64), "host-1", 3L, null, null,
                HostSecuritySeverity.HIGH, HostSecurityFindingType.SUSPICIOUS_BEHAVIOR,
                HostSecurityConfidence.LIKELY, HostSecurityDisposition.OPEN, title,
                LocalDateTime.now(), LocalDateTime.now(), null, null, 1L);
    }
}
