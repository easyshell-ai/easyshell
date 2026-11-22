package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface AiScheduledTaskRepository extends JpaRepository<AiScheduledTask, Long> {

    List<AiScheduledTask> findByEnabledTrueOrderByCreatedAtDesc();

    List<AiScheduledTask> findByCreatedByOrderByCreatedAtDesc(Long createdBy);

    List<AiScheduledTask> findAllByOrderByCreatedAtDesc();

    /** Targeted update so a run start cannot overwrite a concurrent policy/definition update. */
    @Modifying
    @Transactional
    @Query("update AiScheduledTask t set t.lastRunAt = :at where t.id = :id")
    int updateLastRunAt(@Param("id") Long id, @Param("at") LocalDateTime at);
}
