package com.dataease.migration.service;

import com.dataease.migration.model.DatabaseConnection;
import com.dataease.migration.model.DatabaseInfo;
import com.dataease.migration.model.MigrationRequest;
import com.dataease.migration.model.ServerInfo;
import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.operations.media.ArchiveSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.datasource.init.ScriptStatementFailedException;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.sql.SQLException;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 编排一次完整的 V2 到 V3 迁移。
 *
 * <p>源端和目标端各自判断为本地文件访问或 SSH 访问，文件传输完成后再依次执行数据库复制、
 * 通用升级、插件升级和同步管理专项升级。这个顺序不能交换：后续步骤依赖前一步创建的 V3 表结构，
 * 且任一步失败都应阻止尚未开始的后续转换。</p>
 */
@Service
public class MigrationService {
    public enum Phase {
        RESOURCES("迁移资源文件", 55),
        DATABASE("迁移数据库", 63),
        SCHEMA("转换 V3 数据库结构", 72),
        PLUGINS("迁移插件", 79),
        SYNC("转换数据同步任务", 83),
        ENGINE("重绑定数据引擎并核对数据", 87);

        private final String title;
        private final int milestone;

        Phase(String title, int milestone) {
            this.title = title;
            this.milestone = milestone;
        }

        public String title() { return title; }
        public int milestone() { return milestone; }
    }
    private static final Logger LOGGER = LoggerFactory.getLogger(MigrationService.class);
    private static final String FILE_ARCHIVE_PREFIX = "/tmp/dataease-files-";
    private static final String SYNC_TASK_LOG_DIRECTORY = "logs/sync-task/task-handler-log";
    /**
     * 按实际存在情况打包 V2 资源目录。已导入的 Excel 数据随数据库迁移。
     */
    private static final String[] DATA_DIRECTORIES = {
            "i18n", "font", "exportData", "map", "geo", "appearance", "static-resource"
    };

    private final SshCommandExecutor ssh;
    private final DataEaseVersionValidator dataEaseVersionValidator;
    private final JdbcDatabaseMigrator databaseMigrator;
    private final TargetDatabaseUpgradeService targetDatabaseUpgradeService;
    private final PluginMigrationService pluginMigrationService;
    private final SyncManagementMigrationService syncManagementMigrationService;
    private final Executor migrationExecutor;
    private final boolean copySyncTaskLogs;
    private final Map<String, MigrationJob> jobs = new ConcurrentHashMap<>();

    public MigrationService(SshCommandExecutor ssh, DataEaseVersionValidator dataEaseVersionValidator,
                            JdbcDatabaseMigrator databaseMigrator,
                            TargetDatabaseUpgradeService targetDatabaseUpgradeService,
                            PluginMigrationService pluginMigrationService,
                            SyncManagementMigrationService syncManagementMigrationService,
                            @Qualifier("migrationExecutor") Executor migrationExecutor,
                            @Value("${migration.files.copy-sync-task-logs:false}") boolean copySyncTaskLogs) {
        this.ssh = ssh;
        this.dataEaseVersionValidator = dataEaseVersionValidator;
        this.databaseMigrator = databaseMigrator;
        this.targetDatabaseUpgradeService = targetDatabaseUpgradeService;
        this.pluginMigrationService = pluginMigrationService;
        this.syncManagementMigrationService = syncManagementMigrationService;
        this.migrationExecutor = migrationExecutor;
        this.copySyncTaskLogs = copySyncTaskLogs;
        LOGGER.info("同步任务物理日志复制默认{}；可在页面勾选“复制同步任务日志”或使用 --migration.files.copy-sync-task-logs=true 覆盖。",
                copySyncTaskLogs ? "启用" : "关闭");
    }

    public String start(MigrationRequest request) {
        validateRequest(request);
        String id = UUID.randomUUID().toString();
        MigrationJob job = new MigrationJob();
        jobs.put(id, job);
        migrationExecutor.execute(() -> runMigration(request, job, id, phase -> {}, () -> {}, false));
        return id;
    }

    public void execute(MigrationRequest request, MigrationJob job, Consumer<Phase> progress,
            BeforeResourceCopy beforeResourceCopy) throws Exception {
        execute(request, job, progress, beforeResourceCopy, false);
    }

    public void executeWithSchedulingGuard(MigrationRequest request, MigrationJob job, Consumer<Phase> progress,
            BeforeResourceCopy beforeResourceCopy) throws Exception {
        execute(request, job, progress, beforeResourceCopy, true);
    }

    private void execute(MigrationRequest request, MigrationJob job, Consumer<Phase> progress,
            BeforeResourceCopy beforeResourceCopy, boolean guardedScheduling) throws Exception {
        validateRequest(request);
        runMigration(request, job, UUID.randomUUID().toString(), progress, beforeResourceCopy, guardedScheduling);
        if (!job.isSucceeded()) {
            if (job.failure() instanceof Exception failure) throw failure;
            throw new IllegalStateException("迁移引擎未返回完成结果。", job.failure());
        }
    }

    @FunctionalInterface
    public interface BeforeResourceCopy {
        void run() throws Exception;
    }

    private void validateRequest(MigrationRequest request) {
        if (request == null || request.sourceServer() == null || request.targetServer() == null
                || request.sourceDatabase() == null || request.targetDatabase() == null) {
            throw new IllegalArgumentException("迁移必须填写两端服务器与数据库配置");
        }
        validateServer(request.sourceServer(), "DataEase 2.0");
        validateServer(request.targetServer(), "DataEase 3.0");
        DatabaseConnection sourceDatabase = DatabaseConnection.fromJdbcUrl(request.sourceDatabase().jdbcUrl());
        DatabaseConnection targetDatabase = DatabaseConnection.fromJdbcUrl(request.targetDatabase().jdbcUrl());
        if (sameDatabase(sourceDatabase, targetDatabase)) {
            throw new IllegalArgumentException("源数据库和目标数据库不能相同，目标库会被删除并重建");
        }
        ServerInfo a=request.sourceServer(), b=request.targetServer();
        if (a.host().equalsIgnoreCase(b.host()) || isLocalServer(a) && isLocalServer(b)) {
            Path x=Path.of(a.installPath()).normalize(), y=Path.of(b.installPath()).normalize();
            if(x.startsWith(y)||y.startsWith(x)) throw new IllegalArgumentException("同机源与目标安装目录不能相同或互相包含");
        }
    }

    public MigrationJob getJob(String id) {
        MigrationJob job = jobs.get(id);
        if (job == null) {
            throw new IllegalArgumentException("迁移任务不存在或已过期");
        }
        return job;
    }

    private void runMigration(MigrationRequest request, MigrationJob job, String id, Consumer<Phase> progress,
            BeforeResourceCopy beforeResourceCopy, boolean guardedScheduling) {
        Path localFiles = null;
        String remoteFiles = FILE_ARCHIVE_PREFIX + id + ".tar.gz";
        String currentStage = "初始化迁移任务";
        boolean succeeded = false;
        long taskStartedNanos = System.nanoTime();
        long stageStartedNanos;
        try {
            job.log("开始完整迁移任务；源端和目标端将分别自动选择本地文件访问或 SSH 访问。");
            currentStage = "数据库兼容预检";
            validateSchemas(request.sourceDatabase(), request.targetDatabase());
            localFiles = Files.createTempFile("dataease-files-", ".tar.gz");

            currentStage = Phase.RESOURCES.title();
            progress.accept(Phase.RESOURCES);
            stageStartedNanos = System.nanoTime();
            migrateFiles(request, remoteFiles, localFiles, job, beforeResourceCopy);
            logElapsed(job, currentStage, stageStartedNanos);

            currentStage = Phase.DATABASE.title();
            progress.accept(Phase.DATABASE);
            stageStartedNanos = System.nanoTime();
            migrateDatabase(request, job);
            logElapsed(job, currentStage, stageStartedNanos);
            // 先完成通用 V3 表结构升级，再写入通用插件，最后执行依赖 V3/JPA 字段的同步管理专项迁移。
            currentStage = Phase.SCHEMA.title();
            progress.accept(Phase.SCHEMA);
            stageStartedNanos = System.nanoTime();
            targetDatabaseUpgradeService.execute(request.targetDatabase(), job);
            logElapsed(job, currentStage, stageStartedNanos);
            currentStage = Phase.PLUGINS.title();
            progress.accept(Phase.PLUGINS);
            stageStartedNanos = System.nanoTime();
            String targetInstallPath = request.targetServer().installPath();
            pluginMigrationService.updatePlugins(request.targetDatabase(), targetInstallPath, job);
            logElapsed(job, currentStage, stageStartedNanos);
            currentStage = Phase.SYNC.title();
            progress.accept(Phase.SYNC);
            stageStartedNanos = System.nanoTime();
            syncManagementMigrationService.execute(request.targetDatabase(), targetInstallPath, job, guardedScheduling);
            logElapsed(job, currentStage, stageStartedNanos);
            job.log("完整迁移完成，总耗时：" + formatElapsed(taskStartedNanos) + "。");
            succeeded = true;
        } catch (Exception e) {
            var diagnostic = describeFailure(currentStage, e);
            // Preserve the cause for interruption handling, but never log SQL, file paths or connection details.
            job.fail(diagnostic.asFailure(e));
            job.log(currentStage + " · " + diagnostic.retainedMessage());
            LOGGER.error("迁移任务 {} 在阶段 [{}] 失败，{}", id, currentStage, diagnostic.retainedMessage());
        } finally {
            cleanup(request.sourceServer(), remoteFiles, job);
            cleanup(request.targetServer(), remoteFiles, job);
            deleteQuietly(localFiles);
            job.complete(succeeded);
        }
    }

    /**
     * 文件迁移固定经过迁移程序所在机器的临时归档，从而用同一流程覆盖本地→本地、本地→远程、
     * 远程→本地和远程→远程四种组合；只有文件访问方式不同，迁移内容保持一致。
     */
    public void validateSchemas(DatabaseInfo source, DatabaseInfo target) throws SQLException {
        targetDatabaseUpgradeService.validateSourceAndTarget(source, target);
        syncManagementMigrationService.validateSource(source);
    }

    public void validateSourcePlugins(java.sql.Connection source, String targetInstallPath) throws SQLException {
        pluginMigrationService.validateSourcePlugins(source, targetInstallPath);
    }

    public void validateDependencies(String targetInstallPath) {
        pluginMigrationService.validateBundledPlugins(targetInstallPath);
    }

    private void migrateFiles(MigrationRequest request, String remoteArchive, Path localArchive,
                              MigrationJob job, BeforeResourceCopy beforeResourceCopy) throws Exception {
        ServerInfo source = request.sourceServer();
        ServerInfo target = request.targetServer();
        validateDependencies(target.installPath());
        boolean copySyncTaskLogs = request.copySyncTaskLogs() || this.copySyncTaskLogs;
        dataEaseVersionValidator.validate(source, job);
        job.log("开始迁移文件：i18n、font、exportData、map、geo、appearance、static-resource 及插件。");
        String sourceDataDirectory = source.installPath() + "/data";
        boolean sourceLocal = isLocalServer(source);
        boolean targetLocal = isLocalServer(target);
        long stepStartedNanos = System.nanoTime();
        if (sourceLocal) {
            job.log("源端地址 " + source.host() + " 属于本机，直接读取本地安装目录，不建立 SSH 连接。");
            executeLocal(buildFileArchiveCommand(sourceDataDirectory, localArchive.toString()), job);
            job.log("本地文件归档完成，大小：" + formatBytes(Files.size(localArchive))
                    + "，耗时：" + formatElapsed(stepStartedNanos) + "。");
        } else {
            ssh.execute(source, buildFileArchiveCommand(sourceDataDirectory, remoteArchive), job);
            logElapsed(job, "源端文件归档", stepStartedNanos);
            job.log("正在从 DataEase 2.0 服务器下载文件归档。");
            stepStartedNanos = System.nanoTime();
            ssh.download(source, remoteArchive, localArchive);
            job.log("文件归档下载完成，大小：" + formatBytes(Files.size(localArchive))
                    + "，耗时：" + formatElapsed(stepStartedNanos) + "。");
        }

        beforeResourceCopy.run();
        if (targetLocal) {
            job.log("目标端地址 " + target.host() + " 属于本机，直接写入本地安装目录，不建立 SSH 连接。");
            stepStartedNanos = System.nanoTime();
            extractArchiveLocally(target.installPath() + "/data", localArchive, Set.of(DATA_DIRECTORIES), job);
            logElapsed(job, "目标端本地文件解压", stepStartedNanos);
            stepStartedNanos = System.nanoTime();
            copyPluginsLocally(target, job);
            logElapsed(job, "本地插件文件复制", stepStartedNanos);
        } else {
            job.log("正在上传文件归档到 DataEase 3.0 服务器。");
            stepStartedNanos = System.nanoTime();
            ssh.upload(target, localArchive, remoteArchive);
            logElapsed(job, "目标端文件归档上传", stepStartedNanos);
            stepStartedNanos = System.nanoTime();
            ssh.execute(target, "mkdir -p " + ShellEscaper.quote(target.installPath() + "/data")
                    + " && tar -C " + ShellEscaper.quote(target.installPath() + "/data")
                    + " -xzf " + ShellEscaper.quote(remoteArchive), job);
            logElapsed(job, "目标端文件解压", stepStartedNanos);
            String targetPluginDirectory = target.installPath() + "/data/plugin";
            ssh.execute(target, "mkdir -p " + ShellEscaper.quote(targetPluginDirectory), job);
            stepStartedNanos = System.nanoTime();
            for (Path pluginJar : pluginMigrationService.pluginJars()) {
                String targetPlugin = targetPluginDirectory + "/" + pluginJar.getFileName();
                job.log("正在上传插件：" + pluginJar.getFileName() + "。");
                ssh.upload(target, pluginJar, targetPlugin);
            }
            logElapsed(job, "插件文件上传", stepStartedNanos);
        }
        if (copySyncTaskLogs) {
            migrateSyncTaskLogs(source, target, remoteArchive, localArchive, sourceLocal, targetLocal, job);
        } else {
            job.log("未启用同步任务日志复制，跳过 " + SYNC_TASK_LOG_DIRECTORY
                    + "；可在页面勾选“复制同步任务日志”或设置 --migration.files.copy-sync-task-logs=true 开启。");
        }
        job.log("文件迁移完成。");
    }

    /**
     * 同步任务物理日志可能远大于业务附件，因此默认不迁移，并在开关启用时使用独立归档步骤。
     * 此时主数据归档已经完成解压，可以安全复用临时文件路径，避免同时保留两份大归档占满磁盘。
     */
    private void migrateSyncTaskLogs(ServerInfo source, ServerInfo target, String remoteArchive, Path localArchive,
                                     boolean sourceLocal, boolean targetLocal, MigrationJob job) throws Exception {
        job.log("开始迁移同步任务日志：" + SYNC_TASK_LOG_DIRECTORY + "。");
        long stepStartedNanos = System.nanoTime();
        String sourceArchive = sourceLocal ? localArchive.toString() : remoteArchive;
        String archiveCommand = buildSyncTaskLogArchiveCommand(source.installPath(), sourceArchive);
        if (sourceLocal) {
            executeLocal(archiveCommand, job);
        } else {
            ssh.execute(source, archiveCommand, job);
            ssh.download(source, remoteArchive, localArchive);
        }
        job.log("同步任务日志归档准备完成，大小：" + formatBytes(Files.size(localArchive))
                + "，耗时：" + formatElapsed(stepStartedNanos) + "。");

        String targetLogParent = target.installPath() + "/logs/sync-task";
        stepStartedNanos = System.nanoTime();
        if (targetLocal) {
            extractArchiveLocally(targetLogParent, localArchive, Set.of("task-handler-log"), job);
        } else {
            ssh.upload(target, localArchive, remoteArchive);
            ssh.execute(target, "mkdir -p " + ShellEscaper.quote(targetLogParent)
                    + " && tar -C " + ShellEscaper.quote(targetLogParent)
                    + " -xzf " + ShellEscaper.quote(remoteArchive), job);
        }
        logElapsed(job, "同步任务日志目标端合并", stepStartedNanos);
        job.log("同步任务日志迁移完成。");
    }

    private void extractArchiveLocally(String directory, Path archive, Set<String> allowed, MigrationJob job)
            throws Exception {
        if ("true".equals(System.getenv("OPERATIONS_LOCAL_HOST"))) {
            ArchiveSupport.mergeResources(archive, Path.of(directory), allowed);
            return;
        }
        executeLocal("mkdir -p " + ShellEscaper.quote(directory) + " && tar -C " + ShellEscaper.quote(directory)
                + " -xzf " + ShellEscaper.quote(archive.toString()), job);
    }

    private void copyPluginsLocally(ServerInfo target, MigrationJob job) throws Exception {
        Path targetPluginDirectory = Path.of(target.installPath(), "data", "plugin");
        Files.createDirectories(targetPluginDirectory);
        for (Path pluginJar : pluginMigrationService.pluginJars()) {
            Path targetPlugin = targetPluginDirectory.resolve(pluginJar.getFileName());
            job.log("正在复制本地插件：" + pluginJar.getFileName() + "。");
            Files.copy(pluginJar, targetPlugin, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * 本地分支与 SSH 分支复用同一套归档命令及错误分类。
     * 显式使用 /bin/sh 是为了让命令语法在支持的 macOS/Linux 环境中保持一致。
     */
    private void executeLocal(String command, MigrationJob job) throws Exception {
        Process process = new ProcessBuilder("/bin/sh", "-c", command)
                .redirectErrorStream(true)
                .start();
        var diagnostics = new CommandFailure.Output();
        try (var reader = process.inputReader(StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("跳过不存在的")) job.log(line);
                else diagnostics.inspect(line);
            }
        }
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw diagnostics.failure(false, exitCode);
        }
    }

    /**
     * 构造源端归档命令。使用 shell 位置参数只把真实存在的目录传给 tar：
     * 一方面兼容没有 i18n、appearance 等可选目录的 V2 环境，另一方面所有路径都经过引用处理，
     * 避免安装路径包含空格或特殊字符时被错误拆分。如果所有候选目录都不存在，则判定源安装目录
     * 无效或不完整并中止，不能用空归档伪装成文件迁移成功。
     */
    static String buildFileArchiveCommand(String sourceDataDirectory, String remoteArchive) {
        String directories = String.join(" ", Arrays.stream(DATA_DIRECTORIES)
                .map(ShellEscaper::quote)
                .toList());
        return "cd " + ShellEscaper.quote(sourceDataDirectory) + " || exit 1; "
                + "set --; "
                + "for directory in " + directories + "; do "
                + "if [ -d \"$directory\" ]; then set -- \"$@\" \"$directory\"; "
                + "else echo \"跳过不存在的数据目录：$directory\"; fi; "
                + "done; "
                + "if [ \"$#\" -eq 0 ]; then "
                + "echo \"未找到任何可迁移的 DataEase 2.0 数据目录\" >&2; exit 1; fi; "
                + "tar -czf " + ShellEscaper.quote(remoteArchive) + " \"$@\""
                + " && test -s " + ShellEscaper.quote(remoteArchive);
    }

    static String buildSyncTaskLogArchiveCommand(String sourceInstallPath, String archive) {
        String sourceLogParent = sourceInstallPath + "/logs/sync-task";
        String sourceLogDirectory = sourceInstallPath + "/" + SYNC_TASK_LOG_DIRECTORY;
        return "if [ -d " + ShellEscaper.quote(sourceLogDirectory) + " ]; then "
                + "tar -C " + ShellEscaper.quote(sourceLogParent) + " -czf " + ShellEscaper.quote(archive)
                + " task-handler-log; "
                + "else echo '跳过不存在的同步任务日志目录'; "
                + "tar -czf " + ShellEscaper.quote(archive) + " -T /dev/null; fi"
                + " && test -s " + ShellEscaper.quote(archive);
    }

    /**
     * SSH 字段采用条件校验：本地地址不建立 SSH 连接，可留空；远程地址必须提供完整连接信息。
     * 安装目录在两种模式下都会进入 shell 命令，因此无论本地或远程都先执行同一套路径校验。
     */
    private static void validateServer(ServerInfo server, String productName) {
        if (server.host() == null || server.host().isBlank()) {
            throw new IllegalArgumentException(productName + " 服务器 IP 不能为空");
        }
        validateLinuxInstallPath(server.installPath(), productName);
        if (isLocalServer(server)) {
            return;
        }
        if (server.port() < 1 || server.port() > 65535) {
            throw new IllegalArgumentException(productName + " SSH 端口必须介于 1 到 65535");
        }
        if (server.username() == null || server.username().isBlank()) {
            throw new IllegalArgumentException(productName + " 远程地址必须填写 SSH 用户名");
        }
        if ((server.password() == null || server.password().isBlank()) && (server.privateKey() == null || server.privateKey().isBlank())) {
            throw new IllegalArgumentException(productName + " 远程地址必须填写 SSH 密码或私钥");
        }
    }

    /**
     * localhost、环回地址以及绑定在当前机器网卡上的地址都视为本地地址。域名解析失败时按远程地址处理，
     * 后续会按远程服务器规则校验 SSH 配置，避免误将不可识别的主机当成本地文件系统。
     */
    public static boolean isLocalServer(ServerInfo server) {
        return !"ssh".equals(server.connectionMode()) && isLocalHost(server.host());
    }

    public static boolean isLocalHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String normalized = host.trim();
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        if ("localhost".equalsIgnoreCase(normalized) || "localhost.".equalsIgnoreCase(normalized)) {
            return true;
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(normalized)) {
                if (address.isLoopbackAddress()
                        || (!address.isAnyLocalAddress() && NetworkInterface.getByInetAddress(address) != null)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // 无法解析或读取本机网卡时按远程地址处理。
        }
        return false;
    }

    /**
     * 比较源/目标是否明确指向同一库。除主机名文本比较外还比较解析后的地址，避免 localhost 与
     * 127.0.0.1 这类别名绕过删除保护；解析失败时保守退回文本比较，实际连接错误仍由数据库阶段报告。
     */
    static boolean sameDatabase(DatabaseConnection source, DatabaseConnection target) {
        if (source.port() != target.port() || !source.database().equals(target.database())) {
            return false;
        }
        if (source.host().equalsIgnoreCase(target.host())) {
            return true;
        }
        try {
            InetAddress[] sourceAddresses = InetAddress.getAllByName(source.host());
            InetAddress[] targetAddresses = InetAddress.getAllByName(target.host());
            return Arrays.stream(sourceAddresses)
                    .anyMatch(sourceAddress -> Arrays.stream(targetAddresses).anyMatch(sourceAddress::equals));
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 校验 DataEase 安装目录使用无歧义的 Linux/macOS 绝对路径。
     */
    private static void validateLinuxInstallPath(String installPath, String productName) {
        if (installPath == null || installPath.isBlank()) {
            throw new IllegalArgumentException(productName + " 安装目录不能为空");
        }
        boolean containsRelativeSegment = Arrays.stream(installPath.split("/", -1))
                .anyMatch(segment -> ".".equals(segment) || "..".equals(segment));
        boolean containsControlCharacter = installPath.chars().anyMatch(Character::isISOControl);
        if ("/".equals(installPath) || !installPath.startsWith("/") || installPath.contains("\\")
                || containsRelativeSegment || containsControlCharacter) {
            throw new IllegalArgumentException(productName + " 安装目录必须是非根目录的规范 Linux 绝对路径");
        }
    }

    private void migrateDatabase(MigrationRequest request, MigrationJob job) throws Exception {
        job.log("开始迁移数据库。");
        databaseMigrator.migrate(request.sourceDatabase(), request.targetDatabase(), job);
        job.log("数据库迁移完成。");
    }

    private void cleanup(ServerInfo server, String remoteFiles, MigrationJob job) {
        // 本地归档由 deleteQuietly 负责；只有远程分支会在服务器 /tmp 中创建同名文件。
        if (isLocalServer(server)) {
            return;
        }
        try {
            ssh.execute(server, "rm -f " + ShellEscaper.quote(remoteFiles), job);
        } catch (Exception e) {
            var diagnostic = OperationDiagnostic.find(e);
            job.log("清理远端临时文件失败。" + (diagnostic == null ? "请核对临时目录权限。" : diagnostic.retainedMessage()));
        }
    }

    private static OperationDiagnostic describeFailure(String stage, Exception error) {
        var detail = OperationDiagnostic.find(error);
        if (error instanceof ScriptStatementFailedException script) {
            // Do not retain raw SQL or driver messages. Only extract a simple DDL identifier pair.
            var ordinal = java.util.regex.Pattern.compile("statement #([0-9]{1,8})\\b")
                    .matcher(java.util.Objects.toString(script.getMessage(), ""));
            String check = (stage.equals(Phase.SYNC.title()) ? "同步管理转换脚本" : "V3 结构升级脚本")
                    + (ordinal.find() ? "第 " + ordinal.group(1) + " 条语句" : "");
            String reason = detail == null ? "目标库执行升级语句失败。" : detail.reason();
            String advice = detail == null ? "核对目标库表结构、升级记录和执行权限。" : detail.advice();
            if (script.getCause() instanceof java.sql.SQLException sql && sql.getErrorCode() == 1060) {
                var column = java.util.regex.Pattern.compile(
                        "(?i):\\s*ALTER\\s+TABLE\\s+`?([a-z_][a-z0-9_]{0,63})`?\\s+ADD\\s+(?:COLUMN\\s+)?`?([a-z_][a-z0-9_]{0,63})`?\\s+")
                        .matcher(java.util.Objects.toString(script.getMessage(), ""));
                if (column.find()) {
                    reason = "目标表 " + column.group(1) + " 的字段 " + column.group(2) + " 已存在。";
                    if (stage.equals(Phase.SCHEMA.title())) {
                        advice = "V3 正在转换从 V2 复制的表。请先核对 V2 中该字段的定义及变更记录，再检查升级脚本是否重复添加。请勿直接删除业务字段。";
                    }
                }
            }
            return new OperationDiagnostic(stage, reason, advice, detail == null ? "" : detail.code(), true, check);
        }
        if (detail != null) return detail;
        String message = java.util.Objects.toString(error.getMessage(), "");
        if (message.startsWith("插件名称或模块存在冲突数据"))
            return new OperationDiagnostic("迁移插件", "同一插件名称或模块匹配到多条登记记录。",
                    "核对 V2 插件清单和 xpack_plugin 表中的重复登记。", "");
        if (message.startsWith("V3升级脚本"))
            return new OperationDiagnostic(stage, "无法读取或解析内置 V3 升级脚本。",
                    "检查运维中心发行包是否完整。", "");
        if (message.equals("dataease最低版本为v2.10.26") || message.equals("源端Compose包含多个DataEase应用"))
            return new OperationDiagnostic("核对 V2 版本", "未识别到唯一且受支持的 V2 应用镜像。",
                    "核对源端 Compose 中的 DataEase 应用及镜像标签，最低支持 v2.10.26。", "");
        String advice = stage.equals(Phase.RESOURCES.title()) ? "按上条进度核对 V2 归档、临时区容量或 V3 解压权限。"
                : stage.equals(Phase.PLUGINS.title()) ? "检查发行包中的 V3 插件文件和目标库的插件登记。"
                : stage.equals(Phase.SYNC.title()) ? "核对同步管理表结构和同步任务参数。"
                : stage.equals(Phase.SCHEMA.title()) ? "对照 V3 升级脚本与目标库结构，查看该时间段的 MySQL 错误日志。"
                : "检查两端 MySQL 连接、元数据库表结构和读写权限。";
        return new OperationDiagnostic(stage, "该步骤未完成，未识别到更具体的错误。", advice,
                error.getClass().getSimpleName());
    }

    private void logElapsed(MigrationJob job, String operation, long startedNanos) {
        job.log(operation + "耗时：" + formatElapsed(startedNanos) + "。");
    }

    private String formatElapsed(long startedNanos) {
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        if (elapsedMillis < 1_000) {
            return elapsedMillis + " 毫秒";
        }
        return String.format(Locale.ROOT, "%.2f 秒", elapsedMillis / 1_000.0);
    }

    private String formatBytes(long bytes) {
        if (bytes < 1_024) {
            return bytes + " B";
        }
        if (bytes < 1_024L * 1_024L) {
            return String.format(Locale.ROOT, "%.2f KiB", bytes / 1_024.0);
        }
        if (bytes < 1_024L * 1_024L * 1_024L) {
            return String.format(Locale.ROOT, "%.2f MiB", bytes / (1_024.0 * 1_024.0));
        }
        return String.format(Locale.ROOT, "%.2f GiB", bytes / (1_024.0 * 1_024.0 * 1_024.0));
    }

    private void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (Exception ignored) {
            // 任务结果不应被临时文件清理失败覆盖；操作系统会继续按策略清理临时目录。
        }
    }
}
