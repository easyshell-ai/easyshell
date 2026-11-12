package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.repository.InspectReportQueryRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.HostAclService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class InspectReportAccessService {
    private final AiInspectReportRepository reports;
    private final JdbcTemplate jdbc;
    private final TaskRepository tasks;
    private final JobRepository jobs;
    private final TaskTargetSnapshotRepository snapshots;
    private final HostAclService acl;
    private final InspectReportQueryRepository reportQuery;
    private final UserRepository users;

    public Page<AiInspectReport> page(long userId, boolean admin, int page, int size) {
        // The query repository applies the role/owner predicate itself. The admin argument is
        // intentionally not used as an authorization bypass; it is represented by the DB role.
        return reportQuery.page(userId, page, size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AiInspectReport detail(Long id, Long userId, boolean admin) {
        AiInspectReport report = reports.findById(id).orElseThrow(() -> new BusinessException(404, "巡检报告不存在"));
        var user = userId == null ? null : users.findById(userId).orElse(null);
        if (user == null || !Integer.valueOf(1).equals(user.getStatus()))
            throw new BusinessException(403, "Access denied");
        return report;
    }

}
