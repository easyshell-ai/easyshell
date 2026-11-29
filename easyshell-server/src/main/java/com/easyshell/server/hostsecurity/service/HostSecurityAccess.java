package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScriptAttempt;
import com.easyshell.server.hostsecurity.entity.HostSecurityScriptVersion;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityReportRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScriptAttemptRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScriptVersionRepository;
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
    private final HostSecurityScriptVersionRepository scriptVersions;
    private final HostSecurityScriptAttemptRepository attempts;
    private final HostSecurityReportRepository reports;

    public HostSecurityAccess(HostSecurityScanRepository scans, HostSecurityFindingRepository findings,
                              HostSecurityScriptVersionRepository scriptVersions,
                              HostSecurityScriptAttemptRepository attempts,
                              HostSecurityReportRepository reports) {
        this.scans = scans;
        this.findings = findings;
        this.scriptVersions = scriptVersions;
        this.attempts = attempts;
        this.reports = reports;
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

    public HostSecurityReport requireReport(Long id, ActiveUser user) {
        requireUser(user);
        if (id == null || id <= 0) throw new BusinessException(404, "REPORT_NOT_FOUND");
        return reports.findById(id).orElseThrow(() -> new BusinessException(404, "REPORT_NOT_FOUND"));
    }

    public HostSecurityScriptVersion requireScriptVersion(Long findingId, Long versionId, ActiveUser user) {
        requireUser(user);
        if (findingId == null || findingId <= 0 || versionId == null || versionId <= 0) {
            throw new BusinessException(404, "SCRIPT_VERSION_NOT_FOUND");
        }
        return scriptVersions.findByIdAndFindingId(versionId, findingId)
                .orElseThrow(() -> new BusinessException(404, "SCRIPT_VERSION_NOT_FOUND"));
    }

    public HostSecurityScriptAttempt requireAttempt(Long findingId, Long attemptId, ActiveUser user) {
        requireUser(user);
        if (findingId == null || findingId <= 0 || attemptId == null || attemptId <= 0) {
            throw new BusinessException(404, "SCRIPT_ATTEMPT_NOT_FOUND");
        }
        return attempts.findByIdAndFindingId(attemptId, findingId)
                .orElseThrow(() -> new BusinessException(404, "SCRIPT_ATTEMPT_NOT_FOUND"));
    }
}
