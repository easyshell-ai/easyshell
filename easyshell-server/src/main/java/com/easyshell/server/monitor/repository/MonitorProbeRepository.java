package com.easyshell.server.monitor.repository;

import com.easyshell.server.monitor.model.MonitorProbe;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface MonitorProbeRepository extends JpaRepository<MonitorProbe, Long> {
    List<MonitorProbe> findAllByRetiredAtIsNullOrderByIdDesc();

    @Query(value = """
            SELECT p.id FROM monitor_probe p WHERE p.enabled=TRUE AND p.retired_at IS NULL
                AND (p.next_run_at IS NULL OR p.next_run_at<=:now)
                AND (p.managed=FALSE OR p.kind='SHELL' OR EXISTS (
                    SELECT 1 FROM ai_ops_native_monitor m JOIN ai_ops_plan a ON a.id=m.plan_id
                    JOIN sys_user u ON u.id=a.actor_id
                    WHERE m.probe_id=p.id AND m.probe_version=p.version AND m.retired=FALSE
                        AND a.enabled=TRUE AND a.deleted=FALSE AND u.status=1
                ))
                AND NOT EXISTS (SELECT 1 FROM monitor_probe_run r
                    WHERE r.probe_id=p.id AND r.status='RUNNING' AND r.lease_until>:now)
            ORDER BY p.next_run_at,p.id
            """, nativeQuery = true)
    List<Long> findDue(@Param("now") LocalDateTime now, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from MonitorProbe p where p.id = :id")
    Optional<MonitorProbe> findLocked(@Param("id") Long id);
}
