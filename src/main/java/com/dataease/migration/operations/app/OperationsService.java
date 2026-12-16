package com.dataease.migration.operations.app;

import com.dataease.migration.operations.core.CredentialVault;
import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.operations.core.OperationsApiException;
import com.dataease.migration.operations.core.OperationsProperties;
import com.dataease.migration.operations.core.OperationsStore;
import com.dataease.migration.operations.core.PlatformLogs;
import com.dataease.migration.operations.exec.BackupService;
import com.dataease.migration.operations.exec.ComposeManager;
import com.dataease.migration.operations.exec.ExecutionService;
import com.dataease.migration.operations.exec.HostCommands;
import com.dataease.migration.operations.media.DataEaseOfflinePackage;
import com.dataease.migration.operations.media.MediaService;
import com.dataease.migration.service.MigrationService;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static com.dataease.migration.operations.exec.HostCommands.installDirectory;
import static com.dataease.migration.operations.exec.HostCommands.uncertainCompletion;

/** Single-node durable application coordinator. All mutation eligibility is enforced here. */
@Service
@EnableScheduling
public final class OperationsService {
    private static final Set<String> MUTATIONS =
            Set.of("install", "upgrade", "migrate", "backup", "restore", "plugin", "service", "automation", "uninstall", "release");
    private static final Set<String> ACCEPTANCE_KINDS = Set.of("install", "upgrade", "migrate", "restore", "plugin");
    private static final String RELEASE_IDENTITY_STAGE = "核对实例身份";
    private static final String RELEASE_CHECK_STAGE = "切换前复核运行条件";
    private static final String RELEASE_SWITCH_STAGE = "切换业务入口并核验服务";
    private static final String ACCEPTANCE_DECISION_STAGE = "确认验收与访问策略";
    private static final String MIGRATION_ACCEPTANCE_STAGE = "确认 V3 业务验收";
    private static final String REGISTER_TARGET_STAGE = "登记并复核目标身份";
    private static final String AUTOMATED_ACCEPTANCE_STAGE = "自动核验验收条件";
    private static final String INSTALL_CHECK_STAGE = "核验应用、数据库与自动任务";
    private static final String RETAIN_ISOLATION_STAGE = "核验并保留隔离环境";
    private static final String VERIFY_MIGRATED_EXCEL_STAGE = "复核 V3 的 Excel / CSV 查询";
    private static final String STOP_SOURCE_MYSQL_STAGE = "停止原 V2 内置 MySQL";
    private static final String SWITCH_DECTL_STAGE = "将全局 dectl 切换至 V3";
    private static final String ABORT_ACCEPTANCE_STAGE = "停止目标并结束验收";
    private static final String UPGRADE_ROLLBACK_STAGE = "恢复升级前的版本和数据";
    private static final String UPGRADE_TARGET_RECHECK = "复核升级目标";
    private static final String UPGRADE_PLUGINS_RECHECK = "复核企业版插件兼容性";
    private static final String UPGRADE_ROLLBACK_RECHECK = "复核原厂部署与回退条件";
    private static final String UPGRADE_SPACE_RECHECK = "复核升级磁盘空间";
    private static final String PLUGIN_TARGET_RECHECK = "复核插件安装目标";
    private static final String RESTORE_TARGET_RECHECK = "复核备份与恢复目标";
    private static final String MIGRATION_ENDPOINT_RECHECK = "复核两端连接与执行条件";
    private static final String SERVICE_SNAPSHOT = "核对停服前的运行状态";
    private static final String BACKUP_RECHECK = "核对实际备份范围";
    private static final String AUTOMATION_RECHECK = "复核验收、目标身份与调度清单";
    private static final String RECONCILE_STAGE = "核查目标运行状态";
    private static final Set<String> KINDS =
            Set.of(
                    "install", "upgrade", "migrate", "backup", "restore", "check", "plugin",
                    "service", "automation");
    private static final Set<String> ACTIVE =
            Set.of(
                    "queued",
                    "running",
                    "pending_acceptance",
                    "checking_acceptance",
                    "accepting",
                    "aborting",
                    "reconciliation_required",
                    "reconciling");
    private static final Set<String> SCOPES = Set.of("整体备份", "数据备份", "资源备份");
    private static final String NOT_INSTALLED = "未安装";
    private static final List<String> HOST_FIELDS =
            List.of("host", "connection", "arch", "sshUser", "sshPort", "sshAuth", "hostFingerprint",
                    "machineIdentity", "registeredLocally", "localBuiltin");
    private static final List<String> SSH_FIELDS =
            List.of("sshUser", "sshPort", "sshAuth", "sshPassword", "privateKey", "passphrase", "hostKey");
    private static final ZoneId PLAN_ZONE = ZoneId.of("Asia/Shanghai");
    private final OperationsStore store;
    private final CredentialVault vault;
    private final ExecutionService execution;
    private final MediaService media;
    private final ObjectMapper mapper;
    private final OperationsProperties properties;
    private final PlatformLogs platformLogs;
    private final Set<String> adminOperations = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor =
            new ThreadPoolExecutor(
                    4,
                    4,
                    60,
                    TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(128),
                    runnable -> {
                        Thread thread = new Thread(runnable, "operations-task");
                        thread.setDaemon(false);
                        return thread;
                    });

    public OperationsService(
            OperationsStore store,
            CredentialVault vault,
            ExecutionService execution,
            MediaService media,
            ObjectMapper mapper,
            OperationsProperties properties,
            PlatformLogs platformLogs) {
        this.store = store;
        this.vault = vault;
        this.execution = execution;
        this.media = media;
        this.mapper = mapper;
        this.properties = properties;
        this.platformLogs = platformLogs;
    }

    @PostConstruct
    public synchronized void recoverInterruptedTasks() {
        for (Map<String, Object> task : store.list("tasks")) {
            String state = text(task, "state");
            if ("checking_acceptance".equals(state)) {
                String detail = "运维服务重启时中断了运行核验，请重新核验后完成验收。";
                markStageFailed(task, detail);
                var acceptance = new LinkedHashMap<>(map(task, "acceptance"));
                acceptance.putAll(obj("checks", List.of(), "automatedPassed", false, "releaseConfirmed", false));
                acceptance.remove("checkedAt");
                task.putAll(obj("state", "pending_acceptance", "status", "待验收", "progress", 100,
                        "error", detail, "currentCheck", "", "liveChecks", List.of(), "acceptance", acceptance));
                task.remove("currentCheckStartedAt");
                task.remove("stageActivity");
                appendLog(task, detail);
                store.put("tasks", text(task, "id"), task);
                continue;
            }
            if (!Set.of("queued", "running", "aborting", "accepting", "reconciling")
                    .contains(state)) continue;
            boolean neverStarted = "queued".equals(state) && !hasExecutionEvidence(task);
            if (MUTATIONS.contains(text(task, "kind")) && !neverStarted && !readOnlyStage(task)) {
                markReconciliationRequired(
                        text(task, "id"),
                        null,
                        "service_restart",
                        "运维服务在变更执行期间中断，不能确认旧的远端进程或SQL已结束。");
                continue;
            }
            task.put("state", "failed");
            if (neverStarted) task.put("targetUnchanged", true);
            task.put("status", "失败");
            task.put("endedAt", now());
            task.put("failureStage", text(task, "currentStage"));
            task.put(
                    "error",
                    neverStarted
                            ? "运维服务重启；该排队任务没有开始执行，未自动续跑，请重新预检查。"
                            : "只读检查在服务重启时中断，未自动续跑，可重新运行检查。");
            markStageFailed(task, text(task, "error"));
            if (neverStarted && !map(map(task, "command"), "registeredHostSnapshot").isEmpty())
                store.saveInstanceAndTask(map(map(task, "command"), "registeredHostSnapshot"), task);
            else if (!neverStarted || !store.discardPendingMigrationTarget(task)) store.put("tasks", text(task, "id"), task);
        }
    }

    @PreDestroy
    public void close() {
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS))
                properties.retainLockUntilProcessExit();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            properties.retainLockUntilProcessExit();
        }
    }

    public synchronized Map<String, Object> state() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("containerized", execution.containerized());
        result.put("localManagement", execution.localManagement());
        result.put("remoteOnly", HostCommands.REMOTE_ONLY);
        if (execution.localManagement()) result.put("localInstallPaths", execution.localInstallPaths());
        var tasks = store.list("tasks");
        Collections.reverse(tasks);
        var inventory = instanceInventory(HostCommands.REMOTE_ONLY);
        var instances = inventory.instances();
        result.put("serverCount", inventory.serverCount());
        var repositoryHost = instances.stream().filter(i -> "local".equals(i.get("connection")))
                .filter(i -> !text(i, "hostIdentity").isBlank()).findFirst().orElse(Map.of());
        Map<String, Map<String, Object>> instancesById = new HashMap<>();
        for (var instance : instances) instancesById.put(text(instance, "id"), instance);
        Map<String, Map<String, Object>> completedDrills = new HashMap<>();
        Map<String, Map<String, Object>> latestMigrations = new HashMap<>();
        for (var task : tasks) {
            if (!"migrate".equals(text(task, "kind")) || !bool(task, "dataChanged")) continue;
            String targetId = text(task, "targetId");
            var target = instancesById.get(targetId);
            if (target != null && currentDeployment(target, task)) latestMigrations.putIfAbsent(targetId, task);
        }
        for (var task : tasks)
            if ("restore".equals(text(task, "kind")) && "rehearsal".equals(text(task, "restorePurpose"))
                    && accepted(task, "isolated") && !text(task, "backupId").isBlank())
                completedDrills.putIfAbsent(text(task, "backupId"), task);
        for (String collection :
                List.of(
                        "instances",
                        "packages",
                        "plugins",
                        "backups",
                        "tasks",
                        "downloads",
                        "plans",
                        "healthPlans")) {
            List<Map<String, Object>> records = switch (collection) {
                case "tasks" -> tasks;
                case "instances" -> instances;
                default -> store.list(collection);
            };
            if (HostCommands.REMOTE_ONLY && (collection.equals("plans") || collection.equals("healthPlans")))
                records.removeIf(plan -> !instancesById.containsKey(text(plan, "instanceId")));
            if (collection.equals("instances")) {
                for (var task : tasks) {
                    String targetId = text(task, "targetId");
                    var destination = instancesById.get(targetId);
                    if (!isAcceptedSameHostMigration(task) || destination == null
                            || vacant(destination) || !currentDeployment(destination, task)) continue;
                    var source = instancesById.get(text(task, "instanceId"));
                    if (source != null && sameTaskDeployment(source, map(task, "instanceSnapshot"))
                            && "已停止".equals(text(source, "status")) && bool(source, "migrationDatabaseStopped"))
                        source.putIfAbsent("archivedByMigrationTo", targetId);
                }
                for (var instance : records) {
                    if (vacant(instance)) {
                        if (needsHostConnection(instance)) instance.put("needsHostConnection", true);
                        continue;
                    }
                    normalizeHealth(instance);
                    preserveIsolatedStatus(instance);
                    var change = latestAcceptanceChange(instance, tasks);
                    instance.put("canManageAutomation", automationBlockReason(instance, tasks, change).isEmpty());
                    if (releaseCandidate(instance) && acceptedInIsolation(change))
                        instance.put("canOpenAccess", true);
                    var accounts = latestAccountChange(instance, tasks);
                    if (Set.of("migrate", "restore").contains(text(accounts, "kind")))
                        instance.remove("hasInitialAdmin");
                    var refs = adminReferences(instance, accounts, tasks, true);
                    if ("migrate".equals(text(accounts, "kind")) && !refs.isEmpty())
                        instance.put("hasMigratedInitialAdmin", true);
                    if (refs.isEmpty()) {
                        instance.remove("hasInitialAdmin");
                        instance.remove("hasMigratedInitialAdmin");
                    }
                    instance.put("canViewDataEaseAdmin", !refs.isEmpty() && adminTargetReady(instance, tasks, false));
                    instance.put("canResetDataEaseAdmin", adminTargetReady(instance, tasks, true));
                }
            } else if (!collection.equals("tasks")) Collections.reverse(records);
            result.put(collection, records.stream().map(record -> switch (collection) {
                case "downloads" -> com.dataease.migration.operations.media.PackageDownloadService.publicView(record);
                case "packages" -> publicRecord(media.packageDisplay(record));
                case "tasks" -> {
                    var task = taskView(record, instancesById.get(text(record, "targetId")));
                    var source = instancesById.get(text(record, "instanceId"));
                    if (source != null && !text(record, "instanceId").equals(text(record, "targetId")))
                        task.put("currentSource", sameTaskDeployment(source, map(record, "instanceSnapshot")));
                    yield task;
                }
                case "backups" -> {
                    var backup = publicRecord(record);
                    var instance = instancesById.get(text(record, "instanceId"));
                    if (instance == null && !record.containsKey("importedAt")) {
                        var matches = instances.stream().filter(candidate -> !vacant(candidate)
                                && BackupService.readoptedVendorBackup(record, candidate)).limit(2).toList();
                        if (matches.size() == 1) {
                            instance = matches.get(0);
                            backup.put("currentInstanceId", instance.get("id"));
                        }
                    }
                    boolean current = instance != null && !vacant(instance)
                            && BackupService.belongsToDeployment(record, instance);
                    if ("operations-platform".equals(record.get("storageHost"))) {
                        backup.put("offsite", separateRepositoryHost(map(record, "instanceSnapshot"), repositoryHost));
                        backup.put("storageLabel", "运维中心备份库");
                    }
                    backup.put("currentInstanceDeployment", current);
                    backup.put("beforeMigration", current && predatesMigration(record,
                            latestMigrations.get(text(instance, "id"))));
                    var drill = completedDrills.get(text(record, "id"));
                    if (drill != null)
                        backup.put("lastDrillAt", text(map(drill, "acceptance"), "completedAt"));
                    yield backup;
                }
                default -> publicRecord(record);
            }).toList());
        }
        return result;
    }

    // Discover infrastructure only. Adopting a deployment still requires an authenticated probe.
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void discoverLocalHost() {
        if (!execution.localManagement()) return;
        try {
            var instances = instanceInventory().instances();
            var existing = instances.stream().filter(OperationsService::localRegistration)
                    .findFirst().orElse(null);
            if (existing != null && (!"local".equals(existing.get("connection")) || isLocked(text(existing, "id"))))
                return;
            var observed = execution.localHost(existing == null ? "" : text(existing, "machineIdentity"));
            if (existing == null && instances.stream().anyMatch(item -> samePhysicalHost(item, observed))) {
                // Keep an explicitly registered SSH deployment and its saved connection intact.
                return;
            }
            if (existing != null) {
                String pinned = text(existing, "machineIdentity");
                String engine = text(existing, "hostIdentity");
                if (!pinned.isBlank() && !pinned.equals(observed.get("machineIdentity"))
                        || !engine.isBlank() && !engine.startsWith("machine:") && !engine.equals(observed.get("hostIdentity")))
                    throw conflict("本机身份与登记时不一致。");
                if (!vacant(existing)) return;
            }
            var host = existing == null
                    ? obj("id", id("instance"), "name", "本机", "status", NOT_INSTALLED,
                            "environment", "测试", "createdAt", now())
                    : new LinkedHashMap<>(existing);
            host.remove("needsHostConnection");
            host.remove("requiresLocalAdoption");
            host.remove("adoptionPath");
            host.putAll(observed);
            host.put("localBuiltin", true);
            if (host.equals(existing)) return;
            long revision = existing == null ? 1 : number(existing, "revision") + 1;
            host.put("revision", revision);
            host.put("connectionProfile", profile(host, revision));
            store.put("instances", text(host, "id"), host);
        } catch (Exception failure) {
            platformLogs.publish(PlatformLogs.Level.WARN, "实例管理",
                    "本机自动纳管未完成，请核对本机执行组件、目录挂载和原主机身份。已保留所有已登记实例。", "");
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void refreshLegacyPackages() {
        var legacy = store.list("packages").stream().filter(media::needsPackageVerification).toList();
        if (legacy.isEmpty()) return;
        executor.execute(() -> {
            for (var record : legacy) {
                if (Thread.currentThread().isInterrupted()) return;
                String id = text(record, "id");
                try {
                    if (store.find("packages", id).filter(media::needsPackageVerification).isPresent())
                        verifyPackage(id);
                } catch (Exception failure) {
                    platformLogs.publish(PlatformLogs.Level.WARN, "软件包管理", "离线包校验状态未能更新。", id);
                }
            }
        });
    }

    public Map<String, Object> probe(Map<String, Object> request) throws Exception {
        Map<String, Object> config = cleanConfig(map(request, "config"));
        requireEnvironment(text(config, "environment"));
        boolean local = "local".equals(config.get("connection"));
        if (local) {
            requireManagementMode(config);
            config.put("host", "127.0.0.1");
            if (execution.localManagement() && "host".equals(text(request, "mode")))
                throw conflict("本机已默认纳管，请在实例列表使用本机。");
        }
        Map<String, String> input = credentials(request.get("credentials"));
        if (local && !sshCredentials(input).isEmpty()) throw bad("本机无需 SSH 连接信息。");
        ExecutionService.Inspection found;
        try {
            found = "host".equals(text(request, "mode"))
                    ? inspectVacantHost(config, input)
                    : execution.inspectForRegistration(config, input);
        } catch (Exception error) {
            throw connectionFailure("连接识别失败", error, input);
        }
        Map<String, Object> instance =
                connectionSummary(new LinkedHashMap<>(found.instance()), found.credentials());
        if (local && execution.localManagement()) {
            instance.putAll(execution.inspectHost(instance, Map.of()));
        }
        String reference = vault.put(found.credentials());
        String id = id("probe");
        Map<String, Object> record =
                obj(
                        "id",
                        id,
                        "instance",
                        instance,
                        "credentialRef",
                        reference,
                        "expiresAt",
                        Instant.now().plusSeconds(600).toString());
        synchronized (this) {
            store.put("probes", id, record);
        }
        return obj(
                "probeId",
                id,
                "instance",
                publicRecord(instance),
                "expiresAt",
                record.get("expiresAt"));
    }

    private ExecutionService.Inspection inspectVacantHost(Map<String, Object> config, Map<String, String> input)
            throws Exception {
        return inspectVacantHost(config, input, Map.of());
    }

    private ExecutionService.Inspection inspectVacantHost(Map<String, Object> config, Map<String, String> input,
            Map<String, Object> pendingHost) throws Exception {
        var connection = required(config, "connection");
        if (!Set.of("local", "ssh").contains(connection)) throw bad("请选择连接方式。");
        var host = new LinkedHashMap<String, Object>();
        host.put("connection", connection);
        host.put("host", connection.equals("local") ? "127.0.0.1" : required(config, "host").strip());
        if (!text(host, "host").matches("[A-Za-z0-9_.:\\[\\]-]{1,253}"))
            throw bad("请填写有效的服务器 IP 或主机名。");
        Map<String, String> ssh = connection.equals("local") ? Map.of() : sshCredentials(input);
        if (connection.equals("ssh")) {
            if (ssh.getOrDefault("sshUser", "").isBlank()) throw bad("请输入 SSH 用户名。");
            String port = ssh.getOrDefault("sshPort", "22");
            if (!port.matches("[0-9]{1,5}") || Integer.parseInt(port) < 1 || Integer.parseInt(port) > 65535)
                throw bad("SSH 端口须为 1–65535。");
            boolean key = "key".equals(ssh.get("sshAuth"));
            if (ssh.getOrDefault(key ? "privateKey" : "sshPassword", "").isBlank())
                throw bad(key ? "请选择 SSH 私钥。" : "请输入 SSH 密码。");
        }
        if (!text(config, "machineIdentity").isBlank()) host.put("machineIdentity", config.get("machineIdentity"));
        host.putAll(OperationDiagnostic.at("识别服务器环境", () -> execution.inspectHost(host, ssh, pendingHost)));
        host.put("status", NOT_INSTALLED);
        return new ExecutionService.Inspection(host, ssh);
    }

    private static boolean vacant(Map<String, Object> instance) {
        return NOT_INSTALLED.equals(text(instance, "status"));
    }

    private record InstanceInventory(List<Map<String, Object>> instances, int serverCount) {}

    // Always include hidden local records in duplicate and deployment conflict checks.
    private InstanceInventory instanceInventory() {
        return instanceInventory(false);
    }

    // An uninstalled entry represents spare capacity on the server, not another deployment.
    // Keep individual IDs for version-specific operations, task history and protection backups.
    private InstanceInventory instanceInventory(boolean remoteOnly) {
        var records = store.list("instances");
        if (remoteOnly) records.removeIf(record -> "local".equals(record.get("connection")));
        var representatives = new HashMap<String, Map<String, Object>>();
        for (var record : records) {
            representatives.merge(serverKey(record), record, (first, next) -> {
                if (!vacant(first)) return first;
                if (!vacant(next) || bool(next, "localBuiltin") && !bool(first, "localBuiltin")) return next;
                return first; // SQLite returns the original registration before migration targets.
            });
        }
        records.removeIf(record -> vacant(record) && representatives.get(serverKey(record)) != record);
        return new InstanceInventory(records, representatives.size());
    }

    private static void requireManagementMode(Map<String, Object> instance) {
        if (HostCommands.REMOTE_ONLY && "local".equals(instance.get("connection")))
            throw conflict("当前仅支持 SSH 连接。管理本机请切回默认的本机管理配置。");
    }

    private static String serverKey(Map<String, Object> record) {
        String machine = text(record, "machineIdentity");
        if ("local".equals(text(record, "connection"))) return "local:" + machine;
        if (!machine.isBlank()) return "machine:" + machine + "/" + text(record, "host");
        String engine = text(record, "hostIdentity");
        return engine.isBlank() ? "instance:" + text(record, "id") : "engine:" + engine;
    }

    private boolean needsHostConnection(Map<String, Object> instance) {
        return vacant(instance) && "local".equals(text(instance, "connection"))
                && !execution.localManagement();
    }

    private static Map<String, String> sshCredentials(Map<String, String> input) {
        var result = new LinkedHashMap<String, String>();
        for (String key : SSH_FIELDS)
            if (input.containsKey(key)) result.put(key, input.get(key));
        return result;
    }

    private static void copyHostFields(Map<String, Object> from, Map<String, Object> to) {
        for (String key : HOST_FIELDS)
            if (from.containsKey(key)) to.put(key, from.get(key));
    }

    private void verifyRegisteredHost(Map<String, Object> target, Map<String, String> ssh) throws Exception {
        String identity = text(target, "machineIdentity");
        if (identity.isBlank()) return;
        var observed = execution.inspectHost(target, ssh);
        if (!identity.equals(observed.get("machineIdentity")) || !text(target, "arch").equals(observed.get("arch")))
            throw conflict("服务器身份或架构与登记时不一致，请核对连接目标。");
    }

    private void verifyRegisteredDeployment(Map<String, Object> command, Map<String, Object> target,
            Map<String, String> credentials, Map<String, Object> pkg) throws Exception {
        verifyRegisteredHost(target, credentials);
        var observed = new LinkedHashMap<>(target);
        var checks = new ArrayList<Map<String, Object>>();
        execution.precheckTarget(observed, credentials, media.verifiedPackage(pkg), title -> {}, checks::add);
        if (!passed(checks)) throw conflict(firstBlocked(checks));
        if (!text(command, "targetHostIdentity").equals(text(observed, "hostIdentity"))
                || bool(command, "runtimeBootstrap") != bool(observed, "runtimeBootstrap"))
            throw conflict("服务器 Docker 环境在预检查后已变化，请重新确认。");
    }

    public synchronized Map<String, Object> register(Map<String, Object> request) {
        Map<String, Object> probe = store.find("probes", required(request, "probeId"))
                .filter(record -> !expired(record))
                .orElseThrow(() -> new OperationsApiException(HttpStatus.GONE,
                        "本次识别结果已失效，请重新测试连接。"));
        Map<String, Object> instance = new LinkedHashMap<>(map(probe, "instance"));
        requireManagementMode(instance);
        instance.put("name", required(request, "name"));
        String environment = required(request, "environment");
        requireEnvironment(environment);
        instance.put("environment", environment);
        var slot = "local".equals(instance.get("connection")) && !vacant(instance)
                ? instanceInventory().instances().stream().filter(item -> vacant(item) && bool(item, "localBuiltin"))
                        .findFirst().orElse(null) : null;
        if (slot != null) {
            requireUnlocked(text(slot, "id"));
            if (!text(slot, "machineIdentity").equals(instance.get("machineIdentity"))
                    || !text(slot, "hostIdentity").isBlank() && !text(slot, "hostIdentity").equals(instance.get("hostIdentity")))
                throw conflict("本机身份已变化，未接入该实例。");
            instance.put("localBuiltin", true);
        }
        rejectDuplicate(instance, slot == null ? null : text(slot, "id"));
        long revision = slot == null ? 1 : number(slot, "revision") + 1;
        instance.put("id", slot == null ? id("instance") : slot.get("id"));
        instance.put("credentialRef", probe.get("credentialRef"));
        instance.put("revision", revision);
        instance.put("createdAt", slot == null ? now() : slot.get("createdAt"));
        instance.put("connectionProfile", profile(instance, revision));
        if (!vacant(instance)) instance.put("environmentConfig", environmentConfig(instance));
        store.registerInstance(instance, text(probe, "id"));
        return publicRecord(instance);
    }

    public Map<String, Object> updateConnection(String id, Map<String, Object> request)
            throws Exception {
        Map<String, Object> previous;
        synchronized (this) {
            previous = requireUnlocked(id);
            requireRevision(previous, request);
        }
        boolean pairing = needsHostConnection(previous);
        if (pairing && !"ssh".equals(text(request, "connection")))
            throw bad("请通过 SSH 连接运维中心所在的宿主机。");
        if (!pairing && (request.containsKey("connection") && !text(previous, "connection").equals(text(request, "connection"))
                || request.containsKey("host") && !text(previous, "host").equals(text(request, "host"))))
            throw bad("该实例已绑定服务器，不能更改连接目标。");
        Map<String, String> updated = new LinkedHashMap<>(secrets(previous));
        Map<String, String> supplied = credentials(request.get("credentials"));
        String oldAuth =
                updated.getOrDefault(
                        "sshAuth",
                        updated.getOrDefault("privateKey", "").isBlank() ? "password" : "key");
        String auth = supplied.getOrDefault("sshAuth", oldAuth);
        if (!"local".equals(text(previous, "connection")) && !auth.equals(oldAuth)) {
            if (auth.equals("password") && supplied.getOrDefault("sshPassword", "").isBlank())
                throw bad("切换为密码认证时，请填写新的 SSH 密码。");
            if (auth.equals("key") && supplied.getOrDefault("privateKey", "").isBlank())
                throw bad("切换为私钥认证时，请选择新的私钥文件。");
        }
        supplied.forEach(
                (key, value) -> {
                    if (!value.isBlank()) updated.put(key, value);
                });
        if (auth.equals("password")) {
            updated.remove("privateKey");
            updated.remove("passphrase");
        } else updated.remove("sshPassword");
        if (pairing || !"local".equals(previous.get("connection"))) updated.put("sshAuth", auth);
        else updated.keySet().removeAll(SSH_FIELDS);
        ExecutionService.Inspection found;
        try {
            if (pairing) {
                found = inspectVacantHost(obj("connection", "ssh", "host", required(request, "host")), updated, previous);
            } else if (vacant(previous)) {
                found = inspectVacantHost(previous, updated);
                if (!text(previous, "machineIdentity").equals(text(found.instance(), "machineIdentity"))
                        || !text(previous, "arch").equals(text(found.instance(), "arch")))
                    throw conflict("服务器身份或架构已变化，请核对连接目标。");
            } else found = execution.inspectConnection(previous, updated);
        } catch (Exception error) {
            throw connectionFailure("连接更新失败", error, updated);
        }
        synchronized (this) {
            Map<String, Object> current = requireUnlocked(id);
            if (number(current, "revision") != number(previous, "revision"))
                throw conflict("连接配置已变化，请重新打开维护。");
            String old = text(current, "credentialRef");
            current.putAll(cleanConfig(found.instance()));
            if (text(current, "machineIdentity").isBlank() && !text(found.instance(), "machineIdentity").isBlank())
                current.put("machineIdentity", found.instance().get("machineIdentity"));
            if ("隔离运行".equals(found.instance().get("status")) && "isolated".equals(found.instance().get("accessMode")))
                current.put("accessMode", "isolated");
            preserveIsolatedStatus(current);
            if (vacant(current)) copyHostFields(found.instance(), current);
            if (pairing) {
                current.put("needsHostConnection", false);
                current.put("registeredLocally", true);
            }
            connectionSummary(current, found.credentials());
            current.put("id", id);
            current.put("name", previous.get("name"));
            current.put("environment", previous.get("environment"));
            if (pairing || !vacant(current)) rejectDuplicate(current, id);
            current.put("credentialRef", vault.put(found.credentials()));
            current.put("revision", number(previous, "revision") + 1);
            current.put("connectionProfile", profile(current, number(current, "revision")));
            store.put("instances", id, current);
            if (!old.isBlank()) vault.delete(old);
            return publicRecord(current);
        }
    }

    public synchronized Map<String, Object> updateEnvironment(
            String id, Map<String, Object> request) {
        Map<String, Object> instance = requireUnlocked(id);
        requireRevision(instance, request);
        if (request.containsKey("name")) instance.put("name", required(request, "name"));
        if (request.containsKey("environment")) {
            requireEnvironment(text(request, "environment"));
            instance.put("environment", request.get("environment"));
        }
        if (!vacant(instance) && request.containsKey("environmentConfig")) {
            var environment = environmentConfig(instance);
            environment.putAll(cleanEnvironment(map(request, "environmentConfig")));
            instance.put("environmentConfig", environment);
        }
        instance.put("revision", number(instance, "revision") + 1);
        return publicRecord(store.put("instances", id, instance));
    }

    private static void requireRevision(Map<String, Object> instance, Map<String, Object> request) {
        Object revision = request.get("instanceRevision");
        if (!(revision instanceof Integer || revision instanceof Long)
                || number(instance, "revision") != number(request, "instanceRevision"))
            throw conflict("实例配置已变化，请刷新并重新打开设置后再保存。");
    }

    public synchronized void removeInstance(String id, Map<String, Object> request) {
        var instance = store.get("instances", id);
        requireManagementMode(instance);
        if (isLocked(id)) throw conflict("该实例有执行中、待验收或待核查的任务，处理后才可删除。");
        if (vacant(instance) && bool(instance, "localBuiltin")) throw conflict("本机由运维中心自动纳管，无需删除。");
        requireRevision(instance, request);
        if (!text(instance, "name").equals(required(request, "confirmTargetName")))
            throw conflict("实例名称或配置已变化，请刷新并重新确认。");
        String reference = text(instance, "credentialRef");
        var replacement = new LinkedHashMap<String, Object>();
        if (bool(instance, "localBuiltin")) {
            copyHostFields(instance, replacement);
            long revision = number(instance, "revision") + 1;
            replacement.putAll(obj("id", id, "name", "本机", "environment", instance.get("environment"),
                    "createdAt", instance.get("createdAt"), "revision", revision, "status", NOT_INSTALLED,
                    "requiresLocalAdoption", true, "adoptionPath", text(instance, "path"),
                    "hostIdentity", text(instance, "hostIdentity")));
            replacement.put("connectionProfile", profile(replacement, revision));
        }
        store.removeInstance(id, reference, replacement);
        if (!reference.isBlank()) removeRetiredConnection(reference);
    }

    public Map<String, Object> precheck(Map<String, Object> request) throws Exception {
        return precheck(request, event -> {});
    }

    public Map<String, Object> precheck(
            Map<String, Object> request, Consumer<Map<String, Object>> progress) throws Exception {
        Map<String, Object> command = normalize(request);
        Map<String, Object> record;
        try {
            prepareCredentials(command, request);
            PrecheckChecks review = checks(command, progress);
            List<Map<String, Object>> checks = review.results;
            String id = id("precheck");
            record = obj(
                    "id", id, "command", command, "fingerprint", fingerprint(command),
                    "checks", checks, "passed", passed(checks),
                    "expiresAt", Instant.now().plusSeconds(600).toString(),
                    "sourceInstance", publicRecord(source(command)),
                    "targetInstance", publicRecord(target(command)),
                    "targetName", text(target(command), "name"), "targetId", text(target(command), "id"));
            if (!bool(record, "passed")) review.logBlocked(id, record);
            store.put("prechecks", id, record);
        } catch (Exception failure) {
            discardSubmissionCredential(text(command, "credentialRef"));
            throw failure;
        }
        return publicRecord(record);
    }

    private void prepareCredentials(Map<String, Object> command, Map<String, Object> request) {
        if (HostCommands.REMOTE_ONLY) {
            requireManagementMode(map(command, "config"));
            for (String id : operationIds(command)) requireManagementMode(store.get("instances", id));
        }
        Map<String, String> input = credentials(request.get("credentials"));
        if (!text(command, "vacantTargetId").isBlank()) {
            if (SSH_FIELDS.stream().anyMatch(key -> !input.getOrDefault(key, "").isBlank()))
                throw bad("该操作沿用实例连接，请在连接设置中维护 SSH。");
            SSH_FIELDS.forEach(input::remove);
            input.putAll(sshCredentials(secrets(vacantTarget(command))));
        }
        if (sameHostMigration(command)) {
            if (!input.isEmpty()) throw bad("同机迁移沿用源实例连接，请在实例管理中维护连接。");
            var saved = secrets(source(command));
            input.putAll(sshCredentials(saved));
        }
        if (sameHostMigration(command) || text(command, "targetId").isBlank()
                && Set.of("install", "restore").contains(text(command, "kind"))
                && "builtin".equals(text(target(command), "dbMode"))) {
            input.put("dbUser", "root");
            input.put("dbPassword", UUID.randomUUID().toString());
        }
        if (!input.isEmpty()) command.put("credentialRef", vault.put(input));
    }

    public Map<String, Object> checkAndSubmit(Map<String, Object> request,
            Consumer<Map<String, Object>> progress) throws Exception {
        return checkAndSubmit(request, progress, null);
    }

    private Map<String, Object> checkAndSubmit(Map<String, Object> request,
            Consumer<Map<String, Object>> progress, Map<String, Object> scheduledPlan) throws Exception {
        Map<String, Object> command = normalize(request);
        if (scheduledPlan != null) command.put("planId", scheduledPlan.get("id"));
        Map<String, Object> snapshot;
        String before;
        boolean reserving = false;
        try {
            synchronized (this) {
                requireCurrentPlan(scheduledPlan);
                requireTargetConfirmation(command, request);
                prepareCredentials(command, request);
                snapshot = new LinkedHashMap<>(command);
                before = fingerprint(snapshot);
            }
            PrecheckChecks review = checks(command, progress);
            List<Map<String, Object>> results = review.results;
            if (!passed(results)) {
                var blocked = obj("checks", results, "passed", false);
                review.logBlocked(id("precheck"), blocked);
                return publicRecord(blocked);
            }
            progress.accept(obj("type", "submitting"));
            synchronized (this) {
                requireCurrentPlan(scheduledPlan);
                if (!before.equals(fingerprint(snapshot)))
                    throw conflict("检查期间配置或环境已变化，请核对后重新确认。");
                reserving = true;
                Map<String, Object> task;
                try {
                    task = queueChecked(command, request, results, null);
                } catch (Exception failure) {
                    String reference = text(command, "credentialRef");
                    // A dispatch failure can occur after the task and its credentials have been committed.
                    if (!reference.isBlank()) reserving = store.list("tasks").stream()
                            .anyMatch(row -> reference.equals(text(map(row, "command"), "credentialRef")));
                    throw failure;
                }
                return publicRecord(obj("checks", results, "passed", true, "task", task));
            }
        } finally {
            String reference = text(command, "credentialRef");
            if (!reserving) discardSubmissionCredential(reference);
        }
    }

    private void discardSubmissionCredential(String reference) {
        if (reference.isBlank()) return;
        try { vault.delete(reference); }
        catch (IllegalStateException error) {
            platformLogs.publish(PlatformLogs.Level.WARN, "连接管理", "未能清理任务提交产生的临时凭据。", "");
        }
    }

    private Map<String, Object> submitAfterCheck(Map<String, Object> command) throws Exception {
        var result = checkAndSubmit(command, event -> {});
        if (!bool(result, "passed")) throw conflict(firstBlocked(maps(result.get("checks"))));
        return map(result, "task");
    }

    public Map<String, Object> submit(Map<String, Object> request) throws Exception {
        String precheckId = required(request, "precheckId");
        Map<String, Object> stored;
        synchronized (this) {
            stored = requirePrecheck(precheckId);
        }
        if (expired(stored) || !bool(stored, "passed")) throw conflict("预检查未通过或已过期，请重新检查。");
        Map<String, Object> command = new LinkedHashMap<>(map(stored, "command"));
        Map<String, Object> candidate = normalize(request);
        if (command.containsKey("credentialRef"))
            candidate.put("credentialRef", command.get("credentialRef"));
        if (command.containsKey("targetHostIdentity"))
            candidate.put("targetHostIdentity", command.get("targetHostIdentity"));
        if (command.containsKey("targetMachineIdentity"))
            candidate.put("targetMachineIdentity", command.get("targetMachineIdentity"));
        if (command.containsKey("vendorRollbackPackageId"))
            candidate.put("vendorRollbackPackageId", command.get("vendorRollbackPackageId"));
        if (command.containsKey("runtimeBootstrap"))
            candidate.put("runtimeBootstrap", command.get("runtimeBootstrap"));
        if (!fingerprint(candidate).equals(text(stored, "fingerprint")))
            throw conflict("操作配置或环境已变化，请重新预检查并确认目标。");
        Map<String, String> provided = credentials(request.get("credentials"));
        if (sameHostMigration(command) && !provided.isEmpty())
            throw bad("同机迁移沿用源实例连接，请在实例管理中维护连接。");
        Map<String, String> checkedCredentials = secrets(command);
        for (var entry : provided.entrySet())
            if (!entry.getValue().isBlank()
                    && !Objects.equals(entry.getValue(), checkedCredentials.get(entry.getKey())))
                throw conflict("认证信息已变化，请重新预检查。");
        List<Map<String, Object>> checks =
                checks(command); // A token never substitutes a fresh server-side check.
        if (!passed(checks)) throw conflict(firstBlocked(checks));
        synchronized (this) {
            if (expired(requirePrecheck(precheckId))) throw conflict("预检查已过期，请重新检查。");
            if (!fingerprint(command).equals(text(stored, "fingerprint")))
                throw conflict("环境已变化，请重新检查。");
            return publicRecord(queueChecked(command, request, checks, precheckId));
        }
    }

    private Map<String, Object> requirePrecheck(String id) {
        return store.find("prechecks", id).orElseThrow(() -> conflict(
                "预检查记录已失效或已用于提交。请先在任务中心核对，再重新检查。"));
    }

    private void requireTargetConfirmation(Map<String, Object> command, Map<String, Object> request) {
        if (command.containsKey("installAccess") && command.containsKey("vacantTargetId")
                && number(command, "instanceRevision") != number(vacantTarget(command), "revision"))
            throw conflict("安装目标已变化，请重新核对环境标识和安装后的访问方式。");
        if (Set.of("migrate", "restore", "install", "upgrade", "plugin", "automation").contains(text(command, "kind"))) {
            var confirmedTarget = target(command);
            if (command.containsKey("migrationAccess")) {
                if (number(command, "sourceRevision") != number(source(command), "revision")
                        || command.containsKey("targetId") && number(command, "instanceRevision") != number(confirmedTarget, "revision"))
                    throw conflict("迁移源或目标已变化，请重新核对实例和验收后的访问方式。");
                if ("open".equals(text(command, "migrationAccess")) && (rehearsalTarget(confirmedTarget)
                        || "rehearsal".equals(text(command, "restorePurpose")) || "rehearsal".equals(text(command, "purpose"))))
                    throw conflict("演练目标必须保持隔离，请重新选择验收后的访问方式。");
            }
            String name = text(confirmedTarget, "name");
            if (name.isBlank() || !name.equals(text(request, "confirmTargetName")))
                throw bad("请输入完整目标实例名称以确认本次操作。");
        }
    }

    private Map<String, Object> queueChecked(Map<String, Object> command, Map<String, Object> request,
            List<Map<String, Object>> checks, String precheckId) throws Exception {
        requireTargetConfirmation(command, request);
        Map<String, Object> target = target(command);
        String kind = text(command, "kind");
        for (String instanceId : operationIds(command)) requireUnlocked(instanceId);
        if (Set.of("install", "restore").contains(kind) && text(command, "targetId").isBlank())
            for (Map<String, Object> existing : instanceInventory().instances())
                if (!text(existing, "id").equals(text(command, "vacantTargetId"))
                        && (samePhysicalHost(existing, target) || sharesDatabase(existing, target))
                        && !(kind.equals("install") && canRetryInstall(existing, target)))
                    throw conflict("目标服务器或元数据库已被已接入环境使用，请选择空服务器与独立数据库。");
        if (kind.equals("migrate") && text(command, "targetId").isBlank() && !sameHostMigration(command)) {
            ExecutionService.Inspection found = execution.inspect(target, secrets(command));
            Map<String, Object> manual = new LinkedHashMap<>(found.instance());
            manual.putAll(
                    obj("name", target.get("name"), "environment", target.get("environment")));
            requireEnvironment(text(manual, "environment"));
            rejectDuplicate(manual, null);
            String targetId = id("instance");
            manual.put("id", targetId);
            connectionSummary(manual, found.credentials());
            manual.put("revision", 1);
            manual.put("createdAt", now());
            manual.put("connectionProfile", profile(manual, 1));
            manual.put("environmentConfig", environmentConfig(manual));
            command.put("targetId", targetId);
            String reference = vault.put(found.credentials());
            manual.put("credentialRef", reference);
            try {
                return queue(command, checks, manual, precheckId);
            } catch (RuntimeException failure) {
                // After commit, the registered target owns the credential, including on dispatch failure.
                if (store.find("instances", targetId).isEmpty()) discardSubmissionCredential(reference);
                throw failure;
            }
        }
        return queue(command, checks, null, precheckId);
    }

    private Map<String, Object> queue(
            Map<String, Object> command, List<Map<String, Object>> checks) {
        return queue(command, checks, null, null);
    }

    private Map<String, Object> queue(Map<String, Object> command, List<Map<String, Object>> checks,
            Map<String, Object> discoveredTarget, String precheckId) {
        String kind = text(command, "kind"), id = id("task");
        Map<String, Object> source = source(command), target = discoveredTarget != null ? discoveredTarget : target(command);
        Map<String, Object> registration = vacantTarget(command);
        Map<String, Object> pending = discoveredTarget;
        if ((Set.of("install", "restore").contains(kind) || sameHostMigration(command)) && text(command, "targetId").isBlank()) {
            Map<String, Object> requestedTarget = target;
            String retryId = !registration.isEmpty() ? text(registration, "id") : kind.equals("install")
                    ? store.list("instances").stream().filter(instance -> canRetryInstall(instance, requestedTarget))
                            .map(instance -> text(instance, "id")).findFirst().orElse("")
                    : "";
            target = new LinkedHashMap<>(target);
            target.put("id", retryId.isBlank() ? id("instance") : retryId);
            command.put("newTargetId", target.get("id"));
            if (!registration.isEmpty()) {
                command.put("registeredHostSnapshot", registration);
                command.put("deploymentId", id);
                target.put("deploymentId", id);
            }
            if (sameHostMigration(command)) {
                command.put("sameHostTargetProject", "deops-v3-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
                target.put("composeProject", command.get("sameHostTargetProject"));
            }
            pending = new LinkedHashMap<>(target);
            pending.put("status", kind.equals("install") || sameHostMigration(command) ? "待安装" : "恢复准备中");
            pending.put("revision", number(registration, "revision") + 1);
            pending.put("credentialRef", command.get("credentialRef"));
            pending.put("createdAt", registration.getOrDefault("createdAt", now()));
        }
        String targetId = text(target, "id"),
                instanceId = source.isEmpty() ? targetId : text(source, "id");
        Map<String, Object> task =
                obj(
                        "id",
                        id,
                        "kind",
                        kind,
                        "sameHostMigration",
                        sameHostMigration(command),
                        "state",
                        "queued",
                        "status",
                        "排队中",
                        "progress",
                        0,
                        "createdAt",
                        now(),
                        "date",
                        now(),
                        "command",
                        command,
                        "precheck",
                        checks,
                        "instanceId",
                        instanceId,
                        "targetId",
                        targetId,
                        "instanceName",
                        source.isEmpty() ? text(target, "name") : text(source, "name"),
                        "targetName",
                        text(target, "name"),
                        "host",
                        text(target, "host"),
                        "instanceSnapshot",
                        source,
                        "targetInstanceSnapshot",
                        target,
                        "dataChanged",
                        false,
                        "logs",
                        new ArrayList<>(),
                        "scope",
                        text(command, "scope"),
                        "version",
                        text(target, "version"),
                        "accessMode",
                        "isolated",
                        "automation",
                        pausedAutomation());
        String purpose = text(command, "restorePurpose");
        if (purpose.isBlank()) purpose = text(command, "purpose");
        if (rehearsalTarget(target)) purpose = "rehearsal";
        task.put("restorePurpose", purpose);
        if (command.containsKey("migrationAccess")) {
            String mode = text(command, "migrationAccess");
            if ("open".equals(mode) && "rehearsal".equals(purpose)) throw conflict("演练环境必须保持隔离。");
            task.put("migrationAccess", mode);
        }
        if (command.containsKey("installAccess")) {
            String mode = text(command, "installAccess");
            if ("open".equals(mode) && "rehearsal".equals(purpose)) throw conflict("演练环境必须保持隔离。");
            task.put("installAccess", mode);
            task.put("acceptance", obj("releaseMode", mode, "automation", pausedAutomation()));
        }
        if (kind.equals("release")) {
            task.put("acceptanceTaskId", command.get("acceptanceTaskId"));
            task.put("acceptance", obj("releaseMode", "open", "automation", pausedAutomation()));
        }
        task.put("stages", plannedStages(task));
        task.put(
                "title",
                label(kind)
                        + " · "
                        + (kind.equals("migrate") ? text(source, "name") : text(target, "name")));
        if (!text(command, "packageId").isBlank())
            task.put(
                    "packageSnapshot",
                    store.get(
                            kind.equals("plugin") ? "plugins" : "packages",
                            text(command, "packageId")));
        if (!text(command, "vendorRollbackPackageId").isBlank())
            task.put("rollbackPackageId", command.get("vendorRollbackPackageId"));
        if (!text(command, "backupId").isBlank()) {
            Map<String, Object> backup = store.get("backups", text(command, "backupId"));
            task.put("backupId", backup.get("id"));
            task.put(
                    "backupSource",
                    obj(
                            "id",
                            backup.get("id"),
                            "name",
                            backup.get("name"),
                            "instanceName",
                            backup.get("instanceName"),
                            "version",
                            backup.get("version")));
        }
        store.saveInstancesAndTask(pending == null ? List.of() : List.of(pending), task, precheckId);
        try {
            executor.submit(() -> execute(id));
        } catch (RejectedExecutionException busy) {
            task.put("state", "failed");
            task.put("targetUnchanged", true);
            task.put("status", "失败");
            task.put("error", "任务队列已满或服务正在停止，未执行环境变更。");
            task.put("endedAt", now());
            if (registration.isEmpty()) {
                if (!store.discardPendingMigrationTarget(task)) store.put("tasks", id, task);
            }
            else store.saveInstanceAndTask(registration, task);
            throw conflict("任务队列已满，请稍后重新预检查。");
        }
        return task;
    }

    private void execute(String taskId) {
        Map<String, Object> task = store.get("tasks", taskId), command = map(task, "command");
        String kind = text(task, "kind");
        Consumer<String> log = line -> appendLog(taskId, line);
        List<String> sourceRunningBeforeMigration = null;
        List<String> targetRunningBeforeMigration = null;
        BackupPause backupPause = null;
        boolean backupServiceChange = false;
        try {
            updateTask(taskId, obj("state", "running", "status", "执行中", "startedAt", now()));
            Map<String, Object> source = source(command), target = target(command);
            Map<String, String> sourceCredentials = secrets(source),
                    targetCredentials = targetCredentials(command, target);
            if (kind.equals("release")) {
                executeAcceptance(taskId, target);
            } else if (kind.equals("migrate")) {
                boolean sameHost = sameHostMigration(command);
                if (command.containsKey("migrationAccess")) target.put("isolateWithoutPorts", true);
                if (sameHost) {
                    stage(taskId, "复核同机部署与源端身份", 3, () -> {
                        var actual = execution.inspect(source, sourceCredentials);
                        execution.validateMigrationIdentity(source, actual);
                        execution.requireBackupScope(actual.instance(), "整体备份");
                        execution.checkEnterpriseProtection(actual.instance(), actual.credentials());
                        execution.validateDatabaseAutomation(source, sourceCredentials);
                        execution.validateMigrationPlugins(source, sourceCredentials, target);
                        execution.validateMigrationExcelTables(source, sourceCredentials);
                        var mediaRecord = store.get("packages", required(command, "packageId"));
                        var verified = media.verifiedPackage(mediaRecord);
                        validateSameHostMigration(source, target, verified, command);
                        var observed = new ArrayList<Map<String, Object>>();
                        execution.precheckTarget(target, targetCredentials, verified, title -> {}, observed::add);
                        if (!passed(observed)) throw conflict(firstBlocked(observed));
                        if (!text(source, "hostIdentity").equals(text(target, "hostIdentity"))
                                || bool(target, "runtimeBootstrap"))
                            throw conflict("目标 Docker 主机身份已变化，请重新预检查。");
                    });
                    sourceRunningBeforeMigration = execution.runningMigrationServices(source, sourceCredentials);
                    stage(taskId, "停止 V2 应用与配套服务", 6, "V2 仅保留内置 MySQL 运行。", () -> {
                        execution.service(source, sourceCredentials, false, false, log);
                        execution.validateMigrationIdentity(source, execution.inspect(source, sourceCredentials));
                        setInstance(source, obj("status", "已停止", "automation", pausedAutomation()));
                    });
                    stage(taskId, "创建并校验源端保护备份", 12,
                            () -> createMigrationProtection(taskId, source, sourceCredentials, true, log));
                    stage(taskId, "在同一主机准备独立 V3", 22, () -> {
                        execution.install(store.get("packages", required(command, "packageId")), target,
                                targetCredentials, false, log, new ExecutionService.InstallProgress() {
                                    @Override public void directoryClaimed() {
                                        updateTask(taskId, obj("deploymentStarted", true));
                                    }
                                    @Override public void detail(String message) {
                                        updateCurrentStage(taskId, message, false);
                                        log.accept(message);
                                    }
                                    @Override public void start(String title, int milestone) { detail(title); }
                                    @Override public void complete(String result) { detail(result); }
                                });
                        rememberNewDeployment(taskId, target, targetCredentials);
                        var found = execution.inspect(target, targetCredentials);
                        String portError = migrationPortError(command, target, found.instance());
                        if (!portError.isBlank()) throw conflict(portError);
                        target.putAll(cleanConfig(found.instance()));
                        targetCredentials.putAll(found.credentials());
                        target.put("credentialRef", vault.put(found.credentials()));
                        connectionSummary(target, found.credentials());
                        target.put("connectionProfile", profile(target, number(target, "revision")));
                        target.put("environmentConfig", environmentConfig(target));
                        setInstance(target, target);
                        updateTask(taskId, obj("targetInstanceSnapshot", target));
                        log.accept("隔离启动 V3，初始化全新元数据库与企业版权限表。");
                        execution.service(target, targetCredentials, true, true, line -> {
                            updateCurrentStage(taskId, line, false);
                            log.accept(line);
                        });
                    });
                }
                stage(
                        taskId,
                        MIGRATION_ENDPOINT_RECHECK,
                        sameHost ? 32 : 5,
                        () -> {
                            execution.validateMigration(source, target);
                            execution.validateMigrationEndpoints(source, sourceCredentials, target, targetCredentials);
                            if (!sameHost) execution.checkEnterpriseProtection(source, sourceCredentials);
                            execution.checkEnterpriseProtection(target, targetCredentials);
                            if (!sameHost) execution.validateMigrationExcelTables(source, sourceCredentials);
                            execution.validateMigrationSchemas(source, sourceCredentials, target, targetCredentials);
                        });
                beginStage(taskId, sameHost ? "停止 V3 应用，保留两端 MySQL" : "暂停自动任务并停止两端应用",
                        sameHost ? 38 : 15);
                if (sameHost) {
                    execution.verifyServicesStopped(source, sourceCredentials);
                } else {
                    var previouslyRunningSource = execution.runningMigrationServices(source, sourceCredentials);
                    var previouslyRunningTarget = execution.runningMigrationServices(target, targetCredentials);
                    sourceRunningBeforeMigration = previouslyRunningSource;
                    execution.service(source, sourceCredentials, false, false, log);
                    setInstance(source, obj("status", "已停止", "automation", pausedAutomation()));
                    targetRunningBeforeMigration = previouslyRunningTarget;
                }
                execution.service(target, targetCredentials, false, false, log);
                setInstance(target, obj("status", "已停止", "automation", pausedAutomation()));
                updateCurrentStage(taskId, "", true);
                if (!sameHost) stage(taskId, "创建并校验源端保护备份", 28,
                        () -> createMigrationProtection(taskId, source, sourceCredentials, true, log));
                stage(
                        taskId,
                        "创建并校验目标保护备份",
                        43,
                        () -> createMigrationProtection(taskId, target, targetCredentials, false, log));
                beginStage(taskId, "复核两端保护备份", 52);
                verifyMigrationProtection(taskId, source, target);
                execution.migrate(source, sourceCredentials, target, targetCredentials,
                        bool(command, "copySyncTaskLogs"), log, phase -> {
                            updateCurrentStage(taskId, "", true);
                            beginStage(taskId, phase.title(), phase.milestone());
                        }, () -> updateTask(taskId, obj("dataChanged", true)));
                updateCurrentStage(taskId, "", true);
                stage(
                        taskId,
                        "隔离启动目标环境",
                        90,
                        () -> execution.service(target, targetCredentials, true, true, log));
                updateTask(taskId, obj("migrationExcelRuntimeCheck", true));
                registerAndVerifyTarget(taskId, target, command);
            } else if (kind.equals("backup")) {
                String scope = text(command, "scope");
                beginStage(taskId, BACKUP_RECHECK, 5);
                var inspection = execution.inspectBackupSource(source, sourceCredentials, scope);
                var observed = inspection.instance();
                execution.validateBackupIdentity(source, inspection, scope);
                execution.requireBackupScope(observed, scope);
                preserveIsolatedStatus(observed);
                boolean pause = !"online".equals(text(command, "consistent"));
                boolean vendor = ComposeManager.isVendorEnterprise(observed);
                boolean protect = pause && vendor && "整体备份".equals(scope);
                if (protect) execution.checkEnterpriseProtection(observed, inspection.credentials());
                List<String> services = pause && vendor
                        ? execution.runningMigrationServices(observed, sourceCredentials) : List.of();
                String originalStatus = text(observed, "status");
                boolean appRunning = !"已停止".equals(originalStatus);
                if (pause && vendor && services.contains(text(observed, "applicationService")) != appRunning)
                    throw conflict("核对备份范围期间应用启停状态发生变化，请等待服务稳定后重试。");
                boolean running = vendor ? !services.isEmpty() : appRunning;
                updateCurrentStage(taskId, services.isEmpty() ? "" : "备份后将恢复：" + String.join("、", services), true);
                if (pause && running) {
                    backupServiceChange = true;
                    // A partial Compose stop also needs recovery, limited to the observed services.
                    var previous = new BackupPause(originalStatus, services);
                    if (vendor) backupPause = previous;
                    stage(
                            taskId,
                            "暂停应用写入",
                            10,
                            () -> {
                                execution.service(source, sourceCredentials, false, false, log);
                                setInstance(source, obj("status", "已停止"));
                            });
                    backupPause = previous;
                } else {
                    skipStage(taskId, "暂停应用写入", "应用已停止或本次使用在线方式。");
                    skipStage(taskId, "恢复备份前应用状态", "本次未停止应用。");
                }
                stage(
                        taskId,
                        backupStage(scope),
                        30,
                        "备份已校验并保存到备份库。",
                        () -> {
                            var mode = protect ? BackupService.Mode.PROTECTION
                                    : pause ? BackupService.Mode.PAUSED : BackupService.Mode.ONLINE;
                            var raw = execution.backup(source, sourceCredentials, scope, bool(command, "includeImages"), mode, log);
                            var backup = saveBackup(raw, source, "手动备份", taskId);
                            backup.put(
                                    "name",
                                    text(command, "name").isBlank()
                                            ? text(source, "name") + " · " + scope
                                            : text(command, "name"));
                            store.put("backups", text(backup, "id"), backup);
                            updateTask(taskId, obj("backupId", backup.get("id")));
                        });
                if (backupPause != null) {
                    var previous = backupPause;
                    backupPause = null; // A failed restart must not be issued a second time.
                    resumeAfterBackup(taskId, source, sourceCredentials, previous, log);
                    backupServiceChange = false;
                }
                succeed(taskId);
                try {
                    pruneRetention(command);
                } catch (Exception cleanupError) {
                    appendLog(taskId, "新备份已完成，旧副本清理未全部完成。");
                }
            } else if (kind.equals("restore")) {
                target.put("restorePurpose", text(task, "restorePurpose"));
                Map<String, Object> backup = store.get("backups", text(command, "backupId"));
                boolean protectionRecovery = !text(command, "protectionTaskId").isBlank();
                stage(taskId, RESTORE_TARGET_RECHECK, 5, () -> {
                    if (!text(command, "vacantTargetId").isBlank())
                        verifyRegisteredDeployment(command, target, targetCredentials,
                                store.get("packages", required(command, "packageId")));
                    else if (bool(target, "freshRestoreTarget") && ComposeManager.isVendorEnterprise(target))
                        verifyRegisteredHost(target, targetCredentials);
                    if (bool(target, "freshRestoreTarget") && !"整体备份".equals(text(backup, "scope")))
                        throw bad("目标服务器未安装 DataEase，请选择整体备份重建。");
                    if (protectionRecovery) {
                        requireProtectionRestore(command, backup, target, taskId);
                        execution.verifyBackup(backup);
                        ExecutionService.Inspection actual = execution.inspectRecoveryTarget(target, targetCredentials);
                        target.putAll(actual.instance());
                        target.put("protectionRecovery", true);
                        targetCredentials.putAll(actual.credentials());
                        validateVendorProtectionRollback(command, backup, target, targetCredentials);
                    } else if (!text(command, "targetId").isBlank()) {
                        var actual = execution.inspect(target, targetCredentials);
                        execution.validateRestoreTarget(target, actual);
                        target.putAll(actual.instance());
                        targetCredentials.putAll(actual.credentials());
                    }
                    execution.validateRestore(backup, target, targetCredentials);
                });
                var recoveryStages = new ArrayList<String>();
                if (protectionRecovery && Boolean.FALSE.equals(target.get("metadataDatabasePresent")))
                    recoveryStages.add("重建缺失的元数据库");
                if (protectionRecovery && !text(backup, "version").equals(text(target, "version")))
                    recoveryStages.add("回退应用至保护备份版本");
                if (!recoveryStages.isEmpty()) {
                    var stages = new ArrayList<>(maps(store.get("tasks", taskId).get("stages")));
                    int beforeRestore = 0;
                    while (beforeRestore < stages.size()
                            && !"还原所选备份内容".equals(text(stages.get(beforeRestore), "title"))) beforeRestore++;
                    stages.addAll(beforeRestore, pendingStages(recoveryStages));
                    updateTask(taskId, obj("stages", stages));
                }
                if (text(command, "targetId").isBlank()) {
                    target.put("operationPurpose", "restore");
                    updateTask(taskId, obj("deploymentStarted", true));
                    execution.install(store.get("packages", text(command, "packageId")), target,
                            targetCredentials, false, log, installProgress(taskId, 5, 40));
                    rememberNewDeployment(taskId, target, targetCredentials);
                } else if (protectionRecovery) {
                    stage(taskId, "保护现有目标并停止应用", 15, () -> {
                        execution.service(target, targetCredentials, false, false, log);
                        setInstance(target, obj("status", "已停止"));
                        // A damaged target must remain stopped. Keep its original verified backup.
                        requireProtectionRestore(command, backup, target, taskId);
                        execution.verifyBackup(backup);
                        updateTask(taskId, obj("targetBackupId", backup.get("id"),
                                "inheritedProtectionTaskId", command.get("protectionTaskId")));
                        Map<String, Object> resources = saveBackup(
                                execution.backupRecoveryResources(target, targetCredentials, log),
                                target, "保护恢复前资源副本", taskId);
                        updateTask(taskId, obj("targetResourceBackupId", resources.get("id")));
                        log.accept("已保存目标现有资源副本，数据库与网关将使用原任务的整体保护备份。");
                    });
                } else {
                    protectBeforeChange(taskId, target, targetCredentials, "保护现有目标并停止应用", 15, "还原前保护备份", log);
                }
                if (protectionRecovery && Boolean.FALSE.equals(target.get("metadataDatabasePresent")))
                    stage(taskId, "重建缺失的元数据库", 30, () -> {
                        // Identity, original backup and resource bounds have been checked before
                        // this first database write. Recheck at the destructive boundary.
                        requireProtectionRestore(command, backup, target, taskId);
                        updateTask(taskId, obj("dataChanged", true));
                        execution.createMissingProtectionDatabase(target, targetCredentials, backup);
                    });
                if (!text(command, "protectionTaskId").isBlank()
                        && !text(backup, "version").equals(text(target, "version"))) {
                    requireProtectionRestore(command, backup, target, taskId);
                    stage(
                            taskId,
                            "回退应用至保护备份版本",
                            35,
                            () -> {
                                updateTask(taskId, obj("dataChanged", true));
                                execution.rollbackApplication(
                                        store.get("packages", required(command, "packageId")),
                                        backup,
                                        target,
                                        targetCredentials,
                                        log);
                            });
                }
                stage(
                        taskId,
                        "还原所选备份内容",
                        45,
                        () -> {
                            if (restoreReplacesAdmin(text(backup, "scope"), target))
                                updateTask(taskId, obj("restoredAdminCredentialRefs", backupAdminReferences(backup, newestTasks(), true)));
                            updateTask(taskId, obj("dataChanged", true));
                            execution.restore(backup, target, targetCredentials, log);
                        });
                stage(
                        taskId,
                        "隔离启动恢复目标",
                        90,
                        () -> execution.service(target, targetCredentials, true, true, log));
                registerAndVerifyTarget(taskId, target, command);
            } else if (kind.equals("install") || kind.equals("upgrade")) {
                Map<String, Object> installationMedia = store.get("packages", text(command, "packageId"));
                if (!text(command, "vacantTargetId").isBlank())
                    stage(taskId, "复核已登记服务器", 2,
                            () -> verifyRegisteredDeployment(command, target, targetCredentials, installationMedia));
                if ("install".equals(kind) && DataEaseOfflinePackage.ADAPTER.equals(installationMedia.get("adapter"))) {
                    String password = newDataEaseAdminPassword();
                    String reference = vault.put(Map.of("password", password));
                    target.put("initialAdminCredentialRef", reference);
                    setInstance(target, obj("initialAdminCredentialRef", reference));
                    targetCredentials.put("initialAdminPassword", password);
                }
                if (kind.equals("upgrade")) {
                    if (!text(command, "vendorRollbackPackageId").isBlank()
                            && DataEaseOfflinePackage.supportsV2ComponentUpgrade(
                                    store.get("packages", required(command, "vendorRollbackPackageId")), installationMedia))
                        updateTask(taskId, obj("v2ComponentUpgrade", true));
                    beginStage(taskId, UPGRADE_TARGET_RECHECK, 2);
                    var actual = execution.inspect(source, sourceCredentials);
                    execution.validateRestoreTarget(source, actual);
                    updateCurrentStage(taskId, "已核对实际实例和元数据库身份。", true);
                    if (ComposeManager.isVendorEnterprise(source)) {
                        beginStage(taskId, UPGRADE_PLUGINS_RECHECK, 3);
                        String pluginCheck = execution.validateVendorUpgradePlugins(
                                actual.instance(), actual.credentials(), text(installationMedia, "version"));
                        updateCurrentStage(taskId, pluginCheck, true);
                        stage(taskId, UPGRADE_ROLLBACK_RECHECK, 4, "已复核原厂部署和回退离线包。", () ->
                            execution.validateVendorRelease(store.get("packages", required(command, "vendorRollbackPackageId")),
                                    installationMedia, actual.instance(), actual.credentials(), false));
                    }
                    stage(taskId, UPGRADE_SPACE_RECHECK, 5, () -> {
                        String capacity = execution.validateUpgradeSpace(installationMedia, actual.instance(), actual.credentials());
                        updateCurrentStage(taskId, capacity, false);
                        log.accept(capacity);
                    });
                    protectBeforeChange(taskId, source, sourceCredentials, "停服并建立升级保护备份", 10, "升级保护备份", log);
                }
                updateTask(taskId, obj("dataChanged", true));
                execution.install(installationMedia,
                        target, targetCredentials, kind.equals("upgrade"), log, installProgress(taskId));
                if (kind.equals("install")) rememberNewDeployment(taskId, target, targetCredentials);
                stage(
                        taskId,
                        "隔离启动并核对环境",
                        90,
                        "应用已在隔离环境启动并通过运行核验。",
                        () -> execution.service(target, targetCredentials, true, true, line -> {
                            updateCurrentStage(taskId, line, false);
                            log.accept(line);
                        }));
                if (targetCredentials.containsKey("initialAdminPassword")) {
                    stage(taskId, "初始化并核验 DataEase 管理员", 91, "已通过 DataEase 接口核实安装时生成的密码。",
                            () -> execution.initializeAdmin(target, targetCredentials, targetCredentials.get("initialAdminPassword")));
                    target.put("hasInitialAdmin", true);
                    setInstance(target, obj("hasInitialAdmin", true));
                }
                registerAndVerifyTarget(taskId, target, command);
            } else if (kind.equals("plugin")) {
                stage(taskId, PLUGIN_TARGET_RECHECK, 5,
                        () -> execution.validateRestoreTarget(source, execution.inspect(source, sourceCredentials)));
                protectBeforeChange(taskId, source, sourceCredentials, "停服并建立插件安装保护备份", 10, "插件安装保护备份", log);
                stage(
                        taskId,
                        "隔离启动并暂停自动任务",
                        35,
                        () -> execution.service(target, targetCredentials, true, true, log));
                stage(
                        taskId,
                        "调用DataEase安装接口并核验登记",
                        60,
                        () -> {
                            Map<String, Object> result =
                                    execution.installPlugin(
                                            store.get("plugins", text(command, "packageId")),
                                            target,
                                            targetCredentials,
                                            secrets(command),
                                            text(map(command, "config"), "apiPrefix"),
                                            () -> updateTask(taskId, obj("dataChanged", true)),
                                            log);
                            updateTask(taskId, obj("pluginResult", result));
                        });
                registerAndVerifyTarget(taskId, target, command);
            } else if (kind.equals("check")) {
                stage(
                        taskId,
                        "检查应用、数据库与资源",
                        20,
                        () -> {
                            List<Map<String, Object>> results =
                                    normalizedChecks(execution.health(source, sourceCredentials, taskChecks(taskId)));
                            Map<String, Object> report =
                                    obj(
                                            "instanceId",
                                            source.get("id"),
                                            "checkedAt",
                                            now(),
                                            "checks",
                                            results);
                            preserveIsolatedStatus(source);
                            setInstance(
                                    source,
                                    obj(
                                            "healthReport",
                                            report,
                                            "status",
                                            source.get("status"),
                                            "lastCheck",
                                            report.get("checkedAt"),
                                            "health",
                                            !results.isEmpty() && passed(results) ? "正常" : "关注"));
                            updateTask(taskId, obj("report", report, "currentCheck", "", "liveChecks", List.of()));
                        });
                succeed(taskId);
            } else if (kind.equals("automation")) {
                stage(taskId, AUTOMATION_RECHECK, 10, () -> {
                    requireAutomationAccepted(source);
                    ExecutionService.Inspection actual = execution.inspect(source, sourceCredentials);
                    if (!versionMatches(source, actual.instance())) throw conflict("实际环境身份已变化，未恢复自动任务。");
                    requireAutomationSnapshot(command, execution.automation(source, sourceCredentials));
                });
                stage(taskId, "更新授权清单并回读实际调度状态", 50, () -> {
                    updateTask(taskId, obj("automationChangeStarted", true));
                    var selected = strings(command.get("selectedJobs"));
                    Map<String, Object> result = execution.restoreAutomation(source, sourceCredentials,
                            text(command, "automationSnapshot"), selected);
                    Map<String, Object> flags = new LinkedHashMap<>(pausedAutomation());
                    for (var row : maps(result.get("jobs")))
                        if (bool(row, "enabled") && flags.containsKey(text(row, "category"))) flags.put(text(row, "category"), true);
                    setInstance(source, obj("automation", flags, "automationCheckedAt", now()));
                    updateTask(taskId, obj("automationResult", result));
                    if (selected.isEmpty()) {
                        int running = result.get("runningJobs") instanceof Number count ? count.intValue() : 0;
                        log.accept(running == 0 ? "已回读确认：自动调度已暂停。"
                                : "已回读确认：后续自动调度已暂停，仍有 " + running + " 个已开始的任务在执行。");
                    } else {
                        log.accept("已回读确认：仅所选任务获准运行。应用重启后授权失效，需重新核验。");
                    }
                });
                succeed(taskId);
            } else if (kind.equals("uninstall")) {
                var retained = new LinkedHashMap<String, Object>();
                var ssh = sshCredentials(targetCredentials);
                stage(taskId, "核对卸载目标与安装归属", 10, "服务器、安装目录及 Compose 项目归属已核对。",
                        () -> {
                            execution.validateUninstall(target, targetCredentials);
                            verifyRegisteredHost(target, ssh);
                            copyHostFields(target, retained);
                            if (!retained.containsKey("machineIdentity"))
                                retained.putAll(execution.inspectHost(target, ssh));
                            retained.putAll(obj("id", target.get("id"), "name", target.get("name"),
                                    "environment", target.get("environment"), "status", NOT_INSTALLED,
                                    "createdAt", target.getOrDefault("createdAt", now()),
                                    "revision", number(target, "revision") + 1,
                                    "credentialRef", vault.put(ssh)));
                            retained.put("connectionProfile", profile(retained, number(retained, "revision")));
                        });
                stage(taskId, "移除实例容器与闲置镜像，归档数据", 45, "实例数据已归档，Docker 与 Compose 仍可用。",
                        () -> {
                            if (!text(command, "dectlSourceId").isBlank()) {
                                var previous = store.get("instances", text(command, "dectlSourceId"));
                                execution.restoreDectlBeforeUninstall(previous, secrets(previous), target, targetCredentials, log);
                            }
                            updateTask(taskId, obj("dataChanged", true));
                            execution.uninstall(target, targetCredentials, log);
                        });
                synchronized (this) {
                    var finished = store.get("tasks", taskId);
                    finished.putAll(obj("state", "succeeded", "status", "成功", "progress", 100,
                            "endedAt", now(), "duration", duration(finished)));
                    String pendingId = text(command, "pendingInstallId");
                    Map<String, Object> pending = pendingId.isBlank() ? null : store.get("tasks", pendingId);
                    if (pending != null)
                        pending.putAll(obj("state", "failed", "status", "失败", "endedAt", now(),
                                "failureStage", "目标已卸载", "error", "目标实例已卸载，安装验收终止。"));
                    store.finishUninstall(retained, finished, pending);
                }
            } else if (kind.equals("service")) {
                boolean start = "start".equals(text(command, "action"));
                // A failed start can leave the last observed policy unknown. Never
                // count a plain container restart as a verified return to isolation.
                boolean isolate = Set.of("isolated", "unknown").contains(text(source, "accessMode"));
                stage(
                        taskId,
                        start ? "启动应用" : "停止应用",
                        20,
                        () -> {
                            Map<String, Object> runtime = source;
                            if (start) {
                                var observed = execution.inspectForService(source, sourceCredentials);
                                if (!versionMatches(source, observed.instance()))
                                    throw conflict("实际版本或安装目录已变化，请重新检查。");
                                runtime = new LinkedHashMap<>(source);
                                runtime.put("migrationDatabaseStopped", bool(observed.instance(), "migrationDatabaseStopped"));
                            }
                            if (start && "unknown".equals(text(source, "accessMode")))
                                log.accept("上次访问状态未确认，本次按隔离策略启动并重新核验。");
                            execution.service(runtime, sourceCredentials, start, isolate, log);
                        });
                var change = obj("status", !start ? "已停止" : isolate ? "隔离运行" : "运行中",
                        "automation", pausedAutomation(),
                        "migrationDatabaseStopped", !start && bool(source, "migrationDatabaseStopped"));
                if (start && isolate) change.put("accessMode", "isolated");
                setInstance(source, change);
                succeed(taskId);
            } else throw bad("该操作尚无经过验证的执行适配器，未执行任何变更。");
        } catch (Exception failure) {
            boolean interrupted = Thread.interrupted() || hasInterruptCause(failure);
            try {
                String sourceRecovery = "";
                var failedTask = store.get("tasks", taskId);
                boolean changed = bool(failedTask, "dataChanged");
                boolean upgradeRecovered = false;
                boolean uncertain = uncertainCompletion(failure);
                var stageDiagnostic = failure instanceof ComposeManager.InstallationFilesUnavailable missing
                        ? missing.diagnostic() : OperationDiagnostic.find(failure);
                String failureDetail = stageDiagnostic != null && stageDiagnostic.retainDetails()
                        ? stageDiagnostic.retainedMessage() : safeError(failure, command);
                if (!uncertain) {
                    markStageFailed(taskId, failureDetail);
                    updateTask(taskId, obj("failureStage", text(failedTask, "currentStage")));
                }
                if (backupPause != null && !uncertain && !interrupted) {
                    try {
                        var source = source(command);
                        resumeAfterBackup(taskId, source, secrets(source), backupPause, log);
                        backupServiceChange = false;
                        sourceRecovery = " 已恢复备份前的应用状态。";
                    } catch (Exception restartFailure) {
                        failure.addSuppressed(restartFailure);
                        interrupted |= hasInterruptCause(restartFailure);
                        String detail = safeError(restartFailure, command);
                        markStageFailed(taskId, detail);
                        sourceRecovery = " 应用恢复失败：" + detail;
                    }
                }
                if (changed && bool(failedTask, "v2ComponentUpgrade") && !uncertain) {
                    beginStage(taskId, "回退旧版应用、MySQL 和整体备份", 95);
                    try {
                        recoverV2ComponentUpgrade(failedTask, line -> appendLog(taskId, line));
                        updateCurrentStage(taskId, "已核验旧版环境，并保持隔离。", true);
                        upgradeRecovered = true;
                    } catch (Exception recoveryFailure) {
                        failure.addSuppressed(recoveryFailure);
                        interrupted |= hasInterruptCause(recoveryFailure);
                        markStageFailed(taskId, safeError(recoveryFailure, command));
                        appendLog(taskId, "自动回退未完成：" + safeError(recoveryFailure, command));
                    }
                }
                boolean targetRestored = false;
                if (sourceRunningBeforeMigration != null && !sourceRunningBeforeMigration.isEmpty()
                        && !uncertainCompletion(failure)) {
                    Map<String, Object> originalSource = source(command);
                    try {
                        // Keep the original failureStage for diagnosis while recovery is in progress.
                        beginStage(taskId, "恢复迁移前的 V2 服务", (int) number(failedTask, "progress"));
                        if (sameHostMigration(command)) {
                            var failedTarget = store.get("instances", text(store.get("tasks", taskId), "targetId"));
                            if (!text(failedTarget, "databaseIdentity").isBlank()) {
                                log.accept("先核对并停止同机 V3 应用和配套服务。");
                                execution.stopFailedMigrationTarget(failedTarget, secrets(failedTarget), log);
                            }
                        }
                        log.accept("按停服前的清单启动 V2 服务并核验运行状态。");
                        execution.restoreMigrationSource(originalSource, secrets(originalSource), sourceRunningBeforeMigration, log);
                        if (sourceRunningBeforeMigration.contains(text(originalSource, "applicationService")))
                            setInstance(originalSource, obj("status",
                                    "isolated".equals(text(originalSource, "accessMode")) ? "隔离运行" : "运行中",
                                    "automationCheckedAt", ""));
                        updateCurrentStage(taskId, "已恢复迁移前运行的 V2 服务。", true);
                        sourceRecovery = " 已恢复迁移前运行的 V2 服务。";
                    } catch (Exception recoveryFailure) {
                        failure.addSuppressed(recoveryFailure);
                        interrupted |= hasInterruptCause(recoveryFailure);
                        setInstance(originalSource, obj("status", "待检查"));
                        sourceRecovery = " 未能确认 V2 恢复，请检查源服务。";
                        markStageFailed(taskId, "未能确认 V2 服务恢复：" + safeError(recoveryFailure, command));
                    }
                }
                if (targetRunningBeforeMigration != null && !changed && !uncertainCompletion(failure)) {
                    Map<String, Object> originalTarget = map(task, "targetInstanceSnapshot");
                    try {
                        beginStage(taskId, "恢复迁移前的 V3 服务状态", (int) number(failedTask, "progress"));
                        recoverTargetServices(taskId, originalTarget, secrets(originalTarget), targetRunningBeforeMigration, log);
                        updateCurrentStage(taskId, "未写入目标数据，已核对 V3 服务状态。", true);
                        targetRestored = true;
                    } catch (Exception recoveryFailure) {
                        failure.addSuppressed(recoveryFailure);
                        interrupted |= hasInterruptCause(recoveryFailure);
                        markStageFailed(taskId, "未能确认 V3 恢复：" + safeError(recoveryFailure, command));
                    }
                }
                boolean needsReconciliation = MUTATIONS.contains(kind) && uncertainCompletion(failure)
                        && !readOnlyStage(store.get("tasks", taskId));
                var diagnostic = kind.equals("migrate") ? stageDiagnostic : null;
                String reference = "";
                if (diagnostic != null && platformLogs.publish(PlatformLogs.Level.ERROR, "版本迁移",
                        text(failedTask, "currentStage") + " · " + diagnostic.retainedMessage()
                                + (needsReconciliation ? " 远端执行状态待核查。" : ""), taskId))
                    reference = taskId;
                if (needsReconciliation) {
                    markReconciliationRequired(
                            taskId,
                            failure,
                            "execution_interrupted",
                            "执行超时、网络断开或中断，平台不能确认远端子进程或SQL已经结束。");
                    appendLog(taskId, "执行结束状态待确认，实例锁已保留；必须先完成管理员现场核查。");
                } else {
                    synchronized (this) {
                        Map<String, Object> latest = store.get("tasks", taskId);
                        latest.put("state", "failed");
                        latest.put("status", "失败");
                        if (kind.equals("migrate") && !sameHostMigration(command) && !changed && targetRunningBeforeMigration == null)
                            latest.put("targetUnchanged", true);
                        latest.put("endedAt", now());
                        if (text(latest, "failureStage").isBlank()) latest.put("failureStage", text(latest, "currentStage"));
                        latest.put("duration", duration(latest));
                        String reason = safeError(failure, command);
                        if (kind.equals("migrate")) {
                            if (diagnostic != null) latest.put("failureDiagnostic", diagnostic.view(reference));
                            else latest.put("failureReason", reason);
                            latest.put("migrationImpact", migrationImpact(latest, sourceRecovery, targetRestored));
                        }
                        if (kind.equals("backup") && sourceRecovery.isBlank()) {
                            sourceRecovery = text(latest, "backupId").isBlank()
                                    ? " 请核对备份阶段和源实例状态。"
                                    : " 备份已校验入库，请核对应用是否已恢复运行。";
                        }
                        latest.put(
                                "error",
                                reason
                                        + (upgradeRecovered ? " 已回退到升级前的版本和数据，实例处于隔离运行。"
                                                : kind.equals("migrate")
                                                ? " " + text(latest, "migrationImpact")
                                                : !text(latest, "serviceRecoveryError").isBlank()
                                                ? " 恢复目标服务失败：" + text(latest, "serviceRecoveryError")
                                                : bool(latest, "targetServiceRecovered") && !kind.equals("migrate")
                                                ? " 已恢复变更前的服务状态，未执行目标写入。"
                                                : kind.equals("install")
                                                ? " 请按任务日志核对本次新建的容器和目录。清理遗留部署后可对同一目标重新预检查。"
                                                : kind.equals("uninstall")
                                                ? " 请核对目标机容器和归档状态，实例登记已保留。"
                                                : kind.equals("automation")
                                                ? " 自动任务状态请以实时清单为准；执行结果未确认时请先现场核查。"
                                                : kind.equals("backup")
                                                ? sourceRecovery
                                                : kind.equals("check") || kind.equals("service")
                                                ? " 请核对失败阶段和实例状态。"
                                                : bool(latest, "deploymentStarted")
                                                ? " 请核对重建目标的部署及还原进度，原备份已保留。"
                                                : bool(latest, "dataChanged")
                                                ? " 目标可能已部分写入，请使用本任务目标保护备份恢复。若应用版本发生变化，请先核对并更新连接识别。"
                                                : " 已在目标写入前中止，请核对应用状态后重新预检查。"));
                        markStageFailed(latest, reason);
                        var registration = map(command, "registeredHostSnapshot");
                        if (sameHostMigration(command) && store.discardPendingMigrationTarget(latest)) {
                            appendLog(taskId, "未创建 V3 部署，已撤销临时登记。处理失败原因后可重新迁移。");
                        } else if (!registration.isEmpty() && !bool(latest, "dataChanged") && !bool(latest, "deploymentStarted")) {
                            store.saveInstanceAndTask(registration, latest);
                        } else {
                            var affected = MUTATIONS.contains(kind) && !kind.equals("automation") && !upgradeRecovered
                                    && (!kind.equals("backup") || backupServiceChange)
                                    && !unchangedFailedTarget(latest)
                                    ? store.find("instances", text(latest, "targetId")) : Optional.<Map<String, Object>>empty();
                            if (affected.isPresent()) {
                                var instance = affected.get();
                                instance.putAll(obj("status", "待检查", "health", "未检查", "accessMode", "unknown",
                                        "recoveryRequired", bool(instance, "recoveryRequired")
                                                || bool(latest, "dataChanged") || bool(latest, "deploymentStarted")));
                                store.saveInstanceAndTask(instance, latest);
                            } else store.put("tasks", taskId, latest);
                        }
                    }
                    appendLog(taskId, kind.equals("migrate")
                            ? "迁移中止。" + text(store.get("tasks", taskId), "migrationImpact")
                            : "操作失败：" + safeError(failure, command));
                }
                if (diagnostic == null) {
                    String detail = stageDiagnostic != null && stageDiagnostic.retainDetails()
                            ? stageDiagnostic.retainedMessage() : "详情可在任务中心查看。";
                    platformLogs.publish(PlatformLogs.Level.ERROR, "后台任务",
                            (needsReconciliation ? "运维任务执行结果待核查。" : "运维任务执行失败。") + detail, taskId);
                }
            } finally {
                if (kind.equals("plugin") && !text(command, "credentialRef").isBlank()) {
                    try { vault.delete(text(command, "credentialRef")); }
                    catch (IllegalStateException error) {
                        platformLogs.publish(PlatformLogs.Level.WARN, "连接管理", "未能清理插件安装产生的临时凭据。", taskId);
                    }
                }
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private void protectBeforeChange(String taskId, Map<String, Object> instance, Map<String, String> credentials,
            String title, int progress, String backupName, Consumer<String> log) throws Exception {
        beginStage(taskId, SERVICE_SNAPSHOT, progress - 1);
        var running = execution.runningMigrationServices(instance, credentials);
        updateCurrentStage(taskId, running.isEmpty() ? "应用及配套服务均已停止。"
                : "当前运行的服务：" + String.join("、", running), true);
        stage(taskId, title, progress, () -> {
            execution.service(instance, credentials, false, false, log);
            try {
                setInstance(instance, obj("status", "已停止"));
                var backup = saveBackup(execution.protectionBackup(instance, credentials, log), instance, backupName, taskId);
                updateTask(taskId, obj("targetBackupId", backup.get("id")));
            } catch (Exception failure) {
                if (uncertainCompletion(failure) || Thread.currentThread().isInterrupted() || recoveryRequired(instance))
                    throw failure;
                try {
                    log.accept("保护备份未完成，正在核对并恢复停服前的服务状态。");
                    recoverTargetServices(taskId, instance, credentials, running, log);
                } catch (Exception recoveryFailure) {
                    failure.addSuppressed(recoveryFailure);
                    String detail = safeError(recoveryFailure, map(store.get("tasks", taskId), "command"));
                    updateTask(taskId, obj("serviceRecoveryError", detail));
                    log.accept("恢复目标服务失败：" + detail);
                }
                throw failure;
            }
        });
    }

    private void recoverTargetServices(String taskId, Map<String, Object> instance, Map<String, String> credentials,
            List<String> running, Consumer<String> log) throws Exception {
        if (!running.isEmpty()) execution.restoreTargetServices(instance, credentials, running, log);
        else execution.verifyServicesStopped(instance, credentials);
        boolean appRunning = running.contains(text(instance, "applicationService"));
        String status = !appRunning ? "已停止" : "isolated".equals(text(instance, "accessMode")) ? "隔离运行" : "运行中";
        synchronized (this) {
            var current = store.get("instances", text(instance, "id"));
            var task = store.get("tasks", taskId);
            current.putAll(obj("status", status, "automation", pausedAutomation(), "automationCheckedAt", ""));
            task.put("targetServiceRecovered", true);
            store.saveInstanceAndTask(current, task);
        }
    }

    private record BackupPause(String status, List<String> services) {}

    private void resumeAfterBackup(String taskId, Map<String, Object> source, Map<String, String> credentials,
            BackupPause previous, Consumer<String> log) throws Exception {
        stage(taskId, "恢复备份前应用状态", 90, () -> {
            if (!previous.services().isEmpty())
                execution.resumeBackupServices(source, credentials, previous.services(), log);
            else execution.service(source, credentials, true, "isolated".equals(text(source, "accessMode")), log);
            setInstance(source, obj("status", previous.status(), "automationCheckedAt", ""));
        });
    }

    private void createMigrationProtection(String taskId, Map<String, Object> instance,
            Map<String, String> credentials, boolean source, Consumer<String> log) throws Exception {
        var raw = execution.protectionBackup(instance, credentials, log);
        requireMigrationProtection(instance, raw, source);
        var backup = saveBackup(raw, instance,
                source ? "迁移源端保护备份" : "迁移目标保护备份", taskId);
        var change = obj(source ? "sourceBackupId" : "targetBackupId", backup.get("id"));
        if (source) change.put("migratedAdminCredentialRefs", strings(backup.get("localAdminCredentialRefs")));
        updateTask(taskId, change);
    }

    private void recoverV2ComponentUpgrade(Map<String, Object> task, Consumer<String> log) throws Exception {
        var command = map(task, "command");
        var original = map(task, "instanceSnapshot");
        var backup = store.get("backups", required(task, "targetBackupId"));
        if (!text(task, "id").equals(text(backup, "taskId"))
                || !text(original, "id").equals(text(backup, "instanceId"))
                || !"整体备份".equals(text(backup, "scope")))
            throw conflict("整体备份与原升级任务不一致。");
        var restored = execution.recoverV2ComponentUpgrade(
                store.get("packages", required(command, "vendorRollbackPackageId")),
                store.get("packages", required(command, "packageId")), backup, original, secrets(original), log);
        synchronized (this) {
            var latest = store.get("tasks", text(task, "id"));
            var current = store.get("instances", text(original, "id"));
            var record = new LinkedHashMap<>(original);
            record.putAll(cleanConfig(restored));
            long revision = number(current, "revision") + 1;
            record.putAll(obj("status", "隔离运行", "accessMode", "isolated", "automation", pausedAutomation(),
                    "automationCheckedAt", "", "recoveryRequired", false, "revision", revision));
            record.put("connectionProfile", profile(record, revision));
            latest.put("upgradeRecovered", true);
            store.saveInstanceAndTask(record, latest);
        }
    }

    private List<Map<String, Object>> checks(Map<String, Object> command) throws Exception {
        return checks(command, event -> {}).results;
    }

    private final class PrecheckChecks {
        private final Set<String> blocked = new LinkedHashSet<>();
        private final List<Map<String, Object>> results = new ArrayList<>();
        private final Consumer<Map<String, Object>> progress;
        private final Map<String, Object> command;

        private PrecheckChecks(Map<String, Object> command, Consumer<Map<String, Object>> progress) {
            this.command = command;
            this.progress = progress;
        }

        void start(String title) {
            progress.accept(Map.of("type", "running", "title", title));
        }

        void logBlocked(String reference, Map<String, Object> response) {
            String message = blocked.isEmpty() ? "预检查未返回检查结果。" : "未通过的检查：" + String.join("；", blocked);
            if (platformLogs.publish(PlatformLogs.Level.WARN, "预检查", message, reference))
                response.put("logReference", reference);
        }

        void fail(String title, Exception failure) {
            add(check(title, safeError(failure, command), false), failure);
        }

        void add(Map<String, Object> check) {
            add(check, null);
        }

        void add(Map<String, Object> check, Exception failure) {
            if ("blocked".equals(check.get("status"))) {
                // Titles are assigned by the platform. Free-form check details may include remote configuration.
                String title = text(check, "title");
                var diagnostic = failure instanceof ComposeManager.InstallationFilesUnavailable missing
                        ? missing.diagnostic() : OperationDiagnostic.find(failure);
                blocked.add(diagnostic == null ? title : title + "（" + diagnostic.retainedMessage() + "）");
            }
            Map<String, Object> result = CheckGuidance.apply(check);
            results.add(result);
            progress.accept(Map.of("type", "check", "check", result));
        }
    }

    private PrecheckChecks checks(
            Map<String, Object> command, Consumer<Map<String, Object>> progress) throws Exception {
        PrecheckChecks checks = new PrecheckChecks(command, progress);
        Map<String, String> inspectedTargetCredentials = null;
        String kind = text(command, "kind");
        boolean sameHost = sameHostMigration(command);
        Map<String, Object> source = source(command), target = target(command);
        boolean freshRestore = kind.equals("restore") && text(command, "targetId").isBlank();
        boolean protectionRestore = kind.equals("restore") && !text(command, "protectionTaskId").isBlank();
        if (protectionRestore) {
            checks.start("原任务保护恢复");
            try {
                requireProtectionRestore(command, store.get("backups", required(command, "backupId")), target, "");
            } catch (Exception error) {
                checks.fail("原任务保护恢复", error);
                return checks;
            }
        }
        Map<String, Object> recoveryPoint = freshRestore
                ? store.get("backups", required(command, "backupId")) : Map.of();
        if (freshRestore && !BackupService.canRebuild(recoveryPoint)) {
            checks.add(check("可用恢复点", "重建服务器需要可还原的整体备份。企业版请使用暂停写入后创建的整体备份。", false));
            return checks;
        }
        Map<String, Object> verifiedInstall = null;
        if (kind.equals("install") || sameHost || freshRestore) {
            checks.start("离线包入库状态");
            try {
                verifiedInstall = media.verifiedPackage(store.get("packages", required(command, "packageId")));
                if (freshRestore) {
                    boolean enterpriseBackup = BackupService.ORIGINAL_ENTERPRISE.equals(recoveryPoint.get("restoreMode"));
                    if (enterpriseBackup != "enterprise".equals(verifiedInstall.get("edition"))
                            || enterpriseBackup && !DataEaseOfflinePackage.ADAPTER.equals(verifiedInstall.get("adapter"))
                            || !Objects.equals(verifiedInstall.get("version"), recoveryPoint.get("version"))
                            || !Objects.equals(verifiedInstall.get("arch"), recoveryPoint.get("arch")))
                        throw bad("请选择与备份版本、架构及版本类型匹配的完整离线包。");
                    DataEaseOfflinePackage.requireManagedDeployment(verifiedInstall, kind);
                }
                checks.add(check("离线包入库状态", text(verifiedInstall, "version") + " · "
                        + text(verifiedInstall, "arch") + "，已通过入库校验。", true));
            } catch (Exception error) {
                checks.fail("离线包入库状态", error);
                return checks;
            }
        }
        for (String instanceId : operationIds(command)) {
            boolean busy = isLocked(instanceId);
            Map<String, Object> lock = check("实例互斥", busy ? "该实例有执行中任务或待验收变更" : "没有互斥任务", !busy);
            if (busy) store.list("tasks").stream().filter(task -> ACTIVE.contains(text(task, "state"))
                    && locksInstance(task, instanceId))
                .findFirst().ifPresent(task -> lock.put("remediation", obj("type", "task", "taskId", task.get("id"),
                        "label", "查看占用任务", "hint", "该实例被执行中或待验收任务占用。请先处理该任务，平台不会并发覆盖实例。")));
            checks.add(lock);
        }
        if (!checks.results.isEmpty() && !passed(checks.results)) return checks;
        if (vacant(source) || vacant(target)) {
            checks.add(check("实例安装状态", "该服务器尚未安装 DataEase，请先安装或从整体备份还原。", false));
            return checks;
        }
        if (!source.isEmpty()) {
            checks.start("源环境识别");
            boolean matches = false;
            try {
                ExecutionService.Inspection found = "service".equals(kind)
                        ? execution.inspectForService(source, secrets(source))
                        : "backup".equals(kind)
                                ? execution.inspectBackupSource(source, secrets(source), text(command, "scope"))
                                : execution.inspect(source, secrets(source));
                matches = versionMatches(source, found.instance());
                if ("backup".equals(kind)) execution.validateBackupIdentity(source, found, text(command, "scope"));
                if ("migrate".equals(kind)) execution.validateBackupIdentity(source, found, "整体备份");
                source.putAll(cleanConfig(found.instance()));
                preserveIsolatedStatus(source);
                if (!text(source, "id").isBlank() && text(source, "id").equals(text(target, "id")))
                    target.putAll(source);
                checks.add(
                        check(
                                "源环境识别",
                                matches
                                        ? text(found.instance(), "version")
                                                + " · "
                                                + text(source, "status")
                                        : "实际版本或安装目录已变化，请重新接入或维护连接",
                                matches));
            } catch (ComposeManager.InstallationFilesUnavailable error) {
                checks.fail("源环境安装文件", error);
                return checks;
            } catch (Exception error) {
                checks.fail("源环境连接", error);
                if (Set.of("backup", "migrate").contains(kind)) return checks;
            }
            if ("backup".equals(kind)) {
                if (!matches) return checks;
                checks.start("备份范围");
                try {
                    execution.requireBackupScope(source, text(command, "scope"));
                    String detail = ComposeManager.isManagedEnterprise(source) && !ComposeManager.isVendorEnterprise(source)
                            ? "此部署的备份仅供校验和导出。"
                            : "已核对所选范围，可以创建备份。";
                    checks.add(check("备份范围", detail, true));
                } catch (Exception error) {
                    var blocked = check("备份范围", safeError(error, command), false);
                    blocked.put("remediation", obj("type", "backup-resources", "label", "改为资源备份",
                            "hint", "资源备份会保存安装目录中的资源和插件文件。数据库和外部引擎请分别备份。"));
                    checks.add(blocked, error);
                    return checks;
                }
            }
        }
        boolean pausedFullBackup = "backup".equals(kind) && "整体备份".equals(text(command, "scope"))
                && !"online".equals(text(command, "consistent"));
        if (passed(checks.results) && (pausedFullBackup || kind.equals("migrate"))
                && ComposeManager.isVendorEnterprise(source)) {
            String title = "源端网关与备份目录";
            checks.start(title);
            try {
                execution.checkEnterpriseProtection(source, secrets(source));
                checks.add(check(title, "已核对 APISIX 配置和 etcd 挂载，资源范围已排除 MySQL 数据目录。", true));
            } catch (Exception error) {
                checks.fail(title, error);
                return checks;
            }
        }
        if (kind.equals("migrate") && passed(checks.results)) {
            checks.start("源 V2 插件兼容性");
            try {
                execution.validateMigrationPlugins(source, secrets(source), target);
                checks.add(check("源 V2 插件兼容性", "未发现缺少 V3 替代包的插件登记。", true));
            } catch (Exception error) {
                checks.fail("源 V2 插件兼容性", error);
                return checks;
            }
            checks.start("源 V2 的 Excel 已导入数据");
            try {
                int sources = execution.validateMigrationExcelTables(source, secrets(source));
                checks.add(check("源 V2 的 Excel 已导入数据", sources > 0
                        ? "已核对 " + sources + " 个本地 Excel 数据源的引擎表，随数据库迁移。"
                        : "未发现本地 Excel 数据源。", true));
            } catch (Exception error) {
                checks.fail("源 V2 的 Excel 已导入数据", error);
                return checks;
            }
        }
        if (sameHost) {
            if (!passed(checks.results)) return checks;
            checks.start("同机迁移条件");
            try {
                validateSameHostMigration(source, target, verifiedInstall, command);
                execution.requireBackupScope(source, "整体备份");
                execution.validateDatabaseAutomation(source, secrets(source));
                checks.add(check("同机迁移条件", "已核对 V2 的部署和整体备份范围。新 V3 初始化后再核验权限表、同步任务和数据库权限。", true));
            } catch (Exception error) {
                checks.fail("同机迁移条件", error);
                return checks;
            }
        }
        if (sameHost || Set.of("install", "restore").contains(kind) && text(command, "targetId").isBlank()) {
            checks.start("连接目标服务器");
            try {
                var credentials = targetCredentials(command, target);
                verifyRegisteredHost(target, credentials);
                if (bool(target, "freshRestoreTarget") && ComposeManager.isVendorEnterprise(target)
                        && text(command, "vacantTargetId").isBlank()) {
                    var observed = execution.inspectHost(target, credentials);
                    String machineIdentity = text(observed, "machineIdentity");
                    String plannedIdentity = text(command, "targetMachineIdentity");
                    if (!plannedIdentity.isBlank() && !plannedIdentity.equals(machineIdentity))
                        throw conflict("目标服务器身份已变化，请重新检查。");
                    target.put("machineIdentity", machineIdentity);
                    command.put("targetMachineIdentity", machineIdentity);
                }
                execution.precheckTarget(target, credentials,
                        verifiedInstall == null ? Map.of() : verifiedInstall, checks::start, checks::add);
                String identity = text(target, "hostIdentity");
                if (identity.isBlank())
                    checks.add(check("目标主机身份", "无法确认实际Docker主机身份，不能预留新部署目标。", false));
                else if (sameHost && (!identity.equals(text(source, "hostIdentity"))
                        || bool(target, "runtimeBootstrap")))
                    checks.add(check("目标主机身份", "目标须使用 V2 当前所在的 Docker 主机。", false));
                else command.put("targetHostIdentity", identity);
                command.put("runtimeBootstrap", Boolean.TRUE.equals(target.get("runtimeBootstrap")));
            } catch (Exception error) {
                checks.fail("新目标运行环境", error);
            }
            for (Map<String, Object> existing : instanceInventory().instances())
                if (!text(existing, "id").equals(text(command, "vacantTargetId"))
                        && samePhysicalHost(existing, target)
                        && !(sameHost && text(existing, "id").equals(text(source, "id")))
                        && !(kind.equals("install") && canRetryInstall(existing, target)))
                    checks.add(check("目标主机隔离", sameHost
                            ? "源主机上还有其他已接入的 DataEase 实例，请使用单独的 V3 目标。"
                            : "安装需要没有 DataEase 部署的主机，请选择空服务器。", false));
        } else if (!target.isEmpty() && !Objects.equals(text(source, "id"), text(target, "id"))) {
            checks.start("目标环境识别");
            try {
                boolean protectionRecovery = kind.equals("restore")
                        && !text(command, "protectionTaskId").isBlank();
                if (protectionRecovery) {
                    Map<String, Object> backup = store.get("backups", required(command, "backupId"));
                    requireProtectionRestore(command, backup, target, "");
                    execution.verifyBackup(backup);
                }
                ExecutionService.Inspection found =
                        protectionRecovery
                                ? execution.inspectRecoveryTarget(target, targetCredentials(command, target))
                                : execution.inspect(target, targetCredentials(command, target));
                // A manual V3 target may supply only SSH credentials. Keep the detected
                // built-in MySQL login local to this check, never in the command or result.
                inspectedTargetCredentials = found.credentials();
                boolean matches = versionMatches(target, found.instance());
                String portError = migrationPortError(command, target, found.instance());
                if (!portError.isBlank()) checks.add(check("V3 业务端口", portError, false));
                target.putAll(cleanConfig(found.instance()));
                preserveIsolatedStatus(target);
                if (protectionRecovery) {
                    target.put("protectionRecovery", true);
                    target.put("metadataDatabasePresent", found.instance().get("metadataDatabasePresent"));
                    checks.add(check("原任务保护恢复", Boolean.FALSE.equals(target.get("metadataDatabasePresent"))
                            ? "MySQL服务身份一致，目标元数据库缺失；将从原目标整体保护备份重建"
                            : "MySQL服务身份一致；原目标整体保护备份保留，当前资源单独保护", true));
                }
                if (text(command, "targetId").isBlank() && !text(target, "hostIdentity").isBlank())
                    command.put("targetHostIdentity", target.get("hostIdentity"));
                checks.add(
                        check(
                                "目标环境识别",
                                matches
                                        ? text(found.instance(), "version")
                                                + " · "
                                                + text(target, "status")
                                        : "目标实际版本或安装目录已变化",
                                matches));
            } catch (ComposeManager.InstallationFilesUnavailable error) {
                checks.fail("目标环境安装文件", error);
                return checks;
            } catch (Exception error) {
                checks.fail("目标连接", error);
            }
        }
        if (kind.equals("automation")) {
            checks.start("验收与自动任务恢复范围");
            try {
                requireAutomationAccepted(source);
                requireAutomationSnapshot(command, execution.automation(source, secrets(source)));
                checks.add(check("验收与自动任务恢复范围", "环境已验收并开放；已核对实际任务、计划与可用性，仅恢复所选任务", true));
            } catch (Exception error) {
                checks.fail("自动任务恢复条件", error);
            }
        }
        if (kind.equals("backup") && bool(command, "includeImages"))
            checks.add(check("镜像保护范围", "首版备份尚不包含容器镜像，请取消镜像打包，恢复时使用匹配离线介质。", false));
        if (kind.equals("service") && "start".equals(text(command, "action"))
                && recoveryRequired(source))
            checks.add(check("失败环境启动保护", "该环境访问状态未确认，请先处理失败任务并从目标保护备份恢复，不能直接开放启动。", false));
        if (kind.equals("backup") && text(command, "destination").equals("local"))
            checks.add(check("备份存储位置", "当前执行层仅支持运维平台受管备份库，请选择平台备份库。", false));
        if (kind.equals("backup") && text(command, "consistent").equals("online")
                && "整体备份".equals(text(command, "scope")))
            checks.add(
                    obj(
                            "title",
                            "在线一致性限制",
                            "detail",
                            ComposeManager.isVendorEnterprise(source)
                                    ? "在线归档不含网关状态，仅供校验和导出。要用于整体还原，请选择停止应用后备份。"
                                    : "在线备份无法保证元数据库与资源同一时刻，恢复后必须核对资源匹配。",
                            "status",
                            "warning"));
        if (Set.of("migrate", "restore", "install").contains(kind)
                && text(target, "name").isBlank()) checks.add(check("目标身份", "请填写完整目标实例名称。", false));
        if (kind.equals("migrate") && !sameHost) {
            if (inspectedTargetCredentials == null) {
                if (passed(checks.results)) checks.add(check("目标环境识别", "请先识别独立的 V3 目标实例。", false));
                return checks;
            }
            String title = "迁移版本、目录与数据库隔离";
            checks.start(title);
            try {
                execution.validateMigration(source, target);
                checks.add(check(title, "V2/MySQL → V3/MySQL；源与目标目录、数据库独立", true));
                if (ComposeManager.isVendorEnterprise(target)) {
                    title = "目标网关与备份目录";
                    checks.start(title);
                    execution.checkEnterpriseProtection(target, inspectedTargetCredentials);
                    checks.add(check(title, "已核对目标 APISIX 配置、etcd 状态和资源范围。", true));
                }
                if (ExecutionService.migrationDectlPair(source, target)) {
                    title = "同机 dectl 命令归属";
                    checks.start(title);
                    execution.checkMigrationDectl(target, inspectedTargetCredentials);
                    checks.add(check(title, "验收通过后全局 dectl 将指向本次迁移的 V3。", true));
                }
                title = "核心表、权限类型与同步任务";
                checks.start(title);
                execution.validateMigrationSchemas(source, secrets(source), target, inspectedTargetCredentials);
                checks.add(check(title, "已只读核验核心表、社区版/企业版权限能力、目标CREATE/DROP授权及同步任务参数", true));
            } catch (Exception error) {
                checks.fail(title, error);
            }
            if (text(command, "targetId").isBlank())
                for (Map<String, Object> instance : store.list("instances"))
                    if (sameEndpoint(instance, target))
                        checks.add(check("未接入目标去重", "该目标已经接入，请选择已有 V3 实例。", false));
        }
        if (kind.equals("plugin")) {
            checks.start("插件身份、兼容性与应用授权");
            try {
                execution.precheckPlugin(
                        store.get("plugins", required(command, "packageId")),
                        source,
                        secrets(source),
                        secrets(command),
                        text(map(command, "config"), "apiPrefix"));
                checks.add(check("插件身份、兼容性与应用授权", "已核对原生JAR身份、最低版本、目标应用接口及模块未重复登记", true));
            } catch (Exception error) {
                checks.fail("插件安装条件", error);
            }
        }
        if (Set.of("migrate", "upgrade", "restore", "install", "plugin").contains(kind)) {
            boolean newDeployment =
                    (sameHost || Set.of("install", "restore").contains(kind))
                            && text(command, "targetId").isBlank();
            if (newDeployment) {
                Map<String, Object> pkg =
                        text(command, "packageId").isBlank()
                                ? Map.of()
                                : store.get("packages", text(command, "packageId"));
                boolean protocol = number(pkg, "operationsProtocol") == 1;
                checks.add(
                        check(
                                "隔离启动执行约束",
                                protocol
                                        ? "离线适配入口禁止启动应用；安装后必须核对实际隔离拓扑，不满足时保持停止"
                                        : "离线介质必须声明非交互安装协议并禁止自行启动应用",
                                protocol));
            } else {
                boolean supported = execution.isolationSupported(target);
                checks.add(
                        check(
                                "隔离与自动任务保护",
                                supported
                                        ? "可使用受控 Compose 网络隔离目标，业务入口在验收前保持关闭"
                                        : "该部署无法验证隔离与自动任务暂停，不能安全启动变更目标",
                                supported));
            }
        }
        if (!sameHost && Set.of("migrate", "upgrade", "plugin").contains(kind)) {
            boolean coverage = coverageReady(source);
            checks.add(
                    check(
                            "源端备份覆盖",
                            coverage ? "元数据库、受管引擎、资源、插件和配置可保护" : protectionCoverageBlock(source),
                            coverage));
        }
        if ((Set.of("upgrade", "plugin").contains(kind)
                || kind.equals("backup") && !"资源备份".equals(text(command, "scope")))
                && "MySQL".equals(text(source, "dbType"))) {
            checks.start("数据库自动任务");
            try {
                execution.validateDatabaseAutomation(source, secrets(source));
                checks.add(check("数据库自动任务", "未发现启用的MySQL事件任务", true));
            } catch (Exception error) {
                checks.fail("数据库自动任务", error);
            }
        }
        if (kind.equals("migrate") && !sameHost || kind.equals("upgrade")) {
            boolean coverage = coverageReady(target);
            checks.add(check("目标保护覆盖", coverage ? "目标可创建整体保护备份" : protectionCoverageBlock(target), coverage));
        }
        if ((kind.equals("install") && verifiedInstall != null) || kind.equals("upgrade")
                || (kind.equals("restore") && text(command, "targetId").isBlank())) {
            checkDeploymentMedia(checks, kind, source, target, command, verifiedInstall);
        }
        if (kind.equals("restore")) {
            checks.start("恢复点与目标兼容性");
            try {
                Map<String, Object> backup = store.get("backups", required(command, "backupId"));
                if ("manual".equals(text(backup, "restoreMode")))
                    throw bad("此备份仅供校验和导出。请暂停原厂企业版实例后重新创建整体备份。");
                if (!text(command, "targetId").isBlank()
                        && text(command, "protectionTaskId").isBlank() && !coverageReady(target))
                    throw bad(protectionCoverageBlock(target));
                target.put(
                        "restorePurpose",
                        text(command, "restorePurpose").isBlank()
                                ? text(command, "purpose")
                                : text(command, "restorePurpose"));
                validateVendorProtectionRollback(command, backup, target, targetCredentials(command, target));
                var verified = execution.validateRestore(backup, target, targetCredentials(command, target));
                if (!text(command, "targetId").isBlank()
                        && !"资源备份".equals(text(verified, "scope"))) {
                    checks.start("目标数据库重建授权");
                    execution.validateDatabaseRebuildPrivileges(target, targetCredentials(command, target));
                    checks.add(check("目标数据库重建授权", "已只读核验当前有效角色的CREATE/DROP权限", true));
                }
                checks.add(
                        check(
                                "实际数据库身份与资源边界",
                                text(command, "targetId").isBlank()
                                        ? "已核验备份；新目标安装后会在覆盖前再次核对实际数据库身份与挂载边界"
                                        : "已核对目标实际数据库身份和资源挂载边界，未将别名当成独立库",
                                true));
                boolean valid =
                        "已校验".equals(text(backup, "status"))
                                && text(verified, "version").equals(text(target, "version"))
                                && text(verified, "dbType").equals(text(target, "dbType"))
                                && text(verified, "arch").equals(text(target, "arch"));
                if (!text(command, "protectionTaskId").isBlank()) {
                    requireProtectionRestore(command, backup, target, "");
                    if (!text(backup, "version").equals(text(target, "version"))) {
                        checks.start("保护恢复版本回退");
                        execution.validateRollbackPackage(
                                store.get("packages", required(command, "packageId")),
                                backup,
                                target);
                        valid =
                                "已校验".equals(text(backup, "status"))
                                        && text(verified, "dbType").equals(text(target, "dbType"))
                                        && text(verified, "arch").equals(text(target, "arch"));
                        checks.add(check("保护恢复版本回退", "先建立当前目标保护备份，再离线回退应用版本并还原原保护数据", valid));
                    }
                }
                checks.add(
                        check(
                                "恢复点与目标兼容性",
                                valid ? "备份摘要、精确版本、数据库及架构匹配" : "恢复目标须匹配备份精确版本、架构及数据库；新环境仅接受整体备份",
                                valid));
                if ("rehearsal".equals(text(command, "restorePurpose"))
                        && !text(command, "targetId").isBlank()
                        && (text(backup, "instanceId").equals(text(target, "id"))
                            || BackupService.readoptedVendorBackup(backup, target))
                        && !"rehearsal".equals(text(target, "environmentPurpose")))
                    checks.add(check("演练隔离", "演练不能覆盖来源生产实例。", false));
                if (bool(command, "sourceOffline")
                        && sameHost(
                                text(map(backup, "instanceSnapshot"), "host"),
                                text(target, "host")))
                    checks.add(check("原服务器状态", "原服务器不可用，不能在该服务器上选择恢复目标。", false));
            } catch (Exception error) {
                checks.fail("恢复介质", error);
            }
        }
        boolean isolatedBuiltinTarget = verifiedInstall != null
                && DataEaseOfflinePackage.ADAPTER.equals(verifiedInstall.get("adapter"))
                && "builtin".equals(text(target, "dbMode"));
        if (Set.of("migrate", "restore", "upgrade", "install").contains(kind)) {
            Set<String> excluded = operationIds(command);
            if (kind.equals("restore"))
                excluded.add(
                        text(store.get("backups", required(command, "backupId")), "instanceId"));
            for (Map<String, Object> other : store.list("instances"))
                if (!excluded.contains(text(other, "id"))) {
                    if (kind.equals("install") && canRetryInstall(other, target)) continue;
                    if (kind.equals("restore")) {
                        Map<String, Object> backup =
                                store.get("backups", required(command, "backupId"));
                        if (sameEndpoint(other, map(backup, "instanceSnapshot"))
                                || !text(backup, "databaseIdentity").isBlank()
                                        && text(backup, "databaseIdentity")
                                                .equals(text(other, "databaseIdentity"))) continue;
                    }
                    Map<String, Object> observed = other;
                    boolean sameName =
                            !text(other, "dbName").isBlank()
                                    && text(other, "dbName")
                                            .equalsIgnoreCase(text(target, "dbName"));
                    if (sameName && !isolatedBuiltinTarget && !independentBuiltinDatabases(other, target)
                            && text(other, "databaseIdentity").isBlank()
                            && "MySQL".equals(text(other, "dbType"))) {
                        checks.start("共享元数据库识别");
                        try {
                            observed = execution.inspect(other, secrets(other)).instance();
                            checks.add(check("共享元数据库识别", "已核对其他环境的数据库身份。", true));
                        } catch (Exception error) {
                            String name = text(other, "name");
                            String action = isLocked(text(other, "id"))
                                    ? "正在执行任务，请待该任务完成后重试。"
                                    : "的数据库身份尚未确认，请在该实例的连接设置中验证后重试。";
                            checks.add(check("共享元数据库识别", "实例「" + name + "」" + action, false));
                            continue;
                        }
                    }
                    if (sharesDatabase(observed, target))
                        checks.add(
                                check(
                                        "共享元数据库保护",
                                        "目标元数据库也被 " + text(other, "name") + " 使用，不能只停止本次目标后覆盖。",
                                        false));
                }
        }
        if (checks.results.isEmpty())
            checks.add(check("操作目标", "已确认操作对象", !source.isEmpty() || !target.isEmpty()));
        return checks;
    }

    private void checkDeploymentMedia(PrecheckChecks checks, String kind, Map<String, Object> source,
            Map<String, Object> target, Map<String, Object> command, Map<String, Object> verifiedInstall) {
        String mediaCheck = "离线包与目标配置";
        checks.start(mediaCheck);
        Map<String, Object> pkg;
        try {
            pkg = store.get("packages", required(command, "packageId"));
            validatePackage(pkg, target, kind, source, command, verifiedInstall);
            checks.add(check(mediaCheck, text(pkg, "version") + " · " + text(pkg, "arch"), true));
        } catch (Exception error) {
            checks.fail(mediaCheck, error);
            return;
        }
        if (!kind.equals("upgrade")) return;
        if (ComposeManager.isVendorEnterprise(target) && !checkVendorUpgrade(checks, pkg, target, command)) return;
        String spaceCheck = "升级磁盘空间";
        checks.start(spaceCheck);
        try {
            checks.add(check(spaceCheck, execution.validateUpgradeSpace(pkg, target, targetCredentials(command, target)), true));
        } catch (Exception error) {
            checks.fail(spaceCheck, error);
        }
    }

    private boolean checkVendorUpgrade(PrecheckChecks checks, Map<String, Object> pkg,
            Map<String, Object> target, Map<String, Object> command) {
        String pluginCheck = "企业版插件兼容性";
        checks.start(pluginCheck);
        try {
            String detail = execution.validateVendorUpgradePlugins(
                    target, targetCredentials(command, target), text(pkg, "version"));
            checks.add(check(pluginCheck, detail, true));
        } catch (Exception error) {
            checks.fail(pluginCheck, error);
            return false;
        }
        String rollbackCheck = "原厂部署与回退条件";
        checks.start(rollbackCheck);
        try {
            String current = text(target, "version"), arch = text(target, "arch");
            var candidates = store.list("packages").stream()
                    .filter(item -> "已校验".equals(text(item, "status")) && "enterprise".equals(text(item, "edition"))
                            && current.equals(text(item, "version")) && arch.equals(text(item, "arch"))).toList();
            String description = current + " · " + arch + " 企业版完整离线包";
            if (candidates.isEmpty())
                throw bad("缺少用于回退的 " + description + "。请在软件包管理中上传并校验当前版本的离线包。");
            if (candidates.size() > 1)
                throw bad("软件包库中有 " + candidates.size() + " 份 " + description
                        + "。请保留与当前部署匹配的一份用于回退。");
            var rollback = candidates.get(0);
            execution.validateVendorRelease(rollback, pkg, target, targetCredentials(command, target), false);
            command.put("vendorRollbackPackageId", rollback.get("id"));
            checks.add(check(rollbackCheck, "已核对原厂部署和回退离线包 " + description + "。", true));
            return true;
        } catch (Exception error) {
            checks.fail(rollbackCheck, error);
            return false;
        }
    }

    private void validatePackage(
            Map<String, Object> pkg,
            Map<String, Object> target,
            String kind,
            Map<String, Object> source,
            Map<String, Object> command,
            Map<String, Object> verifiedInstall)
            throws Exception {
        Map<String, Object> verified = verifiedInstall == null ? media.verifiedPackage(pkg) : verifiedInstall;
        if (!Set.of("verified", "已校验").contains(text(verified, "status")))
            throw bad(text(verified, "validationMessage").isBlank() ? "离线包尚未通过校验。" : text(verified, "validationMessage"));
        if (kind.equals("upgrade")) {
            if (!major(text(pkg, "version")).equals(major(text(source, "version"))))
                throw bad("普通升级必须在相同主版本内，V2 → V3 请使用迁移。");
            if (ComposeManager.isManagedEnterprise(target) != "enterprise".equals(verified.get("edition"))
                    || ComposeManager.isManagedEnterprise(target) && !ComposeManager.isVendorEnterprise(target))
                throw bad("升级包须与当前部署的版本类型一致，且企业版须由运维中心使用原厂离线包部署。");
        }
        if (kind.equals("upgrade") && compareVersion(text(pkg, "version"), text(source, "version")) <= 0)
            throw bad("升级目标版本必须高于当前版本。");
        DataEaseOfflinePackage.requireManagedDeployment(verified, kind);
        String dbType = text(target, "dbType");
        if ("external".equals(text(target, "dbMode")))
            throw bad("当前无法验证外部 " + dbType + " 的隔离启动。请选择内置 MySQL，或完成部署后接入实例。");
        if (!"MySQL".equals(dbType))
            throw bad("当前自动部署支持 MySQL，所选数据库为 " + dbType + "。");
        if (!normalizeArch(text(verified, "arch")).equals(normalizeArch(text(target, "arch"))))
            throw bad("离线包架构为 " + text(verified, "arch") + "，目标配置为 " + text(target, "arch") + "。");
        List<String> dbTypes = strings(verified.get("dbTypes"));
        if (!dbTypes.contains(dbType))
            throw bad("所选数据库为 " + dbType + "，离线包支持 " + String.join("、", dbTypes) + "。");
        if (DataEaseOfflinePackage.ADAPTER.equals(verified.get("adapter")) && !kind.equals("upgrade")) {
            Map<String, String> credentials = targetCredentials(command, target);
            if (!credentials.getOrDefault("dbUser", text(target, "dbUser")).equals("root")
                    || credentials.getOrDefault("dbPassword", "").length() < 8)
                throw bad("内置MySQL安装需root管理账号和至少8个字符的密码。");
            if (!text(target, "dbName").matches("[A-Za-z][A-Za-z0-9_]{0,63}"))
                throw bad("新数据库名称仅支持字母、数字与下划线。");
            if ("builtin".equals(text(target, "dbMode")))
                execution.validateBuiltinDatabaseAddress(target, credentials);
        } else if (!DataEaseOfflinePackage.ADAPTER.equals(verified.get("adapter"))
                && "builtin".equals(text(target, "dbMode"))) {
            throw bad("该介质未提供平台支持的内置 MySQL 部署配置。");
        }
        if (kind.equals("upgrade")) {
            String minimum = "";
            for (String key :
                    List.of(
                            "minimumUpgradeSource",
                            "minUpgradeVersion",
                            "minimumSourceVersion",
                            "minSourceVersion",
                            "minimumUpgradeVersion"))
                    if (!text(verified, key).isBlank()) {
                        minimum = text(verified, key);
                        break;
                    }
            if (minimum.isBlank() && !DataEaseOfflinePackage.supportsAutomaticUpgradeChecks(verified))
                throw bad("此介质需要由提供方在兼容清单中声明最低升级来源版本。");
            if (!minimum.isBlank() && compareVersion(text(source, "version"), minimum) < 0)
                throw bad("当前实例 " + text(source, "version") + " 低于升级包支持的最低来源版本 " + minimum + "。");
            if (DataEaseOfflinePackage.ADAPTER.equals(verified.get("adapter"))) {
                String currentImage = text(source, "databaseImage");
                String nextImage = text(map(map(verified, "images"), "database"), "reference");
                if (!currentImage.isBlank() && !nextImage.isBlank() && !currentImage.equals(nextImage)
                        && !(ComposeManager.isVendorEnterprise(target)
                            && DataEaseOfflinePackage.supportsV2ComponentUpgrade(text(source, "version"), verified)))
                    throw bad("本次升级需更换内置 MySQL 镜像（" + currentImage + " → " + nextImage
                            + "），请使用 DataEase 原厂离线升级流程。");
            }
        } else if (!text(pkg, "version").equals(text(target, "version")))
            throw bad("所选离线包版本与目标不一致。");
        if (!strings(verified.get("purposes")).isEmpty() && !strings(verified.get("purposes")).contains(kind))
            throw bad("所选离线包未声明允许本次用途。");
    }

    private void validateSameHostMigration(Map<String, Object> source, Map<String, Object> target,
            Map<String, Object> pkg, Map<String, Object> command) throws Exception {
        if (ComposeManager.isManagedEnterprise(source) && !ComposeManager.isVendorEnterprise(source))
            throw bad(protectionCoverageBlock(source));
        if ("external".equals(text(source, "dbMode")))
            throw bad("同机新建 V3 需要内置 MySQL。当前 V2 使用外部数据库，请选择独立的已有 V3 并检查迁移条件。");
        if (!ComposeManager.isVendorEnterprise(source) || !Set.of("local", "ssh").contains(text(source, "connection"))
                || !"MySQL".equals(text(source, "dbType")) || text(source, "composeProject").isBlank()
                || text(source, "databaseService").isBlank()
                || text(source, "hostIdentity").isBlank() || text(source, "databaseIdentity").isBlank())
            throw bad("同机迁移需要可创建整体保护备份的原厂单机企业版 V2、内置 MySQL 和可用的本机或 SSH 连接。");
        if (!text(source, "version").matches("v?2\\.\\d+\\.\\d+")
                || compareVersion(text(source, "version"), "v2.10.26") < 0)
            throw bad("同机迁移支持 v2.10.26 及以上的 V2 实例。");
        if (!ComposeManager.isVendorEnterprise(target) || !text(pkg, "version").matches("v?3\\.\\d+\\.\\d+"))
            throw bad("请选择 V3 企业版完整离线安装包。");
        requireEnvironment(text(target, "environment"));
        if (text(target, "name").isBlank() || text(target, "name").equals(text(source, "name")))
            throw bad("请为新 V3 填写与源实例不同的名称。");
        if (text(target, "port").equals(text(source, "port")))
            throw bad("新 V3 的业务端口须与 V2 不同，以便保留原实例。");
        validatePackage(pkg, target, "install", source, command, pkg);
    }

    private void requireProtectionRestore(
            Map<String, Object> command, Map<String, Object> backup, Map<String, Object> target, String currentTaskId) {
        Map<String, Object> previous = store.get("tasks", required(command, "protectionTaskId"));
        if (!"failed".equals(text(previous, "state"))
                || !currentDeployment(target, previous)
                || !bool(previous, "dataChanged")
                || !text(previous, "targetId").equals(text(target, "id"))
                || !text(previous, "targetBackupId").equals(text(backup, "id"))
                || !text(backup, "instanceId").equals(text(target, "id"))
                || !"整体备份".equals(text(backup, "scope"))
                || !Set.of("upgrade", "migrate", "restore", "plugin")
                        .contains(text(previous, "kind")))
            throw bad("保护恢复必须绑定已失败变更任务、原目标实例及该任务的整体保护备份。");
        if (!currentRecoveryTask(target, previous, currentTaskId))
            throw conflict("这项失败任务已不是目标实例当前待处理的变更。请从实例管理或最新任务查看恢复入口。");
    }

    private void validateVendorProtectionRollback(Map<String, Object> command, Map<String, Object> backup,
            Map<String, Object> target, Map<String, String> credentials) throws Exception {
        if (!ComposeManager.isVendorEnterprise(target) || text(command, "protectionTaskId").isBlank()
                || text(backup, "version").equals(text(target, "version"))) return;
        var previous = store.get("tasks", text(command, "protectionTaskId"));
        var previousCommand = map(previous, "command");
        if (!"upgrade".equals(text(previous, "kind")) || !required(command, "packageId").equals(text(previousCommand, "vendorRollbackPackageId")))
            throw bad("请选择原升级任务核验的回退离线包。");
        var rollback = store.get("packages", text(command, "packageId"));
        execution.validateRollbackPackage(rollback, backup, target);
        execution.validateVendorRelease(store.get("packages", required(previousCommand, "packageId")), rollback, target, credentials, true);
        target.put("vendorProtectionRollback", true);
    }

    private boolean currentRecoveryTask(Map<String, Object> target, Map<String, Object> failed, String currentTaskId) {
        if (!bool(target, "recoveryRequired")) return false;
        String id = text(failed, "id");
        var tasks = store.list("tasks");
        Collections.reverse(tasks);
        for (var task : tasks) {
            if (currentTaskId.equals(text(task, "id")) || !text(target, "id").equals(text(task, "targetId"))
                    || !currentDeployment(target, task)
                    || !bool(task, "dataChanged")) continue;
            return id.equals(text(task, "id"))
                    || ("restore".equals(text(task, "kind")) && "failed".equals(text(task, "state"))
                            && id.equals(text(task, "inheritedProtectionTaskId"))
                            && text(failed, "targetBackupId").equals(text(task, "targetBackupId")));
        }
        return false;
    }

    public Map<String, Object> task(String id) {
        var task = store.get("tasks", id);
        return taskView(task, store.find("instances", text(task, "targetId")).orElse(null));
    }

    private static String migrationImpact(Map<String, Object> task, String sourceRecovery, boolean targetRestored) {
        boolean copied = maps(task.get("stages")).stream().anyMatch(stage ->
                MigrationService.Phase.ENGINE.title().equals(text(stage, "title"))
                        && "passed".equals(text(stage, "status")));
        String impact = copied ? "数据和资源已迁入 V3，尚未通过验收，未自动回退。"
                : bool(task, "dataChanged") ? "V3 可能已写入部分数据或资源，未自动回退。"
                : "尚未向 V3 复制 V2 数据和资源。";
        if (!text(task, "serviceRecoveryError").isBlank())
            impact += "目标服务恢复失败。" + text(task, "serviceRecoveryError");
        else if (targetRestored) impact += "已恢复 V3 迁移前的服务状态。";
        return impact + sourceRecovery.strip();
    }

    private Map<String, Object> taskView(Map<String, Object> task, Map<String, Object> target) {
        var result = publicRecord(task);
        // Older runs kept only the final timeout message. Do not invent a probe result or rewrite their logs.
        if ("migrate".equals(text(task, "kind")) && "failed".equals(text(task, "state"))
                && !task.containsKey("failureDiagnostic")
                && text(task, "error").contains("应用调度隔离组件未就绪")
                && Set.of("在同一主机准备独立 V3", "隔离启动目标环境").contains(text(task, "failureStage"))) {
            String error = text(task, "error");
            result.put("failureDiagnostic", new OperationDiagnostic("V3 启动与调度核验",
                    "等待约 4 分钟后仍未确认应用已就绪且自动任务已暂停。旧版未记录最后的探测结果，无法确定是否与镜像有关。",
                    "按失败阶段的时间查看 V3 应用容器日志，先查启动异常和数据库连接，再核对调度保护组件是否加载。",
                    "历史记录").view(""));
            String source = error.contains("已恢复迁移前运行的 V2 服务") ? "已恢复迁移前运行的 V2 服务。"
                    : error.contains("未能确认 V2 恢复") ? "未能确认 V2 恢复，请检查源服务。" : "";
            result.put("migrationImpact", migrationImpact(task, source, false));
        }
        if (!text(task, "targetId").isBlank())
            result.put("currentTarget", target != null && !vacant(target) && currentDeployment(target, task));
        if (bool(result, "currentTarget") && "failed".equals(text(task, "state"))
                && Set.of("install", "restore").contains(text(task, "kind"))
                && !text(target, "stagedMysqlContainer").isBlank())
            result.put("incompleteDeployment", true);
        if ("restore".equals(text(task, "kind")))
            result.put("restoredAdminAccount", restoreReplacesAdmin(text(task, "scope"), map(task, "targetInstanceSnapshot")));
        return result;
    }

    public List<String> logs(String id) {
        return strings(store.get("tasks", id).get("logs"));
    }

    public Map<String, Object> automation(String id) throws Exception {
        Map<String, Object> instance;
        synchronized (this) { instance = requireUnlocked(id); requireAutomationAccepted(instance); }
        return execution.automation(instance, secrets(instance));
    }

    private synchronized void requireAutomationAccepted(Map<String, Object> instance) {
        List<Map<String, Object>> history = store.list("tasks");
        Collections.reverse(history);
        String reason = automationBlockReason(instance, history, latestAcceptanceChange(instance, history));
        if (!reason.isEmpty()) throw conflict(reason);
    }

    private static String automationBlockReason(Map<String, Object> instance,
            List<Map<String, Object>> history, Map<String, Object> latest) {
        if (!"open".equals(text(instance, "accessMode")) || recoveryRequired(instance, history)
                || "rehearsal".equals(text(instance, "environmentPurpose")) || "演练".equals(text(instance, "tag")))
            return "自动任务只能在验收通过且已开放访问的正式环境恢复，隔离和演练环境继续暂停。";
        if (!"MySQL".equals(text(instance, "dbType"))
                || !"single-compose".equals(text(map(instance, "environmentConfig"), "deployment")))
            return "自动任务恢复仅支持已识别的单机 Docker Compose / MySQL 环境。";
        if (accepted(latest, "open")) return "";
        if (acceptedInIsolation(latest) && history.stream().anyMatch(task -> "release".equals(text(task, "kind"))
                && text(instance, "id").equals(text(task, "targetId"))
                && text(latest, "id").equals(text(task, "acceptanceTaskId"))
                && accepted(task, "open"))) return "";
        return "最近一次环境变更尚未完成开放验收，请先处理该任务。";
    }

    private static Map<String, Object> latestAcceptanceChange(
            Map<String, Object> instance, List<Map<String, Object>> newestFirst) {
        return newestFirst.stream()
                .filter(task -> text(instance, "id").equals(text(task, "targetId"))
                        && currentDeployment(instance, task)
                        && ACCEPTANCE_KINDS.contains(text(task, "kind"))
                        && !unchangedFailedTarget(task))
                .findFirst().orElse(Map.of());
    }

    private static boolean accepted(Map<String, Object> task, String mode) {
        Map<String, Object> acceptance = map(task, "acceptance");
        return "succeeded".equals(text(task, "state"))
                && mode.equals(text(acceptance, "releaseMode"))
                && !text(acceptance, "completedAt").isBlank();
    }

    private static boolean acceptedInIsolation(Map<String, Object> task) {
        return accepted(task, "isolated") && !"rehearsal".equals(text(task, "restorePurpose"));
    }

    // The migration target's protection copy is a rollback point, even if the
    // version and database identity did not change when JDBC replaced its data.
    private static boolean predatesMigration(Map<String, Object> backup, Map<String, Object> migration) {
        if (migration == null) return false;
        if (text(migration, "targetBackupId").equals(text(backup, "id"))
                || text(migration, "id").equals(text(backup, "taskId"))) return true;
        String point = text(backup, "recoveryPoint");
        String boundary = text(migration, "executionEndedAt");
        if (boundary.isBlank()) boundary = text(migration, "startedAt");
        try {
            return Instant.parse(point.isBlank() ? text(backup, "createdAt") : point)
                    .isBefore(Instant.parse(boundary));
        } catch (java.time.format.DateTimeParseException unknown) {
            return false;
        }
    }

    private static boolean isAcceptedSameHostMigration(Map<String, Object> task) {
        return "migrate".equals(text(task, "kind")) && bool(task, "sameHostMigration")
                && (accepted(task, "open") || acceptedInIsolation(task));
    }

    private static Map<String, Object> latestAccountChange(Map<String, Object> instance,
            List<Map<String, Object>> newestFirst) {
        return newestFirst.stream()
                .filter(item -> text(instance, "id").equals(text(item, "targetId"))
                        && currentDeployment(instance, item)
                        && canReplaceAccounts(item))
                .findFirst().orElse(Map.of());
    }

    private static boolean currentDeployment(Map<String, Object> instance, Map<String, Object> task) {
        return sameTaskDeployment(instance, map(task, "targetInstanceSnapshot"));
    }

    private static boolean sameTaskDeployment(Map<String, Object> instance, Map<String, Object> snapshot) {
        String deployment = text(instance, "deploymentId");
        if (!deployment.equals(text(snapshot, "deploymentId"))) return false;
        // The target may still be installing and may not yet have a database to compare.
        return !deployment.isBlank() || text(snapshot, "databaseIdentity").isBlank()
                || text(snapshot, "databaseIdentity").equals(text(instance, "databaseIdentity"));
    }

    private static boolean canReplaceAccounts(Map<String, Object> task) {
        return bool(task, "dataChanged") && switch (text(task, "kind")) {
            case "install", "migrate" -> true;
            case "restore" -> restoreReplacesAdmin(text(task, "scope"), map(task, "targetInstanceSnapshot"));
            default -> false;
        };
    }

    private static boolean restoreReplacesAdmin(String scope, Map<String, Object> target) {
        return "整体备份".equals(scope) || "数据备份".equals(scope) && ComposeManager.isManagedEnterprise(target);
    }

    private static boolean verifiedPendingMigration(Map<String, Object> task) {
        return "migrate".equals(text(task, "kind")) && "pending_acceptance".equals(text(task, "state"))
                && bool(map(task, "acceptance"), "automatedPassed");
    }

    private List<String> migrationAdminReferences(Map<String, Object> task) {
        if (!verifiedPendingMigration(task) && !accepted(task, "open") && !acceptedInIsolation(task))
            return List.of();
        if (task.containsKey("migratedAdminCredentialRefs"))
            return strings(task.get("migratedAdminCredentialRefs"));
        // A migration that started before this field was added may still have its source backup.
        var source = map(task, "instanceSnapshot");
        String backupId = text(task, "sourceBackupId");
        if (!backupId.isBlank()) {
            var backup = store.find("backups", backupId).orElse(Map.of());
            if (backup.containsKey("localAdminCredentialRefs") && !backup.containsKey("importedAt")
                    && text(task, "id").equals(text(backup, "taskId"))
                    && text(source, "id").equals(text(backup, "instanceId")))
                return strings(backup.get("localAdminCredentialRefs"));
        }
        String ref = bool(source, "hasInitialAdmin") ? text(source, "initialAdminCredentialRef") : "";
        return ref.isBlank() ? List.of() : List.of(ref);
    }

    private List<Map<String, Object>> newestTasks() {
        var tasks = store.list("tasks");
        Collections.reverse(tasks);
        return tasks;
    }

    private List<String> adminReferences(Map<String, Object> instance, Map<String, Object> change,
            List<Map<String, Object>> tasks, boolean allowLegacyBackup) {
        if (instance.containsKey("managedAdminCredentialRefs")
                && Objects.equals(instance.get("managedAdminCredentialBasis"), text(change, "id")))
            return strings(instance.get("managedAdminCredentialRefs"));
        String kind = text(change, "kind");
        if ("restore".equals(kind)) {
            if (change.containsKey("restoredAdminCredentialRefs"))
                return strings(change.get("restoredAdminCredentialRefs"));
            return store.find("backups", text(change, "backupId"))
                    .map(backup -> backupAdminReferences(backup, tasks, allowLegacyBackup)).orElse(List.of());
        }
        if ("migrate".equals(kind)) return migrationAdminReferences(change);
        String reference = bool(instance, "hasInitialAdmin") ? text(instance, "initialAdminCredentialRef") : "";
        return reference.isBlank() ? List.of() : List.of(reference);
    }

    private List<String> backupAdminReferences(Map<String, Object> backup,
            List<Map<String, Object>> tasks, boolean allowLegacy) {
        if ("资源备份".equals(text(backup, "scope")) || !text(backup, "importedAt").isBlank()) return List.of();
        if (backup.containsKey("localAdminCredentialRefs")) return strings(backup.get("localAdminCredentialRefs"));
        String producer = text(backup, "taskId");
        if (!allowLegacy || producer.isBlank()) return List.of();
        for (int index = 0; index < tasks.size(); index++) {
            var task = tasks.get(index);
            if (!producer.equals(text(task, "id"))) continue;
            for (String field : List.of("instanceSnapshot", "targetInstanceSnapshot")) {
                var snapshot = map(task, field);
                if (!snapshot.isEmpty() && text(backup, "instanceId").equals(text(snapshot, "id"))
                        && text(backup, "deploymentId").equals(text(snapshot, "deploymentId"))) {
                    var earlier = tasks.subList(index + 1, tasks.size());
                    return adminReferences(snapshot, latestAccountChange(snapshot, earlier), earlier, false);
                }
            }
            break;
        }
        return List.of();
    }

    private static String migrationPortError(Map<String, Object> command, Map<String, Object> expected,
            Map<String, Object> actual) {
        String port = text(expected, "port");
        if (!command.containsKey("migrationAccess") || port.isBlank() || port.equals(text(actual, "port"))) return "";
        return "确认的端口 " + port + " 与目标实际配置 " + text(actual, "port")
                + " 不一致，请核对目标配置后重新确认。";
    }

    private static boolean rehearsalTarget(Map<String, Object> instance) {
        return "rehearsal".equals(text(instance, "environmentPurpose")) || "演练".equals(text(instance, "tag"));
    }

    private static void normalizeHealth(Map<String, Object> instance) {
        Object report = instance.get("healthReport");
        Object checks = report instanceof Map<?, ?> r ? r.get("checks") : report;
        if (text(instance, "lastCheck").isBlank() || !(checks instanceof List<?> rows) || rows.isEmpty()) {
            instance.remove("healthReport");
            instance.remove("lastCheck");
            instance.put("health", "未检查");
        }
    }

    private static boolean releaseCandidate(Map<String, Object> instance) {
        return "isolated".equals(text(instance, "accessMode"))
                && Set.of("隔离运行", "运行中").contains(text(instance, "status"))
                && "MySQL".equals(text(instance, "dbType"))
                && "single-compose".equals(text(map(instance, "environmentConfig"), "deployment"))
                && bool(instance, "isolationSupported") && !bool(instance, "recoveryRequired")
                && !rehearsalTarget(instance);
    }

    private static void preserveIsolatedStatus(Map<String, Object> instance) {
        if ("isolated".equals(text(instance, "accessMode")) && "运行中".equals(text(instance, "status")))
            instance.put("status", "隔离运行");
    }

    private Map<String, Object> requireReleaseAcceptance(Map<String, Object> instance) {
        List<Map<String, Object>> history = store.list("tasks");
        Collections.reverse(history);
        var latest = latestAcceptanceChange(instance, history);
        if (!releaseCandidate(instance) || !acceptedInIsolation(latest))
            throw conflict("仅支持开放已完成验收、正在隔离运行且无需恢复的正式实例。");
        return latest;
    }

    public synchronized Map<String, Object> openAccess(String id, Map<String, Object> request) {
        var instance = requireUnlocked(id);
        if (!text(instance, "name").equals(required(request, "confirmTargetName"))
                || !request.containsKey("instanceRevision")
                || number(request, "instanceRevision") != number(instance, "revision"))
            throw conflict("目标实例或配置已变化，请重新打开并确认实例名称。");
        var basis = requireReleaseAcceptance(instance);
        return publicRecord(queue(obj("kind", "release", "sourceId", id, "targetId", id,
                "acceptanceTaskId", text(basis, "id"), "instanceRevision", number(instance, "revision")), List.of()));
    }

    private Map<String, Object> verifyReleaseIdentity(String id, Map<String, Object> target) throws Exception {
        beginStage(id, RELEASE_IDENTITY_STAGE, 5);
        var task = store.get("tasks", id);
        var basis = requireReleaseAcceptance(target);
        if (!text(basis, "id").equals(text(task, "acceptanceTaskId"))
                || number(map(task, "command"), "instanceRevision") != number(target, "revision"))
            throw conflict("实例或验收记录已变化，请重新确认。");
        var actual = execution.inspect(target, secrets(target)).instance();
        if (!versionMatches(target, actual)
                || List.of("arch", "hostIdentity", "databaseIdentity", "composeProject", "dbName", "port").stream()
                        .anyMatch(key -> text(target, key).isBlank() || !text(target, key).equals(text(actual, key))))
            throw conflict("实例的服务器、数据库或 Compose 项目身份已变化，已停止开放访问。");
        updateCurrentStage(id, "已核对服务器、Compose 项目、版本和元数据库身份。", true);
        return basis;
    }

    private void requireAutomationSnapshot(Map<String, Object> command, Map<String, Object> actual) {
        if (!text(command, "automationSnapshot").equals(text(actual, "snapshot")))
            throw conflict("自动任务清单或运行状态已变化，请刷新并重新预检查。");
        List<String> selected = strings(command.get("selectedJobs"));
        long available = maps(actual.get("jobs")).stream()
                .filter(row -> selected.contains(text(row, "id")) && bool(row, "available")).count();
        if (available != selected.size()) throw conflict("所选任务已停用、不存在或不支持恢复，请刷新清单。");
    }

    public Map<String, Object> service(String id, Map<String, Object> request) throws Exception {
        if (!Set.of("start", "stop").contains(text(request, "action")))
            throw bad("服务操作只能为 start 或 stop。");
        Map<String, Object> command =
                obj("kind", "service", "sourceId", id, "action", request.get("action"));
        return submitAfterCheck(command);
    }

    private List<Map<String, Object>> acceptanceHealth(Map<String, Object> task,
            Map<String, Object> target, ExecutionService.CheckProgress progress) throws Exception {
        String kind = text(task, "kind");
        if (acceptedInIsolation(task)) {
            // The accepted scope is retained even after its original protection backup expires.
            boolean registryExpected = maps(map(task, "acceptance").get("checks")).stream()
                    .filter(check -> "plugins".equals(text(check, "code")))
                    .findFirst()
                    .map(check -> check.containsKey("registryPresent") ? bool(check, "registryPresent")
                            : !ExecutionService.NO_PLUGIN_REGISTRY_DETAIL.equals(text(check, "detail")))
                    .orElse(!"install".equals(kind));
            return execution.acceptanceHealth(target, secrets(target), registryExpected, progress);
        }
        Optional<Boolean> expected = Optional.empty();
        if ("restore".equals(kind)) {
            String backup = text(map(task, "command"), "backupId");
            expected = execution.backupPluginRegistry(store.get("backups", backup));
        }
        if (expected.isEmpty() && !text(task, "targetBackupId").isBlank())
            expected = execution.backupPluginRegistry(store.get("backups", text(task, "targetBackupId")));
        boolean required = "migrate".equals(kind) || "plugin".equals(kind)
                || expected.orElse(!"install".equals(kind));
        return execution.acceptanceHealth(target, secrets(target), required, progress);
    }

    private List<Map<String, Object>> runAcceptanceChecks(String id, Map<String, Object> target,
            String title, int milestone) throws Exception {
        return runAcceptanceChecks(id, target, store.get("tasks", id), title, milestone);
    }

    private List<Map<String, Object>> runAcceptanceChecks(String id, Map<String, Object> target,
            Map<String, Object> basis, String title, int milestone) throws Exception {
        beginStage(id, title, milestone);
        updateTask(id, obj("liveChecks", List.of(), "currentCheck", ""));
        var progress = taskChecks(id);
        var observed = new ArrayList<>(acceptanceHealth(basis, new LinkedHashMap<>(target), progress));
        if ("migrate".equals(text(basis, "kind"))
                && (basis.containsKey("migrationExcelRuntimeCheck") || !acceptedInIsolation(basis))) {
            progress.start("Excel / CSV 引擎查询");
            var excel = execution.migrationExcelHealth(target, secrets(target));
            observed.add(excel);
            progress.result(excel);
        }
        List<Map<String, Object>> results = normalizedChecks(observed)
                .stream().map(CheckGuidance::apply).toList();
        if (passed(results)) updateCurrentStage(id, "运行核验通过。", true);
        else markStageFailed(id, results.stream()
                .filter(row -> "blocked".equals(text(row, "status")))
                .map(OperationsService::checkDescription)
                .filter(reason -> !reason.isBlank())
                .findFirst().orElse("运行核验未返回通过结果。"));
        updateTask(id, obj("currentCheck", ""));
        return results;
    }

    private Map<String, Object> checkedAcceptance(Map<String, Object> task, List<Map<String, Object>> checks) {
        Map<String, Object> acceptance = new LinkedHashMap<>(map(task, "acceptance"));
        acceptance.putAll(obj("checks", checks, "automatedPassed", passed(checks),
                "checkedAt", now(), "releaseConfirmed", false));
        return acceptance;
    }

    public synchronized Map<String, Object> acceptanceCheck(String id) {
        Map<String, Object> task = store.get("tasks", id);
        requirePending(task);
        Map<String, Object> target = store.get("instances", text(task, "targetId"));
        task.putAll(obj("state", "checking_acceptance", "status", "执行中", "error", "",
                "currentStage", "", "currentCheck", "", "progress", 0, "acceptance", checkedAcceptance(task, List.of())));
        store.put("tasks", id, task);
        try {
            executor.submit(() -> {
                try {
                    var checks = runAcceptanceChecks(id, target,
                            hasInstallAccessPlan(task) ? INSTALL_CHECK_STAGE : AUTOMATED_ACCEPTANCE_STAGE, 95);
                    updateTask(id, obj("state", "pending_acceptance", "status", "待验收", "progress", 100,
                            "liveChecks", List.of(), "acceptance", checkedAcceptance(task, checks)));
                } catch (Exception failure) {
                    String reason = safeError(failure, map(task, "command"));
                    markStageFailed(id, reason);
                    updateTask(id, obj("state", "pending_acceptance", "status", "待验收",
                            "currentCheck", "", "error", reason));
                }
            });
        } catch (RejectedExecutionException busy) {
            updateTask(id, obj("state", "pending_acceptance", "status", "待验收"));
            throw conflict("任务队列已满，请稍后重试。");
        }
        return publicRecord(task);
    }

    public Map<String, Object> abortAcceptance(String id, Map<String, Object> input)
            throws Exception {
        Map<String, Object> task, target;
        synchronized (this) {
            task = store.get("tasks", id);
            requirePending(task);
            target = store.get("instances", text(task, "targetId"));
            if (!text(target, "name").equals(text(input, "confirmTargetName")))
                throw bad("请输入完整目标实例名称以确认操作。");
            if (bool(task, "v2ComponentUpgrade")) {
                var rollbackTask = task;
                updateTask(id, obj("state", "aborting", "status", "执行中", "activityStartedAt", now(), "error", ""));
                beginStage(id, UPGRADE_ROLLBACK_STAGE, 95);
                try {
                    executor.submit(() -> finishUpgradeRollback(id, rollbackTask, target));
                } catch (RejectedExecutionException busy) {
                    store.put("tasks", id, task);
                    throw conflict("任务队列已满，请稍后重试。");
                }
                return publicRecord(store.get("tasks", id));
            }
            updateTask(id, obj("state", "aborting", "status", "终止中", "activityStartedAt", now()));
            beginStage(id, ABORT_ACCEPTANCE_STAGE, 95);
        }
        try {
            execution.service(target, secrets(target), false, true, line -> appendLog(id, line));
            updateCurrentStage(id, "已停止目标应用。", true);
            synchronized (this) {
                task = store.get("tasks", id);
                setInstance(
                        target,
                        obj(
                                "status",
                                "已停止",
                                "accessMode",
                                "isolated",
                                "automation",
                                pausedAutomation()));
                task.put("state", "failed");
                task.put("status", "失败");
                task.put("endedAt", now());
                task.put("failureStage", "业务验收已终止");
                task.put("error", "管理员已停止目标并终止验收，未自动回滚。"
                        + (bool(task, "sameHostMigration") ? "目标保护备份可导出。请核对新 V3，或卸载后重试。"
                            : !text(task, "targetBackupId").isBlank()
                                ? "本任务的目标保护备份已保留，可从该备份发起恢复。" : "请核对环境后重新准备目标。")
                        + ("migrate".equals(text(task, "kind")) ? "源V2数据保留，应用不会自动重启。" : ""));
                task.put("duration", duration(task));
                setInstance(target, obj("recoveryRequired", bool(task, "dataChanged")));
                store.put("tasks", id, task);
                return publicRecord(task);
            }
        } catch (Exception error) {
            if (uncertainCompletion(error)) {
                markReconciliationRequired(
                        id, error, "abort_interrupted", "终止验收的远端停服命令未能确认结束，不能直接重试变更。");
                throw conflict("远端命令结束状态待确认；请先完成现场核查，再处理失败恢复。");
            }
            markStageFailed(id, "目标停服未确认。");
            setInstance(target, obj("status", "状态待确认", "accessMode", "unknown"));
            updateTask(
                    id,
                    obj(
                            "state",
                            "pending_acceptance",
                            "status",
                            "待验收",
                            "error",
                            "目标停服未确认，验收终止未完成；实例仍锁定，请核对容器状态后重试。"));
            throw conflict("目标停服未确认，验收终止未完成；实例仍锁定，请核对容器状态后重试。");
        }
    }

    private void finishUpgradeRollback(String id, Map<String, Object> task, Map<String, Object> target) {
        try {
            recoverV2ComponentUpgrade(task, line -> appendLog(id, line));
            updateCurrentStage(id, "已回退到升级前的版本和数据，并保持隔离。", true);
            updateTask(id, obj("state", "failed", "status", "失败", "endedAt", now(), "duration", duration(task),
                    "failureStage", "业务验收已终止", "error", "已终止升级验收并恢复旧版本和整体备份。"));
        } catch (Exception failure) {
            String reason = safeError(failure, map(task, "command"));
            markStageFailed(id, reason);
            if (uncertainCompletion(failure)) {
                markReconciliationRequired(id, failure, "abort_interrupted", "回退命令结束状态待确认，请先核查现场。");
                return;
            }
            setInstance(target, obj("status", "状态待确认", "accessMode", "unknown", "recoveryRequired", true));
            updateTask(id, obj("state", "pending_acceptance", "status", "待验收",
                    "acceptance", checkedAcceptance(task, List.of()), "error", "未完成回退。" + reason));
        }
    }

    /**
     * The administrator verifies OS processes and database sessions on site. The platform only
     * verifies its observable application state; it does not claim to enumerate every remote child.
     */
    public Map<String, Object> reconcile(String id, Map<String, Object> input) throws Exception {
        Map<String, Object> task;
        List<Map<String, Object>> endpoints;
        synchronized (this) {
            task = store.get("tasks", id);
            if (!"reconciliation_required".equals(text(task, "state")))
                throw conflict("该任务当前不需要现场核查，不能使用此入口解锁。");
            if (!Boolean.TRUE.equals(input.get("remoteProcessesStopped")))
                throw bad("请先在现场核对并终止本任务遗留的远端进程及SQL，再明确确认。");
            String targetId = text(task, "targetId");
            Map<String, Object> target =
                    targetId.isBlank()
                            ? map(task, "targetInstanceSnapshot")
                            : store.get("instances", targetId);
            String targetName = text(target, "name");
            if (targetName.isBlank()) targetName = text(task, "targetName");
            if (targetName.isBlank() || !targetName.equals(text(input, "confirmTargetName")))
                throw bad("请输入完整目标实例名称以确认本次现场核查。");
            endpoints = reconciliationEndpoints(task);
            task.put("state", "reconciling");
            task.put("status", "核查中");
            task.put(
                    "reconciliation",
                    obj(
                            "status",
                            "checking",
                            "administrator",
                            "admin",
                            "remoteProcessesStopped",
                            true,
                            "confirmedAt",
                            now(),
                            "statement",
                            "管理员已在现场核对遗留进程和 SQL；平台将核查相关应用的停止状态。"));
            store.put("tasks", id, task);
            beginStage(id, RECONCILE_STAGE, 95);
        }
        List<Map<String, Object>> observations = new ArrayList<>();
        boolean release = "release".equals(text(task, "kind"));
        boolean sourceStopAttempted = "migrate".equals(text(task, "kind")) && bool(task, "sameHostMigration")
                && maps(task.get("stages")).stream().anyMatch(stage ->
                        STOP_SOURCE_MYSQL_STAGE.equals(text(stage, "title")) && !text(stage, "startedAt").isBlank());
        try {
            for (Map<String, Object> endpoint : endpoints) {
                boolean checkDatabaseState = bool(endpoint, "migrationDatabaseStopped")
                        || sourceStopAttempted && text(endpoint, "id").equals(text(task, "instanceId"));
                ExecutionService.Inspection inspected = checkDatabaseState
                        ? execution.verifyStoppedMigrationSource(endpoint, secrets(endpoint))
                        : text(endpoint, "databaseIdentity").isBlank()
                                ? execution.inspect(endpoint, secrets(endpoint))
                                : execution.inspectRecoveryTarget(endpoint, secrets(endpoint));
                Map<String, Object> actual = inspected.instance();
                boolean stopped = "已停止".equals(text(actual, "status"));
                var observation = obj(
                                "instanceId",
                                endpoint.get("id"),
                                "instanceName",
                                endpoint.get("name"),
                                "host",
                                endpoint.get("host"),
                                "status",
                                stopped ? "passed" : "blocked",
                                "applicationState",
                                actual.get("status"),
                                "checkedAt",
                                now());
                if (checkDatabaseState) observation.put("migrationDatabaseStopped", bool(actual, "migrationDatabaseStopped"));
                observations.add(observation);
                if (!stopped)
                    throw conflict(
                            "平台检查发现 " + text(endpoint, "name") + " 的应用尚未停止。实例锁保留，请完成现场处理后重新核查。");
                if (release) execution.verifyServicesStopped(actual, secrets(endpoint));
            }
            synchronized (this) {
                task = store.get("tasks", id);
                if (!"reconciling".equals(text(task, "state"))) throw conflict("核查状态已变化，未解除实例锁。");
                updateCurrentStage(id, "已核对相关实例的应用停止状态。", true);
                task = store.get("tasks", id);
                Map<String, Object> reconciliation =
                        new LinkedHashMap<>(map(task, "reconciliation"));
                reconciliation.put("status", "resolved");
                reconciliation.put("applicationChecks", observations);
                reconciliation.put("completedAt", now());
                task.put("reconciliation", reconciliation);
                task.put("state", "failed");
                task.put("status", "失败");
                task.put("endedAt", now());
                task.put("error", "现场核查完成，相关应用已停止，实例锁已解除。"
                        + (endpoints.stream().anyMatch(endpoint -> !text(endpoint, "stagedMysqlContainer").isBlank())
                                ? "新部署未完成，已保留安装目录和内置数据库。"
                                : !text(task, "targetBackupId").isBlank() && bool(task, "dataChanged")
                                ? "可从本任务的目标保护备份还原。"
                                : "需要继续操作时，请重新提交任务。"));
                task.put("duration", duration(task));
                var stoppedInstances = new ArrayList<Map<String, Object>>();
                if (release) {
                    var instance = store.get("instances", text(task, "targetId"));
                    instance.putAll(obj("status", "已停止", "accessMode", "isolated", "automation", pausedAutomation()));
                    stoppedInstances.add(instance);
                } else {
                    for (var observation : observations) {
                        var instance = store.get("instances", text(observation, "instanceId"));
                        instance.put("status", "已停止");
                        if (observation.containsKey("migrationDatabaseStopped"))
                            instance.put("migrationDatabaseStopped", observation.get("migrationDatabaseStopped"));
                        var before = map(task, "instanceSnapshot");
                        String mode = text(before, "accessMode");
                        // Backup and service only use the existing policy. An isolated start
                        // must reapply and verify it when the application is started again.
                        if (Set.of("backup", "service").contains(text(task, "kind"))
                                && !bool(task, "dataChanged")
                                && text(instance, "id").equals(text(before, "id"))
                                && text(instance, "deploymentId").equals(text(before, "deploymentId"))
                                && Set.of("isolated", "open").contains(mode)) {
                            instance.putAll(obj("accessMode", mode, "automation", pausedAutomation(), "automationCheckedAt", ""));
                        }
                        stoppedInstances.add(instance);
                    }
                }
                store.saveInstancesAndTask(stoppedInstances, task);
                return publicRecord(task);
            }
        } catch (Exception error) {
            boolean interrupted = Thread.interrupted() || hasInterruptCause(error);
            try {
                synchronized (this) {
                    markStageFailed(id, "现场核查未通过，实例锁保留。");
                    task = store.get("tasks", id);
                    Map<String, Object> reconciliation =
                            new LinkedHashMap<>(map(task, "reconciliation"));
                    reconciliation.put("status", "blocked");
                    reconciliation.put("applicationChecks", observations);
                    reconciliation.put("lastCheckedAt", now());
                    task.put("reconciliation", reconciliation);
                    task.put("state", "reconciliation_required");
                    task.put("status", "状态待确认");
                    task.put("error", "尚未确认相关应用均已停止，实例仍锁定。请核对现场进程、SQL 和连接后重试。");
                    store.put("tasks", id, task);
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            throw conflict("现场核查未通过，实例锁继续保留；请确认两端应用停止且连接可读后重试。");
        }
    }

    private List<Map<String, Object>> reconciliationEndpoints(Map<String, Object> task) {
        Set<String> ids = operationIds(map(task, "command"));
        for (String key : List.of("instanceId", "targetId"))
            if (!text(task, key).isBlank()) ids.add(text(task, key));
        if (ids.isEmpty()) throw conflict("任务缺少明确的环境记录，无法核查应用状态，实例锁未解除。");
        List<Map<String, Object>> endpoints = new ArrayList<>();
        for (String instanceId : ids) endpoints.add(store.get("instances", instanceId));
        return endpoints;
    }

    private synchronized void markReconciliationRequired(
            String id, Exception failure, String reason, String context) {
        boolean interrupted = Thread.interrupted() || hasInterruptCause(failure);
        try {
            Map<String, Object> task = store.get("tasks", id);
            task.put("state", "reconciliation_required");
            task.put("status", "状态待确认");
            task.put("interruptedAt", now());
            task.remove("endedAt");
            task.put("failureStage", text(task, "currentStage"));
            task.put("uncertaintyReason", reason);
            String detail = failure == null ? "" : safeError(failure, map(task, "command")) + " ";
            task.put(
                    "error",
                    detail
                            + context
                            + " 实例仍锁定。请在现场核对并终止遗留进程及 SQL，再通过核查入口确认相关应用已停止。");
            Map<String, Object> acceptance = new LinkedHashMap<>(map(task, "acceptance"));
            if (!acceptance.isEmpty()) {
                acceptance.put("automatedPassed", false);
                acceptance.put("releaseConfirmed", false);
                task.put("acceptance", acceptance);
            }
            finishStage(task, "unknown", detail + context);
            Set<String> ids = operationIds(map(task, "command"));
            for (String key : List.of("instanceId", "targetId"))
                if (!text(task, key).isBlank()) ids.add(text(task, key));
            var affected = new ArrayList<Map<String, Object>>();
            for (String instanceId : ids)
                store.find("instances", instanceId).ifPresent(instance -> {
                    instance.putAll(obj("status", "状态待确认", "accessMode", "unknown",
                            "recoveryRequired", bool(instance, "recoveryRequired")
                                    || instanceId.equals(text(task, "targetId")) && bool(task, "dataChanged")));
                    affected.add(instance);
                });
            store.saveInstancesAndTask(affected, task);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static boolean readOnlyStage(Map<String, Object> task) {
        if (bool(task, "dataChanged") || bool(task, "deploymentStarted")) return false;
        String stage = text(task, "currentStage");
        var command = map(task, "command");
        return switch (text(task, "kind")) {
            case "upgrade" -> Set.of(UPGRADE_TARGET_RECHECK, UPGRADE_PLUGINS_RECHECK,
                    UPGRADE_ROLLBACK_RECHECK, UPGRADE_SPACE_RECHECK, SERVICE_SNAPSHOT).contains(stage);
            case "plugin" -> PLUGIN_TARGET_RECHECK.equals(stage) || SERVICE_SNAPSHOT.equals(stage);
            case "restore" -> (RESTORE_TARGET_RECHECK.equals(stage) || SERVICE_SNAPSHOT.equals(stage))
                    && !text(command, "targetId").isBlank();
            case "migrate" -> MIGRATION_ENDPOINT_RECHECK.equals(stage)
                    && !bool(task, "sameHostMigration") && !sameHostMigration(command);
            case "backup" -> BACKUP_RECHECK.equals(stage);
            case "automation" -> AUTOMATION_RECHECK.equals(stage) && !bool(task, "automationChangeStarted");
            default -> false;
        };
    }

    private static boolean unchangedFailedTarget(Map<String, Object> task) {
        return "failed".equals(text(task, "state")) && !bool(task, "dataChanged") && !bool(task, "deploymentStarted")
                && map(task, "reconciliation").isEmpty() && text(task, "serviceRecoveryError").isBlank()
                && (readOnlyStage(task) || bool(task, "targetUnchanged")
                        || bool(task, "targetServiceRecovered") || bool(task, "upgradeServiceRecovered"));
    }

    private static boolean hasExecutionEvidence(Map<String, Object> task) {
        if (bool(task, "dataChanged")
                || !text(task, "startedAt").isBlank()
                || number(task, "progress") > 0) return true;
        return maps(task.get("stages")).stream()
                .anyMatch(
                        stage ->
                                !text(stage, "startedAt").isBlank()
                                        || Set.of("running", "passed", "failed", "unknown")
                                                .contains(text(stage, "status")));
    }

    private static boolean hasInterruptCause(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause())
            if (cause instanceof InterruptedException
                    || cause instanceof java.nio.channels.ClosedByInterruptException) return true;
        return false;
    }

    public synchronized Map<String, Object> saveAcceptance(String id, Map<String, Object> input) {
        Map<String, Object> task = store.get("tasks", id);
        requirePending(task);
        Map<String, Object> previous = map(task, "acceptance"),
                acceptance = new LinkedHashMap<>(previous);
        Map<String, Object> manual = new LinkedHashMap<>();
        Map<String, Object> incoming = map(input, "manual");
        for (String key : List.of("login", "dashboard", "connections", "entry"))
            manual.put(key, bool(incoming, key));
        String mode = text(input, "releaseMode");
        if (!Set.of("open", "isolated").contains(mode)) mode = "isolated";
        if (task.containsKey("migrationAccess") && !mode.equals(text(task, "migrationAccess")))
            throw conflict("请按迁移前确认的访问方式完成业务验收。");
        if (hasInstallAccessPlan(task) && "open".equals(mode) && !"open".equals(text(task, "installAccess")))
            throw conflict("安装时选择了保持隔离。完成核验后可在实例管理中开放访问。");
        Map<String, Object> automation = new LinkedHashMap<>(pausedAutomation());
        for (String key : List.of("sync", "reports", "alerts"))
            automation.put(key, bool(map(input, "automation"), key));
        boolean changed =
                !Objects.equals(previous.get("manual"), manual)
                        || !Objects.equals(previous.get("releaseMode"), mode)
                        || !Objects.equals(previous.get("automation"), automation)
                        || !Objects.equals(previous.get("notes"), text(input, "notes"));
        acceptance.put("manual", manual);
        acceptance.put(
                "notes",
                text(input, "notes").substring(0, Math.min(text(input, "notes").length(), 4000)));
        acceptance.put("releaseMode", mode);
        acceptance.put("automation", automation);
        acceptance.put("releaseConfirmed", !changed && bool(input, "releaseConfirmed"));
        task.put("acceptance", acceptance);
        store.put("tasks", id, task);
        return publicRecord(task);
    }

    public synchronized Map<String, Object> finishAcceptance(String id, Map<String, Object> input) {
        Map<String, Object> task = store.get("tasks", id);
        requirePending(task);
        boolean installRetry = hasInstallAccessPlan(task);
        Map<String, Object> acceptance = new LinkedHashMap<>(map(task, "acceptance"));
        if (input != null) {
            String mode = text(input, "releaseMode");
            if (!Set.of("open", "isolated").contains(mode) || !bool(input, "confirmRelease"))
                throw bad("请明确确认验收后的访问策略。");
            acceptance.putAll(obj("releaseMode", mode, "releaseConfirmed", true));
        }
        if (!bool(acceptance, "releaseConfirmed") || (!installRetry && !bool(acceptance, "automatedPassed")))
            throw conflict("请先通过运行核验，并确认访问策略。");
        if ("rehearsal".equals(text(task, "restorePurpose")) && "open".equals(text(acceptance, "releaseMode")))
            throw conflict("恢复演练必须保持隔离。");
        if (map(acceptance, "automation").values().stream().anyMatch(Boolean.TRUE::equals))
            throw conflict("请先完成验收并开放访问，再从自动任务入口逐项恢复。");
        Map<String, Object> target = store.get("instances", text(task, "targetId"));
        var pendingTask = new LinkedHashMap<>(task);
        boolean open = "open".equals(text(acceptance, "releaseMode"));
        // A planned release may fall back to isolation, never the reverse. Recheck in the worker
        // under the same task lock before any switch.
        if (installRetry || task.containsKey("migrationAccess")) {
            String plan = text(task, installRetry ? "installAccess" : "migrationAccess");
            if (input == null || open && (!"open".equals(plan) || rehearsalTarget(target)))
                throw conflict(installRetry ? "请确认安装时选择的访问方式。"
                        : "请按迁移前选择的方式完成业务验收。隔离实例可稍后在实例管理中开放访问。");
            if (!"待验收".equals(text(target, "status")) || !"isolated".equals(text(target, "accessMode"))
                    || !currentDeployment(target, task))
                throw conflict("目标部署或隔离状态已变化，请先核对实例状态。");
        }
        var stages = new ArrayList<Map<String, Object>>();
        for (var stage : maps(task.get("stages"))) stages.add(new LinkedHashMap<>(stage));
        var acceptanceTitles = acceptanceStageTitles(task, open);
        // Rebuild unstarted steps in execution order if an operator falls back to isolation.
        var alternativeTitles = acceptanceStageTitles(task, !open);
        stages.removeIf(stage -> "pending".equals(text(stage, "status"))
                && (alternativeTitles.contains(text(stage, "title")) || acceptanceTitles.contains(text(stage, "title"))));
        stages.stream().filter(stage -> ACCEPTANCE_DECISION_STAGE.equals(text(stage, "title"))
                        || MIGRATION_ACCEPTANCE_STAGE.equals(text(stage, "title")))
                .filter(stage -> !"passed".equals(text(stage, "status")))
                .forEach(stage -> {
                    startStage(task, stage);
                    recordStageEnd(task, stage, "passed", task.containsKey("migrationAccess")
                            ? (open ? "已确认业务验收，复核通过后开放 V3 业务访问。" : "已确认业务验收，V3 保持隔离。") : "");
                });
        for (String title : acceptanceTitles)
            if (stages.stream().noneMatch(stage -> title.equals(text(stage, "title"))))
                stages.add(obj("title", title, "status", "pending"));
        task.put("stages", stages);
        task.putAll(obj("state", "accepting", "status", "执行中", "error", "", "currentStage", "",
                "currentCheck", "", "progress", 0, "acceptance", acceptance));
        store.put("tasks", id, task);
        try {
            executor.submit(() -> executeAcceptance(id, target));
        } catch (RejectedExecutionException busy) {
            store.put("tasks", id, pendingTask);
            throw conflict("任务队列已满，请稍后重试。");
        }
        return publicRecord(task);
    }

    private void executeAcceptance(String id, Map<String, Object> target) {
        Map<String, Object> task = store.get("tasks", id);
        Map<String, Object> acceptance = map(task, "acceptance");
        boolean standalone = "release".equals(text(task, "kind"));
        boolean install = hasInstallAccessPlan(task);
        boolean accessChangeStarted = false;
        ExecutionService.DectlChange dectlChange = null;
        try {
            boolean open = "open".equals(text(acceptance, "releaseMode"));
            var basis = standalone ? verifyReleaseIdentity(id, target) : task;
            var latest = runAcceptanceChecks(id, target, basis,
                    install ? INSTALL_CHECK_STAGE : RELEASE_CHECK_STAGE, install ? 95 : 10);
            var checked = checkedAcceptance(task, latest);
            checked.put("releaseConfirmed", passed(latest));
            updateTask(id, obj("acceptance", checked, "liveChecks", List.of()));
            if (install && latest.isEmpty()) throw conflict("未收到运行核验结果，请重新核验。");
            if (!passed(latest)) throw conflict(install ? firstBlocked(latest) : "运行条件已变化，请检查未通过项。");
            accessChangeStarted = open;
            stage(id, open ? RELEASE_SWITCH_STAGE : RETAIN_ISOLATION_STAGE, install ? 98 : 70,
                    open ? "业务入口已开放，自动任务继续待机。" : "已确认业务入口保持关闭。",
                    () -> execution.release(target, secrets(target), open, line -> {
                        updateCurrentStage(id, line, false);
                        appendLog(id, line);
                    }));
            if (open && "migrate".equals(text(basis, "kind"))) {
                stage(id, VERIFY_MIGRATED_EXCEL_STAGE, 90, () -> {
                    var excel = execution.migrationExcelHealth(target, secrets(target));
                    if (!passed(List.of(excel))) throw conflict(text(excel, "detail"));
                    appendLog(id, text(excel, "detail"));
                });
            }
            if (switchDectlAfterMigration(task)) {
                var source = store.get("instances", text(basis, "instanceId"));
                if (bool(task, "sameHostMigration")) {
                    stage(id, STOP_SOURCE_MYSQL_STAGE, 96, "V2 应用和内置 MySQL 均已停止，原数据保留。", () -> {
                        execution.stopMigrationSourceDatabase(source, secrets(source));
                        setInstance(source, obj("status", "已停止", "migrationDatabaseStopped", true,
                                "automation", pausedAutomation()));
                    });
                }
                // Last host mutation. Commit its result together with the accepted deployment.
                beginStage(id, SWITCH_DECTL_STAGE, 99);
                dectlChange = execution.switchMigrationDectl(source, target, secrets(target));
            }
            synchronized (this) {
                task = store.get("tasks", id);
                if (dectlChange != null)
                    finishStage(task, "passed", "已核对全局 dectl 指向本次迁移的 V3。");
                acceptance = new LinkedHashMap<>(map(task, "acceptance"));
                acceptance.put("completedAt", now());
                task.put("acceptance", acceptance);
                task.put("state", "succeeded");
                task.put("status", "成功");
                task.put("endedAt", now());
                task.put("duration", duration(task));
                task.put("progress", 100);
                task.put("accessMode", open ? "open" : "isolated");
                var instance = store.get("instances", text(target, "id"));
                instance.putAll(obj(
                                "status",
                                open ? "运行中" : "隔离运行",
                                "accessMode",
                                open ? "open" : "isolated",
                                "automation",
                                pausedAutomation(),
                                "health",
                                "未检查"));
                instance.remove("lastCheck");
                instance.remove("healthReport");
                store.saveInstanceAndTask(instance, task);
                return;
            }
        } catch (Exception error) {
            if (dectlChange != null && dectlChange != ExecutionService.DectlChange.CURRENT) {
                try {
                    execution.undoMigrationDectl(target, secrets(target), dectlChange);
                } catch (Exception restoreFailure) {
                    markReconciliationRequired(id, restoreFailure, "dectl_restore_interrupted",
                            "验收结果未能保存，恢复原 dectl 指向未确认。请核对主机上的 dectl 后再处理。");
                    return;
                }
            }
            String failedStage = text(store.get("tasks", id), "currentStage");
            boolean dectlFailed = SWITCH_DECTL_STAGE.equals(failedStage);
            if (dectlFailed && dectlChange == null
                    && (error instanceof ExecutionService.DectlUnconfirmed || uncertainCompletion(error))) {
                markReconciliationRequired(id, error, "dectl_switch_interrupted",
                        "请在同机迁移的服务器上用 dectl version 核对版本，并确认两端服务状态。");
                return;
            }
            String failureDetail = dectlChange == null ? safeError(error, map(task, "command"))
                    : switch (dectlChange) {
                        case CREATED -> "验收结果保存失败，已撤销本次新建的全局 dectl。";
                        case REPLACED -> "验收结果保存失败，已将全局 dectl 恢复至原 V2。";
                        case CURRENT -> "验收结果保存失败。全局 dectl 原本已指向 V3，保持不变。";
                    };
            markStageFailed(id, failureDetail);
            updateTask(id, obj("currentCheck", ""));
            boolean sourceStopFailed = STOP_SOURCE_MYSQL_STAGE.equals(failedStage);
            if (sourceStopFailed && uncertainCompletion(error)) {
                markReconciliationRequired(id, error, "source_stop_interrupted",
                        "无法确认原 V2 内置 MySQL 是否已停止，源端和目标端都需要现场核查。");
                return;
            }
            if (accessChangeStarted && uncertainCompletion(error)) {
                markReconciliationRequired(
                        id, error, "release_interrupted", "验收访问策略切换的远端命令未能确认结束，不能并发执行重新隔离或还原。");
                return;
            }
            String recovery = install ? "安装核验未通过，未执行开放操作。" + safeError(error, map(task, "command"))
                    : standalone ? "开放前核验未通过，访问策略未变更。" : "实际验收检查未通过，访问策略未变更。";
            if (accessChangeStarted) {
                try {
                    stage(id, "重新隔离并核验运行状态", install ? 99 : 85, "已恢复隔离环境。",
                            () -> execution.service(target, secrets(target), true, true, line -> {
                                updateCurrentStage(id, line, false);
                                appendLog(id, line);
                            }));
                    setInstance(
                            target,
                            obj(
                                    "status",
                                    standalone ? "隔离运行" : "待验收",
                                    "accessMode",
                                    "isolated",
                                    "automation",
                                    pausedAutomation()));
                    recovery = standalone ? "开放访问失败，已恢复并核验隔离运行。"
                            : install ? "开放访问失败，已恢复隔离运行。" + safeError(error, map(task, "command"))
                            : dectlFailed ? "V3 已恢复隔离，处理后可重新验收。"
                            : "访问策略切换失败，已重新验证隔离启动；请重新验收。";
                } catch (Exception isolationFailure) {
                    markStageFailed(id, "重新隔离未完成。");
                    if (uncertainCompletion(isolationFailure)) {
                        markReconciliationRequired(
                                id,
                                isolationFailure,
                                "isolation_interrupted",
                                "重新隔离的远端命令未能确认结束，不能并发发送其他变更命令。");
                        return;
                    }
                    try {
                        stage(id, "停止目标并核验停服", install ? 99 : 95, "目标服务已停止。",
                                () -> execution.service(target, secrets(target), false, true,
                                        line -> appendLog(id, line)));
                        setInstance(
                                target,
                                obj(
                                        "status",
                                        "已停止",
                                        "accessMode",
                                        "isolated",
                                        "automation",
                                        pausedAutomation()));
                        recovery = standalone ? "开放访问及重新隔离失败，目标服务已停止。"
                                : "访问策略切换及重新隔离失败，目标已停止，待验收锁保留；请终止验收后核对环境。";
                    } catch (Exception stopFailure) {
                        markStageFailed(id, "停服状态未确认。");
                        if (standalone || uncertainCompletion(stopFailure)) {
                            markReconciliationRequired(
                                    id,
                                    stopFailure,
                                    "stop_interrupted",
                                    "失败处理的远端停服命令未能确认结束，实例锁保留。");
                            return;
                        }
                        setInstance(target, obj("status", "状态待确认", "accessMode", "unknown"));
                        recovery = "访问策略切换失败且目标停服未确认，隔离状态未知；实例仍锁定，请立即核对服务器及业务入口。";
                    }
                }
            }
            synchronized (this) {
                Map<String, Object> current = store.get("tasks", id);
                if (sourceStopFailed)
                    recovery = "原 V2 内置 MySQL 停服未确认：" + safeError(error, map(task, "command"))
                            + (accessChangeStarted ? " " + recovery : " V3 保持隔离，处理后可重新验收。");
                if (dectlFailed)
                    recovery = failureDetail + (bool(task, "sameHostMigration") ? "原 V2 已停止。" : "")
                            + (accessChangeStarted ? " " + recovery : " V3 保持隔离，处理后可重新验收。");
                Map<String, Object> currentAcceptance =
                        new LinkedHashMap<>(map(current, "acceptance"));
                currentAcceptance.put("automatedPassed", false);
                currentAcceptance.put("releaseConfirmed", false);
                current.put("acceptance", currentAcceptance);
                if (standalone) {
                    current.putAll(obj("state", "failed", "status", "失败", "error", recovery,
                            "failureStage", failedStage, "endedAt", now(), "duration", duration(current)));
                } else {
                    current.putAll(obj("state", "pending_acceptance", "status", "待验收", "error", recovery));
                    if (install) {
                        current.putAll(obj("executionEndedAt", now(), "duration", duration(current), "liveChecks", List.of()));
                        if (!accessChangeStarted) {
                            var instance = store.get("instances", text(target, "id"));
                            instance.put("status", "待验收");
                            store.saveInstanceAndTask(instance, current);
                            return;
                        }
                    }
                }
                store.put("tasks", id, current);
            }

        }
    }

    public Map<String, Object> addPackage(InputStream input, String kind, String filename)
            throws Exception {
        return addPackage(input, kind, filename, new char[0]);
    }

    public Map<String, Object> addPackage(InputStream input, String kind, String filename, char[] password)
            throws Exception {
        return addPackage(input, kind, filename, password, null, null);
    }

    public Map<String, Object> addDownloadedPackage(InputStream input, String kind, String filename,
            String reservedId, String sha256) throws Exception {
        if (!Set.of("package", "plugin").contains(kind)) throw bad("下载介质类型无效。");
        var existing = store.find(kind.equals("plugin") ? "plugins" : "packages", reservedId);
        if (existing.isPresent()) {
            if (!sha256.equals(text(existing.get(), "sha256"))) throw conflict("下载入库身份不一致。");
            return publicRecord(media.packageDisplay(media.verify(existing.get())));
        }
        return addPackage(input, kind, filename, new char[0], reservedId, sha256);
    }

    public synchronized void discardDownloadedPackage(String kind, String reservedId) throws IOException {
        if (!Set.of("package", "plugin").contains(kind)) throw bad("下载介质类型无效。");
        if (store.find(kind.equals("plugin") ? "plugins" : "packages", reservedId).isEmpty())
            media.discardDownloadReservation(reservedId);
    }

    private Map<String, Object> addPackage(InputStream input, String kind, String filename, char[] password,
            String reservedId, String expectedSha256) throws Exception {
        if (!Set.of("package", "plugin", "backup").contains(kind)) throw bad("上传类型无效。");
        Map<String, Object> record;
        try {
            record = new LinkedHashMap<>(media.upload(input, kind, filename, reservedId, expectedSha256));
        } catch (Exception error) {
            throw mediaFailure(error);
        }
        Map<String, Object> uploaded = new LinkedHashMap<>(record);
        try {
            if (kind.equals("backup")) record = execution.importBackup(record, password);
            String collection =
                    kind.equals("plugin")
                            ? "plugins"
                            : kind.equals("backup") ? "backups" : "packages";
            synchronized (this) {
                for (Map<String, Object> previous : store.list(collection))
                    if ((!text(record, "sha256").isBlank()
                            && text(previous, "sha256").equals(text(record, "sha256")))
                            || kind.equals("backup") && !text(record, "importSha256").isBlank()
                                && text(previous, "importSha256").equals(text(record, "importSha256"))) {
                        media.delete(record);
                        return publicRecord(media.packageDisplay(previous));
                    }
                String id = text(record, "id").isBlank() ? id(kind) : text(record, "id");
                record.put("id", id);
                record.put("createdAt", now());
                return publicRecord(media.packageDisplay(store.put(collection, id, record)));
            }
        } catch (Exception error) {
            try {
                media.delete(uploaded);
            } catch (Exception ignored) {
            }
            throw mediaFailure(error);
        }
    }

    public Map<String, Object> verifyPackage(String id) throws Exception {
        String collection = store.find("packages", id).isPresent() ? "packages" : "plugins";
        Map<String, Object> record = store.get(collection, id);
        Map<String, Object> verified;
        try {
            verified = media.verify(record);
        } catch (Exception error) {
            throw mediaFailure(error);
        }
        synchronized (this) {
            Map<String, Object> current = store.get(collection, id);
            if (number(current, "revision") != number(record, "revision"))
                throw conflict("介质清单已变化，请重新校验。");
            return publicRecord(media.packageDisplay(store.put(collection, id, verified)));
        }
    }

    public Map<String, Object> attachManifest(String id, Map<String, Object> manifest)
            throws Exception {
        String collection = store.find("packages", id).isPresent() ? "packages" : "plugins";
        Map<String, Object> record;
        synchronized (this) {
            assertPackageUnused(id);
            record = store.get(collection, id);
        }
        Map<String, Object> verified;
        try {
            verified = media.attachManifest(record, manifest);
        } catch (Exception error) {
            throw mediaFailure(error);
        }
        synchronized (this) {
            assertPackageUnused(id);
            Map<String, Object> current = store.get(collection, id);
            if (number(current, "revision") != number(record, "revision"))
                throw conflict("介质清单已由其他操作更新，请重新打开。");
            return publicRecord(store.put(collection, id, verified));
        }
    }

    public synchronized Map<String, Object> declareUpgradeCompatibility(String id, Map<String, Object> input)
            throws Exception {
        var record = store.get("packages", id);
        if (!text(record, "sha256").equals(text(input, "sha256"))
                || number(record, "revision") != number(input, "revision"))
            throw conflict("离线包或兼容声明已变化，请刷新软件包后重试。");
        assertPackageUnused(id);
        try {
            return publicRecord(store.put("packages", id, media.declareUpgradeCompatibility(
                    record, input.get("minimumUpgradeSource"))));
        } catch (Exception error) {
            throw mediaFailure(error);
        }
    }

    private void assertPackageUnused(String id) {
        if (store.list("tasks").stream()
                .anyMatch(
                        task -> {
                            var command = map(task, "command");
                            String rollback = text(command, "vendorRollbackPackageId");
                            if (!id.equals(text(command, "packageId")) && !id.equals(rollback)) return false;
                            if (ACTIVE.contains(text(task, "state"))) return true;
                            if (rollback.isBlank() || !"failed".equals(text(task, "state"))) return false;
                            return store.find("instances", text(task, "targetId")).filter(instance -> currentDeployment(instance, task)
                                    && currentRecoveryTask(instance, task, "")).isPresent();
                        }))
            throw conflict("活动任务或待恢复的升级正在引用此介质，不能变更。");
    }

    public synchronized void removePackage(String id) throws Exception {
        String collection = store.find("packages", id).isPresent() ? "packages" : "plugins";
        Map<String, Object> record = store.get(collection, id);
        assertPackageUnused(id);
        media.delete(record);
        store.remove(collection, id);
    }

    public Path packagePath(String id) throws Exception {
        return media.getPath(store.find("packages", id).orElseGet(() -> store.get("plugins", id)));
    }

    public Path backupPath(String id) throws Exception {
        Map<String, Object> backup = store.get("backups", id);
        execution.verifyBackup(backup);
        return media.getPath(backup);
    }

    public Path exportBackup(String id, char[] password) throws Exception {
        try {
            return execution.exportBackup(store.get("backups", id), password);
        } catch (Exception failure) {
            throw mediaFailure(failure);
        }
    }

    public Map<String, Object> verifyBackup(String id) throws Exception {
        Map<String, Object> backup = store.get("backups", id);
        try {
            return publicRecord(execution.reverifyBackup(backup));
        } catch (Exception error) {
            throw mediaFailure(error);
        }
    }

    public synchronized Map<String, Object> savePlan(String id, Map<String, Object> input) {
        Map<String, Object> previous = id == null ? Map.of()
                : store.find("plans", id).orElseGet(() -> store.get("healthPlans", id));
        if (HostCommands.REMOTE_ONLY && id != null) requireManagementMode(store.get("instances", text(previous, "instanceId")));
        Map<String, Object> values = new LinkedHashMap<>(previous);
        values.putAll(input);
        String kind = values.containsKey("kind") ? text(values, "kind") : "backup";
        if (!Set.of("check", "backup").contains(kind)) throw bad("请选择备份或巡检计划。");
        if (id != null && !planCollection(previous).equals(planCollection(values)))
            throw bad("已有计划不能更改为其他计划类型。");
        String instanceId = text(values, "instanceId");
        if (instanceId.isBlank()) instanceId = required(values, "sourceId");
        var instance = store.get("instances", instanceId);
        requireManagementMode(instance);
        if (vacant(instance)) throw bad("该服务器尚未安装 DataEase，不能创建计划。");
        String scope = kind.equals("backup") ? text(values, "scope") : "健康检查";
        if (kind.equals("backup") && !SCOPES.contains(scope)) throw bad("备份范围无效。");
        String time = required(values, "time");
        try {
            if (!time.matches("\\d{2}:\\d{2}")) throw new IllegalArgumentException();
            LocalTime.parse(time);
        } catch (Exception error) {
            throw bad("计划时间格式须为 HH:mm。");
        }
        String frequency = text(values, "frequency");
        if (frequency.isBlank()) frequency = "daily";
        if (!Set.of("daily", "weekly").contains(frequency)) throw bad("仅支持每日或每周计划。");
        long retention = kind.equals("check") ? 7 : number(values, "retention");
        if (retention < 1 || retention > 365) throw bad("保留份数须为 1–365。");
        long dayOfWeek = number(values, "dayOfWeek");
        if (dayOfWeek < 1 || dayOfWeek > 7)
            dayOfWeek =
                    List.of("周一", "周二", "周三", "周四", "周五", "周六", "周日")
                                    .indexOf(text(values, "weekDay"))
                            + 1;
        if (dayOfWeek < 1) dayOfWeek = 1;
        Map<String, Object> plan =
                obj(
                        "id",
                        id == null ? id("plan") : id,
                        "kind",
                        kind,
                        "instanceId",
                        instanceId,
                        "instanceName",
                        instance.get("name"),
                        "scope",
                        scope,
                        "time",
                        time,
                        "frequency",
                        frequency,
                        "dayOfWeek",
                        dayOfWeek,
                        "weekDay",
                        List.of("周一", "周二", "周三", "周四", "周五", "周六", "周日").get((int) dayOfWeek - 1),
                        "retention",
                        retention,
                        "enabled",
                        !values.containsKey("enabled") || bool(values, "enabled"),
                        "consistent",
                        text(values, "consistent").equals("online") ? "online" : "pause",
                        "includeImages",
                        bool(values, "includeImages"),
                        "timezone",
                        PLAN_ZONE.toString());
        for (String key : List.of("lastScheduledFor", "lastRunAt", "lastTaskId", "lastError"))
            if (previous.containsKey(key)) plan.put(key, previous.get(key));
        return publicRecord(store.put(planCollection(plan), text(plan, "id"), plan));
    }

    public synchronized void removePlan(String id) {
        String collection = store.find("plans", id).isPresent() ? "plans" : "healthPlans";
        if (HostCommands.REMOTE_ONLY) store.find(collection, id)
                .flatMap(plan -> store.find("instances", text(plan, "instanceId")))
                .ifPresent(OperationsService::requireManagementMode);
        store.remove(collection, id);
    }

    private static String planCollection(Map<String, Object> plan) {
        return "check".equals(text(plan, "kind")) ? "healthPlans" : "plans";
    }

    private void requireCurrentPlan(Map<String, Object> plan) {
        if (plan != null && store.find(planCollection(plan), text(plan, "id")).filter(plan::equals).isEmpty())
            throw conflict("计划在提交前已修改、暂停或删除，本次没有创建任务。");
    }

    @Scheduled(fixedDelay = 30000, initialDelay = 30000)
    public void schedule() {
        ZonedDateTime current = ZonedDateTime.now(PLAN_ZONE);
        String minute =
                current.toLocalDate() + "T" + current.toLocalTime().withSecond(0).withNano(0);
        List<Map<String, Object>> allPlans = new ArrayList<>(store.list("plans"));
        allPlans.addAll(store.list("healthPlans"));
        for (Map<String, Object> plan : allPlans) {
            if (!bool(plan, "enabled")
                    || !text(plan, "time")
                            .equals(current.toLocalTime().withSecond(0).withNano(0).toString()))
                continue;
            if ("weekly".equals(text(plan, "frequency"))
                    && number(plan, "dayOfWeek") != current.getDayOfWeek().getValue()) continue;
            if (HostCommands.REMOTE_ONLY && store.find("instances", text(plan, "instanceId"))
                    .map(instance -> "local".equals(instance.get("connection"))).orElse(false)) continue;
            synchronized (this) {
                var latest = store.find(planCollection(plan), text(plan, "id")).orElse(null);
                if (!plan.equals(latest) || minute.equals(text(latest, "lastScheduledFor"))) continue;
                latest.put("lastScheduledFor", minute);
                latest.put("lastRunAt", now());
                latest.remove("lastTaskId");
                latest.remove("lastError");
                store.put(planCollection(plan), text(plan, "id"), latest);
                // A slow remote precheck must not hold up the next scheduler tick.
                try {
                    executor.execute(() -> runPlan(latest));
                } catch (RejectedExecutionException busy) {
                    savePlanOutcome(latest, "lastError", "任务队列已满，本次计划未提交。");
                }
            }
        }
        cleanupExpired();
    }

    private void runPlan(Map<String, Object> plan) {
        var command = obj("kind", text(plan, "kind"), "sourceId", plan.get("instanceId"),
                "scope", plan.get("scope"), "consistent", plan.get("consistent"), "includeImages", plan.get("includeImages"));
        try {
            var result = checkAndSubmit(command, event -> {}, plan);
            if (!bool(result, "passed")) throw conflict(firstBlocked(maps(result.get("checks"))));
            savePlanOutcome(plan, "lastTaskId", text(map(result, "task"), "id"));
        } catch (Exception error) {
            savePlanOutcome(plan, "lastError", safeError(error, command));
            var diagnostic = OperationDiagnostic.find(error);
            platformLogs.publish(PlatformLogs.Level.WARN, "定时计划", diagnostic == null
                    ? "定时任务未能提交，请查看计划的最近执行结果。" : diagnostic.retainedMessage(), text(plan, "id"));
        }
    }

    private synchronized void savePlanOutcome(Map<String, Object> plan, String field, String value) {
        store.find(planCollection(plan), text(plan, "id"))
                .filter(latest -> text(plan, "lastScheduledFor").equals(text(latest, "lastScheduledFor")))
                .ifPresent(latest -> {
                    latest.put(field, value);
                    store.put(planCollection(plan), text(plan, "id"), latest);
                });
    }

    private synchronized void cleanupExpired() {
        for (var record : store.list("retiredConnections")) removeRetiredConnection(text(record, "id"));
        for (String collection : List.of("probes", "prechecks"))
            for (Map<String, Object> record : store.list(collection))
                if (expired(record)) {
                    String reference =
                            collection.equals("probes")
                                    ? text(record, "credentialRef")
                                    : text(map(record, "command"), "credentialRef");
                    boolean inUse =
                            !reference.isBlank()
                                    && store.list("instances").stream()
                                            .anyMatch(
                                                    instance ->
                                                            reference.equals(
                                                                    text(
                                                                            instance,
                                                                            "credentialRef")));
                    if (!inUse && !reference.isBlank()) vault.delete(reference);
                    store.remove(collection, text(record, "id"));
                }
    }

    private void removeRetiredConnection(String reference) {
        if (store.list("instances").stream().anyMatch(instance -> reference.equals(text(instance, "credentialRef"))))
            return;
        try {
            vault.delete(reference);
            store.remove("retiredConnections", reference);
        } catch (RuntimeException failure) {
            platformLogs.publish(PlatformLogs.Level.WARN, "连接管理", "未能清理已停用的连接凭据。", "");
        }
    }

    private synchronized void pruneRetention(Map<String, Object> command) throws Exception {
        String planId = text(command, "planId");
        if (planId.isBlank()) return;
        var plan = store.find("plans", planId).orElse(null);
        if (plan == null || !text(plan, "instanceId").equals(text(command, "sourceId"))
                || !text(plan, "scope").equals(text(command, "scope"))) return;
        long retention = number(plan, "retention");
        if (retention < 1 || retention > 365) throw bad("计划保留份数无效。");
        List<Map<String, Object>> candidates =
                new ArrayList<>(
                        store.list("backups").stream()
                                .filter(
                                        backup ->
                                                planId.equals(text(backup, "planId"))
                                                        && text(plan, "instanceId").equals(text(backup, "instanceId"))
                                                        && text(plan, "scope").equals(text(backup, "scope"))
                                                        && "已校验".equals(text(backup, "status")))
                                .toList());
        Collections.reverse(candidates);
        for (int i = (int) retention; i < candidates.size(); i++) {
            Map<String, Object> backup = candidates.get(i);
            String backupId = text(backup, "id");
            boolean referenced =
                    store.list("tasks").stream()
                            .anyMatch(
                                    task ->
                                            (ACTIVE.contains(text(task, "state"))
                                                            || "accepting"
                                                                    .equals(text(task, "state")))
                                                    && (backupId.equals(text(task, "backupId"))
                                                            || backupId.equals(
                                                                    text(task, "sourceBackupId"))
                                                            || backupId.equals(
                                                                    text(task, "targetBackupId"))
                                                            || backupId.equals(
                                                                    text(
                                                                            map(task, "command"),
                                                                            "backupId"))));
            if (!referenced) {
                Files.deleteIfExists(media.getPath(backup));
                store.remove("backups", backupId);
            }
        }
    }

    private static void requireMigrationProtection(Map<String, Object> instance, Map<String, Object> verified,
            boolean source) {
        String side = source ? "源端 V2" : "目标 V3";
        if (!"已校验".equals(text(verified, "status")) || !"整体备份".equals(text(verified, "scope"))
                || !"pause".equals(text(verified, "consistent")) || !BackupService.canRebuild(verified)
                || ComposeManager.isVendorEnterprise(instance) != BackupService.ORIGINAL_ENTERPRISE.equals(verified.get("restoreMode")))
            throw conflict(side + " 未生成可还原的停服整体备份，未执行迁移覆盖。请检查网关状态与备份范围。");
        if (!text(instance, "id").equals(text(verified, "instanceId"))
                || !text(instance, "version").equals(text(verified, "version"))
                || !text(instance, "arch").equals(text(verified, "arch"))
                || !text(instance, "dbType").equals(text(verified, "dbType"))
                || text(instance, "databaseIdentity").isBlank()
                || !text(instance, "databaseIdentity").equals(text(verified, "databaseIdentity"))
                || ComposeManager.isVendorEnterprise(instance) && !BackupService.belongsToDeployment(verified, instance))
            throw conflict(side + " 保护备份的部署、版本或数据库身份不匹配，未执行迁移覆盖。请重新验证实例连接。");
    }

    private void verifyMigrationProtection(String taskId, Map<String, Object> source,
            Map<String, Object> target) throws Exception {
        Map<String, Object> task = store.get("tasks", taskId);
        for (var endpoint : List.of(Map.entry("sourceBackupId", source), Map.entry("targetBackupId", target))) {
            Map<String, Object> backup = store.get("backups", required(task, endpoint.getKey()));
            Map<String, Object> verified = execution.verifyBackup(backup);
            Map<String, Object> instance = endpoint.getValue();
            if (!taskId.equals(text(backup, "taskId")) || !text(backup, "id").equals(text(verified, "id")))
                throw conflict("迁移保护备份与本任务两端实际环境不一致，未执行目标覆盖，请重新预检查。");
            requireMigrationProtection(instance, verified, "sourceBackupId".equals(endpoint.getKey()));
        }
    }

    private Map<String, Object> saveBackup(
            Map<String, Object> raw, Map<String, Object> instance, String suffix, String taskId)
            throws Exception {
        Map<String, Object> backup = new LinkedHashMap<>(raw);
        execution.verifyBackup(backup);
        String id = text(backup, "id").isBlank() ? id("backup") : text(backup, "id");
        backup.putAll(
                obj(
                        "id",
                        id,
                        "name",
                        text(instance, "name") + " · " + suffix,
                        "instanceId",
                        instance.get("id"),
                        "instanceName",
                        instance.get("name"),
                        "deploymentId",
                        instance.get("deploymentId"),
                        "status",
                        "已校验",
                        "taskId",
                        taskId,
                        "createdAt",
                        now(),
                        "date",
                        now(),
                        "drillStatus",
                        "未演练"));
        Map<String, Object> task = store.get("tasks", taskId);
        if (!"资源备份".equals(text(backup, "scope"))) {
            var tasks = newestTasks();
            backup.put("localAdminCredentialRefs",
                    adminReferences(instance, latestAccountChange(instance, tasks), tasks, true));
        }
        String planId = text(map(task, "command"), "planId");
        if (!planId.isBlank()) backup.put("planId", planId);
        return store.put("backups", id, backup);
    }

    // The installer has verified MySQL, but the application container may not exist
    // yet. Keep ownership evidence across a controller restart without accepting it.
    private void rememberNewDeployment(String taskId, Map<String, Object> target, Map<String, String> credentials)
            throws Exception {
        if (!ComposeManager.managedCommunity(target) && !ComposeManager.isVendorEnterprise(target)) return;
        String mysql = execution.installedDatabaseContainer(target, credentials);
        synchronized (this) {
            var task = store.get("tasks", taskId);
            var pending = store.get("instances", text(task, "targetId"));
            if (!"running".equals(text(task, "state")) || !text(pending, "id").equals(text(target, "id"))
                    || !sameTaskDeployment(pending, target))
                throw conflict("部署记录已经变化，无法确认新实例的归属。");
            for (String key : List.of("deploymentAdapter", "composeProject", "composeFile", "composeFiles",
                    "applicationService", "databaseService", "hostIdentity", "nativeInstallation", "path"))
                if (target.containsKey(key)) pending.put(key, target.get(key));
            pending.put("stagedMysqlContainer", mysql);
            task.put("deploymentStarted", true);
            store.saveInstanceAndTask(pending, task);
        }
    }

    private void registerAndVerifyTarget(
            String taskId, Map<String, Object> original, Map<String, Object> command)
            throws Exception {
        Map<String, Object> task = store.get("tasks", taskId),
                target = new LinkedHashMap<>(original);
        target.remove("protectionRecovery");
        target.remove("vendorProtectionRollback");
        target.remove("metadataDatabasePresent");
        target.remove("freshRestoreTarget");
        target.remove("stagedMysqlContainer");
        String targetId = text(task, "targetId");
        target.put("id", targetId);
        beginStage(taskId, REGISTER_TARGET_STAGE, 92);
        ExecutionService.Inspection found =
                execution.inspect(target, targetCredentials(command, target));
        target.putAll(cleanConfig(found.instance()));
        // A late Compose edit must not silently change the port the administrator agreed to open.
        if ("open".equals(text(task, "migrationAccess")) && !text(original, "port").isBlank())
            target.put("port", original.get("port"));
        connectionSummary(target, found.credentials());
        target.put("id", targetId);
        target.put("name", original.get("name"));
        target.put("environment", original.getOrDefault("environment", "测试"));
        target.put(
                "credentialRef",
                !text(original, "credentialRef").isBlank()
                                && secrets(original).equals(found.credentials())
                        ? original.get("credentialRef")
                        : vault.put(found.credentials()));
        target.put("status", hasInstallAccessPlan(task) ? "安装中" : "待验收");
        target.put("accessMode", "isolated");
        target.put("recoveryRequired", false);
        target.put("automation", pausedAutomation());
        target.put("revision", number(original, "revision") + 1);
        target.put("connectionProfile", profile(target, number(target, "revision")));
        target.put(
                "environmentPurpose",
                text(task, "restorePurpose").equals("rehearsal")
                        ? "rehearsal"
                        : original.getOrDefault("environmentPurpose", "production"));
        target.put("environmentConfig", environmentConfig(target));
        store.put("instances", targetId, target);
        updateTask(taskId, obj("targetInstanceSnapshot", target, "version", target.get("version")));
        updateCurrentStage(taskId, "已复核安装版本和目标身份。", true);
        if (hasInstallAccessPlan(task)) {
            // The administrator already confirmed the access policy. Run checks and apply it in
            // this worker without a pending state or a second pass over the same checks.
            executeAcceptance(taskId, target);
            return;
        }
        var checks = runAcceptanceChecks(taskId, target, AUTOMATED_ACCEPTANCE_STAGE, 95);
        if (bool(task, "v2ComponentUpgrade") && !passed(checks))
            throw conflict("升级后的运行核验未通过。");
        // Planning access never constitutes business acceptance. Keep V3 isolated and both endpoints locked.
        String releaseMode = "open".equals(text(task, "migrationAccess")) ? "open" : "isolated";
        updateTask(taskId, obj("state", "pending_acceptance", "status", "待验收", "progress", 100,
                "executionEndedAt", now(), "duration", duration(store.get("tasks", taskId)), "liveChecks", List.of(),
                "acceptance", checkedAcceptance(obj("acceptance",
                        obj("releaseMode", releaseMode, "automation", pausedAutomation())), checks)));
    }

    private synchronized void succeed(String id) {
        Map<String, Object> task = store.get("tasks", id);
        task.putAll(
                obj(
                        "state",
                        "succeeded",
                        "status",
                        "成功",
                        "progress",
                        100,
                        "endedAt",
                        now(),
                        "duration",
                        duration(task)));
        store.put("tasks", id, task);
    }

    private synchronized void updateTask(String id, Map<String, Object> changes) {
        Map<String, Object> task = store.get("tasks", id);
        task.putAll(changes);
        store.put("tasks", id, task);
    }

    private synchronized void setInstance(
            Map<String, Object> instance, Map<String, Object> changes) {
        if (text(instance, "id").isBlank()
                || store.find("instances", text(instance, "id")).isEmpty()) return;
        Map<String, Object> current = store.get("instances", text(instance, "id"));
        current.putAll(changes);
        store.put("instances", text(instance, "id"), current);
    }

    private synchronized void appendLog(String id, String line) {
        Map<String, Object> task = store.get("tasks", id);
        String cleaned = redact(line, map(task, "command"));
        appendLog(task, cleaned);
        if (maps(task.get("stages")).stream().anyMatch(stage ->
                "running".equals(text(stage, "status")) && text(task, "currentStage").equals(text(stage, "title"))))
            task.put("stageActivity", cleaned);
        store.put("tasks", id, task);
    }

    private long appendLog(Map<String, Object> task, String cleaned) {
        List<String> logs = new ArrayList<>(strings(task.get("logs")));
        long offset = number(task, "logOffset");
        long position = offset + logs.size();
        logs.add("[" + now() + "] " + cleaned);
        if (logs.size() > 5000) {
            int trimmed = logs.size() - 5000;
            logs = new ArrayList<>(logs.subList(trimmed, logs.size()));
            task.put("logOffset", offset + trimmed);
        }
        task.put("logs", logs);
        return position;
    }

    private void stage(String id, String name, int progress, CheckedAction action)
            throws Exception {
        stage(id, name, progress, "", action);
    }

    private synchronized void skipStage(String id, String name, String reason) {
        var task = store.get("tasks", id);
        var stages = maps(task.get("stages"));
        for (var item : stages)
            if (name.equals(text(item, "title")) && "pending".equals(text(item, "status")))
                item.putAll(obj("status", "skipped", "detail", reason));
        task.put("stages", stages);
        store.put("tasks", id, task);
    }

    private void stage(String id, String name, int progress, String result, CheckedAction action)
            throws Exception {
        beginStage(id, name, progress);
        action.run();
        updateCurrentStage(id, result, true);
    }

    private ExecutionService.InstallProgress installProgress(String id) {
        return installProgress(id, 0, 100);
    }

    private ExecutionService.InstallProgress installProgress(String id, int from, int to) {
        return new ExecutionService.InstallProgress() {
            @Override public void start(String title, int milestone) {
                beginStage(id, title, from + (to - from) * milestone / 100);
            }

            @Override public void detail(String result) {
                updateCurrentStage(id, result, false);
            }

            @Override public void complete(String result) {
                updateCurrentStage(id, result, true);
            }
        };
    }

    private ExecutionService.CheckProgress taskChecks(String id) {
        return new ExecutionService.CheckProgress() {
            @Override public void start(String title) {
                updateTask(id, obj("currentCheck", title, "currentCheckStartedAt", now()));
            }

            @Override public void result(Map<String, Object> check) {
                synchronized (OperationsService.this) {
                    Map<String, Object> task = store.get("tasks", id);
                    var results = new ArrayList<>(maps(task.get("liveChecks")));
                    results.add(check);
                    task.put("liveChecks", results);
                    var stages = maps(task.get("stages"));
                    String current = text(task, "currentStage");
                    stages.stream().filter(stage -> current.equals(text(stage, "title"))).findFirst()
                            .ifPresent(stage -> stage.put("checkResultsInLog", true));
                    task.put("stages", stages);
                    String label = switch (normalizedCheckStatus(check)) {
                        case "passed" -> "通过";
                        case "warning" -> "关注";
                        default -> "阻断";
                    };
                    String hint = text(map(CheckGuidance.apply(check), "remediation"), "hint");
                    String line = "检查" + label + " · " + checkDescription(check);
                    if (!hint.isBlank() && !hint.equals(text(check, "detail"))) line += "\n" + hint;
                    appendLog(task, redact(line, map(task, "command")));
                    task.put("currentCheck", "");
                    task.remove("currentCheckStartedAt");
                    store.put("tasks", id, task);
                }
            }
        };
    }

    private synchronized void markStageFailed(String id, String detail) {
        Map<String, Object> task = store.get("tasks", id);
        markStageFailed(task, detail);
        store.put("tasks", id, task);
    }

    private void markStageFailed(Map<String, Object> task, String detail) {
        finishStage(task, "failed", detail);
    }

    private void finishStage(Map<String, Object> task, String status, String detail) {
        var stages = maps(task.get("stages"));
        String title = text(task, "currentStage");
        var stage = stages.stream().filter(item -> title.equals(text(item, "title"))).findFirst().orElse(null);
        if (stage == null || (!"running".equals(text(stage, "status"))
                && !("unknown".equals(status) && "failed".equals(text(stage, "status"))))) return;
        recordStageEnd(task, stage, status, detail);
        task.put("stages", stages);
    }

    private void recordStageEnd(Map<String, Object> task, Map<String, Object> stage, String status, String detail) {
        String clean = redact(detail, map(task, "command"));
        stage.putAll(obj("status", status, "endedAt", now()));
        if (!clean.isBlank()) stage.put("detail", clean);
        String label = switch (status) {
            case "passed" -> "完成";
            case "failed" -> "失败";
            default -> "状态待确认";
        };
        appendLog(task, "── " + label + " · " + text(stage, "title") + " ──"
                + (clean.isBlank() ? "" : "\n" + clean));
        task.remove("stageActivity");
    }

    private void startStage(Map<String, Object> task, Map<String, Object> stage) {
        stage.put("status", "running");
        stage.put("startedAt", now());
        stage.remove("endedAt");
        stage.remove("detail");
        stage.remove("checkResultsInLog");
        stage.put("logStart", appendLog(task, "── 开始 · " + text(stage, "title") + " ──"));
    }

    private void beginStage(String id, String name, int progress) {
        synchronized (this) {
            Map<String, Object> task = store.get("tasks", id);
            List<Map<String, Object>> stages = maps(task.get("stages"));
            Map<String, Object> current =
                    stages.stream()
                            .filter(item -> name.equals(text(item, "title")))
                            .findFirst()
                            .orElse(null);
            if (current == null) {
                current = obj("title", name);
                stages.add(current);
            }
            startStage(task, current);
            task.put("stages", stages);
            task.put("currentStage", name);
            task.remove("stageActivity");
            task.remove("currentCheckStartedAt");
            task.put("currentCheck", "");
            task.put("progress", progress);
            store.put("tasks", id, task);
        }
    }

    private void updateCurrentStage(String id, String result, boolean completed) {
        synchronized (this) {
            Map<String, Object> task = store.get("tasks", id);
            if (completed) {
                finishStage(task, "passed", result);
                store.put("tasks", id, task);
                return;
            }
            String name = text(task, "currentStage");
            List<Map<String, Object>> stages = maps(task.get("stages"));
            for (Map<String, Object> item : stages)
                if (name.equals(text(item, "title"))) {
                    if (!result.isBlank()) item.put("detail", result);
                }
            task.put("stages", stages);
            store.put("tasks", id, task);
        }
    }

    private List<Map<String, Object>> plannedStages(Map<String, Object> task) {
        var command = map(task, "command");
        String kind = text(command, "kind");
        List<String> titles = new ArrayList<>();
        switch (kind) {
            case "release" -> {
                titles.add(RELEASE_IDENTITY_STAGE);
                titles.addAll(accessStages(true,
                        "migrate".equals(text(store.get("tasks", required(command, "acceptanceTaskId")), "kind"))));
            }
            case "migrate" -> {
                boolean sameHost = sameHostMigration(command);
                if (sameHost) titles.addAll(List.of("复核同机部署与源端身份", "停止 V2 应用与配套服务",
                        "创建并校验源端保护备份", "在同一主机准备独立 V3"));
                titles.add(MIGRATION_ENDPOINT_RECHECK);
                titles.add(sameHost ? "停止 V3 应用，保留两端 MySQL" : "暂停自动任务并停止两端应用");
                if (!sameHost) titles.add("创建并校验源端保护备份");
                titles.addAll(List.of("创建并校验目标保护备份", "复核两端保护备份"));
                for (var phase : MigrationService.Phase.values()) titles.add(phase.title());
                titles.add("隔离启动目标环境");
            }
            case "backup" -> {
                boolean pause = !"online".equals(text(command, "consistent"));
                titles.add(BACKUP_RECHECK);
                if (pause) titles.add("暂停应用写入");
                titles.add(backupStage(text(command, "scope")));
                if (pause) titles.add("恢复备份前应用状态");
            }
            case "restore" -> {
                titles.add(RESTORE_TARGET_RECHECK);
                if (text(command, "targetId").isBlank()) {
                    boolean offlineCompose = DataEaseOfflinePackage.ADAPTER.equals(
                            store.get("packages", required(command, "packageId")).get("adapter"));
                    titles.addAll(ExecutionService.installStageTitles(offlineCompose, false));
                } else {
                    if (text(command, "protectionTaskId").isBlank()) titles.add(SERVICE_SNAPSHOT);
                    titles.add("保护现有目标并停止应用");
                }
                titles.addAll(List.of("还原所选备份内容", "隔离启动恢复目标"));
            }
            case "install", "upgrade" -> {
                boolean upgrade = "upgrade".equals(kind);
                boolean offlineCompose = DataEaseOfflinePackage.ADAPTER.equals(
                        store.get("packages", required(command, "packageId")).get("adapter"));
                if (upgrade) {
                    titles.add(UPGRADE_TARGET_RECHECK);
                    if (!text(command, "vendorRollbackPackageId").isBlank())
                        titles.addAll(List.of(UPGRADE_PLUGINS_RECHECK, UPGRADE_ROLLBACK_RECHECK));
                    titles.addAll(List.of(UPGRADE_SPACE_RECHECK, SERVICE_SNAPSHOT, "停服并建立升级保护备份"));
                }
                if (!text(command, "vacantTargetId").isBlank()) titles.add("复核已登记服务器");
                titles.addAll(ExecutionService.installStageTitles(offlineCompose, upgrade));
                titles.add("隔离启动并核对环境");
                if (!upgrade && offlineCompose) titles.add("初始化并核验 DataEase 管理员");
            }
            case "plugin" -> titles.addAll(List.of(PLUGIN_TARGET_RECHECK, SERVICE_SNAPSHOT, "停服并建立插件安装保护备份",
                    "隔离启动并暂停自动任务", "调用DataEase安装接口并核验登记"));
            case "check" -> titles.add("检查应用、数据库与资源");
            case "automation" -> titles.addAll(List.of(AUTOMATION_RECHECK, "更新授权清单并回读实际调度状态"));
            case "uninstall" -> titles.addAll(List.of("核对卸载目标与安装归属", "移除实例容器与闲置镜像，归档数据"));
            case "service" -> titles.add("start".equals(text(command, "action")) ? "启动应用" : "停止应用");
            default -> { }
        }
        if (hasInstallAccessPlan(command)) {
            titles.add(REGISTER_TARGET_STAGE);
            titles.addAll(acceptanceStageTitles(task, "open".equals(text(command, "installAccess"))));
        } else if (command.containsKey("migrationAccess")) {
            titles.addAll(List.of(REGISTER_TARGET_STAGE, AUTOMATED_ACCEPTANCE_STAGE, MIGRATION_ACCEPTANCE_STAGE));
            titles.addAll(acceptanceStageTitles(task, "open".equals(text(command, "migrationAccess"))));
        } else if (ACCEPTANCE_KINDS.contains(kind)) {
            titles.addAll(List.of(REGISTER_TARGET_STAGE, AUTOMATED_ACCEPTANCE_STAGE, ACCEPTANCE_DECISION_STAGE));
        }
        return pendingStages(titles);
    }

    private static boolean hasInstallAccessPlan(Map<String, Object> record) {
        return "install".equals(text(record, "kind")) && record.containsKey("installAccess");
    }

    private static boolean switchDectlAfterMigration(Map<String, Object> task) {
        return "migrate".equals(text(task, "kind")) && (bool(task, "sameHostMigration")
                || ExecutionService.migrationDectlPair(map(task, "instanceSnapshot"), map(task, "targetInstanceSnapshot")));
    }

    private static List<String> acceptanceStageTitles(Map<String, Object> record, boolean open) {
        if (hasInstallAccessPlan(record))
            return List.of(INSTALL_CHECK_STAGE, open ? RELEASE_SWITCH_STAGE : RETAIN_ISOLATION_STAGE);
        var titles = accessStages(open, "migrate".equals(text(record, "kind")));
        if (bool(record, "sameHostMigration")) titles.add(STOP_SOURCE_MYSQL_STAGE);
        if (switchDectlAfterMigration(record)) titles.add(SWITCH_DECTL_STAGE);
        return titles;
    }

    private static String backupStage(String scope) {
        return switch (scope) {
            case "数据备份" -> "备份元数据库";
            case "资源备份" -> "归档资源文件";
            default -> "备份数据库与资源";
        };
    }

    private static List<String> accessStages(boolean open, boolean migration) {
        var titles = new ArrayList<>(List.of(RELEASE_CHECK_STAGE, open ? RELEASE_SWITCH_STAGE : RETAIN_ISOLATION_STAGE));
        if (open && migration) titles.add(VERIFY_MIGRATED_EXCEL_STAGE);
        return titles;
    }

    private static List<Map<String, Object>> pendingStages(List<String> titles) {
        return titles.stream().map(title -> obj("title", title, "status", "pending")).toList();
    }

    private Map<String, Object> normalize(Map<String, Object> request) {
        Map<String, Object> command = new LinkedHashMap<>();
        if (request.containsKey("planId")) throw bad("只有由计划调度的任务才能关联计划。");
        String kind = required(request, "kind");
        if (!KINDS.contains(kind)) throw bad("操作类型无效。");
        command.put("kind", kind);
        for (String key :
                List.of(
                        "sourceId",
                        "targetId",
                        "vacantTargetId",
                        "backupId",
                        "packageId",
                        "protectionTaskId",
                        "scope",
                        "consistent",
                        "copySyncTaskLogs",
                        "includeImages",
                        "targetMode",
                        "restorePurpose",
                        "purpose",
                        "sourceOffline",
                        "name",
                        "action",
                        "automationSnapshot",
                        "selectedJobs")) if (request.containsKey(key)) command.put(key, request.get(key));
        if (text(command, "sourceId").isBlank() && !text(request, "instanceId").isBlank())
            command.put("sourceId", request.get("instanceId"));
        if (request.containsKey("config"))
            command.put("config", cleanConfig(map(request, "config")));
        for (String optionalId : List.of("packageId", "backupId", "sourceId", "targetId", "vacantTargetId"))
            if (text(command, optionalId).isBlank()) command.remove(optionalId);
        if (kind.equals("backup") && !SCOPES.contains(text(command, "scope")))
            command.put("scope", "整体备份");
        if (request.containsKey("destination"))
            command.put("destination", request.get("destination"));
        if (request.containsKey("backupPath")) command.put("backupPath", request.get("backupPath"));
        if (request.containsKey("nameBackup")) command.put("name", request.get("nameBackup"));
        if (kind.equals("install") && text(command, "packageId").isBlank())
            throw bad("请选择已校验离线介质。");
        if (kind.equals("install") && !text(command, "targetId").isBlank())
            throw bad("请选择尚未安装 DataEase 的服务器。");
        if (request.containsKey("installAccess")) {
            String mode = text(request, "installAccess");
            if (!kind.equals("install") || !Set.of("open", "isolated").contains(mode))
                throw bad("新安装的访问方式只能选择核验通过后开放或保持隔离。");
            if ("open".equals(mode) && ("rehearsal".equals(text(command, "restorePurpose"))
                    || "rehearsal".equals(text(command, "purpose"))))
                throw bad("演练环境必须保持隔离。");
            command.put("installAccess", mode);
            if (command.containsKey("vacantTargetId")) {
                if (!request.containsKey("instanceRevision")) throw bad("请刷新后重新确认安装目标。");
                command.put("instanceRevision", number(request, "instanceRevision"));
            }
        }
        if (kind.equals("restore")) {
            String selectedMode = text(command, "targetMode");
            boolean registered = command.containsKey("targetId");
            boolean vacantTarget = command.containsKey("vacantTargetId");
            String modeFromIds = vacantTarget ? "vacant" : registered ? "managed" : "manual";
            if (!selectedMode.isBlank() && !selectedMode.equals(modeFromIds))
                throw bad("恢复方式与所选目标不一致，请重新选择恢复目标。");
            if (registered && vacant(store.get("instances", text(command, "targetId"))))
                throw conflict("所选实例已卸载。请选择整体备份，改用空服务器重建。");
        }
        if (!text(command, "vacantTargetId").isBlank()) {
            if (!Set.of("install", "restore").contains(kind) || !text(command, "targetId").isBlank()
                    || !text(command, "protectionTaskId").isBlank())
                throw bad("空服务器只支持安装 DataEase 或从整体备份重建。");
            var supplied = map(command, "config");
            var settings = new LinkedHashMap<String, Object>();
            for (String key : List.of("path", "port", "dbType", "dbMode", "dbHost", "dbPort", "dbName", "dbUser"))
                if (supplied.containsKey(key)) settings.put(key, supplied.get(key));
            command.put("config", settings);
            vacantTarget(command);
        }
        if (request.containsKey("migrationAccess")) {
            String mode = text(request, "migrationAccess");
            if (!kind.equals("migrate") || !Set.of("open", "isolated").contains(mode))
                throw bad("迁移验收后只能选择开放业务访问或保持隔离。");
            boolean registered = command.containsKey("targetId");
            String targetMode = text(command, "targetMode");
            if (!targetMode.isBlank() && !(registered ? "managed".equals(targetMode)
                    : Set.of("manual", "same-host").contains(targetMode)))
                throw bad("迁移方式与目标实例不一致，请重新选择 V3 目标。");
            if (!request.containsKey("sourceRevision") || registered && !request.containsKey("instanceRevision"))
                throw bad("请刷新后重新确认迁移源和目标。");
            command.put("sourceRevision", number(request, "sourceRevision"));
            if (registered) command.put("instanceRevision", number(request, "instanceRevision"));
            command.put("migrationAccess", mode);
        }
        if (kind.equals("migrate") && text(command, "sourceId").isBlank())
            throw bad("请明确选择 V2 源实例。");
        if (sameHostMigration(command)) {
            if (!text(command, "targetId").isBlank() || text(command, "packageId").isBlank())
                throw bad("同机新建 V3 需要选择离线安装包。");
            var requested = map(command, "config");
            var config = new LinkedHashMap<String, Object>();
            for (String key : List.of("name", "environment", "path", "port"))
                if (requested.containsKey(key)) config.put(key, requested.get(key));
            command.put("config", config);
        }
        if (Set.of("upgrade", "backup", "check", "service", "plugin", "automation").contains(kind)
                && text(command, "sourceId").isBlank()) throw bad("请明确选择操作实例。");
        if (kind.equals("restore")) {
            if (text(command, "backupId").isBlank()) throw bad("请选择明确的恢复点。");
            command.put("scope", store.get("backups", text(command, "backupId")).get("scope"));
            if (!text(command, "protectionTaskId").isBlank() && text(command, "packageId").isBlank()) {
                var previous = store.get("tasks", text(command, "protectionTaskId"));
                String rollback = text(map(previous, "command"), "vendorRollbackPackageId");
                if (!rollback.isBlank()) command.put("packageId", rollback);
            }
        }
        if (Set.of("upgrade", "backup", "check", "service", "plugin", "automation").contains(kind)
                && !text(command, "targetId").isBlank()
                && !text(command, "targetId").equals(text(command, "sourceId")))
            throw bad("该操作只能作用于所选实例，不能指定另一目标环境。");
        if (Set.of("install", "restore").contains(kind) && !text(command, "sourceId").isBlank())
            throw bad("安装和还原仅接受明确的目标环境，不接受迁移源实例。");
        if (kind.equals("service") && !Set.of("start", "stop").contains(text(command, "action")))
            throw bad("服务操作只能为 start 或 stop。");
        if (kind.equals("automation")) {
            String snapshot = required(request, "automationSnapshot");
            if (!snapshot.matches("[a-f0-9]{64}")) throw bad("请先读取实际自动任务状态。");
            Object selected = request.get("selectedJobs");
            if (!(selected instanceof List<?> jobs) || jobs.size() > 1000
                    || jobs.stream().anyMatch(value -> !(value instanceof String id) || !id.matches("[a-f0-9]{64}"))
                    || new HashSet<>(jobs).size() != jobs.size()) throw bad("请选择明确且不重复的自动任务。");
        }
        return command;
    }

    private Map<String, Object> source(Map<String, Object> command) {
        if (text(command, "sourceId").isBlank()) return Map.of();
        return store.get("instances", text(command, "sourceId"));
    }

    private static boolean sameHostMigration(Map<String, Object> command) {
        return "migrate".equals(text(command, "kind")) && "same-host".equals(text(command, "targetMode"));
    }

    private Map<String, Object> vacantTarget(Map<String, Object> command) {
        String id = text(command, "vacantTargetId");
        if (id.isBlank()) return Map.of();
        var snapshot = map(command, "registeredHostSnapshot");
        var instance = snapshot.isEmpty() ? instanceInventory().instances().stream()
                .filter(item -> id.equals(text(item, "id"))).findFirst()
                .orElseThrow(() -> conflict("该服务器的登记已变化，请刷新后重新选择安装或还原目标。")) : snapshot;
        if (needsHostConnection(instance))
            throw conflict("本机已登记。请先在实例管理中点击「连接宿主机」并验证 SSH 连接，再安装或还原。");
        if (!vacant(instance)) throw conflict("该服务器已安装或正在部署 DataEase，请刷新后重新选择。");
        return instance;
    }

    private Map<String, Object> target(Map<String, Object> command) {
        String kind = text(command, "kind");
        if (!text(command, "targetId").isBlank())
            return store.get("instances", text(command, "targetId"));
        if (Set.of("backup", "check", "service", "plugin", "upgrade", "automation").contains(kind)) {
            Map<String, Object> target = new LinkedHashMap<>(source(command));
            return target;
        }
        Map<String, Object> target = new LinkedHashMap<>(map(command, "config"));
        var registration = vacantTarget(command);
        if (!registration.isEmpty()) {
            copyHostFields(registration, target);
            target.put("name", registration.get("name"));
            target.put("environment", registration.get("environment"));
            target.put("revision", number(registration, "revision") + 1);
            target.put("createdAt", registration.get("createdAt"));
            if (command.containsKey("deploymentId")) target.put("deploymentId", command.get("deploymentId"));
        }
        boolean sameHost = sameHostMigration(command);
        if (sameHost) {
            var source = source(command);
            for (String key : List.of("host", "connection", "arch", "sshUser", "sshPort", "sshAuth", "machineIdentity"))
                if (source.containsKey(key)) target.put(key, source.get(key));
            target.put("sameHostSourceProject", text(source, "composeProject"));
            target.put("sameHostSourcePath", text(source, "path"));
            target.put("dbMode", "builtin");
            target.put("dbName", "dataease_v3");
            target.putIfAbsent("port", 19080);
            if (command.containsKey("sameHostTargetProject"))
                target.put("composeProject", command.get("sameHostTargetProject"));
        }
        if ((kind.equals("install") || sameHost) && !text(command, "packageId").isBlank()) {
            Map<String, Object> pkg = media.packageDisplay(store.get("packages", text(command, "packageId")));
            String version = text(pkg, "version");
            target.put("version", version);
            boolean v2 = version.startsWith("v2.");
            boolean vendorEnterprise = DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter"))
                    && "enterprise".equals(pkg.get("edition"));
            target.putIfAbsent("path", installDirectory(target, v2));
            target.putIfAbsent("dbName", vendorEnterprise ? pkg.getOrDefault("defaultDatabaseName", "dataease")
                    : v2 ? "dataease_v2" : "dataease_v3");
            target.putIfAbsent("port", vendorEnterprise ? pkg.getOrDefault("defaultServicePort", 9080) : 8100);
            if (vendorEnterprise) {
                target.put("deploymentAdapter", ComposeManager.VENDOR_ENTERPRISE_ADAPTER);
                if (v2) target.put("vendorApplicationPort", pkg.getOrDefault("defaultApplicationPort", 8100));
            }
            if ("builtin".equals(text(target, "dbMode"))) {
                target.put("dbType", "MySQL");
                target.put("dbUser", "root");
                target.put("dbHost", vendorEnterprise ? pkg.getOrDefault("defaultDatabaseHost", "mysql-de")
                        : text(target, "host"));
                target.put("dbPort", 3306);
            } else if (v2) {
                target.put("dbType", "MySQL");
            }
        }
        if (kind.equals("restore") && !text(command, "backupId").isBlank()) {
            Map<String, Object> backup = store.get("backups", text(command, "backupId"));
            target.put("version", backup.get("version"));
            target.put("dbType", backup.get("dbType"));
            target.putIfAbsent("arch", backup.get("arch"));
            target.put("freshRestoreTarget", true);
            if (!text(command, "packageId").isBlank()) {
                var pkg = media.packageDisplay(store.get("packages", text(command, "packageId")));
                boolean vendor = DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter"))
                        && "enterprise".equals(pkg.get("edition"))
                        && BackupService.ORIGINAL_ENTERPRISE.equals(backup.get("restoreMode"));
                if (vendor) {
                    boolean v2 = text(backup, "version").startsWith("v2.");
                    target.put("deploymentAdapter", ComposeManager.VENDOR_ENTERPRISE_ADAPTER);
                    target.putIfAbsent("path", installDirectory(target, v2));
                    target.putIfAbsent("port", pkg.getOrDefault("defaultServicePort", 9080));
                    target.putIfAbsent("dbName", pkg.getOrDefault("defaultDatabaseName", "dataease"));
                    if (v2) target.put("vendorApplicationPort", pkg.getOrDefault("defaultApplicationPort", 8100));
                }
                if (DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter")) && (vendor
                        || !registration.isEmpty() && !"enterprise".equals(pkg.get("edition")))) {
                    target.put("dbMode", "builtin");
                    target.put("dbUser", "root");
                    target.put("dbHost", vendor ? pkg.getOrDefault("defaultDatabaseHost", "mysql-de") : target.get("host"));
                    if (vendor) target.put("dbPort", 3306);
                    else target.putIfAbsent("dbPort", 3306);
                }
            }
        }
        if (!text(command, "newTargetId").isBlank()) target.put("id", command.get("newTargetId"));
        if (!text(command, "targetHostIdentity").isBlank())
            target.put("hostIdentity", command.get("targetHostIdentity"));
        if (!text(command, "targetMachineIdentity").isBlank())
            target.put("machineIdentity", command.get("targetMachineIdentity"));
        if (command.containsKey("runtimeBootstrap"))
            target.put("runtimeBootstrap", command.get("runtimeBootstrap"));
        return target;
    }

    private Map<String, String> targetCredentials(
            Map<String, Object> command, Map<String, Object> target) {
        return text(target, "credentialRef").isBlank() ? secrets(command) : secrets(target);
    }

    private Map<String, String> secrets(Map<String, Object> record) {
        String ref = text(record, "credentialRef");
        return ref.isBlank() ? Map.of() : vault.get(ref);
    }

    private static String newDataEaseAdminPassword() {
        byte[] random = new byte[12];
        new java.security.SecureRandom().nextBytes(random);
        return "De9!" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }

    private static boolean accountOperationSupported(Map<String, Object> instance) {
        return !vacant(instance) && "MySQL".equals(text(instance, "dbType"))
                && !text(instance, "databaseService").isBlank()
                && !text(instance, "hostIdentity").isBlank() && !text(instance, "databaseIdentity").isBlank()
                && text(instance, "version").matches("v?[23]\\.\\d+\\.\\d+");
    }

    private static boolean locksInstance(Map<String, Object> task, String id) {
        return id.equals(text(task, "targetId")) || id.equals(text(task, "instanceId"))
                || ("uninstall".equals(text(task, "kind")) && !id.isBlank()
                    && id.equals(text(map(task, "command"), "dectlSourceId")));
    }

    private static List<Map<String, Object>> activeInstanceTasks(String id, List<Map<String, Object>> tasks) {
        return tasks.stream().filter(task -> ACTIVE.contains(text(task, "state"))
                && locksInstance(task, id)).toList();
    }

    private boolean adminTargetReady(Map<String, Object> instance, List<Map<String, Object>> tasks, boolean reset) {
        String id = text(instance, "id");
        if (adminOperations.contains(id) || !accountOperationSupported(instance) || bool(instance, "recoveryRequired")
                || reset && !ComposeManager.isManagedEnterprise(instance)) return false;
        var activeTasks = activeInstanceTasks(id, tasks);
        if (activeTasks.isEmpty()) return Set.of("运行中", "隔离运行").contains(text(instance, "status"));
        var task = activeTasks.get(0);
        return activeTasks.size() == 1 && "pending_acceptance".equals(text(task, "state"))
                && id.equals(text(task, "targetId")) && currentDeployment(instance, task)
                && "isolated".equals(text(instance, "accessMode"))
                && ("restore".equals(text(task, "kind"))
                    || !reset && ("install".equals(text(task, "kind")) || verifiedPendingMigration(task)));
    }

    private record AdminOperation(Map<String, Object> instance, String basis, List<String> references,
                                  String pendingTaskId) {
        boolean isolated() { return "isolated".equals(text(instance, "accessMode")); }
    }

    private synchronized AdminOperation reserveAdminOperation(String id, boolean reset, Map<String, Object> input) {
        var instance = store.get("instances", id);
        var tasks = newestTasks();
        if (reset && (!text(instance, "name").equals(required(input, "confirmTargetName"))
                || !input.containsKey("instanceRevision")
                || number(instance, "revision") != number(input, "instanceRevision")))
            throw conflict("实例配置已变化，请重新打开并确认目标。");
        if (!adminTargetReady(instance, tasks, reset))
            throw conflict("请确认实例和受管 MySQL 已运行、连接可核验，且没有其他操作正在执行。");
        var pending = activeInstanceTasks(id, tasks);
        String pendingTaskId = pending.isEmpty() ? "" : text(pending.get(0), "id");
        if (!text(input, "acceptanceTaskId").isBlank() && !pendingTaskId.equals(text(input, "acceptanceTaskId")))
            throw conflict("还原任务状态已变化，请重新打开实例。");
        var change = latestAccountChange(instance, tasks);
        var refs = adminReferences(instance, change, tasks, true);
        adminOperations.add(id);
        return new AdminOperation(instance, text(change, "id"), refs, pendingTaskId);
    }

    private Map<String, String> savedAdminCandidates(List<String> refs) {
        var candidates = new LinkedHashMap<String, String>();
        for (String ref : refs) {
            try {
                String password = vault.get(ref).get("password");
                if (password != null && !password.isBlank()) candidates.put(ref, password);
            } catch (OperationsApiException missing) {
                // A backup may refer to a previously removed local credential.
            }
        }
        return candidates;
    }

    public Map<String, String> initialAdmin(String id) {
        var operation = reserveAdminOperation(id, false, Map.of());
        try {
            var candidates = savedAdminCandidates(operation.references());
            if (candidates.isEmpty())
                throw OperationsApiException.notFound("运维中心没有保存此实例可核验的密码。请使用原密码，或重置 DataEase 管理员密码。");
            try {
                String reference = execution.verifySavedAdminLogin(operation.instance(), secrets(operation.instance()),
                        candidates, operation.isolated());
                return Map.of("username", "admin", "password", candidates.get(reference));
            } catch (Exception unverifiable) {
                if (hasInterruptCause(unverifiable)) Thread.currentThread().interrupt();
                throw conflict("未能核实已保存的密码可登录 DataEase。请确认应用正常运行，或重置管理员密码。");
            }
        } finally {
            adminOperations.remove(id);
        }
    }

    public Map<String, String> resetDataEaseAdmin(String id, Map<String, Object> input) {
        var operation = reserveAdminOperation(id, true, input);
        String password = newDataEaseAdminPassword();
        try {
            var candidates = savedAdminCandidates(operation.references());
            execution.resetInstanceAdmin(operation.instance(), secrets(operation.instance()), candidates, password,
                    operation.isolated(), previous -> {
                        // Persist both the replacement and any known previous credential before attempting the write.
                        String ref = vault.put(Map.of("password", password));
                        var saved = store.get("instances", id);
                        saved.put("managedAdminCredentialBasis", operation.basis());
                        saved.put("managedAdminCredentialRefs", previous.isBlank() ? List.of(ref) : List.of(ref, previous));
                        store.put("instances", id, saved);
                        // Keep both candidates when the database outcome is unknown. Drop the
                        // replacement only after a confirmed rollback or rejected write.
                        return () -> {
                            var current = store.get("instances", id);
                            current.put("managedAdminCredentialRefs", previous.isBlank() ? List.of() : List.of(previous));
                            store.put("instances", id, current);
                            vault.delete(ref);
                        };
                    });
            var saved = store.get("instances", id);
            saved.put("managedAdminCredentialRefs", List.of(strings(saved.get("managedAdminCredentialRefs")).get(0)));
            saved.put("lastAdminResetAt", now());
            if (operation.pendingTaskId().isBlank()) store.put("instances", id, saved);
            else {
                var task = store.get("tasks", operation.pendingTaskId());
                appendLog(task, "已重置 DataEase 管理员密码，登录核验通过。");
                store.saveInstanceAndTask(saved, task);
            }
            return Map.of("username", "admin", "password", password);
        } catch (OperationsApiException failure) {
            throw failure;
        } catch (Exception failure) {
            if (hasInterruptCause(failure)) Thread.currentThread().interrupt();
            throw conflict("未能完成管理员密码重置。请核对实例连接和运行状态，再尝试查看已验证的密码。");
        } finally {
            adminOperations.remove(id);
        }
    }

    public synchronized Map<String, Object> uninstall(String id) {
        if (adminOperations.contains(id)) throw conflict("该实例正在验证管理员账号，请稍后重试。");
        Map<String, Object> instance = store.get("instances", id);
        if ((!ComposeManager.isVendorEnterprise(instance) && !ComposeManager.managedCommunity(instance))
                || bool(instance, "nativeInstallation"))
            throw bad("仅支持卸载由运维中心部署的单机实例。");
        var history = newestTasks();
        var related = activeInstanceTasks(id, history);
        var command = obj("kind", "uninstall", "sourceId", id, "targetId", id);
        if (!related.isEmpty()) {
            var task = related.get(0);
            if (related.size() != 1 || !"pending_acceptance".equals(text(task, "state"))
                    || !"install".equals(text(task, "kind")) || !id.equals(text(task, "targetId")))
                throw conflict("该实例存在尚未完成的操作，请处理后再卸载。");
            command.put("pendingInstallId", task.get("id"));
        }
        // Lock both installations until the global command and V3 removal have settled.
        if (!text(instance, "sameHostSourceProject").isBlank()) {
            for (var task : history) {
                if (!id.equals(text(task, "targetId")) || !isAcceptedSameHostMigration(task)
                        || !currentDeployment(instance, task)) continue;
                String sourceId = text(task, "instanceId");
                var previous = store.find("instances", sourceId).orElse(Map.of());
                if (sameTaskDeployment(previous, map(task, "instanceSnapshot"))
                        && ExecutionService.migrationDectlPair(previous, instance)) {
                    requireUnlocked(sourceId);
                    command.put("dectlSourceId", sourceId);
                }
                break;
            }
        }
        return publicRecord(queue(command, List.of()));
    }

    private synchronized Map<String, Object> requireUnlocked(String id) {
        Map<String, Object> instance = store.get("instances", id);
        requireManagementMode(instance);
        if (isLocked(id)) throw conflict("该实例有执行中任务或待验收变更，请先处理。");
        return instance;
    }

    private boolean recoveryRequired(Map<String, Object> instance) {
        List<Map<String, Object>> tasks = store.list("tasks");
        Collections.reverse(tasks);
        return recoveryRequired(instance, tasks);
    }

    private static boolean recoveryRequired(Map<String, Object> instance, List<Map<String, Object>> tasks) {
        if (bool(instance, "recoveryRequired")) return true;
        // Older persisted tasks predate the instance marker. A later completed restore or other
        // accepted change supersedes the failure; a read-only check or backup never clears it.
        for (Map<String, Object> task : tasks)
            if (text(instance, "id").equals(text(task, "targetId"))
                    && currentDeployment(instance, task)
                    && Set.of("install", "upgrade", "migrate", "restore", "plugin")
                            .contains(text(task, "kind"))
                    && bool(task, "dataChanged"))
                return "failed".equals(text(task, "state")) && !bool(task, "upgradeRecovered");
        return false;
    }

    private boolean isLocked(String id) {
        return adminOperations.contains(id) || store.list("tasks").stream()
                .anyMatch(
                        task ->
                                (ACTIVE.contains(text(task, "state"))
                                                || "accepting".equals(text(task, "state")))
                                        && locksInstance(task, id));
    }

    private Set<String> operationIds(Map<String, Object> command) {
        Set<String> ids = new LinkedHashSet<>();
        for (String key : List.of("sourceId", "targetId", "vacantTargetId"))
            if (!text(command, key).isBlank()) ids.add(text(command, key));
        return ids;
    }

    private String fingerprint(Map<String, Object> command) {
        try {
            Map<String, Object> snapshot = new TreeMap<>(command);
            for (String key : List.of("sourceId", "targetId", "vacantTargetId"))
                if (!text(command, key).isBlank())
                    snapshot.put(key + "Snapshot", store.get("instances", text(command, key)));
            if (!text(command, "packageId").isBlank())
                snapshot.put(
                        "packageSnapshot",
                        store.get(
                                "plugin".equals(text(command, "kind")) ? "plugins" : "packages",
                                text(command, "packageId")));
            if (!text(command, "backupId").isBlank())
                snapshot.put("backupSnapshot", store.get("backups", text(command, "backupId")));
            if (!text(command, "vendorRollbackPackageId").isBlank())
                snapshot.put("vendorRollbackPackageSnapshot", store.get("packages", text(command, "vendorRollbackPackageId")));
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(mapper.writeValueAsBytes(canonical(snapshot))));
        } catch (OperationsApiException missing) {
            if (missing.status() == HttpStatus.NOT_FOUND)
                throw conflict("操作引用的实例、软件包或备份已被移除，请重新选择并检查。");
            throw missing;
        } catch (Exception error) {
            throw new IllegalStateException("Cannot bind operation snapshot", error);
        }
    }

    private Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), canonical(item)));
            return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(this::canonical).toList();
        return value;
    }

    public Map<String, Object> publicRecord(Map<String, Object> record) {
        return castMap(scrub(record));
    }

    private Object scrub(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> clean = new LinkedHashMap<>();
            map.forEach(
                    (key, item) -> {
                        String name = String.valueOf(key), lower = name.toLowerCase(Locale.ROOT);
                        if (!lower.contains("password")
                                && !lower.contains("passphrase")
                                && !lower.contains("privatekey")
                                && !lower.contains("credential")
                                && !lower.endsWith("token")
                                && !Set.of(
                                                "artifactpath",
                                                "command",
                                                "fingerprint",
                                                "machineidentity",
                                                "deploymentid",
                                                "stagedmysqlcontainer",
                                                "internalpath",
                                                "contentroot",
                                                "packagefilestate",
                                                "upgradecompatibility",
                                                "gatewaybinding",
                                                "payloadpath",
                                                "workingdirectory",
                                                "extractedpath")
                                        .contains(lower)) clean.put(name, scrub(item));
                    });
            return clean;
        }
        if (value instanceof List<?> list) return list.stream().map(this::scrub).toList();
        return value;
    }

    private Map<String, Object> cleanConfig(Map<String, Object> input) {
        Map<String, Object> result = new LinkedHashMap<>();
        Set<String> allowed =
                Set.of(
                        "name",
                        "environment",
                        "host",
                        "path",
                        "port",
                        "version",
                        "arch",
                        "connection",
                        "connectionMode",
                        "sshUser",
                        "sshPort",
                        "sshAuth",
                        "dbType",
                        "dbMode",
                        "dbHost",
                        "dbPort",
                        "dbName",
                        "dbUser",
                        "dbSchema",
                        "environmentConfig",
                        "apiPrefix",
                        "deploymentAdapter",
                        "nativeInstallation",
                        "applicationService",
                        "composeFile",
                        "deployment",
                        "dbService",
                        "projectName",
                        "status",
                        "environmentPurpose",
                        "tag",
                        "isolationSupported",
                        "databaseService",
                        "databaseImage",
                        "composeProject",
                        "composeFiles",
                        "serviceCount",
                        "image",
                        "hostFingerprint",
                        "databaseIdentity",
                        "databaseRouteVerified",
                        "privateMysql",
                        "hostIdentity");
        for (var entry : input.entrySet())
            if (allowed.contains(entry.getKey()))
                result.put(
                        entry.getKey(),
                        entry.getKey().equals("environmentConfig")
                                ? cleanEnvironment(castMap(entry.getValue()))
                                : entry.getValue());
        return result;
    }

    private Map<String, Object> cleanEnvironment(Map<String, Object> input) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key :
                List.of(
                        "deployment",
                        "engineMode",
                        "engineProtection",
                        "engineHost",
                        "engineRef",
                        "engineType"))
            if (input.containsKey(key)) {
                if (!(input.get(key) instanceof String value)
                        || value.length() > 512)
                    throw bad("环境组成字段格式无效或过长。");
                result.put(key, value);
            }
        for (var entry :
                Map.of(
                                "deployment",
                                Set.of("single-compose", "cluster", "multi-node"),
                                "engineMode",
                                Set.of("shared", "external", "unknown"),
                                "engineProtection",
                                Set.of("managed", "external", "unknown"))
                        .entrySet())
            if (result.containsKey(entry.getKey())
                    && !entry.getValue().contains(result.get(entry.getKey())))
                throw bad("环境组成选项无效。");
        return result;
    }

    private void rejectDuplicate(Map<String, Object> candidate, String ignoreId) {
        for (Map<String, Object> existing : instanceInventory().instances())
            if (!Objects.equals(text(existing, "id"), ignoreId)) {
                if ((vacant(existing) || vacant(candidate)) && (samePhysicalHost(existing, candidate)
                        || localRegistration(existing) && localRegistration(candidate)))
                    throw conflict("该服务器已纳管，请在实例管理中使用已有记录。");
                if (sharesDirectory(existing, candidate))
                    throw conflict("该实际服务器的安装目录已接入，或与已接入目录互相包含，请选择已有实例或独立目录。");
                if (sharesDatabase(existing, candidate))
                    throw conflict("该实际元数据库已被 " + text(existing, "name") + " 接入；首版不允许不同环境共享元数据库。");
            }
    }

    private boolean independentBuiltinDatabases(Map<String, Object> a, Map<String, Object> b) {
        // A vendor service name is confined to its Docker network. Only skip the
        // extra live probe with evidence of two separate hosts and private MySQLs.
        return ComposeManager.usesPrivateMysql(a) && ComposeManager.usesPrivateMysql(b)
                && "builtin".equals(a.get("dbMode")) && "builtin".equals(b.get("dbMode"))
                && !text(a, "hostIdentity").isBlank() && !text(b, "hostIdentity").isBlank()
                && !sameHost(text(a, "host"), text(b, "host")) && !samePhysicalHost(a, b);
    }

    private boolean sharesDatabase(Map<String, Object> a, Map<String, Object> b) {
        String x = text(a, "databaseIdentity"), y = text(b, "databaseIdentity");
        if (!x.isBlank() && !y.isBlank()) return x.equals(y);
        if (text(a, "dbName").isBlank()
                || !text(a, "dbName").equalsIgnoreCase(text(b, "dbName"))
                || !text(a, "dbType").equals(text(b, "dbType"))) return false;
        if (!text(a, "dbSchema").isBlank()
                && !text(b, "dbSchema").isBlank()
                && !text(a, "dbSchema").equals(text(b, "dbSchema"))) return false;
        // The vendor service name is scoped to its Docker host, unlike a published DB endpoint.
        if (ComposeManager.usesPrivateMysql(a) && ComposeManager.usesPrivateMysql(b))
            return samePhysicalHost(a, b);
        String ah = text(a, "dbHost").isBlank() ? text(a, "host") : text(a, "dbHost"),
                bh = text(b, "dbHost").isBlank() ? text(b, "host") : text(b, "dbHost");
        String ap = text(a, "dbPort").isBlank() ? "3306" : text(a, "dbPort"),
                bp = text(b, "dbPort").isBlank() ? "3306" : text(b, "dbPort");
        if (!ap.equals(bp)) return false;
        if (sameHost(ah, bh)) return true;
        try {
            Set<java.net.InetAddress> addresses =
                    new HashSet<>(Arrays.asList(java.net.InetAddress.getAllByName(ah)));
            return Arrays.stream(java.net.InetAddress.getAllByName(bh))
                    .anyMatch(addresses::contains);
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean sameEndpoint(Map<String, Object> a, Map<String, Object> b) {
        return samePhysicalHost(a, b)
                && !text(a, "path").isBlank()
                && path(text(a, "path")).equals(path(text(b, "path")));
    }

    private boolean canRetryInstall(Map<String, Object> instance, Map<String, Object> target) {
        String id = text(instance, "id");
        return !id.isBlank() && sameEndpoint(instance, target)
                && "待检查".equals(text(instance, "status"))
                && map(instance, "connectionProfile").isEmpty() && !isLocked(id)
                && store.list("tasks").stream().anyMatch(task -> id.equals(text(task, "targetId"))
                        && "install".equals(text(task, "kind")) && "failed".equals(text(task, "state"))
                        && text(task, "executionEndedAt").isBlank());
    }

    // Host separation is not a guarantee of storage redundancy. Imported snapshots
    // describe the origin, so never infer locality from connection mode or IP alone.
    static Boolean separateRepositoryHost(Map<String, Object> source, Map<String, Object> repository) {
        String engine = text(source, "hostIdentity"), local = text(repository, "hostIdentity");
        String machine = text(source, "machineIdentity"), localMachine = text(repository, "machineIdentity");
        if (!engine.isBlank() && engine.equals(local) || !machine.isBlank() && machine.equals(localMachine)) return false;
        if (engine.isBlank() || local.isBlank() || engine.startsWith("machine:") || local.startsWith("machine:")
                || machine.isBlank() || localMachine.isBlank()) return null;
        return true;
    }

    private static boolean localRegistration(Map<String, Object> instance) {
        return "local".equals(instance.get("connection")) || bool(instance, "registeredLocally");
    }

    private boolean samePhysicalHost(Map<String, Object> a, Map<String, Object> b) {
        String ma = text(a, "machineIdentity"), mb = text(b, "machineIdentity");
        if (!ma.isBlank() && ma.equals(mb)) return true;
        String x = text(a, "hostIdentity"), y = text(b, "hostIdentity");
        if (x.startsWith("machine:") || y.startsWith("machine:"))
            return x.equals(y) || sameHost(text(a, "host"), text(b, "host"));
        return !x.isBlank() && !y.isBlank()
                ? x.equals(y)
                : sameHost(text(a, "host"), text(b, "host"));
    }

    private boolean sharesDirectory(Map<String, Object> a, Map<String, Object> b) {
        if (!samePhysicalHost(a, b) || text(a, "path").isBlank() || text(b, "path").isBlank())
            return false;
        try {
            Path x = Path.of(path(text(a, "path"))), y = Path.of(path(text(b, "path")));
            return x.startsWith(y) || y.startsWith(x);
        } catch (Exception ignored) {
            return true;
        }
    }

    private boolean sameHost(String a, String b) {
        return host(a).equals(host(b));
    }

    private String host(String value) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        return Set.of("localhost", "127.0.0.1", "::1").contains(v) ? "loopback" : v;
    }

    private String path(String value) {
        try {
            return Path.of(value).normalize().toString();
        } catch (Exception error) {
            return value;
        }
    }

    private boolean versionMatches(Map<String, Object> expected, Map<String, Object> actual) {
        return text(expected, "version").equals(text(actual, "version"))
                && path(text(expected, "path")).equals(path(text(actual, "path")));
    }

    private boolean coverageReady(Map<String, Object> instance) {
        Map<String, Object> environment = environmentConfig(instance);
        return "MySQL".equals(text(instance, "dbType"))
                && (!ComposeManager.isManagedEnterprise(instance) || ComposeManager.isVendorEnterprise(instance))
                && "single-compose".equals(text(environment, "deployment"))
                && "shared".equals(text(environment, "engineMode"));
    }

    private String protectionCoverageBlock(Map<String, Object> instance) {
        if (!"single-compose".equals(text(environmentConfig(instance), "deployment")))
            return "环境组成标记为多节点，当前只能核验一个 Compose 节点。请核对部署方式，多节点需分别保护各节点。";
        if (ComposeManager.isManagedEnterprise(instance) && !ComposeManager.isVendorEnterprise(instance))
            return "未识别到可备份的原厂企业版网关。请核对 APISIX、etcd 和内置 MySQL 的 Compose 配置，再验证实例连接。";
        return "无法核验当前数据库、数据引擎或各节点的完整保护范围。请在实例详情核对实际部署。";
    }

    private Map<String, Object> environmentConfig(Map<String, Object> instance) {
        Map<String, Object> e = new LinkedHashMap<>(map(instance, "environmentConfig"));
        e.putIfAbsent("deployment", "single-compose");
        e.putIfAbsent("engineMode", "unknown");
        e.putIfAbsent("engineProtection", "managed");
        return e;
    }

    private Map<String, Object> connectionSummary(
            Map<String, Object> instance, Map<String, String> credentials) {
        for (String key : List.of("sshUser", "sshPort", "dbUser"))
            if (credentials.containsKey(key) && !credentials.get(key).isBlank())
                instance.put(key, credentials.get(key));
        if (!"local".equals(text(instance, "connection")))
            instance.put(
                    "sshAuth",
                    !credentials.getOrDefault("privateKey", "").isBlank() ? "key" : "password");
        if (!credentials.getOrDefault("hostKey", "").isBlank())
            instance.put("hostFingerprint", credentials.get("hostKey"));
        return instance;
    }

    private Map<String, Object> profile(Map<String, Object> instance, long revision) {
        var result = obj(
                "id",
                "connection-" + text(instance, "id"),
                "revision",
                revision,
                "checkedAt",
                now(),
                "host",
                obj(
                        "mode",
                        text(instance, "connection"),
                        "user",
                        text(instance, "sshUser"),
                        "port",
                        instance.getOrDefault("sshPort", 22),
                        "auth",
                        text(instance, "sshAuth"),
                        "status",
                        needsHostConnection(instance) ? "pending" : "valid"));
        if (!vacant(instance))
            result.put("database", obj("user", text(instance, "dbUser"), "status", "valid"));
        return result;
    }

    private void requirePending(Map<String, Object> task) {
        if (!"pending_acceptance".equals(text(task, "state"))) throw conflict("该任务当前不处于待验收状态。");
        if (adminOperations.contains(text(task, "targetId")))
            throw conflict("目标实例正在验证管理员账号，请稍后继续验收。");
        if (store.list("tasks").stream().anyMatch(item -> "uninstall".equals(text(item, "kind"))
                && ACTIVE.contains(text(item, "state")) && text(task, "targetId").equals(text(item, "targetId"))))
            throw conflict("该实例正在处理卸载任务。");
    }

    private void requireEnvironment(String value) {
        if (!Set.of("生产", "预发布", "测试", "开发").contains(value)) throw bad("请选择生产、预发布、测试或开发环境。");
    }

    private String safeError(Exception error, Map<String, Object> command) {
        var diagnostic = OperationDiagnostic.find(error);
        if (diagnostic != null) return diagnostic.logMessage();
        String result = error.getMessage();
        if (result == null || result.isBlank()) result = "执行失败，请检查服务端日志和连接状态。";
        String cleaned = redact(result, command);
        return cleaned.substring(0, Math.min(cleaned.length(), 1500));
    }

    private String redact(String line, Map<String, Object> command) {
        String result = line == null ? "" : line;
        var records = new ArrayList<Map<String, Object>>();
        records.add(command);
        Set<String> ids = operationIds(command);
        if (!text(command, "newTargetId").isBlank()) ids.add(text(command, "newTargetId"));
        for (String id : ids) store.find("instances", id).ifPresent(records::add);
        for (var record : records) {
            try {
                for (var entry : secrets(record).entrySet())
                    if ((entry.getKey().toLowerCase(Locale.ROOT).contains("password")
                                    || entry.getKey().equals("privateKey")
                                    || entry.getKey().equals("passphrase")
                                    || entry.getKey().endsWith("Token")
                                    || entry.getKey().equals("runtimeDbUrl"))
                            && entry.getValue() != null
                            && !entry.getValue().isBlank())
                        result = result.replace(entry.getValue(), "[已隐藏]");
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    private static OperationsApiException mediaFailure(Exception error) {
        if (error instanceof OperationsApiException domain) return domain;
        if (error instanceof IllegalArgumentException) {
            String message = error.getMessage() == null ? "介质参数无效。" : error.getMessage();
            return bad(message.substring(0, Math.min(message.length(), 1500)));
        }
        return bad("介质读取或校验失败，请重新上传完整文件并核对清单与摘要。");
    }

    private static OperationsApiException connectionFailure(String title, Exception error, Map<String, String> credentials) {
        if (hasInterruptCause(error)) Thread.currentThread().interrupt();
        if (error instanceof OperationsApiException domain) return domain;
        var diagnostic = error instanceof ComposeManager.InstallationFilesUnavailable unavailable
                ? unavailable.diagnostic() : OperationDiagnostic.find(error);
        if (diagnostic != null)
            return new OperationsApiException(HttpStatus.BAD_REQUEST, title + " · " + diagnostic.step(), diagnostic);
        String step = "核对连接与部署配置";
        String reason = "未能核对目标服务器与 DataEase 的部署信息。";
        boolean retainDetails = true;
        if (error.getClass() == IllegalArgumentException.class || error.getClass() == IllegalStateException.class) {
            String message = Objects.toString(error.getMessage(), "");
            if (message.matches("^[\\p{IsHan}A-Za-z0-9 ].*[\\p{IsHan}].*$")) {
                reason = message;
                retainDetails = false;
            }
        }
        for (var entry : credentials.entrySet())
            if (Set.of("sshPassword", "dbPassword", "privateKey", "passphrase", "dataeaseAdminPassword")
                            .contains(entry.getKey())
                    && !entry.getValue().isBlank())
                reason = reason.replace(entry.getValue(), "[已隐藏]");
        reason = reason.substring(0, Math.min(reason.length(), 400));
        diagnostic = new OperationDiagnostic(step, reason, "核对连接账号和安装目录，再检查 Compose 与数据库配置。",
                "", retainDetails, "");
        return new OperationsApiException(HttpStatus.BAD_REQUEST, title + " · " + step, diagnostic);
    }

    private Map<String, String> credentials(Object input) {
        Map<String, String> result = new LinkedHashMap<>();
        if (input instanceof Map<?, ?> map)
            for (String key :
                    List.of(
                            "sshUser",
                            "sshPort",
                            "sshAuth",
                            "sshPassword",
                            "privateKey",
                            "passphrase",
                            "hostKey",
                            "dbUser",
                            "dbPassword",
                            "dataeaseAdminPassword")) {
                Object value = map.get(key);
                if (value != null) result.put(key, String.valueOf(value));
            }
        if (result.containsKey("sshAuth")
                && !Set.of("password", "key").contains(result.get("sshAuth")))
            throw bad("SSH认证方式无效。");
        if ("password".equals(result.get("sshAuth"))) {
            result.remove("privateKey");
            result.remove("passphrase");
        } else if ("key".equals(result.get("sshAuth"))) result.remove("sshPassword");
        return result;
    }

    private String duration(Map<String, Object> task) {
        try {
            return Duration.between(Instant.parse(text(task, "startedAt")), Instant.now())
                            .toSeconds()
                    + " 秒";
        } catch (Exception error) {
            return "—";
        }
    }

    private static String normalizeArch(String value) {
        return Set.of("aarch64", "arm64", "ARM64").contains(value)
                ? "arm64"
                : Set.of("x86_64", "amd64").contains(value) ? "x86_64" : value;
    }

    private static String major(String version) {
        return version.replaceFirst("^[vV]", "").split("\\.")[0];
    }

    private static int compareVersion(String a, String b) {
        String[] x = a.replaceFirst("^[vV]", "").split("\\."),
                y = b.replaceFirst("^[vV]", "").split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int c =
                    Integer.compare(
                            i < x.length ? Integer.parseInt(x[i]) : 0,
                            i < y.length ? Integer.parseInt(y[i]) : 0);
            if (c != 0) return c;
        }
        return 0;
    }

    private static boolean passed(List<Map<String, Object>> rows) {
        return !rows.isEmpty()
                && rows.stream()
                        .allMatch(
                                row ->
                                        Set.of("passed", "warning", "通过", "正常", "关注")
                                                .contains(text(row, "status")));
    }

    private static List<Map<String, Object>> normalizedChecks(List<Map<String, Object>> rows) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            copy.put("status", normalizedCheckStatus(row));
            result.add(copy);
        }
        return result;
    }

    private static String normalizedCheckStatus(Map<String, Object> check) {
        return switch (text(check, "status")) {
            case "passed", "通过", "正常" -> "passed";
            case "warning", "注意", "关注" -> "warning";
            default -> "blocked";
        };
    }

    private static String checkDescription(Map<String, Object> check) {
        String title = text(check, "title");
        if (title.isBlank()) title = text(check, "name");
        String detail = text(check, "detail");
        return title.isBlank() ? detail : detail.isBlank() ? title : title + " · " + detail;
    }

    private static String firstBlocked(List<Map<String, Object>> rows) {
        return rows.stream()
                .filter(row -> !Set.of("passed", "warning").contains(text(row, "status")))
                .map(row -> text(row, "title") + "：" + text(row, "detail"))
                .findFirst()
                .orElse("预检查未通过。");
    }

    private static Map<String, Object> check(String title, String detail, boolean passed) {
        return obj("title", title, "detail", detail, "status", passed ? "passed" : "blocked");
    }

    private static Map<String, Object> pausedAutomation() {
        return obj("sync", false, "reports", false, "alerts", false);
    }

    private static String label(String kind) {
        if (kind.equals("release")) return "开放业务访问";
        return Map.of(
                        "install",
                        "安装实例",
                        "upgrade",
                        "离线升级",
                        "migrate",
                        "V2 → V3 迁移",
                        "backup",
                        "创建备份",
                        "restore",
                        "还原备份",
                        "check",
                        "健康检查",
                        "service",
                        "服务操作",
                        "plugin",
                        "插件安装",
                        "automation",
                        "自动任务恢复",
                        "uninstall",
                        "卸载 DataEase")
                .getOrDefault(kind, kind);
    }

    private static boolean expired(Map<String, Object> record) {
        try {
            return Instant.parse(text(record, "expiresAt")).isBefore(Instant.now());
        } catch (Exception error) {
            return true;
        }
    }

    private static String now() {
        return Instant.now().toString();
    }

    private static String id(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    private static String required(Map<String, Object> map, String key) {
        String value = text(map, key);
        if (value.isBlank()) throw bad("缺少参数：" + key);
        return value;
    }

    private static String text(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static long number(Map<String, Object> map, String key) {
        try {
            return Long.parseLong(text(map, key));
        } catch (Exception error) {
            return 0;
        }
    }

    private static boolean bool(Map<String, Object> map, String key) {
        return Boolean.TRUE.equals(map.get(key)) || "true".equalsIgnoreCase(text(map, key));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : new LinkedHashMap<>();
    }

    private static Map<String, Object> map(Map<String, Object> map, String key) {
        return castMap(map.get(key));
    }

    private static List<String> strings(Object value) {
        return value instanceof Iterable<?> items ? iterableStrings(items) : new ArrayList<>();
    }

    private static List<String> iterableStrings(Iterable<?> items) {
        List<String> result = new ArrayList<>();
        items.forEach(item -> result.add(String.valueOf(item)));
        return result;
    }

    private static List<Map<String, Object>> maps(Object value) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (value instanceof Iterable<?> values)
            values.forEach(item -> result.add(new LinkedHashMap<>(castMap(item))));
        return result;
    }

    private static Map<String, Object> obj(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2)
            result.put(String.valueOf(values[i]), values[i + 1]);
        return result;
    }

    private static OperationsApiException bad(String message) {
        return OperationsApiException.badRequest(message);
    }

    private static OperationsApiException conflict(String message) {
        return OperationsApiException.conflict(message);
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }
}
