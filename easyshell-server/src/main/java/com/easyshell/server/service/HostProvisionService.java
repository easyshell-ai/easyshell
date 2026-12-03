package com.easyshell.server.service;

import com.easyshell.server.model.dto.HostProvisionRequest;
import com.easyshell.server.model.vo.HostCredentialVO;

import java.util.List;
import java.io.InputStream;

public interface HostProvisionService {
    HostCredentialVO provision(HostProvisionRequest request);

    /** Save first; a rejected deployment must not hide the saved connection. */
    HostCredentialVO saveAndMaybeDeploy(HostProvisionRequest request);
    List<HostCredentialVO> listAll();
    HostCredentialVO getById(Long id);
    /** Forgets the per-host SSH key pin; the next connection is TOFU again. */
    HostCredentialVO resetHostKey(Long id);
    void deleteById(Long id);
    HostCredentialVO retry(Long id);
    /** Explicitly replace an unmanaged existing EasyShell installation, preserving its files. */
    HostCredentialVO takeover(Long id, String confirmIp);
    void startProvisionAsync(Long credentialId);
    void startRetryAsync(Long credentialId);
    HostCredentialVO reinstall(String agentId);
    void startReinstallAsync(Long credentialId);
    HostCredentialVO reinstallByCredentialId(Long credentialId);
    List<HostCredentialVO> batchReinstall(List<String> agentIds);
    HostCredentialVO uninstall(String agentId);
    void startUninstallAsync(Long credentialId);

    // New methods for host deployment enhancement
    List<HostCredentialVO> listUnified();
    List<com.easyshell.server.model.vo.HostDeployResult> batchDeploy(List<Long> credentialIds);
    com.easyshell.server.model.vo.HostImportResult importFromCsv(InputStream csvInputStream);
    byte[] generateCsvTemplate();
}
