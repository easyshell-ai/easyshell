package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** Tombstone for old clients: lite accounts do not configure resource grants. */
@RestController
@RequestMapping("/api/v1/host-acl")
@RequiredArgsConstructor
public class HostAclController {
    private final LiteUserAccess users;

    @RequestMapping({"", "/**"})
    public void removed(Authentication auth) {
        users.requireActive(auth != null && auth.getPrincipal() instanceof Long id ? id : null);
        throw new BusinessException(410, "Host authorization configuration has been removed");
    }
}
