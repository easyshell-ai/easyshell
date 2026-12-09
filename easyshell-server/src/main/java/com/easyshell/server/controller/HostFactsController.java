package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.facts.HostFactsService;
import com.easyshell.server.service.facts.HostFactsView;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/hosts/{agentId}/facts")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class HostFactsController {
    private final HostFactsService facts;

    @GetMapping
    public R<HostFactsView> read(@PathVariable String agentId, @RequestParam(required = false) Long runId,
                                 @CurrentUser ActiveUser actor) {
        return R.ok(facts.read(agentId, actor.id(), runId));
    }

    @PostMapping("/detect")
    public R<HostFactsView.Run> detect(@PathVariable String agentId, @CurrentUser ActiveUser actor) {
        return R.ok(facts.detect(agentId, actor.id()));
    }
}
