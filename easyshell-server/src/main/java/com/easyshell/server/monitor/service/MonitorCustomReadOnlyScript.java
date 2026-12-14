package com.easyshell.server.monitor.service;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** Compiles an AWK subset to a single numeric Linux monitor. Admission is separate from dispatch authorization. */
public final class MonitorCustomReadOnlyScript {
    public static final String SYNTAX = """
            Submit one ASCII line in one of these forms:
            awk 'NR == 1 { print EXPRESSION }' /proc/loadavg
            awk 'NR == 1 { print EXPRESSION }' /proc/uptime
            awk '$1 == "MemAvailable:" { print EXPRESSION }' /proc/meminfo
            Use fields $1 to $3 for load averages, $1 and $2 for uptime/idle seconds, and $2 for a meminfo value.
            The meminfo selector may name another key, for example "Active(file):".
            Expressions must reference a numeric field. Use binary + - * /, parentheses, and unsigned decimal
            constants (up to 12 integer digits and 9 fractional digits, no leading zeros or exponent).
            For example: awk '$1 == "Active(file):" { print $2 / 1024 }' /proc/meminfo
            Source is at most 256 characters; at most 16 operands and 8 levels of parentheses.
            The script emits one finite number or fails without a sample. Set the metric unit separately.
            """;

    private static final int MAX_SOURCE_LENGTH = 256;
    private static final int MAX_SCRIPT_LENGTH = 4096;
    private static final int MAX_OPERANDS = 16;
    private static final int MAX_DEPTH = 8;
    private static final String SOURCE_MARKER = " # easyshell-monitor-v1 ";
    private static final Pattern SOURCE = Pattern.compile(
            "awk +'(NR *== *1|\\$1 *== *\"[A-Za-z][A-Za-z0-9_]{0,31}(?:\\([A-Za-z]{1,8}\\))?:\")"
                    + " *\\{ *print +([0-9$ .+*/()-]+)\\}' +(/proc/(?:loadavg|uptime|meminfo))");
    private static final Pattern DECIMAL = Pattern.compile("(?:0|[1-9][0-9]{0,11})(?:\\.[0-9]{1,9})?");

    // AWK's locale can affect numeric input and printf. Procfs uses ASCII decimal points.
    // Parse its integer and fractional parts separately, then normalize printf's decimal point.
    private static final String AWK_FUNCTIONS =
            "function decimal(text, parts, fraction, scale) { split(text, parts, /[.]/); "
                    + "fraction = parts[2] + 0; "
                    + "for (scale = length(parts[2]); scale; scale--) fraction /= 10; return parts[1] + fraction } "
                    + "function bounded(value) { if (!(-1e100 <= value && value <= 1e100)) exit 1; return value } "
                    + "function divide(left, right) { if (right == 0) exit 1; return bounded(left / right) } "
                    + "function emit(value, text, point, indexOfPoint) { "
                    + "text = sprintf(\"%.15g\", value); point = sprintf(\"%.1f\", 0.5); "
                    + "point = substr(point, 2, length(point) - 2); indexOfPoint = index(text, point); "
                    + "if (indexOfPoint) text = substr(text, 1, indexOfPoint - 1) \".\" "
                    + "substr(text, indexOfPoint + length(point)); "
                    + "if (text !~ /^-?[0-9]+([.][0-9]+)?([eE][+-]?[0-9]+)?$/) exit 1; print text } ";

    private MonitorCustomReadOnlyScript() { }

    /** Returns exactly the shell content to persist, hash, and dispatch; throws for invalid source. */
    public static String compile(String source) {
        if (source == null || source.length() > MAX_SOURCE_LENGTH) throw invalidSource();
        var match = SOURCE.matcher(source);
        if (!match.matches()) throw invalidSource();

        String selector = match.group(1);
        String path = match.group(3);
        boolean meminfo = path.equals("/proc/meminfo");
        if (meminfo != selector.startsWith("$1")) throw invalidSource();

        String selectedRow = meminfo ? "$1 == " + selector.substring(selector.indexOf('"')) : "NR == 1";
        Expression expression = new Expression(match.group(2), meminfo ? 2 : 1, path.equals("/proc/loadavg") ? 3 : 2);
        String calculation = expression.parse();

        StringBuilder script = new StringBuilder("awk '").append(AWK_FUNCTIONS).append(selectedRow).append(" { seen++; ");
        for (int field : expression.fields) {
            script.append("if (length($").append(field).append(") <= 32 && $").append(field)
                    .append(" ~ /^[0-9]+([.][0-9]+)?$/) f").append(field)
                    .append(" = decimal($").append(field).append("); else invalid = 1; ");
        }
        return script.append("} END { if (seen != 1) exit 1; if (invalid) exit 1; emit(")
                .append(calculation).append(") }' ").append(path).append(SOURCE_MARKER).append(source).toString();
    }

    /** True only for the exact compiled shell content, including its version and source comment. */
    public static boolean accepts(String script) {
        if (script == null || script.length() > MAX_SCRIPT_LENGTH) return false;
        int marker = script.indexOf(SOURCE_MARKER);
        if (marker < 0) return false;
        try {
            return script.equals(compile(script.substring(marker + SOURCE_MARKER.length())));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static IllegalArgumentException invalidSource() {
        return new IllegalArgumentException("Invalid custom read-only monitor script");
    }

    private static final class Expression {
        private final String input;
        private final int firstField;
        private final int lastField;
        private final Set<Integer> fields = new LinkedHashSet<>();
        private int cursor;
        private int operands;

        private Expression(String input, int firstField, int lastField) {
            this.input = input;
            this.firstField = firstField;
            this.lastField = lastField;
        }

        private String parse() {
            String result = sum(0);
            if (peek() != '\0' || fields.isEmpty()) throw invalidSource();
            return result;
        }

        private String sum(int depth) {
            String result = product(depth);
            while (peek() == '+' || peek() == '-') {
                char operator = input.charAt(cursor++);
                result = "bounded(" + result + " " + operator + " " + product(depth) + ")";
            }
            return result;
        }

        private String product(int depth) {
            String result = operand(depth);
            while (peek() == '*' || peek() == '/') {
                char operator = input.charAt(cursor++);
                String right = operand(depth);
                result = operator == '*' ? "bounded(" + result + " * " + right + ")"
                        : "divide(" + result + ", " + right + ")";
            }
            return result;
        }

        private String operand(int depth) {
            if (peek() == '(') {
                if (depth == MAX_DEPTH) throw invalidSource();
                cursor++;
                String result = sum(depth + 1);
                if (peek() != ')') throw invalidSource();
                cursor++;
                return result;
            }
            if (++operands > MAX_OPERANDS) throw invalidSource();
            if (peek() == '$') {
                cursor++;
                if (cursor == input.length()) throw invalidSource();
                int field = input.charAt(cursor++) - '0';
                if (field < firstField || field > lastField) throw invalidSource();
                fields.add(field);
                return "f" + field;
            }

            int start = cursor;
            while (cursor < input.length() && "0123456789.".indexOf(input.charAt(cursor)) >= 0) cursor++;
            String literal = input.substring(start, cursor);
            if (!DECIMAL.matcher(literal).matches()) throw invalidSource();
            return literal;
        }

        private char peek() {
            while (cursor < input.length() && input.charAt(cursor) == ' ') cursor++;
            return cursor == input.length() ? '\0' : input.charAt(cursor);
        }
    }
}
