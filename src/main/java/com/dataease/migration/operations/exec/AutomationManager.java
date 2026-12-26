package com.dataease.migration.operations.exec;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.time.Instant;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Reads the live native scheduler and changes only its enforced, per-definition allowlist. */
final class AutomationManager {
    private final HostCommands host;
    private final ComposeManager compose;
    private final ObjectMapper json;
    private final DatabaseArchive database;
    // Only retain the identifiers from an actual read. Never cache a connection or its credentials.
    private record PauseTarget(String snapshot, String guardSnapshot, String epoch, String grant, String container, int port) {}
    private final Map<String, PauseTarget> pauseTargets = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, PauseTarget> eldest) {
            return size() > 256;
        }
    });

    AutomationManager(HostCommands host, ComposeManager compose, ObjectMapper json, DatabaseArchive database) {
        this.host = host; this.compose = compose; this.json = json; this.database = database;
    }

    Map<String, Object> inventory(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        try (var channel = new ContainerApplicationHttp(host, compose, instance, credentials)) {
            return catalog(channel, read(channel.request(ApplicationIsolationGuard.ENDPOINT, "", null, null)), instance, credentials);
        }
    }

    private Map<String, Object> catalog(ContainerApplicationHttp channel, Map<String, Object> raw,
            Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        String runtime = Objects.toString(raw.get("snapshot"), "");
        String epoch = Objects.toString(raw.get("epoch"), "");
        String grant = Objects.toString(raw.remove("grantId"), "");
        var result = decorate(raw, instance, credentials);
        if (instance.get("id") instanceof String id && runtime.matches("[a-f0-9]{64}") && !epoch.isBlank()
                && channel.containerId().matches("[a-f0-9]{64}"))
            pauseTargets.put(id, new PauseTarget((String) result.get("snapshot"), runtime, epoch, grant, channel.containerId(), channel.port()));
        return result;
    }

    private PauseTarget pauseTarget(Map<String, Object> instance, String snapshot) {
        PauseTarget target = pauseTargets.get(instance.get("id"));
        if (target == null || !target.snapshot().equals(snapshot))
            throw new IllegalArgumentException("自动任务清单已变化或失效。请刷新实际状态后再暂停。");
        return target;
    }

    void checkPause(Map<String, Object> instance, String snapshot) {
        pauseTarget(instance, snapshot);
    }

    Map<String, Object> pause(Map<String, Object> instance, Map<String, String> credentials, String snapshot,
            Runnable beforeWrite, IntConsumer onSuspended) throws Exception {
        PauseTarget target = pauseTarget(instance, snapshot);
        compose.requireAutomationContainer(instance, credentials, target.container());
        try (var channel = new ContainerApplicationHttp(host, instance, credentials, target.container(), target.port())) {
            // The guard compares its live snapshot (including the application epoch) under the
            // same lock that puts Quartz in standby. This path can never grant a job.
            String command = json.writeValueAsString(Map.of("snapshot", target.guardSnapshot(), "selected", List.of()));
            beforeWrite.run();
            try {
                var receipt = read(channel.control(command));
                requireSuspended(target.epoch(), receipt);
                var actual = read(channel.request(ApplicationIsolationGuard.ENDPOINT, "", null, null));
                requireSuspended(target.epoch(), actual);
                var result = catalog(channel, actual, instance, credentials);
                onSuspended.accept(((Number) actual.get("runningJobs")).intValue());
                return result;
            } catch (Exception failure) {
                pauseTargets.remove(instance.get("id"));
                throw afterRejection(channel, target.epoch(), target.guardSnapshot(), target.grant(), failure);
            }
        }
    }

    // A guard can reject a change after entering standby. Read its actual state
    // without revoking a grant another request may already have made.
    private Exception afterRejection(ContainerApplicationHttp channel, String epoch, String snapshot, String grant, Exception failure) {
        try {
            var current = read(channel.request(ApplicationIsolationGuard.ENDPOINT, "", null, null));
            if (epoch.equals(current.get("epoch")) && snapshot.equals(current.get("snapshot"))
                    && grant.equals(Objects.toString(current.get("grantId"), ""))
                    && !schedulingSuspended(current)) return failure;
            requireSuspended(epoch, current);
            return new ExecutionService.AutomationUpdateFailure(true);
        } catch (Exception unknown) {
            return new ExecutionService.AutomationUpdateFailure(false);
        }
    }

    private void requireSuspended(String epoch, Map<String, Object> state) {
        if (!epoch.equals(state.get("epoch")) || !schedulingSuspended(state)
                || !(state.get("runningJobs") instanceof Number running) || running.intValue() < 0
                || jobs(state).stream().anyMatch(job -> !Boolean.FALSE.equals(job.get("enabled"))))
            throw new IllegalStateException("未能确认全部自动任务已暂停。请刷新实际状态，核对正在运行的任务。");
    }

    Map<String, Object> apply(Map<String, Object> instance, Map<String, String> credentials,
            String snapshot, List<String> selected, Consumer<String> progress, Runnable beforeWrite) throws Exception {
        if (selected.isEmpty()) throw new IllegalArgumentException("请选择需要恢复的任务。");
        try (var channel = new ContainerApplicationHttp(host, compose, instance, credentials)) {
            Map<String, Object> raw = read(channel.request(ApplicationIsolationGuard.ENDPOINT, "", null, null));
            String guardSnapshot = String.valueOf(raw.get("snapshot"));
            // Standby prevents the next trigger but lets an in-flight delivery finish. Only
            // wait on an already suspended scheduler, before granting any permissions.
            if (raw.get("runningJobs") instanceof Number count && count.intValue() > 0) {
                if (!schedulingSuspended(raw))
                    throw new IllegalArgumentException("自动任务正在执行，未更改调度。请等任务结束后刷新重试。");
                raw = awaitIdle(channel, raw, progress);
            }
            Map<String, Object> before = decorate(raw, instance, credentials);
            if (!snapshot.equals(before.get("snapshot"))) throw new IllegalArgumentException("自动任务已变化，请刷新后重新检查");
            List<Map<String, Object>> jobs = jobs(before);
            if (jobs.stream().filter(row -> selected.contains(row.get("id")) && Boolean.TRUE.equals(row.get("available"))).count() != selected.size())
                throw new IllegalArgumentException("所选任务不存在、业务记录不可识别或不支持恢复");
            // Keep the validated snapshot and the conditional write on the same container.
            String epoch = Objects.toString(raw.get("epoch"), "");
            if (epoch.isBlank()) throw new IllegalStateException("无法确认调度器身份，请刷新后重试。");
            String grantId = raw.containsKey("grantId") ? UUID.randomUUID().toString() : "";
            String change = json.writeValueAsString(Map.of("snapshot", guardSnapshot, "selected", selected, "grantId", grantId));
            beforeWrite.run();
            Map<String, Object> receipt = Map.of();
            ContainerApplicationHttp.Response response = null;
            try {
                response = channel.control(change);
                receipt = read(response);
                var verified = read(channel.request(ApplicationIsolationGuard.ENDPOINT, "", null, null));
                if (!epoch.equals(receipt.get("epoch")) || !epoch.equals(verified.get("epoch"))
                        || !grantId.isEmpty() && (!grantId.equals(receipt.get("grantId")) || !grantId.equals(verified.get("grantId"))))
                    throw new IllegalStateException("调度器或授权已变化。");
                var decorated = catalog(channel, verified, instance, credentials);
                Set<String> actual = new HashSet<>();
                for (var row : jobs(verified)) if (Boolean.TRUE.equals(row.get("enabled"))) actual.add(String.valueOf(row.get("id")));
                if (!actual.equals(new HashSet<>(selected))
                        || jobs(decorated).stream().anyMatch(row -> selected.contains(row.get("id")) && !Boolean.TRUE.equals(row.get("available")))
                        || !Objects.equals(before.get("businessSnapshot"), decorated.get("businessSnapshot")))
                    throw new IllegalStateException("实际调度状态与选择不一致。");
                return decorated;
            } catch (Exception failure) {
                if (response != null && response.status() == 409) {
                    pauseTargets.remove(instance.get("id"));
                    throw afterRejection(channel, epoch, guardSnapshot, Objects.toString(raw.get("grantId"), ""), failure);
                }
                boolean paused = revoke(channel, epoch, grantId, receipt);
                pauseTargets.remove(instance.get("id"));
                throw new ExecutionService.AutomationUpdateFailure(paused);
            }
        }
    }

    private Map<String, Object> awaitIdle(ContainerApplicationHttp channel, Map<String, Object> initial,
            Consumer<String> progress) throws Exception {
        long started = System.nanoTime();
        long nextLog = 0;
        var current = initial;
        int lastCount = -1;
        while (true) {
            if (!schedulingSuspended(current) || !Objects.equals(initial.get("snapshot"), current.get("snapshot"))
                    || !Objects.equals(initial.get("epoch"), current.get("epoch")))
                throw new IllegalStateException("等待期间调度状态已变化，未恢复任务。请刷新后重新选择。");
            if (!(current.get("runningJobs") instanceof Number count) || count.intValue() < 0)
                throw new IllegalStateException("无法确认执行中的任务数，未恢复任务。请刷新实际状态。");
            int running = count.intValue();
            if (running == 0) {
                progress.accept("此前启动的任务已结束，正在复核所选任务。");
                return current;
            }
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (elapsed >= 120_000)
                throw new IllegalStateException("仍有 " + running + " 个任务执行超过 2 分钟，后续调度保持暂停。请在 DataEase 查看执行日志，结束后再恢复。");
            if (running != lastCount || elapsed >= nextLog) {
                progress.accept("后续调度已暂停，等待 " + running + " 个已启动的任务结束，已等待 " + elapsed / 1000 + " 秒。");
                nextLog = elapsed + 15_000;
                lastCount = running;
            }
            Thread.sleep(Math.min(3000, 120_000 - elapsed));
            current = read(channel.request(ApplicationIsolationGuard.ENDPOINT, "", null, null));
        }
    }

    private boolean revoke(ContainerApplicationHttp channel, String epoch, String grantId, Map<String, Object> receipt) {
        try {
            Map<String,Object> change;
            if (!grantId.isBlank()) {
                // The guard matches this specific write under its scheduler lock, even if the first reply was lost.
                change = Map.of("revoke", true, "epoch", epoch, "grantId", grantId, "selected", List.of());
            } else {
                // Previously deployed guards support conditional pause but not conditional revoke.
                if (!epoch.equals(receipt.get("epoch")) || !(receipt.get("snapshot") instanceof String snapshot)
                        || snapshot.isBlank()) return false;
                change = Map.of("snapshot", snapshot, "selected", List.of());
            }
            var result = read(channel.control(json.writeValueAsString(change)));
            var actual = read(channel.request(ApplicationIsolationGuard.ENDPOINT, "", null, null));
            return epoch.equals(result.get("epoch")) && epoch.equals(actual.get("epoch"))
                    && schedulingSuspended(result) && schedulingSuspended(actual)
                    && jobs(actual).stream().allMatch(job -> Boolean.FALSE.equals(job.get("enabled")));
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    private boolean schedulingSuspended(Map<String, Object> result) {
        return Boolean.TRUE.equals(result.getOrDefault("schedulingSuspended", result.get("schedulersPaused")));
    }

    private Map<String, Object> read(ContainerApplicationHttp.Response response) throws Exception {
        if (response.status() != 200) {
            if (response.status() == 409) {
                var value = json.readTree(response.body());
                throw new IllegalArgumentException(value.path("message").asText("自动任务状态已变化，请刷新后重新检查"));
            }
            throw new IllegalArgumentException("自动任务保护组件未就绪；请通过平台重新启动并通过核验后重试");
        }
        Map<String, Object> result = json.readValue(response.body(), new TypeReference<>() {});
        if (!Integer.valueOf(2).equals(result.get("guardVersion")) || !(result.get("jobs") instanceof List<?>))
            throw new IllegalArgumentException("此应用调度保护组件不支持逐项恢复，请通过平台重新启动并通过核验");
        return result;
    }

    private Map<String, Object> decorate(Map<String, Object> result, Map<String, Object> instance,
            Map<String, String> credentials) throws Exception {
        List<String> signatures = new ArrayList<>();
        String runtimeSnapshot = String.valueOf(result.get("snapshot"));
        try (Connection connection = database.connect(instance, credentials)) {
            for (var row : jobs(result)) {
                String group = String.valueOf(row.get("group")), category = String.valueOf(row.get("category"));
                String query = switch (category) {
                    case "reports" -> "SELECT name FROM xpack_report_task WHERE id=?";
                    case "alerts" -> "SELECT name FROM xpack_threshold_info WHERE id=?";
                    case "sync" -> Set.of("SYNC_TASK", "SYNC_SIMPLE_TASK").contains(group)
                            ? "SELECT _name AS name FROM per_sync_task_info WHERE id=?"
                            : "SELECT d.name FROM core_datasource_task t JOIN core_datasource d ON t.ds_id=d.id WHERE t.id=?";
                    default -> "";
                };
                row.put("name", "任务 " + row.get("taskId"));
                if (!query.isEmpty()) {
                    try (PreparedStatement statement = connection.prepareStatement(query)) {
                        statement.setString(1, String.valueOf(row.get("taskId"))); statement.setQueryTimeout(10);
                        try (ResultSet rs = statement.executeQuery()) {
                            if (!rs.next()) throw new SQLException();
                            row.put("name", rs.getString(1));
                            if (rs.next()) throw new SQLException();
                        }
                    } catch (SQLException unavailable) {
                        row.put("available", false); row.put("reason", "无法对应实际业务任务，请先在DataEase核对");
                    }
                }
                if (!query.isEmpty()) {
                    try {
                        String id = String.valueOf(row.get("taskId"));
                        String table = switch (category) {
                            case "reports" -> "xpack_report_task";
                            case "alerts" -> "xpack_threshold_info";
                            default -> Set.of("SYNC_TASK", "SYNC_SIMPLE_TASK").contains(group) ? "per_sync_task_info" : "core_datasource_task";
                        };
                        Map<String, String> definition = definition(connection, "SELECT * FROM " + table + " WHERE id=?", id);
                        boolean enabled = switch (table) {
                            case "xpack_report_task" -> Set.of("0", "1").contains(definition.getOrDefault("status", ""));
                            case "xpack_threshold_info" -> Set.of("1", "true").contains(definition.getOrDefault("enable", ""));
                            case "per_sync_task_info" -> Set.of("WAITING", "RUNNING", "SUCCESS", "FAIL", "UNEXECUTED").contains(definition.getOrDefault("_status", "").toUpperCase(Locale.ROOT))
                                    && !Set.of("1", "true").contains(definition.getOrDefault("deleted", ""));
                            default -> !Set.of("Stopped", "Suspend").contains(definition.getOrDefault("task_status", ""));
                        };
                        // Runtime status changes between waiting/running must not invalidate a confirmed plan.
                        definition.remove("status"); definition.remove("_status"); definition.remove("task_status");
                        definition.put("enabled", String.valueOf(enabled));
                        if (table.equals("xpack_report_task")) definition.put("delivery", hash(definition(connection, "SELECT * FROM xpack_report_info WHERE task_id=? ORDER BY id", id)));
                        if (table.equals("core_datasource_task")) definition.put("datasource", hash(definition(connection,
                                "SELECT id,name,type,configuration FROM core_datasource WHERE id=?", group)));
                        if (enabled && table.equals("per_sync_task_info") && unresolvedSync(connection, id)) {
                            definition.put("unresolvedRun", "true");
                            row.put("available", false);
                            row.put("reason", "存在结果未确认的同步记录（CONNECTION_LOST）。请先到 DataEase 同步管理核对执行日志和目标数据，再刷新。");
                        }
                        signatures.add(hash(List.of(row.get("id"), definition)));
                        if (!enabled) {
                            row.put("available", false);
                            row.put("enabled", false);
                            row.put("reason", "业务任务已停用，请先在DataEase启用并刷新");
                        }
                    } catch (SQLException unsupported) {
                        row.put("available", false); row.put("reason", "业务任务配置无法完整核验，请先在DataEase处理");
                        signatures.add(hash(List.of(row.get("id"), "unavailable")));
                    }
                }
                if ("SYNC_SIMPLE_TASK".equals(group) && !Boolean.TRUE.equals(row.get("preservesSchedule"))
                        && Boolean.TRUE.equals(row.get("available"))) {
                    row.put("available", false);
                    row.put("reason", "旧组件可能提前触发间隔同步。请在运维中心停止并启动该实例，刷新后再恢复。");
                }
                row.remove("definition"); // A digest is useful for guard checks, not for users.
            }
        }
        result.put("snapshot", hash(List.of(runtimeSnapshot, signatures)));
        result.put("businessSnapshot", hash(signatures));
        result.put("checkedAt", Instant.now().toString());
        return result;
    }

    // V3 rejects reserveRun while an earlier run still has an unknown outcome.
    static boolean unresolvedSync(Connection connection, String id) throws SQLException {
        try (var query = connection.prepareStatement(
                "SELECT 1 FROM per_sync_task_log WHERE job_id=? AND status='CONNECTION_LOST' LIMIT 1")) {
            query.setString(1, id);
            query.setQueryTimeout(10);
            try (var result = query.executeQuery()) { return result.next(); }
        }
    }

    private String hash(Object value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value)));
    }

    private Map<String, String> definition(Connection connection, String query, String id) throws Exception {
        Map<String, String> fields = new TreeMap<>();
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, id); statement.setQueryTimeout(10);
            try (ResultSet rs = statement.executeQuery()) {
                int row = 0;
                while (rs.next()) {
                    if (++row > 1000) throw new SQLException("Unsupported task definition size");
                    var columns = rs.getMetaData();
                    for (int n = 1; n <= columns.getColumnCount(); n++) {
                        String key = columns.getColumnLabel(n).toLowerCase(Locale.ROOT);
                        // A report may acquire or release its execution lease during the grant read-back.
                        // Like the token and worker ID, the lease is runtime state, not a change to the schedule.
                        if (Set.of("last_exec_time", "last_exec_status", "last_execute_status", "trigger_last_time", "trigger_next_time",
                                "increment_value", "qrtz_instance", "update_time", "status_time",
                                "current_instance_id", "running_instance_id", "execution_token", "execution_lease_until").contains(key)) continue;
                        // Only state flags are read as plain values, and none leave this method's caller.
                        if (Set.of("status", "_status", "task_status", "enable", "deleted").contains(key)) {
                            // With transformedBitIsBoolean=false the driver renders BIT(1) as b'1' or b''.
                            // Keep numeric and textual status codes intact, including non-boolean states.
                            int type = columns.getColumnType(n);
                            if (type == Types.BOOLEAN || (type == Types.BIT && columns.getPrecision(n) == 1)) {
                                boolean flag = rs.getBoolean(n);
                                fields.put(key, rs.wasNull() ? "" : flag ? "1" : "0");
                            } else {
                                fields.put(key, Objects.toString(rs.getString(n), ""));
                            }
                            continue;
                        }
                        var digest = MessageDigest.getInstance("SHA-256");
                        boolean binary = Set.of(Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB)
                                .contains(columns.getColumnType(n));
                        try (var bytes = binary ? rs.getBinaryStream(n)
                                : new java.io.ByteArrayInputStream(Objects.toString(rs.getString(n), "<NULL>").getBytes(StandardCharsets.UTF_8))) {
                            if (bytes != null) {
                                byte[] buffer = new byte[8192]; int length; long total = 0;
                                while ((length = bytes.read(buffer)) != -1) {
                                    total += length; if (total > 32L * 1024 * 1024) throw new SQLException("Unsupported task definition size");
                                    digest.update(buffer, 0, length);
                                }
                            } else digest.update((byte) 0);
                        }
                        fields.put(row + ":" + key, HexFormat.of().formatHex(digest.digest()));
                    }
                }
                if (row == 0) throw new SQLException("Task definition missing");
            }
        }
        return fields;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> jobs(Map<String, Object> result) {
        return (List<Map<String, Object>>) result.get("jobs");
    }
}
