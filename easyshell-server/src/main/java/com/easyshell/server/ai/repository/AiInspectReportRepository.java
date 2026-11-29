package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface AiInspectReportRepository extends JpaRepository<AiInspectReport, Long> {
    java.util.List<AiInspectReport> findByStatusIn(java.util.Set<String> statuses, org.springframework.data.domain.Pageable pageable);
    java.util.List<AiInspectReport> findByPendingTaskIdIsNotNullAndStatusInAndIdGreaterThanOrderByIdAsc(
            java.util.Set<String> statuses,Long afterId,org.springframework.data.domain.Pageable pageable);
    java.util.List<AiInspectReport> findByStatusInAndIdGreaterThanOrderByIdAsc(
            java.util.Set<String> statuses,Long afterId,org.springframework.data.domain.Pageable pageable);

    List<AiInspectReport> findByScheduledTaskIdOrderByCreatedAtDesc(Long scheduledTaskId);

    Page<AiInspectReport> findAllByOrderByCreatedAtDesc(Pageable pageable);
}
