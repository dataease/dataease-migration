package com.dataease.migration.service;

import com.dataease.migration.model.DatabaseInfo;
import com.dataease.migration.operations.core.OperationDiagnostic;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class TargetDatabaseUpgradeService {
    private static final Set<String> PERMISSION_TABLES = Set.of(
            "per_busi_resource", "per_org", "per_role", "per_auth_busi_user", "per_auth_busi_role",
            "per_auth_menu", "per_user_role", "per_user");
    private static final Set<String> CORE_TABLES = Set.of(
            "core_menu", "core_dataset_group", "core_dataset_table", "core_dataset_table_field",
            "core_datasource", "core_de_engine", "core_rsa", "core_chart_view",
            "data_visualization_info", "snapshot_data_visualization_info",
            "core_sys_setting", "xpack_plugin", "de_standalone_version");
    private static final Set<String> V3_PERMISSION_TABLES = Set.of(
            "per_busi_resource", "per_org", "per_role", "per_user_role", "per_user", "per_permission");
    private static final String UPGRADE_SCRIPT = "upgrade.sql";
    private static final String CROSS_DATASET_QUERY = """
            SELECT 1
            FROM core_dataset_group
            WHERE is_cross IS TRUE
            LIMIT 1
            """;
    private static final String INSERT_CROSS_DATASET_SETTING = """
            INSERT INTO core_sys_setting (id, pkey, pval, type, sort)
            VALUES (1048232869488627721, 'basic.disableCrossDs', ?, 'text', '15')
            """;

    public void execute(DatabaseInfo target, MigrationJob job) throws SQLException {
        job.log("开始在目标端数据库执行升级 SQL。");
        try (Connection connection = MySqlJdbc.connect(target)) {
            Set<String> tables = tables(connection);
            validateCore(tables);
            boolean enterprise = hasPermissions(tables);
            String script;
            try (var input = new ClassPathResource(UPGRADE_SCRIPT).getInputStream()) {
                script = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            } catch (java.io.IOException error) {
                throw new SQLException("V3升级脚本不可读取", error);
            }
            if (!enterprise) {
                int permissionBlock = script.indexOf("CREATE TABLE IF NOT EXISTS per_permission (");
                if (permissionBlock < 0) throw new SQLException("V3升级脚本权限分段不可识别");
                script = script.substring(0, permissionBlock);
                job.log("源库为社区版：执行已安装模块的核心升级，不创建企业权限。");
            }
            var optional = Pattern.compile("(?m)^ALTER TABLE (xpack_[a-z_]+) MODIFY COLUMN oid [^;]+;").matcher(script);
            StringBuffer supported = new StringBuffer();
            while (optional.find()) {
                boolean exists = tables.contains(optional.group(1));
                optional.appendReplacement(supported, java.util.regex.Matcher.quoteReplacement(exists ? optional.group() : ""));
                if (!exists) job.log("源库未安装可选模块，跳过其字段升级：" + optional.group(1));
            }
            optional.appendTail(supported);
            ScriptUtils.executeSqlScript(connection,
                    new EncodedResource(new ByteArrayResource(supported.toString().getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8));
            int repaired = repairMissingChartOptions(connection, tables);
            if (repaired > 0) job.log("已补齐 " + repaired + " 条图表或发布快照缺失的高级配置。");
            insertCrossDatasetSetting(connection, job);
            if (!enterprise) recordCommunityCoreUpgrade(connection);
        }
        job.log("目标端数据库升级 SQL 执行完成。");
    }

    // Some V2 chart APIs persisted the JSON literal null when the editor omitted
    // advanced options. V3 reads functionCfg from both working and published charts.
    private static final String DEFAULT_CHART_OPTIONS = """
            {"functionCfg":{"sliderShow":false,"sliderRange":[0,10],"sliderBg":"#FFFFFF",
            "sliderFillBg":"#BCD6F1","sliderTextColor":"#999999","emptyDataStrategy":"breakLine",
            "emptyDataCustomValue":"","emptyDataFieldCtrl":[]},"assistLineCfg":{"enable":false,"assistLine":[]},
            "threshold":{"enable":false,"gaugeThreshold":"","liquidThreshold":"","labelThreshold":[],
            "tableThreshold":[],"textLabelThreshold":[],"lineLabelThreshold":[]},
            "scrollCfg":{"open":false,"row":1,"interval":2000,"step":50},"areaMapping":{},
            "useGlobalAreaMapping":false,"bubbleCfg":{"enable":false,"speed":1,"rings":1,"type":"wave"}}
            """.strip();

    static int repairMissingChartOptions(Connection connection, Set<String> tables) throws SQLException {
        int repaired = 0;
        for (String table : List.of("core_chart_view", "snapshot_core_chart_view")) {
            if (!tables.contains(table)) continue;
            try (var update = connection.prepareStatement("UPDATE " + table
                    + " SET senior=? WHERE senior IS NULL OR TRIM(senior) IN ('', 'null')")) {
                update.setString(1, DEFAULT_CHART_OPTIONS);
                repaired += update.executeUpdate();
            }
        }
        return repaired;
    }

    private static void recordCommunityCoreUpgrade(Connection connection) throws SQLException {
        try (var query = connection.createStatement();
                var result = query.executeQuery("SELECT COUNT(*) FROM de_standalone_version WHERE version='2.40' AND success=1")) {
            result.next(); if (result.getLong(1) > 0) return;
        }
        int rank;
        try (var query = connection.createStatement();
                var result = query.executeQuery("SELECT COALESCE(MAX(installed_rank),0)+1 FROM de_standalone_version")) {
            result.next(); rank = result.getInt(1);
        }
        try (var insert = connection.prepareStatement("INSERT INTO de_standalone_version (installed_rank,version,description,type,script,checksum,installed_by,installed_on,execution_time,success) VALUES (?,'2.40','community core upgrade','SQL','operations-upgrade-community-core.sql',0,'operations',CURRENT_TIMESTAMP,0,1)")) {
            insert.setInt(1, rank); insert.executeUpdate();
        }
    }

    public void validateSourceAndTarget(DatabaseInfo source, DatabaseInfo target) throws SQLException {
        try (Connection a = connectForCheck(source, "V2 源端");
                Connection b = connectForCheck(target, "V3 目标端")) {
            if (MySqlJdbc.databaseIdentity(a).equals(MySqlJdbc.databaseIdentity(b)))
                throw new OperationDiagnostic("核对迁移数据库", "V2 和 V3 实际连接到同一个 MySQL 数据库，迁移会覆盖源数据。",
                        "请为 V3 指定独立的数据库，再重新验证连接。", "").asSqlFailure(null);
            Set<String> sourceTables = tables(a);
            validateCore(sourceTables);
            Set<String> targetTables = tables(b);
            boolean targetEnterprise = !Collections.disjoint(targetTables, Set.of("per_org", "per_user", "per_role"));
            if (targetEnterprise) hasPermissions(targetTables, V3_PERMISSION_TABLES);
            if (hasPermissions(sourceTables) != targetEnterprise)
                throw new OperationDiagnostic("核对版本类型",
                        targetEnterprise ? "V2 源库未检测到企业版权限表，V3 目标库为企业版。"
                                : "V2 源库为企业版，V3 目标库未检测到企业版权限表。",
                        "核对两端元数据库，选择与 V2 相同版本类型的 V3 目标。", "").asSqlFailure(null);
        }
    }

    private static Connection connectForCheck(DatabaseInfo database, String side) throws SQLException {
        try {
            return MySqlJdbc.connect(database);
        } catch (SQLException failure) {
            var detail = OperationDiagnostic.find(failure);
            if (detail == null) throw failure;
            throw new OperationDiagnostic(side + " MySQL 连接", detail.reason(), detail.advice(), detail.code())
                    .asSqlFailure(failure);
        }
    }

    private static Set<String> tables(Connection connection) throws SQLException {
        Set<String> names = new HashSet<>();
        try (var query = connection.createStatement();
                var rows = query.executeQuery("SELECT TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'")) {
            while (rows.next()) names.add(rows.getString(1).toLowerCase(Locale.ROOT));
        }
        return names;
    }

    private static void validateCore(Set<String> names) throws SQLException {
        Set<String> missing = new TreeSet<>(CORE_TABLES);
        missing.removeAll(names);
        if (!missing.isEmpty()) throw new OperationDiagnostic("核对 V2 核心元数据表",
                "缺少 " + String.join("、", missing) + "。",
                "确认所选数据库是 V2 元数据库，并核对表的读取权限和备份完整性。", "").asSqlFailure(null);
    }

    private static boolean hasPermissions(Set<String> names) throws SQLException {
        return hasPermissions(names, PERMISSION_TABLES);
    }

    private static boolean hasPermissions(Set<String> names, Set<String> required) throws SQLException {
        long present = required.stream().filter(names::contains).count();
        if (present > 0 && present < required.size()) {
            Set<String> missing = new TreeSet<>(required);
            missing.removeAll(names);
            throw new OperationDiagnostic("核对" + (required == V3_PERMISSION_TABLES ? " V3 " : " V2 ") + "企业版权限表",
                    "缺少 " + String.join("、", missing) + "。", "检查该端企业版初始化记录及权限表的可见性。", "").asSqlFailure(null);
        }
        return present != 0;
    }

    private void insertCrossDatasetSetting(Connection connection, MigrationJob job) throws SQLException {
        boolean hasCrossDataset;
        try (PreparedStatement query = connection.prepareStatement(CROSS_DATASET_QUERY);
             ResultSet result = query.executeQuery()) {
            hasCrossDataset = result.next();
        }

        try (PreparedStatement insert = connection.prepareStatement(INSERT_CROSS_DATASET_SETTING)) {
            insert.setString(1, Boolean.toString(!hasCrossDataset));
            insert.executeUpdate();
        }
        job.log("已根据跨数据集分组配置 basic.disableCrossDs：" + !hasCrossDataset + "。");
    }
}
