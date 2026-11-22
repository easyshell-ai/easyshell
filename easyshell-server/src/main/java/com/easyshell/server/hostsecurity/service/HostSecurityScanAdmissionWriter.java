package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.service.AuditLogService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Own transaction for one admission insert; callers retry reads after unique-key races. */
@Service
public class HostSecurityScanAdmissionWriter {
    private final HostSecurityScanRepository scans;
    private final HostSecurityScanTargetRepository targets;
    private final AuditLogService audit;

    public HostSecurityScanAdmissionWriter(HostSecurityScanRepository scans,
                                           HostSecurityScanTargetRepository targets,
                                           AuditLogService audit) {
        this.scans = scans;
        this.targets = targets;
        this.audit = audit;
    }

    public record TargetGeneration(String agentId, long generation) { }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public HostSecurityScan admit(HostSecurityScan scan, List<TargetGeneration> frozenTargets,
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
