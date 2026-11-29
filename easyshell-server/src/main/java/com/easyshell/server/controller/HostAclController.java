package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import org.springframework.web.bind.annotation.*;

/** Tombstone for old clients: lite accounts do not configure resource grants. */
@RestController
@RequestMapping("/api/v1/host-acl")
public class HostAclController {

    @RequestMapping({"", "/**"})
    public void removed(@CurrentUser ActiveUser actor) {
        throw new BusinessException(410, "Host authorization configuration has been removed");
    }
}
