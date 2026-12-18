package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface AiScheduledTaskRepository extends JpaRepository<AiScheduledTask, Long> {

    List<AiScheduledTask> findByEnabledTrueAndTaskTypeIgnoreCase(String taskType);

    /** A scalar read bypasses the committing request's managed copy of the definition. */
    @Query("""
            select t.definitionVersion from AiScheduledTask t
            where t.id = :id and t.enabled = true and upper(t.taskType) = 'SECURITY_SCAN'
              and (t.executionUserId is null or t.executionUserId = t.createdBy)
            """)
    Integer activeSecurityVersion(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from AiScheduledTask t where t.id = :id")
    Optional<AiScheduledTask> lockById(@Param("id") Long id);

    @Query(value = "SELECT * FROM ai_scheduled_task WHERE id=:id FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<AiScheduledTask> tryLockById(@Param("id") Long id);

    List<AiScheduledTask> findByCreatedByOrderByCreatedAtDesc(Long createdBy);

    List<AiScheduledTask> findAllByOrderByCreatedAtDesc();

    /** Targeted update so a run start cannot overwrite a concurrent policy/definition update. */
    @Modifying
    @Transactional
    @Query("""
            update AiScheduledTask t set t.lastRunAt = :at
            where t.id = :id and upper(t.taskType) = 'SECURITY_SCAN'
              and (t.lastRunAt is null or t.lastRunAt < :at)
            """)
    int updateLastRunAt(@Param("id") Long id, @Param("at") LocalDateTime at);

}
