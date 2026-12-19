package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.usage.ActualUsageQuery;
import com.easyshell.server.ai.usage.ActualUsageService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;

@RestController
@RequestMapping("/api/ai/usage")
public class ActualUsageController {
    private final ActualUsageService usage;
    private final LiteUserAccess users;

    public ActualUsageController(ActualUsageService usage, LiteUserAccess users) {
        this.usage = usage;
        this.users = users;
    }

    @GetMapping
    public R<ActualUsageService.Report> read(Authentication authentication,
            @RequestParam Instant from, @RequestParam Instant to,
            @RequestParam(defaultValue = "DAY") ActualUsageQuery.GroupBy groupBy,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) String agentId,
            @RequestParam(required = false) String sessionId,
            @RequestParam(defaultValue = "false") boolean includeDescendants,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size, @RequestParam java.util.Map<String, String> params) {
        users.requireActive(authentication);
        var query = new ActualUsageQuery(from, to, groupBy, model, agentId, sessionId, page, size, includeDescendants);
        return R.ok(usage.read(query, params));
    }
}
