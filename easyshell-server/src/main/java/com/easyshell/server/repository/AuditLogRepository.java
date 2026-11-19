package com.easyshell.server.repository;

import com.easyshell.server.model.entity.AuditLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface AuditLogRepository extends JpaRepository<AuditLog, Long> {

    @org.springframework.data.jpa.repository.Query("SELECT a FROM AuditLog a WHERE "
            + "(:userId IS NULL OR a.userId = :userId) "
            + "AND (:resourceType IS NULL OR a.resourceType = :resourceType) "
            + "AND (:action IS NULL OR a.action = :action) ORDER BY a.createdAt DESC, a.id DESC")
    Page<AuditLog> search(@org.springframework.data.repository.query.Param("userId") Long userId,
                         @org.springframework.data.repository.query.Param("resourceType") String resourceType,
                         @org.springframework.data.repository.query.Param("action") String action,
                         Pageable pageable);

    @org.springframework.data.jpa.repository.Query("SELECT a FROM AuditLog a WHERE "
            + "(:userId IS NULL OR a.userId = :userId) "
            + "AND (:resourceType IS NULL OR a.resourceType = :resourceType) "
            + "AND (:action IS NULL OR a.action = :action) "
            + "AND (:result IS NULL OR a.result = :result) "
            + "AND (:keyword IS NULL OR LOWER(a.username) LIKE LOWER(CONCAT('%', :keyword, '%')) "
            + "OR LOWER(a.resourceId) LIKE LOWER(CONCAT('%', :keyword, '%'))) "
            + "AND (:fromTime IS NULL OR a.createdAt >= :fromTime) "
            + "AND (:toTime IS NULL OR a.createdAt <= :toTime) "
            + "ORDER BY a.createdAt DESC, a.id DESC")
    Page<AuditLog> searchAdvanced(@org.springframework.data.repository.query.Param("userId") Long userId,
                          @org.springframework.data.repository.query.Param("resourceType") String resourceType,
                          @org.springframework.data.repository.query.Param("action") String action,
                          @org.springframework.data.repository.query.Param("result") String result,
                          @org.springframework.data.repository.query.Param("keyword") String keyword,
                          @org.springframework.data.repository.query.Param("fromTime") java.time.LocalDateTime fromTime,
                          @org.springframework.data.repository.query.Param("toTime") java.time.LocalDateTime toTime,
                          Pageable pageable);

    Page<AuditLog> findAllByOrderByCreatedAtDesc(Pageable pageable);

    Page<AuditLog> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);

    Page<AuditLog> findByResourceTypeOrderByCreatedAtDesc(String resourceType, Pageable pageable);

    Page<AuditLog> findByActionOrderByCreatedAtDesc(String action, Pageable pageable);

    Page<AuditLog> findByUserIdAndResourceTypeOrderByCreatedAtDesc(Long userId, String resourceType, Pageable pageable);
}
