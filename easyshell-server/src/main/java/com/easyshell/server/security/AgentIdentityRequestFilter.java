package com.easyshell.server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import com.easyshell.server.config.AgentIdentityTransportConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Bound before Jackson allocates strings, including chunked bodies and validation failures. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class AgentIdentityRequestFilter extends OncePerRequestFilter {
    static final int MAX_BODY = 8192;
    private final boolean loopbackEnabled;
    private final int identityPort;
    private final boolean allowInsecureHttp;
    public AgentIdentityRequestFilter(@Value(AgentIdentityTransportConfig.ENABLED) boolean loopbackEnabled,
            @Value(AgentIdentityTransportConfig.PORT) int identityPort,
            @Value("${easyshell.agent.bound.allow-insecure-http:true}") boolean allowInsecureHttp) {
        this.loopbackEnabled = loopbackEnabled;
        this.identityPort = identityPort;
        this.allowInsecureHttp = allowInsecureHttp;
    }
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !identityPath(request) && !identityConnector(request);
    }
    private boolean identityConnector(HttpServletRequest request) {
        return loopbackEnabled && request.getLocalPort() == identityPort;
    }
    private static boolean identityPath(HttpServletRequest request) {
        String path = request.getServletPath();
        return path.equals("/api/v1/agent/identity/bind") || path.equals("/api/v1/agent/identity/challenge")
                || path.equals("/api/v1/agent/identity/authenticate")
                || path.matches("/api/v1/hosts/[^/]+/identity/enrollment");
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        response.setHeader("Cache-Control", "no-store"); response.setHeader("Pragma", "no-cache");
        if (identityConnector(request) && !identityPath(request)) { response.setStatus(403); return; }
        // The normal API listener has no loopback exception: nginx can proxy public HTTP
        // from loopback. Only the opt-in dedicated loopback listener is an SSH relay target.
        String peer = request.getRemoteAddr();
        boolean loopback = "127.0.0.1".equals(peer) || "::1".equals(peer)
                || "0:0:0:0:0:0:0:1".equals(peer);
        boolean privateListener = identityConnector(request) && loopback && "127.0.0.1".equals(request.getLocalAddr());
        // Public plain HTTP is allowed for bound identity endpoints only when the operator
        // keeps the documented HTTP-compatible policy (default true). The dedicated loopback
        // listener remains available independently of this flag.
        boolean insecureIdentityAllowed = allowInsecureHttp && identityPath(request);
        if (!request.isSecure() && !privateListener && !insecureIdentityAllowed) { response.setStatus(403); return; }
        if (request.getContentLengthLong() > MAX_BODY) { response.setStatus(413); return; }
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) { response.setStatus(413); return; }
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override public ServletInputStream getInputStream() {
                var bytes = new ByteArrayInputStream(body);
                return new ServletInputStream() {
                    @Override public int read() { return bytes.read(); }
                    @Override public boolean isFinished() { return bytes.available() == 0; }
                    @Override public boolean isReady() { return true; }
                    @Override public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
                };
            }
        }, response);
    }
}
