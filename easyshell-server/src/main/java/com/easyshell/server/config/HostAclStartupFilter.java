package com.easyshell.server.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/** Blocks traffic until identity/default-data startup commits, independent of ACL state. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class HostAclStartupFilter extends OncePerRequestFilter {
    private final HostAclStartupBarrier barrier;
    private final com.easyshell.server.service.SetupService setup;

    public HostAclStartupFilter(HostAclStartupBarrier barrier, com.easyshell.server.service.SetupService setup) {
        this.barrier = barrier;
        this.setup = setup;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!barrier.isOpen()) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return;
        }
        String path = request.getRequestURI().substring(request.getContextPath().length());
        boolean initialized;
        try {
            initialized = setup.isInitialized();
        } catch (RuntimeException unavailable) {
            initialized = false;
        }
        if (!initialized && !allowedDuringSetup(request.getMethod(), path)
                && (path.startsWith("/api/") || path.equals("/api") || path.startsWith("/ws/") || path.equals("/ws")
                || path.startsWith("/actuator/") || path.equals("/actuator"))) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setCharacterEncoding("UTF-8");
            response.setContentType("application/json");
            response.setHeader("Cache-Control", "no-store");
            response.getWriter().write("{\"code\":503,\"message\":\"SETUP_REQUIRED\",\"data\":null}");
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean allowedDuringSetup(String method, String path) {
        return ("GET".equals(method) && (path.equals("/api/v1/setup/status")
                || path.equals("/api/health") || path.equals("/actuator/health")))
                || ("POST".equals(method) && (path.equals("/api/v1/setup/complete")
                || path.equals("/api/v1/auth/login") || path.equals("/api/v1/auth/refresh")))
                || path.equals("/error");
    }
}
