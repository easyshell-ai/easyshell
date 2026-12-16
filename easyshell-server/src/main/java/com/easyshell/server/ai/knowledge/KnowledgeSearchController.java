package com.easyshell.server.ai.knowledge;

import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/knowledge")
@PreAuthorize("hasRole('USER')")
public class KnowledgeSearchController {
    private final KnowledgeSearchService search;
    private final LiteUserAccess users;

    public KnowledgeSearchController(KnowledgeSearchService search, LiteUserAccess users) {
        this.search = search;
        this.users = users;
    }

    public record Query(String query, String baseId, Integer limit, String connectorId) { }

    @PostMapping("/retrieve")
    public R<Map<String, Object>> retrieve(@RequestBody Query query, Authentication auth) {
        return R.ok(search.retrieve(users.requireActive(auth).getId(), query.query(), query.baseId(),
                query.limit() == null ? 5 : query.limit(), query.connectorId()));
    }

    @GetMapping("/blocks/{ref}")
    public R<Map<String, Object>> read(@PathVariable String ref,
                                       @RequestParam(defaultValue = "CURRENT") String direction,
                                       @RequestParam(required = false) String cursor,
                                       @RequestParam(required = false) String baseId,
                                       @RequestParam(required = false) String connectorId, Authentication auth) {
        return R.ok(search.read(users.requireActive(auth).getId(), ref, baseId, direction, cursor, connectorId));
    }
}
