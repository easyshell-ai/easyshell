package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.security.JwtAuthenticationFilter;
import com.easyshell.server.security.WebSocketTicketStore;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * Issues a single-use ticket so browser WebSocket handshakes do not have to put the long-lived
 * access token in the URL. The ticket is bound to the current session generation and expires
 * after 30 seconds, or when it is consumed once.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/ws")
@RequiredArgsConstructor
public class WebSocketTicketController {

    private final WebSocketTicketStore tickets;

    @PostMapping("/ticket")
    @PreAuthorize("hasRole('USER')")
    public R<String> issue(@CurrentUser ActiveUser user, HttpServletRequest request) {
        Object generation = request.getAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION);
        Object expiresAt = request.getAttribute(JwtAuthenticationFilter.ATTR_SESSION_EXPIRES_AT);
        if (!(generation instanceof Long sessionGeneration)
                || !(expiresAt instanceof Instant sessionExpiresAt)
                || !sessionExpiresAt.isAfter(Instant.now())) {
            throw new BusinessException(401, "User session is no longer valid");
        }
        try {
            return R.ok(tickets.issue(user.id(), sessionGeneration, sessionExpiresAt));
        } catch (DataAccessException unavailable) {
            // Never log the ticket or the Redis value; only the failure category.
            log.warn("WebSocket ticket store unavailable: {}", unavailable.getClass().getSimpleName());
            throw new BusinessException(503, "WebSocket ticket store unavailable");
        }
    }
}
