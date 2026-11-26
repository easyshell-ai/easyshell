package com.easyshell.server.monitor.repository;

import com.easyshell.server.monitor.model.MonitorProbe;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface MonitorProbeRepository extends JpaRepository<MonitorProbe, Long> {
    List<MonitorProbe> findAllByOrderByIdDesc();

    @Query("select p from MonitorProbe p where p.enabled = true "
            + "and (p.nextRunAt is null or p.nextRunAt <= :now) order by p.nextRunAt asc, p.id asc")
    List<MonitorProbe> findDue(@Param("now") LocalDateTime now, Pageable pageable);

    @Modifying
    @Query("update MonitorProbe p set p.nextRunAt = :next where p.id = :id "
            + "and p.enabled = true and (p.nextRunAt is null or p.nextRunAt <= :now)")
    int claim(@Param("id") Long id, @Param("next") LocalDateTime next, @Param("now") LocalDateTime now);
}
