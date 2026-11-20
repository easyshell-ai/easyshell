package com.easyshell.server.security;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.ServletWebRequest;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CurrentUserArgumentResolverTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void loadsTheActiveUserOnceAndCachesItOnTheRequest() throws Exception {
        var users = mock(LiteUserAccess.class);
        var user = new User();
        user.setId(7L);
        user.setUsername("alice");
        when(users.requireActive(7L)).thenReturn(user);
        var resolver = new CurrentUserArgumentResolver(users);
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(new UsernamePasswordAuthenticationToken(7L, "alice", List.of()));
        var webRequest = new ServletWebRequest(request);
        var parameter = new MethodParameter(Probe.class.getMethod("required", ActiveUser.class), 0);

        ActiveUser first = resolver.resolveArgument(parameter, null, webRequest, null);
        ActiveUser second = resolver.resolveArgument(parameter, null, webRequest, null);

        assertThat(first).isEqualTo(new ActiveUser(7L, "alice"));
        assertThat(second).isEqualTo(first);
        verify(users, times(1)).requireActive(7L);
        assertThat(request.getAttribute(CurrentUserArgumentResolver.CACHED_USER_ATTRIBUTE)).isSameAs(user);
    }

    @Test
    void anonymousOrAgentPrincipalsAreUnauthorized() throws Exception {
        var resolver = new CurrentUserArgumentResolver(mock(LiteUserAccess.class));
        var parameter = new MethodParameter(Probe.class.getMethod("required", ActiveUser.class), 0);
        var anonymous = new ServletWebRequest(new MockHttpServletRequest());
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "key", "anonymous", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
        assertStatus(401, () -> resolver.resolveArgument(parameter, null, anonymous, null));

        var agentRequest = new MockHttpServletRequest();
        agentRequest.setUserPrincipal(new UsernamePasswordAuthenticationToken("agent-1", null, List.of()));
        assertStatus(401, () -> resolver.resolveArgument(parameter, null,
                new ServletWebRequest(agentRequest), null));
    }

    @Test
    void disabledAccountsAreForbidden() throws Exception {
        var repository = mock(UserRepository.class);
        var disabled = new User();
        disabled.setId(9L);
        disabled.setStatus(0);
        when(repository.findById(9L)).thenReturn(Optional.of(disabled));
        var resolver = new CurrentUserArgumentResolver(new LiteUserAccess(repository));
        var request = new MockHttpServletRequest();
        request.setUserPrincipal(new UsernamePasswordAuthenticationToken(9L, "bob", List.of()));
        var parameter = new MethodParameter(Probe.class.getMethod("required", ActiveUser.class), 0);

        assertStatus(403, () -> resolver.resolveArgument(parameter, null,
                new ServletWebRequest(request), null));
    }

    @Test
    void optionalUserIsNullWithoutAUserPrincipalButStillChecksDisabledAccounts() throws Exception {
        var users = mock(LiteUserAccess.class);
        var resolver = new CurrentUserArgumentResolver(users);
        var parameter = new MethodParameter(Probe.class.getMethod("optional", ActiveUser.class), 0);
        var agentRequest = new MockHttpServletRequest();
        agentRequest.setUserPrincipal(new UsernamePasswordAuthenticationToken("agent-1", null, List.of()));

        assertThat(resolver.resolveArgument(parameter, null, new ServletWebRequest(agentRequest), null))
                .isNull();
        verifyNoInteractions(users);

        var disabled = new User();
        disabled.setId(9L);
        disabled.setStatus(0);
        when(users.requireActive(9L)).thenThrow(new BusinessException(403, "Active user account required"));
        appUserRequest(agentRequest, 9L);
        assertStatus(403, () -> resolver.resolveArgument(parameter, null,
                new ServletWebRequest(agentRequest), null));
    }

    private static void appUserRequest(MockHttpServletRequest request, long userId) {
        request.setUserPrincipal(new UsernamePasswordAuthenticationToken(userId, "user", List.of()));
    }

    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(status));
    }

    @SuppressWarnings("unused")
    static class Probe {
        public void required(@CurrentUser ActiveUser user) { }
        public void optional(@CurrentUser(required = false) ActiveUser user) { }
    }
}
