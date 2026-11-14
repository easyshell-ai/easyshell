package com.easyshell.server.security.team;

import com.easyshell.server.common.result.R;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Fixed Team protocol responses at the filter boundary, before MVC exception advice. */
public final class TeamAuthenticationResponses implements AuthenticationEntryPoint, AccessDeniedHandler {
    private final ObjectMapper objectMapper;

    public TeamAuthenticationResponses(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record Error(String reason, boolean retryable) {}
    public record Data(Error error) {}

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException ignored) throws IOException {
        write(response, HttpServletResponse.SC_UNAUTHORIZED, "AUTH_REQUIRED");
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response,
                       AccessDeniedException ignored) throws IOException {
        write(response, HttpServletResponse.SC_FORBIDDEN, "ACCESS_DENIED");
    }

    private void write(HttpServletResponse response, int status, String reason) throws IOException {
        response.setStatus(status);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(),
                R.of(status, reason, new Data(new Error(reason, false))));
    }
}
