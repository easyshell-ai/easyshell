package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.HostProvisionRequest;
import com.easyshell.server.model.vo.HostCredentialVO;
import com.easyshell.server.service.HostProvisionService;
import com.easyshell.server.service.HostUninstallService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

@RestController
@RequestMapping("/api/v1/host/provision")
@RequiredArgsConstructor
public class HostProvisionController {

    private final HostProvisionService hostProvisionService;
    private final com.easyshell.server.service.UnifiedHostQueryService unifiedHosts;
    private final com.easyshell.server.service.provision.HostProvisionAttempts attempts;
    private final HostUninstallService hostUninstallService;

    @PostMapping
    @PreAuthorize("hasRole('USER')")
    public R<HostCredentialVO> provision(@Valid @RequestBody HostProvisionRequest request) {
        HostCredentialVO vo = hostProvisionService.provision(request);
        // Only start async deploy if deployNow is true (default)
        if (Boolean.TRUE.equals(request.getDeployNow())) {
            try { hostProvisionService.startProvisionAsync(vo.getId()); }
            catch(com.easyshell.server.common.exception.BusinessException rejected){
                vo.setQueueErrorCode("DEPLOY_NOT_ACCEPTED_"+rejected.getCode());
                return R.ok(vo);
            }
            vo=hostProvisionService.getById(vo.getId());
        }
        return R.ok(vo);
    }

    @GetMapping("/list")
    @PreAuthorize("hasRole('USER')")
    public R<List<HostCredentialVO>> list() {
        return R.ok(hostProvisionService.listAll());
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasRole('USER')")
    public R<HostCredentialVO> getById(@PathVariable Long id) {
        return R.ok(hostProvisionService.getById(id));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('USER')")
    public R<Void> delete(@PathVariable Long id) {
        hostProvisionService.deleteById(id);
        return R.ok();
    }

    @PostMapping("/{id}/retry")
    @PreAuthorize("hasRole('USER')")
    public R<HostCredentialVO> retry(@PathVariable Long id) {
        HostCredentialVO vo = hostProvisionService.retry(id);
        return R.ok(vo);
    }

    public record TakeoverConfirmation(String confirmIp){}

    /** Operator-confirmed replacement of an unmanaged existing Agent installation. */
    @PostMapping("/{id}/takeover")
    @PreAuthorize("hasRole('USER')")
    public R<HostCredentialVO> takeover(@PathVariable Long id, @RequestBody TakeoverConfirmation confirmation) {
        return R.ok(hostProvisionService.takeover(id, confirmation.confirmIp()));
    }

    /** Explicitly forget the pinned SSH host key; the next deploy is TOFU again. */
    @PostMapping("/{id}/host-key/reset")
    @PreAuthorize("hasRole('USER')")
    public R<HostCredentialVO> resetHostKey(@PathVariable Long id) {
        return R.ok(hostProvisionService.resetHostKey(id));
    }

    @PostMapping("/reinstall/{agentId}")
    @PreAuthorize("hasRole('USER')")
    public R<HostCredentialVO> reinstall(@PathVariable String agentId) {
        HostCredentialVO vo = hostProvisionService.reinstall(agentId);
        return R.ok(vo);
    }

    @PostMapping("/reinstall/credential/{credentialId}")
    @PreAuthorize("hasRole('USER')")
    public R<HostCredentialVO> reinstallByCredential(@PathVariable Long credentialId) {
        HostCredentialVO vo = hostProvisionService.reinstallByCredentialId(credentialId);
        return R.ok(vo);
    }

    @PostMapping("/reinstall/batch")
    @PreAuthorize("hasRole('USER')")
    public R<List<HostCredentialVO>> batchReinstall(@RequestBody List<String> agentIds) {
        return R.ok(hostProvisionService.batchReinstall(agentIds));
    }

    @PostMapping("/uninstall/{agentId}")
    @PreAuthorize("hasRole('USER')")
    public R<HostCredentialVO> uninstall(
            @PathVariable String agentId,
            @com.easyshell.server.security.CurrentUser com.easyshell.server.security.ActiveUser actor) {
        Long credentialId = attempts.managedCredentialForAgent(agentId);
        if (credentialId == null) {
            throw new com.easyshell.server.common.exception.BusinessException(409, "UNINSTALL_NOT_MANAGED");
        }
        hostUninstallService.uninstallAndDelete(agentId, actor.id(), actor.username(), false);
        return R.ok(hostProvisionService.getById(credentialId));
    }

    @PostMapping("/deploy/batch")
    @PreAuthorize("hasRole('USER')")
    public R<List<com.easyshell.server.model.vo.HostDeployResult>> batchDeploy(@RequestBody List<Long> credentialIds) {
        return R.ok(hostProvisionService.batchDeploy(credentialIds));
    }

    @PostMapping("/import/csv")
    @PreAuthorize("hasRole('USER')")
    public R<com.easyshell.server.model.vo.HostImportResult> importCsv(@RequestParam("file") MultipartFile file) throws Exception {
        if (file.getSize() > 1024 * 1024) {
            throw new com.easyshell.server.common.exception.BusinessException(400, "CSV_TOO_LARGE");
        }
        return R.ok(hostProvisionService.importFromCsv(file.getInputStream()));
    }

    @GetMapping("/import/template")
    @PreAuthorize("hasRole('USER')")
    public ResponseEntity<byte[]> downloadTemplate() {
        byte[] content = hostProvisionService.generateCsvTemplate();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=host_import_template.csv")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(content);
    }

    @GetMapping("/unified-list")
    @PreAuthorize("hasRole('USER')")
    public R<List<HostCredentialVO>> unifiedList(
            @com.easyshell.server.security.CurrentUser com.easyshell.server.security.ActiveUser actor) {
        return R.ok(hostProvisionService.listAll());
    }

    @PostMapping("/{id}/reconcile")
    @PreAuthorize("hasRole('USER')")
    public R<HostCredentialVO> reconcile(@PathVariable Long id){
        attempts.queue(id,"INSPECT");
        return R.ok(hostProvisionService.getById(id));
    }

    @GetMapping("/{id}/attempts")
    @PreAuthorize("hasRole('USER')")
    public R<List<com.easyshell.server.model.vo.HostProvisionAttemptVO>> history(@PathVariable Long id,
            @RequestParam(defaultValue="20") int limit,@RequestParam(required=false) String before){
        return R.ok(attempts.history(id,limit,before));
    }

    @GetMapping("/{id}/attempts/{attemptId}")
    @PreAuthorize("hasRole('USER')")
    public R<com.easyshell.server.model.vo.HostProvisionAttemptVO> attempt(@PathVariable Long id,@PathVariable String attemptId){
        return R.ok(attempts.detail(id,attemptId));
    }

    public record ManagedIntent(String operation){}
    public record ManagedConfirmation(String confirmationId){}
    @PostMapping("/{id}/managed-confirmations")
    @PreAuthorize("hasRole('USER')")
    public R<com.easyshell.server.service.provision.HostProvisionAttempts.Confirmation> confirmable(@PathVariable Long id,@RequestBody ManagedIntent intent){
        return R.ok(attempts.prepareConfirmation(id,intent.operation()));
    }
    @PostMapping("/{id}/managed-operations")
    @PreAuthorize("hasRole('USER')")
    public R<HostCredentialVO> managed(@PathVariable Long id,@RequestBody ManagedConfirmation confirmation){
        attempts.consumeConfirmation(id,confirmation.confirmationId());
        return R.ok(hostProvisionService.getById(id));
    }
}
