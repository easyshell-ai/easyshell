package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Automatic;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Available;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Save;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Trial;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.TrialResult;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.Version;
import com.easyshell.server.ai.knowledge.external.ConnectorDtos.View;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/knowledge/connectors")
@PreAuthorize("hasRole('USER')")
public class ConnectorController {
    private final ConnectorService connectors;
    private final LiteUserAccess users;

    public ConnectorController(ConnectorService connectors, LiteUserAccess users) {
        this.connectors = connectors;
        this.users = users;
    }

    @GetMapping
    public R<List<View>> list(Authentication auth) {
        return R.ok(connectors.list(users.requireActive(auth).getId()));
    }

    @GetMapping("/available")
    public R<List<Available>> available(Authentication auth) {
        return R.ok(connectors.available(users.requireActive(auth).getId()));
    }

    @PostMapping
    public R<View> create(@RequestBody Save body, Authentication auth) {
        return R.ok(connectors.create(users.requireActive(auth).getId(), body));
    }

    @PutMapping("/{id}")
    public R<View> update(@PathVariable String id, @RequestBody Save body, Authentication auth) {
        return R.ok(connectors.update(users.requireActive(auth).getId(), id, body));
    }

    @PostMapping("/{id}/test")
    public R<TrialResult> test(@PathVariable String id, @RequestBody Version body, Authentication auth) {
        return R.ok(connectors.test(users.requireActive(auth).getId(), id, body.version()));
    }

    @PostMapping("/{id}/try")
    public R<TrialResult> trial(@PathVariable String id, @RequestBody Trial body, Authentication auth) {
        return R.ok(connectors.trial(users.requireActive(auth).getId(), id, body.version(), body.query()));
    }

    @PostMapping("/{id}/enable")
    public R<View> enable(@PathVariable String id, @RequestBody Version body, Authentication auth) {
        return R.ok(connectors.enabled(users.requireActive(auth).getId(), id, body.version(), true));
    }

    @PostMapping("/{id}/disable")
    public R<View> disable(@PathVariable String id, @RequestBody Version body, Authentication auth) {
        return R.ok(connectors.enabled(users.requireActive(auth).getId(), id, body.version(), false));
    }

    @PostMapping("/{id}/automatic")
    public R<View> automatic(@PathVariable String id, @RequestBody Automatic body, Authentication auth) {
        return R.ok(connectors.automatic(users.requireActive(auth).getId(), id, body));
    }
}
