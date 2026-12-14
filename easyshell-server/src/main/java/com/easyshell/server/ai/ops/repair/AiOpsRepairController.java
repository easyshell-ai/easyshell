package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/ops")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class AiOpsRepairController {
    private final AiOpsRepairLibrary library;
    private final LiteUserAccess users;

    @GetMapping("/experiences")
    public R<List<AiOpsRepairLibrary.Experience>> experiences(Authentication auth) {
        return R.ok(library.list(users.requireActive(auth).getId()));
    }

    @GetMapping("/incidents/{id}/repair")
    public R<AiOpsRepairLibrary.Detail> repair(@PathVariable long id, Authentication auth) {
        return R.ok(library.details(users.requireActive(auth).getId(), id));
    }

    @GetMapping("/script-versions/{id}")
    public R<AiOpsRepairLibrary.Version> version(@PathVariable long id, Authentication auth) {
        return R.ok(library.version(users.requireActive(auth).getId(), id));
    }

    @PostMapping("/authorizations/{id}/revoke")
    public R<Void> revoke(@PathVariable long id, Authentication auth) {
        library.revoke(users.requireActive(auth).getId(), id);
        return R.ok();
    }
}
