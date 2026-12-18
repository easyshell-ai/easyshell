package com.easyshell.server.service;

import java.util.Map;

/** Freeze the global default once per batch, then apply the same rules as Agent polling. */
record HostBatchConfig(AgentConfigService config, String heartbeat) {
    HostBatchConfig(AgentConfigService config) {
        this(config, config.globalHeartbeat());
    }

    Map<String, Object> view(String stored) {
        return AgentConfigService.view(desired(stored));
    }

    Map<String, String> desired(String stored) {
        return AgentConfigService.effective(heartbeat, config.parseOverride(stored));
    }
}
