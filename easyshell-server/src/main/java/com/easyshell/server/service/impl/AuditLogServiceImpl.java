package com.easyshell.server.service.impl;

import com.easyshell.server.model.entity.AuditLog;
import com.easyshell.server.model.vo.AuditLogStatsVO;
import com.easyshell.server.repository.AuditLogRepository;
import com.easyshell.server.service.AuditLogService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuditLogServiceImpl implements AuditLogService {

    private final AuditLogRepository auditLogRepository;
    private final com.easyshell.server.ai.security.SensitiveDataFilter sensitiveDataFilter =
            new com.easyshell.server.ai.security.SensitiveDataFilter();

    @Override
    @Async
    public void log(Long userId, String username, String action, String resourceType,
                    String resourceId, String detail, String ip, String result) {
        try {
            AuditLog auditLog = new AuditLog();
            auditLog.setUserId(userId);
            auditLog.setUsername(username);
            auditLog.setAction(action);
            auditLog.setResourceType(resourceType);
            auditLog.setResourceId(resourceId);
            auditLog.setDetail(sensitiveDataFilter.filter(detail));
            auditLog.setIp(ip);
            auditLog.setResult(result);
            auditLogRepository.save(auditLog);
        } catch (Exception e) {
            log.error("Failed to write audit log: {}", e.getMessage(), e);
        }
    }

    @Override
    public void logSync(Long userId, String username, String action, String resourceType,
                        String resourceId, String detail, String ip, String result) {
        // Write high-risk audit events synchronously and propagate failures to abort the operation.
        AuditLog auditLog = new AuditLog();
        auditLog.setUserId(userId);
        auditLog.setUsername(username);
        auditLog.setAction(action);
        auditLog.setResourceType(resourceType);
        auditLog.setResourceId(resourceId);
        auditLog.setDetail(sensitiveDataFilter.filter(detail));
        auditLog.setIp(ip);
        auditLog.setResult(result);
        auditLogRepository.save(auditLog);
    }

    @Override
    public Page<AuditLog> findAll(Pageable pageable) {
        return auditLogRepository.findAllByOrderByCreatedAtDesc(pageable);
    }

    @Override
    public Page<AuditLog> findByUserId(Long userId, Pageable pageable) {
        return auditLogRepository.findByUserIdOrderByCreatedAtDesc(userId, pageable);
    }

    @Override
    public Page<AuditLog> findByResourceType(String resourceType, Pageable pageable) {
        return auditLogRepository.findByResourceTypeOrderByCreatedAtDesc(resourceType, pageable);
    }

    @Override
    public Page<AuditLog> findByAction(String action, Pageable pageable) {
        return auditLogRepository.findByActionOrderByCreatedAtDesc(action, pageable);
    }

    @Override
    public Page<AuditLog> search(Long userId, String resourceType, String action, Pageable pageable) {
        return auditLogRepository.search(userId, blankToNull(resourceType), blankToNull(action), pageable);
    }

    @Override
    public Page<AuditLog> searchAdvanced(Long userId, String resourceType, String action, String result,
                                         String keyword, java.time.LocalDateTime from, java.time.LocalDateTime to,
                                         Pageable pageable) {
        return auditLogRepository.searchAdvanced(userId, blankToNull(resourceType), blankToNull(action),
                blankToNull(result), blankToNull(keyword), from, to, pageable);
    }

    @Override
    public AuditLogStatsVO stats() {
        var today = com.easyshell.server.common.time.ViewerTime.today();
        var top = org.springframework.data.domain.PageRequest.of(0, 8);
        return new AuditLogStatsVO(
                auditLogRepository.countAll(),
                auditLogRepository.countByResult("success"),
                auditLogRepository.countByResult("failed"),
                auditLogRepository.countByCreatedAtGreaterThanEqualAndCreatedAtLessThan(today.start(), today.end()),
                auditLogRepository.countDistinctUsers(),
                buckets(auditLogRepository.topActions(top)),
                buckets(auditLogRepository.topResourceTypes(top)));
    }

    private java.util.List<AuditLogStatsVO.Bucket> buckets(java.util.List<Object[]> rows) {
        if (rows == null) return java.util.List.of();
        return rows.stream()
                .filter(row -> row != null && row.length >= 2 && row[0] != null)
                .map(row -> new AuditLogStatsVO.Bucket(String.valueOf(row[0]),
                        ((Number) row[1]).longValue()))
                .toList();
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
