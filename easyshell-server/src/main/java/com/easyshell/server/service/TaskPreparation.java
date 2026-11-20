package com.easyshell.server.service;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.model.dto.TaskCreateRequest;

/**
 * Display-only preparation for the task creation screen.
 *
 * <p>This never authorizes a dispatch. {@link TaskServiceImpl#createAndDispatch} remains the
 * single risk gate and re-evaluates the final request; callers must not treat a LOW assessment
 * here as permission to execute.</p>
 */
public record TaskPreparation(TaskCreateRequest request, RiskAssessment riskAssessment) {
}
