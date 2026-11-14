package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.vo.HostGeoVO;
import com.easyshell.server.service.geo.HostGeoService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/host")
@PreAuthorize("hasRole('USER')")
public class HostGeoController {
    private final HostGeoService service;

    public HostGeoController(HostGeoService service) { this.service = service; }

    @GetMapping("/{agentId}/geo")
    public R<HostGeoVO> read(@PathVariable String agentId, Authentication authentication,
                           HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return R.ok(service.read(agentId, authentication));
    }
}
