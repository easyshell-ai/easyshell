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
 * Enforce Lite's business-role architecture: accounts serve authentication and
 * audit, and all active accounts have equal capabilities.
 *
 * <p>Production code must not grant or reference
 * {@code ROLE_ADMIN/ROLE_SUPER_ADMIN/ROLE_OPERATOR/ROLE_VIEWER} or distinguish
 * business roles with {@code @PreAuthorize}. Retain {@code hasRole('USER')}
 * for authentication. Change this test explicitly for any new annotation to
 * prevent the old RBAC behavior from returning silently.</p>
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
    @DisplayName("@PreAuthorize only checks login and ownership of individual operations plans")
    void preAuthorizeOnlyUsesLoginAndPlanOwnershipGates() throws IOException, ReflectiveOperationException {
        record Gate(Path source, String expression) {}
        List<Gate> resourceGates = new ArrayList<>();
        int scanned = 0;
        for (Path file : productionSources()) {
            Matcher matcher = PRE_AUTHORIZE.matcher(Files.readString(file));
            while (matcher.find()) {
                scanned++;
                String expression = matcher.group(1).trim();
                if (!ALLOWED_LOGIN_GATES.contains(expression)) {
                    resourceGates.add(new Gate(PRODUCTION_SOURCES.relativize(file), expression));
                }
            }
        }
        assertThat(scanned).as("the @PreAuthorize scan must not silently match nothing").isPositive();
        // Pin delete, the versioned run entry and the controller's composed annotation.
        Path ops = Path.of("com/easyshell/server/ai/ops");
        var planOwner = new Gate(ops.resolve("AiOpsPlans.java"),
                "@monitorProbeAccess.ownsPlan(authentication.principal, #p0)");
        var endpointOwner = new Gate(ops.resolve("AiOpsController.java"),
                "hasRole('USER') and @monitorProbeAccess.ownsPlan(authentication.principal, #planId)");
        assertThat(resourceGates).containsExactlyInAnyOrder(planOwner, planOwner, endpointOwner);
        var plans = Class.forName("com.easyshell.server.ai.ops.AiOpsPlans");
        var gate = org.springframework.security.access.prepost.PreAuthorize.class;
        assertThat(plans.getMethod("delete", long.class).getAnnotation(gate).value()).isEqualTo(planOwner.expression());
        assertThat(plans.getMethod("run", long.class, long.class, Long.class).getAnnotation(gate).value())
                .isEqualTo(planOwner.expression());
    }

    private static List<Path> productionSources() throws IOException {
        try (var files = Files.walk(PRODUCTION_SOURCES)) {
            return files.filter(path -> path.toString().endsWith(".java")).toList();
        }
    }
}
