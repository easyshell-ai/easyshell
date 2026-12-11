package com.easyshell.server.workflow.expression;

import com.jayway.jsonpath.JsonPath;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fail-closed workflow expression evaluator (§2.5, M1 subset).
 *
 * <p>Workflows can be shared or imported, so their expressions are untrusted.
 * Use an allowlisted recursive-descent parser instead of a general-purpose expression
 * engine. The lexer recognizes paths, numbers, single-quoted strings, true, false,
 * null, comparisons, contains, and boolean operators. It rejects characters and
 * constructs outside the supported syntax.</p>
 *
 * <p>Tests enforce the B5 constraints: H1 disallows imports ({@link ExpressionImportGuard}
 * and {@code ExpressionImportGuardTest}); H2 permits only JsonPath {@code read()};
 * H3 limits expressions to 512 characters; H5 limits AST depth to 32 and prohibits
 * time and random functions. H4 checks that at least 200 disallowed expressions
 * raise {@code EXPRESSION_SYNTAX_ERROR}.</p>
 *
 * <p>{@link #evaluate} throws {@link ExpressionException} if evaluation fails.
 * Callers close an invalid edge or record a warning for an invalid condition node
 * instead of allowing the failure to authorize an edge.</p>
 */
public final class ExpressionEvaluator {

    /** H3: maximum expression length. */
    public static final int MAX_EXPRESSION_LENGTH = 512;

    /** H5: maximum AST depth. */
    public static final int MAX_AST_DEPTH = 32;

    /** Template interpolation: ${path}. */
    private static final Pattern TEMPLATE_REF = Pattern.compile("\\$\\{([^{}]*)}");

    /** {{NAME}} placeholders for notification and approval templates. ShellSafeRenderer handles script bodies. */
    private static final Pattern NAMED_SLOT = Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}}");

    /** Normalize bracketed keys: nodes['disk'].output.x becomes nodes.disk.output.x. */
    private static final Pattern BRACKET_KEY = Pattern.compile("\\[\\s*'([^']*)'\\s*]|\\[\\s*\"([^\"]*)\"\\s*]");

    private static final Set<String> COMPARISON_OPS = Set.of("==", "!=", ">", "<", ">=", "<=", "contains");

    /** A valid path has a namespace followed by identifiers or quoted bracket keys, such as nodes['disk']. */
    private static final java.util.regex.Pattern VALID_PATH = java.util.regex.Pattern.compile(
            "^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*|\\['[^']+']|\\[\"[^\"]+\"])*$");

    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    public ExpressionEvaluator(com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    // ==================================================================
    // Public API
    // ==================================================================

    /**
     * Evaluate a condition, throwing {@link ExpressionException} on invalid input so callers can fail closed.
     */
    public boolean evaluate(String expression, VariableResolver resolver) {
        if (expression == null || expression.isBlank()) {
            // Missing or blank conditions are unconditional (§4.1).
            return true;
        }
        List<Token> tokens = tokenize(expression);
        Parser parser = new Parser(tokens, expression);
        Node ast = parser.parse();
        parser.expectEnd();
        return evaluateNode(ast, resolver);
    }

    /**
     * Parse the expression at publish time without evaluating it.
     *
     * @return validation errors, or an empty list for valid syntax
     */
    public List<String> staticAnalyze(String expression) {
        List<String> errors = new ArrayList<>();
        if (expression == null || expression.isBlank()) {
            return errors;
        }
        try {
            ExpressionImportGuard.check(expression);
            List<Token> tokens = tokenize(expression);
            Parser parser = new Parser(tokens, expression);
            parser.parse();
            parser.expectEnd();
        } catch (ExpressionException e) {
            errors.add(e.getCode() + ": " + e.getMessage());
        }
        return errors;
    }

    /**
     * Replace {@code ${path}} with its resolved value (§2.5).
     *
     * <p>Use this for non-shell contexts such as notify messageTemplate and approval
     * detailTemplate. A missing reference throws {@link ExpressionException} instead
     * of silently rendering as empty.</p>
     *
     * @param parameters optional values for {{NAME}} placeholders, as expressions or literals
     * @param warnings optional warning sink, for example when null renders as an empty string
     */
    public String renderTemplate(String template, java.util.Map<String, String> parameters,
                                 VariableResolver resolver, java.util.function.Consumer<String> warnings) {
        if (template == null || template.isEmpty()) {
            return template;
        }
        // 1. Resolve {{NAME}} placeholders from parameters, which may be expressions or literals.
        String step1 = template;
        if (parameters != null && !parameters.isEmpty()) {
            Matcher slot = NAMED_SLOT.matcher(template);
            StringBuilder sb = new StringBuilder();
            while (slot.find()) {
                String name = slot.group(1);
                String raw = parameters.get(name);
                if (raw == null) {
                    throw new ExpressionException(ExpressionException.REFERENCE_NOT_FOUND,
                            "模板参数 {{" + name + "}} 未提供取值");
                }
                slot.appendReplacement(sb, Matcher.quoteReplacement(
                        resolveTemplateValue(raw, resolver, warnings)));
            }
            slot.appendTail(sb);
            step1 = sb.toString();
        }
        // 2. Resolve ${path} references.
        Matcher ref = TEMPLATE_REF.matcher(step1);
        StringBuilder sb = new StringBuilder();
        while (ref.find()) {
            String path = ref.group(1).trim();
            Object value = resolvePath(path, resolver);
            ref.appendReplacement(sb, Matcher.quoteReplacement(
                    renderWithWarnings(value, warnings)));
        }
        ref.appendTail(sb);
        String rendered = sb.toString();
        // 3. A remaining "${" indicates an unclosed interpolation. Reject it rather than sending it as text.
        if (rendered.contains("${")) {
            // Do not echo the rendered text: it may contain upstream output or credentials, and the error reaches node_run and the API.
            throw new ExpressionException(ExpressionException.SYNTAX,
                    "模板含未闭合的 ${ 插值（已隐去渲染结果）");
        }
        return rendered;
    }

    /** Render a single expression or literal as a string. */
    public String resolveTemplateValue(String raw, VariableResolver resolver,
                                       java.util.function.Consumer<String> warnings) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("${") && trimmed.endsWith("}")) {
            Object value = resolvePath(trimmed.substring(2, trimmed.length() - 1).trim(), resolver);
            return renderWithWarnings(value, warnings);
        }
        return raw;
    }

    /**
     * Collect referenced node keys so publish-time validation can require them all to be ancestors (§11.1).
     */
    public Set<String> referencedNodeKeys(String expression) {
        return referencedNodeKeys(expression, java.util.Map.of());
    }

    /**
     * Resolve outputVar aliases to their writer nodes, matching {@link VariableResolver}.
     * An alias must not let an expression or edge condition bypass ancestor validation.
     *
     * @param aliases map from outputVar to nodeKey
     */
    public Set<String> referencedNodeKeys(String expression, java.util.Map<String, String> aliases) {
        Set<String> keys = new TreeSet<>();
        if (expression == null || expression.isBlank()) {
            return keys;
        }
        for (Token token : tokenize(expression)) {
            if (token.kind == Kind.PATH) {
                collectNodeKeys(token.text, keys, aliases);
            }
        }
        return keys;
    }

    private void collectNodeKeys(String path, Set<String> keys, java.util.Map<String, String> aliases) {
        String normalized = normalizePath(path);
        String[] segments = normalized.split("\\.");
        if (segments.length >= 2 && "nodes".equals(segments[0])) {
            keys.add(segments[1]);
            return;
        }
        if (segments.length >= 1 && aliases != null) {
            String writer = aliases.get(segments[0]);
            if (writer != null) {
                keys.add(writer);
            }
        }
    }

    // ==================================================================
    // Lexing
    // ==================================================================

    private enum Kind {PATH, NUMBER, STRING, BOOL, NULL, OP, EOF}

    private record Token(Kind kind, String text, int position) {
    }

    private List<Token> tokenize(String expression) {
        if (expression.length() > MAX_EXPRESSION_LENGTH) {
            throw new ExpressionException(ExpressionException.LIMIT,
                    "表达式长度 " + expression.length() + " 超过上限 " + MAX_EXPRESSION_LENGTH);
        }
        ExpressionImportGuard.check(expression);
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        int n = expression.length();
        while (i < n) {
            char c = expression.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            // Inside single-quoted strings, two adjacent quotes represent one literal quote, matching ShellSafeRenderer.singleQuote.
            if (c == '\'') {
                int j = i + 1;
                StringBuilder sb = new StringBuilder();
                boolean closed = false;
                while (j < n) {
                    char d = expression.charAt(j);
                    if (d == '\'') {
                        if (j + 1 < n && expression.charAt(j + 1) == '\'') {
                            sb.append('\'');
                            j += 2;
                            continue;
                        }
                        closed = true;
                        j++;
                        break;
                    }
                    sb.append(d);
                    j++;
                }
                if (!closed) {
                    throw new ExpressionException(ExpressionException.SYNTAX,
                            "字符串字面量未闭合（位置 " + i + "）");
                }
                tokens.add(new Token(Kind.STRING, sb.toString(), i));
                i = j;
                continue;
            }
            // Numbers
            if (Character.isDigit(c) || (c == '-' && i + 1 < n && Character.isDigit(expression.charAt(i + 1))
                    && !tokens.isEmpty() && isOperator(tokens.get(tokens.size() - 1)))) {
                int j = i;
                if (expression.charAt(j) == '-') {
                    j++;
                }
                while (j < n && (Character.isDigit(expression.charAt(j)) || expression.charAt(j) == '.')) {
                    j++;
                }
                String text = expression.substring(i, j);
                try {
                    Double.parseDouble(text);
                } catch (NumberFormatException e) {
                    throw new ExpressionException(ExpressionException.SYNTAX, "数字字面量非法: " + text);
                }
                tokens.add(new Token(Kind.NUMBER, text, i));
                i = j;
                continue;
            }
            // Paths and keywords
            if (isPathStart(c)) {
                int j = i;
                while (j < n && isPathChar(expression.charAt(j))) {
                    j++;
                }
                String text = expression.substring(i, j);
                Kind kind = Kind.PATH;
                if ("true".equals(text) || "false".equals(text)) {
                    kind = Kind.BOOL;
                } else if ("null".equals(text)) {
                    kind = Kind.NULL;
                } else if (COMPARISON_OPS.contains(text)) {
                    kind = Kind.OP;
                } else if (!VALID_PATH.matcher(text).matches()) {
                    // Empty segments, unclosed brackets, and unquoted bracket keys are syntax errors.
                    // Reject them during lexing so evaluation cannot mistake them for missing variables.
                    throw new ExpressionException(ExpressionException.SYNTAX,
                            "路径形态非法: " + text + "（位置 " + i + "）");
                }
                tokens.add(new Token(kind, text, i));
                i = j;
                continue;
            }
            // After the path or keyword branch, try to match the next operator in order.
            String op = matchOperator(expression, i);
            if (op != null) {
                tokens.add(new Token(Kind.OP, op, i));
                i += op.length();
                continue;
            }
            throw new ExpressionException(ExpressionException.SYNTAX,
                    "非法字符 '" + c + "'（位置 " + i + "）：表达式只支持路径/数字/字符串/比较运算符");
        }
        tokens.add(new Token(Kind.EOF, "<eof>", n));
        return tokens;
    }

    private static boolean isOperator(Token token) {
        return token.kind == Kind.OP && COMPARISON_OPS.contains(token.text);
    }

    private static boolean isPathStart(char c) {
        return Character.isLetter(c) || c == '_' || c == '[';
    }

    private static boolean isPathChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '[' || c == ']'
                || c == '\'' || c == '"';
    }

    /** Match operators longest first: &&, ||, ==, !=, >=, <=, >, <, and contains. */
    private static String matchOperator(String s, int i) {
        for (String op : new String[]{"==", "!=", ">=", "<=", "&&", "||", ">", "<"}) {
            if (s.startsWith(op, i)) {
                return op;
            }
        }
        if (s.startsWith("contains", i)) {
            return "contains";
        }
        return null;
    }

    // ==================================================================
    // Grammar (recursive descent)
    // ==================================================================

    private static final class Parser {
        private final List<Token> tokens;
        private final String source;
        private int pos;

        Parser(List<Token> tokens, String source) {
            this.tokens = tokens;
            this.source = source;
        }

        Node parse() {
            return parseOr(0);
        }

        private Node parseOr(int depth) {
            enter(depth);
            Node left = parseAnd(depth + 1);
            while (peekOp("||")) {
                next();
                Node right = parseAnd(depth + 1);
                left = new OrNode(left, right);
            }
            return left;
        }

        private Node parseAnd(int depth) {
            enter(depth);
            Node left = parseComparison(depth + 1);
            while (peekOp("&&")) {
                next();
                Node right = parseComparison(depth + 1);
                left = new AndNode(left, right);
            }
            return left;
        }

        private Node parseComparison(int depth) {
            enter(depth);
            Operand left = parseOperand(depth + 1);
            if (peek().kind == Kind.OP && COMPARISON_OPS.contains(peek().text)) {
                String op = next().text;
                Operand right = parseOperand(depth + 1);
                return new ComparisonNode(left, op, right);
            }
            return new TruthNode(left);
        }

        private Operand parseOperand(int depth) {
            enter(depth);
            Token token = next();
            return switch (token.kind) {
                case PATH -> new PathOperand(token.text);
                case NUMBER -> new LiteralOperand(Double.parseDouble(token.text));
                case STRING -> new LiteralOperand(token.text);
                case BOOL -> new LiteralOperand(Boolean.parseBoolean(token.text));
                case NULL -> new LiteralOperand(null);
                default -> throw new ExpressionException(ExpressionException.SYNTAX,
                        "期望操作数，实际遇到 '" + token.text + "'（位置 " + token.position + "）");
            };
        }

        private void enter(int depth) {
            if (depth > MAX_AST_DEPTH) {
                throw new ExpressionException(ExpressionException.LIMIT,
                        "表达式 AST 深度超过上限 " + MAX_AST_DEPTH);
            }
        }

        private Token peek() {
            return tokens.get(pos);
        }

        private Token next() {
            Token token = tokens.get(pos);
            if (token.kind != Kind.EOF) {
                pos++;
            }
            return token;
        }

        private boolean peekOp(String op) {
            Token token = peek();
            return token.kind == Kind.OP && op.equals(token.text);
        }

        private void expectEnd() {
            Token token = peek();
            if (token.kind != Kind.EOF) {
                throw new ExpressionException(ExpressionException.SYNTAX,
                        "表达式末尾存在多余内容 '" + token.text + "'（位置 " + token.position + "），来源: " + source);
            }
        }
    }

    // ==================================================================
    // AST
    // ==================================================================

    private interface Node {
    }

    private record OrNode(Node left, Node right) implements Node {
    }

    private record AndNode(Node left, Node right) implements Node {
    }

    private record ComparisonNode(Operand left, String op, Operand right) implements Node {
    }

    private record TruthNode(Operand operand) implements Node {
    }

    private interface Operand {
    }

    private record LiteralOperand(Object value) implements Operand {
    }

    private record PathOperand(String rawPath) implements Operand {
    }

    // ==================================================================
    // Evaluation
    // ==================================================================

    private boolean evaluateNode(Node node, VariableResolver resolver) {
        if (node instanceof OrNode or) {
            return evaluateNode(or.left(), resolver) || evaluateNode(or.right(), resolver);
        }
        if (node instanceof AndNode and) {
            return evaluateNode(and.left(), resolver) && evaluateNode(and.right(), resolver);
        }
        if (node instanceof ComparisonNode cmp) {
            return evaluateComparison(cmp, resolver);
        }
        if (node instanceof TruthNode truth) {
            return truthiness(value(truth.operand(), resolver));
        }
        throw new ExpressionException(ExpressionException.SYNTAX, "无法求值的表达式节点");
    }

    private boolean evaluateComparison(ComparisonNode cmp, VariableResolver resolver) {
        Object left = value(cmp.left(), resolver);
        Object right = value(cmp.right(), resolver);
        String op = cmp.op();
        return switch (op) {
            case "==" -> equals(left, right);
            case "!=" -> !equals(left, right);
            case ">", "<", ">=", "<=" -> compare(left, right, op);
            case "contains" -> contains(left, right);
            default -> throw new ExpressionException(ExpressionException.SYNTAX, "未知运算符 " + op);
        };
    }

    /** Resolve an operand. A missing path raises REFERENCE_NOT_FOUND instead of producing a value. */
    private Object value(Operand operand, VariableResolver resolver) {
        if (operand instanceof LiteralOperand literal) {
            return literal.value();
        }
        if (operand instanceof PathOperand path) {
            return resolvePath(path.rawPath(), resolver);
        }
        throw new ExpressionException(ExpressionException.SYNTAX, "无法求值的操作数");
    }

    private Object resolvePath(String rawPath, VariableResolver resolver) {
        String path = normalizePath(rawPath);
        Optional<Object> resolved = resolver.resolve(path);
        if (resolved.isEmpty()) {
            throw new ExpressionException(ExpressionException.REFERENCE_NOT_FOUND,
                    "引用的变量不存在: " + path);
        }
        return resolved.get();
    }

    /** Normalize bracketed keys and trim surrounding whitespace. */
    public static String normalizePath(String rawPath) {
        String path = rawPath == null ? "" : rawPath.trim();
        Matcher m = BRACKET_KEY.matcher(path);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement("." + (m.group(1) != null ? m.group(1) : m.group(2))));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static boolean equals(Object left, Object right) {
        if (left == null || right == null) {
            return left == null && right == null;
        }
        if (left instanceof Number ln && right instanceof Number rn) {
            return Double.compare(ln.doubleValue(), rn.doubleValue()) == 0;
        }
        // If one side is numeric and the other is a string that can be parsed as a number, compare numerically.
        Double ln = com.easyshell.server.workflow.model.ValueType.asDouble(left);
        Double rn = com.easyshell.server.workflow.model.ValueType.asDouble(right);
        if (ln != null && rn != null) {
            return Double.compare(ln, rn) == 0;
        }
        if (left instanceof String ls && right instanceof String rs) {
            return ls.equals(rs);
        }
        if (left instanceof Boolean lb && right instanceof Boolean rb) {
            return lb.equals(rb);
        }
        return false;
    }

    private boolean compare(Object left, Object right, String op) {
        Double ln = com.easyshell.server.workflow.model.ValueType.asDouble(left);
        Double rn = com.easyshell.server.workflow.model.ValueType.asDouble(right);
        if (ln == null || rn == null) {
            throw new ExpressionException(ExpressionException.TYPE_MISMATCH,
                    "运算符 " + op + " 需要可比较的操作数，实际 "
                            + com.easyshell.server.workflow.model.ValueType.describe(left) + " 与 "
                            + com.easyshell.server.workflow.model.ValueType.describe(right));
        }
        int cmp = Double.compare(ln, rn);
        return switch (op) {
            case ">" -> cmp > 0;
            case "<" -> cmp < 0;
            case ">=" -> cmp >= 0;
            case "<=" -> cmp <= 0;
            default -> throw new ExpressionException(ExpressionException.SYNTAX, "未知比较运算符 " + op);
        };
    }

    private boolean contains(Object left, Object right) {
        if (left instanceof String ls && right instanceof String rs) {
            return ls.contains(rs);
        }
        if (left instanceof List<?> list) {
            return list.contains(right);
        }
        throw new ExpressionException(ExpressionException.TYPE_MISMATCH,
                "contains 需要字符串或数组左操作数，实际 "
                        + com.easyshell.server.workflow.model.ValueType.describe(left));
    }

    /** For a bare operand, use its boolean value, parse "true" and "false", or treat a nonzero number as true. */
    private boolean truthiness(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            if ("true".equalsIgnoreCase(s.trim())) {
                return true;
            }
            if ("false".equalsIgnoreCase(s.trim())) {
                return false;
            }
            throw new ExpressionException(ExpressionException.TYPE_MISMATCH,
                    "条件表达式需要布尔值，实际 string (\"" + s + "\")");
        }
        Double d = com.easyshell.server.workflow.model.ValueType.asDouble(value);
        if (d != null) {
            return d != 0d;
        }
        throw new ExpressionException(ExpressionException.TYPE_MISMATCH,
                "条件表达式需要布尔值，实际 "
                        + com.easyshell.server.workflow.model.ValueType.describe(value));
    }

    // ==================================================================
    // JsonPath (H2: use read() only)
    // ==================================================================

    /**
     * Read from JSON text at the given path using only JsonPath {@code read()} (H2).
     *
     * @return the value, or {@code null} if the path is missing or the JSON is invalid
     */
    public static Object readJsonPath(String json, String path) {
        if (json == null || json.isEmpty() || path == null || path.isEmpty()) {
            return null;
        }
        String expression = path.startsWith("$") ? path : "$." + path;
        try {
            // H2 permits only JsonPath read(); do not write values or mutate a compiled path.
            return JsonPath.read(json, expression);
        } catch (Exception e) {
            // Treat invalid upstream JSON, such as a truncated preview, as missing so the caller can fail closed.
            return null;
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** Adapt a warning list to a Consumer<String>, including when the list is absent. */
    private static String renderWithWarnings(Object value, java.util.function.Consumer<String> warnings) {
        if (warnings == null) {
            return com.easyshell.server.workflow.model.ValueType.renderToString(value, null);
        }
        List<String> collected = new ArrayList<>();
        String rendered = com.easyshell.server.workflow.model.ValueType.renderToString(value, collected);
        collected.forEach(warnings);
        return rendered;
    }

    /** Parse JSON as an object for tests. Return null for invalid JSON. */
    public static Object parseJson(String json) {
        try {
            return JSON_MAPPER.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
