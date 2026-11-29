package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.HostActionRequest;
import com.easyshell.server.model.vo.HostActionVO;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.HostActionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Host power/Agent restart actions. Install, bootstrap and config endpoints stay separate. */
@RestController
@RequestMapping("/api/v1/host")
@RequiredArgsConstructor
public class HostActionController {

    private final HostActionService hostActions;

    @PostMapping("/{agentId}/actions")
    @PreAuthorize("hasRole('USER')")
    public R<HostActionVO> request(@PathVariable String agentId,
                                   @Valid @RequestBody HostActionRequest request,
                                   @CurrentUser ActiveUser actor) {
        return R.ok(hostActions.request(agentId, request, actor));
    }

    @GetMapping("/{agentId}/actions")
    @PreAuthorize("hasRole('USER')")
    public R<List<HostActionVO>> list(@PathVariable String agentId,
                                      @RequestParam(defaultValue = "20") int limit,
                                      @CurrentUser ActiveUser actor) {
        return R.ok(hostActions.list(agentId, limit, actor));
    }
}
