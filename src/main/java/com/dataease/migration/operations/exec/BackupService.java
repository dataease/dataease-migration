package com.dataease.migration.operations.exec;

import static com.dataease.migration.operations.exec.HostCommands.*;

import com.dataease.migration.operations.core.OperationsProperties;
import com.dataease.migration.operations.core.OperationsStore;
import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.operations.core.OperationsApiException;
import com.dataease.migration.operations.media.ArchiveSupport;
import com.dataease.migration.operations.media.MediaService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;


@Service
public class BackupService {
    public static final String ORIGINAL_ENTERPRISE = "original-enterprise";
    public static final String MIXED_RELEASE = "版本不一致";

    // Older records only have the status. Never infer the archived schema from a live instance.
    public static BackupCheckFailure releaseMismatch(Map<String, Object> backup) {
        return new BackupCheckFailure(MIXED_RELEASE,
                text(backup, "releaseIssue", "备份中的应用版本与数据库升级记录不符。"));
    }

    public static boolean checksRelease(Map<String, Object> backup) {
        return ORIGINAL_ENTERPRISE.equals(backup.get("restoreMode"))
                && Set.of("v3.2.1", "v3.3.1").contains(text(backup, "version", ""))
                && !"资源备份".equals(backup.get("scope"));
    }

    // The application may already be stopped while gateway services are still running.
    // Only a requested, verified pause can produce a consistent recovery point.
    public enum Mode { ONLINE, PAUSED, PROTECTION }

    public static boolean canRebuild(Map<String, Object> backup) {
        String mode = text(backup, "restoreMode", "");
        return !MIXED_RELEASE.equals(backup.get("status")) && "整体备份".equals(backup.get("scope"))
                && (mode.isBlank() || ORIGINAL_ENTERPRISE.equals(mode)
                        && "pause".equals(backup.get("consistent")));
    }

    // Loopback is scoped to one controller. Never use a different IP to overrule a matching identity.
    public static boolean matchesSourceHost(Map<?, ?> snapshot, Map<?, ?> target) {
        String engine = text(snapshot, "hostIdentity", ""), machine = text(snapshot, "machineIdentity", "");
        String otherEngine = text(target, "hostIdentity", ""), otherMachine = text(target, "machineIdentity", "");
        if (!engine.isBlank() && engine.equals(otherEngine) || !machine.isBlank() && machine.equals(otherMachine))
            return true;
        if (!machine.isBlank() && !otherMachine.isBlank() && !engine.isBlank() && !otherEngine.isBlank())
            return false; // Both identities differ. An address may have been reassigned.
        String a = text(snapshot, "host", "").strip(), b = text(target, "host", "").strip();
        if (!loopback(a) || !loopback(b)) return !a.isBlank() && a.equalsIgnoreCase(b);
        return !"local".equals(snapshot.get("connection")) || !"local".equals(target.get("connection"))
                || engine.isBlank() || otherEngine.isBlank() || machine.isBlank() || otherMachine.isBlank();
    }

    static boolean allowRebuild(Map<?, ?> snapshot, Map<?, ?> target, boolean rehearsal) {
        if (!matchesSourceHost(snapshot, target)) return true;
        String machine = text(snapshot, "machineIdentity", "");
        return !rehearsal && Boolean.TRUE.equals(target.get("vacantRebuild"))
                && !machine.isBlank() && machine.equals(target.get("machineIdentity"))
                && !text(snapshot, "hostIdentity", "").isBlank()
                && snapshot.get("hostIdentity").equals(target.get("hostIdentity"));
    }

    private static boolean loopback(String value) {
        return "localhost".equalsIgnoreCase(value) || "127.0.0.1".equals(value) || "::1".equals(value);
    }

    // The built-in host keeps its record ID after uninstall. Adopted installations may not
    // have an install task ID, so two absent IDs alone never identify a deployment.
    public static boolean belongsToDeployment(Map<String, Object> backup, Map<String, Object> instance) {
        if (instance == null || text(instance, "id", "").isBlank()) return false;
        if (!Objects.equals(backup.get("instanceId"), instance.get("id"))) return readoptedVendorBackup(backup, instance);
        return matchesDeployment(backup, instance);
    }

    // Reconnecting an independently installed enterprise deployment creates a
    // new registration. Never relink by server name, address or directory alone.
    public static boolean readoptedVendorBackup(Map<String, Object> backup, Map<String, Object> instance) {
        if (!ORIGINAL_ENTERPRISE.equals(backup.get("restoreMode")) || backup.containsKey("importedAt")
                || text(backup, "instanceId", "").isBlank() || !text(backup, "deploymentId", "").isBlank()
                || !(backup.get("instanceSnapshot") instanceof Map<?, ?> saved)
                || !text(backup, "databaseIdentity", "").isBlank()
                        && !backup.get("databaseIdentity").equals(instance.get("databaseIdentity"))) return false;
        return (!text(backup, "databaseIdentity", "").isBlank() || "资源备份".equals(backup.get("scope")))
                && readoptedVendorDeployment(saved, instance);
    }

    public static Optional<Map<String,Object>> uniqueReadoption(Map<String,Object> backup,
            List<Map<String,Object>> instances) {
        if (instances.stream().anyMatch(row -> text(backup, "instanceId", "").equals(row.get("id"))))
            return Optional.empty();
        var matches = instances.stream().filter(item -> !"未安装".equals(item.get("status"))
                && readoptedVendorBackup(backup, item)).limit(2).toList();
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    // Also used to carry the change timeline across registrations, never task privileges.
    public static boolean readoptedVendorDeployment(Map<?, ?> saved, Map<String, Object> instance) {
        return ComposeManager.isVendorEnterprise(instance) && !text(instance, "id", "").isBlank()
                && text(instance, "deploymentId", "").isBlank() && text(saved, "deploymentId", "").isBlank()
                && ComposeManager.VENDOR_ENTERPRISE_ADAPTER.equals(saved.get("deploymentAdapter"))
                && !text(saved, "databaseService", "").isBlank()
                && sameRecoveryIdentity(saved, instance);
    }

    // A probe can lose the registration and deployment IDs. Only carry the
    // recovery restriction across that boundary, never backup ownership.
    public static boolean sameRecoveryIdentity(Map<?, ?> saved, Map<String, Object> instance) {
        String machine = text(saved, "machineIdentity", "");
        return (machine.isBlank() || machine.equals(instance.get("machineIdentity")))
                && sameDeploymentComponents(saved, instance);
    }

    // Matching components alone cannot authorize a recovery or transfer ownership.
    public static boolean sameDeploymentComponents(Map<?, ?> saved, Map<String, Object> instance) {
        return List.of("hostIdentity", "path", "composeProject").stream()
                        .allMatch(k -> !text(saved, k, "").isBlank() && saved.get(k).equals(instance.get(k)))
                && !text(saved, "databaseIdentity", "").isBlank()
                && saved.get("databaseIdentity").equals(instance.get("databaseIdentity"))
                && text(saved, "databaseService", "").equals(text(instance, "databaseService", ""))
                && List.of("dbName", "dbType", "applicationService").stream()
                        .allMatch(k -> !text(saved, k, "").isBlank() && saved.get(k).equals(instance.get(k)));
    }

    private static boolean matchesDeployment(Map<String, Object> backup, Map<String, Object> instance) {
        String deployment = text(instance, "deploymentId", "");
        if (!deployment.equals(text(backup, "deploymentId", ""))) return false;
        Map<?, ?> saved = backup.get("instanceSnapshot") instanceof Map<?, ?> s ? s : Map.of();
        for (String field : List.of("hostIdentity", "path", "composeProject")) {
            String expected = text(saved, field, "");
            if (expected.isBlank() || !expected.equals(instance.get(field))) return false;
        }
        String database = text(backup, "databaseIdentity", "");
        if (database.isBlank()) database = text(saved, "databaseIdentity", "");
        return database.isBlank() ? !deployment.isBlank() : database.equals(instance.get("databaseIdentity"));
    }

    private final Path root;
    private final byte[] key;
    private final ObjectMapper json;
    private final HostCommands host;
    private final ComposeManager compose;
    private final DatabaseArchive database;
    private final OperationsStore store;

    public BackupService(
            OperationsProperties properties,
            ObjectMapper json,
            HostCommands host,
            ComposeManager compose,
            DatabaseArchive database, OperationsStore store)
            throws Exception {
        this.store = store;
        this.json = json;
        this.host = host;
        this.compose = compose;
        this.database = database;
        root = properties.dataDirectory().resolve("backups");
        Files.createDirectories(root);
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        Path keyPath = properties.dataDirectory().resolve("backup.key");
        if (!Files.exists(keyPath)) {
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            Files.createFile(
                    keyPath,
                    PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
            Files.write(keyPath, bytes);
        }
        key = Files.readAllBytes(keyPath);
        if (key.length != 32) throw new IllegalStateException("备份密钥文件无效");
        // Recover only a verified encrypted file named by a local receipt, before
        // clearing the temporary plaintext left by an interrupted process.
        var deferred = new HashMap<Path, Path>();
        for (var receipt : store.list("pendingBackups")) resumeStagedBackup(receipt, deferred);
        // The data directory process lock excludes any active job from another JVM.
        try (var entries = Files.list(root)) {
            for (Path path : entries.filter(path -> List.of(".work-", ".verify-", ".restore-", ".restore-check-", ".plugin-coverage-", ".import-", ".export-")
                    .stream().anyMatch(prefix -> path.getFileName().toString().startsWith(prefix))).toList()) {
                Path encrypted = deferred.get(path);
                if (encrypted == null) ArchiveSupport.deleteTree(path);
                else try (var files = Files.list(path)) {
                    for (Path other : files.filter(file -> !file.equals(encrypted)).toList())
                        ArchiveSupport.deleteTree(other);
                }
            }
        }
    }

    private void resumeStagedBackup(Map<String,Object> receipt, Map<Path, Path> deferred) {
        String id = text(receipt, "id", ""), directory = text(receipt, "stagingDirectory", "");
        if (!id.matches("BK-[0-9a-f-]{36}") || !directory.matches("[.]work-[0-9]+")
                || store.find("backups", id).isPresent() || store.find("retiredBackups", id).isPresent()) return;
        Path artifact = root.resolve(id.substring(3) + ".debackup");
        Path staging = root.resolve(directory), file = staging.resolve(artifact.getFileName());
        if (!artifact.toString().equals(receipt.get("artifactPath"))
                || !Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
        // Only the encrypted file may survive cleanup. A failed move is retried on the
        // next boot. The publication check logs missing/damaged files and authenticates
        // the ciphertext and manifest before it can become a selectable backup.
        try {
            if (Files.notExists(artifact, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(file, artifact, StandardCopyOption.ATOMIC_MOVE);
                return;
            }
        } catch (IOException unavailable) {
            // Keep the receipt and file together until the backup volume is usable.
        }
        deferred.put(staging, file);
    }

    void checkEnterpriseProtection(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        compose.gatewayBackupBinding(instance, credentials, true);
        var roots = resourceRoots(instance, credentials, false, true);
        if (!roots.contains(ComposeManager.ETCD_DATA))
            throw new IllegalArgumentException("网关 etcd 数据未纳入资源范围，请核对网关与 MySQL 的数据目录挂载。");
        roots.forEach(BackupService::safeRelative);
        checkResourceLinks(instance, credentials, archiveArguments(instance, roots));
    }

    /** Only produced after the newly encrypted artifact has been read back and authenticated. */
    public static final class CreatedBackup {
        private final Map<String, Object> record;
        private final Optional<Boolean> pluginRegistry;

        private CreatedBackup(Map<String, Object> record, Optional<Boolean> pluginRegistry) {
            this.record = record;
            this.pluginRegistry = pluginRegistry;
        }

        public Map<String, Object> record() { return new LinkedHashMap<>(record); }
        public Optional<Boolean> pluginRegistry() { return pluginRegistry; }
    }

    public CreatedBackup create(
            Map<String, Object> i,
            Map<String, String> c,
            String scope,
            boolean images,
            Mode mode,
            Consumer<String> log)
            throws Exception {
        try {
            return createArchive(i, c, scope, images, mode, log);
        } catch (IOException failure) {
            throw repositoryError(failure);
        }
    }

    static Exception repositoryError(IOException failure) {
        String message = Objects.toString(failure.getMessage(), "").toLowerCase(Locale.ROOT);
        if (message.contains("no space left on device") || message.contains("disk quota exceeded")
                || message.contains("设备上没有空间") || message.contains("磁盘配额"))
            return OperationDiagnostic.failure("写入运维中心备份库", "运维中心数据卷",
                    "运维中心备份卷空间、可用文件数或配额不足。",
                    "请检查运维中心服务器的数据卷容量、inode 和配额，腾出空间后重试。");
        return failure;
    }

    private CreatedBackup createArchive(Map<String, Object> i, Map<String, String> c, String scope,
            boolean images, Mode mode, Consumer<String> log) throws Exception {
        if (!Set.of("数据备份", "资源备份", "整体备份").contains(scope))
            throw new IllegalArgumentException("不支持的备份范围");
        if (images) throw new IllegalArgumentException("首版备份不打包容器镜像，请保留匹配版本离线介质");
        boolean full = scope.equals("整体备份"),
                data = !scope.equals("资源备份"),
                resources = !scope.equals("数据备份");
        boolean enterprise = ComposeManager.isManagedEnterprise(i);
        boolean vendor = ComposeManager.isVendorEnterprise(i);
        boolean paused = Objects.requireNonNull(mode) != Mode.ONLINE;
        if (paused) {
            if (!"已停止".equals(i.get("status")))
                throw new IllegalArgumentException("应用尚未停止，未创建停服备份。");
            compose.verifyStopped(i, c);
        }
        var gatewayBinding = vendor && full && paused ? compose.gatewayBackupBinding(i, c, true) : null;
        if (gatewayBinding != null) log.accept("已核对 etcd 数据和权限，额外挂载的只读文件不包含在网关快照中。");
        boolean metadataOnly = ExecutionService.metadataOnly(i, scope);
        boolean restorable = vendor && !metadataOnly && (!full || gatewayBinding != null);
        if (mode == Mode.PROTECTION && enterprise && !restorable)
            throw new IllegalArgumentException("无法为当前企业版部署创建可还原的整体保护备份。");
        String id = UUID.randomUUID().toString();
        Path temp = Files.createTempDirectory(root, ".work-");
        try {
            Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rwx------"));
            Path payload = temp.resolve("payload");
            Files.createDirectories(payload);
            List<String> roots = List.of();
            if (data) {
                log.accept("正在导出元数据库");
                database.exportDatabase(i, c, payload, log);
            }
            if (resources) {
                boolean archiveConfig = full && !vendor;
                log.accept("正在归档资源文件" + (gatewayBinding != null ? "与已停止的网关状态"
                        : archiveConfig ? "与部署配置" : ""));
                roots = resourceRoots(i, c, archiveConfig, gatewayBinding != null);
                if (roots.isEmpty()) throw new IllegalArgumentException("安装目录未发现可备份资源");
                archiveResources(i, c, roots, payload.resolve("resources.tar.gz"));
                log.accept("已归档并验证资源文件" + (gatewayBinding != null ? "与网关状态" : ""));
            }
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("formatVersion", 1);
            manifest.put("id", "BK-" + id);
            manifest.put("kind", "backup");
            manifest.put("name", text(i, "name", "DataEase") + " · " + scope);
            manifest.put("scope", scope);
            if (paused) compose.verifyStopped(i, c);
            if (enterprise) {
                manifest.put("restoreMode", restorable ? ORIGINAL_ENTERPRISE : "manual");
                if (gatewayBinding != null) {
                    if (!roots.contains(ComposeManager.ETCD_DATA)
                            || !gatewayBinding.equals(compose.gatewayBackupBinding(i, c, true)))
                        throw new IllegalArgumentException("备份期间企业版网关配置或 etcd 挂载发生变化，请重试。");
                    manifest.put("gatewayBinding", gatewayBinding.normalized());
                    manifest.put("gatewayFiles", gatewayBinding.files());
                }
            }
            for (String field : List.of("version", "arch", "dbType"))
                manifest.put(field, i.get(field));
            if (metadataOnly) {
                manifest.put("restoreMode", "manual");
                manifest.put("metadataOnly", true);
                log.accept("仅导出元数据库，不含独立引擎，不能用于自动还原。");
            } else if (data) manifest.put("sharedEngineRoute", SharedEngineConfiguration.snapshotRoute(c));
            String databaseIdentity = "";
            if (data) {
                databaseIdentity = identity(i, c);
                if (!databaseIdentity.equals(i.get("databaseIdentity")))
                    throw new IllegalArgumentException("备份期间 MySQL 实例或数据库发生变化，备份未入库。请重新验证连接后再试。");
            }
            else if (!enterprise) {
                try { databaseIdentity = identity(i, c); }
                catch (Exception unavailable) { /* A resource backup does not require database access. */ }
            }
            manifest.put("databaseIdentity", databaseIdentity);
            manifest.put("instanceId", i.get("id"));
            manifest.put("instanceName", i.get("name"));
            manifest.put("instanceSnapshot", snapshot(i));
            if (i.containsKey("deploymentId"))
                manifest.put("deploymentId", i.get("deploymentId"));
            manifest.put("environmentConfig", i.getOrDefault("environmentConfig", Map.of()));
            manifest.put("recoveryPoint", Instant.now().toString());
            manifest.put("date", Instant.now().toString());
            manifest.put("consistent", paused ? "pause" : "online");
            manifest.put("resourceRoots", roots);
            manifest.put("mirror", false);
            manifest.put("encrypted", true);
            manifest.put("drillStatus", "未演练");
            manifest.put("storageHost", "operations-platform");
            manifest.put("storageLabel", "运维平台备份库（物理位置待确认）");
            manifest.put("offsite", null);
            manifest.put("coverage", coverage(scope, roots, enterprise, vendor, metadataOnly));
            Map<String, String> checksums = new LinkedHashMap<>();
            try (var files = Files.walk(payload)) {
                for (Path file : files.filter(Files::isRegularFile).toList())
                    checksums.put(payload.relativize(file).toString(), ArchiveSupport.sha256(file));
            }
            manifest.put("files", checksums);
            json.writeValue(payload.resolve("manifest.json").toFile(), manifest);
            log.accept("正在打包、加密并校验备份归档");
            Path zip = temp.resolve("payload.zip");
            ArchiveSupport.zip(payload, zip);
            Path artifact = root.resolve(id + ".debackup");
            Map<String, Object> record = new LinkedHashMap<>(manifest);
            Optional<Boolean> registry = data ? Optional.of(hasPluginRegistry(database.readManifest(payload))) : Optional.empty();
            // A restart cleans .work-* directories. Publish only a complete, verified file.
            Path staged = temp.resolve(artifact.getFileName());
            encrypt(zip, staged);
            record.put("artifactPath", staged.toString());
            record.put("sha256", ArchiveSupport.sha256(staged));
            record = verify(record);
            record.put("artifactPath", artifact.toString());
            var receipt = new LinkedHashMap<>(record);
            receipt.put("stagingDirectory", temp.getFileName().toString());
            receipt.put("deploymentId", text(i, "deploymentId", ""));
            store.put("pendingBackups", "BK-" + id, receipt);
            try {
                Files.move(staged, artifact, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException failure) {
                if (Files.notExists(artifact, LinkOption.NOFOLLOW_LINKS)) store.remove("pendingBackups", "BK-" + id);
                throw failure;
            }
            record.put("verifiedFileState", MediaService.backupFileState(artifact));
            log.accept("备份已完成AES-GCM加密、文件清单和SHA-256校验");
            return new CreatedBackup(record, registry);
        } finally {
            ArchiveSupport.deleteTree(temp);
        }
    }

    record UpgradeFootprint(long resources, long database, String databaseDirectory, Path repository) {
        long repositoryBytes() {
            // Verification can hold encrypted, decrypted and expanded copies at once.
            return Math.multiplyExact(Math.addExact(resources, database), 5);
        }
    }

    UpgradeFootprint upgradeFootprint(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        boolean vendor = ComposeManager.isVendorEnterprise(instance);
        var roots = resourceRoots(instance, credentials, !vendor, vendor);
        if (roots.isEmpty()) throw new IllegalArgumentException("无法确认升级保护备份的资源范围。");
        roots.forEach(BackupService::safeRelative);
        String arguments = archiveArguments(instance, roots);
        String size = arguments.isEmpty() ? "0" : host.capture(instance, credentials, "cd " + quote(path(text(instance, "path", "")))
                + " && du -sb --total -- " + arguments);
        long resources = Math.addExact(Long.parseLong(size.lines().reduce((a, b) -> b).orElseThrow().split("\\s+")[0]),
                16 * UpgradeCapacity.MIB);
        if (separateGateway(instance, roots))
            resources = Math.addExact(resources, Long.parseLong(host.capture(instance, credentials,
                    HostCommands.localFiles(instance, "gateway-check"))));
        long db;
        try (var connection = database.connect(instance, credentials); var statement = connection.createStatement()) {
            statement.setQueryTimeout(15);
            try (var rows = statement.executeQuery("SELECT COALESCE(SUM(DATA_LENGTH), 0), "
                    + "COALESCE(SUM(INDEX_LENGTH), 0) FROM information_schema.tables WHERE TABLE_SCHEMA=DATABASE()")) {
                if (!rows.next()) throw new IllegalArgumentException("无法估算 MySQL 保护备份大小。");
                db = Math.addExact(Math.multiplyExact(rows.getLong(1), 2), rows.getLong(2));
            }
        }
        long databaseBytes = Math.addExact(db, 128 * UpgradeCapacity.MIB);
        String databaseService = text(instance, "databaseService", "");
        String id = databaseService.isBlank() ? "" : compose.containerId(instance, credentials, databaseService);
        String directory = "";
        if (!id.isBlank() && compose.container(instance, credentials, id).get("Mounts") instanceof List<?> mounts) {
            for (Object value : mounts) {
                if (value instanceof Map<?, ?> mount && "/var/lib/mysql".equals(mount.get("Destination"))
                        && mount.get("Source") instanceof String source) {
                    directory = path(source.startsWith("/host_mnt/") ? source.substring("/host_mnt".length()) : source);
                    break;
                }
            }
        }
        if (directory.isBlank())
            throw new IllegalArgumentException("无法核对负责回退的 MySQL 数据卷所在文件系统。");
        return new UpgradeFootprint(resources, databaseBytes, directory, root);
    }

    public Map<String, Object> reverify(Map<String, Object> record) throws Exception {
        var retry = new LinkedHashMap<>(record);
        retry.remove("status");
        var verified = verify(retry);
        return store.recordBackupCheck(record, "已校验", Boolean.TRUE.equals(verified.get("releaseChecked")), "",
                        text(verified, "verifiedFileState", ""))
                .orElseThrow(() -> OperationsApiException.conflict("备份记录已变化，请刷新后重新核对。"));
    }

    public Map<String, Object> verify(Map<String, Object> record) throws Exception {
        Path temp = Files.createTempDirectory(root, ".verify-");
        try {
            var verified = verifiedArchive(record, temp);
            var manifest = verified.manifest();
            Map<String, Object> result = new LinkedHashMap<>(manifest);
            long bytes = verified.size();
            result.put("artifactPath", verified.file().toString());
            result.put("sha256", verified.digest());
            result.put("sizeBytes", bytes);
            result.put("verifiedFileState", verified.state());
            result.put("lastCheckedAt", Instant.now().toString());
            result.put("size", bytes + " B");
            result.put("status", "已校验");
            // Verification results are local, never trust flags from an imported manifest.
            result.remove("releaseIssue");
            result.remove("releaseChecked");
            if (checksRelease(manifest)) result.put("releaseChecked", true);
            for (String field : List.of("name", "drillStatus", "offsite", "mirror", "storageHost", "storageLabel"))
                if (record.containsKey(field)) result.put(field, record.get(field));
            return result;
        } finally {
            ArchiveSupport.deleteTree(temp);
        }
    }

    public Optional<Boolean> pluginRegistryPresent(Map<String, Object> record) throws Exception {
        Path temporary = Files.createTempDirectory(root, ".plugin-coverage-");
        try {
            unpack(record, temporary);
            Path metadata = temporary.resolve("database.json");
            if (!Files.isRegularFile(metadata)) return Optional.empty();
            Map<?, ?> snapshot = json.readValue(metadata.toFile(), Map.class);
            return Optional.of(hasPluginRegistry(snapshot));
        } finally { ArchiveSupport.deleteTree(temporary); }
    }

    private static boolean hasPluginRegistry(Map<?, ?> snapshot) {
        if (!(snapshot.get("tables") instanceof List<?> tables))
            throw new IllegalArgumentException("备份缺少数据库表清单");
        return tables.stream().anyMatch(value -> value instanceof Map<?, ?> table
                && "xpack_plugin".equalsIgnoreCase(String.valueOf(table.get("name"))));
    }

    private static String restoreProfile(Map<String, Object> profile) {
        return String.join(" / ", text(profile, "version", "未知版本"), text(profile, "arch", "未知架构"),
                text(profile, "dbType", "未知数据库"));
    }

    public Map<String, Object> validateRestore(
            Map<String, Object> record, Map<String, Object> target, Map<String, String> credentials)
            throws Exception {
        Path temporary = Files.createTempDirectory(root, ".restore-check-");
        try {
            Map<String, Object> manifest = unpack(record, temporary);
            boolean approvedRollback = Boolean.TRUE.equals(target.get("vendorProtectionRollback"));
            if (ORIGINAL_ENTERPRISE.equals(manifest.get("restoreMode"))
                    && ((!Objects.equals(manifest.get("version"), target.get("version")) && !approvedRollback)
                            || !Objects.equals(manifest.get("arch"), target.get("arch"))
                            || !Objects.equals(manifest.get("dbType"), target.get("dbType"))))
                throw new IllegalArgumentException("企业版备份与目标不匹配。备份为 " + restoreProfile(manifest)
                        + "，目标为 " + restoreProfile(target) + "。普通还原要求版本、架构和数据库类型相同。"
                        + (canRebuild(manifest) && rebuildIdentityIssue(manifest).isBlank()
                                && "MySQL".equals(manifest.get("dbType"))
                                ? "也可用与备份匹配的企业版离线包在另一台空机重建。" : ""));
            validateIdentity(manifest, target, credentials, record.containsKey("importedAt"));
            if (!"资源备份".equals(manifest.get("scope"))) {
                // Derive this from the authenticated table list, never from an imported flag.
                manifest.put("pluginRegistryPresent", hasPluginRegistry(database.readManifest(temporary)));
                SharedEngineConfiguration.restoreRoute(manifest, target, credentials);
                if (!text(target, "applicationService", "").isBlank()
                        && !Boolean.FALSE.equals(target.get("metadataDatabasePresent")))
                    database.requireNoEnabledEvents(target, credentials);
            }
            if (!text(target, "applicationService", "").isBlank()
                    && !"数据备份".equals(manifest.get("scope"))) {
                @SuppressWarnings("unchecked")
                List<String> incoming = (List<String>) manifest.get("resourceRoots");
                validateResourceBounds(
                        target,
                        credentials,
                        incoming.stream()
                                .filter(relative -> relative.startsWith("data/"))
                                .toList());
            }
            return manifest;
        } finally {
            ArchiveSupport.deleteTree(temporary);
        }
    }

    public void restore(Map<String, Object> record, Map<String, Object> target, Map<String, String> c,
            Consumer<String> log) throws Exception {
        // Component rollback checkpoints its own WRITING phase before entering this method.
        restore(record, target, c, log, () -> {});
    }

    @SuppressWarnings("unchecked")
    void restore(Map<String, Object> record, Map<String, Object> target, Map<String, String> c,
            Consumer<String> log, Runnable beforeWrite) throws Exception {
        Path temp = Files.createTempDirectory(root, ".restore-");
        try {
            Map<String, Object> manifest = unpack(record, temp);
            String scope = String.valueOf(manifest.get("scope"));
            if (!Objects.equals(manifest.get("version"), target.get("version"))
                    || !Objects.equals(manifest.get("arch"), target.get("arch"))
                    || !Objects.equals(manifest.get("dbType"), target.get("dbType")))
                throw new IllegalArgumentException("还原目标版本、架构和数据库必须与备份一致");
            validateIdentity(manifest, target, c, record.containsKey("importedAt"));
            if (ComposeManager.isManagedEnterprise(target)) compose.verifyStopped(target, c);
            boolean originalEnterprise = ORIGINAL_ENTERPRISE.equals(manifest.get("restoreMode"));
            boolean otherDeployment = Boolean.TRUE.equals(target.get("restoreToExisting"));
            if (otherDeployment && (!independentRestore(manifest, target) || text(target, "protectedGateway", "").isBlank()))
                throw new IllegalArgumentException("未确认目标保护备份，已停止覆盖。");
            boolean rebuildGateway = originalEnterprise && (Boolean.TRUE.equals(target.get("freshRestoreTarget")) || otherDeployment);
            com.dataease.migration.model.DatabaseConnection previousRoute =
                    scope.equals("资源备份") ? null
                            : SharedEngineConfiguration.restoreRoute(manifest, target, c);
            String app = compose.containerId(target, c, text(target, "applicationService", ""));
            if (!app.isBlank()
                    && Boolean.TRUE.equals(
                            ((Map<?, ?>) compose.container(target, c, app).get("State"))
                                    .get("Running")))
                throw new IllegalStateException("目标应用仍在运行，不能覆盖");
            Path extracted = temp.resolve("resources");
            List<String> selected = new ArrayList<>();
            Map<String, String> runtime = new LinkedHashMap<>(c);
            if (!scope.equals("数据备份")) {
                // Read the target's application-side datasource before overwriting configuration.
                // Its container DNS/port and app password differ from the platform management JDBC
                // route.
                compose.inspect(target, runtime);
                ArchiveSupport.extractResources(temp.resolve("resources.tar.gz"), extracted);
                for (String relative : (List<String>) manifest.get("resourceRoots")) {
                    safeRelative(relative);
                    if (relative.startsWith("data/") && !(rebuildGateway && Path.of(relative).normalize()
                            .startsWith(ComposeManager.ETCD_DATA)))
                        selected.add(relative);
                    else if (!originalEnterprise && (relative.equals("conf") || relative.equals("config"))) {
                        try (var files = Files.walk(extracted.resolve(relative))) {
                            for (Path file : files.filter(Files::isRegularFile).toList()) {
                                String item = extracted.relativize(file).toString();
                                if (!Set.of(
                                                "conf/mysql.env",
                                                "conf/my.cnf",
                                                "config/mysql.env",
                                                "config/my.cnf")
                                        .contains(item)) selected.add(item);
                            }
                        }
                    }
                }
                validateResourceBounds(
                        target, c, selected); // BEFORE any database DROP or file deletion.
                for (String relative : selected)
                    if (!Files.exists(extracted.resolve(relative)))
                        throw new IllegalArgumentException("备份缺少清单列出的资源，未执行覆盖。");
                if (originalEnterprise && scope.equals("整体备份")) requireGatewaySnapshot(extracted);
                if (!originalEnterprise) {
                    for (String file : List.of("conf/application.yml", "config/application.yml",
                            "conf/application.yaml", "config/application.yaml", "conf/application-mysql.yml",
                            "config/application-mysql.yml", "conf/application-mysql.yaml", "config/application-mysql.yaml"))
                        patchDatabase(extracted.resolve(file), target, runtime);
                }
            }
            if (!scope.equals("资源备份")) {
                // Data-only restores also need the target application's actual runtime route.
                if (scope.equals("数据备份")) compose.inspect(target, runtime);
                database.restoreDatabase(target, c, temp, log, beforeWrite);
                new SharedEngineConfiguration(json, database).relocate(previousRoute, target, runtime);
            }
            if (!scope.equals("数据备份"))
                replaceResources(target, c, extracted, selected, log, scope.equals("资源备份") ? beforeWrite : () -> {});
            if (otherDeployment) log.accept("已保留目标网关和端口，已按目标连接核对共库引擎。");
            else if (rebuildGateway) log.accept("已保留目标新建的网关配置。启动时将初始化原厂网关路由。");
            log.accept("已还原备份内容；保留目标运行端数据库连接及数据库卷，目标应用尚未启动");
        } finally {
            ArchiveSupport.deleteTree(temp);
        }
    }

    private String identity(Map<String, Object> instance, Map<String, String> credentials)
            throws Exception {
        if (!text(instance, "dbType", "MySQL").equals("MySQL")) return "";
        try (java.sql.Connection connection = database.connect(instance, credentials);
                java.sql.Statement statement = connection.createStatement();
                java.sql.ResultSet result =
                        statement.executeQuery("SELECT @@server_uuid,DATABASE()")) {
            result.next();
            return result.getString(1) + "/" + result.getString(2);
        }
    }

    public static String rebuildIdentityIssue(Map<String, Object> manifest) {
        if (!ORIGINAL_ENTERPRISE.equals(manifest.get("restoreMode")) || !canRebuild(manifest)) return "";
        if (!text(manifest, "gatewayBinding", "").matches("sha256:[0-9a-f]{64}/[0-9a-f]{64}"))
            return "备份缺少可核验的网关状态。请选择包含网关状态的企业版整体备份。";
        if (!(manifest.get("instanceSnapshot") instanceof Map<?, ?> snapshot) || text(snapshot, "hostIdentity", "").isBlank())
            return "备份缺少源服务器标识，无法确认异机重建目标。请选择带有源服务器标识的整体备份。";
        return "";
    }

    static boolean independentRestore(Map<String,Object> manifest, Map<String,Object> target) {
        if (!Boolean.TRUE.equals(target.get("restoreToExisting"))
                || !ORIGINAL_ENTERPRISE.equals(manifest.get("restoreMode")) || !canRebuild(manifest)
                || !rebuildIdentityIssue(manifest).isBlank() || !ComposeManager.isVendorEnterprise(target)
                || !"builtin".equals(target.get("dbMode")) || !ComposeManager.usesPrivateMysql(target)
                || !ComposeManager.deploymentIssue(target).isEmpty()
                || !(manifest.get("instanceSnapshot") instanceof Map<?,?> saved)
                || text(target, "id", "").isBlank() || target.get("id").equals(manifest.get("instanceId"))
                || text(target, "hostIdentity", "").isBlank() || matchesSourceHost(saved, target)
                || text(manifest, "databaseIdentity", "").isBlank() || text(target, "databaseIdentity", "").isBlank()
                || text(manifest, "databaseIdentity", "").split("/", 2)[0]
                        .equals(text(target, "databaseIdentity", "").split("/", 2)[0])) return false;
        return List.of("version", "arch", "dbType").stream().allMatch(k -> !text(manifest, k, "").isBlank()
                && Objects.equals(manifest.get(k), target.get(k)));
    }

    // A local backup is bound to its registration. Imported media can rebind
    // only after checking the exact directory and the live database below.
    public static String restoreConflict(Map<String,Object> backup, Map<String,Object> target, boolean imported) {
        if (!text(backup, "restoreMode", "").isBlank() || Boolean.TRUE.equals(target.get("freshRestoreTarget"))
                || text(target, "id", "").equals(backup.get("instanceId"))) return "";
        Map<?,?> saved = backup.get("instanceSnapshot") instanceof Map<?,?> m ? m : Map.of();
        String originalHost = text(saved, "hostIdentity", "");
        boolean sameHost = !originalHost.isBlank() && originalHost.equals(target.get("hostIdentity"));
        String database = text(backup, "databaseIdentity", "");
        boolean sameDatabase = !database.isBlank() && database.equals(target.get("databaseIdentity"));
        if (sameHost && !text(saved, "path", "").isBlank() && !text(target, "path", "").isBlank()) {
            try {
                Path source = Path.of(path(text(saved, "path", "")));
                Path dest = Path.of(path(text(target, "path", "")));
                if (imported && sameDatabase && source.equals(dest)) return "";
                if (source.startsWith(dest) || dest.startsWith(source))
                    return "目标与备份来源共用安装目录，登记已变化。请选择原登记或独立目标。";
            } catch (IllegalArgumentException invalid) {
                return "无法核对来源或目标安装目录，请重新验证连接。";
            }
        }
        return sameDatabase ? "目标与备份来源共用数据库。请选择原登记或独立数据库。" : "";
    }

    public static boolean rehearsalBackup(Map<String, Object> backup) {
        return backup.get("instanceSnapshot") instanceof Map<?, ?> source
                && ("rehearsal".equals(source.get("environmentPurpose")) || "演练".equals(source.get("tag")));
    }

    public static void requireRestorePurpose(Map<String, Object> backup, String purpose) {
        if (rehearsalBackup(backup) && !"rehearsal".equals(purpose))
            throw new IllegalArgumentException("这份备份来自演练实例，仅可用于恢复演练。故障恢复请选择业务实例的备份。");
    }

    private void validateIdentity(
            Map<String, Object> manifest,
            Map<String, Object> target,
            Map<String, String> credentials, boolean imported)
            throws Exception {
        String mode = text(manifest, "restoreMode", "");
        if ("manual".equals(mode))
            throw new IllegalArgumentException(Boolean.TRUE.equals(manifest.get("metadataOnly"))
                    ? "该导出只包含元数据库，不能自动还原。" : "此备份仅供校验和导出。请暂停原厂企业版实例后重新创建整体备份。");
        boolean freshTarget = Boolean.TRUE.equals(target.get("freshRestoreTarget"));
        if (freshTarget && !"整体备份".equals(manifest.get("scope")))
            throw new IllegalArgumentException("目标服务器未安装 DataEase，请选择整体备份重建。");
        String purpose = text(target, "restorePurpose", text(target, "operationPurpose", ""));
        // The authenticated manifest, including after export/import, is authoritative.
        requireRestorePurpose(manifest, purpose);
        boolean rehearsal = "rehearsal".equals(purpose);
        Map<?, ?> snapshot = manifest.get("instanceSnapshot") instanceof Map<?, ?> s ? s : Map.of();
        boolean sameId = !freshTarget && Objects.equals(manifest.get("instanceId"), target.get("id"));
        if (!sameId && !freshTarget && !imported && !Boolean.TRUE.equals(target.get("restoreToExisting"))
                && readoptedVendorBackup(manifest, target))
            sameId = uniqueReadoption(manifest, store.list("instances"))
                    .filter(candidate -> target.get("id").equals(candidate.get("id"))).isPresent();
        String originalHost = text(snapshot, "hostIdentity", "");
        if (rehearsal && !(sameId && rehearsalBackup(manifest))
                && matchesSourceHost(snapshot, target))
            throw new IllegalArgumentException("恢复演练不能使用来源主机，请选择另一台服务器。");
        if (ORIGINAL_ENTERPRISE.equals(mode)) {
            if (!ComposeManager.isVendorEnterprise(target)
                    || !ComposeManager.VENDOR_ENTERPRISE_ADAPTER.equals(snapshot.get("deploymentAdapter")))
                throw new IllegalArgumentException("企业版备份需要匹配的原厂企业版目标。");
            if (freshTarget) {
                String targetHost = text(target, "hostIdentity", "");
                String targetMachine = text(target, "machineIdentity", "");
                if (!canRebuild(manifest))
                    throw new IllegalArgumentException("该备份未暂停应用写入。请使用停止应用后创建的企业版整体备份。");
                String issue = rebuildIdentityIssue(manifest);
                if (!issue.isBlank()) throw new IllegalArgumentException(issue);
                if (targetHost.isBlank() || targetMachine.isBlank())
                    throw new IllegalArgumentException("无法核对重建目标的服务器标识。请在实例管理中重新验证目标连接。");
                if (!allowRebuild(snapshot, target, rehearsal))
                    throw new IllegalArgumentException(rehearsal ? "恢复演练不能使用来源主机。" : "请先清理原部署，在实例管理中验证原机身份后选择已添加的空服务器重建。");
            } else if (Boolean.TRUE.equals(target.get("restoreToExisting"))) {
                if (!independentRestore(manifest, target))
                    throw new IllegalArgumentException("覆盖已有实例需要暂停写入的企业版整体备份，以及另一台主机上版本、架构相同且 MySQL 独立的企业版。");
                var gateway = compose.gatewayBackupBinding(target, credentials, true);
                if (target.containsKey("protectedGateway") && !gateway.matches(target.get("protectedGateway")))
                    throw new IllegalArgumentException("目标网关配置与刚创建的保护备份不一致，未覆盖。");
            } else {
                if (!sameId || !belongsToDeployment(manifest, target))
                    throw new IllegalArgumentException("请选择原部署，或使用整体备份在空服务器重建。");
                if ("整体备份".equals(manifest.get("scope"))) {
                    if (!"pause".equals(manifest.get("consistent")))
                        throw new IllegalArgumentException("请选择停服生成的企业版整体备份。");
                    var current = compose.gatewayBackupBinding(target, credentials, false);
                    String saved = text(manifest, "gatewayBinding", "");
                    if (!current.matches(saved)) {
                        if (!saved.startsWith(current.exact().split("/", 2)[0] + "/"))
                            throw new IllegalArgumentException("etcd 镜像与备份时不一致，请先恢复原镜像。");
                        throw new IllegalArgumentException("部署配置与备份不一致。" + current.differences(manifest.get("gatewayFiles")) + "。请恢复原配置后重试。");
                    }
                }
            }
        } else if (!mode.isBlank() || ComposeManager.isManagedEnterprise(target)
                || text(snapshot, "deploymentAdapter", "").startsWith("dataease-enterprise-")) {
            throw new IllegalArgumentException("备份的还原方式与目标部署不兼容。");
        }
        if (!freshTarget && !sameId) {
            String conflict = restoreConflict(manifest, target, imported);
            if (!conflict.isBlank()) throw new IllegalArgumentException(conflict);
        }
        // A fresh platform assigns new record IDs. Rebind only an imported backup whose
        // physical Docker host, exact deployment directory and live MySQL identity all match.
        if (!freshTarget && !sameId && imported && !originalHost.isBlank()
                && originalHost.equals(text(target, "hostIdentity", ""))
                && path(text(snapshot, "path", "")).equals(path(text(target, "path", "")))
                && !text(manifest, "databaseIdentity", "").isBlank()
                && text(manifest, "databaseIdentity", "").equals(text(target, "databaseIdentity", ""))
                && !text(target, "applicationService", "").isBlank()
                && text(manifest, "databaseIdentity", "").equals(identity(target, credentials)))
            sameId = true;

        if (rehearsal && sameId && !rehearsalBackup(manifest))
            throw new IllegalArgumentException("恢复演练不能覆盖来源生产实例");
        if (text(target, "applicationService", "").isBlank())
            return; // The new host is rechecked after installation, before restore writes.
        String original = text(manifest, "databaseIdentity", "");
        if (original.isBlank() && !"资源备份".equals(manifest.get("scope")))
            throw new IllegalArgumentException("备份缺少实际数据库身份，不能安全执行覆盖式还原");
        String actualIdentity;
        if (Boolean.FALSE.equals(target.get("metadataDatabasePresent"))) {
            if (!Boolean.TRUE.equals(target.get("protectionRecovery")) || !sameId
                    || !"整体备份".equals(manifest.get("scope")))
                throw new IllegalArgumentException("缺失元数据库仅允许原失败任务绑定的整体保护恢复");
            var observed = database.observe(target, credentials);
            if (!observed.identity().equals(original)
                    || !observed.identity().equals(text(target, "databaseIdentity", "")))
                throw new IllegalArgumentException("缺失数据库的实际MySQL服务与原保护备份不一致");
            target.put("metadataDatabasePresent", observed.present());
            actualIdentity = observed.identity();
        } else actualIdentity = identity(target, credentials);
        if (!text(target, "databaseIdentity", "").isBlank()
                && !text(target, "databaseIdentity", "").equals(actualIdentity))
            throw new IllegalArgumentException("恢复目标的实际数据库与登记记录不一致，未执行覆盖。");
        if (ORIGINAL_ENTERPRISE.equals(mode) && !freshTarget && !independentRestore(manifest, target) && !original.isBlank() && !original.equals(actualIdentity))
            throw new IllegalArgumentException("企业版原部署的实际数据库身份已变化，未执行覆盖。");
        if (!original.isBlank() && original.equals(actualIdentity) && !sameId)
            throw new IllegalArgumentException("恢复目标实际指向备份来源数据库，已阻止异实例覆盖；请选择独立数据库");
    }

    @SuppressWarnings("unchecked")
    private List<Path> databaseVolumePaths(Map<String, Object> target, Map<String, String> c)
            throws Exception {
        Map<String, Object> config = compose.config(target, c),
                services = (Map<String, Object>) config.get("services");
        Map<String, Object> db =
                services.get(text(target, "databaseService", "")) instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : Map.of();
        Set<String> sources = new LinkedHashSet<>();
        if (db.get("volumes") instanceof List<?> volumes)
            for (Object item : volumes)
                if (item instanceof Map<?, ?> volume
                        && "bind".equals(String.valueOf(volume.get("type")))
                        && volume.get("source") != null)
                    sources.add(String.valueOf(volume.get("source")));
        String dbService = text(target, "databaseService", "");
        if (!dbService.isBlank()) {
            String id = compose.containerId(target, c, dbService);
            if (!id.isBlank()) {
                Map<String, Object> current = compose.container(target, c, id);
                if (current.get("Mounts") instanceof List<?> mounts)
                    for (Object item : mounts)
                        if (item instanceof Map<?, ?> mount
                                && "bind".equals(mount.get("Type"))
                                && mount.get("Source") != null) {
                            String source = String.valueOf(mount.get("Source"));
                            if (source.startsWith("/host_mnt/"))
                                source = source.substring("/host_mnt".length());
                            sources.add(source);
                        }
            }
        }
        List<Path> protectedPaths = new ArrayList<>();
        for (String source : sources) {
            if (HostCommands.managedLocal(target)) {
                // The MySQL UID can be the only account allowed to enter
                // this directory. Resolve the mount itself without opening it.
                String resolved = host.capture(target, c, "realpath -- " + quote(source));
                protectedPaths.add(Path.of(path(resolved)));
                continue;
            }
            String canonical =
                    host.capture(
                            target,
                            c,
                            "if [ -d "
                                    + quote(source)
                                    + " ]; then cd "
                                    + quote(source)
                                    + " && pwd -P; else cd "
                                    + quote(Path.of(source).getParent().toString())
                                    + " && printf '%s/%s' \"$(pwd -P)\" "
                                    + quote(Path.of(source).getFileName().toString())
                                    + "; fi");
            protectedPaths.add(Path.of(canonical).normalize());
        }
        return protectedPaths;
    }

    public void validateMigrationResources(Map<String, Object> source, Map<String, String> sc,
            Map<String, Object> target, Map<String, String> tc) throws Exception {
        List<String> resources = List.of("i18n", "font", "exportData", "map", "geo",
                "appearance", "static-resource", "plugin").stream()
                .map(name -> "data/" + name).toList();
        // Migration copies and deletes a fixed set of resource directories. They must never
        // overlap a MySQL bind mount, even when a full backup excludes that database directory.
        validateResourceBounds(source, sc, resources);
        validateResourceBounds(target, tc, resources);
    }

    private void validateResourceBounds(
            Map<String, Object> target, Map<String, String> c, List<String> incoming)
            throws Exception {
        List<Path> protectedPaths = databaseVolumePaths(target, c);
        Path base = Path.of(path(text(target, "path", "")));
        for (String relative : incoming) {
            safeRelative(relative);
            Path destination = base.resolve(relative).normalize();
            for (Path protectedPath : protectedPaths)
                if (destination.startsWith(protectedPath) || protectedPath.startsWith(destination))
                    throw new IllegalArgumentException(
                            "备份资源与目标 MySQL 卷或配置挂载冲突，未覆盖该路径：" + relative);
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> resourceRoots(Map<String, Object> i, Map<String, String> c,
            boolean includeConfiguration, boolean includeEtcd)
            throws Exception {
        String path = path(text(i, "path", ""));
        host.capture(
                i,
                c,
                "test -d " + quote(path + "/data") + " && test ! -L " + quote(path + "/data"));
        Set<String> excluded = new HashSet<>();
        if (!includeEtcd && ComposeManager.isManagedEnterprise(i)) excluded.add(ComposeManager.ETCD_DATA);
        for (Path protectedPath : databaseVolumePaths(i, c)) {
            String source = protectedPath.toString();
            if (source.equals(path + "/data"))
                throw new IllegalArgumentException("数据库与应用共用data根目录，无法安全区分文件保护范围");
            if (source.startsWith(path + "/data/"))
                excluded.add("data/" + source.substring((path + "/data/").length()).split("/")[0]);
        }
        List<String> roots = new ArrayList<>();
        if (HostCommands.managedLocal(i)) host.capture(i, c, HostCommands.localFiles(i, "resources"));
        String children =
                host.capture(
                        i,
                        c,
                        "if [ -d "
                                + quote(path + "/data")
                                + " ]; then find "
                                + quote(path + "/data")
                                + " -mindepth 1 -maxdepth 1 -print; fi");
        for (String child : children.split("\\r?\\n")) {
            if (child.isBlank()) continue;
            if (!child.startsWith(path + "/data/")
                    || child.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("资源路径包含无法归档的文件名");
            String relative = child.substring(path.length() + 1);
            if (!excluded.contains(relative)) roots.add(relative);
        }
        List<String> configFiles =
                new ArrayList<>(List.of("conf", "config", ".env", "install.conf"));
        if (ComposeManager.isVendorEnterprise(i))
            configFiles.addAll(List.of("apisix/apisix_conf", "apisix/plugins", "apisix/hooks", "bin/mysql"));
        if (i.get("composeFiles") instanceof List<?> composeFiles)
            for (Object file : composeFiles) configFiles.add(String.valueOf(file));
        else configFiles.add(text(i, "composeFile", "docker-compose.yml"));
        if (includeConfiguration)
            for (String relative : configFiles) {
                String exists =
                        host.capture(
                                i,
                                c,
                                "if [ -e "
                                        + quote(path + "/" + relative)
                                        + " ]; then printf yes; fi");
                if (exists.equals("yes")) roots.add(relative);
            }
        return roots;
    }

    // The non-root JVM never reads or changes the live etcd directory.
    private static boolean separateGateway(Map<String, Object> instance, List<String> roots) {
        return HostCommands.managedLocal(instance) && ComposeManager.isVendorEnterprise(instance)
                && roots.contains(ComposeManager.ETCD_DATA);
    }

    private static String archiveArguments(Map<String, Object> instance, List<String> roots) {
        boolean separate = separateGateway(instance, roots);
        return String.join(" ", roots.stream().filter(root -> !separate || !ComposeManager.ETCD_DATA.equals(root))
                .map(HostCommands::quote).toList());
    }

    private void checkResourceLinks(Map<String, Object> instance, Map<String, String> credentials, String args)
            throws Exception {
        if (args.isEmpty()) return;
        String link = host.capture(instance, credentials, "cd " + quote(path(text(instance, "path", "")))
                + " && find " + args + " -type l -print -quit");
        if (!link.isBlank())
            throw new IllegalArgumentException("资源范围包含符号链接，无法确认实际归档边界。请检查应用资源和插件目录，确认使用实际文件后重试。");
    }

    private static void requireGatewaySnapshot(Path root) throws IOException {
        Path db = root.resolve(ComposeManager.ETCD_DATA + "/data/member/snap/db");
        if (!Files.isRegularFile(db) || Files.size(db) == 0)
            throw new IllegalArgumentException("整体备份中的企业版网关 etcd 状态文件缺失或为空，请检查网关数据目录后重新备份。");
    }

    private void archiveResources(
            Map<String, Object> i, Map<String, String> c, List<String> roots, Path output)
            throws Exception {
        String temporary = "/tmp/deops-backup-" + UUID.randomUUID() + ".tar.gz";
        String args = archiveArguments(i, roots);
        String staging = "";
        try {
            checkResourceLinks(i, c, args);
            if (separateGateway(i, roots)) {
                String snapshot = host.capture(i, c, HostCommands.localFiles(i, "gateway-export"));
                if (!snapshot.matches("/tmp/de-gateway[.][A-Za-z0-9]{12}"))
                    throw new IllegalStateException("未取得网关备份临时目录。");
                staging = snapshot;
                args += " -C " + quote(staging) + " -- " + quote(ComposeManager.ETCD_DATA);
            } else args = "-- " + args;
            host.run(
                    i,
                    c,
                    "umask 077; COPYFILE_DISABLE=1 tar --no-xattrs -C "
                            + quote(text(i, "path", ""))
                            + " -czf "
                            + quote(temporary)
                            + " "
                            + args,
                    line -> {});
            host.download(i, c, temporary, output);
            Path check = Files.createTempDirectory(output.getParent(), "resource-check-");
            try {
                ArchiveSupport.extractResources(output, check);
                if (roots.contains(ComposeManager.ETCD_DATA) && ComposeManager.isVendorEnterprise(i))
                    requireGatewaySnapshot(check);
                for (String root : roots)
                    if (!Files.exists(check.resolve(root)))
                        throw new IllegalArgumentException("归档缺少清单中的资源，请核对资源目录后重新备份。");
            } finally {
                ArchiveSupport.deleteTree(check);
            }
        } finally {
            try {
                host.run(i, c, "rm -f -- " + quote(temporary)
                        + (staging.isEmpty() ? "" : "; rm -rf -- " + quote(staging)), line -> {});
            } catch (Exception ignored) {
            }
        }
    }

    private void replaceResources(
            Map<String, Object> i,
            Map<String, String> c,
            Path extracted,
            List<String> roots,
            Consumer<String> log, Runnable beforeWrite)
            throws Exception {
        String remote = "/tmp/deops-restore-" + UUID.randomUUID();
        Path tar = Files.createTempFile("deops-restore-", ".tar.gz");
        try {
            var archive = new ArrayList<>(List.of("tar", "--no-xattrs", "-C", extracted.toString(),
                    "-czf", tar.toString()));
            if (roots.isEmpty()) archive.addAll(List.of("-T", "/dev/null"));
            else {
                archive.add("--");
                archive.addAll(roots);
            }
            Process p = new ProcessBuilder(archive).redirectErrorStream(true).start();
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.MINUTES) || p.exitValue() != 0)
                throw new IOException("还原资源重新打包失败");
            host.run(i, c, "umask 077; mkdir -p " + quote(remote), line -> {});
            host.upload(i, c, tar, remote + "/resources.tar.gz");
            host.run(
                    i,
                    c,
                    "mkdir "
                            + quote(remote + "/content")
                            + " && tar -C "
                            + quote(remote + "/content")
                            + " -xzf "
                            + quote(remote + "/resources.tar.gz"),
                    line -> {});
            // Staging can take minutes. A newly mounted database directory must
            // not be added back to the deletion set by the archive's root list.
            Set<String> remove = new LinkedHashSet<>(resourceRoots(i, c, false, false));
            remove.addAll(roots);
            validateResourceBounds(i, c, List.copyOf(remove));
            boolean localGateway = separateGateway(i, roots);
            if (localGateway) {
                String next = quote(path(text(i, "path", "")) + "/.ops-gateway-next");
                host.run(i, c, "mkdir -m 700 -- " + next, line -> {});
                try {
                    host.run(i, c, "cp -aT -- " + quote(remote + "/content/" + ComposeManager.ETCD_DATA)
                            + " " + next, line -> {});
                    beforeWrite.run();
                    host.capture(i, c, HostCommands.localFiles(i, "gateway-import"));
                } finally {
                    // A successful switch consumes this directory. Never delete a
                    // staging directory from another attempt if mkdir failed.
                    host.run(i, c, "rm -rf -- " + next, line -> {});
                }
                remove.remove(ComposeManager.ETCD_DATA);
                roots = roots.stream().filter(root -> !ComposeManager.ETCD_DATA.equals(root)).toList();
            } else if (roots.contains(ComposeManager.ETCD_DATA) && ComposeManager.isVendorEnterprise(i)) {
                String etcd = quote(remote + "/content/" + ComposeManager.ETCD_DATA + "/data");
                String live = quote(path(text(i, "path", "")) + "/" + ComposeManager.ETCD_DATA + "/data");
                host.run(i, c, "test -d " + live + " && test ! -L " + live + " && chown -hR --reference=" + live + " -- " + etcd
                        + " && find " + etcd + " -type d -exec chmod 700 -- {} +"
                        + " && find " + etcd + " -type f -exec chmod 600 -- {} +"
                        + " && chmod 777 -- " + quote(remote + "/content/" + ComposeManager.ETCD_DATA), line -> {});
            }
            if (!localGateway && !remove.isEmpty()) beforeWrite.run();
            for (String relative : remove) {
                if (!relative.startsWith("data/") && !roots.contains(relative)) continue;
                safeRelative(relative);
                host.run(
                        i,
                        c,
                        "rm -rf -- " + quote(path(text(i, "path", "")) + "/" + relative),
                        line -> {});
            }
            for (String relative : roots) {
                safeRelative(relative);
                String destination = path(text(i, "path", "")) + "/" + relative;
                host.run(
                        i,
                        c,
                        "mkdir -p "
                                + quote(Path.of(destination).getParent().toString())
                                + " && cp -a -- "
                                + quote(remote + "/content/" + relative)
                                + " "
                                + quote(destination),
                        line -> {});
            }
            log.accept("已替换资源范围，保留数据库容器持久卷");
        } finally {
            Files.deleteIfExists(tar);
            try {
                host.run(i, c, "rm -rf -- " + quote(remote), line -> {});
            } catch (Exception ignored) {
            }
        }
    }

    private static void safeRelative(String value) {
        Path p = Path.of(value);
        if (p.isAbsolute() || value.contains("..") || value.contains("\\") || p.getNameCount() == 0)
            throw new IllegalArgumentException("备份资源路径无效");
    }

    @SuppressWarnings("unchecked")
    private void patchDatabase(
            Path path, Map<String, Object> target, Map<String, String> credentials)
            throws Exception {
        if (!Files.isRegularFile(path)) return;
        Yaml yaml = new Yaml();
        Map<String, Object> config;
        try {
            config = yaml.load(Files.readString(path));
        } catch (org.yaml.snakeyaml.error.YAMLException invalid) {
            throw new IllegalArgumentException("备份中的部署配置YAML格式错误，已中止恢复");
        }
        if (config == null) return;
        Map<String, Object> spring =
                config.get("spring") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : new LinkedHashMap<>();
        Map<String, Object> datasource =
                spring.get("datasource") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m
                        : new LinkedHashMap<>();
        if (!credentials.containsKey("runtimeDbUrl")
                || !credentials.containsKey("runtimeDbUser")
                || !credentials.containsKey("runtimeDbPassword"))
            throw new IllegalArgumentException("未识别目标应用侧数据库连接，不能用平台管理地址替代运行端配置");
        datasource.put("url", credentials.get("runtimeDbUrl"));
        datasource.put("username", credentials.get("runtimeDbUser"));
        datasource.put("password", credentials.get("runtimeDbPassword"));
        if (datasource.get("hikari") instanceof Map<?, ?> existing) {
            Map<String, Object> hikari = (Map<String, Object>) existing;
            if (hikari.containsKey("jdbc-url"))
                hikari.put("jdbc-url", credentials.get("runtimeDbUrl"));
            if (hikari.containsKey("username"))
                hikari.put("username", credentials.get("runtimeDbUser"));
            if (hikari.containsKey("password"))
                hikari.put("password", credentials.get("runtimeDbPassword"));
        }
        spring.put("datasource", datasource);
        config.put("spring", spring);
        Files.writeString(path, yaml.dump(config));
    }

    private Path artifact(Map<String, Object> record) {
        Path file = Path.of(text(record, "artifactPath", "")).toAbsolutePath().normalize();
        Path data = root.getParent().toAbsolutePath().normalize();
        if (!(file.startsWith(root.toAbsolutePath().normalize())
                        || file.startsWith(data.resolve("media")))
                || Files.isSymbolicLink(file)
                || !Files.isRegularFile(file) || !Files.isReadable(file))
            throw new BackupCheckFailure("不可访问", "备份文件无法读取。");
        return file;
    }

    private Map<String, Object> unpack(Map<String, Object> record, Path destination)
            throws Exception {
        return verifiedArchive(record, destination).manifest();
    }

    private record VerifiedArchive(Map<String, Object> manifest, Path file, long size, String digest, String state) {}

    private VerifiedArchive verifiedArchive(Map<String, Object> record, Path destination) throws Exception {
        String previous = text(record, "status", "");
        if (MIXED_RELEASE.equals(previous)) throw releaseMismatch(record);
        if (Set.of("已损坏", "不可访问", "校验失败").contains(previous))
            throw new BackupCheckFailure(previous, "备份上次校验未通过（" + previous + "）。");
        try {
            return readVerifiedArchive(record, destination);
        } catch (Exception failure) {
            String status = failure instanceof BackupCheckFailure check ? check.status
                    : failure instanceof NoSuchFileException || failure instanceof AccessDeniedException
                    ? "不可访问" : "校验失败";
            String issue = failure instanceof BackupCheckFailure check && MIXED_RELEASE.equals(status)
                    ? check.reason : "";
            store.recordBackupCheck(record, status, false, issue);
            if ("不可访问".equals(status) && !(failure instanceof BackupCheckFailure))
                throw new BackupCheckFailure(status, "备份文件无法读取。", failure);
            throw failure;
        }
    }

    public static final class BackupCheckFailure extends IllegalArgumentException {
        private final String status;
        private final String reason;
        BackupCheckFailure(String status, String reason) {
            this(status, reason, null);
        }
        BackupCheckFailure(String status, String reason, Throwable cause) {
            super(reason + advice(status), cause);
            this.status = status;
            this.reason = reason;
        }
        public OperationDiagnostic migrationDiagnostic(boolean source, String backupId) {
            String side = source ? "V2 源端" : "V3 目标端";
            return new OperationDiagnostic("复核" + side + "保护备份", side + reason, advice(status),
                    "", true, "备份编号 " + backupId);
        }
        private static String advice(String status) {
            return switch (status) {
                case "不可访问" -> "检查备份卷是否已挂载、文件是否可读，再到备份详情重新校验。";
                case "已损坏" -> "恢复原始备份文件，再到备份详情重新校验。";
                case MIXED_RELEASE -> "无法还原，请改用升级前校验通过的整体备份。";
                default -> "在备份详情重新校验，确认文件完整且可读。";
            };
        }
    }

    private VerifiedArchive readVerifiedArchive(Map<String, Object> record, Path destination)
            throws Exception {
        Path file = artifact(record);
        String state = MediaService.backupFileState(file);
        long size = Files.size(file);
        String digest = ArchiveSupport.sha256(file);
        String expected = text(record, "sha256", "");
        if (!expected.isBlank()
                && !MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.US_ASCII),
                        digest.getBytes(StandardCharsets.US_ASCII)))
            throw new BackupCheckFailure("已损坏", "备份文件的 SHA-256 与记录不符。");
        Path zip = destination.resolve("payload.zip");
        decrypt(file, zip);
        ArchiveSupport.extract(zip, destination);
        Files.delete(zip);
        Map<String, Object> manifest =
                json.readValue(
                        destination.resolve("manifest.json").toFile(), new TypeReference<>() {});
        if (!Objects.equals(manifest.get("formatVersion"), 1)
                || !(manifest.get("files") instanceof Map<?, ?> checksums))
            throw new IllegalArgumentException("备份清单格式不支持");
        for (var entry : checksums.entrySet()) {
            String relative = String.valueOf(entry.getKey());
            safeRelative(relative);
            Path part = destination.resolve(relative).normalize();
            if (!part.startsWith(destination)
                    || !Files.isRegularFile(part)
                    || !ArchiveSupport.sha256(part).equals(String.valueOf(entry.getValue())))
                throw new BackupCheckFailure("已损坏", "备份内容缺失或摘要不匹配。");
        }
        String scope = String.valueOf(manifest.get("scope"));
        if (!Set.of("资源备份", "数据备份", "整体备份").contains(scope))
            throw new IllegalArgumentException("备份声明了不支持的还原范围");
        // The files must have passed the checksum loop, not just exist in the archive.
        if (!scope.equals("资源备份") && !checksums.containsKey("database.json")
                || !scope.equals("数据备份") && !checksums.containsKey("resources.tar.gz"))
            throw new BackupCheckFailure("已损坏", "备份清单缺少所选范围的文件摘要。");
        if (checksRelease(manifest)) checkReleaseHistory(destination, manifest, checksums);
        if (!state.equals(MediaService.backupFileState(file)))
            throw new BackupCheckFailure("待复核", "校验期间文件已变化，请重新校验。");
        return new VerifiedArchive(manifest, file, size, digest, state);
    }

    // A Compose switch and the database restore are not atomic. Read the archived
    // migration scripts, not the current host, driver name or a row-count heuristic.
    private void checkReleaseHistory(Path root, Map<String, Object> manifest, Map<?, ?> checksums) throws IOException {
        var metadata = json.readTree(root.resolve("database.json").toFile());
        if (!metadata.path("tables").isArray())
            throw new BackupCheckFailure("已损坏", "备份缺少数据库表清单。");
        for (var table : metadata.path("tables")) {
            if (!"de_standalone_version".equalsIgnoreCase(table.path("name").asText())) continue;
            String file = table.path("file").asText();
            safeRelative(file);
            if (!file.startsWith("tables/") || !checksums.containsKey(file))
                throw new BackupCheckFailure("已损坏", "备份缺少数据库升级记录的校验信息。");
            List<String> columns = new ArrayList<>();
            table.path("columns").forEach(col -> columns.add(col.path("name").asText().toLowerCase(Locale.ROOT)));
            int script = columns.indexOf("script"), success = columns.indexOf("success");
            if (script < 0 || success < 0) throw new BackupCheckFailure("校验失败", "无法识别数据库升级记录。");
            boolean oldSchema = false, newSchema = false, complete = false;
            boolean binarySuccess = table.path("columns").get(success).path("binary").asBoolean();
            long rows = 0;
            try (var lines = Files.newBufferedReader(root.resolve(file), StandardCharsets.UTF_8)) {
                for (String line; (line = lines.readLine()) != null; ) {
                    rows++;
                    var row = json.readTree(line);
                    if (row == null || !row.isArray() || row.size() != columns.size())
                        throw new BackupCheckFailure("已损坏", "备份中的数据库升级记录不完整。");
                    String name = row.get(script).asText("");
                    if (name.isBlank())
                        throw new BackupCheckFailure("校验失败", "备份中的数据库升级记录缺少脚本名。");
                    if (!upgradeSucceeded(row.get(success).asText(""), binarySuccess))
                        throw new BackupCheckFailure(MIXED_RELEASE, "备份中的数据库有未执行成功的升级脚本。");
                    oldSchema |= "V3.42__ddl.sql".equals(name);
                    newSchema |= name.matches("V(3\\.4[3-8]|5\\.[12])__ddl\\.sql");
                    complete |= "V5.2__ddl.sql".equals(name);
                }
            }
            if (table.has("rows") && table.path("rows").asLong(-1) != rows)
                throw new BackupCheckFailure("已损坏", "备份中的数据库升级记录行数与清单不符。");
            // Flyway's script versions are independent of the DataEase release.
            // A new, uninitialized target can legitimately have no history.
            if ("v3.2.1".equals(manifest.get("version")) && newSchema)
                throw new BackupCheckFailure(MIXED_RELEASE, "备份中的应用为 v3.2.1，数据库已升级到更高版本。");
            if ("v3.3.1".equals(manifest.get("version")) && (oldSchema || newSchema) && !complete)
                throw new BackupCheckFailure(MIXED_RELEASE, "备份中的应用为 v3.3.1，数据库尚未完成对应升级。");
        }
    }

    // Earlier JDBC drivers archived TINYINT(1) as binary ASCII, and BIT as a packed byte.
    private static boolean upgradeSucceeded(String value, boolean binary) {
        if (binary) {
            try {
                byte[] bytes = Base64.getDecoder().decode(value);
                if (bytes.length == 1 && (bytes[0] == 0 || bytes[0] == '0')) return false;
                if (bytes.length == 1 && (bytes[0] == 1 || bytes[0] == '1')) return true;
            } catch (IllegalArgumentException invalid) {
                throw new BackupCheckFailure("校验失败", "无法读取数据库升级结果。", invalid);
            }
        } else {
            if ("0".equals(value) || "false".equalsIgnoreCase(value)) return false;
            if ("1".equals(value) || "true".equalsIgnoreCase(value)) return true;
        }
        throw new BackupCheckFailure("校验失败", "无法识别数据库升级结果。");
    }

    private void encrypt(Path source, Path output) throws Exception {
        BackupCipher.encrypt(source, output, key);
    }

    private void decrypt(Path source, Path output) throws Exception {
        BackupCipher.decrypt(source, output, key);
    }

    // Legacy portable files could claim recorded=true before restore-created
    // copies were classified. Retain the files, but do not promote that claim
    // into a trusted recovery point when they are re-exported.
    public static boolean originConfirmed(Map<String, Object> record) {
        return !record.containsKey("importedAt") || Boolean.TRUE.equals(record.get("originRecorded"))
                && (!record.containsKey("importSha256") || !text(record, "originalBackupId", "").isBlank());
    }

    /** Exports only this backup payload, never the platform encryption key or credential vault. */
    public Path exportPortable(Map<String, Object> record, char[] password) throws Exception {
        BackupCipher.validatePassword(password);
        Path temp = Files.createTempDirectory(root, ".export-");
        Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rwx------"));
        try {
            var manifest = unpack(record, temp);
            // The task outcome is known only after sealing the original backup. Include just
            // its safety classification in the authenticated portable payload, never the catalogue.
            String originalId = text(manifest, "id", "");
            boolean known = originConfirmed(record) && !originalId.isBlank()
                    && originalId.equals(text(record, record.containsKey("importedAt") ? "originalBackupId" : "id", ""));
            manifest.put("copyOrigin", Map.of("schema", 2, "backupId", originalId, "recorded", known,
                    "recoveryCopy", Boolean.TRUE.equals(record.get("recoveryCopy")),
                    "interruptedCopy", Boolean.TRUE.equals(record.get("interruptedCopy"))));
            json.writeValue(temp.resolve("manifest.json").toFile(), manifest);
            Path payload = temp.resolve("payload");
            Files.createDirectory(payload);
            try (var paths = Files.list(temp)) {
                for (Path part : paths.filter(path -> !path.equals(payload)).toList())
                    Files.move(part, payload.resolve(part.getFileName()));
            }
            Path plain = temp.resolve("export.zip");
            ArchiveSupport.zip(payload, plain);
            Path output = temp.resolve("backup.debackup");
            BackupCipher.export(plain, output, password);
            // Retain only the encrypted response until the HTTP stream has closed.
            try (var paths = Files.list(temp)) {
                for (Path part : paths.filter(path -> !path.equals(output)).toList())
                    ArchiveSupport.deleteTree(part);
            }
            return output;
        } catch (Exception failure) {
            ArchiveSupport.deleteTree(temp);
            throw failure;
        }
    }

    public Map<String, Object> importBackup(Map<String, Object> record, char[] password) throws Exception {
        Path file = artifact(record);
        String importedDigest = ArchiveSupport.sha256(file);
        if (!importedDigest.equals(text(record, "sha256", "")))
            throw new IllegalArgumentException("导入备份文件摘要已变化。");
        if (BackupCipher.portable(file)) {
            // The verified archive must be replaced atomically even when backups and media
            // are on separate mounted volumes.
            Path temp = Files.createTempDirectory(file.getParent(), ".import-");
            Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rwx------"));
            try {
                Path plain = temp.resolve("payload.zip"), managed = temp.resolve("managed.debackup");
                BackupCipher.importFile(file, plain, password);
                encrypt(plain, managed);
                Map<String, Object> candidate = new LinkedHashMap<>(record);
                candidate.put("artifactPath", managed.toString());
                candidate.put("sha256", ArchiveSupport.sha256(managed));
                verify(candidate); // Nothing is adopted before manifest and checksums pass.
                Files.move(managed, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                record.put("sha256", ArchiveSupport.sha256(file));
            } finally {
                ArchiveSupport.deleteTree(temp);
            }
        }
        Map<String, Object> verified = verify(record);
        String originalId = text(verified, "id", "");
        for (String field : List.of("id", "kind", "artifactPath", "fileName"))
            if (record.containsKey(field)) verified.put(field, record.get(field));
        var origin = verified.remove("copyOrigin") instanceof Map<?,?> saved ? saved : Map.of();
        // Older exports marked every local backup as recorded, even when a
        // previous failure was visible only in task history. Never promote them.
        boolean known = Integer.valueOf(2).equals(origin.get("schema"))
                && !originalId.isBlank() && originalId.equals(origin.get("backupId"))
                && Boolean.TRUE.equals(origin.get("recorded"));
        verified.put("originalBackupId", originalId);
        for (String flag : List.of("recoveryCopy", "interruptedCopy")) {
            if (!(origin.get(flag) instanceof Boolean)) known = false;
            if (Boolean.TRUE.equals(origin.get(flag))) verified.put(flag, true);
            else verified.remove(flag);
        }
        verified.put("originRecorded", known);
        verified.put("importSha256", importedDigest);
        verified.put("importedAt", Instant.now().toString());
        verified.put("drillStatus", "未演练");
        verified.put("offsite", null);
        verified.put("mirror", false);
        verified.put("storageHost", "operations-platform");
        verified.put("storageLabel", "运维平台备份库（物理位置待确认）");
        return verified;
    }

    private static Map<String, Object> snapshot(Map<String, Object> i) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String field :
                List.of(
                        "id",
                        "name",
                        "environment",
                        "host",
                        "path",
                        "version",
                        "arch",
                        "port",
                        "dbType",
                        "dbHost",
                        "dbPort",
                        "dbName",
                        "dbUser",
                        "connection",
                        "environmentConfig",
                        "applicationService",
                        "databaseService",
                        "composeFile",
                        "composeFiles",
                        "composeProject",
                        "deploymentAdapter",
                        "serviceCount",
                        "databaseIdentity",
                        "hostIdentity",
                        "machineIdentity",
                        "environmentPurpose"))
            if (i.containsKey(field)) result.put(field, i.get(field));
        if ("演练".equals(i.get("tag"))) result.put("environmentPurpose", "rehearsal");
        return result;
    }

    private static List<Map<String, Object>> coverage(String scope, List<String> roots,
            boolean enterprise, boolean vendor, boolean metadataOnly) {
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean full = scope.equals("整体备份");
        for (String name : List.of("metadata", "engine", "files", "plugins", "config")) {
            boolean included =
                    switch (name) {
                        case "metadata" -> !scope.equals("资源备份");
                        case "engine" -> !metadataOnly && !scope.equals("资源备份");
                        case "files", "plugins" -> !scope.equals("数据备份");
                        default -> full && !vendor;
                    };
            rows.add(
                    Map.of(
                            "id",
                            name,
                            "name",
                            Map.of(
                                            "metadata",
                                            "元数据库",
                                            "engine",
                                            "数据引擎中的数据",
                                            "files",
                                            "资源文件与驱动",
                                            "plugins",
                                            "插件文件",
                                            "config",
                                            "部署配置与恢复密钥")
                                    .get(name),
                            "mode",
                            included ? "included" : "excluded",
                            "required",
                            full && (!vendor || !name.equals("config")),
                            "location",
                            "备份归档清单",
                            "detail",
                            name.equals("engine") && metadataOnly ? "仅导出元数据库，请单独备份引擎"
                                    : name.equals("engine") ? "仅包含共库引擎，外部数据源需单独备份"
                                    : vendor && name.equals("config") ? "还原时保留原部署配置"
                                    : "按归档实际内容核验"));
        }
        if (enterprise && full) {
            boolean state = roots.contains(ComposeManager.ETCD_DATA);
            rows.add(Map.of("id", "gateway", "name", "APISIX 网关状态",
                    "mode", state ? "included" : "excluded", "required", vendor,
                    "detail", state ? "原部署可恢复 etcd 状态。空机重建使用原厂路由，覆盖其他实例时保留目标网关。"
                            : "未归档 etcd 状态。需要还原时请选择暂停应用写入。"));
        }
        return rows;
    }
}
