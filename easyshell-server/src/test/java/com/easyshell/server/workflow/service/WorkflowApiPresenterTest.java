package com.easyshell.server.workflow.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.vo.WorkflowNodeRunVO;
import com.easyshell.server.model.vo.WorkflowRunVO;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@DisplayName("WorkflowApiPresenter — run/nodeRun 输出与错误信息出站脱敏")
class WorkflowApiPresenterTest {

    private final WorkflowApiPresenter presenter = new WorkflowApiPresenter(
            new ObjectMapper(), new SensitiveDataFilter(),
            mock(WorkflowRepository.class), mock(WorkflowRunRepository.class));

    @Test void legacyPreviewAndDamagedOutputHaveExplicitSafeStates() {
        WorkflowNodeRun row = new WorkflowNodeRun();
        row.setOutputJson("token=private-value"); row.setPreviewSha256("preview");
        assertThat(presenter.nodeRun(row).getOutput()).containsEntry("_outputState", "preview")
                .containsEntry("preview", "token=***");
        row.setPreviewSha256(null); row.setOutputJson("{broken");
        assertThat(presenter.nodeRun(row).getOutput()).containsEntry("_outputState", "damaged")
                .doesNotContainKey("preview");
        row.setOutputJson("{\"value\":\"" + "x".repeat(9000) + "\"}");
        assertThat(presenter.nodeRun(row).getOutput()).containsEntry("value", "x".repeat(9000));
    }

    @Test
    @DisplayName("End 输出里复制自 run.input 的秘密：API output 返回 ***")
    void endOutputSecretIsMasked() {
        WorkflowRun run = new WorkflowRun();
        run.setId("wfr_mask");
        run.setStatus("succeeded");
        run.setOutputJson("{\"summary\":\"token=supersecret-value\",\"ok\":true}");
        run.setErrorMessage("upstream password=hunter2 failed");

        WorkflowRunVO vo = presenter.run(run);

        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) vo.getOutput();
        assertThat(output.get("summary")).isEqualTo("token=***");
        assertThat(vo.getErrorMessage()).isEqualTo("upstream password=*** failed");
        assertThat(vo.getErrorMessage()).doesNotContain("hunter2");

        WorkflowNodeRun row = new WorkflowNodeRun();
        row.setId("wnr_mask");
        row.setRunId("wfr_mask");
        row.setNodeKey("finish");
        row.setNodeType("end");
        row.setAttempt(1);
        row.setStatus("succeeded");
        row.setOutputJson("{\"text\":\"Bearer abcdefghijklmnop\"}");
        row.setErrorMessage("api_key=sk-abcdefghijklmnopqrstuvwxyz012345");

        WorkflowNodeRunVO nodeVo = presenter.nodeRun(row);
        @SuppressWarnings("unchecked")
        Map<String, Object> nodeOutput = (Map<String, Object>) nodeVo.getOutput();
        assertThat(nodeOutput.get("text")).isEqualTo("Bearer ***");
        assertThat(nodeVo.getErrorMessage()).doesNotContain("sk-abcdefghijklmnopqrstuvwxyz012345");
    }

    @Test
    void approvalDynamicContentIsMasked() {
        WorkflowApproval approval = new WorkflowApproval();
        approval.setRunId("r");
        approval.setTitle("token=supersecret-value");
        approval.setDetailJson("{\"password\":\"secret-value\",\"message\":\"Bearer abcdefghijklmnop\"}");
        approval.setDecisionComment("password=hunter2");
        var result = presenter.approval(approval);
        assertThat(result.getTitle()).isEqualTo("token=***");
        assertThat(result.getDetail()).containsEntry("password", "***").containsEntry("message", "Bearer ***");
        assertThat(result.getReason()).isEqualTo("password=***");
    }

    @Test
    void ordinaryTextIsWrappedButSignedAndAmbiguousDetailsAreNeverReinterpreted() {
        WorkflowApproval approval = new WorkflowApproval();
        approval.setRunId("r"); approval.setNodeType("approval");
        String text = "Review maintenance\n确认 token=synthetic-value";
        approval.setDetailJson(text);
        assertThat(presenter.approval(approval).getDetail()).containsEntry("format", "text")
                .containsEntry("text", "Review maintenance\n确认 token=***");
        assertThat(approval.getDetailJson()).isEqualTo(text);
        for (String invalid : java.util.List.of("{broken", "{\"x\":1,\"x\":2}", "{} {}", "[]", "42", "null", "\"text\"")) {
            approval.setDetailJson(invalid);
            assertThat(presenter.approval(approval).getDetail()).as(invalid).isNull();
        }
        // Conservative legacy prose classification intentionally treats JSON-token prefixes as unavailable.
        for (String prose : java.util.List.of("123 review", "- review", "true story", "false alarm", "null result")) {
            approval.setDetailJson(prose);
            assertThat(presenter.approval(approval).getDetail()).as(prose).isNull();
        }
        approval.setNodeType("script-exec");
        approval.setDetailJson(text);
        assertThat(presenter.approval(approval).getDetail()).isNull();
        String signed = "{\"scriptPreview\":\"token=synthetic-value\",\"detailHmac\":\"abc\"}";
        approval.setDetailJson(signed);
        assertThat(presenter.approval(approval).getDetail()).containsEntry("scriptPreview", "token=***");
        assertThat(approval.getDetailJson()).isEqualTo(signed);
        assertThat(presenter.restrictedApproval(approval).canReject()).isFalse();
        assertThat(presenter.restrictedApproval(approval).canApprove()).isFalse();
    }
}
