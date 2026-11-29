package db.support;

import java.sql.SQLException;
import java.util.regex.Pattern;

/** Narrow decoder for MySQL CHECK_CLAUSE's escaped charset enum literals.
 * This is not a general SQL unescape: ordinary literals and quoted identifiers stay byte-identical.
 * Unknown escaped payloads fail closed rather than changing a CHECK's meaning. */
public final class MySqlCheckMetadata {
    private static final Pattern ENUM_LITERAL = Pattern.compile("_[A-Za-z0-9]+\\\\'([A-Z0-9_]+)\\\\'");
    private MySqlCheckMetadata() {}

    public static String executable(String expression) throws SQLException {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < expression.length();) {
            char ch = expression.charAt(i);
            if (ch == '\'' || ch == '`' || ch == '"') {
                char quote = ch;
                result.append(ch); i++;
                boolean closed = false;
                while (i < expression.length()) {
                    ch = expression.charAt(i++); result.append(ch);
                    if (ch == '\\' && quote != '`' && i < expression.length()) {
                        result.append(expression.charAt(i++));
                    } else if (ch == quote) {
                        if (i < expression.length() && expression.charAt(i) == quote) {
                            result.append(expression.charAt(i++));
                        } else { closed = true; break; }
                    }
                }
                if (!closed) throw invalid();
            } else if (ch == '_' && (i == 0 || !Character.isJavaIdentifierPart(expression.charAt(i - 1)))) {
                var match = ENUM_LITERAL.matcher(expression).region(i, expression.length());
                if (match.lookingAt()) {
                    String token = match.group();
                    int delimiter = token.indexOf('\\');
                    result.append(token, 0, delimiter).append('\'').append(match.group(1)).append('\'');
                    i = match.end();
                } else { result.append(ch); i++; }
            } else {
                // An unhandled escape outside a quoted token must never reach executable DDL.
                if (ch == '\\') throw invalid();
                result.append(ch); i++;
            }
        }
        return result.toString();
    }

    private static SQLException invalid() {
        return new SQLException("UNSUPPORTED_MYSQL_CHECK_METADATA_ESCAPE", "45000");
    }
}
