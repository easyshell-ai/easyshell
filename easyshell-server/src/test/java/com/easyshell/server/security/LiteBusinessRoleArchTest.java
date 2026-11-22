package com.easyshell.server.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lite 业务角色架构锁：账号只用于认证与审计，所有有效账号能力相同。
 *
 * <p>生产代码不得授予或引用 {@code ROLE_ADMIN/ROLE_SUPER_ADMIN/ROLE_OPERATOR/ROLE_VIEWER}，
 * 也不得用 {@code @PreAuthorize} 按业务角色区分。{@code hasRole('USER')} 只是登录门槛，
 * 保留；任何新增注解都必须显式修改本测试，避免旧 RBAC 行为静默复活。</p>
 */
class LiteBusinessRoleArchTest {

    private static final Path PRODUCTION_SOURCES = Path.of("src/main/java");
    private static final List<String> LEGACY_ROLE_MARKERS = List.of(
            "ROLE_ADMIN", "ROLE_SUPER_ADMIN", "ROLE_OPERATOR", "ROLE_VIEWER", "hasAnyRole");
    private static final Pattern PRE_AUTHORIZE =
            Pattern.compile("@PreAuthorize\\(\\s*\"([^\"]+)\"\\s*\\)");
    private static final Set<String> ALLOWED_LOGIN_GATES =
            Set.of("hasRole('USER')", "isAuthenticated()");

    @Test
    @DisplayName("生产代码不得授予或引用旧业务角色 authority")
    void productionCodeDoesNotGrantLegacyBusinessRoles() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path file : productionSources()) {
            List<String> lines = Files.readAllLines(file);
            for (int line = 0; line < lines.size(); line++) {
                for (String marker : LEGACY_ROLE_MARKERS) {
                    if (lines.get(line).contains(marker)) {
                        violations.add(PRODUCTION_SOURCES.relativize(file) + ":" + (line + 1)
                                + " contains " + marker);
                    }
                }
            }
        }
        assertThat(violations)
                .as("viewer/operator/admin/super_admin must not be granted in production code")
                .isEmpty();
    }

    @Test
    @DisplayName("@PreAuthorize 只能使用登录门槛，不得按业务角色区分")
    void preAuthorizeOnlyUsesLoginGate() throws IOException {
        List<String> violations = new ArrayList<>();
        int scanned = 0;
        for (Path file : productionSources()) {
            Matcher matcher = PRE_AUTHORIZE.matcher(Files.readString(file));
            while (matcher.find()) {
                scanned++;
                String expression = matcher.group(1).trim();
                if (!ALLOWED_LOGIN_GATES.contains(expression)) {
                    violations.add(PRODUCTION_SOURCES.relativize(file) + " uses " + expression);
                }
            }
        }
        assertThat(scanned).as("the @PreAuthorize scan must not silently match nothing").isPositive();
        assertThat(violations)
                .as("only hasRole('USER') and isAuthenticated() are allowed login gates")
                .isEmpty();
    }

    private static List<Path> productionSources() throws IOException {
        try (var files = Files.walk(PRODUCTION_SOURCES)) {
            return files.filter(path -> path.toString().endsWith(".java")).toList();
        }
    }
}
