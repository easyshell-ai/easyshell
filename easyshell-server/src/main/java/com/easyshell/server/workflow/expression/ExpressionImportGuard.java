package com.easyshell.server.workflow.expression;

import java.util.List;

/**
 * Runtime denylist for expression imports (B5 H1). {@code ExpressionImportGuardTest}
 * checks the other half through source scanning.
 *
 * <p>M1 uses an allowlisted recursive-descent parser instead of SpEL or OGNL,
 * which can expose remote code execution primitives. This is a second line of
 * defense: reject reflection, process, environment, clock, and randomness tokens
 * even if the parser is later made more permissive.</p>
 */
public final class ExpressionImportGuard {

    /** Disallowed tokens, matched case-insensitively. The lexer handles structural characters. */
    private static final List<String> FORBIDDEN_TOKENS = List.of(
            "runtime", "processbuilder", "getclass", "class.forname", "forname",
            "java.lang", "java.io", "java.nio", "java.net",
            "system.exit", "system.getenv", "system.getproperty", "system.clearproperty",
            "reflect.", "thread.", "scriptengine", "classloader",
            "now(", "random(", "uuid(", "currenttimemillis", "nanotime",
            "eval(", "exec(", "t(", "new ", "import "
    );

    private ExpressionImportGuard() {
    }

    /**
     * Check an expression for disallowed tokens.
     *
     * @throws ExpressionException with EXPRESSION_FORBIDDEN_TOKEN if any rule matches
     */
    public static void check(String expression) {
        if (expression == null) {
            return;
        }
        String lower = expression.toLowerCase(java.util.Locale.ROOT);
        for (String token : FORBIDDEN_TOKENS) {
            if (lower.contains(token)) {
                throw new ExpressionException(ExpressionException.FORBIDDEN,
                        "表达式含禁用语义 '" + token.trim() + "'，已拒绝求值");
            }
        }
    }

    /** Full list of disallowed tokens, for tests and documentation. */
    public static List<String> forbiddenTokens() {
        return FORBIDDEN_TOKENS;
    }
}
