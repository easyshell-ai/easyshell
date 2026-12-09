package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.HostProvisionRequest;
import com.easyshell.server.model.entity.HostCredential;
import com.easyshell.server.model.vo.HostCredentialVO;
import com.easyshell.server.model.vo.HostImportResult;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.HostCredentialRepository;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.HostProvisionService;
import com.easyshell.server.service.InventoryAppearanceService;
import com.easyshell.server.service.provision.HostCsvImport;
import com.easyshell.server.util.CryptoUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** Saved SSH targets are metadata, never inferred Agent identities. */
@Service
@RequiredArgsConstructor
public class HostProvisionServiceImpl implements HostProvisionService {
    private final HostCredentialRepository credentialRepository;
    private final AgentRepository agentRepository;
    private final CryptoUtils cryptoUtils;
    private final TransactionTemplate transactionTemplate;
    private final SystemConfigRepository systemConfigRepository;
    @Autowired private LiteUserAccess users;
    @Autowired private com.easyshell.server.service.provision.HostProvisionAttempts attempts;
    @Autowired private com.easyshell.server.service.AgentBootstrapService bootstrap;
    @Autowired private com.easyshell.server.service.AuditLogService audit;
    @Autowired private InventoryAppearanceService inventoryAppearance;
    @Autowired(required = false) private com.easyshell.server.service.AgentRuntimeService runtimeService;
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private void requireUser() {
        users.requireActive(SecurityContextHolder.getContext().getAuthentication());
    }

    private void ensureBoundDeploySession(Long credentialId) {
        var actor = users.requireActive(SecurityContextHolder.getContext().getAuthentication());
        bootstrap.ensureBoundDeploySession(credentialId, actor.getId(), actor.getUsername());
    }

    @Override
    public HostCredentialVO saveAndMaybeDeploy(HostProvisionRequest request) {
        HostCredentialVO saved = java.util.Objects.requireNonNull(
                transactionTemplate.execute(status -> provision(request)));
        if (!Boolean.TRUE.equals(request.getDeployNow())) return saved;
        try {
            startProvisionAsync(saved.getId());
        } catch (BusinessException rejected) {
            saved.setQueueErrorCode("DEPLOY_NOT_ACCEPTED_" + rejected.getCode());
            return saved;
        }
        return getById(saved.getId());
    }

    @Override
    @Transactional
    public HostCredentialVO provision(HostProvisionRequest request) {
        requireUser();
        validateTarget(request);
        attempts.lockForSave();
        var duplicates = credentialRepository.findByIpIgnoreCaseAndSshPortAndArchivedAtIsNull(
                request.getIp(), request.getSshPort());
        if (!duplicates.isEmpty()) {
            // A terminal record with no live Agent is a dead end after a failed or
            // interrupted attempt. Archive it (retain it for audit) so the operator can
            // add the target again; an active/live target still blocks replacement.
            if (!duplicates.stream().allMatch(this::replaceableTerminalRecord)) {
                throw new BusinessException(409, "TARGET_ALREADY_SAVED");
            }
            var duplicateActor = users.requireActive(SecurityContextHolder.getContext().getAuthentication());
            for (HostCredential duplicate : duplicates) {
                duplicate.setArchivedAt(java.time.LocalDateTime.now());
                credentialRepository.save(duplicate);
                audit.logSync(duplicateActor.getId(), duplicateActor.getUsername(), "HOST_CREDENTIAL_ARCHIVED",
                        "host_credential", duplicate.getId().toString(), "REPLACED_BY_NEW_TARGET", null, "success");
            }
        }
        String auth = request.getAuthType() == null ? "password" : request.getAuthType();
        if (!List.of("password", "key").contains(auth)) throw new BusinessException(400, "INVALID_AUTH_TYPE");
        String authMode = request.getAuthMode() == null ? "legacy" : request.getAuthMode().trim().toLowerCase(Locale.ROOT);
        if (!List.of("legacy", "bound").contains(authMode)) throw new BusinessException(400, "INVALID_AGENT_MODE");
        String secret = "key".equals(auth) ? request.getSshPrivateKey() : request.getSshPassword();
        if (secret == null || secret.isBlank()) throw new BusinessException(400, "SSH_SECRET_REQUIRED");
        HostCredential credential = new HostCredential();
        credential.setIp(request.getIp());
        credential.setSshPort(request.getSshPort());
        credential.setSshUsername(request.getSshUsername());
        credential.setAuthType(auth);
        credential.setHostName(request.getHostName());
        if ("key".equals(auth)) credential.setSshPrivateKeyEncrypted(cryptoUtils.encrypt(secret));
        else credential.setSshPasswordEncrypted(cryptoUtils.encrypt(secret));
        credential.setProvisionStatus("SAVED");
        credential.setProvisionLog("");
        var actor=users.requireActive(SecurityContextHolder.getContext().getAuthentication());
        // Both modes allocate a one-time registration session now. Legacy no longer writes
        // the platform-wide shared secret for new managed installs. Create the session before
        // the credential insert so the row is committed with its frozen session reference.
        var session = bootstrap.createInstallSession(authMode, request.getHostName(), "INSTALL",
                actor.getId(), actor.getUsername());
        credential.setBootstrapSessionId(session.id());
        credential = credentialRepository.save(credential);
        if (request.getAppearance() != null) inventoryAppearance.saveNewCredential(credential.getId(), request.getAppearance());
        audit.logSync(actor.getId(),actor.getUsername(),"HOST_CREDENTIAL_SAVED","host_credential",credential.getId().toString(),"SAVED",null,"success");
        return toVO(credential);
    }

    @Override public List<HostCredentialVO> listAll() {
        requireUser();
        return credentialRepository.findAllByOrderByCreatedAtDesc().stream().map(this::toVO).toList();
    }

    @Override public HostCredentialVO getById(Long id) {
        requireUser();
        return toVO(credentialRepository.findById(id).orElseThrow(() -> new BusinessException(404, "TARGET_NOT_FOUND")));
    }

    @Override public HostCredentialVO resetHostKey(Long id) {
        requireUser();
        attempts.resetHostKey(id);
        return getById(id);
    }

    @Override public HostImportResult importFromCsv(InputStream input) {
        requireUser();
        // Each accepted row commits independently. No remote effects occur during import.
        return HostCsvImport.read(input, request -> transactionTemplate.execute(status -> provision(request)));
    }

    @Override public byte[] generateCsvTemplate() {
        requireUser();
        return ("\uFEFFip,ssh_port,ssh_username,ssh_password,host_name\n"
                + "192.0.2.1,22,root,replace_me,Example\n").getBytes(StandardCharsets.UTF_8);
    }

    @Override public List<HostCredentialVO> listUnified() {
        return listAll();
    }

    @Override
    @Transactional
    public void deleteById(Long id) { requireUser(); attempts.archive(id); }
    @Override public HostCredentialVO retry(Long id) {
        requireUser();
        ensureBoundDeploySession(id);
        attempts.queue(id);
        return getById(id);
    }
    @Override
    public HostCredentialVO takeover(Long id, String confirmIp) {
        requireUser();
        HostCredential credential = credentialRepository.findById(id)
                .orElseThrow(() -> new BusinessException(404, "TARGET_NOT_FOUND"));
        if (credential.getArchivedAt() != null) throw new BusinessException(409, "TARGET_ARCHIVED");
        if (confirmIp == null || !credential.getIp().equalsIgnoreCase(confirmIp.trim()))
            throw new BusinessException(409, "CONFIRMATION_TARGET_CHANGED");
        ensureBoundDeploySession(id);
        attempts.queue(id, "TAKEOVER");
        return getById(id);
    }

    @Override public void startProvisionAsync(Long id) {
        requireUser();
        ensureBoundDeploySession(id);
        attempts.queue(id);
    }
    @Override public void startRetryAsync(Long id) { startProvisionAsync(id); }
    @Override public HostCredentialVO reinstall(String id) {
        requireUser();
        // No authenticated credential-to-Agent binding exists yet. IP is not identity.
        throw new BusinessException(409, "VERIFIED_AGENT_BINDING_REQUIRED");
    }
    @Override public void startReinstallAsync(Long id) {
        requireUser();
        throw new BusinessException(409, "MANAGED_REINSTALL_CONFIRMATION_REQUIRED");
    }
    @Override public HostCredentialVO reinstallByCredentialId(Long id) {
        requireUser();
        throw new BusinessException(409, "MANAGED_REINSTALL_CONFIRMATION_REQUIRED");
    }
    @Override public List<HostCredentialVO> batchReinstall(List<String> ids) { requireUser(); throw new BusinessException(409, "VERIFIED_AGENT_BINDING_REQUIRED"); }
    @Override public List<com.easyshell.server.model.vo.HostDeployResult> batchDeploy(List<Long> ids) {
        requireUser();
        if (ids == null || ids.isEmpty() || ids.size() > 100 || ids.stream().anyMatch(java.util.Objects::isNull))
            throw new BusinessException(400, "INVALID_TARGET_BATCH");
        return ids.stream().distinct().map(id->{
            if (!attempts.hasWorkerCapacity()) {
                return new com.easyshell.server.model.vo.HostDeployResult(id, false, null, "EXECUTOR_BUSY", null);
            }
            try {
                ensureBoundDeploySession(id);
                String attempt=attempts.queue(id);
                return new com.easyshell.server.model.vo.HostDeployResult(id,true,attempt,"QUEUED",getById(id));
            }
            catch(BusinessException failure){return new com.easyshell.server.model.vo.HostDeployResult(id,false,null,"TARGET_REJECTED_"+failure.getCode(),null);}
        }).toList();
    }
    @Override public HostCredentialVO uninstall(String id) { requireUser(); throw new BusinessException(409, "REMOTE_UNINSTALL_UNAVAILABLE"); }
    @Override public void startUninstallAsync(Long id) { requireUser(); throw new BusinessException(409, "REMOTE_UNINSTALL_UNAVAILABLE"); }

    private HostCredentialVO toVO(HostCredential entity) {
        var metadata = entity.getId() == null ? java.util.Map.<String, Object>of() : attempts.metadata(entity.getId());
        String linkedAgentId = entity.getId() == null ? null : attempts.linkedAgentId(entity.getId());
        var builder = HostCredentialVO.builder().id(entity.getId()).ip(entity.getIp()).sshPort(entity.getSshPort())
                .sshUsername(entity.getSshUsername()).authType(entity.getAuthType()).hostName(entity.getHostName())
                .agentId(linkedAgentId).provisionStatus(entity.getProvisionStatus()).provisionLog("").errorMessage(null)
                .latestAttemptId((String) metadata.get("id")).attemptSummary((String) metadata.get("summary"))
                .latestAttemptOperation((String) metadata.get("operation"))
                .archived(metadata.get("archived_at") != null)
                .targetRevision(metadata.get("target_revision")==null?null:((Number)metadata.get("target_revision")).longValue())
                .eligibleRevision(metadata.get("eligible_revision")==null?null:((Number)metadata.get("eligible_revision")).longValue())
                .inspectedAt(metadata.get("inspected_at")==null?null:metadata.get("inspected_at").toString())
                .managedInstallAvailable(entity.getId()!=null && attempts.hasInstalledManagedInstall(entity.getId()))
                .bootstrapSessionId(entity.getBootstrapSessionId())
                .hostKeySha256(entity.getHostKeySha256())
                .createdAt(entity.getCreatedAt() == null ? null : entity.getCreatedAt().format(FMT))
                .updatedAt(entity.getUpdatedAt() == null ? null : entity.getUpdatedAt().format(FMT));
        if (linkedAgentId != null) {
            agentRepository.findById(linkedAgentId).ifPresent(agent -> {
                if (runtimeService != null) runtimeService.enrich(agent);
                builder.agentId(agent.getId()).agentStatus(agent.getStatus())
                        .hostname(agent.getHostname()).hostName(agent.getHostname())
                        .os(agent.getOs()).arch(agent.getArch()).kernel(agent.getKernel())
                        .cpuModel(agent.getCpuModel()).cpuCores(agent.getCpuCores()).memTotal(agent.getMemTotal())
                        .agentVersion(agent.getAgentVersion())
                        .cpuUsage(agent.getCpuUsage()).memUsage(agent.getMemUsage()).diskUsage(agent.getDiskUsage())
                        .lastHeartbeat(agent.getLastHeartbeat() == null ? null : agent.getLastHeartbeat().format(FMT))
                        .registeredAt(agent.getRegisteredAt() == null ? null : agent.getRegisteredAt().format(FMT))
                        .authMode(agent.getAuthMode()).generation(agent.getGeneration())
                        .lifecyclePending(agent.getLifecyclePending()).lifecycleState(agent.getLifecycleState())
                        .runtime(agent.getRuntime());
            });
        }
        return builder.build();
    }

    /** IPv4/IPv6 literal or a DNS name with valid labels; never a path or option string. */
    private boolean validTargetAddress(String address) {
        if (address.indexOf(':') >= 0) {
            if (address.indexOf('[') >= 0 || address.indexOf(']') >= 0) return false;
            try {
                return InetAddress.getByName(address) instanceof Inet6Address;
            } catch (Exception invalid) {
                return false;
            }
        }
        boolean numeric = address.chars().allMatch(value -> Character.isDigit(value) || value == '.');
        if (numeric) {
            try {
                return InetAddress.getByName(address) instanceof Inet4Address;
            } catch (Exception invalid) {
                return false;
            }
        }
        if (address.length() > 253) return false;
        for (String label : address.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63
                    || !label.matches("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")) return false;
        }
        return true;
    }

    private boolean replaceableTerminalRecord(HostCredential credential) {
        if (credential.getActiveAttemptId() != null || credential.getId() == null) return false;
        if (!java.util.Set.of("FAILED", "INTERRUPTED_UNKNOWN", "UNINSTALLED", "RECONCILIATION_INCONCLUSIVE",
                        "BLOCKED_EXISTING_INSTALLATION")
                .contains(credential.getProvisionStatus())) return false;
        if (attempts.linkedAgentId(credential.getId()) != null) return false;
        return !attempts.hasInstalledManagedInstall(credential.getId());
    }

    private void validateTarget(HostProvisionRequest request) {
        String address = request.getIp() == null ? "" : request.getIp().trim().toLowerCase(Locale.ROOT);
        if (address.isEmpty() || address.length() > 64 || !validTargetAddress(address))
            throw new BusinessException(400, "INVALID_TARGET_ADDRESS");
        int port = request.getSshPort() == null ? 22 : request.getSshPort();
        if (port < 1 || port > 65535) throw new BusinessException(400, "INVALID_SSH_PORT");
        if (request.getSshUsername() == null || request.getSshUsername().isBlank()
                || request.getSshUsername().length() > 64 || request.getSshUsername().contains("\n")
                || request.getSshUsername().contains("\r")) throw new BusinessException(400, "INVALID_SSH_USERNAME");
        if (request.getHostName() != null && request.getHostName().length() > 128)
            throw new BusinessException(400, "INVALID_TARGET_NAME");
        if (request.getSshPassword() != null && request.getSshPassword().length() > 256)
            throw new BusinessException(400, "PASSWORD_TOO_LONG");
        if (request.getSshPrivateKey() != null && request.getSshPrivateKey().length() > 32768)
            throw new BusinessException(400, "PRIVATE_KEY_TOO_LONG");
        request.setIp(address);
        request.setSshPort(port);
    }
}
