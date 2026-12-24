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
import com.dataease.migration.operations.media.MediaProgress;
import com.dataease.migration.operations.media.PluginMarketplace;
import com.dataease.migration.service.DataEaseVersionValidator;
import com.dataease.migration.service.MigrationService;
import com.dataease.migration.service.SshCommandExecutor;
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
            Set.of("install", "upgrade", "migrate", "backup", "restore", "plugin", "service", "automation", "uninstall");
    private static final Set<String> ACCEPTANCE_KINDS = Set.of("install", "upgrade", "migrate", "restore", "plugin");
    private static final Set<String> INSTANCE_ENVIRONMENTS = Set.of("生产", "预发布", "测试", "开发");
    private static final String REGISTER_TARGET_STAGE = "登记并复核目标身份";
    private static final String RUNTIME_CHECK_STAGE = "核验应用、数据库与自动任务";
    private static final String V2_REMAINS_STOPPED = "V2 应用迁移前已停止，未自动启动。";
    private static final String START_SERVICES = "启动服务并核验自动任务保护";
    private static final String EXTERNAL_SCHEMA_RECHECK = "复核外部 MySQL 身份与空库";
    private static final String STOP_SOURCE_MYSQL_STAGE = "停止原 V2 内置 MySQL";
    private static final String PLUGIN_GUARD_START = "启动应用并暂停自动任务";
    private static final String PLUGIN_SUBMIT = "调用DataEase安装接口并核验登记";
    private static final String SWITCH_DECTL_STAGE = "将全局 dectl 切换至 V3";
    private static final String ABORT_ACCEPTANCE_STAGE = "停止目标并结束任务";
    private static final String UPGRADE_ROLLBACK_STAGE = "恢复升级前的版本和数据";
    private static final String UPGRADE_TARGET_RECHECK = "复核升级目标";
    private static final String UPGRADE_PLUGINS_RECHECK = "复核企业版插件兼容性";
    private static final String UPGRADE_ROLLBACK_RECHECK = "复核原厂部署与回退条件";
    private static final String UPGRADE_SPACE_RECHECK = "复核升级磁盘空间";
    private static final String PLUGIN_TARGET_RECHECK = "复核插件安装目标";
    private static final String RESTORE_TARGET_RECHECK = "复核备份与恢复目标";
    private static final String MIGRATION_ENDPOINT_RECHECK = "复核两端连接与执行条件";
    private static final String MIGRATION_WRITE_RECHECK = "写入前核对数据库与停服状态";
    private static final String SERVICE_SNAPSHOT = "核对停服前的运行状态";
    private static final String BACKUP_RECHECK = "核对实际备份范围";
    private static final String AUTOMATION_RECHECK = "复核运行状态、目标身份与调度清单";
    private static final String AUTOMATION_PAUSE = "暂停后续调度";
    private static final String AUTOMATION_VERIFY = "核验调度器与实例状态";
    private static final String AUTOMATION_RESTORE = "更新授权清单并核验调度状态";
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
    private static final String UNINSTALL_RECHECK = "核对卸载目标与安装归属";
    private static final String UNINSTALL_REMOVE = "移除实例容器与闲置镜像，归档数据";
    private static final String ARCHIVE_CLEANUP = "清理本次卸载归档";
    private static final String ARCHIVE_BLOCKED = "请核对原服务器、Docker 服务和归档权限，确认没有容器或挂载占用后重试。";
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
    // The backup volume stays on the controller when a local deployment is removed.
    // Read this host's identity once, independently of which instance represents it.
    private volatile Map<String, Object> repositoryIdentity = Map.of();
    private final Set<String> adminOperations = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, FutureTask<Map<String, Object>>> packageChecks = new ConcurrentHashMap<>();
    private final Map<String,Integer> mediaReaders = new HashMap<>();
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

    // A pause cannot wait behind a queue of backups or migrations.
    private final ExecutorService pauseExecutor = new ThreadPoolExecutor(
            0, 4, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
            runnable -> new Thread(runnable, "operations-pause"));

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
        recoverBackupPublications();
        recoverPlanSubmissions();
        var interrupted = Set.of("checking_acceptance", "queued", "running", "aborting", "accepting", "reconciling");
        for (String taskId : store.taskIdsInStates(interrupted)) {
            var task = store.get("tasks", taskId);
            String state = text(task, "state");
            var verificationTarget = interruptedVerificationTarget(task);
            if (verificationTarget.isPresent()) {
                String detail = "运维服务重启时中断了运行核验，请重新核验。";
                markStageFailed(task, detail);
                var acceptance = new LinkedHashMap<>(map(task, "acceptance"));
                acceptance.putAll(obj("checks", List.of(), "automatedPassed", false));
                acceptance.remove("checkedAt");
                task.putAll(obj("state", "pending_acceptance", "status", "待验收", "progress", 100,
                        "error", detail, "currentCheck", "", "liveChecks", List.of(), "acceptance", acceptance));
                task.remove("currentCheckStartedAt");
                task.remove("stageActivity");
                task.putIfAbsent("executionEndedAt", now());
                task.put("duration", duration(task));
                appendLog(task, detail);
                var target = verificationTarget.get();
                target.put("status", "待验收");
                store.saveInstanceAndTask(target, task);
                continue;
            }
            // saveInstanceAndTask commits the verified old deployment and this flag
            // together. A restart before the final log write must not reopen recovery.
            if (Set.of("running", "aborting").contains(state) && "upgrade".equals(text(task, "kind"))
                    && componentUpgrade(task) && bool(task, "upgradeRecovered")) {
                String result = "已回退到升级前的版本和数据，自动任务保持暂停。";
                finishStage(task, "passed", result);
                task.putAll(obj("state", "failed", "status", "失败", "endedAt", now(), "duration", duration(task),
                        "error", (text(task, "failureReason") + " " + result).trim()));
                store.put("tasks", text(task, "id"), task);
                continue;
            }
            // Teardown, the vacant slot and the archive receipt were committed together.
            // Do not inspect the old Compose directory or replay permanent deletion on restart.
            if ("uninstall".equals(task.get("kind")) && bool(task, "uninstallCommitted")) {
                finishInterruptedCleanup(task);
                store.put("tasks", text(task, "id"), task);
                continue;
            }
            boolean neverStarted = "queued".equals(state) && !hasExecutionEvidence(task);
            if (MUTATIONS.contains(text(task, "kind")) && !neverStarted
                    && ("reconciling".equals(state) || !readOnlyStage(task))) {
                markReconciliationRequired(
                        text(task, "id"),
                        null,
                        "service_restart",
                        "运维中心重启，无法确认原任务的进程或 SQL 是否已结束。");
                continue;
            }
            task.put("state", "failed");
            boolean untouched = neverStarted || "checking".equals(preparationPhase(task));
            if (untouched) task.put("targetUnchanged", true);
            task.put("status", "失败");
            task.put("endedAt", now());
            task.put("failureStage", text(task, "currentStage"));
            task.put(
                    "error",
                    neverStarted
                            ? "运维服务重启；该排队任务没有开始执行，未自动续跑，请重新预检查。"
                            : !text(task, "automationPausedAt").isBlank()
                            ? "调度器已确认暂停，后续核验因运维服务重启中断。请刷新实际状态。"
                            : "只读检查在服务重启时中断，未自动续跑，可重新运行检查。");
            markStageFailed(task, text(task, "error"));
            if (!untouched || !restorePendingRegistration(task)) store.put("tasks", taskId, task);
        }
    }

    private void recoverBackupPublications() {
        for (var receipt : store.list("pendingBackups")) {
            String id = text(receipt, "id");
            try {
                if (store.find("backups", id).isPresent() || store.find("retiredBackups", id).isPresent()) {
                    store.remove("pendingBackups", id);
                    continue;
                }
                media.getPath(receipt);
                var verified = execution.verifyBackup(receipt);
                if (!id.equals(text(verified, "id")) || !"backup".equals(verified.get("kind"))
                        || !text(receipt, "sha256").equals(verified.get("sha256"))) throw conflict("备份身份不符。");
                // Never infer a completed task, rollback point or active plan from a recovered file.
                var recovered = new LinkedHashMap<>(receipt);
                recovered.remove("stagingDirectory");
                recovered.put("verifiedFileState", verified.get("verifiedFileState"));
                recovered.put("lastCheckedAt", verified.get("lastCheckedAt"));
                recovered.putAll(obj("interruptedCopy", true, "createdAt", text(verified, "date")));
                store.publishBackup(recovered);
                platformLogs.publish(PlatformLogs.Level.INFO, "备份恢复", "中断的备份已重新校验并补登记。", id);
            } catch (Exception unavailable) {
                platformLogs.publish(PlatformLogs.Level.WARN, "备份恢复",
                        "待登记备份未通过核对。请检查备份卷和文件完整性，恢复后重启重试。", id);
            }
        }
    }

    private Optional<Map<String, Object>> interruptedVerificationTarget(Map<String, Object> task) {
        if (!ACCEPTANCE_KINDS.contains(text(task, "kind"))) return Optional.empty();
        String state = text(task, "state"), stage = text(task, "currentStage");
        // A legacy worker used running / accepting for the check as well as the cutover.
        boolean verifying = "checking_acceptance".equals(state)
                ? stage.isBlank() || REGISTER_TARGET_STAGE.equals(stage) || RUNTIME_CHECK_STAGE.equals(stage)
                : Set.of("running", "accepting").contains(state) && RUNTIME_CHECK_STAGE.equals(stage);
        var snapshot = map(task, "targetInstanceSnapshot");
        String targetId = text(task, "targetId");
        if (!verifying || targetId.isBlank() || !targetId.equals(text(snapshot, "id"))) return Optional.empty();
        return store.find("instances", targetId).filter(target ->
                Set.of("核验中", "待验收").contains(text(target, "status"))
                        && sameTaskDeployment(target, snapshot)
                        && text(target, "hostIdentity").equals(text(snapshot, "hostIdentity"))
                        && text(target, "databaseIdentity").equals(text(snapshot, "databaseIdentity")));
    }

    private boolean restorePendingRegistration(Map<String, Object> task) {
        return restorePendingRegistration(task, List.of());
    }

    private boolean restorePendingRegistration(Map<String, Object> task, List<Map<String, Object>> checked) {
        var command = map(task, "command");
        String id = text(command, "newTargetId");
        if (id.isBlank() || !id.equals(text(task, "targetId")) || bool(task, "dataChanged")
                || bool(task, "deploymentStarted")) return false;
        var pending = store.find("instances", id).orElse(Map.of());
        var original = map(command, "registeredHostSnapshot");
        if (original.isEmpty()) original = map(task, "retryRegistration");
        if (!original.isEmpty()) {
            boolean confirmed = "resolved".equals(text(map(task, "reconciliation"), "status"))
                    && "状态待确认".equals(text(pending, "status")) && text(task, "id").equals(text(pending, "deploymentId"));
            if (!id.equals(text(original, "id")) || !confirmed && !Set.of("待安装", "恢复准备中").contains(text(pending, "status"))
                    || pending.containsKey("stagedMysqlContainer")
                    || !text(pending, "deploymentId").isBlank() && !text(task, "id").equals(text(pending, "deploymentId")))
                return false;
            var registrations = new ArrayList<>(checked);
            registrations.add(original);
            store.saveInstancesAndTask(registrations, task);
        } else if (!store.discardPendingTarget(task, checked)) return false;
        String created = text(pending, "initialAdminCredentialRef");
        if (!created.equals(text(original, "initialAdminCredentialRef"))) discardSubmissionCredential(created);
        return true;
    }

    @PreDestroy
    public void close() {
        pauseExecutor.shutdownNow();
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS) || !pauseExecutor.awaitTermination(30, TimeUnit.SECONDS))
                properties.retainLockUntilProcessExit();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            properties.retainLockUntilProcessExit();
        }
    }

    public Map<String, Object> state() {
        return state(null);
    }

    public record TaskWindow(String history, int page, String query, String filter, String focus) {
        private static final int SIZE = 25;

        public TaskWindow {
            if (!Set.of("", "tasks", "restore").contains(history) || page < 1 || query.length() > 256
                    || filter.length() > 30 || focus.length() > 128) throw bad("任务列表查询条件无效。");
            query = query.strip().toLowerCase(Locale.ROOT);
        }

        private boolean matches(Map<String,Object> task, String status, boolean running) {
            if (history.isEmpty() || "restore".equals(history) && !"restore".equals(task.get("kind"))) return false;
            if (!"全部".equals(filter) && !("执行中".equals(filter) && running)) {
                String label = "待验收".equals(status) ? "待处理"
                        : "成功".equals(status) && needsAttention(task) ? "关注" : status;
                if (!filter.equals(label) && !filter.equals(text(task, "scope"))) return false;
            }
            if (query.isEmpty()) return true;
            var source = map(task, "instanceSnapshot");
            String title = "automation".equals(task.get("kind"))
                    ? label("automation", map(task, "command")) : text(task, "title");
            return String.join(" ", title, text(task, "id"), text(task, "host"), text(task, "instanceName"),
                    text(source, "name"), text(source, "host"), text(task, "targetName"), text(task, "version"))
                    .toLowerCase(Locale.ROOT).contains(query);
        }
    }

    // Only the response is windowed. Recovery, locks and protection are derived
    // from the complete ordered history above the presentation layer.
    private List<Map<String,Object>> visibleTasks(TaskWindow window, List<Map<String,Object>> tasks,
            Map<String, Map<String,Object>> instances, Set<String> pending, Map<String,Object> result) {
        Set<String> selected = new HashSet<>(pending);
        selected.add(window.focus());
        for (var plan : store.list("plans")) selected.add(text(plan, "lastTaskId"));
        for (var plan : store.list("healthPlans")) selected.add(text(plan, "lastTaskId"));
        Set<String> latest = new HashSet<>(), latestWrite = new HashSet<>(), release = new HashSet<>();
        List<String> matches = new ArrayList<>();
        var focus = tasks.stream().filter(row -> window.focus().equals(row.get("id"))).findFirst().orElse(Map.of());
        String protection = text(focus, "targetBackupId");
        selected.add(text(focus, "inheritedProtectionTaskId"));
        int running = 0, waiting = 0, failed = 0;
        for (int i = 0; i < tasks.size(); i++) {
            var task = tasks.get(i);
            String id = text(task, "id"), status = text(task, "status"), targetId = text(task, "targetId");
            boolean busy = Set.of("排队中", "执行中", "终止中", "核查中").contains(status);
            if (busy) running++;
            if ("待验收".equals(status)) waiting++;
            if (Set.of("失败", "已中断", "状态待确认").contains(status)) failed++;
            if (window.matches(task, status, busy)) matches.add(id);
            if (i < 5 || busy || ACTIVE.contains(text(task, "state")) || retainedArchive(task)) selected.add(id);
            if (!protection.isBlank() && "restore".equals(task.get("kind")) && protection.equals(task.get("backupId"))
                    && targetId.equals(focus.get("targetId")) && "succeeded".equals(task.get("state"))) selected.add(id);
            var target = instances.get(targetId);
            boolean current = target != null && !vacant(target) && currentDeployment(target, task);
            if (current && bool(task, "dataChanged") && latestWrite.add(targetId)) selected.add(id);
            if (current && task.containsKey("packageSnapshot") && !bool(task, "upgradeRecovered")
                    && Set.of("install", "upgrade", "migrate", "restore").contains(text(task, "kind"))
                    && ("succeeded".equals(task.get("state")) || bool(task, "dataChanged")) && release.add(targetId))
                selected.add(id);
            if (!Set.of("成功", "失败", "已中断", "已取消").contains(status)) continue;
            if (target != null && (current || vacant(target)) && latest.add(targetId)) selected.add(id);
            String sourceId = text(task, "instanceId");
            var source = instances.get(sourceId);
            if (!targetId.equals(sourceId) && source != null && !latest.contains(sourceId)
                    && (vacant(source) || sameTaskDeployment(source, map(task, "instanceSnapshot")))) {
                latest.add(sourceId);
                selected.add(id);
            }
        }
        result.put("taskCounts", obj("total", tasks.size(), "running", running, "waiting", waiting, "failed", failed));
        if (!window.history().isEmpty()) {
            int pages = Math.max(1, (matches.size() + TaskWindow.SIZE - 1) / TaskWindow.SIZE);
            int page = Math.min(window.page(), pages), first = (page - 1) * TaskWindow.SIZE;
            var ids = matches.subList(first, Math.min(first + TaskWindow.SIZE, matches.size()));
            selected.addAll(ids);
            result.put("taskPage", obj("page", page, "pages", pages, "total", matches.size(), "ids", ids));
        }
        return tasks.stream().filter(task -> selected.contains(task.get("id"))).toList();
    }

    public synchronized Map<String, Object> state(TaskWindow window) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("containerized", execution.containerized());
        result.put("localManagement", execution.localManagement());
        result.put("remoteOnly", HostCommands.REMOTE_ONLY);
        if (execution.localManagement()) result.put("localInstallPaths", execution.localInstallPaths());
        var tasks = newestTasks();
        var inventory = instanceInventory(HostCommands.REMOTE_ONLY);
        var instances = inventory.instances();
        result.put("serverCount", inventory.serverCount());
        var repositoryHost = repositoryIdentity;
        Map<String, Map<String, Object>> instancesById = new HashMap<>();
        for (var instance : instances) instancesById.put(text(instance, "id"), instance);
        Map<String, Map<String, Object>> completedDrills = new HashMap<>();
        Map<String, Map<String, Object>> completedRestores = new HashMap<>();
        Map<String, Map<String, Object>> latestMigrations = new HashMap<>();
        Map<String, Map<String, Object>> latestRestores = new HashMap<>();
        var pending = pendingProtection(tasks);
        var protectedBackups = backupReferences(tasks, pending);
        var tasksById = new HashMap<String, Map<String,Object>>();
        if (window != null) for (var task : tasks) tasksById.put(text(task, "id"), task);
        Set<String> resourceCopies = new HashSet<>();
        Set<String> preRestoreCopies = new HashSet<>();
        for (var task : tasks) {
            String kind = text(task, "kind");
            if (!"migrate".equals(kind) && !"restore".equals(kind)) continue;
            if ("restore".equals(kind) && !text(task, "targetResourceBackupId").isBlank())
                resourceCopies.add(text(task, "targetResourceBackupId"));
            if ("restore".equals(kind) && !text(task, "targetBackupId").equals(text(task, "backupId")))
                preRestoreCopies.add(text(task, "targetBackupId"));
            if (!bool(task, "dataChanged")) continue;
            String targetId = text(task, "targetId");
            var target = instancesById.get(targetId);
            if (target == null && !targetId.isBlank()) {
                var previous = map(task, "targetInstanceSnapshot");
                if (!targetId.equals(text(previous, "id"))) continue;
                var matches = instances.stream().filter(candidate -> !vacant(candidate)
                        && BackupService.readoptedVendorDeployment(previous, candidate)).limit(2).toList();
                if (matches.size() != 1) continue;
                target = matches.get(0);
                targetId = text(target, "id");
            }
            if (target == null || !currentDeployment(target, task)) continue;
            if ("migrate".equals(kind)) latestMigrations.putIfAbsent(targetId, task);
            // Keep the latest database change, including restores with no migration history.
            // A later resources-only restore must not hide this boundary.
            else if (!latestMigrations.containsKey(targetId)
                    && Set.of("整体备份", "数据备份").contains(text(task, "scope")))
                latestRestores.putIfAbsent(targetId, task);
        }
        for (var task : tasks) {
            if ("restore".equals(text(task, "kind")) && verifiedCompletion(task) && !text(task, "backupId").isBlank()) {
                var history = "rehearsal".equals(text(task, "restorePurpose")) ? completedDrills : completedRestores;
                history.putIfAbsent(text(task, "backupId"), task);
            } else if ("upgrade".equals(text(task, "kind")) && componentUpgrade(task)
                    && bool(task, "upgradeRecovered") && !text(task, "endedAt").isBlank()
                    && !text(task, "targetBackupId").isBlank()) {
                completedRestores.putIfAbsent(text(task, "targetBackupId"), task);
            }
        }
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
                case "tasks" -> window == null ? tasks : visibleTasks(window, tasks, instancesById, pending, result);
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
                        var slots = inventory.byServer().get(serverKey(instance));
                        if (slots.size() > 1 && !bool(instance, "localBuiltin")) {
                            instance.put("registrationCount", slots.size());
                            instance.put("removalRevision", removalRevision(slots));
                        }
                        continue;
                    }
                    normalizeHealth(instance);
                    instance.put("canInstallAlongside", canInstallAlongside(instance));
                    if (legacyBindings(instance)) {
                        instance.put("needsComposeRestart", true);
                        if ("隔离运行".equals(text(instance, "status"))) instance.put("status", "运行中");
                    }
                    clearLegacyBindings(instance);
                    String recovery = recoveryTaskId(instance, tasks, pending);
                    if (!recovery.isEmpty()) instance.put("recoveryTaskId", recovery);
                    if (!recovery.isEmpty() || needsRecoveryMarker(instance, tasks)) instance.put("recoveryRequired", true);
                    var change = latestAcceptanceChange(instance, tasks);
                    instance.put("latestChangeTaskId", text(change, "id"));
                    instance.put("canManageAutomation", automationBlockReason(instance, change).isEmpty());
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
                    var active = activeInstanceTasks(text(instance, "id"), tasks);
                    instance.put("hasSavedDataEaseAdmin", !refs.isEmpty());
                    instance.put("canViewDataEaseAdmin", !refs.isEmpty() && adminTargetReady(instance, active, AdminAction.VIEW));
                    instance.put("canSaveDataEaseAdmin", adminTargetReady(instance, active, AdminAction.SAVE));
                    instance.put("canResetDataEaseAdmin", adminTargetReady(instance, active, AdminAction.RESET));
                    if ("已停止".equals(text(instance, "status")) && accountOperationSupported(instance)
                            && !bool(instance, "recoveryRequired") && text(instance, "readOnlyReason").isBlank()
                            && text(instance, "archivedByMigrationTo").isBlank() && active.isEmpty())
                        instance.put("adminRequiresStart", true);
                    if (refs.isEmpty() && "migrate".equals(text(accounts, "kind")) && verifiedCompletion(accounts))
                        instance.put("usesMigratedAdmin", true);
                }
            } else if (!collection.equals("tasks")) Collections.reverse(records);
            result.put(collection, records.stream().map(record -> switch (collection) {
                case "downloads" -> com.dataease.migration.operations.media.PackageDownloadService.publicView(record);
                case "packages", "plugins" -> publicRecord(media.catalogueEntry(record));
                case "instances" -> instanceView(record);
                case "tasks" -> {
                    var task = taskView(record, instancesById.get(text(record, "targetId")), instances, true);
                    var source = instancesById.get(text(record, "instanceId"));
                    if (source != null && !text(record, "instanceId").equals(text(record, "targetId")))
                        task.put("currentSource", sameTaskDeployment(source, map(record, "instanceSnapshot")));
                    yield task;
                }
                case "backups" -> {
                    var backup = publicRecord(record);
                    var producer = tasksById.get(text(record, "taskId"));
                    if (producer != null && !record.containsKey("importedAt"))
                        backup.put("producingTask", publicRecord(selectFields(producer, "id", "title", "kind",
                                "targetBackupId", "sourceBackupId", "targetResourceBackupId")));
                    backup.put("cleanupBlocked", backupBlock(record, protectedBackups));
                    if (BackupService.MIXED_RELEASE.equals(record.get("status")))
                        backup.put("releaseIssue", BackupService.releaseMismatch(record).getMessage());
                    // Older pre-restore copies may describe a release switch in progress.
                    if (preRestoreCopies.contains(text(record, "id")) && BackupService.checksRelease(record)
                            && !bool(record, "releaseChecked") && "已校验".equals(record.get("status")))
                        backup.put("status", "待复核");
                    String fileState = media.checkListedBackup(record, backup);
                    backup.put("cleanupRevision", backupRevision(record, fileState));
                    if (fileState.isEmpty() && text(backup, "cleanupBlocked").isEmpty())
                        backup.put("cleanupBlocked", "无法核对原文件，请检查备份库后刷新。");
                    if (BackupService.ORIGINAL_ENTERPRISE.equals(record.get("restoreMode"))) {
                        var snapshot = map(record, "instanceSnapshot");
                        String rebuildIssue = BackupService.rebuildIdentityIssue(record);
                        if (!rebuildIssue.isBlank()) backup.put("rebuildIssue", rebuildIssue);
                        backup.put("sourceHostIds", instances.stream()
                                .filter(item -> BackupService.matchesSourceHost(snapshot, item))
                                .map(item -> text(item, "id")).toList());
                    }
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
                    var migration = current ? latestMigrations.get(text(instance, "id")) : null;
                    var restore = current ? latestRestores.get(text(instance, "id")) : null;
                    boolean beforeMigration = predatesChange(record, migration);
                    backup.put("beforeMigration", beforeMigration);
                    backup.put("restoreResourceCopy", resourceCopies.contains(text(record, "id")));
                    if (restoredMigrationProtection(migration, restore)
                            && text(record, "id").equals(text(restore, "backupId")))
                        backup.put("restoredProtection", true);
                    else if (predatesChange(record, restore))
                        backup.put("beforeRestore", true);
                    var drill = completedDrills.get(text(record, "id"));
                    if (drill != null)
                        backup.put("lastDrillAt", text(map(drill, "acceptance"), "completedAt"));
                    var restored = completedRestores.get(text(record, "id"));
                    if (restored != null) {
                        boolean rollback = "upgrade".equals(text(restored, "kind"));
                        backup.put("lastRestoredAt", rollback ? text(restored, "endedAt")
                                : text(map(restored, "acceptance"), "completedAt"));
                        backup.put("lastRestoreKind", rollback ? "rollback" : "restore");
                    }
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
            boolean local = existing != null && "local".equals(existing.get("connection"));
            var observed = execution.localHost(local ? text(existing, "machineIdentity") : "");
            repositoryIdentity = Map.of("machineIdentity", text(observed, "machineIdentity"),
                    "hostIdentity", text(observed, "hostIdentity"));
            if (existing != null && (!local || isLocked(text(existing, "id")))) return;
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
        try (var connections = execution.commandScope()) {
            return SshCommandExecutor.withConnectionProbe(() -> probeInstance(request));
        }
    }

    private Map<String, Object> probeInstance(Map<String, Object> request) throws Exception {
        Map<String, Object> config = inputConfig(map(request, "config"));
        requireEnvironment(text(config, "environment"));
        if (config.containsKey("dbPort")) {
            String port = text(config, "dbPort");
            if (!port.matches("[0-9]{1,5}") || Integer.parseInt(port) < 1 || Integer.parseInt(port) > 65535)
                throw bad("数据库端口须为 1 到 65535 之间的整数。");
        }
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
                instanceView(instance),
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

    private record InstanceInventory(List<Map<String, Object>> instances,
            Map<String, List<Map<String, Object>>> byServer) {
        int serverCount() { return byServer.size(); }
    }

    private String removalRevision(List<Map<String, Object>> slots) {
        if (slots.size() == 1) return "";
        var revisions = new TreeMap<String, Long>();
        for (var slot : slots) revisions.put(text(slot, "id"), number(slot, "revision"));
        return fingerprint(obj("registrations", revisions));
    }

    // Always include hidden local records in duplicate and deployment conflict checks.
    private InstanceInventory instanceInventory() {
        return instanceInventory(false);
    }

    // An uninstalled entry represents spare capacity on the server, not another deployment.
    // Keep individual IDs for version-specific operations, task history and protection backups.
    private InstanceInventory instanceInventory(boolean remoteOnly) {
        var records = store.list("instances");
        if (remoteOnly) records.removeIf(record -> "local".equals(record.get("connection")));
        var byServer = new HashMap<String, List<Map<String, Object>>>();
        var representatives = new HashMap<String, Map<String, Object>>();
        for (var record : records) {
            byServer.computeIfAbsent(serverKey(record), key -> new ArrayList<>()).add(record);
            representatives.merge(serverKey(record), record, (first, next) -> {
                if (!vacant(first)) return first;
                if (!vacant(next) || bool(next, "localBuiltin") && !bool(first, "localBuiltin")) return next;
                return first; // SQLite returns the original registration before migration targets.
            });
        }
        records.removeIf(record -> vacant(record) && representatives.get(serverKey(record)) != record);
        return new InstanceInventory(records, byServer);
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
        if (bool(instance, "entryRequired")) throw bad("请选择业务入口并重新识别。");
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
        try (var connections = execution.commandScope()) {
            return SshCommandExecutor.withConnectionProbe(() -> verifyAndSaveConnection(id, request));
        }
    }

    private Map<String, Object> verifyAndSaveConnection(String id, Map<String, Object> request)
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
        // A passphrase belongs to one key. A replacement may be unencrypted.
        if (!supplied.getOrDefault("privateKey", "").isBlank()) updated.remove("passphrase");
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
            } else {
                var candidate = new LinkedHashMap<>(previous);
                if (!text(request, "businessPort").isBlank() && ComposeManager.isVendorEnterprise(previous)) {
                    candidate.put("port", text(request, "businessPort"));
                    candidate.put("businessProxy", true);
                }
                found = execution.inspectConnection(candidate, updated);
            }
        } catch (Exception error) {
            throw connectionFailure("连接更新失败", error, updated);
        }
        synchronized (this) {
            Map<String, Object> current = requireUnlocked(id);
            if (number(current, "revision") != number(previous, "revision"))
                throw conflict("连接配置已变化，请重新打开维护。");
            String old = text(current, "credentialRef");
            boolean changedVersion = !Objects.equals(current.get("version"), found.instance().get("version"));
            if (!vacant(previous)) current.keySet().removeAll(Set.of("mysqlContainerIp", "privateMysql", "reportedVersionImage",
                    "databaseRouteVerified", "mysqlPublication", "businessPorts", "businessProxy", "readOnlyReason"));
            current.putAll(cleanConfig(found.instance()));
            if (changedVersion) {
                clearHealthReport(current);
                current.remove("automation");
                current.remove("automationCheckedAt");
            }
            if (text(current, "machineIdentity").isBlank() && !text(found.instance(), "machineIdentity").isBlank())
                current.put("machineIdentity", found.instance().get("machineIdentity"));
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
            if ("shared".equals(environment.get("engineMode"))) {
                environment.remove("engineHost");
                environment.remove("engineRef");
            }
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
        var instance = requireUnlocked(id);
        if (vacant(instance) && bool(instance, "localBuiltin")) throw conflict("本机由运维中心自动纳管，无需删除。");
        requireRevision(instance, request);
        if (!text(instance, "name").equals(required(request, "confirmTargetName")))
            throw conflict("实例名称或配置已变化，请刷新并重新确认。");
        // A visible vacant row represents the whole empty server. Recheck every
        // registration under the task lock before changing any of them.
        var slots = vacant(instance) ? instanceInventory().byServer().get(serverKey(instance)) : List.of(instance);
        if (!removalRevision(slots).equals(text(request, "removalRevision")))
            throw conflict("同机登记已变化，请刷新后重新确认移除范围。");
        var ids = new LinkedHashSet<String>();
        var references = new LinkedHashSet<String>();
        for (var slot : slots) {
            String slotId = text(slot, "id");
            if (!slotId.equals(id)) requireUnlocked(slotId);
            if (vacant(instance) && (!vacant(slot) || bool(slot, "localBuiltin") || bool(slot, "recoveryRequired")))
                throw conflict("同机仍有部署或待恢复记录，不能移除整台服务器。");
            ids.add(slotId);
            String reference = text(slot, "credentialRef");
            if (!reference.isBlank()) references.add(reference);
        }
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
        store.removeInstances(ids, references, replacement);
        references.forEach(this::removeRetiredConnection);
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
        if (command.containsKey("installHostId")) {
            if (!input.isEmpty()) throw bad("同机另装沿用原实例连接，无需重新提供凭据。");
            input.putAll(sshCredentials(secrets(installHost(command))));
        }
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
        if (scheduledPlan != null) {
            command.put("planId", scheduledPlan.get("id"));
            command.put("planScheduledFor", scheduledPlan.get("lastScheduledFor"));
        }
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
                    task = queueChecked(command, request, review, null);
                } catch (Exception failure) {
                    String reference = text(command, "credentialRef");
                    // A dispatch failure can occur after the task and its credentials have been committed.
                    if (!reference.isBlank()) reserving = store.taskIndex().stream()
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
        if (command.containsKey("externalDatabaseIdentity"))
            candidate.put("externalDatabaseIdentity", command.get("externalDatabaseIdentity"));
        if (command.containsKey("manualTargetDigest"))
            candidate.put("manualTargetDigest", command.get("manualTargetDigest"));
        if (command.containsKey("vendorRollbackPackageId"))
            candidate.put("vendorRollbackPackageId", command.get("vendorRollbackPackageId"));
        if (command.containsKey("protectionTargetVersion"))
            candidate.put("protectionTargetVersion", command.get("protectionTargetVersion"));
        if (command.containsKey("independentProject"))
            candidate.put("independentProject", command.get("independentProject"));
        if (command.containsKey("runtimeBootstrap"))
            candidate.put("runtimeBootstrap", command.get("runtimeBootstrap"));
        if (!fingerprint(candidate).equals(text(stored, "fingerprint")))
            throw conflict("操作配置或环境已变化，请重新预检查并确认目标。");
        // Match checkAndSubmit: reject a mistyped target before probing either host.
        // queueChecked checks it again under the lock after the remote checks.
        synchronized (this) {
            requireTargetConfirmation(command, request);
        }
        Map<String, String> provided = credentials(request.get("credentials"));
        if (sameHostMigration(command) && !provided.isEmpty())
            throw bad("同机迁移沿用源实例连接，请在实例管理中维护连接。");
        Map<String, String> checkedCredentials = secrets(command);
        for (var entry : provided.entrySet())
            if (!entry.getValue().isBlank()
                    && !Objects.equals(entry.getValue(), checkedCredentials.get(entry.getKey())))
                throw conflict("认证信息已变化，请重新预检查。");
        // A token never substitutes a fresh server-side check.
        PrecheckChecks review = checks(command, event -> {});
        if (!passed(review.results)) throw conflict(firstBlocked(review.results));
        synchronized (this) {
            if (expired(requirePrecheck(precheckId))) throw conflict("预检查已过期，请重新检查。");
            if (!fingerprint(command).equals(text(stored, "fingerprint")))
                throw conflict("环境已变化，请重新检查。");
            return publicRecord(queueChecked(command, request, review, precheckId));
        }
    }

    private Map<String, Object> requirePrecheck(String id) {
        return store.find("prechecks", id).orElseThrow(() -> conflict(
                "预检查记录已失效或已用于提交。请先在任务中心核对，再重新检查。"));
    }

    private void requireTargetConfirmation(Map<String, Object> command, Map<String, Object> request) {
        String kind = text(command, "kind");
        if (ACCEPTANCE_KINDS.contains(kind) || "automation".equals(kind)) {
            var confirmedTarget = target(command);
            if ("migrate".equals(kind) && number(command, "sourceRevision") != number(source(command), "revision"))
                throw conflict("V2 源实例已变化，请重新确认迁移源。");
            if (command.containsKey("instanceRevision") && number(command, "instanceRevision")
                    != number(command.containsKey("installHostId") ? installHost(command)
                            : command.containsKey("vacantTargetId") ? vacantTarget(command) : confirmedTarget, "revision"))
                throw conflict("目标实例已变化，请重新确认操作目标。");
            String name = text(confirmedTarget, "name");
            if (name.isBlank() || !name.equals(text(request, "confirmTargetName")))
                throw bad("请输入完整目标实例名称以确认本次操作。");
        }
    }

    private Map<String, Object> queueChecked(Map<String, Object> command, Map<String, Object> request,
            PrecheckChecks review, String precheckId) throws Exception {
        List<Map<String, Object>> checks = review.results;
        requireTargetConfirmation(command, request);
        Map<String, Object> target = target(command);
        String kind = text(command, "kind");
        var history = newestTasks();
        for (String instanceId : operationIds(command)) requireUnlocked(instanceId, history);
        if (!blockedByRecovery(command, history).isEmpty()) throw conflict("实例仍待恢复，请先还原整体备份。");
        if (Set.of("install", "restore").contains(kind) && text(command, "targetId").isBlank())
            for (Map<String, Object> existing : instanceInventory().instances())
                if (!text(existing, "id").equals(text(command, "vacantTargetId"))
                        && (samePhysicalHost(existing, target) || sharesDatabase(existing, target))
                        && !separateInstall(existing, target)
                        && !(kind.equals("install") && canRetryInstall(existing, target)))
                    throw conflict("目标服务器或元数据库已被已接入环境使用，请选择空服务器与独立数据库。");
        if (kind.equals("migrate") && text(command, "targetId").isBlank() && !sameHostMigration(command)) {
            // Register exactly the deployment that passed this submission's live checks.
            // The task independently rechecks both identities before changing the target.
            ExecutionService.Inspection found = review.manualTarget;
            if (found == null) throw conflict("尚未识别已有 V3，请核对目标连接和安装目录后重试。");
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
            if (retryId.isBlank() && !sameHostMigration(command)) pending.put("provisionalInstallTask", id);
            pending.put("status", kind.equals("install") || sameHostMigration(command) ? "待安装" : "恢复准备中");
            pending.put("revision", number(registration, "revision") + 1);
            pending.put("credentialRef", command.get("credentialRef"));
            pending.put("createdAt", registration.getOrDefault("createdAt", now()));
        }
        if ("install".equals(kind) && !text(command, "installHostId").isBlank()) {
            var peer = installHost(command);
            command.put("peerBinding", obj("hostIdentity", peer.get("hostIdentity"), "peerProject", peer.get("composeProject"),
                    "peerDirectory", peer.get("path"), "peerDeployment", peer.get("deploymentId")));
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
                        "reuseSameHostTarget",
                        "migrate".equals(kind) && "managed".equals(text(command, "targetMode"))
                                && ExecutionService.migrationDectlPair(source, target),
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
                        "automation",
                        pausedAutomation());
        if (!text(command, "newTargetId").isBlank()) {
            task.put("preparationPhase", "checking");
            if (registration.isEmpty()) store.find("instances", targetId).ifPresent(old -> task.put("retryRegistration", old));
        }
        String purpose = text(command, "restorePurpose");
        if (purpose.isBlank()) purpose = text(command, "purpose");
        if (rehearsalTarget(target) || "rehearsal".equals(text(command, "purpose"))) purpose = "rehearsal";
        task.put("restorePurpose", purpose);
        if (ACCEPTANCE_KINDS.contains(kind))
            task.put("acceptance", obj("automation", pausedAutomation()));
        task.put("stages", plannedStages(task));
        task.put(
                "title",
                label(kind, command)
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
            (pauseAllAutomation(command) ? pauseExecutor : executor).submit(taskAction(() -> execute(id)));
        } catch (RejectedExecutionException busy) {
            task.put("state", "failed");
            task.put("targetUnchanged", true);
            task.put("status", "失败");
            task.put("error", "任务队列已满或服务正在停止，未执行环境变更。");
            task.put("endedAt", now());
            if (registration.isEmpty()) {
                if (!restorePendingRegistration(task)) store.put("tasks", id, task);
            }
            else store.saveInstanceAndTask(registration, task);
            throw conflict("任务队列已满，请稍后重新预检查。");
        }
        return task;
    }

    private Runnable taskAction(Runnable action) {
        return () -> {
            try (var connections = execution.commandScope()) {
                action.run();
            }
        };
    }

    private void execute(String taskId) {
        Map<String, Object> task = store.get("tasks", taskId), command = map(task, "command");
        String kind = text(task, "kind");
        Consumer<String> log = line -> appendLog(taskId, line);
        List<String> sourceRunningBeforeMigration = null;
        List<String> targetRunningBeforeChange = null;
        BackupPause backupPause = null;
        boolean backupServiceChange = false;
        Map<String, Object> freshTarget = Map.of();
        Map<String, String> freshCredentials = Map.of();
        try {
            updateTask(taskId, obj("state", "running", "status", "执行中", "startedAt", now()));
            Map<String, Object> source = source(command), target = target(command);
            Map<String, String> sourceCredentials = secrets(source),
                    targetCredentials = targetCredentials(command, target);
            if (kind.equals("migrate")) {
                boolean sameHost = sameHostMigration(command);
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
                    execution.checkSourceSyncIdle(source, sourceCredentials);
                    var running = execution.runningMigrationServices(source, sourceCredentials);
                    sourceRunningBeforeMigration = running;
                    updateTask(taskId, obj("preparationPhase", "source", "sourceRunningServices", List.copyOf(running)));
                    stage(taskId, "停止 V2 应用与配套服务", 6, "V2 仅保留内置 MySQL 运行。", () -> {
                        stopIfRunning(source, sourceCredentials, running, log);
                        execution.validateMigrationIdentity(source, execution.inspect(source, sourceCredentials));
                        execution.checkSourceSyncIdle(source, sourceCredentials);
                        setInstance(source, obj("status", "已停止", "automation", pausedAutomation()));
                    });
                    stage(taskId, "创建并校验源端保护备份", 12,
                            () -> createMigrationProtection(taskId, source, sourceCredentials, true, log));
                    beginTargetPreparation(taskId, target, targetCredentials);
                    stage(taskId, "在同一主机准备独立 V3", 22, () -> {
                        execution.install(store.get("packages", required(command, "packageId")), target,
                                targetCredentials, false, log, new ExecutionService.InstallProgress() {
                                    @Override public void directoryClaimed() {
                                        updateTask(taskId, obj("deploymentStarted", true, "preparationPhase", "claimed"));
                                    }
                                    @Override public void databaseCreated(Map<String, Object> instance,
                                            Map<String, String> credentials) throws Exception {
                                        rememberNewDeployment(taskId, instance, credentials);
                                    }
                                    @Override public void detail(String message) {
                                        updateCurrentStage(taskId, message, false);
                                    }
                                    private void milestone(String message) {
                                        detail(message);
                                        log.accept(message);
                                    }
                                    @Override public void start(String title, int percent) { milestone(title); }
                                    @Override public void complete(String result) { milestone(result); }
                                });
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
                        log.accept("启动 V3，初始化元数据库并核对权限表。");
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
                    execution.checkSourceSyncIdle(source, sourceCredentials);
                    sourceRunningBeforeMigration = previouslyRunningSource;
                    stopIfRunning(source, sourceCredentials, previouslyRunningSource, log);
                    execution.checkSourceSyncIdle(source, sourceCredentials);
                    setInstance(source, obj("status", "已停止", "automation", pausedAutomation()));
                    targetRunningBeforeChange = previouslyRunningTarget;
                }
                if (sameHost) execution.service(target, targetCredentials, false, false, log);
                else stopIfRunning(target, targetCredentials, targetRunningBeforeChange, log);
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
                updateCurrentStage(taskId, "源端与目标端的整体备份均已通过复核。", true);
                beginStage(taskId, MIGRATION_WRITE_RECHECK, 53);
                if (!sameHost) {
                    execution.holdStoppedServices(source, sourceCredentials, log);
                    execution.holdStoppedServices(target, targetCredentials, log);
                }
                execution.migrate(source, sourceCredentials, target, targetCredentials,
                        bool(command, "copySyncTaskLogs"), log, phase -> {
                            updateCurrentStage(taskId, "", true);
                            beginStage(taskId, phase.title(), phase.milestone());
                        }, () -> updateTask(taskId, obj("dataChanged", true)),
                        rows -> updateTask(taskId, obj("businessComparison", rows)));
                updateCurrentStage(taskId, "", true);
                if (sameHost && bool(command, "takeOverPort")) {
                    stage(taskId, "接管 V2 业务端口", 89, () -> {
                        String port = text(source, "port");
                        updateTask(taskId, obj("portPhase", "taking_over"));
                        execution.takeOverPort(source, sourceCredentials, target, targetCredentials, port);
                        saveMigrationPort(taskId, target, port);
                        log.accept("两端应用已停止，已将 V3 入口切换到 " + port + "，启动后核验实际访问。");
                    });
                }
                stage(
                        taskId,
                        "启动目标环境并暂停自动任务",
                        90,
                        () -> execution.service(target, targetCredentials, true, true, log));
                registerAndVerifyTarget(taskId, target, command);
            } else if (kind.equals("backup")) {
                String scope = text(command, "scope");
                beginStage(taskId, BACKUP_RECHECK, 5);
                if (!text(command, "planId").isBlank()) requireRoutineBackup(source);
                var inspection = execution.inspectBackupSource(source, sourceCredentials, scope);
                var observed = inspection.instance();
                execution.validateBackupIdentity(source, inspection, scope);
                execution.requireBackupScope(observed, scope);
                boolean pause = !"online".equals(text(command, "consistent"))
                        && !ExecutionService.metadataOnly(observed, scope);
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
                if (pause && running && recoveryRequired(source))
                    throw conflict("实例待恢复，暂不能自动停启服务。请选择在线备份，或停止应用后再备份。");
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
                                setInstance(source, obj("status", "已停止", "automationCheckedAt", ""));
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
                            boolean images = bool(command, "includeImages");
                            var raw = pause && running
                                    ? execution.backup(source, sourceCredentials, scope, images, mode, log)
                                    : execution.backupInspected(source, inspection, scope, images, mode, log);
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
                    pruneRetention(command, taskId);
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
                        // validateRestore authenticates the entire archive before stopping any service.
                        var actual = inspectProtectionTarget(command, backup, target, targetCredentials, taskId);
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
                    var checked = execution.validateRestore(backup, target, targetCredentials);
                    if (!"资源备份".equals(checked.get("scope")) && checked.get("pluginRegistryPresent") instanceof Boolean expected)
                        updateTask(taskId, obj("pluginRegistryExpected", expected));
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
                    beginTargetPreparation(taskId, target, targetCredentials);
                    execution.install(store.get("packages", text(command, "packageId")), target,
                            targetCredentials, false, log, installProgress(taskId, 5, 40, false));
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
                    targetRunningBeforeChange = protectBeforeChange(taskId, target, targetCredentials,
                            "保护现有目标并停止应用", 15, "还原前保护备份", log);
                    if (bool(target, "restoreToExisting")) {
                        String saved = required(store.get("tasks", taskId), "targetBackupId");
                        var proof = execution.verifyBackup(store.get("backups", saved));
                        if (!BackupService.canRebuild(proof) || !BackupService.belongsToDeployment(proof, target)
                                || !BackupService.ORIGINAL_ENTERPRISE.equals(proof.get("restoreMode"))
                                || !Objects.equals(proof.get("databaseIdentity"), target.get("databaseIdentity")))
                            throw conflict("目标保护备份与当前部署不符，未覆盖。");
                        target.put("protectedGateway", required(proof, "gatewayBinding"));
                        log.accept("已复核目标整体保护备份。将保留目标连接、端口与网关，替换数据库和业务资源。");
                    }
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
                        "启动恢复目标并暂停自动任务",
                        90,
                        () -> execution.service(target, targetCredentials, true, true, log));
                registerAndVerifyTarget(taskId, target, command);
            } else if (kind.equals("install") || kind.equals("upgrade")) {
                Map<String, Object> installationMedia = store.get("packages", text(command, "packageId"));
                if (command.containsKey("vacantTargetId") || command.containsKey("installHostId"))
                    stage(taskId, "复核已登记服务器", 2,
                            () -> verifyRegisteredDeployment(command, target, targetCredentials, installationMedia));
                if ("install".equals(kind) && DataEaseOfflinePackage.ADAPTER.equals(installationMedia.get("adapter"))) {
                    String password = newDataEaseAdminPassword();
                    String reference = vault.put(Map.of("password", password));
                    target.put("initialAdminCredentialRef", reference);
                    setInstance(target, obj("initialAdminCredentialRef", reference));
                    targetCredentials.put("initialAdminPassword", password);
                }
                var rollbackMedia = kind.equals("upgrade") && !text(command, "vendorRollbackPackageId").isBlank()
                        ? store.get("packages", required(command, "vendorRollbackPackageId")) : Map.<String, Object>of();
                boolean gatewayUpgrade = DataEaseOfflinePackage.supportsGatewayUpgrade(rollbackMedia, installationMedia);
                if (kind.equals("upgrade")) {
                    if (gatewayUpgrade) {
                        updateTask(taskId, obj("apisixUpgrade", true));
                        log.accept(gatewayUpgradeDetail(rollbackMedia, installationMedia));
                    } else if (!rollbackMedia.isEmpty() && DataEaseOfflinePackage.supportsV2ComponentUpgrade(rollbackMedia, installationMedia))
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
                    targetRunningBeforeChange = protectBeforeChange(taskId, source, sourceCredentials,
                            "停服并建立升级保护备份", 10, "升级保护备份", log);
                }
                // Vendor media is staged without replacing active tags. Only the
                // actual release switch requires database / resource recovery.
                boolean freshInstall = kind.equals("install") && (ExecutionService.usesVendorInstaller(target)
                        || bool(target, "independentInstall"));
                if (!freshInstall && (!kind.equals("upgrade") || !ComposeManager.isVendorEnterprise(target)))
                    updateTask(taskId, obj("dataChanged", true));
                if (kind.equals("install")) {
                    target.put("operationPurpose", "install");
                    if (freshInstall) {
                        freshTarget = target;
                        freshCredentials = targetCredentials;
                    }
                }
                if ("upgrade".equals(kind) && bool(target, "nativeInstallation")) {
                    execution.adoptNativeForUpgrade(store.get("packages", required(command, "vendorRollbackPackageId")),
                            target, targetCredentials, log);
                }
                if ("install".equals(kind)) beginTargetPreparation(taskId, target, targetCredentials);
                execution.install(installationMedia,
                        target, targetCredentials, kind.equals("upgrade"), log, installProgress(taskId, 0, 100, freshInstall));
                target.remove("operationPurpose");
                boolean external = "external".equals(target.get("dbMode"));
                if (external) {
                    rememberNewDeployment(taskId, target, targetCredentials);
                    beginStage(taskId, EXTERNAL_SCHEMA_RECHECK, 82);
                }
                try (var schema = external ? execution.lockExternalSchema(target, targetCredentials) : null) {
                    if (external) updateCurrentStage(taskId, "已锁定本次安装目标，外部库仍为空。", true);
                    stage(taskId, START_SERVICES, 90, "服务已就绪，自动任务保持暂停。",
                            () -> {
                                execution.startInstallation(target, targetCredentials, line -> {
                                    updateCurrentStage(taskId, line, false);
                                    log.accept(line);
                                });
                                if (gatewayUpgrade)
                                    execution.verifyGatewayRelease(installationMedia, target, targetCredentials, log);
                            });
                    if (targetCredentials.containsKey("initialAdminPassword")) {
                        stage(taskId, "初始化并核验 DataEase 管理员", 91, "已通过 DataEase 接口核实安装时生成的密码。",
                                () -> {
                                    try {
                                        execution.initializeAdmin(target, targetCredentials, targetCredentials.get("initialAdminPassword"));
                                    } catch (Exception failure) {
                                        // Do not leave an unverified bootstrap account on a running instance.
                                        if (!uncertainCompletion(failure)) {
                                            try { execution.service(target, targetCredentials, false, false, log); }
                                            catch (Exception stop) { failure.addSuppressed(stop); }
                                        }
                                        throw failure;
                                    }
                                });
                        target.put("hasInitialAdmin", true);
                        setInstance(target, obj("hasInitialAdmin", true));
                    }
                }
                registerAndVerifyTarget(taskId, target, command);
            } else if (kind.equals("plugin")) {
                stage(taskId, PLUGIN_TARGET_RECHECK, 5,
                        () -> execution.validateRestoreTarget(source, execution.inspect(source, sourceCredentials)));
                protectBeforeChange(taskId, source, sourceCredentials, "停服并建立插件安装保护备份", 10, "插件安装保护备份", log);
                stage(
                        taskId,
                        PLUGIN_GUARD_START,
                        35,
                        () -> execution.service(target, targetCredentials, true, true, log));
                stage(
                        taskId,
                        PLUGIN_SUBMIT,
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
                            var change = latestAcceptanceChange(source, newestTasks());
                            boolean verifyPlugin = pluginNotSubmitted(change) && !recoveryRequired(source);
                            List<Map<String, Object>> results;
                            if (verifyPlugin) {
                                log.accept("上次插件安装未提交。正在核对运行状态、插件和自动任务保护。");
                                execution.validateMigrationIdentity(map(change, "targetInstanceSnapshot"),
                                        new ExecutionService.Inspection(source, sourceCredentials));
                                results = normalizedChecks(execution.acceptanceHealth(source, sourceCredentials,
                                        !Boolean.FALSE.equals(change.get("pluginRegistryExpected")), taskChecks(taskId), null));
                            } else results = normalizedChecks(execution.health(source, sourceCredentials, taskChecks(taskId)));
                            Map<String, Object> report =
                                    obj(
                                            "instanceId",
                                            source.get("id"),
                                            "checkedAt",
                                            now(),
                                            "checks",
                                            results);
                            var changes = obj("healthReport", report, "status", source.get("status"),
                                    "lastCheck", report.get("checkedAt"),
                                    "health", !results.isEmpty() && passed(results) ? "正常" : "关注");
                            if (source.containsKey("migrationDatabaseStopped"))
                                changes.put("migrationDatabaseStopped", bool(source, "migrationDatabaseStopped"));
                            if (verifyPlugin && pluginRuntimeVerified(source, results)) {
                                confirmPluginRuntime(change, source, changes, taskId);
                                log.accept("已核对原部署，插件未安装。自动任务保持暂停，可在实例详情中按需恢复。");
                            } else setInstance(source, changes);
                            updateTask(taskId, obj("report", report, "currentCheck", "", "liveChecks", List.of()));
                            if (verifyPlugin && !pluginRuntimeVerified(source, results))
                                throw conflict(!results.isEmpty() && !passed(results) ? firstBlocked(results)
                                        : "未确认服务和自动任务保护，处理检查项后请重新核验。");
                            if ("待检查".equals(source.get("status"))) {
                                String detail = results.isEmpty() ? "" : text(results.get(0), "detail");
                                throw conflict(detail.isBlank() ? "未能确认实例状态。请检查服务器连接和安装目录。" : detail);
                            }
                        });
                succeed(taskId);
            } else if (kind.equals("automation")) {
                boolean pause = pauseAllAutomation(command);
                beginStage(taskId, pause ? AUTOMATION_PAUSE : AUTOMATION_RECHECK, 10);
                requireAutomationAccepted(source);
                String snapshot = text(command, "automationSnapshot");
                Map<String, Object> result;
                if (pause) {
                    result = execution.pauseAutomation(source, sourceCredentials, snapshot,
                            () -> updateTask(taskId, obj("automationChangeStarted", true)),
                            running -> recordAutomationPause(taskId, source, running));
                    var actual = execution.inspect(source, sourceCredentials).instance();
                    if (!versionMatches(source, actual)
                            || !text(source, "hostIdentity").equals(text(actual, "hostIdentity"))
                            || !text(source, "composeProject").equals(text(actual, "composeProject"))
                            || !"运行中".equals(text(actual, "status")))
                        throw conflict("暂停后实例身份或运行状态已变化，请刷新实际状态。");
                } else {
                    var actual = execution.inspect(source, sourceCredentials);
                    if (!versionMatches(source, actual.instance())) throw conflict("实际环境身份已变化，未更改自动任务。");
                    result = execution.updateAutomation(source, sourceCredentials, snapshot, strings(command.get("selectedJobs")), message -> {
                        updateCurrentStage(taskId, message, false);
                        appendLog(taskId, message);
                    }, () -> {
                        updateCurrentStage(taskId, "已核对实例身份和最新调度清单。", true);
                        beginStage(taskId, AUTOMATION_RESTORE, 50);
                        updateTask(taskId, obj("automationChangeStarted", true));
                    });
                }
                var flags = automationFlags(result);
                setInstance(source, obj("automation", flags, "automationCheckedAt", now()));
                updateTask(taskId, obj("automationResult", result));
                if (pause) {
                    int running = result.get("runningJobs") instanceof Number count ? count.intValue() : 0;
                    log.accept(running == 0 ? "已回读确认：自动调度已暂停。"
                            : "已回读确认：后续自动调度已暂停，仍有 " + running + " 个已开始的任务在执行。");
                } else {
                    log.accept("已回读确认：仅所选任务获准运行。应用重启后授权失效，需重新核验。");
                }
                updateCurrentStage(taskId, "", true);
                succeed(taskId);
            } else if (kind.equals("uninstall")) {
                var ssh = sshCredentials(targetCredentials);
                var retained = new LinkedHashMap<String, Object>();
                stage(taskId, UNINSTALL_RECHECK, 10, "服务器、安装目录及 Compose 项目归属已核对。",
                        () -> {
                            execution.validateUninstall(target, targetCredentials);
                            verifyRegisteredHost(target, ssh);
                            retained.putAll(vacantAfterUninstall(target, ssh));
                        });
                beginStage(taskId, UNINSTALL_REMOVE, 45);
                if (!text(command, "dectlSourceId").isBlank()) {
                    var previous = store.get("instances", text(command, "dectlSourceId"));
                    execution.restoreDectlBeforeUninstall(previous, secrets(previous), target, targetCredentials, log);
                }
                String directoryIdentity = execution.uninstallIdentity(target, targetCredentials);
                String suffix = reserveArchive(taskId, text(retained, "machineIdentity"), directoryIdentity);
                String receipt = execution.uninstall(target, targetCredentials, directoryIdentity, suffix, log);
                String reference = vault.put(Map.of("receipt", receipt));
                var checkpoint = store.get("tasks", taskId);
                checkpoint.putAll(obj("archiveCredentialRef", reference, "archiveState", "retained"));
                finishStage(checkpoint, "passed", "实例已卸载，Docker 与 Compose 仍可用。");
                boolean purge = bool(command, "purgeArchive");
                if (!purge) completeUninstall(checkpoint);
                commitUninstall(retained, checkpoint, ssh);
                if (purge) {
                    beginStage(taskId, ARCHIVE_CLEANUP, 90);
                    var result = purgeUninstallArchive(checkpoint, retained, ssh);
                    var finished = store.get("tasks", taskId);
                    finished.putAll(obj("archiveState", result.state(), "archiveDetail", result.detail()));
                    finishStage(finished, result.failed() ? "failed" : "passed", result.detail());
                    completeUninstall(finished);
                    store.put("tasks", taskId, finished);
                    if (!result.failed()) discardArchiveReceipt(finished);
                }
            } else if (kind.equals("service")) {
                boolean start = "start".equals(text(command, "action"));
                boolean refreshCompose = start && legacyBindings(source);
                beginStage(taskId, start ? "启动应用" : "停止应用", 20);
                if (start) {
                    if (!execution.startApplication(source, sourceCredentials, refreshCompose, log)) {
                        // A stale UI must not restart a running service or reset its automation record.
                        setInstance(source, obj("status", "运行中", "migrationDatabaseStopped", false));
                        updateCurrentStage(taskId, "应用已在运行，未重复启动。", true);
                        succeed(taskId);
                        return;
                    }
                } else {
                    execution.stopApplication(source, sourceCredentials, log);
                }
                updateCurrentStage(taskId, "", true);
                var change = obj("status", start ? "运行中" : "已停止",
                        "automation", pausedAutomation(),
                        "migrationDatabaseStopped", !start && bool(source, "migrationDatabaseStopped"));
                if (refreshCompose) {
                    var current = store.get("instances", text(source, "id"));
                    clearLegacyBindings(current);
                    current.putAll(change);
                    store.put("instances", text(source, "id"), current);
                } else setInstance(source, change);
                succeed(taskId);
            } else throw bad("该操作尚无经过验证的执行适配器，未执行任何变更。");
        } catch (Exception failure) {
            boolean interrupted = Thread.interrupted() || hasInterruptCause(failure);
            try {
                String sourceRecovery = "";
                var failedTask = store.get("tasks", taskId);
                if ("uninstall".equals(kind) && bool(failedTask, "uninstallCommitted")) {
                    finishInterruptedCleanup(failedTask);
                    store.put("tasks", taskId, failedTask);
                    return;
                }
                boolean changed = bool(failedTask, "dataChanged");
                boolean upgradeRecovered = false;
                boolean uncertain = uncertainCompletion(failure);
                var stageDiagnostic = failure instanceof ComposeManager.InstallationFilesUnavailable missing
                        ? missing.diagnostic() : OperationDiagnostic.find(failure);
                String failureDetail = stageDiagnostic != null && stageDiagnostic.retainDetails()
                        ? stageDiagnostic.retainedMessage() : safeError(failure, command);
                if (!uncertain) {
                    markStageFailed(taskId, failureDetail);
                    // Preserve the initial failure even if recovery is interrupted by a restart.
                    var originalFailure = obj("failureStage", text(failedTask, "currentStage"),
                            "failureReason", safeError(failure, command));
                    if (stageDiagnostic != null && stageDiagnostic.retainDetails())
                        originalFailure.put("failureDiagnostic", stageDiagnostic.view(""));
                    updateTask(taskId, originalFailure);
                }
                boolean rollbackInterrupted = false;
                if (kind.equals("install") && freshTarget.containsKey("installClaim") && !uncertain && !interrupted
                        && text(failedTask, "executionEndedAt").isBlank()
                        && !map(failedTask, "targetInstanceSnapshot").containsKey("connectionProfile")) {
                    try {
                        beginStage(taskId, "回退本次安装", 95);
                        execution.rollbackFreshInstall(freshTarget, freshCredentials, log);
                        updateCurrentStage(taskId, "新建文件已归档，主机运行环境保留。", true);
                        updateTask(taskId, obj("installRolledBack", true, "deploymentStarted", false, "dataChanged", false,
                                "externalDatabaseRetained", "external".equals(freshTarget.get("dbMode"))));
                        changed = false;
                    } catch (Exception recovery) {
                        interrupted = Thread.interrupted() || hasInterruptCause(recovery);
                        rollbackInterrupted = uncertainCompletion(recovery) || interrupted;
                        String detail = safeError(recovery, command);
                        markStageFailed(taskId, "安装回退未完成：" + detail);
                        updateTask(taskId, obj("installRollbackError", detail));
                    }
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
                if (changed && componentUpgrade(failedTask) && !uncertain) {
                    beginStage(taskId, automaticRollbackStage(failedTask), 95);
                    try {
                        recoverComponentUpgrade(failedTask, line -> appendLog(taskId, line));
                        updateCurrentStage(taskId, "已核验旧版环境，自动任务保持暂停。", true);
                        upgradeRecovered = true;
                    } catch (Exception recoveryFailure) {
                        failure.addSuppressed(recoveryFailure);
                        interrupted |= hasInterruptCause(recoveryFailure);
                        String detail = safeError(recoveryFailure, command);
                        markStageFailed(taskId, detail);
                        updateTask(taskId, obj("upgradeRollbackError", detail));
                        appendLog(taskId, "自动回退未完成：" + detail);
                    }
                }
                boolean targetRestored = false;
                if (sourceRunningBeforeMigration != null && (!sourceRunningBeforeMigration.isEmpty()
                        || sameHostMigration(command) && bool(command, "takeOverPort"))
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
                                if (bool(command, "takeOverPort")) {
                                    String temporary = text(map(command, "config"), "port");
                                    execution.restoreTemporaryPort(originalSource, failedTarget, secrets(failedTarget), temporary);
                                    saveMigrationPort(taskId, failedTarget, temporary);
                                    log.accept("已核对 V3 临时端口，原业务端口交还 V2。");
                                }
                            }
                        }
                        log.accept("按停服前的清单启动 V2 服务并核验运行状态。");
                        execution.restoreMigrationSource(originalSource, secrets(originalSource), sourceRunningBeforeMigration, log);
                        boolean started = sourceRunningBeforeMigration.contains(text(originalSource, "applicationService"));
                        if (started) setInstance(originalSource, obj("status", "运行中", "automationCheckedAt", ""));
                        updateCurrentStage(taskId, started ? "已恢复迁移前运行的 V2 服务。" : V2_REMAINS_STOPPED, true);
                        sourceRecovery = started ? " V2 服务已恢复。" : " " + V2_REMAINS_STOPPED;
                    } catch (Exception recoveryFailure) {
                        failure.addSuppressed(recoveryFailure);
                        interrupted |= hasInterruptCause(recoveryFailure);
                        setInstance(originalSource, obj("status", "待检查"));
                        sourceRecovery = " 未能确认 V2 恢复，请检查源服务。";
                        markStageFailed(taskId, "未能确认 V2 服务恢复：" + safeError(recoveryFailure, command));
                    }
                }
                if (targetRunningBeforeChange != null && !changed && !uncertainCompletion(failure)) {
                    Map<String, Object> originalTarget = map(task, "targetInstanceSnapshot");
                    try {
                        beginStage(taskId, kind.equals("upgrade") ? "恢复升级前的服务状态" : "恢复迁移前的 V3 服务状态",
                                (int) number(failedTask, "progress"));
                        recoverTargetServices(taskId, originalTarget, secrets(originalTarget), targetRunningBeforeChange, log);
                        updateCurrentStage(taskId, "未写入目标数据，已核对原服务状态。", true);
                        targetRestored = true;
                    } catch (Exception recoveryFailure) {
                        failure.addSuppressed(recoveryFailure);
                        interrupted |= hasInterruptCause(recoveryFailure);
                        String detail = safeError(recoveryFailure, command);
                        updateTask(taskId, obj("serviceRecoveryError", detail));
                        markStageFailed(taskId, "恢复目标服务失败：" + detail);
                    }
                }
                boolean uncertainGrant = failure instanceof ExecutionService.AutomationUpdateFailure update && !update.paused();
                var outcome = store.get("tasks", taskId);
                boolean recoveryUnconfirmed = !changed && !text(outcome, "serviceRecoveryError").isBlank();
                boolean needsReconciliation = MUTATIONS.contains(kind) && (recoveryUnconfirmed
                        || (uncertainGrant || uncertainCompletion(failure) || rollbackInterrupted
                            || kind.equals("uninstall") && changed && !bool(failedTask, "uninstallCommitted"))
                                && !readOnlyStage(outcome));
                String retained = stageDiagnostic == null ? "请在任务中查看失败原因。" : stageDiagnostic.retainedMessage();
                boolean logged = platformLogs.publishFailure(
                        kind.equals("migrate") ? "版本迁移" : "后台任务",
                        label(kind, command) + " · " + text(failedTask, "currentStage") + " · " + retained
                                + (needsReconciliation ? " 远端执行状态待核查。" : ""), taskId, failure);
                String reference = logged ? taskId : "";
                if (needsReconciliation) {
                    markReconciliationRequired(
                            taskId,
                            failure,
                            recoveryUnconfirmed ? "service_recovery_unconfirmed" : "execution_interrupted",
                            recoveryUnconfirmed ? "未写入目标数据，但无法确认原服务已恢复。请核对应用和配套服务状态。"
                                    : "执行超时、网络断开或中断，平台不能确认远端子进程或SQL已经结束。");
                    appendLog(taskId, "执行结束状态待确认，实例锁已保留；必须先完成管理员现场核查。");
                } else {
                    synchronized (this) {
                        Map<String, Object> latest = store.get("tasks", taskId);
                        latest.put("state", "failed");
                        latest.put("status", "失败");
                        if (kind.equals("migrate") && !sameHostMigration(command) && !changed && targetRunningBeforeChange == null)
                            latest.put("targetUnchanged", true);
                        latest.put("endedAt", now());
                        if (text(latest, "failureStage").isBlank()) latest.put("failureStage", text(latest, "currentStage"));
                        latest.put("duration", duration(latest));
                        String reason = safeError(failure, command);
                        if (logged) latest.put("failureLogReference", reference);
                        if (stageDiagnostic != null && stageDiagnostic.retainDetails())
                            latest.put("failureDiagnostic", stageDiagnostic.view(reference));
                        latest.put("failureReason", reason);
                        if (kind.equals("migrate")) {
                            latest.put("migrationImpact", migrationImpact(latest, sourceRecovery, targetRestored));
                        }
                        if (kind.equals("backup") && !sourceRecovery.isBlank())
                            latest.put("backupServiceResult", sourceRecovery.trim());
                        if (kind.equals("backup") && sourceRecovery.isBlank()) {
                            sourceRecovery = text(latest, "backupId").isBlank()
                                    ? " 请核对备份阶段和源实例状态。"
                                    : " 备份已校验入库，请核对应用是否已恢复运行。";
                        }
                        latest.put(
                                "error",
                                reason
                                        + (upgradeRecovered ? " 已回退到升级前的版本和数据，自动任务保持暂停。"
                                                : !text(latest, "upgradeRollbackError").isBlank()
                                                ? " 自动回退失败：" + text(latest, "upgradeRollbackError")
                                                : kind.equals("migrate")
                                                ? " " + text(latest, "migrationImpact")
                                                : !text(latest, "serviceRecoveryError").isBlank()
                                                ? " 恢复目标服务失败：" + text(latest, "serviceRecoveryError")
                                                : bool(latest, "targetServiceRecovered") && !kind.equals("migrate")
                                                ? " 已恢复变更前的服务状态，未执行目标写入。"
                                                : bool(latest, "installRolledBack")
                                                ? " 已回退本次 DataEase 安装。" + (bool(latest, "externalDatabaseRetained")
                                                        ? " 外部数据库未回滚，请核对库内数据后再试。" : "")
                                                : !text(latest, "installRollbackError").isBlank()
                                                ? " 安装回退未完成，请查看回退阶段日志并核对现场。"
                                                : kind.equals("install")
                                                ? " 请按任务日志核对本次新建的容器和目录。清理遗留部署后可对同一目标重新预检查。"
                                                : kind.equals("uninstall")
                                                ? " 请核对目标机容器和归档状态，实例登记已保留。"
                                                : !text(latest, "automationPausedAt").isBlank()
                                                ? " 调度器已确认暂停，但后续核验未通过。平台没有重新启用任务，请刷新实际状态。"
                                                : kind.equals("automation")
                                                ? " 自动任务状态请以实时清单为准；执行结果未确认时请先现场核查。"
                                                : kind.equals("backup")
                                                ? sourceRecovery
                                                : kind.equals("check")
                                                ? ""
                                                : kind.equals("service")
                                                ? " 请核对失败阶段和实例状态。"
                                                : bool(latest, "deploymentStarted")
                                                ? " 请核对重建目标的部署及还原进度，原备份已保留。"
                                                : bool(latest, "dataChanged")
                                                ? " 目标可能已部分写入，请使用本任务目标保护备份恢复。若应用版本发生变化，请先核对并更新连接识别。"
                                                : " 已在目标写入前中止，请核对应用状态后重新预检查。"));
                        markStageFailed(latest, reason);
                        var registration = map(command, "registeredHostSnapshot");
                        if (failure instanceof ExecutionService.AutomationUpdateFailure update && update.paused()) {
                            var current = store.get("instances", text(latest, "instanceId"));
                            current.putAll(obj("automation", pausedAutomation(), "automationCheckedAt", now()));
                            latest.put("automationPausedAt", now());
                            latest.put("error", update.getMessage());
                            store.saveInstanceAndTask(current, latest);
                        } else if ("checking".equals(preparationPhase(latest)) && restorePendingRegistration(latest)) {
                            appendLog(taskId, "尚未开始部署，已还原服务器登记。");
                        } else if (command.containsKey("installHostId") && store.discardPendingTarget(latest)) {
                            discardSubmissionCredential(text(freshTarget, "initialAdminCredentialRef"));
                            appendLog(taskId, "已撤销本次同机另装的临时登记，原实例保留。");
                        } else if (sameHostMigration(command) && store.discardPendingTarget(latest)) {
                            appendLog(taskId, "未创建 V3 部署，已撤销临时登记。处理失败原因后可重新迁移。");
                        } else if (!registration.isEmpty() && !bool(latest, "dataChanged") && !bool(latest, "deploymentStarted")) {
                            store.saveInstanceAndTask(registration, latest);
                            // The new login was never handed to the original host.
                            discardSubmissionCredential(text(freshTarget, "initialAdminCredentialRef"));
                        } else {
                            var affected = MUTATIONS.contains(kind) && !kind.equals("automation") && !upgradeRecovered
                                    && (!kind.equals("backup") || backupServiceChange)
                                    && !unchangedFailedTarget(latest)
                                    ? store.find("instances", text(latest, "targetId")) : Optional.<Map<String, Object>>empty();
                            if (affected.isPresent()) {
                                var instance = affected.get();
                                clearHealthReport(instance);
                                instance.putAll(obj("status", "待检查",
                                        "recoveryRequired", bool(instance, "recoveryRequired")
                                                || bool(latest, "dataChanged") || bool(latest, "deploymentStarted")));
                                store.saveInstanceAndTask(instance, latest);
                            } else store.put("tasks", taskId, latest);
                        }
                    }
                    appendLog(taskId, kind.equals("migrate")
                            ? "迁移中止。" + text(store.get("tasks", taskId), "migrationImpact")
                            : upgradeRecovered ? "升级失败，已恢复原版本和数据。自动任务保持暂停。"
                            : "操作失败：" + safeError(failure, command));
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

    private void stopIfRunning(Map<String, Object> instance, Map<String, String> credentials,
            List<String> running, Consumer<String> log) throws Exception {
        if (!running.isEmpty()) {
            execution.service(instance, credentials, false, false, log);
        } else {
            // A second host may have been stopped in the meantime. Reject unexpected restarts.
            execution.verifyServicesStopped(instance, credentials);
            log.accept("应用及配套服务已停止，跳过停服命令。");
        }
    }

    private List<String> protectBeforeChange(String taskId, Map<String, Object> instance, Map<String, String> credentials,
            String title, int progress, String backupName, Consumer<String> log) throws Exception {
        beginStage(taskId, SERVICE_SNAPSHOT, progress - 1);
        var running = execution.runningMigrationServices(instance, credentials);
        updateTask(taskId, obj("targetRunningServices", running));
        updateCurrentStage(taskId, running.isEmpty() ? "应用及配套服务均已停止。"
                : "当前运行的服务：" + String.join("、", running), true);
        stage(taskId, title, progress, () -> {
            try {
                stopIfRunning(instance, credentials, running, log);
                setInstance(instance, obj("status", "已停止"));
                var created = execution.protectionBackup(instance, credentials, log);
                var backup = saveBackup(created, instance, backupName, taskId);
                var protection = obj("targetBackupId", backup.get("id"));
                // A data restore uses the incoming table list, not the replaced target's.
                if (!store.get("tasks", taskId).containsKey("pluginRegistryExpected"))
                    created.pluginRegistry().ifPresent(expected -> protection.put("pluginRegistryExpected", expected));
                updateTask(taskId, protection);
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
        return running;
    }

    private void recoverTargetServices(String taskId, Map<String, Object> instance, Map<String, String> credentials,
            List<String> running, Consumer<String> log) throws Exception {
        if (!running.isEmpty()) execution.restoreTargetServices(instance, credentials, running, log);
        else execution.verifyServicesStopped(instance, credentials);
        boolean appRunning = running.contains(text(instance, "applicationService"));
        String status = appRunning ? "运行中" : "已停止";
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
            boolean paused = !previous.services().isEmpty()
                    ? execution.resumeBackupServices(source, credentials, previous.services(), log)
                    : execution.service(source, credentials, true, false, log);
            String notice = recordBackupResume(taskId, text(source, "id"), previous.status(), paused);
            if (!notice.isEmpty()) log.accept(notice);
        });
    }

    // Reuse the guard probe already performed by Compose. Never replay a prior authorization.
    private synchronized String recordBackupResume(String taskId, String instanceId, String status, boolean paused) {
        var current = store.get("instances", instanceId);
        var task = store.get("tasks", taskId);
        current.put("status", status);
        String notice = "";
        if (!"已停止".equals(status)) {
            var flags = map(current, "automation");
            List<String> enabled = new ArrayList<>();
            if (bool(flags, "sync")) enabled.add("数据同步");
            if (bool(flags, "reports")) enabled.add("定时报告");
            if (bool(flags, "alerts")) enabled.add("告警");
            current.put("automationCheckedAt", paused ? now() : "");
            if (paused) {
                current.put("automation", pausedAutomation());
                notice = "应用已恢复。核验时数据同步、定时报告和告警均已暂停。";
                if (!enabled.isEmpty()) notice += "如需继续" + String.join("、", enabled) + "，请重新授权。";
            } else {
                current.remove("automation");
                if (!enabled.isEmpty()) notice = "应用已恢复，未确认自动任务状态。请在 DataEase 核对调度情况。";
            }
            if (!notice.isEmpty()) task.put("backupAutomationNotice", notice);
            if (!enabled.isEmpty()) task.put("needsAttention", true);
        }
        store.saveInstanceAndTask(current, task);
        return notice;
    }

    private void createMigrationProtection(String taskId, Map<String, Object> instance,
            Map<String, String> credentials, boolean source, Consumer<String> log) throws Exception {
        var raw = execution.protectionBackup(instance, credentials, log);
        requireMigrationProtection(instance, raw.record(), source);
        var backup = saveBackup(raw, instance,
                source ? "迁移源端保护备份" : "迁移目标保护备份", taskId);
        var change = obj(source ? "sourceBackupId" : "targetBackupId", backup.get("id"));
        if (source) change.put("migratedAdminCredentialRefs", strings(backup.get("localAdminCredentialRefs")));
        updateTask(taskId, change);
    }

    private static boolean componentUpgrade(Map<String, Object> task) {
        return bool(task, "v2ComponentUpgrade") || bool(task, "apisixUpgrade");
    }

    private static String automaticRollbackStage(Map<String, Object> task) {
        return bool(task, "apisixUpgrade") ? "回退 APISIX、应用和整体备份" : "回退旧版应用、MySQL 和整体备份";
    }

    private static String gatewayUpgradeDetail(Map<String, Object> before, Map<String, Object> after) {
        return "APISIX " + DataEaseOfflinePackage.gatewayVersion(before) + " → "
                + DataEaseOfflinePackage.gatewayVersion(after) + (DataEaseOfflinePackage.v2GatewayRelease(after)
                ? "。同时更新截图服务。企业版保留网关端口，取消 8100 直接映射，失败时自动回退。"
                : "。保留原端口和路由，升级失败时自动回退。");
    }

    private void recoverComponentUpgrade(Map<String, Object> task, Consumer<String> log) throws Exception {
        var command = map(task, "command");
        var original = map(task, "instanceSnapshot");
        var backup = store.get("backups", required(task, "targetBackupId"));
        if (!text(task, "id").equals(text(backup, "taskId"))
                || !text(original, "id").equals(text(backup, "instanceId"))
                || !"整体备份".equals(text(backup, "scope")))
            throw conflict("整体备份与原升级任务不一致。");
        var restored = execution.recoverComponentUpgrade(
                store.get("packages", required(command, "vendorRollbackPackageId")),
                store.get("packages", required(command, "packageId")), backup, original, secrets(original),
                bool(task, "gatewayRollbackStarted"),
                () -> updateTask(text(task, "id"), obj("gatewayRollbackStarted", true)), log);
        synchronized (this) {
            var latest = store.get("tasks", text(task, "id"));
            var current = store.get("instances", text(original, "id"));
            var record = new LinkedHashMap<>(original);
            record.putAll(cleanConfig(restored));
            long revision = number(current, "revision") + 1;
            clearLegacyBindings(record);
            record.putAll(obj("status", "运行中", "automation", pausedAutomation(),
                    "automationCheckedAt", "", "recoveryRequired", false, "revision", revision));
            record.put("connectionProfile", profile(record, revision));
            clearHealthReport(record);
            latest.remove("upgradeRollbackError");
            latest.put("upgradeRecovered", true);
            store.saveInstanceAndTask(record, latest);
        }
    }

    private final class PrecheckChecks {
        // Transient, never included in a progress event, ticket or task.
        private ExecutionService.Inspection manualTarget;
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
                String retained = diagnostic == null ? CheckGuidance.retained(check) : diagnostic.retainedMessage();
                blocked.add(retained.isBlank() ? title : title + "（" + retained + "）");
            }
            Map<String, Object> result = CheckGuidance.apply(check);
            results.add(result);
            progress.accept(Map.of("type", "check", "check", result));
        }
    }

    private static void requireRebuildPackage(Map<String, Object> backup, Map<String, Object> pkg) {
        boolean enterprise = BackupService.ORIGINAL_ENTERPRISE.equals(backup.get("restoreMode"));
        boolean selectedEnterprise = "enterprise".equals(pkg.get("edition"));
        List<String> differences = new ArrayList<>();
        if (!Objects.equals(pkg.get("version"), backup.get("version")))
            differences.add("版本需为 " + text(backup, "version") + "，所选为 " + text(pkg, "version"));
        if (!Objects.equals(pkg.get("arch"), backup.get("arch")))
            differences.add("架构需为 " + text(backup, "arch") + "，所选为 " + text(pkg, "arch"));
        if (enterprise != selectedEnterprise)
            differences.add(enterprise ? "需要企业版，所选为社区版" : "需要社区版，所选为企业版");
        else if (enterprise && !DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter")))
            differences.add("需要原厂企业版完整离线包，所选包不支持企业版重建");
        if (!differences.isEmpty())
            throw bad("离线包与备份不匹配。" + String.join("。", differences) + "。请重新选择或上传离线包。");
    }

    private PrecheckChecks checks(
            Map<String, Object> command, Consumer<Map<String, Object>> progress) throws Exception {
        try (var inputs = readMedia(text(command, "packageId"), text(command, "rollbackPackageId"),
                     text(command, "vendorRollbackPackageId"), text(command, "backupId"));
                var connections = execution.commandScope()) {
            return runChecks(command, progress);
        }
    }

    private synchronized AutoCloseable readMedia(String... ids) {
        for (String id : ids) if (!id.isBlank()) mediaReaders.merge(id, 1, Integer::sum);
        return () -> {
            synchronized (this) {
                for (String id : ids) mediaReaders.computeIfPresent(id, (key, count) -> count == 1 ? null : count - 1);
            }
        };
    }

    private PrecheckChecks runChecks(
            Map<String, Object> command, Consumer<Map<String, Object>> progress) throws Exception {
        PrecheckChecks checks = new PrecheckChecks(command, progress);
        Map<String, String> inspectedTargetCredentials = null;
        String kind = text(command, "kind");
        boolean sameHost = sameHostMigration(command);
        Map<String, Object> source = source(command), target = target(command);
        if (!kind.equals("check")) for (var item : List.of(source, target)) {
            if (!text(item, "readOnlyReason").isBlank()) {
                checks.add(check("只读接入", text(item, "readOnlyReason") + " 请在连接设置重新验证。", false));
                return checks;
            }
        }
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
        Map<String, Object> recoveryPoint = kind.equals("restore")
                ? store.get("backups", required(command, "backupId")) : Map.of();
        if (BackupService.MIXED_RELEASE.equals(recoveryPoint.get("status"))) {
            checks.fail("备份内的应用与数据库版本", BackupService.releaseMismatch(recoveryPoint));
            return checks;
        }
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
                    requireRebuildPackage(recoveryPoint, verifiedInstall);
                    DataEaseOfflinePackage.requireManagedDeployment(verifiedInstall, kind);
                }
                checks.add(check("离线包入库状态", text(verifiedInstall, "version") + " · "
                        + text(verifiedInstall, "arch") + "，已通过入库校验。", true));
            } catch (Exception error) {
                checks.fail("离线包入库状态", error);
                return checks;
            }
        }
        var taskHistory = newestTasks();
        String blocker = blockedByRecovery(command, taskHistory);
        if (!blocker.isEmpty()) {
            var blocked = check("故障恢复", "上次变更未完成，请先还原整体备份。", false);
            blocked.put("remediation", obj("type", "task", "taskId", blocker, "label", "查看失败任务"));
            checks.add(blocked);
            return checks;
        }
        for (String instanceId : operationIds(command)) {
            var active = activeInstanceTasks(instanceId, taskHistory);
            boolean adminBusy = adminOperations.contains(instanceId);
            var lock = check("实例互斥", adminBusy ? "该实例正在执行管理员操作，请稍后重试。" : "没有互斥任务",
                    active.isEmpty() && !adminBusy);
            if (!active.isEmpty()) {
                var task = active.get(0);
                lock.put("detail", blockingTaskMessage(task));
                lock.put("remediation", obj("type", "task", "taskId", task.get("id"), "label", "查看占用任务",
                        "hint", "请先处理占用该实例的任务。"));
            }
            checks.add(lock);
        }
        if (!checks.results.isEmpty() && !passed(checks.results)) return checks;
        if (vacant(source) || vacant(target)) {
            checks.add(check("实例安装状态", "该服务器尚未安装 DataEase，请先安装或从整体备份还原。", false));
            return checks;
        }
        // A health check is itself a read-only probe. Check the registered target and lock here,
        // then collect its live status once inside the task, including any connection failure.
        if ("check".equals(kind)) {
            checks.add(check("检查目标", "已选择登记实例，任务中将核对实际部署。", !source.isEmpty()));
            return checks;
        }
        if (pauseAllAutomation(command)) {
            String title = "核对暂停目标";
            checks.start(title);
            try {
                requireAutomationAccepted(source);
                execution.checkAutomationPause(source, required(command, "automationSnapshot"));
                checks.add(check(title, "已核对实例与调度清单。执行时先暂停调度，再核验结果。", true));
            } catch (Exception error) {
                checks.fail(title, error);
            }
            return checks;
        }
        if ("migrate".equals(kind) && "external".equals(text(source, "dbMode"))) {
            checks.add(check("源端数据库", sameHostSourceIssue(source), false));
            return checks;
        }
        if (!source.isEmpty()) {
            checks.start("源环境识别");
            boolean matches = false;
            try {
                ExecutionService.Inspection found = switch (kind) {
                    case "service" -> "stop".equals(text(command, "action"))
                            ? execution.inspectForStop(source, secrets(source))
                            : execution.inspectForService(source, secrets(source));
                    case "backup" -> execution.inspectBackupSource(source, secrets(source), text(command, "scope"));
                    default -> execution.inspect(source, secrets(source));
                };
                matches = versionMatches(source, found.instance());
                if ("backup".equals(kind)) execution.validateBackupIdentity(source, found, text(command, "scope"));
                if ("migrate".equals(kind)) execution.validateBackupIdentity(source, found, "整体备份");
                source.putAll(cleanConfig(found.instance()));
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
                return checks;
            }
            if (!matches) return checks;
            if ("backup".equals(kind)) {
                checks.start("备份范围");
                try {
                    execution.requireBackupScope(source, text(command, "scope"));
                    if (ExecutionService.metadataOnly(source, text(command, "scope"))) command.put("consistent", "online");
                    String detail = ExecutionService.metadataOnly(source, text(command, "scope"))
                            ? "只导出元数据库，不含独立引擎，不能用于自动还原。"
                            : ComposeManager.isManagedEnterprise(source) && !ComposeManager.isVendorEnterprise(source)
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
        if (kind.equals("migrate") && passed(checks.results)) {
            checks.start("源 V2 同步执行状态");
            try {
                execution.checkSourceSyncIdle(source, secrets(source));
                checks.add(check("源 V2 同步执行状态", "没有发现正在执行的同步记录。", true));
            } catch (Exception error) {
                checks.fail("源 V2 同步执行状态", error);
                return checks;
            }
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
        Set<String> conflictingRegistrations = new HashSet<>();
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
                // Early SFTP/runtime failures can leave the project and host identity unset.
                if (!checks.blocked.isEmpty()) return checks;
                String identity = text(target, "hostIdentity");
                if (identity.isBlank())
                    checks.add(check("目标主机身份", "无法确认实际Docker主机身份，不能预留新部署目标。", false));
                else if (sameHost && (!identity.equals(text(source, "hostIdentity"))
                        || bool(target, "runtimeBootstrap")))
                    checks.add(check("目标主机身份", "目标须使用 V2 当前所在的 Docker 主机。", false));
                else if (command.containsKey("installHostId") && (bool(target, "runtimeBootstrap")
                        || !identity.equals(text(installHost(command), "hostIdentity")) || !bool(target, "independentInstall")))
                    checks.add(check("目标主机身份", "未确认原实例所在的 Docker 主机和部署，请先重新验证原实例。", false));
                else command.put("targetHostIdentity", identity);
                if (bool(target, "independentInstall"))
                    command.put("independentProject", text(target, "composeProject"));
                command.put("runtimeBootstrap", Boolean.TRUE.equals(target.get("runtimeBootstrap")));
            } catch (Exception error) {
                checks.fail("新目标运行环境", error);
                return checks;
            }
            if ("install".equals(kind) && verifiedInstall != null && "external".equals(target.get("dbMode"))
                    && passed(checks.results)) {
                String title = "外部 MySQL 连接、权限与空库";
                checks.start(title);
                try {
                    execution.checkExternalInstall(target, targetCredentials(command, target));
                    command.put("externalDatabaseIdentity", target.get("databaseIdentity"));
                    checks.add(check(title, "已核对 MySQL 8 连接、库级权限及 utf8mb4 空库。", true));
                } catch (Exception error) {
                    checks.fail(title, error);
                    return checks;
                }
            }
            for (Map<String, Object> existing : instanceInventory().instances())
                if (!text(existing, "id").equals(text(command, "vacantTargetId"))
                        && samePhysicalHost(existing, target)
                        && !separateInstall(existing, target)
                        && !(sameHost && text(existing, "id").equals(text(source, "id")))
                        && !(kind.equals("install") && canRetryInstall(existing, target))) {
                    conflictingRegistrations.add(text(existing, "id"));
                    String name = text(existing, "name");
                    String message = sameHost
                            ? "源服务器还登记了「" + name + "」，不能再新建同机 V3。"
                            : registrationConflict(existing, target);
                    checks.add(check("目标主机检查", message, false));
                }
        } else if (!target.isEmpty() && !Objects.equals(text(source, "id"), text(target, "id"))) {
            checks.start("目标环境识别");
            try {
                boolean protectionRecovery = kind.equals("restore")
                        && !text(command, "protectionTaskId").isBlank();
                ExecutionService.Inspection found =
                        protectionRecovery
                                ? inspectProtectionTarget(command, store.get("backups", required(command, "backupId")),
                                        target, targetCredentials(command, target), "")
                                : execution.inspect(target, targetCredentials(command, target));
                // A manual V3 target may supply only SSH credentials. Keep the detected
                // built-in MySQL login local to this check, never in the command or result.
                inspectedTargetCredentials = found.credentials();
                boolean matches = protectionRecovery || versionMatches(target, found.instance());
                String mismatch = text(target, "version").equals(text(found.instance(), "version"))
                        ? "识别到的安装目录与所选目标不一致。请核对目标连接和安装目录。"
                        : "识别到目标版本 " + text(found.instance(), "version") + "，与预期版本 "
                                + text(target, "version") + " 不符。请核对目标实例和版本。";
                if (matches && kind.equals("migrate") && text(command, "targetId").isBlank() && !sameHost) {
                    var identity = new TreeMap<String, Object>();
                    for (String field : List.of("hostIdentity", "databaseIdentity", "composeProject", "version", "path", "port"))
                        identity.put(field, text(found.instance(), field));
                    command.put("manualTargetDigest", fingerprint(identity));
                    checks.manualTarget = found;
                }
                String portError = migrationPortError(command, target, found.instance());
                if (!portError.isBlank()) checks.add(check("V3 业务端口", portError, false));
                target.putAll(cleanConfig(found.instance()));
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
                                        : mismatch,
                                matches));
            } catch (ComposeManager.InstallationFilesUnavailable error) {
                checks.fail("目标环境安装文件", error);
                return checks;
            } catch (Exception error) {
                checks.fail("目标连接", error);
                return checks;
            }
            if (!passed(checks.results)) return checks;
        }
        if (kind.equals("automation")) {
            String title = "核对所选自动任务";
            checks.start(title);
            try {
                requireAutomationAccepted(source);
                requireAutomationSnapshot(command, execution.automation(source, secrets(source)));
                checks.add(check(title, "已核对调度清单。变更生效后，仅所选任务可按计划执行。", true));
            } catch (Exception error) {
                checks.fail(title, error);
            }
        }
        if (kind.equals("backup") && bool(command, "includeImages"))
            checks.add(check("镜像保护范围", "首版备份尚不包含容器镜像，请取消镜像打包，恢复时使用匹配离线介质。", false));
        if (kind.equals("service") && "start".equals(text(command, "action"))) {
            var history = newestTasks();
            if (recoveryRequired(source, history))
                checks.add(check("失败环境启动保护", recoveryHint(latestAcceptanceChange(source, history)), false));
        }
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
            String title = "迁移版本与两端目录、数据库检查";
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
                    checks.add(check(title, "迁移完成后全局 dectl 将指向本次迁移的 V3。", true));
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
                                "安装与自动任务保护",
                                protocol ? "安装包支持由运维中心启动应用并核验自动任务暂停状态。"
                                        : "离线介质必须声明非交互安装协议并禁止自行启动应用",
                                protocol));
            } else {
                boolean supported = execution.supportedDeployment(target);
                checks.add(
                        check(
                                "单机部署与自动任务保护",
                                supported ? "已识别受支持的 Compose 服务，启动时将核验自动任务暂停状态。"
                                        : ComposeManager.deploymentIssue(target),
                                supported));
            }
        }
        if (!sameHost && Set.of("migrate", "upgrade", "plugin").contains(kind)) {
            boolean coverage = coverageReady(source);
            checks.add(
                    check(
                            "migrate".equals(kind) ? "源端备份覆盖" : "保护备份范围",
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
        if (kind.equals("migrate") && !sameHost) {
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
                    throw bad(bool(backup, "metadataOnly") ? "该导出只包含元数据库，不能自动还原。"
                            : "此备份仅供校验和导出。请暂停原厂企业版实例后重新创建整体备份。");
                if (!text(command, "targetId").isBlank()
                        && text(command, "protectionTaskId").isBlank() && !coverageReady(target))
                    throw bad(protectionCoverageBlock(target));
                target.put(
                        "restorePurpose",
                        text(command, "restorePurpose").isBlank()
                                ? text(command, "purpose")
                                : text(command, "restorePurpose"));
                if (bool(target, "restoreToExisting")) {
                    execution.checkEnterpriseProtection(target, targetCredentials(command, target));
                    checks.add(check("还原到已有实例", "将先保护目标，保留目标网关和连接，按备份还原账号与业务数据。", true));
                }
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
                        if (!bool(target, "vendorProtectionRollback"))
                            execution.validateRollbackPackage(
                                    store.get("packages", required(command, "packageId")), backup, target);
                        valid =
                                "已校验".equals(text(backup, "status"))
                                        && text(verified, "dbType").equals(text(target, "dbType"))
                                        && text(verified, "arch").equals(text(target, "arch"));
                        checks.add(check("保护恢复版本回退", "先保存当前资源副本，再回退应用并还原原任务的整体备份。", valid));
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
                        && !rehearsalTarget(target))
                    checks.add(check("演练目标检查", "演练不能覆盖来源生产实例。", false));
                if (bool(command, "sourceOffline")
                        && BackupService.matchesSourceHost(map(backup, "instanceSnapshot"), target))
                    checks.add(check("原服务器状态", "原服务器不可用，不能在该服务器上选择恢复目标。", false));
            } catch (Exception error) {
                checks.fail("恢复介质", error);
            }
        }
        boolean independentBuiltinTarget = verifiedInstall != null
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
                    if (separateInstall(other, target)) continue;
                    Map<String, Object> observed = other;
                    boolean sameName =
                            !text(other, "dbName").isBlank()
                                    && text(other, "dbName")
                                            .equalsIgnoreCase(text(target, "dbName"));
                    if (sameName && !independentBuiltinTarget && !independentBuiltinDatabases(other, target)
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
                                    : "的同名数据库可能与目标共用，请在该实例的连接设置中验证后重试。";
                            checks.add(check("共享元数据库识别", "实例「" + name + "」" + action, false));
                            continue;
                        }
                    }
                    if (sharesDatabase(observed, target)) {
                        // A matching Compose service name is not evidence of a live shared database.
                        boolean confirmed = !text(observed, "databaseIdentity").isBlank()
                                && !text(target, "databaseIdentity").isBlank();
                        if (!confirmed && conflictingRegistrations.contains(text(other, "id"))) continue;
                        String name = text(other, "name");
                        checks.add(check("共享元数据库保护", confirmed
                                ? "目标与「" + name + "」共用元数据库。请使用独立数据库。"
                                : "目标数据库配置与「" + name + "」重叠。请在连接设置中核对数据库地址和库名。", false));
                    }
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
            var rollback = selectRollbackPackage(candidates, text(command, "rollbackPackageId"));
            execution.validateVendorRelease(rollback, pkg, target, targetCredentials(command, target), false);
            command.put("vendorRollbackPackageId", rollback.get("id"));
            checks.add(check(rollbackCheck, "已核对原厂部署和回退离线包 " + description + "。"
                    + (bool(target, "nativeInstallation") ? "保护备份通过后将保留原 dectl，切换为支持升级和回退的命令。卸载仍由原厂管理。" : "")
                    + (DataEaseOfflinePackage.supportsGatewayUpgrade(rollback, pkg) ? gatewayUpgradeDetail(rollback, pkg) : ""), true));
            return true;
        } catch (Exception error) {
            checks.fail(rollbackCheck, error);
            return false;
        }
    }

    static Map<String, Object> selectRollbackPackage(List<Map<String, Object>> candidates, String selection) {
        if (selection.isBlank()) {
            if (candidates.size() == 1) return candidates.get(0);
            throw new IllegalArgumentException("有多份当前版本的离线包，请在升级向导选择与原部署匹配的回退包。");
        }
        return candidates.stream().filter(item -> selection.equals(item.get("id"))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("所选回退包已不可用或与当前版本、架构不匹配，请重新选择。"));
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
            if (DataEaseVersionValidator.DEV_V3.equals(text(pkg, "version"))
                    || DataEaseVersionValidator.DEV_V3.equals(text(source, "version")))
                throw bad("dev-v3 是开发版本，不支持普通离线升级。");
            if (!major(text(pkg, "version")).equals(major(text(source, "version"))))
                throw bad("普通升级必须在相同主版本内，V2 → V3 请使用迁移。");
            if (ComposeManager.isManagedEnterprise(target) != "enterprise".equals(verified.get("edition"))
                    || ComposeManager.isManagedEnterprise(target) && !ComposeManager.isVendorEnterprise(target))
                throw bad("升级包须与当前部署的版本类型一致，且企业版须能核实原厂部署与回退介质。");
        }
        if (kind.equals("upgrade") && compareVersion(text(pkg, "version"), text(source, "version")) <= 0)
            throw bad("升级目标版本必须高于当前版本。");
        DataEaseOfflinePackage.requireManagedDeployment(verified, kind);
        String dbType = text(target, "dbType");
        boolean external = "external".equals(text(target, "dbMode"));
        if (external && (!kind.equals("install") || text(command, "vacantTargetId").isBlank()
                || !DataEaseOfflinePackage.ADAPTER.equals(verified.get("adapter"))))
            throw bad("外部 MySQL 仅支持在空服务器上使用原厂离线包全新安装。");
        if (!"MySQL".equals(dbType))
            throw bad("当前自动部署支持 MySQL，所选数据库为 " + dbType + "。");
        if (!normalizeArch(text(verified, "arch")).equals(normalizeArch(text(target, "arch"))))
            throw bad("离线包架构为 " + text(verified, "arch") + "，目标配置为 " + text(target, "arch") + "。");
        List<String> dbTypes = strings(verified.get("dbTypes"));
        if (!dbTypes.contains(dbType))
            throw bad("所选数据库为 " + dbType + "，离线包支持 " + String.join("、", dbTypes) + "。");
        if (external) {
            execution.validateExternalSettings(target, targetCredentials(command, target));
        } else if (DataEaseOfflinePackage.ADAPTER.equals(verified.get("adapter")) && !kind.equals("upgrade")) {
            Map<String, String> credentials = targetCredentials(command, target);
            if (!credentials.getOrDefault("dbUser", text(target, "dbUser")).equals("root")
                    || credentials.getOrDefault("dbPassword", "").length() < 8)
                throw bad("内置MySQL安装需root管理账号和至少8个字符的密码。");
            if (!text(target, "dbName").matches("[A-Za-z][A-Za-z0-9_]{0,63}"))
                throw bad("新数据库名称仅支持字母、数字与下划线。");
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

    private static String sameHostSourceIssue(Map<String, Object> source) {
        if ("external".equals(text(source, "dbMode")))
            return "当前 V2 使用外部数据库。自动迁移仅支持内置 MySQL，迁入已有 V3 也有此限制。";
        if (source.containsKey("databaseService") && text(source, "databaseService").isBlank()
                && !text(source, "dbHost").isBlank())
            return "当前 V2 的 Compose 项目中未识别到内置 MySQL 服务。请核对数据库配置。自动迁移暂不支持外部数据库。";
        if (!ComposeManager.isVendorEnterprise(source) && !ComposeManager.communityMigrationSource(source))
            return "同机新建 V3 需要可核验的单机企业版或社区版 V2 和独立的内置 MySQL。";
        if (!Set.of("local", "ssh").contains(text(source, "connection"))
                || !"MySQL".equals(text(source, "dbType")) || text(source, "composeProject").isBlank()
                || text(source, "databaseService").isBlank()
                || text(source, "hostIdentity").isBlank() || text(source, "databaseIdentity").isBlank())
            return "同机迁移需要可创建整体保护备份的单机 V2、内置 MySQL 和可用的本机或 SSH 连接。";
        if (!DataEaseVersionValidator.isSupportedV2Release(text(source, "version")))
            return "同机迁移支持 v2.10.26 及以上的 V2 实例。";
        return "";
    }

    private void validateSameHostMigration(Map<String, Object> source, Map<String, Object> target,
            Map<String, Object> pkg, Map<String, Object> command) throws Exception {
        if (ComposeManager.isManagedEnterprise(source) && !ComposeManager.isVendorEnterprise(source))
            throw bad(protectionCoverageBlock(source));
        String issue = sameHostSourceIssue(source);
        if (!issue.isBlank()) throw bad(issue);
        boolean enterprise = ComposeManager.isVendorEnterprise(source);
        if (!DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter"))
                || enterprise != ComposeManager.isVendorEnterprise(target)
                || !(enterprise ? "enterprise" : "community").equals(pkg.get("edition"))
                || !DataEaseVersionValidator.isV3Target(text(pkg, "version")))
            throw bad("请选择与 V2 相同类型的 V3 " + (enterprise ? "企业版" : "社区版") + "完整离线包。");
        if (!text(target, "name").equals(text(source, "name"))
                || !text(target, "environment").equals(instanceEnvironment(source)))
            throw conflict("V2 名称或环境标识已变化，请重新确认迁移目标。");
        if (bool(command, "takeOverPort") && (bool(source, "businessProxy")
                || source.get("businessPorts") instanceof List<?> entries && entries.size() != 1
                || !text(source, "port").matches("[1-9][0-9]{0,4}") || number(source, "port") > 65535))
            throw bad("只有能确认唯一业务映射的 V2 才可接管原端口。");
        if (text(target, "port").equals(text(source, "port")))
            throw bad("新 V3 的业务端口须与 V2 不同，以便保留原实例。");
        validatePackage(pkg, target, "install", source, command, pkg);
    }

    private ExecutionService.Inspection inspectProtectionTarget(Map<String, Object> command,
            Map<String, Object> backup, Map<String, Object> target, Map<String, String> credentials,
            String currentTaskId) throws Exception {
        var previous = requireProtectionRestore(command, backup, target, currentTaskId);
        // This checks the host, path, Compose services and actual MySQL identity even when
        // the release changed before the new version could be recorded in the inventory.
        var found = execution.inspectRecoveryTarget(target, credentials);
        if (!matchesProtectionVersion(previous, backup, target, found.instance()))
            throw conflict("实际版本 " + text(found.instance(), "version")
                    + " 与原任务不符。请核对目标部署，未执行还原。");
        String version = text(found.instance(), "version");
        if (currentTaskId.isBlank()) command.put("protectionTargetVersion", version);
        else if (!version.equals(text(command, "protectionTargetVersion")))
            throw conflict("预检查后目标版本发生变化。请重新检查，未执行还原。");
        return found;
    }

    private static boolean matchesProtectionVersion(Map<String, Object> previous, Map<String, Object> backup,
            Map<String, Object> target, Map<String, Object> actual) {
        String version = text(actual, "version");
        if (version.isBlank()) return false;
        if (!"upgrade".equals(text(previous, "kind")) || text(map(previous, "command"), "vendorRollbackPackageId").isBlank())
            return version.equals(text(target, "version"));
        String original = text(backup, "version");
        return ComposeManager.isVendorEnterprise(actual) && !original.isBlank() && original.equals(text(map(previous, "instanceSnapshot"), "version"))
                && (version.equals(original) || version.equals(text(map(previous, "packageSnapshot"), "version")));
    }

    private Map<String, Object> requireProtectionRestore(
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
        return previous;
    }

    private void validateVendorProtectionRollback(Map<String, Object> command, Map<String, Object> backup,
            Map<String, Object> target, Map<String, String> credentials) throws Exception {
        if (!ComposeManager.isVendorEnterprise(target) || text(command, "protectionTaskId").isBlank()) return;
        var previous = store.get("tasks", text(command, "protectionTaskId"));
        boolean switchVersion = !text(backup, "version").equals(text(target, "version"));
        if (!switchVersion && !bool(previous, "apisixUpgrade")) return;
        var previousCommand = map(previous, "command");
        if (!"upgrade".equals(text(previous, "kind")) || !required(command, "packageId").equals(text(previousCommand, "vendorRollbackPackageId")))
            throw bad("回退包与原升级任务不符，请从原任务重新发起还原。");
        var rollback = store.get("packages", text(command, "packageId"));
        execution.validateVendorRollback(rollback, store.get("packages", required(previousCommand, "packageId")),
                backup, target, credentials);
        if (switchVersion) target.put("vendorProtectionRollback", true);
    }

    private boolean currentRecoveryTask(Map<String, Object> target, Map<String, Object> failed, String currentTaskId) {
        var tasks = newestTasks();
        if (!currentTaskId.isBlank()) tasks.removeIf(t -> currentTaskId.equals(t.get("id")));
        return text(failed, "id").equals(recoveryTaskId(target, tasks, pendingProtection(tasks)));
    }

    // A failed retry still belongs to the original operation and its rollback media.
    // A later resource-only restore cannot vouch for the database.
    private static String recoveryTaskId(Map<String,Object> instance, List<Map<String,Object>> tasks, Set<String> pending) {
        if (pending.isEmpty()) return "";
        for (var task : tasks) {
            if (!pending.contains(text(task, "id")) || !text(instance, "id").equals(task.get("targetId"))
                    || !currentDeployment(instance, task)) continue;
            String parent = text(task, "inheritedProtectionTaskId");
            if ("restore".equals(task.get("kind")) && pending.contains(parent)
                    && tasks.stream().anyMatch(t -> parent.equals(t.get("id"))
                        && instance.get("id").equals(t.get("targetId")) && currentDeployment(instance, t)
                        && !text(t, "targetBackupId").isBlank() && t.get("targetBackupId").equals(task.get("targetBackupId"))))
                return parent;
            return text(task, "id");
        }
        return "";
    }

    private String blockedByRecovery(Map<String,Object> command, List<Map<String,Object>> tasks) {
        String kind = text(command, "kind");
        if (!Set.of("migrate", "upgrade", "plugin", "restore").contains(kind)
                || "restore".equals(kind) && "整体备份".equals(command.get("scope"))) return "";
        var pending = pendingProtection(tasks);
        for (String id : operationIds(command)) {
            String blocker = recoveryTaskId(store.get("instances", id), tasks, pending);
            if (!blocker.isEmpty()) return blocker;
        }
        return "";
    }

    public Map<String, Object> task(String id) {
        return task(id, null);
    }

    public Map<String, Object> task(String id, Long logFrom) {
        var task = store.get("tasks", id);
        if (logFrom != null) {
            if (logFrom < 0) throw bad("日志位置不能为负数。");
            var logs = strings(task.get("logs"));
            long offset = number(task, "logOffset");
            long end = offset + logs.size();
            // An expired cursor gets the full retained window. Stage anchors stay absolute.
            long from = logFrom >= offset && logFrom <= end ? logFrom : offset;
            task.put("logs", logs.subList((int) (from - offset), logs.size()));
            task.put("logFrom", from);
            task.put("logEnd", end);
            task.put("logOffset", offset);
        }
        return taskView(task, store.find("instances", text(task, "targetId")).orElse(null), List.of(), false);
    }

    private static String migrationImpact(Map<String, Object> task, String sourceRecovery, boolean targetRestored) {
        boolean copied = maps(task.get("stages")).stream().anyMatch(stage ->
                MigrationService.Phase.ENGINE.title().equals(text(stage, "title"))
                        && "passed".equals(text(stage, "status")));
        String impact = copied ? "已迁入数据和资源，迁移未完成，未自动回退。"
                : bool(task, "dataChanged") ? "V3 可能已写入部分数据或资源，未自动回退。"
                : "尚未向 V3 复制数据和资源。";
        if (!text(task, "serviceRecoveryError").isBlank())
            impact += "目标服务恢复失败。" + text(task, "serviceRecoveryError");
        else if (targetRestored) impact += "已恢复 V3 迁移前的服务状态。";
        return impact + sourceRecovery.strip();
    }

    private Map<String, Object> taskView(Map<String, Object> task, Map<String, Object> target,
            List<Map<String, Object>> visibleInstances, boolean summary) {
        var result = publicRecord(summary ? taskSummary(task) : task);
        if (!summary && "failed".equals(task.get("state")) && sameHostMigration(map(task, "command"))
                && (bool(task, "portReturned") || "resolved".equals(text(map(task, "reconciliation"), "status"))
                        && ("unclaimed".equals(task.get("preparationPhase")) || sourceOnlyRecovery(task)))) {
            var original = map(task, "instanceSnapshot");
            var source = store.find("instances", text(task, "instanceId")).orElse(Map.of());
            if ("已停止".equals(source.get("status")) && sameTaskDeployment(source, original)
                    && text(source, "id").equals(text(original, "id")) && !bool(source, "recoveryRequired")
                    && !isLocked(text(source, "id"))) result.put("canStartSource", true);
        }
        if (!summary && pluginNotSubmitted(task) && target != null && !recoveryRequired(target)
                && text(task, "id").equals(text(latestAcceptanceChange(target, newestTasks()), "id")))
            result.put("canVerifyPluginRuntime", true);
        // Older tasks reported success even when the original service list excluded the V2 application.
        if ("failed".equals(task.get("state")) && bool(task, "sameHostMigration")
                && task.get("sourceRunningServices") instanceof List<?> running) {
            String app = text(map(task, "instanceSnapshot"), "applicationService");
            if (!app.isBlank() && !running.contains(app)) {
                for (String field : List.of("migrationImpact", "error")) {
                    String message = text(result, field);
                    if (message.endsWith("V2 服务已恢复。"))
                        result.put(field, message.substring(0, message.length() - "V2 服务已恢复。".length()) + V2_REMAINS_STOPPED);
                }
            }
        }
        var handback = summary ? PortReturn.NONE : portReturn(task, target);
        if ((summary || !handback.reason().isBlank()) && bool(task, "portReturnPending") && result.containsKey("error"))
            result.put("error", text(result, "error").replace("请在任务详情确认交还端口，恢复原 V2。", "请在任务详情核对端口交还条件。"));
        if (!handback.reason().isBlank()) result.put("portReturnBlocked", handback.reason());
        if (handback.waiting()) result.put("portReturnWaiting", true);
        if (handback.allowed()) {
            result.put("canReturnPort", true);
            result.put("restartSource", strings(task.get("sourceRunningServices"))
                    .contains(text(map(task, "instanceSnapshot"), "applicationService")));
            result.put("temporaryPort", text(map(map(task, "command"), "config"), "port"));
        }
        if ("reconciliation_required".equals(text(task, "state")) && "checking".equals(preparationPhase(task)))
            result.put("registrationOnly", true);
        if ("reconciliation_required".equals(text(task, "state"))
                && borrowedHost(task, text(map(task, "command"), "installHostId")))
            result.put("additionalInstall", true);
        if ("reconciliation_required".equals(text(task, "state")) && interruptedPortTransfer(task)) {
            result.put("checkReturnedPort", true);
            result.put("temporaryPortSaved", portRestored(task));
        }
        if ("reconciliation_required".equals(text(task, "state")) && beforeTargetClaim(task))
            result.put("beforeTargetClaim", true);
        if ("reconciliation_required".equals(text(task, "state")) && sourceOnlyRecovery(task))
            result.put("sourceOnlyRecovery", true);
        if ("reconciliation_required".equals(text(task, "state")) && interruptedOnlineBackup(task))
            result.put("onlineBackupInterrupted", true);
        if ("uninstall".equals(task.get("kind")) && "reconciliation_required".equals(task.get("state"))
                && !text(map(task, "archiveBinding"), "directoryIdentity").isBlank())
            result.put("canResumeArchive", true);
        if (retainedArchive(task)) {
            // The inventory hides a vacant slot when another deployment occupies the same host.
            // Link its archive from the visible rows without changing the server used for cleanup.
            var server = target != null ? target : store.find("instances", text(task, "targetId")).orElse(Map.of());
            boolean bound = text(map(task, "archiveBinding"), "machineIdentity").equals(text(server, "machineIdentity"));
            result.put("canCleanArchive", bound);
            if (bound && !visibleInstances.isEmpty()) {
                String key = serverKey(server);
                result.put("archiveInstanceIds", visibleInstances.stream()
                        .filter(instance -> key.equals(serverKey(instance)))
                        .map(instance -> text(instance, "id")).toList());
            }
        }
        if ("automation".equals(text(task, "kind"))) {
            // Older records used the same title for granting and revoking authorization.
            String action = label("automation", map(task, "command"));
            result.put("operationLabel", action);
            result.put("title", action + " · " + text(task, "instanceName"));
        }
        // Older runs kept only the final timeout message. Do not invent a probe result or rewrite their logs.
        if ("migrate".equals(text(task, "kind")) && "failed".equals(text(task, "state"))
                && !task.containsKey("failureDiagnostic")
                && text(task, "error").contains("应用调度隔离组件未就绪")
                && Set.of("在同一主机准备独立 V3", "隔离启动目标环境", "启动目标环境并暂停自动任务").contains(text(task, "failureStage"))) {
            String error = text(task, "error");
            result.put("failureDiagnostic", new OperationDiagnostic("V3 启动与调度核验",
                    "V3 启动检查超时，旧任务未记录具体原因。",
                    "查看 V3 启动日志，检查数据库连接和调度保护组件。",
                    "历史记录").view(""));
            String source = error.contains("已恢复迁移前运行的 V2 服务") ? "已恢复迁移前运行的 V2 服务。"
                    : error.contains("未能确认 V2 恢复") ? "未能确认 V2 恢复，请检查源服务。" : "";
            result.put("migrationImpact", migrationImpact(task, source, false));
        }
        if (!text(task, "targetId").isBlank())
            result.put("currentTarget", target != null && !vacant(target) && currentDeployment(target, task));
        if (!summary && "failed".equals(task.get("state")) && !bool(result, "currentTarget")
                && detachedProtection(task)) {
            result.put("canReleaseProtection", true);
            result.put("protectedBackupId", protectionPoint(task));
        }
        if (bool(result, "currentTarget") && "failed".equals(text(task, "state"))
                && Set.of("install", "restore").contains(text(task, "kind"))
                && !text(target, "stagedMysqlContainer").isBlank())
            result.put("incompleteDeployment", true);
        if ("restore".equals(text(task, "kind"))) {
            String protectionTaskId = text(map(task, "command"), "protectionTaskId");
            if (!protectionTaskId.isBlank()) result.put("protectionTaskId", protectionTaskId);
            result.put("restoredAdminAccount", restoreReplacesAdmin(text(task, "scope"), map(task, "targetInstanceSnapshot")));
        }
        return result;
    }

    private static Map<String, Object> selectFields(Map<String, Object> record, String... keys) {
        var result = new LinkedHashMap<String, Object>();
        for (String key : keys) if (record.containsKey(key)) result.put(key, record.get(key));
        return result;
    }

    private static Map<String, Object> taskSummary(Map<String, Object> task) {
        var summary = selectFields(task, "id", "title", "kind", "state", "status", "operationLabel",
                "createdAt", "startedAt", "endedAt", "duration", "date", "host", "version", "scope",
                "instanceId", "targetId", "instanceName", "targetName", "activityStartedAt", "progress",
                "currentStage", "currentCheck", "currentCheckStartedAt", "stageActivity", "logEnd",
                "error", "failureStage", "interruptedStage", "needsAttention", "dataChanged", "upgradeRecovered", "upgradeRollbackError",
                "archiveState", "archiveDetail", "rollbackPackageId", "backupId", "sourceBackupId", "targetBackupId", "targetResourceBackupId",
                "inheritedProtectionTaskId", "restorePurpose", "sameHostMigration", "apisixUpgrade", "v2ComponentUpgrade");
        // Compact stage markers also power the instance progress panel. Omit check
        // payloads, diagnostic traces, logs and full configuration snapshots.
        if (task.containsKey("stages")) summary.put("stages", maps(task.get("stages")).stream()
                .map(row -> "running".equals(row.get("status"))
                        ? selectFields(row, "title", "name", "status", "startedAt", "detail")
                        : selectFields(row, "title", "name", "status", "startedAt")).toList());
        if (task.containsKey("packageSnapshot"))
            summary.put("packageSnapshot", selectFields(map(task, "packageSnapshot"), "id", "version", "arch", "edition", "sha256"));
        if (task.containsKey("instanceSnapshot"))
            summary.put("instanceSnapshot", selectFields(map(task, "instanceSnapshot"), "name", "host"));
        if (task.containsKey("reconciliation"))
            summary.put("reconciliation", selectFields(map(task, "reconciliation"), "status", "confirmedAt"));
        if (needsAttention(task)) summary.put("needsAttention", true);
        return summary;
    }

    private static boolean needsAttention(Map<String,Object> task) {
        return bool(task, "needsAttention") || "check".equals(task.get("kind"))
                && maps(map(task, "report").get("checks")).stream()
                        .anyMatch(check -> !"passed".equals(check.get("status")));
    }

    public List<String> logs(String id) {
        return strings(store.get("tasks", id).get("logs"));
    }

    public Map<String, Object> automation(String id) throws Exception {
        Map<String, Object> instance;
        synchronized (this) { instance = requireUnlocked(id); requireAutomationAccepted(instance); }
        return execution.automation(instance, secrets(instance));
    }

    private static Map<String, Object> automationFlags(Map<String, Object> result) {
        var flags = new LinkedHashMap<>(pausedAutomation());
        for (var row : maps(result.get("jobs")))
            if (bool(row, "enabled") && flags.containsKey(text(row, "category"))) flags.put(text(row, "category"), true);
        return flags;
    }

    private synchronized void recordAutomationPause(String id, Map<String, Object> instance, int running) {
        var task = store.get("tasks", id);
        String pausedAt = now();
        task.put("automationPausedAt", pausedAt);
        finishStage(task, "passed", running == 0 ? "调度器已暂停，没有正在执行的任务。"
                : "后续调度已暂停，已有 " + running + " 个任务将继续执行。");
        var current = store.get("instances", text(instance, "id"));
        current.putAll(obj("automation", pausedAutomation(), "automationCheckedAt", pausedAt));
        store.saveInstanceAndTask(current, task);
        beginStage(id, AUTOMATION_VERIFY, 50);
        appendLog(id, "后续调度已暂停，正在核验调度器与实例状态。");
    }

    private synchronized void requireAutomationAccepted(Map<String, Object> instance) {
        var history = newestTasks();
        if (recoveryRequired(instance, history)) throw conflict("请先完成实例恢复和运行核验。");
        String reason = automationBlockReason(instance, latestAcceptanceChange(instance, history));
        if (!reason.isEmpty()) throw conflict(reason);
    }

    private static String automationBlockReason(Map<String, Object> instance,
            Map<String, Object> latest) {
        if (bool(instance, "recoveryRequired") || legacyBindings(instance) || bool(instance, "needsComposeRestart"))
            return "请先完成实例恢复和运行核验。";
        if (rehearsalTarget(instance) || "rehearsal".equals(text(latest, "restorePurpose")))
            return "演练环境的自动任务保持暂停。";
        if (!"MySQL".equals(text(instance, "dbType"))
                || !"single-compose".equals(text(map(instance, "environmentConfig"), "deployment")))
            return "管理自动任务仅支持已识别的单机 Docker Compose / MySQL 环境。";
        if (pluginNotSubmitted(latest)) return "插件安装未提交。请先启动原服务，在任务详情重新核验运行状态。";
        return verifiedCompletion(latest) ? "" : "请先处理最近一次变更任务中的核验问题。";
    }

    private static Map<String, Object> latestAcceptanceChange(
            Map<String, Object> instance, List<Map<String, Object>> newestFirst) {
        return newestFirst.stream()
                .filter(task -> text(instance, "id").equals(text(task, "targetId"))
                        && currentDeployment(instance, task)
                        && ACCEPTANCE_KINDS.contains(text(task, "kind"))
                        // A verified rollback restores the previous baseline. It never grants
                        // permission on its own or resumes previously paused jobs.
                        && !recoveredUpgrade(task) && !unchangedFailedTarget(task))
                .findFirst().orElse(Map.of());
    }

    private static boolean recoveredUpgrade(Map<String, Object> task) {
        return "upgrade".equals(text(task, "kind")) && "failed".equals(text(task, "state"))
                && bool(task, "upgradeRecovered");
    }

    private static boolean verifiedCompletion(Map<String, Object> task) {
        Map<String, Object> acceptance = map(task, "acceptance");
        return "succeeded".equals(text(task, "state"))
                && bool(acceptance, "automatedPassed")
                && !text(acceptance, "completedAt").isBlank();
    }

    // A failed migration binds recovery to its task. After a successful migration
    // the administrator can explicitly restore the same target protection point.
    private static boolean restoredMigrationProtection(Map<String, Object> migration, Map<String, Object> restore) {
        if (migration == null || restore == null || !verifiedCompletion(restore)
                || !Set.of("recovery", "disaster").contains(text(restore, "restorePurpose"))
                || !"整体备份".equals(text(restore, "scope"))
                || text(restore, "backupId").isBlank()
                || !text(restore, "backupId").equals(text(migration, "targetBackupId"))) return false;
        String inherited = text(restore, "inheritedProtectionTaskId");
        if (inherited.isBlank()) return verifiedCompletion(migration);
        return "failed".equals(text(migration, "state")) && inherited.equals(text(migration, "id"));
    }

    // A protection copy belongs to the data before the write, even when the
    // application version and the database identity did not change.
    private static boolean predatesChange(Map<String, Object> backup, Map<String, Object> change) {
        if (change == null) return false;
        if (text(change, "targetBackupId").equals(text(backup, "id"))
                || text(change, "id").equals(text(backup, "taskId"))) return true;
        String point = text(backup, "recoveryPoint");
        String boundary = text(change, "executionEndedAt");
        if (boundary.isBlank()) boundary = text(change, "startedAt");
        try {
            return Instant.parse(point.isBlank() ? text(backup, "createdAt") : point)
                    .isBefore(Instant.parse(boundary));
        } catch (java.time.format.DateTimeParseException unknown) {
            return false;
        }
    }

    private static boolean isAcceptedSameHostMigration(Map<String, Object> task) {
        return completesSameHostMigration(task)
                && verifiedCompletion(task);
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
        if (!verifiedPendingMigration(task) && !verifiedCompletion(task))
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
        var tasks = store.taskIndex();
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
        if (port.isBlank() || port.equals(text(actual, "port"))) return "";
        return "确认的端口 " + port + " 与目标实际配置 " + text(actual, "port")
                + " 不一致，请核对目标配置后重新确认。";
    }

    private static String restorePurpose(Map<String,Object> command, Map<String,Object> destination) {
        String requested = text(command, "restorePurpose"), legacy = text(command, "purpose");
        if (requested.isBlank()) requested = legacy;
        // Legacy clients may omit the purpose. Never infer authorization for a business rebuild.
        if (requested.isBlank()) return rehearsalTarget(destination) ? "rehearsal" : "";
        if (!Set.of("disaster", "rehearsal", "recovery").contains(requested)
                || !legacy.isBlank() && "rehearsal".equals(legacy) != "rehearsal".equals(requested))
            throw bad("恢复用途不一致，请重新选择。");
        if (rehearsalTarget(destination) && !"rehearsal".equals(requested))
            throw bad("该实例仅用于恢复演练。故障恢复请选择其他业务实例或空服务器。");
        return requested;
    }

    private static boolean rehearsalTarget(Map<String, Object> instance) {
        return "rehearsal".equals(text(instance, "environmentPurpose")) || "演练".equals(text(instance, "tag"));
    }

    private static void normalizeHealth(Map<String, Object> instance) {
        Object report = instance.get("healthReport");
        Object checks = report instanceof Map<?, ?> r ? r.get("checks") : report;
        if (text(instance, "lastCheck").isBlank() || !(checks instanceof List<?> rows) || rows.isEmpty())
            clearHealthReport(instance);
    }

    private static void clearHealthReport(Map<String, Object> instance) {
        instance.remove("healthReport");
        instance.remove("lastCheck");
        instance.put("health", "未检查");
    }

    // Never republish ports on read or during a backup of a pre-upgrade installation.
    private static boolean legacyBindings(Map<String, Object> instance) {
        return Set.of("isolated", "validating", "unknown").contains(text(instance, "accessMode"))
                || "隔离运行".equals(text(instance, "status"));
    }

    private static void clearLegacyBindings(Map<String, Object> instance) {
        instance.remove("accessMode");
        instance.remove("isolateWithoutPorts");
        instance.remove("isolationSupported");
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
            Map<String, Object> target, ExecutionService.CheckProgress progress,
            ExecutionService.Inspection justRegistered) throws Exception {
        String kind = text(task, "kind");
        if ("migrate".equals(kind) || "plugin".equals(kind))
            return execution.acceptanceHealth(target, secrets(target), true, progress, justRegistered);
        // Older or interrupted tasks may not have recorded the authenticated table inventory.
        Optional<Boolean> expected = task.get("pluginRegistryExpected") instanceof Boolean present
                ? Optional.of(present) : Optional.empty();
        if (expected.isEmpty() && "restore".equals(kind)) {
            String backup = text(map(task, "command"), "backupId");
            expected = execution.backupPluginRegistry(store.get("backups", backup));
        }
        if (expected.isEmpty() && !text(task, "targetBackupId").isBlank())
            expected = execution.backupPluginRegistry(store.get("backups", text(task, "targetBackupId")));
        boolean required = expected.orElse(!"install".equals(kind));
        return execution.acceptanceHealth(target, secrets(target), required, progress, justRegistered);
    }

    private boolean needsGatewayRecheck(Map<String, Object> task, boolean retry) {
        if (bool(task, "apisixUpgrade")) return retry;
        String original = text(map(task, "command"), "protectionTaskId");
        return "restore".equals(text(task, "kind")) && !original.isBlank()
                && bool(store.get("tasks", original), "apisixUpgrade");
    }

    private List<Map<String, Object>> runAcceptanceChecks(String id, Map<String, Object> target,
            Map<String, Object> basis, String title, int milestone, ExecutionService.Inspection justRegistered) throws Exception {
        beginStage(id, title, milestone);
        updateTask(id, obj("liveChecks", List.of(), "currentCheck", ""));
        var progress = taskChecks(id);
        var observed = new ArrayList<>(acceptanceHealth(basis, new LinkedHashMap<>(target), progress, justRegistered));
        // Initial upgrades check the release during startup. A manual restore or
        // a later verification must not rely on the earlier container inspection.
        if (passed(observed) && needsGatewayRecheck(basis, justRegistered == null)) {
            String label = "网关、应用镜像与 JDBC 驱动";
            progress.start(label);
            var release = map(basis, "packageSnapshot");
            if (!text(target, "version").equals(text(release, "version")))
                throw conflict("目标版本与任务记录的离线包不一致，已停止核验。");
            execution.verifyGatewayRelease(release, target, secrets(target), line -> appendLog(id, line));
            var result = check(label, "实际运行的镜像与驱动均匹配 " + text(release, "version") + " 离线包。", true);
            observed.add(result);
            progress.result(result);
        }
        // A successful Excel probe cannot replace missing or failed runtime checks.
        if (passed(observed) && "migrate".equals(text(basis, "kind"))) {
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
                "checkedAt", now()));
        return acceptance;
    }

    // This checkpoint is written atomically with the target's temporary port, before V2 starts.
    private static boolean portRestored(Map<String, Object> task) {
        var command = map(task, "command");
        String port = text(map(command, "config"), "port");
        return bool(task, "portReturnPending") && sameHostMigration(command) && bool(command, "takeOverPort")
                && !port.isBlank() && port.equals(text(map(task, "targetInstanceSnapshot"), "port"))
                && !port.equals(text(map(task, "instanceSnapshot"), "port"));
    }

    // A crash may precede the atomic update of both registrations. Recover from
    // the two live Compose projects, never infer a successful transfer from SQLite.
    private static boolean interruptedPortTransfer(Map<String, Object> task) {
        var command = map(task, "command");
        String original = text(map(task, "instanceSnapshot"), "port");
        return sameHostMigration(command) && bool(command, "takeOverPort") && bool(task, "sameHostMigration")
                && bool(task, "dataChanged") && !bool(task, "portReturned")
                && (bool(task, "portReturnPending") || !text(task, "portPhase").isBlank()
                        || "接管 V2 业务端口".equals(text(task, "interruptedStage"))
                        || !original.isBlank() && original.equals(text(map(task, "targetInstanceSnapshot"), "port")));
    }

    private ExecutionService.DectlChange checkReturnDectl(Map<String, Object> task, Map<String, Object> target,
            Map<String, String> credentials) throws Exception {
        String before = text(task, "dectlBeforeSwitch");
        // Older handbacks have no CLI receipt. If the switch was never reached,
        // do not try to claim an installation's independent launcher.
        if (before.isBlank() && !Set.of("taking_over", "taken_over").contains(text(task, "portPhase"))
                && !Set.of("接管 V2 业务端口", SWITCH_DECTL_STAGE).contains(text(task, "interruptedStage"))
                && maps(task.get("stages")).stream().noneMatch(row -> SWITCH_DECTL_STAGE.equals(text(row, "title"))
                        && !text(row, "startedAt").isBlank()))
            return ExecutionService.DectlChange.CURRENT;
        String current = execution.inspectReturnDectl(target, credentials);
        if ("created".equals(current) && "missing".equals(before)) return ExecutionService.DectlChange.CREATED;
        if ("replaced".equals(current) && ("source".equals(before)
                || before.isBlank() && SWITCH_DECTL_STAGE.equals(text(task, "interruptedStage"))))
            return ExecutionService.DectlChange.REPLACED;
        if (Set.of("source", "missing").contains(current) && (before.isBlank() || before.equals(current)))
            return ExecutionService.DectlChange.CURRENT;
        throw OperationDiagnostic.failure("现场核查", "核对 dectl 归属", "全局 dectl 与原记录不符。",
                "请核对源 V2 命令和本次 V3 的安装目录，再重新核查。");
    }

    private Map<String, Object> inspectReturnedPort(Map<String, Object> task, Map<String, Object> endpoint,
            Map<String, String> credentials) throws Exception {
        boolean source = text(endpoint, "id").equals(text(task, "instanceId"));
        var snapshot = map(task, source ? "instanceSnapshot" : "targetInstanceSnapshot");
        if (!sameTaskDeployment(endpoint, snapshot) || !text(endpoint, "id").equals(text(snapshot, "id"))
                || !text(endpoint, "port").equals(text(snapshot, "port")))
            throw conflict("实例登记已变化，请核对本次迁移的原部署。");
        var observed = execution.inspectForService(endpoint, credentials);
        execution.validateMigrationIdentity(snapshot, observed);
        var actual = observed.instance();
        String business = text(map(task, "instanceSnapshot"), "port");
        String temporary = text(map(map(task, "command"), "config"), "port");
        String port = text(actual, "port");
        if (business.isBlank() || temporary.isBlank() || business.equals(temporary)
                || !(source ? port.equals(business) : port.equals(temporary) || !portRestored(task) && port.equals(business)))
            throw OperationDiagnostic.failure("现场核查", "核对端口交还结果", "实际端口与交还记录不符。",
                    "请核对 V2 业务端口和 V3 临时端口，再重新核查。");
        var running = execution.runningMigrationServices(actual, observed.credentials());
        var previous = strings(task.get("sourceRunningServices"));
        boolean restored = source && previous.equals(running);
        boolean started = restored && running.contains(text(actual, "applicationService"));
        if ((!restored && !running.isEmpty()) || !(started ? "运行中" : "已停止").equals(text(actual, "status")))
            throw OperationDiagnostic.failure("现场核查", "核对端口交还后的服务",
                    source ? "V2 服务与迁移前不一致。" : "V3 仍有服务运行。",
                    source ? "请核对 V2 应用及配套服务后重试。" : "请先停止 V3 应用及配套服务，再重新核查。");
        var observation = obj("instanceId", endpoint.get("id"), "applicationState", actual.get("status"),
                "migrationDatabaseStopped", bool(actual, "migrationDatabaseStopped"),
                "sourceRestored", restored, "status", "passed", "checkedAt", now());
        if (!source) {
            observation.put("targetPort", port);
            observation.put("dectlPending", checkReturnDectl(task, endpoint, credentials) != ExecutionService.DectlChange.CURRENT);
            execution.checkFreeMigrationPort(endpoint, credentials, temporary);
        } else if (!started) execution.checkFreeMigrationPort(endpoint, credentials, business);
        return observation;
    }

    private void recordPortReturn(Map<String, Object> task, boolean started) {
        String port = text(map(task, "instanceSnapshot"), "port");
        String result = "已停止 V3 并交还端口 " + port + "。" + (started ? "已恢复迁移前的 V2 服务。" : "V2 仍处于停止状态。");
        task.putAll(obj("state", "failed", "status", "失败", "endedAt", now(), "progress", 100,
                "failureStage", "已终止同机迁移", "portReturned", true, "portReturnPending", false,
                "error", result, "migrationImpact", result, "failureReason", "同机迁移已终止。"));
        task.remove("failureDiagnostic");
        task.put("duration", duration(task));
    }

    private record PortReturn(boolean allowed, String reason, boolean waiting) {
        static final PortReturn READY = new PortReturn(true, "", false);
        static final PortReturn NONE = new PortReturn(false, "", false);
    }

    private PortReturn portReturn(Map<String,Object> task, Map<String,Object> target) {
        var command = map(task, "command");
        boolean pending = "pending_acceptance".equals(task.get("state"));
        if (!sameHostMigration(command) || !bool(command, "takeOverPort") || !bool(task, "sameHostMigration")
                || !bool(task, "dataChanged") || bool(task, "portReturned") || text(map(command, "config"), "port").isBlank()
                || !text(task, "instanceId").equals(text(command, "sourceId"))
                || !text(task, "targetId").equals(text(command, "newTargetId"))
                || !pending && !("failed".equals(task.get("state")) && (bool(task, "portReturnPending")
                        || "任务已终止".equals(text(task, "failureStage"))))) return PortReturn.NONE;
        var source = store.find("instances", text(task, "instanceId")).orElse(Map.of());
        var original = map(task, "instanceSnapshot");
        if (target == null || !currentDeployment(target, task) || !sameTaskDeployment(source, original)
                || !ExecutionService.migrationDectlPair(source, target) || text(original, "port").isBlank()
                || !text(original, "port").equals(text(source, "port"))
                || !bool(task, "portReturnPending") && !text(source, "port").equals(text(target, "port")))
            return pending ? PortReturn.NONE : new PortReturn(false, "原部署或端口登记已变化，无法从旧任务交还端口。", false);
        if (pending) return PortReturn.READY;
        // An explicit stop or an interrupted handback may already have released the task lock.
        for (var later : newestTasks()) {
            if (task.get("id").equals(later.get("id"))) return PortReturn.READY;
            String kind = text(later, "kind");
            String state = text(later, "state");
            boolean active = ACTIVE.contains(state);
            if (completedOnlineBackup(later) || (!active && !MUTATIONS.contains(kind))
                    || !(locksInstance(later, text(task,"targetId"))
                    || locksInstance(later, text(task,"instanceId")))) continue;
            String reason = switch (state) {
                case "pending_acceptance" -> " 待验收，请先在任务中心处理该任务。";
                case "reconciliation_required" -> " 状态待确认，请先在任务中心核查该任务的执行状态。";
                default -> active ? " 尚未结束，请稍后刷新。" : " 可能已改变部署或服务状态，不能直接交还端口。";
            };
            return new PortReturn(false, "后续任务「" + label(kind, map(later, "command")) + "」" + text(later, "id")
                    + reason, active);
        }
        return PortReturn.NONE;
    }

    private synchronized Map<String,Object> returnPort(String id, Map<String,Object> input) {
        var task = store.get("tasks", id);
        var target = store.find("instances", text(task, "targetId")).orElse(null);
        var handback = portReturn(task, target);
        if (!handback.allowed()) throw conflict(handback.reason().isBlank() ? "迁移或部署状态已变化，请刷新任务。" : handback.reason());
        if (!bool(input,"writesStopped") || text(target,"name").isBlank()
                || !text(target,"name").equals(text(input,"confirmTargetName")))
            throw bad("请确认 V3 已停写并输入完整目标名称。");
        for (String endpoint : List.of(text(task,"instanceId"), text(task,"targetId")))
            if (adminOperations.contains(endpoint) || activeInstanceTasks(endpoint, store.taskIndex()).stream()
                    .anyMatch(other -> !id.equals(other.get("id"))))
                throw conflict("实例有其他操作正在执行，请稍后重试。");
        var current = new LinkedHashMap<>(task);
        current.putAll(obj("state", "aborting", "status", "执行中", "activityStartedAt", now(), "error", "",
                "portReturnPending", true, "currentStage", "核对 V2、V3 和端口归属"));
        current.remove("endedAt");
        store.put("tasks", id, current);
        try {
            executor.submit(taskAction(() -> finishPortReturn(id, task, target)));
        } catch (RejectedExecutionException busy) {
            store.put("tasks", id, task);
            throw conflict("任务队列已满，请稍后重试。");
        }
        return publicRecord(current);
    }

    private void finishPortReturn(String id, Map<String,Object> task, Map<String,Object> target) {
        var command = map(task, "command");
        String temporary = text(map(command, "config"), "port");
        boolean changing = bool(task,"portReturnPending");
        try {
            var source = store.get("instances", text(task, "instanceId"));
            var sc = secrets(source);
            var tc = secrets(target);
            var services = strings(task.get("sourceRunningServices"));
            boolean restart = services.contains(text(source, "applicationService"));
            String port = text(source,"port");
            Consumer<String> log = line -> appendLog(id, line);
            stage(id, "核对 V2、V3 和端口归属", 10, () -> {
                execution.validateMigrationIdentity(map(task,"instanceSnapshot"), new ExecutionService.Inspection(source, sc));
                execution.validateMigrationIdentity(map(task,"targetInstanceSnapshot"), new ExecutionService.Inspection(target, tc));
                execution.checkPortReturn(source, sc, target, tc, temporary);
                checkReturnDectl(task, target, tc);
            });
            changing = true;
            stage(id, "停止 V3 并交还业务端口", 40, () -> {
                execution.stopFailedMigrationTarget(target, tc, log);
                execution.checkFreeMigrationPort(source, sc, port);
                execution.restoreTemporaryPort(source, target, tc, temporary);
                var dectl = checkReturnDectl(task, target, tc);
                if (dectl != ExecutionService.DectlChange.CURRENT) {
                    execution.undoMigrationDectl(target, tc, dectl);
                    log.accept("已恢复迁移前的 dectl。");
                }
                target.putAll(obj("status","已停止", "automation",pausedAutomation(), "recoveryRequired", true));
                saveMigrationPort(id, target, temporary);
            });
            stage(id, "恢复迁移前的 V2 服务", 75, () -> {
                execution.checkFreeMigrationPort(source, sc, port);
                if (!services.isEmpty()) execution.restoreMigrationSource(source, sc, services, log);
                log.accept(restart ? "已核对 V2 服务。请通过原业务入口验证登录和数据。" : "V2 保持停服，可在实例管理中手动启动。");
            });
            synchronized (this) {
                var latest = store.get("tasks", id);
                if (!"aborting".equals(latest.get("state"))) throw conflict("任务状态已变化。");
                source.putAll(obj("status", restart ? "运行中" : "已停止", "automationCheckedAt", ""));
                if (!services.isEmpty()) source.put("migrationDatabaseStopped", false);
                clearHealthReport(source);
                recordPortReturn(latest, restart);
                store.saveInstancesAndTask(List.of(source,target), latest);
            }
        } catch (Exception error) {
            if (error instanceof ExecutionService.DectlUnconfirmed || uncertainCompletion(error) || hasInterruptCause(error)) {
                markReconciliationRequired(id, error, "port_return_interrupted", "端口交还结果待确认。请核查两端状态。");
                return;
            }
            String detail = safeError(error, command);
            markStageFailed(id, detail);
            updateTask(id, obj("state", changing ? "pending_acceptance" : task.get("state"),
                    "status", changing ? "待验收" : task.get("status"), "portReturnPending", changing,
                    "error", "端口交还未完成。" + detail));
        }
    }

    public Map<String, Object> abortAcceptance(String id, Map<String, Object> input)
            throws Exception {
        if (bool(input, "returnPort")) return returnPort(id, input);
        Map<String, Object> task, target;
        synchronized (this) {
            task = store.get("tasks", id);
            requirePending(task);
            target = store.get("instances", text(task, "targetId"));
            if (!text(target, "name").equals(text(input, "confirmTargetName")))
                throw bad("请输入完整目标实例名称以确认操作。");
            if (componentUpgrade(task)) {
                var rollbackTask = task;
                updateTask(id, obj("state", "aborting", "status", "执行中", "activityStartedAt", now(), "error", ""));
                beginStage(id, UPGRADE_ROLLBACK_STAGE, 95);
                try {
                    executor.submit(taskAction(() -> finishUpgradeRollback(id, rollbackTask, target)));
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
                                "automation",
                                pausedAutomation()));
                task.put("state", "failed");
                task.put("status", "失败");
                task.put("endedAt", now());
                task.put("failureStage", "任务已终止");
                task.put("error", "管理员已停止目标并终止任务，未自动回滚。"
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
                        id, error, "abort_interrupted", "终止任务的远端停服命令未能确认结束，不能直接重试变更。");
                throw conflict("远端命令结束状态待确认；请先完成现场核查，再处理失败恢复。");
            }
            markStageFailed(id, "目标停服未确认。");
            setInstance(target, obj("status", "状态待确认"));
            updateTask(
                    id,
                    obj(
                            "state",
                            "pending_acceptance",
                            "status",
                            "待验收",
                            "error",
                            "目标停服未确认，实例仍锁定。请核对容器状态后重试。"));
            throw conflict("目标停服未确认，实例仍锁定。请核对容器状态后重试。");
        }
    }

    private void finishUpgradeRollback(String id, Map<String, Object> task, Map<String, Object> target) {
        try {
            recoverComponentUpgrade(task, line -> appendLog(id, line));
            updateCurrentStage(id, "已回退到升级前的版本和数据，自动任务保持暂停。", true);
            updateTask(id, obj("state", "failed", "status", "失败", "endedAt", now(), "duration", duration(task),
                    "failureStage", "任务已终止", "error", "已终止升级，恢复原版本和数据。"));
        } catch (Exception failure) {
            String reason = safeError(failure, map(task, "command"));
            markStageFailed(id, reason);
            if (uncertainCompletion(failure)) {
                markReconciliationRequired(id, failure, "abort_interrupted", "回退命令结束状态待确认，请先核查现场。");
                return;
            }
            setInstance(target, obj("status", "状态待确认", "recoveryRequired", true));
            updateTask(id, obj("state", "pending_acceptance", "status", "待验收",
                    "acceptance", checkedAcceptance(task, List.of()), "error", "未完成回退。" + reason));
        }
    }

    /**
     * The administrator verifies OS processes and database sessions on site. The platform only
     * verifies its observable application state; it does not claim to enumerate every remote child.
     */
    // Allow an online check only when the interrupted operation is unambiguously
    // a read of this single deployment. Unknown or mutating stages stay locked.
    private static boolean completedOnlineBackup(Map<String, Object> task) {
        var command = map(task, "command");
        return "backup".equals(text(task, "kind")) && "online".equals(text(command, "consistent"))
                && Set.of("succeeded", "failed").contains(text(task, "state"))
                && !bool(task, "dataChanged") && !bool(task, "deploymentStarted")
                && text(task, "instanceId").equals(text(command, "sourceId"))
                && text(task, "instanceId").equals(text(task, "targetId"))
                && maps(task.get("stages")).stream().noneMatch(stage ->
                        Set.of("暂停应用写入", "恢复备份前应用状态").contains(text(stage, "title"))
                                && !"skipped".equals(text(stage, "status")));
    }

    private boolean interruptedOnlineBackup(Map<String, Object> task) {
        if (!"backup".equals(text(task, "kind")) || bool(task, "dataChanged") || bool(task, "deploymentStarted"))
            return false;
        var command = map(task, "command");
        String id = text(task, "instanceId");
        String scope = text(command, "scope");
        return "online".equals(text(command, "consistent"))
                && SCOPES.contains(scope)
                && backupStage(scope).equals(text(task, "interruptedStage"))
                && !id.isBlank() && id.equals(text(task, "targetId"))
                && id.equals(text(command, "sourceId")) && operationIds(command).equals(Set.of(id))
                && id.equals(text(map(task, "instanceSnapshot"), "id"))
                && maps(task.get("stages")).stream().noneMatch(stage ->
                        Set.of("暂停应用写入", "恢复备份前应用状态").contains(text(stage, "title"))
                                && !"skipped".equals(text(stage, "status")));
    }

    public Map<String, Object> reconcile(String id, Map<String, Object> input) throws Exception {
        Map<String, Object> task;
        Set<String> ids;
        boolean onlineBackup;
        boolean automationCheck;
        boolean registrationOnly;
        synchronized (this) {
            task = store.get("tasks", id);
            automationCheck = "automation".equals(task.get("kind"));
            // Jobs interrupted by an older controller may already be awaiting manual reconciliation.
            registrationOnly = "checking".equals(preparationPhase(task));
            onlineBackup = interruptedOnlineBackup(task);
            if (!"reconciliation_required".equals(text(task, "state")))
                throw conflict("该任务当前不需要现场核查，不能使用此入口解锁。");
            if (!Boolean.TRUE.equals(input.get("remoteProcessesStopped"))) {
                if ("uninstall".equals(task.get("kind")))
                    throw bad("请先确认本次卸载和归档进程均已结束。");
                throw bad("请先在现场核对并终止本任务遗留的远端进程及SQL，再明确确认。");
            }
            String targetId = text(task, "targetId");
            Map<String, Object> target =
                    targetId.isBlank()
                            ? map(task, "targetInstanceSnapshot")
                            : store.find("instances", targetId).orElse(Map.of());
            String targetName = text(target, "name");
            if (targetName.isBlank()) targetName = text(task, "targetName");
            if (targetName.isBlank() || !targetName.equals(text(input, "confirmTargetName")))
                throw bad("请输入完整目标实例名称以确认本次现场核查。");
            ids = operationIds(map(task, "command"));
            for (String key : List.of("instanceId", "targetId"))
                if (!text(task, key).isBlank()) ids.add(text(task, key));
            if (registrationOnly || sourceOnlyRecovery(task)) ids.remove(targetId);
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
                            registrationOnly ? "部署前检查中断，已确认原命令结束，将核对服务器登记。"
                                    : automationCheck ? "已确认原控制请求结束，将读取实际调度状态。"
                                    : "uninstall".equals(task.get("kind")) ? "管理员已确认卸载和归档进程均已结束，将核查原主机上的卸载结果。"
                                    : onlineBackup ? "管理员已确认没有遗留备份进程和 SQL，将核对原实例及运行状态。"
                                    : "管理员已在现场核对遗留进程和 SQL；平台将核查相关应用的停止状态。"));
            store.put("tasks", id, task);
            beginStage(id, RECONCILE_STAGE, 95);
        }
        List<Map<String, Object>> endpoints = new ArrayList<>();
        List<Map<String, Object>> observations = new ArrayList<>();
        Map<String, Object> checking = Map.of();
        String check = "读取实例登记";
        boolean sourceStopAttempted = completesSameHostMigration(task)
                && maps(task.get("stages")).stream().anyMatch(stage ->
                        STOP_SOURCE_MYSQL_STAGE.equals(text(stage, "title")) && !text(stage, "startedAt").isBlank());
        try {
            if (ids.isEmpty() && !registrationOnly) throw OperationDiagnostic.failure("现场核查", check,
                    "任务缺少关联实例。", "请按任务编号核对原实例登记。");
            for (String instanceId : ids) {
                boolean target = instanceId.equals(text(task, "targetId"));
                checking = obj("id", instanceId, "name", text(task, target ? "targetName" : "instanceName"));
                endpoints.add(store.find("instances", instanceId).orElseThrow(() ->
                        OperationDiagnostic.failure("现场核查", "读取实例登记", "找不到原实例登记。",
                                "请核对实例登记和原任务记录，勿用同名实例替代。")));
            }
            if ("uninstall".equals(task.get("kind")) && bool(task, "dataChanged")) {
                String targetId = text(task, "targetId");
                checking = endpoints.stream().filter(endpoint -> targetId.equals(endpoint.get("id"))).findFirst()
                        .orElseThrow(() -> OperationDiagnostic.failure("现场核查", "读取实例登记",
                                "缺少原卸载目标。", "请核对原卸载任务和对应的实例登记。"));
                check = "核对原主机和卸载结果";
                var recovered = reconcileUninstall(task, checking, Boolean.TRUE.equals(input.get("resumeArchive")));
                if (recovered != null) return recovered;
            }
            for (Map<String, Object> endpoint : endpoints) {
                boolean checkDatabaseState = bool(endpoint, "migrationDatabaseStopped")
                        || sourceStopAttempted && text(endpoint, "id").equals(text(task, "instanceId"));
                checking = endpoint;
                check = "读取连接凭据";
                var credentials = secrets(endpoint);
                if (interruptedPortTransfer(task)) {
                    check = "核对端口交还与 V2 恢复结果";
                    observations.add(inspectReturnedPort(task, endpoint, credentials));
                    continue;
                }
                if (borrowedHost(task, text(endpoint, "id"))) {
                    check = "核对同机原实例的部署与状态";
                    String status = inspectBorrowedHost(task, endpoint, credentials);
                    observations.add(obj("instanceId", endpoint.get("id"), "applicationState", status,
                            "checkedAt", now(), "status", "passed", "borrowedHost", true));
                    continue;
                }
                if (beforeTargetClaim(task) && text(endpoint, "id").equals(text(task, "targetId"))) {
                    check = "核对目标主机、容器和安装目录";
                    verifyPendingTarget(task, endpoint);
                    continue;
                }
                if (automationCheck || registrationOnly) {
                    check = automationCheck ? "读取自动任务实际状态" : "核对原实例身份与运行状态";
                    var actual = execution.inspect(endpoint, credentials).instance();
                    String status = text(actual, "status");
                    if (!sameTaskDeployment(endpoint, map(task, "instanceSnapshot"))
                            || !versionMatches(endpoint, actual) || !text(endpoint, "hostIdentity").equals(text(actual, "hostIdentity"))
                            || !text(endpoint, "composeProject").equals(text(actual, "composeProject"))
                            || !Set.of("运行中", "已停止").contains(status))
                        throw conflict("实例身份或运行状态已变化，无法完成核查。");
                    var observation = obj("instanceId", endpoint.get("id"), "applicationState", status,
                            "checkedAt", now(), "status", "passed");
                    if (automationCheck) observation.put("automation", "已停止".equals(status)
                            ? pausedAutomation() : automationFlags(execution.automation(endpoint, credentials)));
                    observations.add(observation);
                    continue;
                }
                if (onlineBackup) {
                    check = "核对在线备份来源和运行状态";
                    var snapshot = map(task, "instanceSnapshot");
                    if (checkDatabaseState || !sameTaskDeployment(endpoint, snapshot))
                        throw OperationDiagnostic.failure("现场核查", check, "备份来源已变化。",
                                "请核对原部署和数据库状态后重试。");
                    String scope = text(map(task, "command"), "scope");
                    var observed = execution.inspectBackupSource(endpoint, credentials, scope);
                    execution.validateBackupIdentity(snapshot, observed, scope);
                    String status = text(observed.instance(), "status");
                    if (!Set.of("运行中", "已停止").contains(status))
                        throw OperationDiagnostic.failure("现场核查", check, "无法确认应用状态。",
                                "请检查应用容器状态，待服务稳定后重新核查。");
                    observations.add(obj("instanceId", endpoint.get("id"), "instanceName", endpoint.get("name"),
                            "host", endpoint.get("host"), "status", "passed", "applicationState", status, "checkedAt", now()));
                    continue;
                }
                check = checkDatabaseState ? "核对迁移源端的应用和 MySQL 状态" : "核对应用停止状态";
                ExecutionService.Inspection inspected = checkDatabaseState
                        ? execution.verifyStoppedMigrationSource(endpoint, credentials)
                        : text(endpoint, "databaseIdentity").isBlank()
                                ? execution.inspect(endpoint, credentials)
                                : execution.inspectRecoveryTarget(endpoint, credentials);
                Map<String, Object> actual = inspected.instance();
                boolean stopped = "已停止".equals(text(actual, "status"));
                if (stopped && !checkDatabaseState && ComposeManager.isManagedEnterprise(actual)) {
                    check = "核对应用和配套服务停止状态";
                    execution.verifyServicesStopped(actual, inspected.credentials());
                }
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
                    throw OperationDiagnostic.failure("现场核查", check,
                            "运行中".equals(actual.get("status")) ? "DataEase 应用仍在运行。" : "无法确认 DataEase 应用已停止。",
                            "请在该服务器检查并停止应用及配套服务，再重新核查。");
            }
            boolean portTransfer = interruptedPortTransfer(task);
            if (portTransfer) {
                var source = store.get("instances", text(task, "instanceId"));
                var target = store.get("instances", text(task, "targetId"));
                var command = map(task, "command");
                var result = observations.stream().filter(row -> row.containsKey("targetPort")).findFirst().orElseThrow();
                if (!ExecutionService.migrationDectlPair(source, target) || observations.size() != 2
                        || !text(source, "id").equals(text(command, "sourceId"))
                        || !text(target, "id").equals(text(command, "newTargetId"))
                        || (text(source, "port").equals(result.get("targetPort")) || bool(result, "dectlPending"))
                                && observations.stream().anyMatch(row -> "运行中".equals(row.get("applicationState"))))
                    throw OperationDiagnostic.failure("现场核查", check, "两端部署、端口或命令归属与原迁移不一致。",
                            "请核对原实例，停止相关服务后重新核查。");
            }
            checking = Map.of();
            check = "保存现场核查结果";
            synchronized (this) {
                task = store.get("tasks", id);
                if (!"reconciling".equals(text(task, "state"))) throw conflict("核查状态已变化，未解除实例锁。");
                String automationResult = automationCheck && observations.stream()
                        .anyMatch(row -> map(row, "automation").containsValue(true))
                        ? "仍有自动任务获准运行，请在实例详情的「管理自动任务」中核对或暂停。"
                        : "当前没有获准运行的自动任务。请核对中断期间的执行记录。";
                updateCurrentStage(id, portTransfer ? "已核对 V2、V3 端口及实际运行状态。"
                        : beforeTargetClaim(task) ? "已核对目标服务器，未发现本次部署。"
                        : registrationOnly ? "中断时尚未开始部署，无需停止应用。"
                        : automationCheck ? automationResult : onlineBackup ? "已核对在线备份来源和实际运行状态，未更改服务或自动任务。"
                        : "已核对目标应用的停止状态。", true);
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
                task.put("error", automationCheck ? automationResult : onlineBackup ? "在线备份中断，核查已通过并解锁。请查看备份列表，按需重新备份。"
                        : "现场核查完成，目标应用已停止，实例锁已解除。"
                        + (endpoints.stream().anyMatch(endpoint -> !text(endpoint, "stagedMysqlContainer").isBlank())
                                ? "新部署未完成，已保留安装目录和内置数据库。"
                                : !text(task, "targetBackupId").isBlank() && bool(task, "dataChanged")
                                ? "可从本任务的目标保护备份还原。"
                                : "需要继续操作时，请重新提交任务。"));
                task.put("duration", duration(task));
                var checkedInstances = new ArrayList<Map<String, Object>>();
                for (var observation : observations) {
                    var instance = store.get("instances", text(observation, "instanceId"));
                    if (portTransfer && observation.containsKey("targetPort")) {
                        recordMigrationPort(task, instance, text(observation, "targetPort"));
                        task.put("portReturnPending", true);
                        var restored = observations.stream().filter(row -> bool(row, "sourceRestored")).findFirst();
                        if (portRestored(task) && restored.isPresent() && !bool(observation, "dectlPending"))
                            recordPortReturn(task, "运行中".equals(restored.get().get("applicationState")));
                        else task.put("error", (portRestored(task) ? "V3 已退回临时端口。" : "V3 仍配置为使用原业务端口。")
                                + "请在任务详情确认交还端口，恢复原 V2。");
                    }
                    if (bool(observation, "sourceRestored")) {
                        instance.put("automationCheckedAt", "");
                        instance.put("migrationDatabaseStopped", observation.get("migrationDatabaseStopped"));
                    }
                    if (bool(observation, "borrowedHost") || bool(observation, "sourceRestored")) {
                        instance.put("status", observation.get("applicationState"));
                        checkedInstances.add(instance);
                        continue;
                    }
                    instance.putAll(obj("status", observation.get("applicationState"), "automationCheckedAt", ""));
                    if (automationCheck) instance.putAll(obj("automation", observation.get("automation"), "automationCheckedAt", now()));
                    else if (!onlineBackup && !registrationOnly) instance.put("automation", pausedAutomation());
                    if (observation.containsKey("migrationDatabaseStopped"))
                        instance.put("migrationDatabaseStopped", observation.get("migrationDatabaseStopped"));
                    checkedInstances.add(instance);
                }
                if (beforeTargetClaim(task)) {
                    task.putAll(obj("deploymentStarted", false, "targetUnchanged", true, "preparationPhase", "unclaimed",
                            "error", sameHostMigration(map(task, "command"))
                                    ? "未创建 V3，已解除锁定。可在实例管理启动原 V2 或重新迁移。"
                                    : "未创建目标部署，已恢复原登记。可重新发起操作。"));
                    if (!restorePendingRegistration(task, checkedInstances))
                        throw conflict("目标登记与中断任务不匹配，请核对实例。");
                } else if (registrationOnly) {
                    task.put("targetUnchanged", true);
                    task.put("error", "中断时尚未开始部署，已恢复原登记。请重新发起操作。");
                    if (!restorePendingRegistration(task, checkedInstances))
                        throw conflict("临时登记与原任务不匹配，未解锁。请核对目标实例。");
                } else if (sourceOnlyRecovery(task)) {
                    task.put("error", "已核对 V2 停止状态并解锁。尚未创建 V3，可重新发起迁移。");
                    if (!store.discardPendingTarget(task, checkedInstances))
                        throw conflict("V3 临时登记与任务不匹配，请核对服务器和安装目录。");
                } else store.saveInstancesAndTask(checkedInstances, task);
                return publicRecord(task);
            }
        } catch (Exception error) {
            boolean interrupted = Thread.interrupted() || hasInterruptCause(error);
            try {
                var diagnostic = reconciliationDiagnostic(error, checking, check);
                String reference = UUID.randomUUID().toString();
                if (!platformLogs.publishFailure("现场核查", id + " · " + diagnostic.retainedMessage(), reference, error))
                    reference = "";
                String reason = diagnostic.reason();
                synchronized (this) {
                    task = store.get("tasks", id);
                    var reconciliation = new LinkedHashMap<>(map(task, "reconciliation"));
                    if (!checking.isEmpty() && observations.stream().noneMatch(row -> "blocked".equals(row.get("status"))))
                        observations.add(obj("instanceId", checking.get("id"), "instanceName", checking.get("name"),
                                "status", "blocked", "checkedAt", now()));
                    reconciliation.put("status", "blocked");
                    reconciliation.put("applicationChecks", observations);
                    reconciliation.put("lastCheckedAt", now());
                    reconciliation.put("diagnostic", diagnostic.view(reference));
                    task.put("reconciliation", reconciliation);
                    task.put("state", "reconciliation_required");
                    task.put("status", "状态待确认");
                    task.put("error", reason);
                    markStageFailed(task, diagnostic.check() + " · " + reason + " " + diagnostic.advice()
                            + (reference.isEmpty() ? "" : " 诊断编号 " + reference));
                    store.put("tasks", id, task);
                }
                throw new OperationsApiException(HttpStatus.CONFLICT, reason, diagnostic, reference);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private static OperationDiagnostic reconciliationDiagnostic(Exception error, Map<String,Object> endpoint, String check) {
        var detail = error instanceof ComposeManager.InstallationFilesUnavailable missing
                ? missing.diagnostic() : OperationDiagnostic.find(error);
        // Exception messages can contain raw command output, database URLs and
        // credentials. Only carry a classified reason into task and platform logs.
        if (detail == null || !detail.retainDetails()) {
            String message = Objects.toString(error.getMessage(), "");
            if (check.equals("读取连接凭据") || message.contains("连接凭据") || message.startsWith("Cannot decrypt saved connection"))
                detail = new OperationDiagnostic("读取连接凭据", "无法读取已保存的连接凭据。",
                        "请核对运维中心的数据卷和原凭据文件。", "");
            else if (message.contains("身份") || message.contains("标识") || message.contains("部署已变化"))
                detail = new OperationDiagnostic("现场核查", "服务器或数据库身份与登记不符。",
                        "请核对原服务器、安装目录和 MySQL 实例，确认连接指向原部署。", "", true, check);
            else if (message.contains("MySQL"))
                detail = new OperationDiagnostic("现场核查", "未能确认部署与 MySQL 的状态。",
                        "请核对 Compose 项目及 MySQL 服务的运行状态和连接配置。", "", true, check);
            else
                detail = new OperationDiagnostic(check, "未能完成“" + check + "”。",
                        "请在平台日志中按诊断编号查看异常类型和调用堆栈。", "");
        }
        String name = text(endpoint, "name");
        String host = text(endpoint, "host");
        if (name.isBlank()) name = host;
        else if (!host.isBlank() && !name.contains(host)) name += " · " + host;
        String step = "现场核查".equals(detail.step()) ? check : detail.step();
        String reason = (name.isBlank() ? "" : "「" + name + "」") + detail.reason();
        if (!reason.endsWith("。") && !reason.endsWith("！")) reason += "。";
        return new OperationDiagnostic("现场核查", reason + "实例锁保留。", detail.advice(), detail.code(), true,
                detail.check().isBlank() || step.equals(detail.check()) ? step : step + " · " + detail.check());
    }

    private synchronized void markReconciliationRequired(
            String id, Exception failure, String reason, String context) {
        boolean interrupted = Thread.interrupted() || hasInterruptCause(failure);
        try {
            Map<String, Object> task = store.get("tasks", id);
            boolean retrying = "reconciling".equals(text(task, "state"));
            task.put("state", "reconciliation_required");
            task.put("status", "状态待确认");
            task.put("interruptedAt", now());
            task.remove("endedAt");
            if (text(task, "interruptedStage").isBlank()
                    || (!retrying && !RECONCILE_STAGE.equals(text(task, "currentStage"))))
                task.put("interruptedStage", text(task, "currentStage"));
            if (text(task, "failureStage").isBlank()) task.put("failureStage", text(task, "currentStage"));
            task.put("uncertaintyReason", reason);
            if (failure != null) {
                var diagnostic = OperationDiagnostic.find(failure);
                if (diagnostic != null && diagnostic.retainDetails())
                    task.put("failureDiagnostic", diagnostic.view(""));
                task.put("failureReason", safeError(failure, map(task, "command")));
            }
            if ("service_restart".equals(reason)) {
                String stage = text(task, "interruptedStage");
                if (componentUpgrade(task) && (automaticRollbackStage(task).equals(stage) || UPGRADE_ROLLBACK_STAGE.equals(stage)))
                    task.putIfAbsent("upgradeRollbackError", "运维中心在回退时重启，尚未确认旧版本和数据已恢复。");
                if (text(task, "failureReason").isBlank())
                    task.put("failureReason", stage.isBlank() ? "运维中心重启，任务中断。" : "运维中心重启，「" + stage + "」中断。");
            }
            String rollback = text(task, "upgradeRollbackError");
            String detail = !rollback.isBlank() ? rollback + " "
                    : failure == null ? "" : text(task, "failureReason") + " ";
            String message = detail + context;
            String next;
            if ("uninstall".equals(task.get("kind"))) {
                // A local archive failure also holds the task lock. It does not imply
                // a network timeout or require stopping other applications or SQL.
                message = detail.isBlank() ? "卸载中断，尚未确认归档结果。" : detail.strip();
                next = "请确认卸载和归档进程均已结束，再点击「核查执行状态」。";
            } else if (portRestored(task)) {
                next = "V3 已退回临时端口。确认原命令已结束后，点击「核查执行状态」。无需再次停止已恢复的 V2。";
            } else if ("checking".equals(preparationPhase(task))) {
                next = "尚未部署。确认原命令已结束后，请点击「核查执行状态」。";
            } else if (beforeTargetClaim(task)) {
                next = "确认部署进程已结束后，点击「核查执行状态」核对主机、容器和安装目录。";
            } else if (sourceOnlyRecovery(task)) {
                next = "V3 尚未部署。仅需核对 V2 应用已停止，保留 MySQL 运行。";
            } else if (borrowedHost(task, text(map(task, "command"), "installHostId"))) {
                next = "只需核对新实例已停止。原实例无需停服。";
            } else if ("automation".equals(task.get("kind"))) {
                message = "自动任务授权结果待核实，任务可能仍在运行。";
                next = "确认原控制请求已结束，再点击「核查执行状态」。无需停服。";
            } else if (interruptedOnlineBackup(task)) {
                next = "请确认没有遗留的备份进程或 SQL，再核查解锁。无需停服。";
            } else {
                next = "实例仍锁定。请在现场核对并终止遗留进程及 SQL，再通过核查入口确认相关应用已停止。";
            }
            task.put("error", message + " " + next);
            Map<String, Object> acceptance = new LinkedHashMap<>(map(task, "acceptance"));
            if (!acceptance.isEmpty()) {
                acceptance.put("automatedPassed", false);
                task.put("acceptance", acceptance);
            }
            finishStage(task, "unknown", message);
            Set<String> ids = operationIds(map(task, "command"));
            for (String key : List.of("instanceId", "targetId"))
                if (!text(task, key).isBlank()) ids.add(text(task, key));
            if (sourceOnlyRecovery(task)) ids.remove(text(task, "targetId"));
            // The original instance lends its connection, not its application. Keep its task lock.
            String peer = text(map(task, "command"), "installHostId");
            if (borrowedHost(task, peer)) ids.remove(peer);
            var affected = new ArrayList<Map<String, Object>>();
            for (String instanceId : ids)
                store.find("instances", instanceId).ifPresent(instance -> {
                    clearHealthReport(instance);
                    if ("automation".equals(task.get("kind"))) instance.remove("automationCheckedAt");
                    instance.putAll(obj("status", "状态待确认",
                            "recoveryRequired", bool(instance, "recoveryRequired")
                                    || instanceId.equals(text(task, "targetId")) && bool(task, "dataChanged")));
                    affected.add(instance);
                });
            store.saveInstancesAndTask(affected, task);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    // The checkpoint advances before the first possible host mutation, independently
    // of progress text. Old tasks only qualify at a known pre-deployment stage.
    private static String preparationPhase(Map<String, Object> task) {
        var command = map(task, "command");
        if (bool(task, "dataChanged") || bool(task, "deploymentStarted") || !text(command, "targetId").isBlank()
                || text(command, "newTargetId").isBlank() || !text(command, "newTargetId").equals(text(task, "targetId")))
            return "";
        String phase = text(task, "preparationPhase");
        if (!phase.isBlank()) return phase;
        String stage = text(task, "interruptedStage");
        if (stage.isBlank()) stage = text(task, "currentStage");
        if (sameHostMigration(command)) {
            if ("复核同机部署与源端身份".equals(stage)) return "checking";
            if (Set.of("停止 V2 应用与配套服务", "创建并校验源端保护备份").contains(stage)) return "source";
        }
        if ("install".equals(task.get("kind")) && "复核已登记服务器".equals(stage)
                || "restore".equals(task.get("kind")) && RESTORE_TARGET_RECHECK.equals(stage)) return "checking";
        return "";
    }

    private static boolean borrowedHost(Map<String,Object> task, String id) {
        return "install".equals(task.get("kind")) && !id.isBlank() && !id.equals(text(task, "targetId"))
                && id.equals(text(map(task, "command"), "installHostId"));
    }

    private String inspectBorrowedHost(Map<String,Object> task, Map<String,Object> peer,
            Map<String,String> credentials) throws Exception {
        var command = map(task, "command");
        var binding = map(command, "peerBinding");
        if (binding.isEmpty()) binding = map(task, "targetInstanceSnapshot");
        if (number(peer, "revision") != number(command, "instanceRevision")
                || !text(peer, "path").equals(text(binding, "peerDirectory"))
                || !text(peer, "composeProject").equals(text(binding, "peerProject"))
                || !text(peer, "hostIdentity").equals(text(binding, "hostIdentity"))
                || binding.containsKey("peerDeployment") && !text(peer, "deploymentId").equals(text(binding, "peerDeployment")))
            throw OperationDiagnostic.failure("现场核查", "核对原实例登记", "同机原实例的登记已变化。",
                    "请核对原连接、Compose 项目和安装目录，无需停止原实例。");
        var actual = execution.inspect(peer, credentials).instance();
        for (String field : List.of("hostIdentity","composeProject","version","path","port","databaseIdentity")) {
            if (text(peer, field).isBlank() || !text(peer, field).equals(text(actual, field)))
                throw OperationDiagnostic.failure("现场核查", "核对原实例部署", "原实例的实际部署与登记不符。",
                        "请核对原实例的版本、安装目录、端口和数据库。");
        }
        String status = text(actual, "status");
        if (!Set.of("运行中", "已停止").contains(status))
            throw OperationDiagnostic.failure("现场核查", "核对原实例状态", "未能确认原实例运行状态。",
                    "请检查原实例的应用与容器状态，再重新核查。");
        return status;
    }

    private static boolean beforeTargetClaim(Map<String, Object> task) {
        var command = map(task, "command");
        if (bool(task, "dataChanged") || !text(command, "targetId").isBlank()
                || text(command, "newTargetId").isBlank() || !text(command, "newTargetId").equals(text(task, "targetId"))
                || !(sameHostMigration(command) || Set.of("install", "restore").contains(text(task, "kind"))))
            return false;
        String phase = text(task, "preparationPhase");
        if ("preparing".equals(phase)) return !bool(task, "deploymentStarted");
        if (!"deploying".equals(phase)) return false;
        // Older rebuilds set deploymentStarted before even opening the package.
        String stage = text(task, "interruptedStage");
        if (stage.isBlank()) stage = text(task, "currentStage");
        return sameHostMigration(command) && !bool(task, "deploymentStarted") && "在同一主机准备独立 V3".equals(stage)
                || (!bool(task, "deploymentStarted") || "restore".equals(task.get("kind")))
                && Set.of("读取离线包入库记录", "准备 Docker 与 Compose", "分发并核验离线包",
                        "准备原厂安装脚本和配置", "准备并核验离线镜像").contains(stage);
    }

    private void beginTargetPreparation(String id, Map<String, Object> target,
            Map<String, String> credentials) throws Exception {
        String volume = execution.preparationVolume(target, credentials);
        updateTask(id, obj("preparationPhase", "preparing", "preparationVolume", volume));
    }

    private void verifyPendingTarget(Map<String,Object> task, Map<String,Object> pending) throws Exception {
        var snapshot = map(task, "targetInstanceSnapshot");
        if (text(snapshot, "path").isBlank() || !text(task, "targetId").equals(text(snapshot, "id"))
                || pending.containsKey("stagedMysqlContainer") || pending.containsKey("connectionProfile")
                || !"状态待确认".equals(text(pending, "status")))
            throw conflict("目标登记已变化，不能按未部署处理。");
        for (String field : List.of("id", "path", "host", "hostIdentity", "machineIdentity", "deploymentId",
                "composeProject", "connection", "databaseIdentity", "arch"))
            if (!text(snapshot, field).equals(text(pending, field))) throw conflict("目标部署身份已变化，请核对原服务器。");
        var credentials = secrets(pending);
        verifyRegisteredHost(pending, credentials);
        String volume = text(task, "preparationVolume");
        if (!volume.isBlank()) {
            String current = execution.preparationVolume(pending, credentials);
            if (!current.equals(volume) && !current.startsWith(volume + ":"))
                throw OperationDiagnostic.failure("现场核查", "核对安装目录挂载", "目标安装目录或挂载盘已变化。",
                        "请恢复原目录和挂载，再重新核查。");
        }
        execution.verifyUnclaimedTarget(pending, credentials,
                store.get("packages", required(map(task, "command"), "packageId")));
    }

    private static boolean sourceOnlyRecovery(Map<String, Object> task) {
        return sameHostMigration(map(task, "command")) && "source".equals(preparationPhase(task))
                && !text(task, "instanceId").isBlank() && !text(task, "instanceId").equals(text(task, "targetId"));
    }

    private static boolean readOnlyStage(Map<String, Object> task) {
        if (bool(task, "dataChanged") || bool(task, "deploymentStarted")) return false;
        if ("checking".equals(preparationPhase(task))) return true;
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
            case "uninstall" -> UNINSTALL_RECHECK.equals(stage);
            case "automation" -> !text(task, "automationPausedAt").isBlank()
                    || ((AUTOMATION_RECHECK.equals(stage) || AUTOMATION_PAUSE.equals(stage)) && !bool(task, "automationChangeStarted"));
            default -> false;
        };
    }

    private static boolean pluginNotSubmitted(Map<String, Object> task) {
        return "plugin".equals(text(task, "kind")) && "failed".equals(text(task, "state"))
                && !bool(task, "dataChanged") && !bool(task, "deploymentStarted") && !bool(task, "targetServiceRecovered")
                && (map(task, "reconciliation").isEmpty() && text(task, "serviceRecoveryError").isBlank()
                        || "resolved".equals(text(map(task, "reconciliation"), "status")))
                && Set.of(PLUGIN_GUARD_START, PLUGIN_SUBMIT, "停服并建立插件安装保护备份").contains(text(task, "failureStage"));
    }

    private static boolean pluginRuntimeVerified(Map<String, Object> instance, List<Map<String, Object>> checks) {
        if (!"运行中".equals(instance.get("status")) || !passed(checks)) return false;
        var required = new HashSet<>(List.of("application", "version", "database", "database-automation",
                "scheduler-standby", "plugins"));
        if (ComposeManager.isManagedEnterprise(instance)) required.add("enterprise-services");
        for (var row : checks) if ("passed".equals(row.get("status"))) required.remove(row.get("code"));
        return required.isEmpty();
    }

    private synchronized void confirmPluginRuntime(Map<String,Object> previous, Map<String,Object> instance,
            Map<String,Object> changes, String checkId) {
        var current = store.get("instances", text(instance, "id"));
        var task = store.get("tasks", text(previous, "id"));
        if (!pluginNotSubmitted(task) || recoveryRequired(current)
                || !text(task, "id").equals(text(latestAcceptanceChange(current, newestTasks()), "id")))
            throw conflict("实例状态已变化，请重新核验。");
        current.putAll(changes);
        current.putAll(obj("automation", pausedAutomation(), "automationCheckedAt", now()));
        task.putAll(obj("targetServiceRecovered", true, "runtimeCheckTaskId", checkId));
        store.saveInstanceAndTask(current, task);
    }

    private static boolean unchangedFailedTarget(Map<String, Object> task) {
        if (!"failed".equals(text(task, "state")) || bool(task, "dataChanged") || bool(task, "deploymentStarted"))
            return false;
        if ("plugin".equals(task.get("kind")) && bool(task, "targetServiceRecovered")
                && !text(task, "runtimeCheckTaskId").isBlank()) return true;
        return map(task, "reconciliation").isEmpty() && text(task, "serviceRecoveryError").isBlank()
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

    public synchronized Map<String, Object> retryVerification(String id) {
        Map<String, Object> task = store.get("tasks", id);
        requirePending(task);
        Map<String, Object> target = store.get("instances", text(task, "targetId"));
        if (bool(task, "portReturnPending")) throw conflict("端口交还未完成，请先处理交还任务。");
        if (!ACCEPTANCE_KINDS.contains(text(task, "kind")) || !"待验收".equals(text(target, "status"))
                || !currentDeployment(target, task))
            throw conflict("目标部署已变化，请先核对实例状态。");
        if (legacyBindings(target))
            throw conflict("该任务使用旧版端口配置。请终止任务并核对网络后重新执行。");
        var pendingTask = new LinkedHashMap<>(task);
        var acceptance = obj("automation", pausedAutomation(), "automatedPassed", false, "checks", List.of());
        var stages = new ArrayList<Map<String, Object>>();
        for (var stage : maps(task.get("stages")))
            if (!"pending".equals(text(stage, "status"))) stages.add(new LinkedHashMap<>(stage));
        var acceptanceTitles = acceptanceStageTitles(task);
        for (String title : acceptanceTitles)
            if (stages.stream().noneMatch(stage -> title.equals(text(stage, "title"))))
                stages.add(obj("title", title, "status", "pending"));
        task.put("stages", stages);
        task.putAll(obj("state", "checking_acceptance", "status", "执行中", "error", "", "currentStage", "",
                "currentCheck", "", "progress", 0, "acceptance", acceptance));
        store.put("tasks", id, task);
        try {
            executor.submit(taskAction(() -> executeAcceptance(id, target, null)));
        } catch (RejectedExecutionException busy) {
            store.put("tasks", id, pendingTask);
            throw conflict("任务队列已满，请稍后重试。");
        }
        return publicRecord(task);
    }

    private void executeAcceptance(String id, Map<String, Object> target, ExecutionService.Inspection justRegistered) {
        Map<String, Object> task = store.get("tasks", id);
        boolean initial = justRegistered != null;
        ExecutionService.DectlChange dectlChange = null;
        try {
            var latest = runAcceptanceChecks(id, target, task, RUNTIME_CHECK_STAGE, initial ? 95 : 10, justRegistered);
            updateTask(id, obj("acceptance", checkedAcceptance(task, latest), "liveChecks", List.of()));
            if (latest.isEmpty()) throw conflict("未收到运行核验结果。");
            if (!passed(latest)) throw conflict(firstBlocked(latest));
            if (switchDectlAfterMigration(task)) {
                var source = store.get("instances", text(task, "instanceId"));
                if (completesSameHostMigration(task)) {
                    if (bool(task, "reuseSameHostTarget") && !ExecutionService.migrationDectlPair(source, target))
                        throw conflict("迁入的 V3 已无法与原 V2 对应，未停止源数据库。请核对源端和目标端的部署信息。");
                    stage(id, STOP_SOURCE_MYSQL_STAGE, 98, "V2 应用和内置 MySQL 均已停止，原数据保留。", () -> {
                        execution.stopMigrationSourceDatabase(source, secrets(source));
                        setInstance(source, obj("status", "已停止", "migrationDatabaseStopped", true,
                                "automation", pausedAutomation()));
                    });
                }
                // Last host mutation. Commit its result together with the accepted deployment.
                beginStage(id, SWITCH_DECTL_STAGE, 99);
                var targetSecrets = secrets(target);
                if (bool(map(task, "command"), "takeOverPort")) {
                    String before = execution.inspectReturnDectl(target, targetSecrets);
                    if (!Set.of("source", "missing").contains(before))
                        throw conflict("全局 dectl 已指向 V3，请先核对原命令归属。");
                    updateTask(id, obj("dectlBeforeSwitch", before));
                }
                dectlChange = execution.switchMigrationDectl(source, target, targetSecrets);
            }
            synchronized (this) {
                task = store.get("tasks", id);
                if (dectlChange != null)
                    finishStage(task, "passed", "已核对全局 dectl 指向本次迁移的 V3。");
                var acceptance = new LinkedHashMap<>(map(task, "acceptance"));
                acceptance.put("completedAt", now());
                task.put("acceptance", acceptance);
                task.put("state", "succeeded");
                task.put("status", "成功");
                task.put("endedAt", now());
                task.putIfAbsent("executionEndedAt", task.get("endedAt"));
                task.put("duration", duration(task));
                task.put("progress", 100);
                var instance = store.get("instances", text(target, "id"));
                clearLegacyBindings(instance);
                instance.putAll(obj("status", "运行中",
                                "automation", pausedAutomation()));
                clearHealthReport(instance);
                store.saveInstanceAndTask(instance, task);
                return;
            }
        } catch (Exception error) {
            // Return initial runtime failures to the component rollback path.
            if (initial && componentUpgrade(task)
                    && RUNTIME_CHECK_STAGE.equals(text(store.get("tasks", id), "currentStage")))
                throw new IllegalStateException("升级后的运行核验未通过。" + safeError(error, map(task, "command")), error);
            if (dectlChange != null && dectlChange != ExecutionService.DectlChange.CURRENT) {
                try {
                    execution.undoMigrationDectl(target, secrets(target), dectlChange);
                } catch (Exception restoreFailure) {
                    markReconciliationRequired(id, restoreFailure, "dectl_restore_interrupted",
                            "核验结果未能保存，恢复原 dectl 指向未确认。请核对主机上的 dectl 后再处理。");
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
                        case CREATED -> "核验结果保存失败，已撤销本次新建的全局 dectl。";
                        case REPLACED -> "核验结果保存失败，已将全局 dectl 恢复至原 V2。";
                        case CURRENT -> "核验结果保存失败。全局 dectl 原本已指向 V3，保持不变。";
                    };
            markStageFailed(id, failureDetail);
            updateTask(id, obj("currentCheck", ""));
            boolean sourceStopFailed = STOP_SOURCE_MYSQL_STAGE.equals(failedStage);
            if (sourceStopFailed && uncertainCompletion(error)) {
                markReconciliationRequired(id, error, "source_stop_interrupted",
                        "无法确认原 V2 内置 MySQL 是否已停止，源端和目标端都需要现场核查。");
                return;
            }
            if (initial && bool(task, "sameHostMigration") && bool(map(task, "command"), "takeOverPort"))
                throw new IllegalStateException("V3 接管后核验失败。" + failureDetail, error);
            String recovery = failureDetail;
            synchronized (this) {
                Map<String, Object> current = store.get("tasks", id);
                if (sourceStopFailed) recovery = "未能确认原 V2 内置 MySQL 已停止。" + failureDetail;
                if (dectlFailed && completesSameHostMigration(task)) recovery = "原 V2 已停止。" + failureDetail;
                Map<String, Object> currentAcceptance =
                        new LinkedHashMap<>(map(current, "acceptance"));
                currentAcceptance.put("automatedPassed", false);
                current.put("acceptance", currentAcceptance);
                current.putAll(obj("state", "pending_acceptance", "status", "待验收", "error", recovery));
                current.putIfAbsent("executionEndedAt", now());
                current.putAll(obj("duration", duration(current), "liveChecks", List.of()));
                var instance = store.get("instances", text(target, "id"));
                instance.put("status", "待验收");
                store.saveInstanceAndTask(instance, current);
            }
        }
    }

    public Map<String, Object> addPackage(InputStream input, String kind, String filename)
            throws Exception {
        return addPackage(input, kind, filename, new char[0]);
    }

    public Map<String, Object> addPackage(InputStream input, String kind, String filename, char[] password)
            throws Exception {
        if (!Set.of("package", "plugin", "backup").contains(kind)) throw bad("上传类型无效。");
        Map<String,Object> staged;
        try { staged = media.stageUpload(input,kind,filename); }
        catch (Exception error) { throw mediaFailure(error); }
        return admit(staged, password, false, null, MediaProgress.NONE);
    }

    public Path downloadTarget(String reservedId) throws IOException {
        return media.downloadTarget(reservedId);
    }

    public Map<String, Object> addDownloadedPackage(String kind, String filename, String reservedId,
            String sha256, PluginMarketplace.Selection selection, MediaProgress progress) throws Exception {
        if (!Set.of("package", "plugin").contains(kind)) throw bad("下载介质类型无效。");
        var existing = store.find(kind.equals("plugin") ? "plugins" : "packages", reservedId);
        if (existing.isPresent()) {
            if (!sha256.equals(text(existing.get(), "sha256"))) throw conflict("下载入库身份不一致。");
            var verified = media.verify(existing.get());
            if (selection != null) selection.check(verified);
            return publicRecord(media.packageDisplay(verified));
        }
        return admit(media.stagedDownload(reservedId, kind, filename, sha256), new char[0], true, selection, progress);
    }

    public synchronized void discardDownloadedPackage(String kind, String reservedId) throws IOException {
        if (!Set.of("package", "plugin").contains(kind)) throw bad("下载介质类型无效。");
        if (store.find(kind.equals("plugin") ? "plugins" : "packages", reservedId).isEmpty())
            media.discardDownloadReservation(reservedId);
    }

    private final ConcurrentMap<String,CompletableFuture<Void>> inspecting = new ConcurrentHashMap<>();

    private Map<String,Object> admit(Map<String,Object> uploaded, char[] password, boolean download,
            PluginMarketplace.Selection selection, MediaProgress progress) throws Exception {
        String kind=text(uploaded,"kind"), digest=text(uploaded,"sha256");
        var ticket=new CompletableFuture<Void>();
        try {
            // Serialize only identical uploads. Never hold the service lock while hashing or unpacking.
            CompletableFuture<Void> prior;
            while ((prior = inspecting.putIfAbsent(digest, ticket)) != null) {
                progress.update("等待相同文件完成校验", 0, 0, "");
                prior.get();
            }
            String collection = kind.equals("plugin") ? "plugins" : kind.equals("backup") ? "backups" : "packages";
            var previous = store.list(collection).stream()
                    .filter(item -> digest.equals(text(item, "sha256"))
                            || kind.equals("backup") && digest.equals(text(item, "importSha256")))
                    .findFirst().orElse(null);
            if (previous != null && !kind.equals("backup") && media.reusable(previous)) {
                if (selection != null) selection.check(previous);
                synchronized (this) {
                    if (!previous.equals(store.find(collection, text(previous,"id")).orElse(null)))
                        throw conflict("软件包已变化，请重新上传。");
                    return publicRecord(media.packageDisplay(previous));
                }
            }
            var record = new LinkedHashMap<>(media.inspectStaged(uploaded, progress));
            if (kind.equals("package")) record.put("importMethod", download ? "download" : "upload");
            if (previous != null && "operator".equals(previous.get("manifestSource")))
                record.putAll(media.attachManifest(record, map(previous, "manifest")));
            if (previous != null && previous.containsKey("upgradeCompatibility")
                    && !bool(record, "builtinUpgradeCompatibility"))
                record.putAll(media.declareUpgradeCompatibility(record, previous.get("minimumUpgradeSource")));
            if (selection != null) {
                selection.check(record);
                if (!selection.version().isBlank()) record.put("marketVersion", selection.version());
            }
            if (kind.equals("backup")) record = new LinkedHashMap<>(execution.importBackup(record, password));
            boolean keepBackup = kind.equals("backup") && previous != null && media.reusable(previous);
            progress.update("登记软件包",0,0,"");
            synchronized (this) {
                if (previous != null) {
                    String id = text(previous, "id");
                    var current = store.find(collection, id).orElseThrow(() -> conflict("入库记录已变化，请重新上传。"));
                    if (keepBackup && previous.equals(current)) {
                        return publicRecord(current);
                    }
                    // A failed file-state check may have marked the old record pending verification.
                    if (!previous.equals(current) && !("待校验".equals(current.get("status"))
                            && digest.equals(text(current, "sha256"))
                            && number(current, "revision") == number(previous, "revision") + 1))
                        throw conflict("入库记录已变化，请重新上传。");
                    if (mediaReaders.containsKey(id) || packageChecks.containsKey(id)
                            || store.taskIndex().stream().anyMatch(t -> ACTIVE.contains(text(t, "state"))
                            && (List.of("backupId", "packageId", "vendorRollbackPackageId", "targetBackupId").stream()
                                    .anyMatch(key -> id.equals(text(t, key)) || id.equals(text(map(t,"command"), key))))))
                        throw conflict("文件正在使用，请等待任务结束后重新上传。");
                    return publicRecord(media.packageDisplay(media.repair(collection, current, record)));
                }
                String id = text(record, "id").isBlank() ? id(kind) : text(record, "id");
                record.put("id", id);
                record.put("createdAt", now());
                return publicRecord(media.packageDisplay(store.put(collection, id, record)));
            }
        } catch (Exception error) {
            throw mediaFailure(error);
        } finally {
            if (!download) media.finishUpload(text(uploaded, "id"));
            inspecting.remove(digest,ticket);
            ticket.complete(null);
        }
    }

    public Map<String, Object> verifyPackage(String id) throws Exception {
        // Startup can already be verifying a legacy package when its upgrade wizard opens.
        // Share only the in-flight read and revision update. A later check must read the files again.
        FutureTask<Map<String,Object>> check;
        synchronized (this) {
            check = packageChecks.computeIfAbsent(id, key -> new FutureTask<>(() -> verifyAndSavePackage(key)));
        }
        try {
            check.run();
            return check.get();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Exception cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw failure;
        } finally {
            if (check.isDone()) packageChecks.remove(id, check);
        }
    }

    private Map<String, Object> verifyAndSavePackage(String id) throws Exception {
        String collection = store.find("packages", id).isPresent() ? "packages" : "plugins";
        Map<String, Object> record = store.get(collection, id);
        Map<String, Object> verified;
        try {
            verified = media.verify(record);
        } catch (Exception error) {
            throw mediaFailure(error);
        }
        synchronized (store) {
            Map<String, Object> current = store.get(collection, id);
            if (number(current, "revision") != number(record, "revision"))
                throw conflict("介质清单已变化，请重新校验。");
            verified.put("revision", number(current, "revision") + 1);
            return publicRecord(media.packageDisplay(store.put(collection, id, verified)));
        }
    }

    public Map<String, Object> attachManifest(String id, Map<String, Object> manifest)
            throws Exception {
        try (var ignored = readMedia(id)) {
            return updateManifest(id, manifest);
        }
    }

    private Map<String, Object> updateManifest(String id, Map<String, Object> manifest) throws Exception {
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

    private static void markInputs(Map<String,String> refs, Map<String,Object> command, String reason) {
        for (String field : List.of("packageId", "vendorRollbackPackageId", "rollbackPackageId")) {
            String id = text(command,field);
            if (!id.isBlank()) refs.putIfAbsent(id,reason);
        }
    }

    // Newest first. Removing or re-registering a host is not evidence of a recovery.
    private static Set<String> pendingProtection(List<Map<String, Object>> tasks) {
        record Deployment(String instance, String deployment, String legacyDatabase) {}
        Set<Deployment> restored = new HashSet<>();
        Set<String> protectedTasks = new HashSet<>();
        for (var task : tasks) {
            if (!bool(task, "dataChanged") || !Set.of("upgrade", "restore", "migrate", "plugin")
                    .contains(text(task, "kind"))) continue;
            var snapshot = map(task, "targetInstanceSnapshot");
            String deployment = text(snapshot, "deploymentId");
            var key = new Deployment(text(task, "targetId"), deployment,
                    deployment.isBlank() ? text(snapshot, "databaseIdentity") : "");
            // Restoring resources alone cannot establish that the database was recovered.
            if ("restore".equals(task.get("kind")) && "整体备份".equals(task.get("scope"))
                    && verifiedCompletion(task)) {
                restored.add(key);
            } else if ("failed".equals(task.get("state")) && !recoveredUpgrade(task)
                    && !restored.contains(key) && text(task, "protectionReleasedAt").isBlank()) {
                protectedTasks.add(text(task, "id"));
            }
        }
        return protectedTasks;
    }

    private static String protectionPoint(Map<String,Object> task) {
        for (String field : List.of("targetBackupId", "targetResourceBackupId", "backupId", "sourceBackupId")) {
            String id = text(task, field);
            if (id.isBlank()) id = text(map(task,"command"),field);
            if (!id.isBlank()) return id;
        }
        return text(map(task, "backupSnapshot"), "id");
    }

    private boolean detachedProtection(Map<String, Object> task) {
        String targetId = text(task, "targetId");
        return !protectionPoint(task).isBlank() && !isLocked(targetId)
                && store.find("instances", targetId).filter(i -> !vacant(i) && currentDeployment(i, task)).isEmpty()
                && pendingProtection(newestTasks()).contains(text(task, "id"));
    }

    public synchronized void releaseProtection(String id, Map<String, Object> input) {
        var task = store.get("tasks", id);
        if (!bool(input, "abandonRecovery") || !required(input, "backupId").equals(protectionPoint(task))
                || !detachedProtection(task)) throw conflict("回退保护状态已变化，请重新查看任务。");
        task.put("protectionReleasedAt", now());
        store.put("tasks", id, task);
        platformLogs.publish(PlatformLogs.Level.INFO, "备份管理", "管理员已放弃原部署的回退保护 " + id, "");
    }

    private Map<String,String> taskReferences(List<Map<String,Object>> tasks) {
        var pending = pendingProtection(tasks);
        Map<String,String> refs = new HashMap<>();
        for (var task : tasks) {
            var command = map(task,"command");
            if (ACTIVE.contains(text(task,"state"))) {
                String reason = "任务占用 · " + text(task,"status");
                markInputs(refs,command,reason);
                markInputs(refs,task,reason);
                String snapshotId = text(map(task,"packageSnapshot"),"id");
                if (!snapshotId.isEmpty()) refs.putIfAbsent(snapshotId, reason);
            } else if (pending.contains(text(task, "id")) && !text(command,"vendorRollbackPackageId").isBlank()) {
                markInputs(refs,command,"升级失败，回退时需要");
            }
        }
        return refs;
    }

    private void assertPackageUnused(String id) {
        if (taskReferences(newestTasks()).containsKey(id))
            throw conflict("活动任务或待恢复的升级正在引用此介质，不能变更。");
    }

    private static boolean matchingRelease(Map<String,Object> pkg, Map<String,Object> source, boolean enterprise) {
        String version = text(pkg,"version").replaceFirst("^[vV]","");
        return !version.isBlank() && version.equals(text(source,"version").replaceFirst("^[vV]",""))
                && (text(source,"arch").isBlank() || text(pkg,"arch").equals(text(source,"arch")))
                && enterprise == "enterprise".equals(pkg.get("edition"));
    }

    /** Includes stopped deployments and rebuild points, not every past task or download receipt. */
    private Map<String,String> packageReferences(List<Map<String,Object>> library, List<Map<String,Object>> downloads) {
        var tasks = newestTasks();
        var refs = taskReferences(tasks);
        mediaReaders.keySet().forEach(id -> refs.put(id,"正在读取软件包"));
        packageChecks.keySet().forEach(id -> refs.put(id,"正在校验"));
        for (var check : store.list("prechecks"))
            if (bool(check,"passed") && !expired(check)) markInputs(refs,map(check,"command"),"预检通过，等待执行");
        for (var transfer : downloads) {
            if (Set.of("completed","cancelled").contains(text(transfer,"state"))) continue;
            refs.putIfAbsent(text(transfer,"reservedMediaId"),"下载入库尚未完成");
            String digest = text(transfer,"verifiedSha256");
            if ("verifying".equals(transfer.get("state")) && !digest.isEmpty())
                for (var item : library) if (digest.equals(item.get("sha256")))
                    refs.putIfAbsent(text(item,"id"),"正在核对重复下载");
        }
        Map<String,Map<String,Object>> instances = new HashMap<>();
        for (var instance : store.list("instances")) {
            if (vacant(instance)) continue;
            instances.put(text(instance,"id"), instance);
            for (var pkg : library)
                if ("package".equals(pkg.get("kind")) && matchingRelease(pkg,instance,ComposeManager.isManagedEnterprise(instance)))
                    refs.putIfAbsent(text(pkg,"id"),"实例当前版本 · " + text(instance,"name"));
        }
        for (var task : tasks) {
            if (!"plugin".equals(task.get("kind")) || !"succeeded".equals(task.get("state"))) continue;
            var target = instances.get(text(task,"targetId"));
            if (target != null && currentDeployment(target,task))
                markInputs(refs,map(task,"command"),"已安装到 " + text(target,"name"));
        }
        for (var backup : store.list("backups")) {
            if (!BackupService.canRebuild(backup) || !"已校验".equals(backup.get("status"))) continue;
            boolean enterprise = BackupService.ORIGINAL_ENTERPRISE.equals(backup.get("restoreMode"));
            for (var pkg : library)
                if ("package".equals(pkg.get("kind")) && matchingRelease(pkg,backup,enterprise)
                        && (strings(pkg.get("purposes")).contains("restore") || !enterprise && strings(pkg.get("purposes")).isEmpty()))
                    refs.putIfAbsent(text(pkg,"id"),"整体备份重建 · " + text(backup,"version"));
        }
        for (var pkg : library)
            if (inspecting.containsKey(text(pkg,"sha256"))) refs.put(text(pkg,"id"),"正在校验入库");
        return refs;
    }

    private List<Map<String,Object>> library() {
        var records = store.list("packages");
        records.replaceAll(media::packageDisplay);
        records.addAll(store.list("plugins"));
        return records;
    }

    public Map<String,Object> packageStorage() {
        List<Map<String,Object>> library, downloads;
        Map<String,String> refs;
        synchronized (this) {
            library = library();
            downloads = store.list("downloads");
            refs = packageReferences(library, downloads);
        }
        // Directory scans must not hold task locks or run on every /state poll.
        var entries = new ArrayList<Map<String,Object>>();
        var published = new HashSet<String>();
        long packages = 0, plugins = 0;
        boolean incomplete = false;
        for (var item : library) {
            String id = text(item,"id");
            published.add(id);
            long bytes = -1;
            String reason = refs.getOrDefault(id,"");
            try {
                bytes = media.storageBytes(item);
                if ("plugin".equals(item.get("kind"))) plugins += bytes;
                else packages += bytes;
            } catch (IOException | OperationsApiException failure) {
                incomplete = true;
                if (reason.isEmpty()) reason = "文件无法读取，请重新上传相同的软件包";
            }
            entries.add(obj("id",id,"kind",item.get("kind"),"fileName",text(item,"fileName"),
                    "revision",number(item,"revision"),"sha256",text(item,"sha256"),
                    "bytes",bytes,"reason",reason));
        }
        MediaService.TemporaryUsage usage;
        try { usage = media.temporaryUsage(downloads, published); }
        catch (IOException failure) { usage = new MediaService.TemporaryUsage(-1, -1); incomplete = true; }
        return obj("packages",packages,"plugins",plugins,"incomplete",incomplete,
                "downloads",usage.transfers(),"unclaimedBytes",usage.unclaimed(),
                "items",entries,"disk",CenterStatus.disk(properties.dataDirectory()));
    }

    public void removePackage(String id) throws Exception {
        cleanupPackages(List.of(Map.of("id",id)), false);
    }

    public Map<String,Object> cleanupPackages(List<Map<String,Object>> selection) throws Exception {
        return cleanupPackages(selection, true);
    }

    private Map<String,Object> cleanupPackages(List<Map<String,Object>> selection, boolean checkSnapshot) throws Exception {
        if (selection == null || selection.isEmpty()) throw bad("请先选择要清理的软件包。");
        var ids = new LinkedHashSet<String>();
        synchronized (this) {
            synchronized (store) {
                var library = library();
                var refs = packageReferences(library,store.list("downloads"));
                for (var input : selection) {
                    if (input == null) throw bad("软件包选择无效。");
                    String id = required(input,"id");
                    if (!ids.add(id)) throw bad("请勿重复选择软件包。");
                    var item = library.stream().filter(row -> id.equals(row.get("id"))).findFirst()
                            .orElseThrow(() -> conflict("软件包已移除，请刷新列表。"));
                    if (checkSnapshot && (!required(input,"sha256").equals(item.get("sha256"))
                            || !Long.toString(number(item,"revision")).equals(text(input,"revision"))))
                        throw conflict("软件包已变化，请刷新后重新选择。");
                    if (refs.containsKey(id)) throw conflict(text(item,"fileName") + " 无法移除。" + refs.get(id) + "。");
                    media.checkRemovalPath(item);
                }
                store.retireMedia(List.copyOf(ids));
            }
        }
        int pending = 0;
        for (String id : ids) if (!media.finishCleanup(id)) pending++;
        if (pending != 0) throw conflict("已从软件包库移除，仍有 " + pending + " 个目录未清理。请检查数据卷写入权限，服务重启后将重试。");
        return Map.of("removed",ids.size());
    }

    public void downloadPackage(String id, PackageDownload download) throws Exception {
        // Acquire before resolving the file. Cleanup checks the same reference
        // counter, including for concurrent range requests and client disconnects.
        try (var ignored = readMedia(id)) {
            var item = store.find("packages", id).orElseGet(() -> store.get("plugins", id));
            download.write(media.getPath(item), MediaService.downloadName(item));
        }
    }

    @FunctionalInterface
    public interface PackageDownload { void write(Path file, String fileName) throws Exception; }

    private static String backupRevision(Map<String, Object> backup, String fileState) {
        return text(backup, "sha256") + "/" + text(backup, "verificationRevision") + "/" + text(backup, "status") + "/" + fileState;
    }

    // Protect both sides while work is in progress, including the interval between
    // saving a protection copy and recording its ID on the producing task.
    private Map<String, String> backupReferences(List<Map<String, Object>> tasks) {
        return backupReferences(tasks, pendingProtection(tasks));
    }

    private Map<String, String> backupReferences(List<Map<String, Object>> tasks, Set<String> pending) {
        Map<String, String> refs = new HashMap<>();
        for (var task : tasks) {
            String reason;
            if (ACTIVE.contains(text(task, "state"))) {
                reason = "任务尚未结束，请先到任务中心查看进度。";
                refs.put(text(task, "id"), reason);
            } else if (pending.contains(text(task, "id"))) {
                reason = "回退保护中，请查看失败任务 " + text(task, "id") + "。";
                refs.put(text(task, "id"), reason);
            } else continue;
            for (String field : List.of("backupId", "sourceBackupId", "targetBackupId", "targetResourceBackupId")) {
                refs.put(text(task, field), reason);
                refs.put(text(map(task, "command"), field), reason);
            }
            refs.put(text(map(task, "backupSnapshot"), "id"), reason);
        }
        refs.remove("");
        return refs;
    }

    private String backupBlock(Map<String, Object> backup, Map<String, String> refs) {
        String id = text(backup, "id");
        if (mediaReaders.containsKey(id)) return "正在读取备份，请稍后再试。";
        return refs.getOrDefault(id, refs.getOrDefault(text(backup, "taskId"), ""));
    }

    // Legacy migrations and restores may still obtain their admin credential
    // references from the backup. Preserve those references, never the password,
    // in the same transaction that removes the backup from the catalogue.
    private void retireBackups(Map<String, String> fileStates, List<Map<String, Object>> tasks) {
        var ids = fileStates.keySet();
        if (ids.isEmpty()) return;
        List<Map<String, Object>> changes = new ArrayList<>();
        for (var task : tasks) {
            boolean migration = "migrate".equals(text(task, "kind"));
            if (!migration && !"restore".equals(text(task, "kind"))) continue;
            String field = migration ? "migratedAdminCredentialRefs" : "restoredAdminCredentialRefs";
            if (task.containsKey(field) || !canReplaceAccounts(task)
                    || !ids.contains(text(task, migration ? "sourceBackupId" : "backupId"))) continue;
            var references = adminReferences(Map.of(), task, tasks, true);
            if (!references.isEmpty()) changes.add(obj("id", task.get("id"), field, references));
        }
        store.retireBackups(fileStates, changes);
    }

    public Map<String, Object> cleanupBackups(Map<String, Object> input) throws Exception {
        var selection = maps(input.get("items"));
        if (selection.isEmpty()) throw bad("请先选择要删除的备份。");
        Map<String, String> selected = new LinkedHashMap<>();
        var ids = selected.keySet();
        synchronized (this) {
            synchronized (store) {
                var tasks = newestTasks();
                var references = backupReferences(tasks);
                for (var item : selection) {
                    String id = required(item, "id");
                    if (ids.contains(id)) throw bad("请勿重复选择备份。");
                    var record = store.find("backups", id).orElseThrow(() -> conflict("备份已移除，请刷新列表。"));
                    String observed = media.backupCleanupState(record);
                    if (!backupRevision(record, observed).equals(required(item, "revision")))
                        throw conflict("备份已变化，请刷新后重新选择。");
                    String reason = backupBlock(record, references);
                    if (!reason.isEmpty()) throw conflict(text(record, "name") + "：" + reason);
                    selected.put(id, observed);
                }
                retireBackups(selected, tasks);
            }
        }
        long pending = ids.stream().filter(id -> !media.finishBackupCleanup(id)).count();
        platformLogs.publish(PlatformLogs.Level.INFO, "备份管理", "已移除备份 " + String.join("、", ids), "");
        return obj("removed", ids.size(), "pending", pending);
    }

    public void downloadBackup(String id, BackupDownload download) throws Exception {
        try (var ignored = readMedia(id)) {
            var backup = store.get("backups", id);
            execution.verifyBackup(backup);
            download.write(media.getPath(backup));
        }
    }

    @FunctionalInterface
    public interface BackupDownload { void write(Path file) throws Exception; }

    public Path exportBackup(String id, char[] password) throws Exception {
        try (var ignored = readMedia(id)) {
            return execution.exportBackup(store.get("backups", id), password);
        } catch (Exception failure) {
            throw mediaFailure(failure);
        }
    }

    public Map<String, Object> verifyBackup(String id) throws Exception {
        try (var ignored = readMedia(id)) {
            Map<String, Object> backup = store.get("backups", id);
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
        if (bool(plan, "enabled")) {
            boolean unchanged = bool(previous, "enabled") && !text(previous, "nextRunAt").isBlank()
                    && time.equals(previous.get("time")) && frequency.equals(previous.get("frequency"))
                    && dayOfWeek == number(previous, "dayOfWeek");
            plan.put("nextRunAt", unchanged ? previous.get("nextRunAt") :
                    nextPlanRun(plan, LocalDateTime.now(PLAN_ZONE)).toString());
        }
        for (String key : List.of("lastScheduledFor", "lastRunAt", "lastTaskId", "lastError", "lastMissedFor", "submitting"))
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
        if (plan != null && "plans".equals(planCollection(plan)))
            requireRoutineBackup(store.get("instances", text(plan, "instanceId")));
    }

    private void requireRoutineBackup(Map<String,Object> instance) {
        if (recoveryRequired(instance))
            throw conflict("实例待恢复，本次计划备份已跳过，原备份保留。恢复完成后按计划继续。");
    }

    // All plan timestamps use the same wall clock displayed in the UI (Asia/Shanghai).
    private static LocalDateTime nextPlanRun(Map<String,Object> plan, LocalDateTime after) {
        LocalDate date = after.toLocalDate();
        boolean weekly = "weekly".equals(plan.get("frequency"));
        if (weekly) date = date.with(java.time.temporal.TemporalAdjusters.nextOrSame(
                DayOfWeek.of((int) number(plan, "dayOfWeek"))));
        var candidate = date.atTime(LocalTime.parse(text(plan, "time")));
        return candidate.isAfter(after) ? candidate : candidate.plusDays(weekly ? 7 : 1);
    }

    private List<Map<String,Object>> allPlans() {
        var plans = new ArrayList<>(store.list("plans"));
        plans.addAll(store.list("healthPlans"));
        return plans;
    }

    private void recoverPlanSubmissions() {
        var current = LocalDateTime.now(PLAN_ZONE).withSecond(0).withNano(0);
        List<Map<String, Object>> submissions = null;
        for (var plan : allPlans()) {
            boolean changed = false;
            if (bool(plan, "submitting")) {
                if (submissions == null) submissions = store.taskIndex();
                var submitted = submissions.stream().filter(task -> {
                    var command = map(task, "command");
                    return plan.get("id").equals(command.get("planId"))
                            && text(plan, "lastScheduledFor").equals(command.get("planScheduledFor"));
                }).findFirst();
                if (submitted.isPresent()) plan.put("lastTaskId", submitted.get().get("id"));
                else plan.put("lastError", "运维中心重启，计划未提交。请核对后按需手动执行。");
                plan.remove("submitting");
                changed = true;
            }
            if (bool(plan, "enabled")) {
                try {
                    var next = nextPlanRun(plan, current.minusMinutes(1));
                    if (text(plan, "nextRunAt").isBlank()) {
                        if (next.toString().equals(plan.get("lastScheduledFor"))) next = nextPlanRun(plan, current);
                        plan.put("nextRunAt", next.toString());
                        changed = true;
                    } else LocalDateTime.parse(text(plan, "nextRunAt"));
                } catch (DateTimeException invalid) {
                    // One unreadable legacy schedule must not block startup or the other plans.
                    plan.put("enabled", false);
                    plan.remove("nextRunAt");
                    plan.put("lastError", "计划时间无效，已暂停。请修改执行时间后重新启用。");
                    changed = true;
                }
            }
            if (changed) store.put(planCollection(plan), text(plan, "id"), plan);
        }
    }

    @Scheduled(fixedDelay = 30000, initialDelay = 1000)
    public void schedule() {
        scheduleAt(LocalDateTime.now(PLAN_ZONE).withSecond(0).withNano(0));
        cleanupExpired();
    }

    private void scheduleAt(LocalDateTime minute) {
        for (var plan : allPlans()) {
            if (!bool(plan, "enabled") || text(plan, "nextRunAt").isBlank()) continue;
            var due = LocalDateTime.parse(text(plan, "nextRunAt"));
            if (due.isAfter(minute)) continue;
            if (HostCommands.REMOTE_ONLY && store.find("instances", text(plan, "instanceId"))
                    .map(instance -> "local".equals(instance.get("connection"))).orElse(false)) continue;
            synchronized (this) {
                var latest = store.find(planCollection(plan), text(plan, "id")).orElse(null);
                if (!plan.equals(latest)) continue;
                if (minute.toString().equals(latest.get("lastScheduledFor"))) {
                    latest.put("nextRunAt", nextPlanRun(plan, minute).toString());
                    store.put(planCollection(plan), text(plan, "id"), latest);
                    continue;
                }
                boolean dueNow = nextPlanRun(plan, minute.minusMinutes(1)).equals(minute);
                latest.put("nextRunAt", nextPlanRun(plan, minute).toString());
                latest.remove("lastTaskId");
                latest.remove("lastError");
                if (due.isBefore(minute)) {
                    latest.put("lastMissedFor", due.toString());
                    String missed = "已错过 " + due.toString().replace('T',' ') + " 的计划，未补跑。请按需手动执行。";
                    platformLogs.publish(PlatformLogs.Level.WARN, "定时计划", missed, text(plan, "id"));
                    if (!dueNow) {
                        latest.put("lastScheduledFor", due.toString());
                        latest.put("lastError", missed);
                        latest.remove("lastRunAt");
                        latest.remove("submitting");
                        store.put(planCollection(plan), text(plan, "id"), latest);
                        continue;
                    }
                }
                latest.put("lastScheduledFor", minute.toString());
                latest.put("lastRunAt", now());
                latest.put("submitting", true);
                store.put(planCollection(plan), text(plan, "id"), latest);
                try {
                    executor.execute(() -> runPlan(latest));
                } catch (RejectedExecutionException busy) {
                    savePlanOutcome(latest, "lastError", "任务队列已满，本次计划未提交。");
                }
            }
        }
    }

    private void runPlan(Map<String, Object> plan) {
        var command = obj("kind", text(plan, "kind"), "sourceId", plan.get("instanceId"),
                "scope", plan.get("scope"), "consistent", plan.get("consistent"), "includeImages", plan.get("includeImages"));
        try {
            if (!LocalDateTime.now(PLAN_ZONE).withSecond(0).withNano(0).toString().equals(plan.get("lastScheduledFor")))
                throw conflict("排队期间已错过执行时间，未补跑。请按需手动执行。");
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
                    latest.remove("submitting");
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

    private record RetentionSet(int keep, List<Map<String, Object>> candidates) {}

    private RetentionSet retentionSet(Map<String, Object> command, String taskId) {
        String planId = text(command, "planId");
        if (planId.isBlank()) return null;
        var plan = store.find("plans", planId).orElse(null);
        if (plan == null || !text(plan, "instanceId").equals(text(command, "sourceId"))
                || !text(plan, "scope").equals(text(command, "scope"))) return null;
        long retention = number(plan, "retention");
        if (retention < 1 || retention > 365) throw bad("计划保留份数无效。");
        // A server registration can outlive the installation that created its plan.
        var current = store.find("instances", text(plan, "instanceId")).orElse(null);
        if (current == null || vacant(current) || recoveryRequired(current) || !bool(plan, "enabled")) return null;
        // Use the actual result, not the plan's current settings. A plan may have been
        // edited while it ran and metadata-only exports may be forced online.
        var fresh = store.find("backups", text(store.get("tasks", taskId), "backupId")).orElse(null);
        if (fresh == null || !taskId.equals(fresh.get("taskId")) || !planId.equals(fresh.get("planId"))
                || !Set.of("online", "pause").contains(text(fresh, "consistent"))) return null;
        var candidates = new ArrayList<Map<String,Object>>();
        for (var backup : store.list("backups")) {
            if (!planId.equals(backup.get("planId")) || !current.get("id").equals(backup.get("instanceId"))
                    || !plan.get("scope").equals(backup.get("scope"))
                    || !fresh.get("consistent").equals(backup.get("consistent"))
                    || !text(fresh, "restoreMode").equals(text(backup, "restoreMode"))
                    || bool(fresh, "metadataOnly") != bool(backup, "metadataOnly")
                    || bool(backup, "recoveryCopy") || bool(backup, "interruptedCopy")
                    || !"已校验".equals(backup.get("status")) || backup.containsKey("importedAt")
                    || text(backup, "verifiedFileState").isBlank()
                    || BackupService.checksRelease(backup) && !bool(backup, "releaseChecked")
                    || !BackupService.belongsToDeployment(backup, current)) continue;
            candidates.add(backup);
        }
        Collections.reverse(candidates);
        if (candidates.size() <= retention || !fresh.get("id").equals(candidates.get(0).get("id"))) return null;
        return new RetentionSet((int) retention, candidates);
    }

    private void pruneRetention(Map<String, Object> command, String taskId) throws Exception {
        RetentionSet selection;
        synchronized (this) {
            selection = retentionSet(command, taskId);
        }
        if (selection == null) return;

        // Do not hold the controller or SQLite lock while hashing large archives.
        var retained = selection.candidates().subList(0, selection.keep());
        var states = new ArrayList<String>();
        for (var backup : retained) {
            try {
                states.add(media.checkRetainedBackup(backup));
            } catch (Exception failure) {
                if (hasInterruptCause(failure)) throw failure;
                store.recordBackupCheck(backup, "校验失败", false, "");
                String warning = "保留的备份 " + text(backup, "id") + " 无法确认完整性，已跳过清理。请检查备份库并重新校验。";
                appendLog(taskId, warning);
                platformLogs.publish(PlatformLogs.Level.WARN, "备份计划", warning, taskId);
                return;
            }
        }
        Map<String, String> expired = new LinkedHashMap<>();
        synchronized (this) {
            synchronized (store) {
                if (!selection.equals(retentionSet(command, taskId))) return;
                var tasks = newestTasks();
                var references = backupReferences(tasks);
                for (int i = selection.keep(); i < selection.candidates().size(); i++) {
                    var backup = selection.candidates().get(i);
                    if (backupBlock(backup, references).isEmpty()) {
                        String observed = media.backupCleanupState(backup);
                        if (!observed.equals(backup.get("verifiedFileState"))) {
                            appendLog(taskId, "备份 " + text(backup, "id") + " 文件已变化或待复核，已保留。");
                            continue;
                        }
                        expired.put(text(backup, "id"), observed);
                    }
                }
                for (int i = 0; i < retained.size(); i++)
                    if (!states.get(i).equals(media.backupFileState(retained.get(i))))
                        throw conflict("保留的备份已变化，已跳过清理。");
                retireBackups(expired, tasks);
            }
        }
        for (String id : expired.keySet()) media.finishBackupCleanup(id);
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
            boolean isSource = "sourceBackupId".equals(endpoint.getKey());
            String backupId = required(task, endpoint.getKey());
            String side = isSource ? "V2 源端" : "V3 目标端";
            Map<String, Object> backup = store.find("backups", backupId)
                    .orElseThrow(() -> conflict("找不到" + side + "保护备份记录，请重新发起迁移。"));
            Map<String, Object> verified;
            try {
                verified = execution.verifyBackup(backup);
            } catch (BackupService.BackupCheckFailure failure) {
                throw failure.migrationDiagnostic(isSource, backupId).asFailure(failure);
            }
            Map<String, Object> instance = endpoint.getValue();
            if (!taskId.equals(text(backup, "taskId")) || !text(backup, "id").equals(text(verified, "id")))
                throw conflict(side + "保护备份与本次任务不匹配，请重新发起迁移。");
            requireMigrationProtection(instance, verified, isSource);
        }
    }

    private Map<String, Object> saveBackup(
            BackupService.CreatedBackup created, Map<String, Object> instance, String suffix, String taskId)
            throws Exception {
        Map<String, Object> backup = created.record();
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
        if ("backup".equals(task.get("kind")) && recoveryRequired(instance))
            backup.put("recoveryCopy", true);
        else if (!planId.isBlank()) backup.put("planId", planId);
        return store.publishBackup(backup);
    }

    // The installer has verified MySQL, but the application container may not exist
    // yet. Keep ownership evidence across a controller restart without accepting it.
    private void rememberNewDeployment(String taskId, Map<String, Object> target, Map<String, String> credentials)
            throws Exception {
        if (!ComposeManager.managedCommunity(target) && !ComposeManager.isVendorEnterprise(target)) return;
        String mysql = ComposeManager.managedExternal(target) ? "" : execution.installedDatabaseContainer(target, credentials);
        synchronized (this) {
            var task = store.get("tasks", taskId);
            var pending = store.get("instances", text(task, "targetId"));
            if (!"running".equals(text(task, "state")) || !text(pending, "id").equals(text(target, "id"))
                    || !sameTaskDeployment(pending, target))
                throw conflict("部署记录已经变化，无法确认新实例的归属。");
            for (String key : List.of("deploymentAdapter", "composeProject", "composeFile", "composeFiles",
                    "applicationService", "databaseService", "hostIdentity", "nativeInstallation", "path",
                    "serviceCount", "databaseRouteVerified", "databaseIdentity"))
                if (target.containsKey(key)) pending.put(key, target.get(key));
            if (!mysql.isBlank()) pending.put("stagedMysqlContainer", mysql);
            task.put("deploymentStarted", true);
            store.saveInstanceAndTask(pending, task);
        }
    }

    // Use the immutable, confirmed task inputs. Installers update their working map
    // with the detected deployment and cannot serve as their own expected result.
    private void verifyRegistration(Map<String, Object> task, Map<String, Object> original,
            ExecutionService.Inspection found) {
        String kind = text(task, "kind");
        if ("migrate".equals(kind)) {
            execution.validateMigrationIdentity(original, found);
            return;
        }
        var snapshot = map(task, "targetInstanceSnapshot");
        boolean existing = "upgrade".equals(kind) || "plugin".equals(kind)
                || "restore".equals(kind) && !text(map(task, "command"), "targetId").isBlank();
        var expected = new LinkedHashMap<>(existing ? snapshot : original);
        String version = switch (kind) {
            case "install", "upgrade" -> text(map(task, "packageSnapshot"), "version");
            case "restore" -> text(map(task, "backupSource"), "version");
            default -> text(snapshot, "version");
        };
        if (version.isBlank() || !version.equals(text(found.instance(), "version")))
            throw conflict("目标应为 " + version + "，实际识别为 " + text(found.instance(), "version")
                    + "。请核对应用镜像和部署配置。");
        if (!text(expected, "arch").isBlank() && !text(expected, "arch").equals(text(found.instance(), "arch")))
            throw conflict("目标服务器架构与预检查不一致，请核对部署。");
        expected.put("version", version);
        if (existing) execution.validateRestoreTarget(expected, found);
    }

    private void registerAndVerifyTarget(
            String taskId, Map<String, Object> original, Map<String, Object> command)
            throws Exception {
        Map<String, Object> task = store.get("tasks", taskId),
                target = new LinkedHashMap<>(original);
        target.remove("protectionRecovery");
        target.remove("vendorProtectionRollback");
        target.remove("metadataDatabasePresent");
        target.remove("independentInstall");
        target.remove("checkIndependentInstall");
        target.remove("checkVendorInstall");
        target.remove("installClaim");
        target.remove("installWritesStarted");
        target.remove("installProject");
        target.remove("installDectl");
        target.remove("installNetwork");
        target.remove("installNewNetwork");
        target.remove("peerProject");
        target.remove("peerDirectory");
        target.remove("freshRestoreTarget");
        target.remove("vacantRebuild");
        target.remove("restoreToExisting");
        target.remove("protectedGateway");
        target.remove("stagedMysqlContainer");
        String targetId = text(task, "targetId");
        target.put("id", targetId);
        beginStage(taskId, REGISTER_TARGET_STAGE, 92);
        ExecutionService.Inspection found =
                execution.inspect(target, targetCredentials(command, target));
        verifyRegistration(task, original, found);
        if ("install".equals(text(task, "kind")))
            execution.configureInstallBoot(original, found.credentials(), line -> appendLog(taskId, line));
        if (ComposeManager.managedExternal(original)
                && !Objects.equals(original.get("databaseIdentity"), found.instance().get("databaseIdentity")))
            throw conflict("安装后外部 MySQL 身份已变化，请检查数据库连接。");
        target.putAll(cleanConfig(found.instance()));
        // Keep the administrator's choice for the final check, including retries after a Compose edit.
        String confirmedPort = text(map(task, "targetInstanceSnapshot"), "port");
        if (confirmedPort.isBlank()) confirmedPort = text(original, "port");
        if (!confirmedPort.isBlank())
            target.put("port", confirmedPort);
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
        clearLegacyBindings(target);
        target.put("status", "核验中");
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
        synchronized (this) {
            var current = store.get("tasks", taskId);
            current.putAll(obj("targetInstanceSnapshot", target, "version", target.get("version"),
                    "state", "checking_acceptance"));
            finishStage(current, "passed", "已复核安装版本和目标身份。");
            store.saveInstanceAndTask(target, current);
        }
        // The same worker holds the task locks until verification and cutover finish.
        executeAcceptance(taskId, target, found);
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

    private synchronized void saveMigrationPort(String taskId, Map<String, Object> target, String port) {
        var task = store.get("tasks", taskId);
        recordMigrationPort(task, target, port);
        store.saveInstanceAndTask(target, task);
    }

    private static void recordMigrationPort(Map<String, Object> task, Map<String, Object> target, String port) {
        target.put("port", port);
        if (ComposeManager.isVendorEnterprise(target)) target.put("businessPorts", List.of(port));
        task.put("portPhase", port.equals(text(map(task, "instanceSnapshot"), "port")) ? "taken_over" : "temporary");
        task.put("targetInstanceSnapshot", target);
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
        PlatformLogs.taskLine(text(task, "id"), cleaned);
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

    private ExecutionService.InstallProgress installProgress(String id, int from, int to, boolean freshInstall) {
        return new ExecutionService.InstallProgress() {
            @Override public void start(String title, int milestone) {
                beginStage(id, title, from + (to - from) * milestone / 100);
            }

            @Override public void directoryClaimed() {
                if (freshInstall) updateTask(id, obj("deploymentStarted", true, "dataChanged", true, "preparationPhase", "claimed"));
                else if ("preparing".equals(text(store.get("tasks", id), "preparationPhase")))
                    updateTask(id, obj("deploymentStarted", true, "preparationPhase", "claimed"));
            }

            @Override public void beforeVendorSwitch() {
                updateTask(id, obj("dataChanged", true));
            }

            @Override public void databaseCreated(Map<String, Object> instance, Map<String, String> credentials)
                    throws Exception {
                rememberNewDeployment(id, instance, credentials);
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
        // When an archive failure has already been logged, record the lock
        // transition without repeating the same failure and advice.
        boolean pendingUninstall = "uninstall".equals(task.get("kind"))
                && "unknown".equals(status) && "failed".equals(stage.get("status"));
        recordStageEnd(task, stage, status, pendingUninstall ? "" : detail);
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
            // Persist the change of phase before any cutover or rollback command can run.
            if ("checking_acceptance".equals(task.get("state")) && !RUNTIME_CHECK_STAGE.equals(name))
                task.put("state", STOP_SOURCE_MYSQL_STAGE.equals(name) || SWITCH_DECTL_STAGE.equals(name) ? "accepting" : "running");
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
            case "migrate" -> {
                boolean sameHost = sameHostMigration(command);
                if (sameHost) titles.addAll(List.of("复核同机部署与源端身份", "停止 V2 应用与配套服务",
                        "创建并校验源端保护备份", "在同一主机准备独立 V3"));
                titles.add(MIGRATION_ENDPOINT_RECHECK);
                titles.add(sameHost ? "停止 V3 应用，保留两端 MySQL" : "暂停自动任务并停止两端应用");
                if (!sameHost) titles.add("创建并校验源端保护备份");
                titles.addAll(List.of("创建并校验目标保护备份", "复核两端保护备份", MIGRATION_WRITE_RECHECK));
                for (var phase : MigrationService.Phase.values()) titles.add(phase.title());
                if (sameHost && bool(command, "takeOverPort")) titles.add("接管 V2 业务端口");
                titles.add("启动目标环境并暂停自动任务");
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
                titles.addAll(List.of("还原所选备份内容", "启动恢复目标并暂停自动任务"));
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
                if (command.containsKey("vacantTargetId") || command.containsKey("installHostId")) titles.add("复核已登记服务器");
                boolean external = !upgrade && "external".equals(text(map(command, "config"), "dbMode"));
                if (offlineCompose && !upgrade && !command.containsKey("independentProject")
                        && !command.containsKey("installHostId"))
                    titles.addAll(ExecutionService.vendorInstallStageTitles(external));
                else titles.addAll(ExecutionService.installStageTitles(offlineCompose, upgrade, external));
                if (external) titles.add(EXTERNAL_SCHEMA_RECHECK);
                titles.add(START_SERVICES);
                if (!upgrade && offlineCompose) titles.add("初始化并核验 DataEase 管理员");
            }
            case "plugin" -> titles.addAll(List.of(PLUGIN_TARGET_RECHECK, SERVICE_SNAPSHOT, "停服并建立插件安装保护备份",
                    PLUGIN_GUARD_START, PLUGIN_SUBMIT));
            case "check" -> titles.add("检查应用、数据库与资源");
            case "automation" -> titles.addAll(pauseAllAutomation(command)
                    ? List.of(AUTOMATION_PAUSE, AUTOMATION_VERIFY)
                    : List.of(AUTOMATION_RECHECK, AUTOMATION_RESTORE));
            case "uninstall" -> {
                titles.addAll(List.of(UNINSTALL_RECHECK, UNINSTALL_REMOVE));
                if (bool(command, "purgeArchive")) titles.add(ARCHIVE_CLEANUP);
            }
            case "service" -> titles.add("start".equals(text(command, "action")) ? "启动应用" : "停止应用");
            default -> { }
        }
        if (ACCEPTANCE_KINDS.contains(kind)) {
            titles.add(REGISTER_TARGET_STAGE);
            titles.addAll(acceptanceStageTitles(task));
        }
        return pendingStages(titles);
    }

    // A retry still backs up and overwrites an existing V3. Only the final cutover is shared
    // with a fresh same-host deployment. Do not change the plan of an older pending task.
    private static boolean completesSameHostMigration(Map<String, Object> task) {
        return "migrate".equals(text(task, "kind"))
                && (bool(task, "sameHostMigration") || bool(task, "reuseSameHostTarget"));
    }

    private static boolean switchDectlAfterMigration(Map<String, Object> task) {
        return "migrate".equals(text(task, "kind")) && (completesSameHostMigration(task)
                || ExecutionService.migrationDectlPair(map(task, "instanceSnapshot"), map(task, "targetInstanceSnapshot")));
    }

    private static List<String> acceptanceStageTitles(Map<String, Object> record) {
        var titles = new ArrayList<>(List.of(RUNTIME_CHECK_STAGE));
        if (completesSameHostMigration(record)) titles.add(STOP_SOURCE_MYSQL_STAGE);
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
                        "installHostId",
                        "backupId",
                        "packageId",
                        "protectionTaskId",
                        "scope",
                        "consistent",
                        "copySyncTaskLogs",
                        "takeOverPort",
                        "restoreToExisting",
                        "includeImages",
                        "targetMode",
                        "restorePurpose",
                        "purpose",
                        "sourceOffline",
                        "name",
                        "action",
                        "automationSnapshot",
                        "selectedJobs")) if (request.containsKey(key)) command.put(key, request.get(key));
        if (kind.equals("upgrade") && !text(request, "rollbackPackageId").isBlank())
            command.put("rollbackPackageId", required(request, "rollbackPackageId"));
        if (text(command, "sourceId").isBlank() && !text(request, "instanceId").isBlank())
            command.put("sourceId", request.get("instanceId"));
        if (request.containsKey("config"))
            command.put("config", inputConfig(map(request, "config")));
        for (String optionalId : List.of("packageId", "backupId", "sourceId", "targetId", "vacantTargetId", "installHostId"))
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
        if (List.of("installAccess", "changeAccess", "migrationAccess").stream().anyMatch(request::containsKey))
            throw bad("页面版本已过期。请刷新后重新确认部署，服务将沿用原 Compose 的端口配置。");
        if (Set.of("install", "upgrade", "plugin", "restore").contains(kind)
                && (command.containsKey("targetId") || command.containsKey("vacantTargetId") || command.containsKey("installHostId")
                || (Set.of("upgrade", "plugin").contains(kind) && command.containsKey("sourceId")))) {
            if (!request.containsKey("instanceRevision")) throw bad("请刷新后重新确认操作目标。");
            command.put("instanceRevision", number(request, "instanceRevision"));
        }
        if (kind.equals("restore")) {
            String selectedMode = text(command, "targetMode");
            boolean registered = command.containsKey("targetId");
            boolean vacantTarget = command.containsKey("vacantTargetId");
            String modeFromIds = vacantTarget ? "vacant" : registered ? "managed" : "manual";
            if (!selectedMode.isBlank() && !selectedMode.equals(modeFromIds))
                throw bad("恢复方式与所选目标不一致，请重新选择恢复目标。");
            var destination = registered ? store.get("instances", text(command, "targetId")) : Map.<String,Object>of();
            if (registered && vacant(destination))
                throw conflict("所选实例已卸载。请选择整体备份，改用空服务器重建。");
            String purpose = restorePurpose(command, destination);
            command.put("restorePurpose", purpose);
            command.put("purpose", purpose);
        }
        if (command.containsKey("installHostId")) {
            if (!kind.equals("install") || command.containsKey("vacantTargetId") || command.containsKey("sourceId")
                    || !text(command, "protectionTaskId").isBlank() || command.containsKey("backupId"))
                throw bad("同机另装只支持在已登记的服务器上新增部署。");
            var parent = installHost(command);
            var settings = new LinkedHashMap<>(map(command, "config"));
            settings.keySet().retainAll(Set.of("name", "path", "port", "dbMode", "dbName", "dbType"));
            if (!"builtin".equals(text(settings, "dbMode")) || !"MySQL".equals(text(settings, "dbType"))
                    || !DataEaseOfflinePackage.ADAPTER.equals(store.get("packages", required(command, "packageId")).get("adapter")))
                throw bad("同机另装需要原厂离线包和独立的内置 MySQL。");
            String name = required(settings, "name").strip();
            required(settings, "path");
            if (name.equals(text(parent, "name")) || sharesDirectory(parent, Map.of(
                    "host", text(parent, "host"), "path", settings.get("path")))
                    || text(parent, "port").equals(required(settings, "port")))
                throw bad("新实例须使用不同的名称、独立安装目录和空闲端口。");
            settings.put("name", name);
            command.put("config", settings);
        }
        if ("external".equals(text(map(command, "config"), "dbMode")) && kind.equals("install")) {
            if (text(command, "vacantTargetId").isBlank())
                throw bad("使用外部 MySQL 时请选择已登记的空服务器。");
        }
        if (!text(command, "vacantTargetId").isBlank()) {
            if (!Set.of("install", "restore").contains(kind) || !text(command, "targetId").isBlank()
                    || !text(command, "protectionTaskId").isBlank())
                throw bad("空服务器只支持安装 DataEase 或从整体备份重建。");
            var supplied = map(command, "config");
            var settings = new LinkedHashMap<String, Object>();
            for (String key : List.of("path", "port", "dbType", "dbMode", "dbHost", "dbPort", "dbName", "dbUser"))
                if (supplied.containsKey(key)) settings.put(key, supplied.get(key));
            if ("external".equals(text(settings, "dbMode"))) {
                if (!kind.equals("install") || !"MySQL".equals(text(settings, "dbType")))
                    throw bad("外部数据库仅支持在全新安装时使用 MySQL。");
                for (String key : List.of("dbHost", "dbPort", "dbName")) required(settings, key);
                settings.remove("dbUser");
            }
            command.put("config", settings);
            vacantTarget(command);
        }
        if (kind.equals("migrate")) {
            boolean registered = command.containsKey("targetId");
            String targetMode = text(command, "targetMode");
            if (!targetMode.isBlank() && !(registered ? "managed".equals(targetMode)
                    : Set.of("manual", "same-host").contains(targetMode)))
                throw bad("迁移方式与目标实例不一致，请重新选择 V3 目标。");
            if (!request.containsKey("sourceRevision") || registered && !request.containsKey("instanceRevision"))
                throw bad("请刷新后重新确认迁移源和目标。");
            command.put("sourceRevision", number(request, "sourceRevision"));
            if (registered) command.put("instanceRevision", number(request, "instanceRevision"));
        }
        if (kind.equals("migrate") && text(command, "sourceId").isBlank())
            throw bad("请明确选择 V2 源实例。");
        if (sameHostMigration(command)) {
            if (!text(command, "targetId").isBlank() || text(command, "packageId").isBlank())
                throw bad("同机新建 V3 需要选择离线安装包。");
            // Freeze the registered V2 labels for confirmation. The V3 deployment gets its own ID.
            var source = source(command);
            String name = text(source, "name"), environment = instanceEnvironment(source);
            if (name.isBlank() || !INSTANCE_ENVIRONMENTS.contains(environment))
                throw bad("请先在 V2 实例详情的「维护环境组成」中补全实例名称和环境标识。");
            var requested = map(command, "config");
            var config = obj("name", name, "environment", environment);
            for (String key : List.of("path", "port"))
                if (requested.containsKey(key)) config.put(key, requested.get(key));
            command.put("config", config);
        }
        if (Set.of("upgrade", "backup", "check", "service", "plugin", "automation").contains(kind)
                && text(command, "sourceId").isBlank()) throw bad("请明确选择操作实例。");
        if (kind.equals("restore")) {
            if (text(command, "backupId").isBlank()) throw bad("请选择明确的恢复点。");
            command.put("scope", store.get("backups", text(command, "backupId")).get("scope"));
            if (!text(command, "protectionTaskId").isBlank()) {
                var previous = store.get("tasks", text(command, "protectionTaskId"));
                String rollback = text(map(previous, "command"), "vendorRollbackPackageId");
                if (!rollback.isBlank()) {
                    if (!text(command, "packageId").isBlank() && !rollback.equals(text(command, "packageId")))
                        throw bad("回退包已由原升级任务锁定。请重新打开该任务的还原入口。");
                    command.put("packageId", rollback);
                }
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

    private static boolean canInstallAlongside(Map<String, Object> instance) {
        return Set.of("运行中", "已停止").contains(text(instance, "status"))
                && text(instance, "readOnlyReason").isBlank() && !bool(instance, "recoveryRequired")
                && text(instance, "archivedByMigrationTo").isBlank()
                && !text(instance, "hostIdentity").isBlank() && !text(instance, "composeProject").isBlank()
                && !text(instance, "port").isBlank() && !text(instance, "path").isBlank();
    }

    private Map<String, Object> installHost(Map<String, Object> command) {
        var existing = store.get("instances", required(command, "installHostId"));
        if (!canInstallAlongside(existing) || number(existing, "revision") != number(command, "instanceRevision"))
            throw conflict("原实例状态或连接已变化，请重新选择服务器。");
        return existing;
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
        if (!text(command, "targetId").isBlank()) {
            var selected = new LinkedHashMap<>(store.get("instances", text(command, "targetId")));
            if ("restore".equals(kind) && bool(command, "restoreToExisting")) {
                var incoming = store.get("backups", required(command, "backupId"));
                if (!text(command, "protectionTaskId").isBlank() || !command.containsKey("instanceRevision")
                        || !BackupService.ORIGINAL_ENTERPRISE.equals(incoming.get("restoreMode"))
                        || BackupService.belongsToDeployment(incoming, selected))
                    throw bad("还原目标已变化，请重新选择并确认要覆盖的已有实例。");
                selected.put("restoreToExisting", true);
            }
            return selected;
        }
        if (Set.of("backup", "check", "service", "plugin", "upgrade", "automation").contains(kind)) {
            Map<String, Object> target = new LinkedHashMap<>(source(command));
            return target;
        }
        Map<String, Object> target = new LinkedHashMap<>(map(command, "config"));
        if (command.containsKey("installHostId")) {
            var existing = installHost(command);
            copyHostFields(existing, target);
            target.remove("localBuiltin");
            target.put("environment", text(existing, "environment"));
            target.put("peerProject", text(existing, "composeProject"));
            target.put("peerDirectory", text(existing, "path"));
        }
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
        if (kind.equals("migrate") && !sameHost) {
            String version = text(target, "version").trim();
            if (!DataEaseVersionValidator.isV3Target(version))
                throw bad("请填写目标已安装的 V3 完整版本，例如 v3.3.1。");
            target.put("version", DataEaseVersionValidator.DEV_V3.equals(version)
                    ? version : "v" + version.replaceFirst("^[vV]", ""));
        }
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
            if (kind.equals("install") && DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter"))) {
                target.put("checkVendorInstall", true);
                if ("builtin".equals(text(target, "dbMode"))) target.put("checkIndependentInstall", true);
            }
            if (sameHost && !vendorEnterprise) target.put("deploymentAdapter", DataEaseOfflinePackage.ADAPTER);
            if (vendorEnterprise) {
                target.put("deploymentAdapter", ComposeManager.VENDOR_ENTERPRISE_ADAPTER);
            }
            if ("builtin".equals(text(target, "dbMode"))) {
                target.put("dbType", "MySQL");
                target.put("dbUser", "root");
                target.put("dbHost", vendorEnterprise ? pkg.getOrDefault("defaultDatabaseHost", "mysql-de") : "mysql");
                target.put("dbPort", 3306);
            } else if ("external".equals(text(target, "dbMode"))) {
                if (command.containsKey("externalDatabaseIdentity"))
                    target.put("databaseIdentity", command.get("externalDatabaseIdentity"));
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
            target.put("vacantRebuild", !registration.isEmpty() && !bool(command, "sourceOffline")
                    && Set.of("disaster", "recovery").contains(text(command, "restorePurpose")));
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
                }
                if (DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter"))
                        && (vendor || !"enterprise".equals(pkg.get("edition")))
                        && !"external".equals(text(target, "dbMode"))) {
                    target.put("dbMode", "builtin");
                    target.put("dbUser", "root");
                    target.put("dbHost", vendor ? pkg.getOrDefault("defaultDatabaseHost", "mysql-de") : "mysql");
                    target.put("dbPort", 3306);
                }
            }
        }
        if (command.containsKey("independentProject")) {
            target.put("composeProject", command.get("independentProject"));
            target.put("independentInstall", true);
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
                && (!text(instance, "databaseService").isBlank() || ComposeManager.managedExternal(instance))
                && !text(instance, "hostIdentity").isBlank() && !text(instance, "databaseIdentity").isBlank()
                && (DataEaseVersionValidator.isV3Target(text(instance, "version"))
                        || text(instance, "version").matches("v?2\\.\\d+\\.\\d+"));
    }

    private static boolean locksInstance(Map<String, Object> task, String id) {
        return id.equals(text(task, "targetId")) || id.equals(text(task, "instanceId"))
                || (!id.isBlank() && id.equals(text(map(task, "command"), "installHostId")))
                || ("uninstall".equals(text(task, "kind")) && !id.isBlank()
                    && id.equals(text(map(task, "command"), "dectlSourceId")));
    }

    private static List<Map<String, Object>> activeInstanceTasks(String id, List<Map<String, Object>> tasks) {
        return tasks.stream().filter(task -> ACTIVE.contains(text(task, "state"))
                && locksInstance(task, id)).toList();
    }

    private enum AdminAction { VIEW, SAVE, RESET }

    private boolean adminTargetReady(Map<String, Object> instance, List<Map<String, Object>> activeTasks, AdminAction action) {
        String id = text(instance, "id");
        if (!text(instance, "readOnlyReason").isBlank() || adminOperations.contains(id) || !accountOperationSupported(instance) || bool(instance, "recoveryRequired")
                || action == AdminAction.RESET && !ComposeManager.isManagedEnterprise(instance)) return false;
        if (activeTasks.isEmpty()) return "运行中".equals(text(instance, "status")) || "隔离运行".equals(text(instance, "status"));
        if (action == AdminAction.SAVE) return false;
        var task = activeTasks.get(0);
        return activeTasks.size() == 1 && "pending_acceptance".equals(text(task, "state"))
                && id.equals(text(task, "targetId")) && currentDeployment(instance, task)
                && ("restore".equals(text(task, "kind"))
                    || action == AdminAction.VIEW && ("install".equals(text(task, "kind")) || verifiedPendingMigration(task)));
    }

    private record AdminOperation(Map<String, Object> instance, String basis, List<String> references,
                                  String pendingTaskId) {
    }

    private synchronized AdminOperation reserveAdminOperation(String id, AdminAction action, Map<String, Object> input) {
        var instance = store.get("instances", id);
        var tasks = newestTasks();
        if (action != AdminAction.VIEW && (!text(instance, "name").equals(required(input, "confirmTargetName"))
                || !input.containsKey("instanceRevision")
                || number(instance, "revision") != number(input, "instanceRevision")))
            throw conflict("实例配置已变化，请重新打开并确认目标。");
        var pending = activeInstanceTasks(id, tasks);
        if (!adminTargetReady(instance, pending, action))
            throw conflict("请确认实例和受管 MySQL 已运行、连接可核验，且没有其他操作正在执行。");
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
        var operation = reserveAdminOperation(id, AdminAction.VIEW, Map.of());
        try (var connections = execution.commandScope()) {
            var candidates = savedAdminCandidates(operation.references());
            if (candidates.isEmpty())
                throw OperationsApiException.notFound("运维中心没有可用的密码记录，请验证并保存当前 DataEase admin 密码。");
            try {
                String reference = execution.verifySavedAdminLogin(operation.instance(), secrets(operation.instance()),
                    candidates);
                return Map.of("username", "admin", "password", candidates.get(reference));
            } catch (OperationsApiException invalid) {
                throw invalid;
            } catch (Exception unverifiable) {
                if (hasInterruptCause(unverifiable)) Thread.currentThread().interrupt();
                throw conflict("暂时无法验证已保存的密码。请检查实例连接和 DataEase 运行状态。");
            }
        } finally {
            adminOperations.remove(id);
        }
    }

    public void saveDataEaseAdmin(String id, Map<String, Object> input) {
        if (!(input.get("dataeaseAdminPassword") instanceof String password)
                || password.isBlank() || password.length() > 256)
            throw bad("请输入当前 DataEase admin 密码（最多 256 个字符）。");
        var operation = reserveAdminOperation(id, AdminAction.SAVE, input);
        try (var connections = execution.commandScope()) {
            try {
                String verified = execution.verifySavedAdminLogin(operation.instance(), secrets(operation.instance()), Map.of("input", password));
                if (!"input".equals(verified)) throw conflict("未能验证 DataEase admin 密码，未保存。");
            } catch (OperationsApiException invalid) {
                throw invalid;
            } catch (Exception unverifiable) {
                if (hasInterruptCause(unverifiable)) Thread.currentThread().interrupt();
                throw conflict("未能验证登录，密码未保存。请检查实例连接和 DataEase 运行状态。");
            }
            synchronized (this) {
                var current = store.get("instances", id);
                requireRevision(current, input);
                var tasks = newestTasks();
                if (!sameTaskDeployment(current, operation.instance()) || !activeInstanceTasks(id, tasks).isEmpty()
                        || !operation.basis().equals(text(latestAccountChange(current, tasks), "id")))
                    throw conflict("实例已变化，密码未保存。请重新打开实例。");
                // Backups may still reference earlier passwords. Never replace their vault entries.
                String ref = vault.put(Map.of("password", password));
                try {
                    current.put("managedAdminCredentialBasis", operation.basis());
                    current.put("managedAdminCredentialRefs", List.of(ref));
                    store.put("instances", id, current);
                } catch (RuntimeException failure) {
                    discardSubmissionCredential(ref);
                    throw failure;
                }
            }
        } finally {
            adminOperations.remove(id);
        }
    }

    public Map<String, String> resetDataEaseAdmin(String id, Map<String, Object> input) {
        var operation = reserveAdminOperation(id, AdminAction.RESET, input);
        String password = newDataEaseAdminPassword();
        try (var connections = execution.commandScope()) {
            var candidates = savedAdminCandidates(operation.references());
            execution.resetInstanceAdmin(operation.instance(), secrets(operation.instance()), candidates, password,
                    previous -> {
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
                appendLog(task, "已重置 DataEase 管理员密码，登录和业务接口核验通过。");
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

    private Map<String, Object> vacantAfterUninstall(Map<String, Object> target,
            Map<String, String> ssh) throws Exception {
        var retained = new LinkedHashMap<String, Object>();
        copyHostFields(target, retained);
        if (text(retained, "machineIdentity").isBlank()) retained.putAll(execution.inspectHost(target, ssh));
        retained.putAll(obj("id", target.get("id"), "name", target.get("name"),
                "environment", target.get("environment"), "status", NOT_INSTALLED,
                "createdAt", target.getOrDefault("createdAt", now()), "revision", number(target, "revision") + 1));
        retained.put("connectionProfile", profile(retained, number(retained, "revision")));
        return retained;
    }

    private synchronized void commitUninstall(Map<String, Object> retained, Map<String, Object> task,
            Map<String, String> ssh) {
        String pendingId = text(map(task, "command"), "pendingInstallId");
        var pending = pendingId.isBlank() ? null : store.get("tasks", pendingId);
        if (pending != null)
            pending.putAll(obj("state", "failed", "status", "失败", "endedAt", now(),
                    "failureStage", "目标已卸载", "error", "目标实例已卸载，安装任务已终止。"));
        task.put("uninstallCommitted", true);
        retained.put("credentialRef", vault.put(ssh));
        store.finishUninstall(retained, task, pending);
    }

    private void completeUninstall(Map<String, Object> task) {
        boolean failed = bool(map(task, "command"), "purgeArchive")
                && !Set.of("removed", "absent").contains(text(task, "archiveState"));
        task.putAll(obj("state", failed ? "failed" : "succeeded", "status", failed ? "失败" : "成功",
                "progress", 100, "endedAt", now(), "duration", duration(task)));
        if (failed) task.putAll(obj("failureStage", ARCHIVE_CLEANUP, "error", text(task, "archiveDetail")));
    }

    private void finishInterruptedCleanup(Map<String, Object> task) {
        if (bool(map(task, "command"), "purgeArchive")
                && !Set.of("removed", "absent").contains(text(task, "archiveState"))) {
            boolean tracked = !text(task, "archiveCredentialRef").isBlank();
            String detail = tracked ? "实例已卸载，归档清理中断。请在任务详情重试清理。"
                    : "实例已卸载，未取得归档凭据。请在原服务器核对保留的数据。";
            task.putAll(obj("archiveState", tracked ? "cleanup_failed" : "untracked", "archiveDetail", detail));
            if (!ARCHIVE_CLEANUP.equals(text(task, "currentStage"))) {
                var stages = maps(task.get("stages"));
                long anchor = appendLog(task, "── 失败 · " + ARCHIVE_CLEANUP + " ──\n" + detail);
                stages.stream().filter(row -> ARCHIVE_CLEANUP.equals(text(row, "title"))).findFirst()
                        .ifPresent(row -> {
                            row.put("status", "failed");
                            row.put("detail", detail);
                            row.putIfAbsent("logStart", anchor);
                        });
                task.put("stages", stages);
            } else markStageFailed(task, detail);
        }
        completeUninstall(task);
    }

    // A location is not a deletion credential. Only the sealed receipt goes into the vault.
    private String reserveArchive(String taskId, String machine, String identity) {
        if (machine.isBlank() || !identity.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("缺少原主机或卸载目录身份。");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        updateTask(taskId, obj("dataChanged", true, "archiveBinding", obj(
                "machineIdentity", machine, "directoryIdentity", identity, "suffix", suffix)));
        return suffix;
    }

    // Also handle legacy tasks interrupted after the remote move but before the local commit.
    private Map<String, Object> reconcileUninstall(Map<String, Object> task, Map<String, Object> target,
            boolean resumeArchive) throws Exception {
        var original = map(task, "targetInstanceSnapshot");
        String machine = text(map(task, "archiveBinding"), "machineIdentity");
        if (machine.isBlank()) machine = text(original, "machineIdentity");
        if (machine.isBlank())
            throw OperationDiagnostic.failure("核对卸载目标", "原服务器身份",
                    "未保存卸载前的服务器身份，无法确认原主机。", "请核对原任务记录与实例登记，不能仅凭目录缺失确认卸载。");
        if ((!text(target, "machineIdentity").isBlank() && !machine.equals(text(target, "machineIdentity")))
                || (!text(original, "machineIdentity").isBlank() && !machine.equals(text(original, "machineIdentity"))))
            throw OperationDiagnostic.failure("核对卸载目标", "原服务器身份",
                    "服务器身份与卸载时的记录不一致。", "请核对当前连接是否指向原服务器。");
        if (!currentDeployment(target, task))
            throw OperationDiagnostic.failure("核对卸载目标", "部署标识",
                    "当前部署与卸载任务不匹配。", "请核对原部署和数据库，勿对新部署继续旧任务。");
        for (String field : List.of("path", "composeProject", "hostIdentity")) {
            if (!text(original, field).isBlank() && text(original, field).equals(text(target, field))) continue;
            String label = switch (field) {
                case "path" -> "安装目录";
                case "composeProject" -> "Compose 项目名";
                default -> "Docker 服务标识";
            };
            throw OperationDiagnostic.failure("核对卸载目标", label, label + "缺失或与原登记不一致。",
                    "请核对卸载前的部署信息与当前连接。");
        }
        // A legacy registration may only have captured machine identity in the
        // uninstall checkpoint. Verify it against the live server before adopting it.
        var bound = new LinkedHashMap<>(target);
        bound.put("machineIdentity", machine);
        var ssh = sshCredentials(secrets(target));
        verifyRegisteredHost(bound, ssh);
        String identity = text(map(task, "archiveBinding"), "directoryIdentity");
        var result = execution.verifyUninstalled(bound, ssh, identity, text(map(task, "archiveBinding"), "suffix"),
                resumeArchive, () -> reserveArchive(text(task, "id"), text(bound, "machineIdentity"), identity),
                line -> appendLog(text(task, "id"), line));
        if (!result.removed()) return null;
        if (!result.receipt().isBlank()) {
            String saved = text(task, "archiveCredentialRef");
            if (!saved.isBlank() && !result.receipt().equals(vault.get(saved).get("receipt")))
                throw conflict("归档与已保存的凭据不一致，请核对原服务器。");
            if (saved.isBlank()) {
                String reference = vault.put(Map.of("receipt", result.receipt()));
                updateTask(text(task, "id"), obj("archiveCredentialRef", reference, "archiveState", "retained"));
            }
        }
        var retained = vacantAfterUninstall(bound, ssh);
        synchronized (this) {
            var latest = store.get("tasks", text(task, "id"));
            if (!"reconciling".equals(text(latest, "state"))) throw conflict("任务状态已变化，请刷新。");
            latest.put("reconciliation", obj("status", "resolved", "completedAt", now(),
                    "administrator", "admin", "remoteProcessesStopped", true));
            latest.remove("error");
            latest.remove("failureStage");
            latest.remove("failureReason");
            latest.remove("failureDiagnostic");
            latest.remove("failureLogReference");
            finishStage(latest, "passed", "已核对原主机、Docker 和项目容器，确认部署已移除。");
            if (text(latest, "archiveState").isBlank()) {
                latest.put("archiveState", "untracked");
                appendLog(latest, "未取得归档凭据，未删除任何归档。请在原服务器核对保留的数据。");
            }
            finishInterruptedCleanup(latest);
            commitUninstall(retained, latest, ssh);
            return publicRecord(latest);
        }
    }

    private void discardArchiveReceipt(Map<String, Object> task) {
        String ref = text(task, "archiveCredentialRef");
        if (ref.isBlank()) return;
        try {
            vault.delete(ref);
        } catch (RuntimeException failure) {
            platformLogs.publish(PlatformLogs.Level.WARN, "卸载归档", "已清理归档，无法移除失效的归档凭据。", text(task, "id"));
        }
    }

    private static boolean retainedArchive(Map<String, Object> task) {
        return "uninstall".equals(text(task, "kind")) && Set.of("succeeded", "failed").contains(text(task, "state"))
                && Set.of("retained", "cleanup_failed").contains(text(task, "archiveState"))
                && !text(task, "archiveCredentialRef").isBlank() && !text(map(task, "archiveBinding"), "machineIdentity").isBlank();
    }

    private record ArchiveCleanup(String state, String detail) {
        boolean failed() { return !Set.of("removed", "absent").contains(state); }
    }

    private ArchiveCleanup purgeUninstallArchive(Map<String, Object> task, Map<String, Object> server,
            Map<String, String> ssh) {
        if (text(task, "archiveCredentialRef").isBlank())
            return new ArchiveCleanup("untracked", "已卸载，无法确认归档归属，未清理数据。");
        try {
            if (text(map(task, "archiveBinding"), "machineIdentity").isBlank()
                    || !text(map(task, "archiveBinding"), "machineIdentity").equals(text(server, "machineIdentity")))
                return new ArchiveCleanup("cleanup_failed", "服务器登记已变化，无法确认原卸载归档。");
            verifyRegisteredHost(server, ssh);
            String receipt = vault.get(text(task, "archiveCredentialRef")).getOrDefault("receipt", "");
            String outcome = execution.purgeArchive(map(task, "targetInstanceSnapshot"), server, ssh, receipt);
            return switch (outcome) {
                case "removed" -> new ArchiveCleanup(outcome, "已删除本次卸载归档，保留备份与其他部署。");
                case "absent" -> new ArchiveCleanup(outcome, "原归档已不存在，未删除其他文件。");
                case "unexpected-files" -> new ArchiveCleanup("cleanup_failed", "归档目录中有其他文件。请核对并移走额外文件后重试。");
                case "mounted" -> new ArchiveCleanup("cleanup_failed", "归档仍被挂载。请先核对使用该目录的容器和挂载点。");
                default -> new ArchiveCleanup("cleanup_failed", ARCHIVE_BLOCKED);
            };
        } catch (Exception failure) {
            if (hasInterruptCause(failure)) Thread.currentThread().interrupt();
            return new ArchiveCleanup("cleanup_failed", "无法确认归档清理结果。" + ARCHIVE_BLOCKED);
        }
    }

    public Map<String, Object> cleanupArchive(String taskId, Map<String, Object> input) throws Exception {
        Map<String, Object> task, server;
        String id;
        synchronized (this) {
            task = store.get("tasks", taskId);
            if (!retainedArchive(task)) throw conflict("该任务没有可清理的卸载归档，请刷新任务。");
            if (!text(task, "targetName").equals(required(input, "confirmTargetName")))
                throw bad("请输入卸载时的实例名称。");
            id = text(task, "targetId");
            server = requireUnlocked(id);
            if (!text(map(task, "archiveBinding"), "machineIdentity").equals(text(server, "machineIdentity")))
                throw conflict("服务器登记已变化，无法确认原卸载归档。");
            adminOperations.add(id);
        }
        try (var connections = execution.commandScope()) {
            appendLog(taskId, "正在核对原服务器和卸载归档。");
            var result = purgeUninstallArchive(task, server, sshCredentials(secrets(server)));
            synchronized (this) {
                var latest = store.get("tasks", taskId);
                latest.put("archiveState", result.state());
                latest.put("archiveDetail", result.detail());
                if (!result.failed()) latest.put("archiveClearedAt", now());
                appendLog(latest, result.detail());
                store.put("tasks", taskId, latest);
            }
            if (result.failed()) throw conflict(result.detail());
            discardArchiveReceipt(task);
            return obj("archiveState", result.state());
        } finally {
            adminOperations.remove(id);
        }
    }

    public synchronized Map<String, Object> uninstall(String id, Map<String, Object> input) {
        if (adminOperations.contains(id)) throw conflict("该实例正在执行管理员操作，请稍后重试。");
        Map<String, Object> instance = store.get("instances", id);
        if ((!ComposeManager.isVendorEnterprise(instance) && !ComposeManager.managedCommunity(instance))
                || bool(instance, "nativeInstallation"))
            throw bad("仅支持卸载由运维中心部署的单机实例。");
        var history = newestTasks();
        var related = activeInstanceTasks(id, history);
        var command = obj("kind", "uninstall", "sourceId", id, "targetId", id);
        boolean purge = Boolean.TRUE.equals(input.get("purgeArchive"));
        if (purge || input.containsKey("instanceRevision")) requireRevision(instance, input);
        if (purge) {
            if (!text(instance, "name").equals(required(input, "confirmTargetName")))
                throw bad("请输入将要卸载的实例名称。");
            command.put("purgeArchive", true);
        }
        if (!related.isEmpty()) {
            var task = related.get(0);
            if (related.size() != 1 || !"pending_acceptance".equals(text(task, "state"))
                    || !"install".equals(text(task, "kind")) || !id.equals(text(task, "targetId")))
                throw conflict(blockingTaskMessage(related.get(0)));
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
        return requireUnlocked(id, store.taskIndex());
    }

    private Map<String, Object> requireUnlocked(String id, List<Map<String, Object>> tasks) {
        Map<String, Object> instance = store.get("instances", id);
        requireManagementMode(instance);
        if (adminOperations.contains(id)) throw conflict("该实例正在执行管理员操作，请稍后重试。");
        var task = blockingTask(id, tasks);
        if (task.isPresent()) throw conflict(blockingTaskMessage(task.get()));
        return instance;
    }

    private static String recoveryHint(Map<String, Object> task) {
        if (bool(task, "sameHostMigration") && !bool(task, "dataChanged") && bool(task, "deploymentStarted"))
            return "新建 V3 未准备完成，尚未复制 V2 数据。请先核对并卸载本次新建的 V3，再从 V2 重新迁移。";
        if (bool(task, "dataChanged") && !text(task, "targetBackupId").isBlank())
            return "目标可能已部分写入，请从失败任务查看目标保护备份和还原方式。";
        if ("install".equals(text(task, "kind")))
            return "安装未完成，暂不能启动。请在任务中心查看安装失败原因，核对安装目录和数据库。";
        return "上次变更未完成，暂不能启动。请在任务中心查看失败原因，核对目标环境后再恢复。";
    }

    private boolean recoveryRequired(Map<String, Object> instance) {
        return recoveryRequired(instance, newestTasks());
    }

    private static boolean recoveryRequired(Map<String, Object> instance, List<Map<String, Object>> tasks) {
        return needsRecoveryMarker(instance, tasks)
                || !recoveryTaskId(instance, tasks, pendingProtection(tasks)).isEmpty();
    }

    private static boolean needsRecoveryMarker(Map<String, Object> instance, List<Map<String, Object>> tasks) {
        if (bool(instance, "recoveryRequired")) return true;
        // Also cover incomplete installations and legacy deployments without a protection point.
        for (Map<String, Object> task : tasks)
            if (text(instance, "id").equals(text(task, "targetId"))
                    && currentDeployment(instance, task)
                    && Set.of("install", "upgrade", "migrate", "restore", "plugin")
                            .contains(text(task, "kind"))
                    && bool(task, "dataChanged"))
                return "failed".equals(text(task, "state")) && !recoveredUpgrade(task);
        return false;
    }

    private boolean isLocked(String id) {
        return adminOperations.contains(id) || blockingTask(id, store.taskIndex()).isPresent();
    }

    private static Optional<Map<String, Object>> blockingTask(String id, List<Map<String, Object>> tasks) {
        return tasks.stream()
                .filter(task -> ACTIVE.contains(text(task, "state")) && locksInstance(task, id))
                .findFirst();
    }

    private static String blockingTaskMessage(Map<String, Object> task) {
        String title = text(task, "title");
        if ("service".equals(task.get("kind"))) {
            title = switch (text(map(task, "command"), "action")) {
                case "start" -> "启动实例";
                case "stop" -> "停止实例";
                default -> title;
            };
        }
        return "「" + title + "」" + text(task, "status") + "，请先在任务中心查看该任务。";
    }

    private Set<String> operationIds(Map<String, Object> command) {
        Set<String> ids = new LinkedHashSet<>();
        for (String key : List.of("sourceId", "targetId", "vacantTargetId", "installHostId"))
            if (!text(command, key).isBlank()) ids.add(text(command, key));
        return ids;
    }

    private String fingerprint(Map<String, Object> command) {
        try {
            Map<String, Object> snapshot = new TreeMap<>(command);
            for (String key : List.of("sourceId", "targetId", "vacantTargetId", "installHostId"))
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
                                                "accessmode", "installaccess", "migrationaccess", "changeaccess",
                                                "releasemode", "releaseconfirmed", "isolationsupported",
                                                "isolatewithoutports", "artifactpath",
                                                "command",
                                                "archivebinding", "sourcerunningservices", "mediarepairid", "retryregistration", "preparationphase", "preparationvolume",
                                                "provisionalinstalltask", "stagingdirectory", "grantid",
                                                "fingerprint",
                                                "machineidentity",
                                                "peerproject", "peerdirectory",
                                                "deploymentid",
                                                "stagedmysqlcontainer",
                                                "internalpath",
                                                "contentroot",
                                                "packagefilestate", "verifiedfilestate",
                                                "upgradecompatibility",
                                                "gatewaybinding",
                                                "gatewayfiles",
                                                "reportedversionimage",
                                                "protectedgateway",
                                                "gatewayrollbackstarted",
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

    private Map<String, Object> inputConfig(Map<String, Object> input) {
        var result = cleanConfig(input);
        // A client may select a business entry, but cannot attest to host, service or database identity.
        result.keySet().removeAll(Set.of("readOnlyReason", "databaseIdentity", "databaseRouteVerified",
                "hostIdentity", "privateMysql", "mysqlContainerIp", "mysqlPublication", "businessPorts",
                "managedServiceCount", "auxiliaryServices", "supportedDeployment", "nativeInstallation",
                "composeProject", "composeFiles", "composeFile", "applicationService", "databaseService", "reportedVersionImage"));
        return result;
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
                "supportedDeployment",
                        "databaseService",
                        "databaseImage",
                        "composeProject",
                        "composeFiles",
                        "serviceCount",
                        "auxiliaryServices",
                        "managedServiceCount",
                        "image",
                        "hostFingerprint",
                        "databaseIdentity",
                        "databaseRouteVerified",
                        "readOnlyReason",
                        "reportedVersionImage",
                        "mysqlContainerIp",
                        "businessPorts",
                        "businessProxy",
                        "mysqlPublication",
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

    private String registrationConflict(Map<String, Object> existing, Map<String, Object> candidate) {
        String name = text(existing, "name");
        String identity = text(existing, "machineIdentity");
        if (!identity.isBlank() && identity.equals(text(candidate, "machineIdentity"))
                && !sameHost(text(existing, "host"), text(candidate, "host"))) {
            return "地址不同，但主机标识与「" + name + "」相同。若是同一台服务器，请使用已有记录。"
                    + "若是克隆机，请先核对两台机器的 machine-id 是否重复。";
        }
        return vacant(existing)
                ? "这台服务器已登记为「" + name + "」。请直接选择该服务器。"
                : "这台服务器已登记实例「" + name + "」。请在实例管理中核对该记录。";
    }

    private void rejectDuplicate(Map<String, Object> candidate, String ignoreId) {
        for (Map<String, Object> existing : instanceInventory().instances())
            if (!Objects.equals(text(existing, "id"), ignoreId)) {
                if ((vacant(existing) || vacant(candidate)) && (samePhysicalHost(existing, candidate)
                        || localRegistration(existing) && localRegistration(candidate)))
                    throw conflict(registrationConflict(existing, candidate));
                if (sharesDirectory(existing, candidate))
                    throw conflict("该实际服务器的安装目录已接入，或与已接入目录互相包含，请选择已有实例或独立目录。");
                if (sharesDatabase(existing, candidate))
                    throw conflict("该实际元数据库已被 " + text(existing, "name") + " 接入；首版不允许不同环境共享元数据库。");
            }
    }

    static boolean distinctBuiltinHosts(Map<String, Object> a, Map<String, Object> b) {
        for (var endpoint : List.of(a, b)) {
            if (!"builtin".equals(endpoint.get("dbMode")) || !bool(endpoint, "databaseRouteVerified")
                    || !bool(endpoint, "privateMysql") || text(endpoint, "databaseService").isBlank()
                    || text(endpoint, "composeProject").isBlank() || text(endpoint, "machineIdentity").isBlank()
                    || text(endpoint, "hostIdentity").isBlank() || text(endpoint, "hostIdentity").startsWith("machine:")
                    || !text(endpoint, "readOnlyReason").isBlank()) return false;
        }
        return !a.get("machineIdentity").equals(b.get("machineIdentity"))
                && !a.get("hostIdentity").equals(b.get("hostIdentity"));
    }

    private boolean separateInstall(Map<String, Object> existing, Map<String, Object> target) {
        // A registered deployment may share a host only through its saved, locked connection.
        return bool(target, "checkIndependentInstall") && !text(target, "peerProject").isBlank()
                && samePhysicalHost(existing, target)
                && !vacant(existing) && !isLocked(text(existing, "id"))
                && !text(existing, "composeProject").isBlank() && !text(existing, "path").isBlank()
                && !sharesDirectory(existing, target) && !text(existing, "port").equals(text(target, "port"))
                && !text(existing, "composeProject").equals(ExecutionService.independentProject(target));
    }

    private boolean independentBuiltinDatabases(Map<String, Object> a, Map<String, Object> b) {
        if (distinctBuiltinHosts(a, b)) return true;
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
        if (distinctBuiltinHosts(a, b)) return false;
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
                && store.taskIndex().stream().anyMatch(task -> id.equals(text(task, "targetId"))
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

    // A read-only summary from the last inspection. Mutations re-inspect under the task lock.
    private Map<String, Object> instanceView(Map<String, Object> instance) {
        var view = publicRecord(instance);
        if (!vacant(instance)) view.put("operationLimits", operationLimits(instance));
        return view;
    }

    static Map<String, String> operationLimits(Map<String, Object> instance) {
        var limits = new LinkedHashMap<String, String>();
        if (map(instance, "connectionProfile").isEmpty() && text(instance, "databaseIdentity").isBlank()) {
            String detail = switch (text(instance, "status")) {
                case "状态待确认" -> "请先在任务中心核查中断的任务，确认现场状态。";
                case "待安装" -> "安装尚未完成，请在任务详情查看进度。";
                default -> "部署信息不完整，请先查看最近一次任务，再到连接设置验证实例。";
            };
            return Map.of("backup", detail, "deployment", detail, "sameHost", detail);
        }
        String scope = ExecutionService.backupScopeIssue(instance);
        if (!scope.isEmpty()) limits.put("backup", scope);
        String deployment = ComposeManager.deploymentIssue(instance);
        if (!deployment.isEmpty()) limits.put("deployment", deployment);
        if (text(instance, "version").matches("v?2[.].*")) {
            if ("external".equals(text(instance, "dbMode"))) limits.put("migration", sameHostSourceIssue(instance));
            String sameHost = sameHostSourceIssue(instance);
            if (!sameHost.isBlank()) limits.put("sameHost", sameHost);
        }
        return limits;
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
        if (!"pending_acceptance".equals(text(task, "state"))) throw conflict("该任务当前无需重新核验。");
        if (adminOperations.contains(text(task, "targetId")))
            throw conflict("目标实例正在验证管理员账号，请稍后重试。");
        if (store.taskIndex().stream().anyMatch(item -> "uninstall".equals(text(item, "kind"))
                && ACTIVE.contains(text(item, "state")) && text(task, "targetId").equals(text(item, "targetId"))))
            throw conflict("该实例正在处理卸载任务。");
    }

    private static String instanceEnvironment(Map<String, Object> instance) {
        String value = text(instance, "environment");
        return INSTANCE_ENVIRONMENTS.contains(value) ? value : text(instance, "tag");
    }

    private void requireEnvironment(String value) {
        if (!INSTANCE_ENVIRONMENTS.contains(value)) throw bad("请选择生产、预发布、测试或开发环境。");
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

    static boolean pauseAllAutomation(Map<String, Object> command) {
        return "automation".equals(command.get("kind"))
                && command.get("selectedJobs") instanceof List<?> jobs && jobs.isEmpty();
    }

    private static String label(String kind, Map<String, Object> command) {
        if ("automation".equals(kind) && command.get("selectedJobs") instanceof List<?>)
            return pauseAllAutomation(command) ? "暂停全部自动任务" : "恢复所选自动任务";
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
                        "管理自动任务",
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
