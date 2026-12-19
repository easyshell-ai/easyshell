package com.easyshell.server.workflow.controller;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.vo.WorkflowApprovalVO;
import com.easyshell.server.repository.WorkflowApprovalRepository;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.workflow.service.WorkflowApiPresenter;
import com.easyshell.server.workflow.service.WorkflowApiPresenter.RestrictedApprovalSummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class WorkflowApprovalListsTest {
    private static final ActiveUser USER = new ActiveUser(7L, "reader");
    private final WorkflowApprovalRepository approvals = mock(WorkflowApprovalRepository.class);
    private final WorkflowRunRepository runs = mock(WorkflowRunRepository.class);
    private final WorkflowRepository workflows = mock(WorkflowRepository.class);
    private final WorkflowAccess access = spy(new WorkflowAccess(workflows, runs, null));
    private final SensitiveDataFilter filter = spy(new SensitiveDataFilter());
    private final WorkflowController controller = new WorkflowController(null, null, null, null, access,
            new WorkflowApiPresenter(new ObjectMapper(), filter, workflows, runs),
            runs, workflows, null, approvals, null, null, null);

    @Test
    void largePendingListBoundsBothLookupsAndReusesIdsAcrossPartitions() {
        var pending = new ArrayList<WorkflowApproval>();
        LongStream.rangeClosed(1, 1002).forEach(id -> pending.add(approval(id, "run-" + id)));
        pending.add(approval(1003, "run-1"));
        when(approvals.findByStatusAndExpiresAtAfter(eq("pending"), any())).thenReturn(pending);
        var runBatches = new ArrayList<Integer>();
        var workflowBatches = new ArrayList<Integer>();
        when(runs.findAllById(any())).thenAnswer(call -> {
            List<String> ids = call.getArgument(0);
            runBatches.add(ids.size());
            return ids.stream().map(id -> run(id, id.equals("run-1002") ? 1L : Long.parseLong(id.substring(4)))).toList();
        });
        when(workflows.findAllById(any())).thenAnswer(call -> {
            List<Long> ids = call.getArgument(0);
            workflowBatches.add(ids.size());
            return ids.stream().map(WorkflowApprovalListsTest::workflow).toList();
        });

        var result = controller.pendingApprovals(USER).getData();
        assertThat(runBatches).containsExactly(500, 500, 2);
        assertThat(workflowBatches).containsExactly(500, 500, 1);
        assertThat(result).hasSize(pending.size());
        for (int i = 0; i < result.size(); i++) {
            var item = (WorkflowApprovalVO) result.get(i);
            assertThat(item.getId()).isEqualTo(pending.get(i).getId());
            assertThat(item.getWorkflowName()).isEqualTo("workflow-" + (i < 1001 ? i + 1 : 1));
            assertThat(item.isCanApprove()).isTrue();
        }
        verify(runs, never()).findById(any());
        verify(workflows, never()).findById(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bothListsPreserveOrderAndMissingReferencesWithoutIndividualRetries(boolean pending) {
        var rows = List.of(approval(5, "shared"), approval(4, "missing"), approval(3, "shared"),
                approval(2, "orphan"), approval(1, "unlinked"));
        if (pending) when(approvals.findByStatusAndExpiresAtAfter(eq("pending"), any())).thenReturn(rows);
        else when(approvals.findTop100ByStatusOrderByCreatedAtDesc("pending")).thenReturn(rows);
        when(runs.findAllById(List.of("shared", "missing", "orphan", "unlinked")))
                .thenReturn(List.of(run("orphan", 12L), run("unlinked", null), run("shared", 10L)));
        when(workflows.findAllById(any())).thenReturn(List.of(workflow(10L)));

        var result = pending ? controller.pendingApprovals(USER) : controller.approvalHistory("pending", USER);
        var items = result.getData().stream().map(WorkflowApprovalVO.class::cast).toList();
        assertThat(items).extracting(WorkflowApprovalVO::getId).containsExactly(5L, 4L, 3L, 2L, 1L);
        assertThat(items).extracting(WorkflowApprovalVO::getWorkflowId).containsExactly(10L, null, 10L, 12L, null);
        assertThat(items).extracting(WorkflowApprovalVO::getWorkflowName)
                .containsExactly("workflow-10", null, "workflow-10", null, null);
        assertThat(items.get(1).getApproveUnavailableReason()).isEqualTo("RUN_NOT_ACTIONABLE");
        assertThat(items.get(3).isCanApprove()).isTrue();
        verify(runs).findAllById(any());
        verify(workflows).findAllById(List.of(12L, 10L));
        verifyNoMoreInteractions(runs, workflows);
    }

    @Test
    void historyAuthorizesEveryItemEvenForSharedRunsAndRestrictsOnlyFailedDetails() {
        var allowed = approval(1, "shared");
        var denied = approval(2, "shared");
        var broken = approval(3, "shared");
        var privateRun = approval(4, "restricted");
        broken.setTitle("private title");
        doThrow(new IllegalStateException()).when(filter).filter("private title");
        doReturn(false).when(access).canViewApproval(USER, denied);
        doReturn(false).when(access).canViewApproval(USER, privateRun);
        var rows = List.of(denied, broken, allowed, privateRun);
        when(approvals.findTop100ByOrderByCreatedAtDesc()).thenReturn(rows);
        when(runs.findAllById(List.of("shared"))).thenReturn(List.of(run("shared", 10L)));
        when(workflows.findAllById(List.of(10L))).thenReturn(List.of(workflow(10L)));

        var result = controller.approvalHistory(null, USER).getData();
        for (var row : rows) verify(access).canViewApproval(USER, row);
        assertThat(result.get(0)).isEqualTo(restricted(denied));
        assertThat(result.get(1)).isEqualTo(restricted(broken));
        assertThat(((WorkflowApprovalVO) result.get(2)).getWorkflowName()).isEqualTo("workflow-10");
        assertThat(result.get(3)).isEqualTo(restricted(privateRun));
        verify(access, never()).approvalCapabilities(eq(USER), eq(denied), any());
        verify(runs).findAllById(List.of("shared"));
        verify(workflows).findAllById(List.of(10L));
        verifyNoMoreInteractions(runs, workflows);
    }

    @Test
    void failedPendingLookupRestrictsAffectedBatchWithoutRetryingEachRow() {
        var pending = LongStream.rangeClosed(1, 501).mapToObj(id -> approval(id, "run-" + id)).toList();
        when(approvals.findByStatusAndExpiresAtAfter(eq("pending"), any())).thenReturn(pending);
        when(runs.findAllById(any())).thenThrow(new DataAccessResourceFailureException("unavailable"))
                .thenReturn(List.of(run("run-501", 9L)));
        when(workflows.findAllById(List.of(9L))).thenReturn(List.of(workflow(9L)));

        var result = controller.pendingApprovals(USER).getData();
        for (int i = 0; i < 500; i++) assertThat(result.get(i)).isEqualTo(restricted(pending.get(i)));
        assertThat(((WorkflowApprovalVO) result.get(500)).getWorkflowName()).isEqualTo("workflow-9");
        verify(runs, times(2)).findAllById(any());
        verify(workflows).findAllById(List.of(9L));
        verifyNoMoreInteractions(runs, workflows);
    }

    @Test
    void emptyAndFullyRestrictedListsSkipReferenceReads() {
        var denied = approval(1, "hidden");
        doReturn(false).when(access).canViewApproval(USER, denied);
        when(approvals.findByStatusAndExpiresAtAfter(eq("pending"), any())).thenReturn(List.of(denied));
        when(approvals.findTop100ByOrderByCreatedAtDesc()).thenReturn(List.of());
        assertThat(controller.pendingApprovals(USER).getData()).containsExactly(restricted(denied));
        assertThat(controller.approvalHistory("all", USER).getData()).isEmpty();
        verifyNoInteractions(runs, workflows);
    }

    private static RestrictedApprovalSummary restricted(WorkflowApproval row) {
        return new RestrictedApprovalSummary(row.getId(), row.getStatus(), row.getExpiresAt(), false, false);
    }

    private static WorkflowApproval approval(long id, String runId) {
        var row = new WorkflowApproval();
        row.setId(id);
        row.setRunId(runId);
        row.setNodeType("approval");
        row.setExpiresAt(LocalDateTime.now().plusDays(1));
        return row;
    }

    private static WorkflowRun run(String id, Long workflowId) {
        var run = new WorkflowRun();
        run.setId(id);
        run.setWorkflowId(workflowId);
        run.setStatus("waiting");
        return run;
    }

    private static Workflow workflow(Long id) {
        var workflow = new Workflow();
        workflow.setId(id);
        workflow.setName("workflow-" + id);
        return workflow;
    }
}
