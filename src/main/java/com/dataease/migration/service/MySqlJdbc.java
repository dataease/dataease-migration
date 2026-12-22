package com.dataease.migration.service;

import com.dataease.migration.model.DatabaseConnection;
import com.dataease.migration.model.DatabaseInfo;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** JDBC policy for DataEase MySQL connections. The operations store uses SQLite separately. */
public final class MySqlJdbc {
    private MySqlJdbc() {}

    public static Connection connect(DatabaseInfo database) throws SQLException {
        return connect(database, false);
    }

    /** JDBC endpoints may be distinct SSH tunnels to the same physical schema. */
    public static String databaseIdentity(Connection connection) throws SQLException {
        try (var query = connection.createStatement()) {
            query.setQueryTimeout(15);
            try (var rows = query.executeQuery("SELECT @@server_uuid,DATABASE()")) {
                if (!rows.next() || rows.getString(1) == null || rows.getString(1).isBlank()
                        || rows.getString(2) == null || rows.getString(2).isBlank())
                    throw new SQLException("无法确认 MySQL 实例和库名，请核对数据库连接。");
                return rows.getString(1) + "/" + rows.getString(2);
            }
        }
    }

    static Connection connect(DatabaseInfo database, boolean batchWrites) throws SQLException {
        String url = database.jdbcUrl();
        if (!DatabaseConnection.isMySqlUrl(url)) throw new IllegalArgumentException("仅支持 MySQL 数据库连接");
        // Convert only at the driver boundary. Keep the original DataEase configuration intact.
        if (url.startsWith("jdbc:mysql:")) url = "jdbc:mariadb:" + url.substring("jdbc:mysql:".length());

        // MariaDB Connector/J reads URL options after Properties. Keep physical column
        // values (including TINYINT(1) outside 0/1 and BIT fields) in copies and archives.
        url += (url.contains("?") ? "&" : "?")
                + "allowLocalInfile=false&tinyInt1isBit=false&transformedBitIsBoolean=false&yearIsDateType=false";
        if (batchWrites) url += "&rewriteBatchedStatements=true&useServerPrepStmts=false";
        return DriverManager.getConnection(url, database.username(), database.password());
    }
}
