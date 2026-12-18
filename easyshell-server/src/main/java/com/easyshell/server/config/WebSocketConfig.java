package com.easyshell.server.config;

import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.websocket.TaskLogWebSocketHandler;
import com.easyshell.server.websocket.TerminalWebSocketHandler;
import com.easyshell.server.websocket.WorkflowRunWebSocketHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

import java.util.Arrays;
import java.util.List;

@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

    private final TaskLogWebSocketHandler taskLogHandler;
    private final AgentWebSocketHandler agentHandler;
    private final TerminalWebSocketHandler terminalHandler;
    private final WorkflowRunWebSocketHandler workflowRunHandler;
    private final WebSocketAuthInterceptor webSocketAuthInterceptor;

    /**
     * Explicit origin whitelist. Empty (default) means "same origin only", which is what
     * the SPA needs; agents do not send an Origin header at all.
     */
    @Value("${easyshell.websocket.allowed-origins:}")
    private String allowedOrigins;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        List<String> origins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();

        registry.addHandler(new BoundedTextHandler(taskLogHandler), "/ws/task/log/*")
                .setAllowedOrigins(origins.toArray(new String[0]))
                .addInterceptors(webSocketAuthInterceptor);
        registry.addHandler(new BoundedTextHandler(agentHandler), "/ws/agent/*")
                .setAllowedOrigins(origins.toArray(new String[0]))
                .addInterceptors(webSocketAuthInterceptor);
        registry.addHandler(new BoundedTextHandler(terminalHandler), "/ws/terminal/*")
                .setAllowedOrigins(origins.toArray(new String[0]))
                .addInterceptors(webSocketAuthInterceptor);
        // Live workflow run channel (§6.4). The handshake authenticates only.
        // Check resource access in afterConnectionEstablished, matching /ws/task/log.
        registry.addHandler(new BoundedTextHandler(workflowRunHandler), "/ws/workflow/run/*")
                .setAllowedOrigins(origins.toArray(new String[0]))
                .addInterceptors(webSocketAuthInterceptor);
    }

    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        // Tomcat allocates both buffers eagerly for every connection, even idle Agents.
        container.setMaxTextMessageBufferSize(8192);
        container.setMaxBinaryMessageBufferSize(8192);
        // Reap idle sessions instead of keeping them forever (L9)
        container.setMaxSessionIdleTimeout(30 * 60 * 1000L);
        return container;
    }
}
