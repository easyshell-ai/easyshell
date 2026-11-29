package com.easyshell.server.security;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.core.MethodParameter;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.security.Principal;

/**
 * Single HTTP entry point for "who is the current active user".
 *
 * <p>The account is loaded once per request and cached in a request attribute so later
 * {@code @CurrentUser} parameters never repeat the database lookup. Controllers must use the
 * returned identity for actor ids and audit names instead of parsing the principal and checking
 * {@code sys_user.status} themselves.</p>
 */
@Component
@RequiredArgsConstructor
public class CurrentUserArgumentResolver implements HandlerMethodArgumentResolver {
    static final String CACHED_USER_ATTRIBUTE = CurrentUserArgumentResolver.class.getName() + ".USER";

    private final LiteUserAccess users;

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.hasParameterAnnotation(CurrentUser.class)
                && ActiveUser.class.isAssignableFrom(parameter.getParameterType());
    }

    @Override
    public ActiveUser resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                      NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        CurrentUser annotation = parameter.getParameterAnnotation(CurrentUser.class);
        boolean required = annotation == null || annotation.required();
        HttpServletRequest request = webRequest.getNativeRequest(HttpServletRequest.class);
        if (request != null && request.getAttribute(CACHED_USER_ATTRIBUTE) instanceof User cached) {
            return activeUser(cached);
        }

        Authentication authentication = authentication(webRequest);
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || !(authentication.getPrincipal() instanceof Long userId)) {
            if (!required) return null;
            throw new BusinessException(401, "User authentication required");
        }

        User user = users.requireActive(userId);
        if (request != null) request.setAttribute(CACHED_USER_ATTRIBUTE, user);
        return activeUser(user);
    }

    private static Authentication authentication(NativeWebRequest webRequest) {
        Principal principal = webRequest.getUserPrincipal();
        if (principal instanceof Authentication authentication) return authentication;
        return SecurityContextHolder.getContext().getAuthentication();
    }

    private static ActiveUser activeUser(User user) {
        return new ActiveUser(user.getId(), user.getUsername());
    }
}
