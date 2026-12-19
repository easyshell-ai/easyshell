package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.repository.InspectReportQueryRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.query.ListQuery;
import com.easyshell.server.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class InspectReportAccessService {
    private final AiInspectReportRepository reports;
    private final InspectReportQueryRepository reportQuery;
    private final UserRepository users;

    public Page<AiInspectReport> page(long userId, int page, int size) {
        return page(userId, page, size, ListQuery.EMPTY);
    }

    public Page<AiInspectReport> page(long userId, int page, int size, ListQuery grid) {
        // Historical reports are readable by every active account; execution is gated separately.
        return reportQuery.page(userId, page, size, grid);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AiInspectReport detail(Long id, Long userId) {
        var user = userId == null ? null : users.findById(userId).orElse(null);
        if (user == null || !Integer.valueOf(1).equals(user.getStatus()))
            throw BusinessException.coded(403, "ACCESS_DENIED");
        return reports.findById(id).orElseThrow(() -> BusinessException.coded(404, "REPORT_NOT_FOUND"));
    }

}
