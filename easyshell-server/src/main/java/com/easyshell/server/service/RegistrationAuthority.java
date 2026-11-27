package com.easyshell.server.service;

/**
 * How an agent registration request authenticated itself. The registration policy differs
 * for a shared bootstrap secret / legacy agent token and for a real user account: only a user
 * may explicitly bring a retired host identity back.
 */
public record RegistrationAuthority(Kind kind, Long userId, String username) {

    public enum Kind { LEGACY_TOKEN, REGISTER_SECRET, USER, BOOTSTRAP }

    public RegistrationAuthority {
        if (kind == null) {
            throw new IllegalArgumentException("Registration authority kind is required");
        }
        if (kind == Kind.USER && (userId == null || username == null || username.isBlank())) {
            throw new IllegalArgumentException("A user registration authority requires the acting account");
        }
    }

    public static RegistrationAuthority legacyToken() {
        return new RegistrationAuthority(Kind.LEGACY_TOKEN, null, null);
    }

    public static RegistrationAuthority registerSecret() {
        return new RegistrationAuthority(Kind.REGISTER_SECRET, null, null);
    }

    public static RegistrationAuthority user(Long userId, String username) {
        return new RegistrationAuthority(Kind.USER, userId, username);
    }

    public static RegistrationAuthority bootstrap() {
        return new RegistrationAuthority(Kind.BOOTSTRAP, null, null);
    }

    public boolean isUser() {
        return kind == Kind.USER;
    }
}
