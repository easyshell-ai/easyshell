package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.security.ActiveUser;
import org.springframework.stereotype.Component;

/**
 * Central resource check for every host-security path variable. Lite accounts share
 * capabilities; this only proves an active account and that the resource exists.
 */
@Component
public class HostSecurityAccess {
    private final HostSecurityScanRepository scans;
    private final HostSecurityFindingRepository findings;

    public HostSecurityAccess(HostSecurityScanRepository scans, HostSecurityFindingRepository findings) {
        this.scans = scans;
        this.findings = findings;
    }

    public Long requireUser(ActiveUser user) {
        if (user == null || user.id() == null || user.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        return user.id();
    }

    public HostSecurityScan requireScan(Long id, ActiveUser user) {
        requireUser(user);
        if (id == null || id <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        return scans.findById(id).orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));
    }

    public HostSecurityFinding requireFinding(Long id, ActiveUser user) {
        requireUser(user);
        if (id == null || id <= 0) throw new BusinessException(404, "FINDING_NOT_FOUND");
        return findings.findById(id).orElseThrow(() -> new BusinessException(404, "FINDING_NOT_FOUND"));
    }
}
