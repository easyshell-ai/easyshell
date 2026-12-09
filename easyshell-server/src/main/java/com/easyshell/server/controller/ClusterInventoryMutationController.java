package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterInventoryMutationService;
import com.easyshell.server.service.ClusterInventoryMutationService.DeletePreview;
import com.easyshell.server.service.ClusterInventoryMutationService.MembershipChange;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/cluster/{clusterId}")
@PreAuthorize("hasRole('USER')")
public class ClusterInventoryMutationController {
    private final ClusterInventoryMutationService mutations;
    private final AuditLogService audit;

    @GetMapping("/delete-preview")
    public R<DeletePreview> previewDelete(@PathVariable long clusterId, @CurrentUser ActiveUser actor) {
        return R.ok(mutations.previewDelete(clusterId, actor));
    }

    @PostMapping("/delete-confirmed")
    public R<Void> delete(@PathVariable long clusterId, @RequestBody ConfirmDelete request,
                          @CurrentUser ActiveUser actor, HttpServletRequest http) {
        mutations.delete(clusterId, request.confirmation(), actor);
        audit.log(actor.id(), actor.username(), "DELETE_CLUSTER", "cluster",
                Long.toString(clusterId), null, http.getRemoteAddr(), "success");
        return R.ok();
    }

    @PostMapping("/membership-change")
    public R<Void> membership(@PathVariable long clusterId, @RequestBody MembershipChange change,
                              @CurrentUser ActiveUser actor, HttpServletRequest http) {
        mutations.changeMembership(clusterId, change, actor);
        audit.log(actor.id(), actor.username(), change.operation() == ClusterInventoryMutationService.MembershipOperation.ADD
                        ? "ADD_CLUSTER_AGENTS" : "REMOVE_CLUSTER_AGENTS", "cluster",
                Long.toString(clusterId), String.join(",", change.generations().keySet()), http.getRemoteAddr(), "success");
        return R.ok();
    }

    public record ConfirmDelete(String confirmation) { }
}
