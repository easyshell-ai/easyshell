package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.vo.AiInspectReportVO;
import com.easyshell.server.ai.service.InspectReportAccessService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.common.query.ListQuery;
import com.easyshell.server.security.AuditUsers;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import org.springframework.data.domain.Page;

@RestController
@RequestMapping("/api/v1/ai/inspect")
@RequiredArgsConstructor
public class AiInspectController {

    private final InspectReportAccessService access;

    @GetMapping("/reports")
    @PreAuthorize("hasRole('USER')")
    public R<Map<String, Object>> listReports(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size, Authentication auth, @RequestParam Map<String, String> params) {
        Long userId = requireUserId(auth);
        if (page < 0 || size < 1 || size > 100 || (long) page * size > Integer.MAX_VALUE) {
            throw BusinessException.coded(400, "INVALID_PAGINATION");
        }
        var grid = ListQuery.of(params, Map.of("taskName", "r.task_name", "targetSummary", "r.target_summary",
                "status", "r.status", "taskType", "r.task_type", "id", "CONCAT('#',r.id)"), Map.of("createdAt", "r.created_at"),
                java.util.Set.of("status", "taskType"));
        Page<AiInspectReportVO> result = access.page(userId, page, size, grid).map(this::toVO);
        return R.ok(Map.of("content", result.getContent(), "totalElements", result.getTotalElements(),
                "totalPages", result.getTotalPages(), "number", result.getNumber(), "size", result.getSize()));
    }

    @GetMapping("/reports/{id}")
    @PreAuthorize("hasRole('USER')")
    public R<AiInspectReportVO> getReport(@PathVariable Long id, Authentication auth) {
        Long userId = requireUserId(auth);
        AiInspectReport report = access.detail(id, userId);
        return R.ok(toVO(report));
    }

    private Long requireUserId(Authentication auth) {
        Long userId = AuditUsers.id(auth);
        if (userId == null || !auth.isAuthenticated()) {
            throw BusinessException.coded(403, "ACCESS_DENIED");
        }
        return userId;
    }

    private AiInspectReportVO toVO(AiInspectReport report) {
        return AiInspectReportVO.builder()
                .id(report.getId())
                .scheduledTaskId(report.getScheduledTaskId())
                .pendingTaskId(report.getPendingTaskId())
                .executionTaskId(report.getExecutionTaskId())
                .postprocessState(report.getPostprocessState())
                .taskType(report.getTaskType())
                .taskName(report.getTaskName())
                .targetSummary(report.getTargetSummary())
                .scriptOutput(report.getScriptOutput())
                .aiAnalysis(report.getAiAnalysis())
                .status(report.getStatus())
                .createdBy(report.getCreatedBy())
                .createdAt(report.getCreatedAt())
                .build();
    }
}
