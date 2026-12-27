package xyz.apleax.ALogin.SQL.Migrate;

import java.util.ArrayList;
import java.util.List;

/**
 * 把 SQL 脚本拆成可逐条执行的语句：忽略 {@code --}、{@code #} 行注释和块注释，保留字符串/标识符内的分号。
 *
 * @author Apleax
 */
public final class SqlScriptSplitter {
    private SqlScriptSplitter() {
    }

    public static List<String> split(String script) {
        List<String> statements = new ArrayList<>();
        if (script == null || script.isBlank()) return statements;
        StringBuilder current = new StringBuilder();
        int length = script.length();
        int i = 0;
        while (i < length) {
            char c = script.charAt(i);
            if (c == '\'' || c == '"' || c == '`' || c == '[') {
                i = appendQuoted(script, i, current);
                continue;
            }
            if (c == '-' && i + 1 < length && script.charAt(i + 1) == '-') {
                i += 2;
                while (i < length && script.charAt(i) != '\n' && script.charAt(i) != '\r') i++;
                current.append(' ');
                continue;
            }
            if (c == '#') {
                i++;
                while (i < length && script.charAt(i) != '\n' && script.charAt(i) != '\r') i++;
                current.append(' ');
                continue;
            }
            if (c == '/' && i + 1 < length && script.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < length && !(script.charAt(i) == '*' && script.charAt(i + 1) == '/')) i++;
                i = Math.min(length, i + 2);
                current.append(' ');
                continue;
            }
            if (c == ';') {
                addStatement(statements, current);
                i++;
                continue;
            }
            current.append(c);
            i++;
        }
        addStatement(statements, current);
        return statements;
    }

    private static int appendQuoted(String script, int start, StringBuilder current) {
        char quote = script.charAt(start);
        char end = quote == '[' ? ']' : quote;
        current.append(quote);
        int i = start + 1;
        while (i < script.length()) {
            char c = script.charAt(i++);
            current.append(c);
            if (c == '\\' && quote != '`' && quote != '[' && i < script.length()) {
                current.append(script.charAt(i++));
                continue;
            }
            if (c == end) {
                if (i < script.length() && script.charAt(i) == end) {
                    current.append(script.charAt(i++));
                    continue;
                }
                break;
            }
        }
        return i;
    }

    private static void addStatement(List<String> statements, StringBuilder current) {
        String sql = current.toString().trim();
        if (!sql.isEmpty()) statements.add(sql);
        current.setLength(0);
    }
}
