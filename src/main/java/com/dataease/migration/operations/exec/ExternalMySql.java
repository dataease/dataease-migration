package com.dataease.migration.operations.exec;

import static com.dataease.migration.operations.exec.HostCommands.text;

import java.net.URI;
import java.sql.*;
import java.util.*;

/** Checks for the dedicated, pre-created schema used by a fresh installation only. */
final class ExternalMySql {
    static void validate(Map<String, Object> i, Map<String, String> credentials) {
        String host = text(i, "dbHost", "");
        if (host.isEmpty() || host.length() > 253 || !host.matches("[a-zA-Z0-9.-]+")
                || URI.create("mysql://" + host).getHost() == null
                || host.matches("(?i)localhost\\.?|127\\..*|0\\.0\\.0\\.0"))
            throw new IllegalArgumentException("请填写应用容器能访问的 MySQL IP 或主机名，不能使用本机回环地址。");
        String port = text(i, "dbPort", "");
        if (!port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535)
            throw new IllegalArgumentException("外部 MySQL 端口须为 1 到 65535。");
        String name = text(i, "dbName", "");
        if (!name.matches("[a-zA-Z0-9_-]{1,64}")
                || Set.of("mysql", "sys", "information_schema", "performance_schema").contains(name.toLowerCase(Locale.ROOT)))
            throw new IllegalArgumentException("请使用独立空库，库名限 1 到 64 个字母、数字、下划线或短横线。");
        for (String key : List.of("dbUser", "dbPassword")) {
            String value = credentials.getOrDefault(key, "");
            if (value.isBlank() || value.chars().anyMatch(Character::isISOControl) || value.contains("${"))
                throw new IllegalArgumentException("请填写外部 MySQL 用户名和密码，不能包含换行、控制字符或配置占位符。");
        }
    }

    // Keep the session (and thus the named lock) through first boot. Never create/drop the user's schema.
    static Connection acquire(DatabaseArchive database, Map<String, Object> target, Map<String, String> credentials,
                              boolean firstBoot) throws SQLException {
        validate(target, credentials);
        Connection connection = null;
        try {
            connection = database.connect(target, credentials);
            String name = text(target, "dbName", "");
            try (Statement query = connection.createStatement()) {
                query.setQueryTimeout(10);
                try (ResultSet row = query.executeQuery("SELECT VERSION(), DATABASE(), "
                        + "@@character_set_database, @@server_uuid")) {
                    if (!row.next() || !row.getString(1).startsWith("8.")
                            || row.getString(1).toLowerCase(Locale.ROOT).contains("mariadb"))
                        throw new IllegalArgumentException("外部 MySQL 仅支持 MySQL 8.x，请核对服务器版本。");
                    if (!"utf8mb4".equalsIgnoreCase(row.getString(3)))
                        throw new IllegalArgumentException("外部 MySQL 库字符集须为 utf8mb4。请先调整空库的默认字符集。");
                    String uuid = row.getString(4);
                    if (!name.equals(row.getString(2)) || uuid == null || uuid.isBlank())
                        throw new IllegalArgumentException("无法核对外部 MySQL 实例或库名。");
                    String identity = uuid + "/" + name;
                    String expected = text(target, "databaseIdentity", "");
                    if ((firstBoot || !expected.isEmpty()) && !identity.equals(expected))
                        throw new IllegalArgumentException("外部 MySQL 实例或库名已变化，请重新检查后再安装。");
                    target.put("databaseIdentity", identity);
                }
                DatabaseRebuildPrivileges.requireInstall(connection, name);
                try (ResultSet lock = query.executeQuery("SELECT GET_LOCK(CONCAT('deops:', SHA1(LOWER(DATABASE()))),0)")) {
                    if (!lock.next() || lock.getInt(1) != 1)
                        throw new IllegalStateException("外部 MySQL 库正由另一个安装任务使用，请更换空库。");
                }
                try (ResultSet objects = query.executeQuery("SELECT EXISTS(SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE())"
                        + " OR EXISTS(SELECT 1 FROM information_schema.routines WHERE routine_schema=DATABASE())"
                        + " OR EXISTS(SELECT 1 FROM information_schema.events WHERE event_schema=DATABASE())")) {
                    if (!objects.next() || objects.getBoolean(1))
                        throw new IllegalArgumentException("外部 MySQL 库「" + name + "」非空。请换用新建的空库，已有数据不会被清除。");
                }
            }
            return connection;
        } catch (SQLException | RuntimeException failure) {
            if (connection != null) try { connection.close(); } catch (SQLException ignored) {}
            if (failure instanceof SQLException sql) {
                String reason = switch (sql.getErrorCode()) {
                    case -1, 0 -> sql.getSQLState() != null && sql.getSQLState().startsWith("08")
                            ? "运维中心无法连接外部 MySQL。请确认运维中心和目标服务器都能访问该地址和端口。"
                            : "无法完成外部 MySQL 核验。请检查运维中心到数据库的连接和账号权限。";
                    case 1044, 1045, 1130 -> "外部 MySQL 拒绝访问，请检查账号、密码、来源地址授权和库权限。";
                    case 1049 -> "外部 MySQL 找不到该库。请先创建 utf8mb4 空库并授权。";
                    case 1193 -> "外部数据库缺少 MySQL 实例标识或系统参数，请使用 MySQL 8.x。";
                    default -> "外部 MySQL 核验失败（" + sql.getErrorCode() + "）。请核对连接地址、网络和账号权限。";
                };
                throw new IllegalArgumentException(reason);
            }
            throw failure;
        }
    }
}
