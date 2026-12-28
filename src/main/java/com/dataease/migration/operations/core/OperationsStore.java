package com.dataease.migration.operations.core;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Embedded store for one operations process. Keep collection order across updates and restarts. */
@Component
public final class OperationsStore {
    private static final int SCHEMA_VERSION = 1;
    private static final String STORAGE_MARKER = "sqlite\n";
    private static final Pattern COLLECTION = Pattern.compile("[a-z][A-Za-z0-9_-]{0,63}");
    private static final TypeReference<LinkedHashMap<String, Map<String, Object>>> LEGACY_RECORDS =
            new TypeReference<>() {};
    private static final TypeReference<LinkedHashMap<String, Object>> RECORD = new TypeReference<>() {};
    private static final String INSERT =
            "INSERT INTO operations_records (collection, id, payload) VALUES (?, ?, ?)";
    private final Connection database;
    private final ObjectMapper mapper;

    public OperationsStore(OperationsProperties properties, ObjectMapper mapper) {
        this.mapper = mapper;
        this.database = openDatabase(properties.dataDirectory());
    }

    public synchronized List<Map<String, Object>> list(String collection) {
        return readList(collection, "SELECT payload FROM operations_records WHERE collection = ? ORDER BY sequence");
    }

    // A service restart only needs a bounded list of IDs. Close the cursor before
    // loading and updating each complete record, including its original log.
    public synchronized List<String> taskIdsInStates(Set<String> states) {
        if (states.isEmpty()) return List.of();
        String slots = String.join(",", java.util.Collections.nCopies(states.size(), "?"));
        String sql = "SELECT id FROM operations_records WHERE collection = 'tasks'"
                + " AND json_extract(payload, '$.state') IN (" + slots + ") ORDER BY sequence";
        try (PreparedStatement query = database.prepareStatement(sql)) {
            int index = 1;
            for (String state : states) query.setString(index++, state);
            try (ResultSet rows = query.executeQuery()) {
                List<String> ids = new ArrayList<>();
                while (rows.next()) ids.add(rows.getString(1));
                return ids;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot read unfinished operations", failure);
        }
    }

    // Never put these projections back into the store. Keep log lines out of the
    // Java object graph when polling the dashboard, including for legacy records.
    public synchronized List<Map<String, Object>> taskIndex() {
        return readList("tasks", """
                SELECT json_set(json_remove(payload, '$.logs'), '$.logEnd',
                    coalesce(json_extract(payload, '$.logOffset'), 0) + coalesce(json_array_length(payload, '$.logs'), 0))
                FROM operations_records WHERE collection = ? ORDER BY sequence
                """);
    }

    private List<Map<String, Object>> readList(String collection, String sql) {
        requireCollection(collection);
        try (PreparedStatement query = database.prepareStatement(sql)) {
            query.setString(1, collection);
            try (ResultSet rows = query.executeQuery()) {
                List<Map<String, Object>> records = new ArrayList<>();
                while (rows.next()) records.add(decode(rows.getString(1)));
                return records;
            }
        } catch (SQLException | IOException failure) {
            throw new IllegalStateException("Cannot read operations records", failure);
        }
    }

    public synchronized Map<String, Object> get(String collection, String id) {
        return find(collection, id).orElseThrow(() -> OperationsApiException.notFound("记录不存在"));
    }

    public synchronized Optional<Map<String, Object>> find(String collection, String id) {
        if (id == null) return Optional.empty();
        requireCollection(collection);
        try (PreparedStatement query = database.prepareStatement(
                "SELECT payload FROM operations_records WHERE collection = ? AND id = ?")) {
            query.setString(1, collection);
            query.setString(2, id);
            try (ResultSet row = query.executeQuery()) {
                return row.next() ? Optional.of(decode(row.getString(1))) : Optional.empty();
            }
        } catch (SQLException | IOException failure) {
            throw new IllegalStateException("Cannot read operations record", failure);
        }
    }

    public synchronized Map<String, Object> put(
            String collection, String id, Map<String, Object> value) {
        requireCollection(collection);
        if (!validId(id) || value == null)
            throw OperationsApiException.badRequest("记录标识无效");
        Map<String, Object> copy = mapper.convertValue(value, RECORD);
        copy.put("id", id);
        requireNoSecrets(copy);
        try (PreparedStatement upsert = database.prepareStatement(
                INSERT + " ON CONFLICT(collection, id) DO UPDATE SET payload = excluded.payload")) {
            write(upsert, collection, id, copy);
            return copy;
        } catch (SQLException | IOException failure) {
            throw new IllegalStateException("Cannot persist operations record", failure);
        }
    }

    // An execution may still hold a snapshot after another request reverified or removed the package.
    public synchronized void invalidatePackage(Map<String, Object> snapshot, String reason) {
        if (!(snapshot.get("id") instanceof String id) || !"已校验".equals(snapshot.get("status"))) return;
        String collection = "plugin".equals(snapshot.get("kind")) ? "plugins" : "packages";
        if (!"plugins".equals(collection) && !"package".equals(snapshot.get("kind"))) return;
        var current = find(collection, id).orElse(null);
        if (current == null || !"已校验".equals(current.get("status"))) return;
        for (String field : List.of("sha256", "packageFileState", "revision"))
            if (!java.util.Objects.equals(current.get(field), snapshot.get(field))) return;
        current.put("status", "待校验");
        current.put("validationMessage", reason);
        current.put("revision", current.get("revision") instanceof Number value ? value.longValue() + 1 : 1L);
        put(collection, id, current);
    }

    // Verification can outlive a retention run or a concurrent recheck. Never upsert a
    // stale backup, or copy identities / metadata back from an imported manifest.
    public synchronized Optional<Map<String, Object>> recordBackupCheck(
            Map<String, Object> snapshot, String status, boolean releaseChecked, String releaseIssue) {
        return recordBackupCheck(snapshot, status, releaseChecked, releaseIssue, "");
    }

    public synchronized Optional<Map<String, Object>> recordBackupCheck(
            Map<String, Object> snapshot, String status, boolean releaseChecked, String releaseIssue, String fileState) {
        if (!(snapshot.get("id") instanceof String id)) return Optional.empty();
        var current = find("backups", id);
        if (current.isEmpty()) return Optional.empty();
        var record = current.get();
        for (String field : List.of("artifactPath", "sha256", "verificationRevision"))
            if (!java.util.Objects.equals(record.get(field), snapshot.get(field))) return Optional.empty();
        record.put("status", status);
        if (!fileState.isBlank()) record.put("verifiedFileState", fileState);
        if (releaseChecked) record.put("releaseChecked", true);
        else record.remove("releaseChecked");
        if (releaseIssue.isBlank()) record.remove("releaseIssue");
        else record.put("releaseIssue", releaseIssue);
        record.put("verificationRevision", java.util.UUID.randomUUID().toString());
        record.put("lastCheckedAt", Instant.now().toString());
        return Optional.of(put("backups", id, record));
    }

    public synchronized void remove(String collection, String id) {
        requireCollection(collection);
        try (PreparedStatement delete = database.prepareStatement(
                "DELETE FROM operations_records WHERE collection = ? AND id = ?")) {
            delete.setString(1, collection);
            delete.setString(2, id);
            if (delete.executeUpdate() == 0) throw OperationsApiException.notFound("记录不存在");
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot remove operations record", failure);
        }
    }

    /** Atomically retire the whole selection before deleting any files. The IDs also
     * serve as a durable cleanup queue if the process is interrupted after commit. */
    public synchronized void retireMedia(List<String> ids) {
        retire(ids, Map.of(), List.of());
    }

    // A single SQLite statement consumes the receipt and creates the catalogue row.
    // No upsert: an existing backup (or concurrent retirement) must never be replaced.
    public synchronized Map<String, Object> publishBackup(Map<String, Object> backup) {
        String id = String.valueOf(backup.get("id"));
        var receipt = get("pendingBackups", id);
        for (String key : List.of("artifactPath", "sha256", "instanceId"))
            if (!java.util.Objects.equals(receipt.get(key), backup.get(key)))
                throw OperationsApiException.conflict("备份与待登记记录不匹配。");
        requireNoSecrets(backup);
        try (var statement = database.prepareStatement("""
                UPDATE operations_records SET collection = 'backups', payload = ?
                WHERE collection = 'pendingBackups' AND id = ?
                AND NOT EXISTS (SELECT 1 FROM operations_records WHERE collection = 'retiredBackups' AND id = ?)
                """)) {
            statement.setString(1, mapper.writeValueAsString(backup));
            statement.setString(2, id);
            statement.setString(3, id);
            if (statement.executeUpdate() != 1) throw OperationsApiException.conflict("备份登记状态已变化。");
            return new LinkedHashMap<>(backup);
        } catch (SQLException | IOException error) {
            throw new IllegalStateException("无法登记备份，重启后将重新核对。", error);
        }
    }

    public synchronized void retireBackups(Map<String, String> fileStates, List<Map<String, Object>> linkedTasks) {
        if (fileStates.isEmpty()) return;
        retire(List.copyOf(fileStates.keySet()), fileStates, linkedTasks);
    }

    private void retire(List<String> ids, Map<String, String> fileStates, List<Map<String, Object>> linkedTasks) {
        boolean backups = !fileStates.isEmpty();
        String kind = backups ? "备份" : "软件包";
        String sql = backups
                ? "UPDATE operations_records SET collection = 'retiredBackups', payload = json_set(payload, '$.cleanupFileState', ?2) WHERE collection = 'backups' AND id = ?1"
                : "UPDATE operations_records SET collection = 'retiredMedia' WHERE collection IN ('packages','plugins') AND id = ?";
        try {
            database.setAutoCommit(false);
            try (PreparedStatement update = database.prepareStatement(sql)) {
                // Apply only the credential-link patch to each complete task. A list
                // projection must never overwrite the stored execution log.
                for (var patch : linkedTasks) {
                    String taskId = String.valueOf(patch.get("id"));
                    var complete = get("tasks", taskId);
                    complete.putAll(patch);
                    put("tasks", taskId, complete);
                }
                for (String id : ids) {
                    update.setString(1, id);
                    if (backups) update.setString(2, fileStates.get(id));
                    if (update.executeUpdate() != 1)
                        throw OperationsApiException.conflict(kind + "已变化，请刷新后重新选择。");
                }
                database.commit();
            } catch (SQLException | RuntimeException failure) {
                database.rollback();
                throw failure;
            } finally {
                database.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot retire library records", failure);
        }
    }

    public synchronized void saveInstanceAndTask(Map<String, Object> instance, Map<String, Object> task) {
        saveInstancesAndTask(List.of(instance), task);
    }

    public synchronized void registerInstance(Map<String, Object> instance, String probeId, String retired) {
        try {
            database.setAutoCommit(false);
            try {
                put("instances", String.valueOf(instance.get("id")), instance);
                remove("probes", probeId);
                if (!retired.isBlank()) put("retiredConnections", retired, Map.of());
                database.commit();
            } catch (SQLException | RuntimeException failure) {
                database.rollback();
                throw failure;
            } finally {
                database.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot register the inspected instance", failure);
        }
    }

    public synchronized void saveInstancesAndTask(List<Map<String, Object>> instances, Map<String, Object> task) {
        saveInstancesAndTask(instances, task, null);
    }

    public synchronized void saveInstancesAndTask(List<Map<String, Object>> instances, Map<String, Object> task,
            String consumedPrecheckId) {
        saveInstancesAndTasks(instances, List.of(task), consumedPrecheckId);
    }

    public synchronized void saveInstanceAndTasks(Map<String, Object> instance, List<Map<String, Object>> tasks) {
        saveInstancesAndTasks(List.of(instance), tasks, null);
    }

    public synchronized void saveInstanceTaskAndPlans(Map<String, Object> instance, Map<String, Object> task,
            List<Map<String,Object>> pausedPlans) {
        saveInstanceTaskAndPlans(instance, task, pausedPlans, null);
    }

    public synchronized void saveInstanceTaskAndPlans(Map<String, Object> instance, Map<String, Object> task,
            List<Map<String, Object>> pausedPlans, String consumedPrecheckId) {
        saveInstancesAndTasks(List.of(instance), List.of(task), consumedPrecheckId, pausedPlans);
    }

    private void saveInstancesAndTasks(List<Map<String, Object>> instances, List<Map<String, Object>> tasks,
            String consumedPrecheckId) {
        saveInstancesAndTasks(instances, tasks, consumedPrecheckId, List.of());
    }

    private void saveInstancesAndTasks(List<Map<String, Object>> instances, List<Map<String, Object>> tasks,
            String consumedPrecheckId, List<Map<String,Object>> pausedPlans) {
        try {
            database.setAutoCommit(false);
            try {
                if (consumedPrecheckId != null) remove("prechecks", consumedPrecheckId);
                for (var plan : pausedPlans)
                    put("check".equals(plan.get("kind")) ? "healthPlans" : "plans", String.valueOf(plan.get("id")), plan);
                for (var instance : instances) put("instances", String.valueOf(instance.get("id")), instance);
                for (var task : tasks) put("tasks", String.valueOf(task.get("id")), task);
                database.commit();
            } catch (SQLException | RuntimeException failure) {
                database.rollback();
                throw failure;
            } finally {
                database.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot persist instances and task", failure);
        }
    }

    // Only remove a provisional row from this task, before writes or after confirmed rollback.
    public synchronized boolean discardPendingTarget(Map<String, Object> task) {
        return discardPendingTarget(task, List.of());
    }

    public synchronized boolean discardPendingTarget(Map<String, Object> task, List<Map<String, Object>> checked) {
        if (!(task.get("command") instanceof Map<?, ?> command)
                || !"failed".equals(task.get("state")) || Boolean.TRUE.equals(task.get("dataChanged"))
                || Boolean.TRUE.equals(task.get("deploymentStarted"))
                || !(command.get("newTargetId") instanceof String id) || !id.equals(task.get("targetId"))) return false;
        var row = find("instances", id).orElse(Map.of());
        boolean direct = !command.containsKey("installHostId") && !command.containsKey("vacantTargetId")
                && ("install".equals(task.get("kind")) || "restore".equals(task.get("kind")));
        if (row.containsKey("connectionProfile") || checked.stream().anyMatch(i -> id.equals(i.get("id")))) return false;
        if (direct) {
            boolean untouched = "checking".equals(task.get("preparationPhase"))
                    && ("restore".equals(task.get("kind")) ? "恢复准备中" : "待安装").equals(row.get("status"));
            boolean confirmed = "unclaimed".equals(task.get("preparationPhase"))
                    && "状态待确认".equals(row.get("status")) && task.get("reconciliation") instanceof Map<?,?> result
                    && "resolved".equals(result.get("status"));
            if (!(untouched || confirmed) || !task.get("id").equals(row.get("provisionalInstallTask"))
                    || row.containsKey("stagedMysqlContainer")) return false;
        } else if (!"待安装".equals(row.get("status")) && (checked.isEmpty() || !"状态待确认".equals(row.get("status"))))
            return false;
        else if ("install".equals(task.get("kind"))) {
            if (!(command.get("installHostId") instanceof String peer) || peer.isBlank() || id.equals(peer)
                    || !(task.get("id") instanceof String job) || !job.equals(row.get("provisionalInstallTask"))
                    || !(command.get("independentProject") instanceof String project)
                    || !project.matches("deops-extra-[0-9a-f]{12}") || !project.equals(row.get("composeProject"))
                    || ((row.containsKey("databaseIdentity") || row.containsKey("stagedMysqlContainer"))
                        && !Boolean.TRUE.equals(task.get("installRolledBack")))) return false;
        } else if (!"migrate".equals(task.get("kind")) || !"same-host".equals(command.get("targetMode"))
                || id.equals(task.get("instanceId")) || !(command.get("sameHostTargetProject") instanceof String project)
                || project.isBlank() || !project.equals(row.get("composeProject")) || row.containsKey("databaseIdentity"))
            return false;
        try {
            database.setAutoCommit(false);
            try {
                for (var instance : checked) put("instances", String.valueOf(instance.get("id")), instance);
                remove("instances", id);
                task.put("pendingTargetRemoved", true);
                task.put("targetUnchanged", true);
                put("tasks", String.valueOf(task.get("id")), task);
                database.commit();
                return true;
            } catch (SQLException | RuntimeException failure) {
                database.rollback();
                throw failure;
            } finally {
                database.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot discard pending migration target", failure);
        }
    }

    public synchronized void finishUninstall(Map<String, Object> instance, Map<String, Object> task,
            Map<String, Object> pendingInstall) {
        String id = String.valueOf(instance.get("id"));
        try {
            database.setAutoCommit(false);
            try {
                for (String collection : List.of("plans", "healthPlans"))
                    for (var plan : list(collection))
                        if (id.equals(plan.get("instanceId"))) {
                            plan.put("enabled", false);
                            plan.put("requiresRebind", true);
                            plan.remove("nextRunAt");
                            plan.remove("submitting");
                            put(collection, String.valueOf(plan.get("id")), plan);
                        }
                put("tasks", String.valueOf(task.get("id")), task);
                if (pendingInstall != null)
                    put("tasks", String.valueOf(pendingInstall.get("id")), pendingInstall);
                put("instances", id, instance);
                database.commit();
            } catch (SQLException | RuntimeException failure) {
                database.rollback();
                throw failure;
            } finally {
                database.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot persist uninstallation result", failure);
        }
    }

    public synchronized void removeInstances(Set<String> ids, Set<String> connectionReferences,
            Map<String, Object> replacement) {
        try {
            database.setAutoCommit(false);
            try {
                for (String id : ids) {
                    if (id.equals(replacement.get("id"))) put("instances", id, replacement);
                    else remove("instances", id);
                }
                for (String collection : List.of("plans", "healthPlans"))
                    for (var plan : list(collection))
                        if (ids.contains(plan.get("instanceId"))) remove(collection, String.valueOf(plan.get("id")));
                for (String ref : connectionReferences) put("retiredConnections", ref, Map.of());
                database.commit();
            } catch (SQLException | RuntimeException failure) {
                database.rollback();
                throw failure;
            } finally {
                database.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot remove instance and schedules", failure);
        }
    }

    synchronized void appendPlatformLogs(List<PlatformLogs.Entry> entries, boolean console, int capacity)
            throws SQLException {
        if (entries.isEmpty()) return;
        database.setAutoCommit(false);
        try (PreparedStatement insert = database.prepareStatement("""
                    INSERT INTO platform_logs (time, level, source, message, reference, console)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """);
                PreparedStatement trim = database.prepareStatement("""
                    DELETE FROM platform_logs WHERE console = ?
                        AND sequence <= (SELECT sequence FROM platform_logs WHERE console = ?
                            ORDER BY sequence DESC LIMIT 1 OFFSET ?)
                    """)) {
            for (var entry : entries) {
                insert.setLong(1, entry.time().toEpochMilli());
                insert.setString(2, entry.level());
                insert.setString(3, entry.source());
                insert.setString(4, entry.message());
                insert.setString(5, entry.reference());
                insert.setInt(6, console ? 1 : 0);
                insert.addBatch();
            }
            insert.executeBatch();
            trim.setInt(1, console ? 1 : 0);
            trim.setInt(2, console ? 1 : 0);
            trim.setInt(3, capacity);
            trim.executeUpdate();
            database.commit();
        } catch (SQLException | RuntimeException failure) {
            database.rollback();
            throw failure;
        } finally {
            database.setAutoCommit(true);
        }
    }

    synchronized void prunePlatformLogs(Instant cutoff) throws SQLException {
        try (PreparedStatement delete = database.prepareStatement("DELETE FROM platform_logs WHERE time < ?")) {
            delete.setLong(1, cutoff.toEpochMilli());
            delete.executeUpdate();
        }
    }

    public synchronized long errorCountSince(Instant cutoff) throws SQLException {
        try (var query = database.prepareStatement("SELECT count(*) FROM platform_logs WHERE level = 'ERROR' AND time >= ?")) {
            query.setLong(1,cutoff.toEpochMilli());
            try (var result = query.executeQuery()) {
                if (!result.next()) throw new SQLException("Could not read platform log count");
                return result.getLong(1);
            }
        }
    }

    synchronized List<PlatformLogs.Entry> platformLogs(String level, String query, long cursor, boolean forward, Instant cutoff,
            int limit) throws SQLException {
        try (PreparedStatement select = database.prepareStatement("""
                SELECT sequence, time, level, source, message, reference FROM platform_logs
                WHERE sequence %s ? AND time >= ? AND (? = '' OR level = ?)
                    AND (? = '' OR instr(lower(message), lower(?)) > 0
                        OR instr(lower(reference), lower(?)) > 0 OR instr(lower(source), lower(?)) > 0)
                ORDER BY sequence %s LIMIT ?
                """.formatted(forward ? ">" : "<", forward ? "ASC" : "DESC"))) {
            select.setLong(1, cursor);
            select.setLong(2, cutoff.toEpochMilli());
            select.setString(3, level);
            select.setString(4, level);
            for (int index = 5; index <= 8; index++) select.setString(index, query);
            select.setInt(9, limit);
            try (ResultSet rows = select.executeQuery()) {
                List<PlatformLogs.Entry> entries = new ArrayList<>();
                while (rows.next()) entries.add(new PlatformLogs.Entry(rows.getLong(1),
                        Instant.ofEpochMilli(rows.getLong(2)), rows.getString(3), LogText.clean(rows.getString(4)),
                        LogText.clean(rows.getString(5)), LogText.reference(rows.getString(6))));
                return entries;
            }
        }
    }

    @PreDestroy
    public synchronized void close() {
        try {
            database.close();
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot close the operations database", failure);
        }
    }

    private Connection openDatabase(Path directory) {
        Path file = directory.resolve("operations.sqlite");
        Path marker = directory.resolve(".operations-sqlite");
        Connection candidate = null;
        try {
            boolean initialized = !Files.notExists(marker, LinkOption.NOFOLLOW_LINKS);
            if (initialized) {
                requireRegularFile(marker);
                if (!STORAGE_MARKER.equals(Files.readString(marker)))
                    throw new IOException("Invalid operations storage marker");
            }
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                // Prevent accidental restoration of stale legacy JSON after loss of the database.
                if (initialized) throw new IOException("Operations database is missing");
                Files.createFile(file);
            }
            requireRegularFile(file);
            OperationsFiles.restrictFile(file);
            for (String suffix : List.of("-wal", "-shm", "-journal")) {
                Path sidecar = file.resolveSibling(file.getFileName() + suffix);
                if (!Files.notExists(sidecar, LinkOption.NOFOLLOW_LINKS)) requireRegularFile(sidecar);
            }
            candidate = DriverManager.getConnection("jdbc:sqlite:" + file.toUri().toASCIIString());
            prepareDatabase(candidate, directory.resolve("records"), initialized);
            // An additive table allows old binaries to keep reading an existing data volume.
            try (Statement statement = candidate.createStatement()) {
                statement.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS platform_logs (
                            sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                            time INTEGER NOT NULL,
                            level TEXT NOT NULL,
                            source TEXT NOT NULL,
                            message TEXT NOT NULL,
                            reference TEXT NOT NULL,
                            console INTEGER NOT NULL DEFAULT 0
                        ) STRICT
                        """);
                // Pre-console volumes only contain curated events. Keep their retention independent.
                boolean hasConsole;
                try (var columns = statement.executeQuery(
                        "SELECT 1 FROM pragma_table_info('platform_logs') WHERE name = 'console'")) {
                    hasConsole = columns.next();
                }
                if (!hasConsole)
                    statement.executeUpdate("ALTER TABLE platform_logs ADD COLUMN console INTEGER NOT NULL DEFAULT 0");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS platform_logs_channel ON platform_logs(console, sequence)");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS platform_logs_time ON platform_logs(time)");
            }
            if (!initialized)
                OperationsFiles.writePrivate(marker, STORAGE_MARKER.getBytes(StandardCharsets.UTF_8));
            return candidate;
        } catch (SQLException | IOException | RuntimeException failure) {
            if (candidate != null) {
                try {
                    candidate.close();
                } catch (SQLException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            throw new IllegalStateException("Cannot open the operations SQLite database", failure);
        }
    }

    private void prepareDatabase(Connection connection, Path legacy, boolean initialized)
            throws SQLException, IOException {
        try (Statement statement = connection.createStatement()) {
            int version;
            try (ResultSet row = statement.executeQuery("PRAGMA user_version")) {
                if (!row.next()) throw new SQLException("Missing operations database schema version");
                version = row.getInt(1);
            }
            if (version != SCHEMA_VERSION && (version != 0 || initialized))
                throw new SQLException("Unsupported operations database schema version");
            statement.execute("PRAGMA busy_timeout = 5000");
            try (ResultSet row = statement.executeQuery("PRAGMA journal_mode = WAL")) {
                if (!row.next() || !"wal".equalsIgnoreCase(row.getString(1)))
                    throw new SQLException("Operations database requires WAL support");
            }
            statement.execute("PRAGMA synchronous = FULL");
            if (version == SCHEMA_VERSION) {
                statement.execute("SELECT sequence, collection, id, payload FROM operations_records LIMIT 0");
                return;
            }

            connection.setAutoCommit(false);
            try {
                statement.executeUpdate("""
                        CREATE TABLE operations_records (
                            sequence INTEGER PRIMARY KEY,
                            collection TEXT NOT NULL,
                            id TEXT NOT NULL,
                            payload TEXT NOT NULL,
                            UNIQUE (collection, id)
                        ) STRICT
                        """);
                statement.executeUpdate(
                        "CREATE INDEX operations_records_order ON operations_records (collection, sequence)");
                importLegacy(connection, legacy);
                statement.execute("PRAGMA user_version = " + SCHEMA_VERSION);
                connection.commit();
            } catch (SQLException | IOException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
            connection.setAutoCommit(true);
        }
    }

    private void importLegacy(Connection connection, Path legacy) throws IOException, SQLException {
        if (Files.notExists(legacy, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid legacy operations directory");
        var reader = mapper.readerFor(LEGACY_RECORDS)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(legacy, "*.json");
                PreparedStatement insert = connection.prepareStatement(INSERT)) {
            for (Path source : files) {
                requireRegularFile(source);
                String name = source.getFileName().toString();
                String collection = name.substring(0, name.length() - ".json".length());
                requireCollection(collection);
                Map<String, Map<String, Object>> records;
                try (InputStream input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                    records = reader.readValue(input);
                }
                if (records == null) throw new IOException("Missing legacy operations records");
                for (var entry : records.entrySet()) {
                    String id = entry.getKey();
                    Map<String, Object> record = entry.getValue();
                    if (!validId(id) || record == null || !id.equals(record.get("id")))
                        throw new IOException("Invalid legacy operations record identity");
                    requireNoSecrets(record);
                    write(insert, collection, id, record);
                }
            }
        }
    }

    private Map<String, Object> decode(String payload) throws IOException {
        Map<String, Object> record = mapper.readValue(payload, RECORD);
        if (record == null) throw new IOException("Missing operations record");
        return record;
    }

    private void write(PreparedStatement statement, String collection, String id, Map<String, Object> record)
            throws SQLException, IOException {
        statement.setString(1, collection);
        statement.setString(2, id);
        statement.setString(3, mapper.writeValueAsString(record));
        statement.executeUpdate();
    }

    private static void requireRegularFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Operations storage requires regular files");
    }

    private static void requireCollection(String collection) {
        if (collection == null || !COLLECTION.matcher(collection).matches())
            throw OperationsApiException.badRequest("集合名称无效");
    }

    private static boolean validId(String id) {
        return id != null && !id.isBlank() && id.length() <= 200;
    }

    private static void requireNoSecrets(Object value) {
        if (value instanceof Map<?, ?> map) {
            map.forEach(
                    (key, item) -> {
                        String name =
                                String.valueOf(key)
                                        .replaceAll("[_-]", "")
                                        .toLowerCase(java.util.Locale.ROOT);
                        boolean secretKey =
                                name.contains("password")
                                        || name.contains("passphrase")
                                        || name.contains("privatekey")
                                        || name.equals("sshkey")
                                        || name.endsWith("token")
                                        || name.equals("secret");
                        if (!name.endsWith("ref") && !name.endsWith("reference") && secretKey) {
                            if (item != null
                                    && !(item instanceof Boolean)
                                    && !(item instanceof String text && text.isEmpty()))
                                throw OperationsApiException.badRequest("认证信息只能保存到加密凭据库");
                        }
                        requireNoSecrets(item);
                    });
        } else if (value instanceof Iterable<?> items)
            items.forEach(OperationsStore::requireNoSecrets);
    }
}
