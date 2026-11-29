package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.JwtAuthenticationFilter;
import com.easyshell.server.security.WebSocketTicketStore;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebSocketTicketControllerTest {

    private final WebSocketTicketStore tickets = mock(WebSocketTicketStore.class);
    private final WebSocketTicketController controller = new WebSocketTicketController(tickets);

    @Test
    void issueBindsCurrentSessionGenerationAndExpiry() {
        Instant expiresAt = Instant.now().plusSeconds(120);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION, 3L);
        request.setAttribute(JwtAuthenticationFilter.ATTR_SESSION_EXPIRES_AT, expiresAt);
        when(tickets.issue(7L, 3L, expiresAt)).thenReturn("ticket-value");

        var response = controller.issue(new ActiveUser(7L, "alice"), request);

        assertThat(response.getData()).isEqualTo("ticket-value");
        verify(tickets).issue(7L, 3L, expiresAt);
    }

    @Test
    void missingSessionAttributesFailClosed() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION, 3L);
        request.setAttribute(JwtAuthenticationFilter.ATTR_SESSION_EXPIRES_AT, Instant.now().minusSeconds(1));

        assertThatThrownBy(() -> controller.issue(new ActiveUser(7L, "alice"), request))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(401));
    }

    @Test
    void redisFailureReturnsServiceUnavailable() {
        Instant expiresAt = Instant.now().plusSeconds(120);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(JwtAuthenticationFilter.ATTR_SESSION_GENERATION, 3L);
        request.setAttribute(JwtAuthenticationFilter.ATTR_SESSION_EXPIRES_AT, expiresAt);
        when(tickets.issue(7L, 3L, expiresAt))
                .thenThrow(new RedisConnectionFailureException("redis unavailable"));

        assertThatThrownBy(() -> controller.issue(new ActiveUser(7L, "alice"), request))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getCode()).isEqualTo(503));
    }
}
