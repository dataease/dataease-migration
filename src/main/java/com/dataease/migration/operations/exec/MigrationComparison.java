package com.dataease.migration.operations.exec;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/** Measured while both applications are stopped. Only aggregate counts leave the databases. */
final class MigrationComparison {
    private record Metric(String label, String selection) {}

    private static final List<Metric> METRICS = List.of(
            new Metric("数据源记录", "core_datasource"),
            new Metric("数据集", "core_dataset_group WHERE node_type='dataset'"),
            new Metric("数据集字段", "core_dataset_table_field"),
            new Metric("仪表板", "data_visualization_info WHERE node_type='leaf' AND delete_flag=0 AND type='dashboard'"),
            new Metric("数据大屏", "data_visualization_info WHERE node_type='leaf' AND delete_flag=0 AND type='dataV'"),
            new Metric("图表记录", "core_chart_view"),
            new Metric("用户", "per_user"),
            new Metric("组织", "per_org"),
            new Metric("角色", "per_role"),
            new Metric("同步任务", "per_sync_task_info"));

    private MigrationComparison() {}

    static Map<String, Long> capture(Connection connection, SharedEngineConfiguration.ExcelTables excel) {
        var counts = new LinkedHashMap<String, Long>();
        for (Metric metric : METRICS) {
            try (var statement = connection.createStatement()) {
                statement.setQueryTimeout(5);
                try (var result = statement.executeQuery("SELECT COUNT(*) FROM " + metric.selection())) {
                    if (result.next()) counts.put(metric.label(), result.getLong(1));
                }
            } catch (SQLException ignored) {
                // Some editions lack optional tables. Absent observations must never be counted as zero.
            }
        }
        counts.put("Excel / CSV 工作表", (long) excel.counts().size());
        counts.put("Excel / CSV 总行数", excel.counts().values().stream().mapToLong(Long::longValue).sum());
        return counts;
    }

    static List<Map<String, Object>> compare(Map<String, Long> source, Map<String, Long> target) {
        var rows = new ArrayList<Map<String, Object>>();
        var labels = new LinkedHashSet<String>();
        METRICS.forEach(metric -> labels.add(metric.label()));
        labels.addAll(source.keySet());
        labels.addAll(target.keySet());
        for (String label : labels) {
            Long before = source.get(label), after = target.get(label);
            var row = new LinkedHashMap<String, Object>();
            row.put("label", label);
            if (before != null) row.put("source", before);
            if (after != null) row.put("target", after);
            row.put("status", before == null || after == null ? "unknown" : before.equals(after) ? "equal" : "different");
            rows.add(row);
        }
        return rows;
    }
}
