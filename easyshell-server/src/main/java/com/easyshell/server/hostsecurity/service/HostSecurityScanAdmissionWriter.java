package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.service.AuditLogService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/** Own transaction for one admission insert; callers retry reads after unique-key races. */
@Service
public class HostSecurityScanAdmissionWriter {
    private final HostSecurityScanRepository scans;
    private final HostSecurityScanTargetRepository targets;
    private final AuditLogService audit;
    private final AiScheduledTaskRepository schedules;

    public HostSecurityScanAdmissionWriter(HostSecurityScanRepository scans,
                                           HostSecurityScanTargetRepository targets,
                                           AuditLogService audit, AiScheduledTaskRepository schedules) {
        this.scans = scans;
        this.targets = targets;
        this.audit = audit;
        this.schedules = schedules;
    }

    public record TargetGeneration(String agentId, long generation) { }
    public record ScheduleRef(long id, int version, boolean manual) { }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public HostSecurityScan admitScheduled(ScheduleRef expected, HostSecurityScan scan,
                                            List<TargetGeneration> frozenTargets, String actorUsername, String clientIp) {
        // Serialize only admission with edits and stops. Target discovery and AI work stay outside this lock.
        var task = schedules.lockById(expected.id()).orElse(null);
        if (task == null || !task.isSecurityScan() || task.requiresCreatorReview()
                || !Objects.equals(expected.id(), scan.getScheduledTaskId())
                || !Objects.equals(expected.version(), task.getDefinitionVersion())
                || !Objects.equals(task.executionActor(), scan.getActorUserId())
                || !expected.manual() && !Boolean.TRUE.equals(task.getEnabled())) {
            throw new BusinessException(409, "SCHEDULE_DEFINITION_CHANGED", "SCHEDULE_DEFINITION_CHANGED");
        }
        return insert(scan, frozenTargets, actorUsername, clientIp);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public HostSecurityScan admit(HostSecurityScan scan, List<TargetGeneration> frozenTargets,
                                  String actorUsername, String clientIp) {
        if (scan.getScheduledTaskId() != null) throw new IllegalArgumentException("Scheduled admission requires a definition");
        return insert(scan, frozenTargets, actorUsername, clientIp);
    }

    private HostSecurityScan insert(HostSecurityScan scan, List<TargetGeneration> frozenTargets,
                                    String actorUsername, String clientIp) {
        scans.saveAndFlush(scan);
        for (TargetGeneration target : frozenTargets) {
            targets.save(new HostSecurityScanTarget(scan.getId(), target.agentId(), target.generation()));
        }
        targets.flush();
        audit.logSync(scan.getActorUserId(), actorUsername, "SECURITY_SCAN_CREATE",
                "host_security_scan", String.valueOf(scan.getId()),
                "targetCount=" + frozenTargets.size(), clientIp, "success");
        return scan;
    }
}
