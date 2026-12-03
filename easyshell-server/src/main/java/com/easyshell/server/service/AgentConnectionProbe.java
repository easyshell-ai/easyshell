package com.easyshell.server.service;

import com.easyshell.server.websocket.AgentWebSocketHandler;
import org.springframework.stereotype.Service;

/**
 * Read-only connection fact for admission checks outside the transport package. This is a
 * probe, not an authorization boundary; dispatch still revalidates the identity fence.
 */
@Service
public class AgentConnectionProbe {
    private final AgentWebSocketHandler handler;

    public AgentConnectionProbe(AgentWebSocketHandler handler) {
        this.handler = handler;
    }

    public boolean isBoundConnected(String agentId) {
        return handler.isBoundConnected(agentId);
    }

    public boolean isConnected(String agentId) {
        return handler.isAgentConnected(agentId);
    }
}
