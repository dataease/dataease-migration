package com.dataease.migration.operations.exec;

import static com.dataease.migration.operations.exec.HostCommands.text;

import com.dataease.migration.model.DatabaseInfo;
import com.dataease.migration.service.MySqlJdbc;
import com.dataease.migration.service.MySqlSchema;
import com.dataease.migration.service.SshCommandExecutor;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Component;

import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Logical MySQL archive. Binary values remain bytes; DDL and stored objects are preserved. */
@Component
public class DatabaseArchive {
    private static final Pattern COLUMN_NAME = Pattern.compile("^\\s*(`(?:``|[^`])+`|\"(?:\"\"|[^\"])+\")\\s+");
    private final ObjectMapper json;
    private final HostCommands host;
    private final ComposeManager compose;

    public DatabaseArchive(ObjectMapper json, HostCommands host, ComposeManager compose) {
        this.json = json;
        this.host = host;
        this.compose = compose;
    }

    public Connection connect(Map<String, Object> i, Map<String, String> c)
            throws SQLException {
        return connect(i, c, true);
    }

    public Connection connectServer(Map<String, Object> i, Map<String, String> c)
            throws SQLException {
        return connect(i, c, false);
    }

    record Route(Map<String, Object> instance, SshCommandExecutor.LocalForward forward)
            implements AutoCloseable {
        DatabaseInfo databaseInfo(Map<String, String> credentials) {
            return databaseInfo(credentials, text(instance, "dbName", ""));
        }

        private DatabaseInfo databaseInfo(Map<String, String> credentials, String database) {
            String host = text(instance, "dbHost", text(instance, "host", ""));
            if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
            String url = "jdbc:mariadb://" + host + ":" + text(instance, "dbPort", "3306") + "/" + database
                    + "?connectTimeout=15000&socketTimeout=600000&sslMode=disable&allowPublicKeyRetrieval=true";
            return new DatabaseInfo(url, credentials.getOrDefault("dbUser", text(instance, "dbUser", "dataease")),
                    credentials.getOrDefault("dbPassword", ""));
        }

        @Override public void close() { if (forward != null) forward.close(); }
    }

    Route route(Map<String, Object> instance, Map<String, String> credentials) throws SQLException {
        if (!ComposeManager.usesPrivateMysql(instance)) return new Route(instance, null);
        try {
            String destination = compose.privateMysqlAddress(instance, credentials);
            Map<String, Object> local = new LinkedHashMap<>(instance);
            if ("local".equals(instance.get("connection"))) {
                local.put("dbHost", destination);
                local.put("dbPort", 3306);
                return new Route(local, null);
            }
            var forward = host.forwardDatabase(instance, credentials, destination);
            local.put("dbHost", "127.0.0.1");
            local.put("dbPort", forward.port());
            return new Route(local, forward);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if ("local".equals(instance.get("connection")))
                throw new SQLException("无法确认本机内置 MySQL 的容器归属、运行状态或独立网络地址。", failure);
            throw new SQLException("无法通过 SSH 访问受管的内置 MySQL，请核对容器状态与 SSH 转发权限。", failure);
        }
    }

    private Connection connect(Map<String, Object> i, Map<String, String> c, boolean selectDatabase)
            throws SQLException {
        if (!text(i, "dbType", "MySQL").equals("MySQL"))
            throw new IllegalArgumentException("首版自动数据备份仅支持MySQL");
        String name = text(i, "dbName", "");
        if (!name.matches("[A-Za-z0-9_.$-]+")) throw new IllegalArgumentException("数据库名称无效");
        Route route = route(i, c);
        try {
            Connection connection = MySqlJdbc.connect(route.databaseInfo(c, selectDatabase ? name : ""));
            if (route.forward() == null) return connection;
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        try {
                            return method.invoke(connection, args);
                        } catch (InvocationTargetException error) {
                            throw error.getCause();
                        } finally {
                            if ("close".equals(method.getName()) || "abort".equals(method.getName())) route.close();
                        }
                    });
        } catch (SQLException | RuntimeException failure) {
            try {
                if (failure instanceof SQLException sql && route.forward() != null
                        && sql.getSQLState() != null && sql.getSQLState().startsWith("08")
                        && route.forward().administrativelyProhibited())
                    throw HostCommands.forwardingDenied("内置 MySQL 端口", 3306).asSqlFailure(sql);
                throw failure;
            } finally {
                route.close();
            }
        }
    }

    public record DatabaseState(String identity, boolean present) {}

    /** Observe the managed server without requiring a database that a failed DROP may have removed. */
    public DatabaseState observe(Map<String, Object> instance, Map<String, String> credentials)
            throws SQLException {
        try (Connection connection = connectServer(instance, credentials);
                Statement query = connection.createStatement()) {
            query.setQueryTimeout(10);
            String uuid;
            try (ResultSet row = query.executeQuery("SELECT @@server_uuid")) {
                if (!row.next()) throw new SQLException("无法读取实际MySQL服务身份");
                uuid = row.getString(1);
            }
            boolean present;
            try (PreparedStatement schema = connection.prepareStatement(
                    "SELECT 1 FROM INFORMATION_SCHEMA.SCHEMATA WHERE BINARY SCHEMA_NAME=BINARY ?")) {
                schema.setString(1, text(instance, "dbName", ""));
                schema.setQueryTimeout(10);
                try (ResultSet rows = schema.executeQuery()) { present = rows.next(); }
            }
            return new DatabaseState(uuid + "/" + text(instance, "dbName", ""), present);
        }
    }

    public void exportDatabase(
            Map<String, Object> i, Map<String, String> c, Path root, Consumer<String> log)
            throws Exception {
        Files.createDirectories(root.resolve("tables"));
        List<Map<String, Object>> tables = new ArrayList<>();
        List<String> views = new ArrayList<>();
        List<MySqlSchema.Definition> routines = new ArrayList<>(), triggers = new ArrayList<>(), events = new ArrayList<>();
        String db = text(i, "dbName", "");
        try (Connection connection = connect(i, c)) {
            requireNoEnabledEvents(connection);
            MySqlSchema.useUtc(connection);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            List<String> names = new ArrayList<>(), viewNames = new ArrayList<>();
            try (Statement s = connection.createStatement();
                    ResultSet rs = s.executeQuery("SHOW FULL TABLES")) {
                while (rs.next()) {
                    if ("VIEW".equalsIgnoreCase(rs.getString(2))) viewNames.add(rs.getString(1));
                    else names.add(rs.getString(1));
                }
            }
            for (String name : names) {
                Map<String, Object> table = new LinkedHashMap<>();
                table.put("name", name);
                table.put("ddl", MySqlSchema.read(connection, "TABLE", db, name).sql());
                String file = "tables/" + UUID.randomUUID() + ".jsonl";
                table.put("file", file);
                List<Map<String, Object>> columns = new ArrayList<>();
                // SELECT * skips invisible columns. Name all non-generated columns explicitly.
                var fields = MySqlSchema.writableColumns(connection, db, name);
                String projection = String.join(",", fields.stream().map(MySqlSchema.Column::selectExpression).toList());
                long rows = 0;
                try (Statement s =
                        connection.createStatement(
                                ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                    s.setFetchSize(Integer.MIN_VALUE);
                    try (ResultSet rs = s.executeQuery("SELECT " + projection + " FROM " + identifier(name));
                            BufferedWriter out =
                                    Files.newBufferedWriter(
                                            root.resolve(file), StandardCharsets.UTF_8)) {
                        ResultSetMetaData md = rs.getMetaData();
                        for (int n = 1; n <= md.getColumnCount(); n++) {
                            int type = md.getColumnType(n);
                            columns.add(
                                    Map.of(
                                            "name",
                                            fields.get(n - 1).name(),
                                            "type",
                                            type,
                                            "binary",
                                            isBinary(type)));
                        }
                        while (rs.next()) {
                            List<Object> values = new ArrayList<>();
                            for (int col = 1; col <= md.getColumnCount(); col++) {
                                int type = md.getColumnType(col);
                                Object v = isBinary(type) ? rs.getBytes(col) : rs.getString(col);
                                values.add(v);
                            }
                            out.write(json.writeValueAsString(values));
                            out.newLine();
                            rows++;
                        }
                    }
                }
                table.put("columns", columns);
                table.put("rows", rows);
                tables.add(table);
                log.accept("已导出数据表 " + name + "，" + rows + " 行");
            }
            for (String name : viewNames) views.add(MySqlSchema.read(connection, "VIEW", db, name).sql());
            try (PreparedStatement s =
                    connection.prepareStatement(
                            "SELECT ROUTINE_NAME, ROUTINE_TYPE FROM INFORMATION_SCHEMA.ROUTINES"
                                    + " WHERE ROUTINE_SCHEMA=?")) {
                s.setString(1, db);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next())
                        routines.add(MySqlSchema.read(connection, rs.getString(2), db, rs.getString(1)));
                }
            }
            try (PreparedStatement s =
                    connection.prepareStatement(
                            "SELECT TRIGGER_NAME FROM INFORMATION_SCHEMA.TRIGGERS WHERE"
                                    + " TRIGGER_SCHEMA=?")) {
                s.setString(1, db);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) triggers.add(MySqlSchema.read(connection, "TRIGGER", db, rs.getString(1)));
                }
            }
            try (PreparedStatement s =
                    connection.prepareStatement(
                            "SELECT EVENT_NAME FROM INFORMATION_SCHEMA.EVENTS WHERE"
                                    + " EVENT_SCHEMA=?")) {
                s.setString(1, db);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) events.add(MySqlSchema.read(connection, "EVENT", db, rs.getString(1)));
                }
            }
            connection.commit();
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("database", db);
        manifest.put("timestampZone", "UTC");
        manifest.put("tables", tables);
        manifest.put("views", views);
        // Preserve the original lists of SQL strings for older readers.
        Map<String, List<String>> modes = new LinkedHashMap<>();
        Map.of("routines", routines, "triggers", triggers, "events", events).forEach((category, objects) -> {
            manifest.put(category, objects.stream().map(MySqlSchema.Definition::sql).toList());
            modes.put(category, objects.stream().map(MySqlSchema.Definition::sqlMode).toList());
        });
        manifest.put("sqlModes", modes);
        json.writeValue(root.resolve("database.json").toFile(), manifest);
    }

    // Check at preflight and again before any destructive DDL, including direct recovery.
    Map<String, Object> readManifest(Path root) throws IOException {
        Map<String, Object> manifest =
                json.readValue(root.resolve("database.json").toFile(), new TypeReference<>() {});
        if (manifest == null || !(manifest.get("database") instanceof String db) || db.isBlank()
                || !(manifest.get("tables") instanceof List<?> tables) || !(manifest.get("views") instanceof List<?>))
            throw new IOException("备份缺少数据库结构清单，未执行覆盖。");
        if (manifest.containsKey("timestampZone") && !"UTC".equals(manifest.get("timestampZone")))
            throw new IOException("备份的时间戳时区不受支持，未执行覆盖。");
        for (String category : List.of("routines", "triggers", "events")) {
            if (!(manifest.get(category) instanceof List<?> objects)
                    || manifest.containsKey("sqlModes") && (!(manifest.get("sqlModes") instanceof Map<?, ?> modes)
                            || !(modes.get(category) instanceof List<?> settings) || settings.size() != objects.size()))
                throw new IOException("备份的数据库对象与 SQL 模式清单不完整，未执行覆盖。");
        }
        for (var value : tables) {
            if (!(value instanceof Map<?, ?> table) || !(table.get("name") instanceof String name)
                    || !(table.get("ddl") instanceof String ddl) || ddl.isBlank()
                    || !(table.get("columns") instanceof List<?> columns) || columns.isEmpty()
                    || !(table.get("rows") instanceof Number rows) || rows.longValue() < 0
                    || !(table.get("file") instanceof String relative))
                throw new IOException("备份中的数据表清单不完整，未执行覆盖。");
            Path file = root.resolve(relative).normalize();
            if (!file.startsWith(root) || !Files.isRegularFile(file))
                throw new IOException("备份中缺少表 " + name + " 的数据文件，未执行覆盖。");
            // Legacy SELECT * archives omit invisible columns. SHOW CREATE TABLE marks those
            // columns with 80023, while invisible indexes use 80000. Generated values rebuild.
            if (rows.longValue() == 0 || !ddl.contains("/*!80023 INVISIBLE */")) continue;
            for (String line : ddl.split("\\R")) {
                var field = COLUMN_NAME.matcher(line);
                if (!field.find() || !line.contains("/*!80023 INVISIBLE */") || line.contains(" GENERATED ALWAYS AS ("))
                    continue;
                String quoted = field.group(1);
                String quote = quoted.substring(0, 1);
                String column = quoted.substring(1, quoted.length() - 1).replace(quote + quote, quote);
                if (columns.stream().noneMatch(item -> item instanceof Map<?, ?> col && column.equals(col.get("name"))))
                    throw new IOException("备份缺少表 " + name + " 中不可见列 " + column
                            + " 的数据，未执行覆盖。请从源实例重新备份。");
            }
        }
        return manifest;
    }

    public void restoreDatabase(
            Map<String, Object> i, Map<String, String> c, Path root, Consumer<String> log)
            throws Exception {
        restoreDatabase(i, c, root, log, () -> {});
    }

    @SuppressWarnings("unchecked")
    void restoreDatabase(Map<String, Object> i, Map<String, String> c, Path root, Consumer<String> log,
            Runnable beforeWrite) throws Exception {
        Map<String, Object> manifest = readManifest(root);
        String original = String.valueOf(manifest.get("database")), target = text(i, "dbName", "");
        var modes = (Map<String, List<String>>) manifest.getOrDefault("sqlModes", Map.of());
        try (Connection connection = connect(i, c);
                Statement statement = connection.createStatement()) {
            requireNoEnabledEvents(connection);
            // Older archives recorded wall times in the server's default session zone.
            if ("UTC".equals(manifest.get("timestampZone"))) MySqlSchema.useUtc(connection);
            MySqlSchema.preserveZeroIds(connection);
            statement.execute("SET FOREIGN_KEY_CHECKS=0");
            List<String> existingTables = new ArrayList<>(), existingViews = new ArrayList<>();
            try (ResultSet rs = statement.executeQuery("SHOW FULL TABLES")) {
                while (rs.next()) {
                    if ("VIEW".equalsIgnoreCase(rs.getString(2)))
                        existingViews.add(rs.getString(1));
                    else existingTables.add(rs.getString(1));
                }
            }
            // Persist write intent after the last read-only check, before any destructive SQL.
            beforeWrite.run();
            for (String view : existingViews) statement.execute("DROP VIEW " + identifier(view));
            for (String table : existingTables)
                statement.execute("DROP TABLE " + identifier(table));
            for (String kind : List.of("TRIGGER", "PROCEDURE", "FUNCTION", "EVENT")) {
                String sql =
                        switch (kind) {
                            case "TRIGGER" ->
                                    "SELECT TRIGGER_NAME FROM INFORMATION_SCHEMA.TRIGGERS WHERE"
                                            + " TRIGGER_SCHEMA=?";
                            case "EVENT" ->
                                    "SELECT EVENT_NAME FROM INFORMATION_SCHEMA.EVENTS WHERE"
                                            + " EVENT_SCHEMA=?";
                            default ->
                                    "SELECT ROUTINE_NAME FROM INFORMATION_SCHEMA.ROUTINES WHERE"
                                            + " ROUTINE_SCHEMA=? AND ROUTINE_TYPE='"
                                            + kind
                                            + "'";
                        };
                List<String> names = new ArrayList<>();
                try (PreparedStatement q = connection.prepareStatement(sql)) {
                    q.setString(1, target);
                    try (ResultSet rs = q.executeQuery()) {
                        while (rs.next()) names.add(rs.getString(1));
                    }
                }
                for (String name : names)
                    statement.execute("DROP " + kind + " IF EXISTS " + identifier(name));
            }
            for (Map<String, Object> table : (List<Map<String, Object>>) manifest.get("tables")) {
                String name = String.valueOf(table.get("name"));
                MySqlSchema.create(connection, new MySqlSchema.Definition(String.valueOf(table.get("ddl")), null), original, target);
                // Older Connector/J metadata reported TINYINT(1) as BIT. Its getBytes()
                // output was numeric text, while a real BIT column contains packed bits.
                // Consult the restored physical schema so old backups stay lossless too.
                Map<String, String> types = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                for (var field : MySqlSchema.writableColumns(connection, target, name))
                    types.put(field.name(), field.type());
                List<Map<String, Object>> columns =
                        (List<Map<String, Object>>) table.get("columns");
                String names =
                        String.join(
                                ",",
                                columns.stream()
                                        .map(x -> identifier(String.valueOf(x.get("name"))))
                                        .toList());
                String placeholders = String.join(",", Collections.nCopies(columns.size(), "?"));
                Path file = root.resolve(String.valueOf(table.get("file"))).normalize();
                long rows = 0;
                try (PreparedStatement insert =
                                connection.prepareStatement(
                                        "INSERT INTO "
                                                + identifier(name)
                                                + " ("
                                                + names
                                                + ") VALUES ("
                                                + placeholders
                                                + ")");
                        BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        List<Object> values = json.readValue(line, new TypeReference<>() {});
                        if (values.size() != columns.size()) throw new IOException("备份列数不一致");
                        for (int n = 0; n < values.size(); n++) {
                            Object v = values.get(n);
                            int type = ((Number) columns.get(n).get("type")).intValue();
                            String physicalType = types.get(String.valueOf(columns.get(n).get("name")));
                            if (v == null) insert.setNull(n + 1, type);
                            else if ("year".equals(physicalType)) {
                                // Older archives stored a YEAR as YYYY-01-01 through Connector/J.
                                String year = String.valueOf(v);
                                if (type == Types.DATE && year.matches("[0-9]{4}-01-01")) year = year.substring(0, 4);
                                insert.setInt(n + 1, Integer.parseInt(year));
                            } else if (Boolean.TRUE.equals(columns.get(n).get("binary"))) {
                                byte[] bytes = Base64.getDecoder().decode(String.valueOf(v));
                                if (type == Types.BIT && "tinyint".equals(physicalType)) {
                                    String number = new String(bytes, StandardCharsets.US_ASCII);
                                    if (!number.matches("-?[0-9]{1,3}"))
                                        throw new IOException("旧备份TINYINT字段编码无法识别");
                                    insert.setString(n + 1, number);
                                } else insert.setBytes(n + 1, bytes);
                            } else insert.setString(n + 1, String.valueOf(v));
                        }
                        insert.addBatch();
                        if (++rows % 500 == 0) insert.executeBatch();
                    }
                    insert.executeBatch();
                }
                if (rows != ((Number) table.get("rows")).longValue())
                    throw new IOException("数据表恢复行数不一致：" + name);
                log.accept("已恢复数据表 " + name + "，" + rows + " 行");
            }
            for (String category : List.of("routines", "triggers", "events")) {
                List<String> definitions = (List<String>) manifest.get(category);
                List<String> sqlModes = modes.get(category);
                for (int index = 0; index < definitions.size(); index++) {
                    String ddl = definitions.get(index);
                    if (category.equals("events"))
                        ddl = ddl.replaceFirst(
                                "(?is)\\bENABLE\\s+(?=(?:COMMENT\\s+'(?:''|[^'])*'\\s+)?DO\\b)",
                                "DISABLE ");
                    String mode = sqlModes == null ? null : sqlModes.get(index);
                    MySqlSchema.create(connection, new MySqlSchema.Definition(ddl, mode), original, target);
                }
            }
            MySqlSchema.createViews(connection, (List<String>) manifest.get("views"), original, target);
            statement.execute("SET FOREIGN_KEY_CHECKS=1");
        }
    }

    public void requireNoEnabledEvents(Map<String, Object> instance, Map<String, String> credentials)
            throws SQLException {
        try (Connection connection = connect(instance, credentials)) {
            requireNoEnabledEvents(connection);
        }
    }

    static void requireNoEnabledEvents(Connection connection) throws SQLException {
        try (Statement query = connection.createStatement();
                ResultSet events = query.executeQuery(
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.EVENTS WHERE EVENT_SCHEMA=DATABASE() AND STATUS='ENABLED'")) {
            if (!events.next() || events.getLong(1) > 0)
                throw new IllegalArgumentException(
                        "数据库包含启用的MySQL事件，停止应用无法暂停这些任务；请由DBA停用并确认任务结束后重新预检查");
        }
    }

    private static boolean isBinary(int type) {
        return type == Types.BINARY
                || type == Types.VARBINARY
                || type == Types.LONGVARBINARY
                || type == Types.BLOB
                || type == Types.BIT;
    }

    public static String identifier(String value) {
        return "`" + value.replace("`", "``") + "`";
    }
}
