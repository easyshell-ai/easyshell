package com.easyshell.server.security;

/** The authenticated Lite account acting on the current request. */
public record ActiveUser(Long id, String username) {
}
