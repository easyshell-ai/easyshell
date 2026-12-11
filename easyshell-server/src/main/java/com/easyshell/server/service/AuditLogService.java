package com.easyshell.server.service;

import com.easyshell.server.model.entity.AuditLog;
import com.easyshell.server.model.vo.AuditLogStatsVO;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

public interface AuditLogService {

    void log(Long userId, String username, String action, String resourceType,
             String resourceId, String detail, String ip, String result);

    /**
     * Audit synchronously and let failure abort the operation. Use this for
     * high-risk events such as exempted dispatches: authority and evidence must be
     * traceable, so dispatch cannot proceed when its audit write fails.
     */
    void logSync(Long userId, String username, String action, String resourceType,
                 String resourceId, String detail, String ip, String result);

    Page<AuditLog> findAll(Pageable pageable);

    Page<AuditLog> findByUserId(Long userId, Pageable pageable);

    Page<AuditLog> findByResourceType(String resourceType, Pageable pageable);

    Page<AuditLog> findByAction(String action, Pageable pageable);

    Page<AuditLog> search(Long userId, String resourceType, String action, Pageable pageable);

    default Page<AuditLog> searchAdvanced(Long userId, String resourceType, String action, String result,
                                           String keyword, java.time.LocalDateTime from, java.time.LocalDateTime to,
                                           Pageable pageable) {
        return search(userId, resourceType, action, pageable);
    }

    default AuditLogStatsVO stats() {
        return AuditLogStatsVO.empty();
    }
}
