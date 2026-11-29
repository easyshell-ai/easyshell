package com.easyshell.server.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Resolves the authenticated, currently active Lite account once per request.
 *
 * <p>Missing or non-user authentication is rejected with 401; a disabled or missing account is
 * rejected with 403. An optional argument is resolved to {@code null} only when the request has
 * no user principal at all, which is needed by bootstrap endpoints that also accept agent
 * credentials.</p>
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface CurrentUser {
    boolean required() default true;
}
