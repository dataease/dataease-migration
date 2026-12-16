package com.dataease.migration.service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** MySQL metadata and DDL handling shared by JDBC migration and logical backups. */
public final class MySqlSchema {
    private MySqlSchema() {}

    private static final String BACKTICK_IDENTIFIER = "`(?:``|[^`])*`";
    private static final String BARE_IDENTIFIER = "[\\p{Alnum}_$\\x{0080}-\\x{FFFF}]++";
    private static final Pattern FUNCTION_CALL =
            Pattern.compile("\\s*\\.\\s*(?:" + BACKTICK_IDENTIFIER + "|" + BARE_IDENTIFIER + ")\\s*\\(");
    private static final Pattern SQL_TOKENS = sqlTokens(false, false);
    private static final Pattern SQL_TOKENS_ANSI = sqlTokens(true, false);
    private static final Pattern SQL_TOKENS_NO_ESCAPES = sqlTokens(false, true);
    private static final Pattern SQL_TOKENS_ANSI_NO_ESCAPES = sqlTokens(true, true);

    public record Definition(String sql, String sqlMode) {}

    public record Column(String name, String type) {
        public String selectExpression() {
            String id = ShellEscaper.sqlIdentifier(name);
            // Even getString() on a DATETIME can move a value across a JVM daylight-saving gap.
            // Read wall times as server text, with TIMESTAMP already in the UTC session.
            return switch (type) {
                case "date", "datetime", "time", "timestamp" -> "CAST(" + id + " AS CHAR) AS " + id;
                default -> id;
            };
        }
    }

    // TIMESTAMP is converted on both read and write according to the session time zone.
    public static void useUtc(Connection connection) throws SQLException {
        execute(connection, "SET SESSION time_zone = '+00:00'");
    }

    public static void preserveZeroIds(Connection connection) throws SQLException {
        execute(connection, "SET SESSION sql_mode = CONCAT_WS(',', NULLIF(@@SESSION.sql_mode,''), 'NO_AUTO_VALUE_ON_ZERO')");
    }

    public static List<Column> writableColumns(Connection connection, String database, String table) throws SQLException {
        List<Column> columns = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COLUMN_NAME,GENERATION_EXPRESSION,DATA_TYPE FROM INFORMATION_SCHEMA.COLUMNS"
                        + " WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION")) {
            query.setString(1, database); query.setString(2, table);
            try (ResultSet result = query.executeQuery()) {
                while (result.next()) {
                    String expression = result.getString(2);
                    if (expression == null || expression.isBlank())
                        columns.add(new Column(result.getString(1), result.getString(3)));
                }
            }
        }
        if (columns.isEmpty()) throw new SQLException("没有读到可复制的字段：" + table);
        return columns;
    }

    // SHOW FULL TABLES returns names in no particular dependency order.
    public static void createViews(Connection target, List<String> views, String sourceDatabase, String targetDatabase)
            throws SQLException {
        List<String> pending = new ArrayList<>();
        for (String view : views)
            pending.add(rewriteDatabaseReference(new Definition(view, null), sourceDatabase, targetDatabase, true));
        while (!pending.isEmpty()) {
            int count = pending.size();
            SQLException unresolved = null;
            for (Iterator<String> it = pending.iterator(); it.hasNext(); ) {
                String ddl = it.next();
                try {
                    execute(target, ddl);
                    it.remove();
                } catch (SQLException error) {
                    if (error.getErrorCode() != 1146) throw error; // Missing underlying table or view.
                    unresolved = error;
                }
            }
            if (pending.size() == count) throw unresolved;
        }
    }

    public static void create(Connection target, Definition definition, String sourceDatabase, String targetDatabase)
            throws SQLException {
        String sql = rewriteDatabaseReference(definition, sourceDatabase, targetDatabase, false);
        if (definition.sqlMode() == null) {
            execute(target, sql);
            return;
        }
        // Stored objects retain the SQL mode active when their body is created.
        execute(target, "SET @de_migration_previous_sql_mode = @@SESSION.sql_mode");
        try (PreparedStatement mode = target.prepareStatement("SET SESSION sql_mode = ?")) {
            mode.setString(1, definition.sqlMode());
            mode.execute();
            execute(target, sql);
        } finally {
            execute(target, "SET SESSION sql_mode = @de_migration_previous_sql_mode");
        }
    }

    public static Definition read(Connection connection, String type, String database, String object)
            throws SQLException {
        String statement = "SHOW CREATE " + type + " " + qualifiedName(database, object);
        try (Statement query = connection.createStatement(); ResultSet result = query.executeQuery(statement)) {
            if (!result.next()) {
                throw new SQLException("无法读取 " + type + " 定义：" + object);
            }
            ResultSetMetaData metadata = result.getMetaData();
            String sql = null;
            String sqlMode = null;
            for (int column = 1; column <= metadata.getColumnCount(); column++) {
                String label = metadata.getColumnLabel(column);
                if (label.startsWith("Create ") || label.contains("Statement")) {
                    sql = result.getString(column);
                } else if ("sql_mode".equalsIgnoreCase(label)) {
                    sqlMode = result.getString(column);
                }
            }
            if (sql == null || sql.isBlank()) {
                throw new SQLException("数据库未返回对象创建语句：" + object);
            }
            return new Definition(sql, sqlMode);
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    static String qualifiedName(String database, String object) {
        return ShellEscaper.sqlIdentifier(database) + "." + ShellEscaper.sqlIdentifier(object);
    }

    private static String rewriteDatabaseReference(Definition definition, String sourceDatabase, String targetDatabase,
            boolean view) {
        if (sourceDatabase.equals(targetDatabase)) {
            return definition.sql();
        }
        List<String> modes = definition.sqlMode() == null ? List.of() : List.of(definition.sqlMode().split(","));
        boolean ansiQuotes = modes.contains("ANSI_QUOTES");
        boolean noEscapes = modes.contains("NO_BACKSLASH_ESCAPES");
        Pattern tokens = ansiQuotes ? (noEscapes ? SQL_TOKENS_ANSI_NO_ESCAPES : SQL_TOKENS_ANSI)
                : (noEscapes ? SQL_TOKENS_NO_ESCAPES : SQL_TOKENS);
        String backtickName = ShellEscaper.sqlIdentifier(sourceDatabase);
        String doubleQuotedName = '"' + sourceDatabase.replace("\"", "\"\"") + '"';
        String replacement = Matcher.quoteReplacement(ShellEscaper.sqlIdentifier(targetDatabase));
        Matcher matcher = tokens.matcher(definition.sql());
        StringBuilder rewritten = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group("qualifier");
            if (sourceDatabase.equals(name) || backtickName.equals(name) || (ansiQuotes && doubleQuotedName.equals(name))) {
                // SHOW CREATE VIEW, read in the source schema, omits that schema from table
                // references. A matching column qualifier is a table or alias. Only a stored
                // function can still have an explicit local schema qualifier here.
                if (view && !FUNCTION_CALL.matcher(definition.sql()).region(matcher.end(), definition.sql().length()).lookingAt())
                    continue;
                matcher.appendReplacement(rewritten, replacement);
            }
        }
        return matcher.appendTail(rewritten).toString();
    }

    private static Pattern sqlTokens(boolean ansiQuotes, boolean noEscapes) {
        String singleQuotedString = quotedToken('\'', !noEscapes);
        String doubleQuotedToken = quotedToken('"', !ansiQuotes && !noEscapes);
        String quotedNames = ansiQuotes ? BACKTICK_IDENTIFIER + "|" + doubleQuotedToken : BACKTICK_IDENTIFIER;
        String comments = "/\\*.*?\\*/|(?:#|--(?=\\s)).*?(?=\\R|\\z)";
        // Match literals and comments as a whole before considering identifiers.
        return Pattern.compile("(?s)" + comments + "|" + singleQuotedString
                + (ansiQuotes ? "" : "|" + doubleQuotedToken)
                + "|(?<qualifier>" + quotedNames + "|" + BARE_IDENTIFIER + ")(?=\\s*\\.)|" + quotedNames + "|" + BARE_IDENTIFIER);
    }

    private static String quotedToken(char quote, boolean backslashEscapes) {
        String escape = backslashEscapes ? "\\\\.|" : "";
        String ordinary = "[^" + quote + (backslashEscapes ? "\\\\" : "") + "]++";
        return quote + "(?:" + quote + quote + "|" + escape + ordinary + ")*+" + quote;
    }
}
