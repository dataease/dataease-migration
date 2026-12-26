package com.dataease.migration.operations.exec;

import static com.dataease.migration.operations.exec.HostCommands.*;

import com.dataease.migration.model.*;
import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.operations.core.OperationsApiException;
import com.dataease.migration.operations.media.*;
import com.dataease.migration.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import java.util.function.Consumer;

@Service
public class ExecutionService {
    public static final String NO_PLUGIN_REGISTRY_DETAIL = "按本次操作的插件覆盖范围，此环境未启用插件登记模块";
    private static final Set<String> PREVIOUS_DECTL_SHA256 = Set.of(
            "f92cfd957be02cd72b554c0b98171b6c4319830015ac433cb920ad5ff3535f09",
            "af4ba769a8ce4fb76041873f06c20e63a6d91cba0069b629b3903d36d90c8585",
            "f2d24e99df328b6a33573b50fbb5e59d34ba6873222daf1d369bbe2854d1f737",
            "60bb77aaddd69959248a1001a7f3a720bd67877edab1cf41b0809fca6e5ad9ca",
            "bd023afb975e592bbcfc58b601ddc7ed8b702260a678f42db7915af9b00dba2b",
            "9c2ed6c886ba537d33b5b66f3d16d2bfc31d327ae57cdb1af7fd93fb1f449a66",
            "497984b0971481b7a75ad0f9006e1a2bc94df98de77109a7ff6d0d2c74312deb",
            "51160d230ba4201a52eff4ea6a6a9be7f878c032c108c842ad93a389c9922100",
            "8df914404ee559430e394fd4085b885aea79afe49bc54f3b717a50efaa850cc6",
            "2546e123d8307c65c7055c3231c8081bc89d53d89053d9a6be3b9c6e070eaa94",
            "7f4fe3a3df3047deb629775eb8c3917041c51e80e93bb8c0b285291ec6153ebe",
            "9ee7407bb3dcdd81e66c546d2e1a52a8e198553c0b4ac12b634731034d0ee11f");
    public static final class AutomationUpdateFailure extends IllegalStateException {
        private final boolean paused;
        AutomationUpdateFailure(boolean paused) {
            super(paused ? "授权核验失败，已撤销授权并确认后续调度暂停。请检查已执行的任务。"
                    : "授权结果待核实，自动任务可能仍在运行。请核查执行状态。");
            this.paused = paused;
        }
        public boolean paused() { return paused; }
    }

    public record Inspection(Map<String, Object> instance, Map<String, String> credentials) {}

    private final AutomationManager automation;

    public SshCommandExecutor.CommandScope commandScope() {
        return host.commandScope();
    }

    public Map<String, Object> automation(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        try (var scope = commandScope()) {
            return automation.inventory(instance, credentials);
        }
    }

    public void checkAutomationPause(Map<String, Object> instance, String snapshot) {
        automation.checkPause(instance, snapshot);
    }

    public Map<String, Object> pauseAutomation(Map<String, Object> instance, Map<String, String> credentials,
            String snapshot, Runnable beforeWrite, java.util.function.IntConsumer onSuspended) throws Exception {
        return automation.pause(instance, credentials, snapshot, beforeWrite, onSuspended);
    }

    public Map<String, Object> updateAutomation(Map<String, Object> instance, Map<String, String> credentials,
            String snapshot, List<String> selected, Consumer<String> progress, Runnable beforeWrite) throws Exception {
        return automation.apply(instance, credentials, snapshot, selected, progress, beforeWrite);
    }

    private final HostCommands host;
    private final ComposeManager compose;
    private final BackupService backups;
    private final MigrationService migration;
    private final MediaService media;
    private final ObjectMapper json;
    private final DatabaseArchive database;

    public ExecutionService(
            HostCommands host,
            ComposeManager compose,
            BackupService backups,
            MigrationService migration,
            MediaService media,
            ObjectMapper json, DatabaseArchive database) {
        this.host = host;
        this.compose = compose;
        this.backups = backups;
        this.migration = migration;
        this.media = media;
        this.json = json; this.database = database;
        this.automation = new AutomationManager(host, compose, json, database);
    }

    public Inspection inspectForRegistration(Map<String,Object> draft, Map<String,String> credentials) throws Exception {
        var registration = new LinkedHashMap<>(draft);
        registration.put("_adoption", true);
        var result = inspectDeployment(registration, credentials);
        if (Boolean.TRUE.equals(result.instance().get("entryRequired"))) return result;
        compose.verifyProxy(result.instance(), result.credentials());
        if (!text(result.instance(), "readOnlyReason", "").isBlank()) return result;
        try {
            return OperationDiagnostic.at("核对 DataEase 元数据库", databaseCheck(result.instance()),
                    () -> inspectDatabase(result.instance(), result.credentials(), null));
        } catch (Exception failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause())
                if (cause instanceof ComposeManager.AmbiguousNetwork) {
                    result.instance().put("readOnlyReason", cause.getMessage());
                    result.instance().remove("databaseIdentity");
                    return result;
                }
            throw failure;
        }
    }

    public Inspection inspect(Map<String, Object> draft, Map<String, String> credentials)
            throws Exception {
        var deployment = inspectDeployment(draft, credentials);
        if (!text(deployment.instance(), "readOnlyReason", "").isBlank())
            throw new IllegalArgumentException(text(deployment.instance(), "readOnlyReason", ""));
        return OperationDiagnostic.at("核对 DataEase 元数据库", databaseCheck(deployment.instance()),
                () -> inspectDatabase(deployment.instance(), deployment.credentials(), null));
    }

    /** Health checks must be able to report a database outage after identifying the deployment. */
    public Inspection inspectDeployment(Map<String, Object> draft, Map<String, String> credentials)
            throws Exception {
        requireHostAccess(draft);
        Map<String, String> secrets = new LinkedHashMap<>(credentials);
        return new Inspection(compose.inspect(draft, secrets), secrets);
    }

    private static String databaseCheck(Map<String, Object> instance) {
        return ComposeManager.usesPrivateMysql(instance)
                ? "local".equals(instance.get("connection")) ? "通过本机容器网络访问内置 MySQL" : "通过实例 SSH 转发访问内置 MySQL"
                : "从运维中心所在主机或容器连接 MySQL 地址和端口";
    }

    private Inspection inspectDatabase(Map<String, Object> i, Map<String, String> secrets,
            ComposeManager.DatabaseContainer container) throws Exception {
        if (text(i, "dbType", "MySQL").equals("MySQL")) {
            i.put("_inspectBindings", true);
            try (Connection connection = database.connect(i, secrets);
                    PreparedStatement q =
                            connection.prepareStatement(
                                    "SELECT 1 FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA=?"
                                            + " AND TABLE_NAME='core_de_engine'")) {
                i.put("databaseIdentity", databaseIdentity(connection));
                verifyManagedDatabaseIdentity(i, secrets, container);
                q.setString(1, text(i, "dbName", ""));
                boolean exists;
                try (ResultSet rs = q.executeQuery()) {
                    exists = rs.next();
                }
                if (exists) {
                    Set<String> types = new LinkedHashSet<>();
                    try (Statement query = connection.createStatement();
                            ResultSet engines =
                                    query.executeQuery("SELECT type FROM core_de_engine")) {
                        while (engines.next()) types.add(engines.getString(1));
                    }
                    if (types.stream().anyMatch(type -> !"MySQL".equalsIgnoreCase(type))) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> environment =
                                (Map<String, Object>) i.get("environmentConfig");
                        environment.put("engineMode", "external");
                        environment.put("engineProtection", "external");
                        environment.put("engineType", String.join(",", types));
                    } else if (i.get("environmentConfig") instanceof Map<?, ?> environment
                            && !"external".equals(environment.get("engineMode"))) {
                        boolean shared;
                        try { shared = new SharedEngineConfiguration(json, database).verify(connection, secrets); }
                        catch (Exception unsupported) { shared = false; }
                        @SuppressWarnings("unchecked")
                        Map<String, Object> actual = (Map<String, Object>) environment;
                        actual.put("engineMode", shared ? "shared" : "external");
                        actual.put("engineProtection", shared ? "managed" : "external");
                        actual.put("engineType", shared ? "MySQL" : "无法确认MySQL引擎与元数据库共库");
                    }
                } else {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> environment = (Map<String, Object>) i.get("environmentConfig");
                    environment.put("engineMode", "unknown");
                    environment.put("engineProtection", "unknown");
                    environment.put("engineType", "元数据库中缺少引擎配置");
                }
            } finally {
                i.remove("_inspectBindings");
            }
        }
        i.put("connectionCheckedAt", java.time.Instant.now().toString());
        return new Inspection(i, secrets);
    }

    private void verifyManagedDatabaseIdentity(Map<String, Object> i, Map<String, String> secrets)
            throws Exception {
        verifyManagedDatabaseIdentity(i, secrets, null);
    }

    private void verifyManagedDatabaseIdentity(Map<String, Object> i, Map<String, String> secrets,
            ComposeManager.DatabaseContainer container)
            throws Exception {
        if (!text(i, "databaseService", "").isBlank()) {
            if (!Boolean.TRUE.equals(i.get("databaseRouteVerified")))
                throw new IllegalArgumentException(
                        "无法确认应用连接的是受管 MySQL，请核对 JDBC 地址与数据库容器的名称、别名或 IP。");
            String identity;
            if (container != null && !container.running())
                identity = compose.stoppedMigrationDatabaseIdentityFile(i, secrets, container);
            else {
                String id = container != null ? container.id()
                        : compose.containerId(i, secrets, text(i, "databaseService", ""));
                identity = OperationDiagnostic.at("读取内置 MySQL 标识", "核对 MySQL 容器内的服务标识与已连接的数据库",
                        () -> host.capture(i, secrets, "docker exec " + quote(id) + " cat /var/lib/mysql/auto.cnf"));
            }
            var matcher =
                    java.util.regex.Pattern.compile(
                                    "(?m)^server-uuid\\s*=\\s*([a-fA-F0-9-]{36})\\s*$")
                            .matcher(identity);
            if (!matcher.find()
                    || !String.valueOf(i.get("databaseIdentity"))
                            .startsWith(matcher.group(1) + "/"))
                throw new IllegalArgumentException("填写的数据库连接与该环境MySQL容器的实际身份不一致，已阻止接入或变更");
        }
    }

    public Inspection inspectRecoveryTarget(Map<String, Object> draft, Map<String, String> credentials)
            throws Exception {
        Map<String, String> secrets = new LinkedHashMap<>(credentials);
        Map<String, Object> actual = compose.inspect(draft, secrets);
        if (!supportedDeployment(actual)) throw new IllegalArgumentException("保护恢复仅支持已识别的单机MySQL Compose环境");
        verifyDeploymentIdentity(draft, actual);
        var state = database.observe(actual, secrets);
        if (text(draft, "databaseIdentity", "").isBlank()
                || !text(draft, "databaseIdentity", "").equals(state.identity()))
            throw new IllegalArgumentException("恢复目标的实际MySQL服务身份已变化，请重新核对目标，不能沿用原任务保护恢复");
        actual.put("databaseIdentity", state.identity());
        actual.put("metadataDatabasePresent", state.present());
        verifyManagedDatabaseIdentity(actual, secrets);
        return new Inspection(actual, secrets);
    }

    public void validateRestoreTarget(Map<String, Object> target, Inspection actual) {
        verifyDeploymentIdentity(target, actual.instance());
        if (!Objects.equals(target.get("version"), actual.instance().get("version"))
                || !Objects.equals(target.get("databaseIdentity"), actual.instance().get("databaseIdentity")))
            throw new IllegalArgumentException("目标实例的实际版本或数据库身份已变化，请验证并保存连接后重试。");
    }

    private void verifyDeploymentIdentity(Map<String, Object> expected, Map<String, Object> observed) {
        for (String field : List.of("hostIdentity", "path", "composeProject", "applicationService", "databaseService"))
            if (!Objects.equals(expected.get(field), observed.get(field)))
                throw new IllegalArgumentException("目标实例的 Docker 主机或部署已变化，请验证并保存连接后重试。");
    }

    public BackupService.CreatedBackup backupRecoveryResources(Map<String, Object> target,
            Map<String, String> credentials, Consumer<String> log) throws Exception {
        Inspection actual = inspectRecoveryTarget(target, credentials);
        return backups.create(actual.instance(), actual.credentials(), "资源备份", false, BackupService.Mode.PAUSED,
                redact(actual.credentials(), log));
    }

    public void createMissingProtectionDatabase(Map<String, Object> target,
            Map<String, String> credentials, Map<String, Object> backup) throws Exception {
        backups.validateRestore(backup, target, credentials);
        if (!Boolean.TRUE.equals(target.get("protectionRecovery"))
                || !Boolean.FALSE.equals(target.get("metadataDatabasePresent")))
            throw new IllegalArgumentException("只能从原失败任务的保护备份重建已确认缺失的元数据库");
        var before = database.observe(target, credentials);
        if (before.present() || !before.identity().equals(text(backup, "databaseIdentity", "")))
            throw new IllegalArgumentException("元数据库状态或实际服务身份已变化，未执行重建");
        validateDatabaseRebuildPrivileges(target, credentials);
        try (Connection connection = database.connectServer(target, credentials);
                Statement query = connection.createStatement()) {
            query.setQueryTimeout(15);
            query.execute("CREATE DATABASE " + DatabaseArchive.identifier(text(target, "dbName", ""))
                    + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        var after = database.observe(target, credentials);
        if (!after.present() || !after.identity().equals(before.identity()))
            throw new IllegalStateException("元数据库重建未通过实际身份复核");
        target.put("metadataDatabasePresent", true);
    }

    public void validateDatabaseRebuildPrivileges(Map<String, Object> target,
            Map<String, String> credentials) throws Exception {
        try (Connection connection = database.connectServer(target, credentials)) {
            DatabaseRebuildPrivileges.require(connection, text(target, "dbName", ""));
        }
    }

    public interface CheckProgress {
        CheckProgress NONE = new CheckProgress() {};
        default void start(String title) {}
        default void result(Map<String, Object> check) {}
    }

    public List<Map<String, Object>> health(Map<String, Object> i, Map<String, String> c)
            throws Exception {
        return health(i, c, CheckProgress.NONE);
    }

    public List<Map<String, Object>> health(Map<String, Object> i, Map<String, String> c,
            CheckProgress progress) throws Exception {
        return health(i, c, progress, false, null);
    }

    private List<Map<String, Object>> health(Map<String, Object> i, Map<String, String> c,
            CheckProgress progress, boolean verifyDeployment, Inspection justRegistered) throws Exception {
        List<Map<String, Object>> checks = new ArrayList<>();
        Consumer<Map<String, Object>> add = check -> { checks.add(check); progress.result(check); };
        progress.start("应用与容器状态");
        Inspection deployment;
        try {
            // Initial acceptance follows registration on this worker under the same locks.
            // A retry or a standalone health check must read the deployment again.
            deployment = justRegistered == null ? inspectDeployment(i, c) : justRegistered;
            Map<String, Object> actual = deployment.instance();
            verifyDeploymentIdentity(i, actual);
            i.put("status", actual.get("status"));
            add.accept(
                    check(
                            "application",
                            "应用与容器状态",
                            text(actual, "status", "").equals("运行中"),
                            text(actual, "applicationService", "") + " · " + actual.get("status")));
            add.accept(
                    check(
                            "version",
                            "实际版本与架构",
                            !"未识别".equals(actual.get("version")) && Objects.equals(actual.get("version"), i.get("version"))
                                    && Objects.equals(actual.get("arch"), i.get("arch")),
                            actual.get("version") + " / " + actual.get("arch")));
        } catch (Exception e) {
            i.put("status", "待检查");
            add.accept(check("application", "应用与容器状态", false, safe(e)));
            // Do not send credentials or probe a different deployment after an identity failure.
            return checks;
        }
        boolean stopped = !verifyDeployment && "已停止".equals(i.get("status"));
        String entryTitle = ComposeManager.isManagedEnterprise(i) ? "APISIX 网关与业务端口" : "业务端口";
        progress.start(entryTitle);
        add.accept(businessEntry(i, c, deployment.instance(), entryTitle, stopped));
        progress.start("元数据库连接");
        try {
            boolean databaseStopped = false;
            if (justRegistered != null) {
                if (text(i, "databaseIdentity", "").isBlank()
                        || !Objects.equals(i.get("databaseIdentity"), justRegistered.instance().get("databaseIdentity")))
                    throw new IllegalStateException("刚核对的数据库与登记不一致，请核对连接后重试。");
            } else if (stopped && canVerifyStoppedDatabase(i)) {
                // Reuse the observed deployment. A failed JDBC connection alone does not prove a shutdown.
                var observed = inspectServiceDatabase(i, deployment, false);
                databaseStopped = Boolean.TRUE.equals(observed.instance().get("migrationDatabaseStopped"));
            } else {
                try (Connection connection = database.connect(i, c)) {
                    if (!text(i, "databaseIdentity", "").isBlank()) {
                        if (!Objects.equals(i.get("databaseIdentity"), databaseIdentity(connection)))
                            throw new IllegalStateException("元数据库身份与登记时不一致，请核对数据库地址和库名。");
                        verifyManagedDatabaseIdentity(i, c);
                    } else if (!connection.isValid(5)) {
                        throw new IllegalStateException("元数据库连接不可用。");
                    }
                }
            }
            if (!verifyDeployment && canVerifyStoppedDatabase(i))
                i.put("migrationDatabaseStopped", databaseStopped);
            add.accept(check("database", "元数据库连接", !databaseStopped, databaseStopped
                    ? "内置 MySQL 已停止，已核对原数据库身份。"
                    : text(i, "dbHost", "") + ":" + text(i, "dbPort", "3306") + " / " + text(i, "dbName", "")));
        } catch (Exception e) {
            add.accept(check("database", "元数据库连接", false, safe(e)));
        }
        progress.start("磁盘与资源目录");
        add.accept(resourceHealth(i, c));
        progress.start("DataEase 公共接口");
        if (stopped) {
            add.accept(check("entry", "DataEase公共接口", false, "应用已停止，未请求登录接口。"));
        } else {
            try (var transport = new ContainerApplicationHttp(host, compose, deployment.instance(), c)) {
                var login = DataEaseLogin.prepare(transport, json, "/de2api");
                add.accept(check("entry", "DataEase公共接口", true, login.keyCheckSummary()));
            } catch (OperationsApiException invalid) {
                add.accept(check("entry", "DataEase公共接口", false, invalid.getMessage()));
            } catch (Exception unavailable) {
                add.accept(check("entry", "DataEase公共接口", false, "容器内应用入口不可用，请核对启动、端口与部署上下文"));
            }
        }
        if (ComposeManager.managedExternal(i))
            add.accept(check("external-db", "外部 MySQL 配置", true, "应用使用外部 MySQL，不管理数据库服务。"));
        else add.accept(
                check(
                        "deployment", "单机部署结构", supportedDeployment(i),
                        supportedDeployment(i) ? "已识别单机 Compose 与内置 MySQL。"
                                : ComposeManager.deploymentIssue(i)));
        return checks;
    }

    private Map<String, Object> resourceHealth(Map<String, Object> instance, Map<String, String> credentials)
            throws InterruptedException {
        String title = "磁盘与资源目录";
        long total, available;
        try {
            String data = quote(path(text(instance, "path", "")) + "/data");
            String result = host.capture(instance, credentials,
                    "test -d " + data + " && test -r " + data + " && df -Pk " + data);
            String[] columns = result.strip().lines().reduce((a, b) -> b).orElse("").split("\\s+", 6);
            total = columns.length == 6 ? Long.parseLong(columns[1]) : -1;
            available = columns.length == 6 ? Long.parseLong(columns[3]) : -1;
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception unavailable) {
            return check("resources", title, false, "无法读取资源目录或采集磁盘余量，请检查目录权限和服务器连接。");
        }
        if (total <= 0 || available < 0 || available > total)
            return check("resources", title, false, "无法核对资源目录的磁盘容量和可用空间。");
        if (available == 0)
            return check("resources", title, false, "资源目录所在磁盘已满，可用空间为 0，请清理或扩容。");
        // Use the same warning thresholds as the center data volume. A warning does not block acceptance.
        String capacity = available < 1024 ? available + " KiB" : available < 1048576
                ? String.format(Locale.ROOT, "%.1f MiB", available / 1024.0)
                : String.format(Locale.ROOT, "%.1f GiB", available / 1048576.0);
        if (available < 2L * 1048576 || available < total / 10)
            return Map.of("code", "resources", "title", title, "status", "warning", "detail",
                    "资源目录所在磁盘可用空间偏低，剩余 " + capacity + "，请及时清理或扩容。");
        return check("resources", title, true, "资源目录可读，磁盘可用 " + capacity + "。");
    }

    private Map<String, Object> businessEntry(Map<String, Object> instance, Map<String, String> credentials,
            Map<String, Object> actual, String title, boolean stopped) {
        String port = text(instance, "port", ""), configured = text(actual, "port", "");
        if (stopped) return check("business-port", title, false, "应用已停止，未请求业务端口 " + port + "。");
        if (port.isBlank() || !port.equals(configured))
            return check("business-port", title, false, "登记端口 " + port + " 与 Compose 端口 " + configured
                    + " 不一致，请核对端口映射和连接设置。");
        String address;
        try {
            address = compose.businessAddress(instance, credentials);
        } catch (Exception failure) {
            return check("business-port", title, false, safe(failure));
        }
        try {
            var response = host.publishedLoginKey(instance, credentials, address, Integer.parseInt(port));
            if (response.status() != 200)
                return check("business-port", title, false, "端口 " + port + " 的登录接口返回 HTTP "
                        + response.status() + "，请检查 /de2api/dekey 路由和应用状态。");
            DataEaseLogin.parseKey(json, response.body());
            return check("business-port", title, true, "宿主机端口 " + port + " 可读取 DataEase 登录公钥。");
        } catch (OperationsApiException invalid) {
            return check("business-port", title, false, "端口 " + port + " 返回的登录公钥无效，请核对端口映射和网关路由。");
        } catch (Exception unavailable) {
            var diagnostic = OperationDiagnostic.find(unavailable);
            if (diagnostic != null && diagnostic.step().startsWith("SSH"))
                return check("business-port", title, false, diagnostic.logMessage());
            String problem = unavailable instanceof java.net.SocketTimeoutException ? "响应超时" : "无法连接";
            return check("business-port", title, false, "宿主机端口 " + port + " " + problem
                    + "，请检查业务端口监听、网关和网络策略。");
        }
    }

    public Map<String, Object> migrationExcelHealth(Map<String, Object> target, Map<String, String> credentials) {
        String title = "Excel / CSV 引擎查询";
        try {
            int tables = verifyMigrationExcelQueries(target, credentials);
            return check("migration-excel", title, true, tables == 0 ? "没有本地 Excel / CSV 工作表。"
                    : "V3 应用已通过数据引擎读取 " + tables + " 张工作表。");
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            var detail = OperationDiagnostic.find(failure);
            return check("migration-excel", title, false, detail != null ? detail.logMessage()
                    : "读取 V3 工作表样本失败，请核对数据引擎连接和工作表读取权限。");
        }
    }

    private int verifyMigrationExcelQueries(Map<String, Object> target, Map<String, String> credentials)
            throws Exception {
        var engine = new SharedEngineConfiguration(json, database);
        var sampleSizes = engine.excelSampleSizes(target, credentials);
        if (sampleSizes.isEmpty()) return 0;
        if (!engine.verify(target, credentials))
            throw OperationDiagnostic.failure("V3 引擎连接核验", "对比引擎与目标元数据库",
                    "数据引擎未指向已核对的目标元数据库。", "检查迁移后的引擎连接指向和数据库名称。");
        List<String> tables = new ArrayList<>(sampleSizes.keySet());
        var route = SharedEngineConfiguration.snapshotRoute(credentials);
        try (var transport = new ContainerApplicationHttp(host, compose, target, credentials)) {
            for (int start = 0; start < tables.size(); start += 32) {
                List<String> batch = tables.subList(start, Math.min(start + 32, tables.size()));
                var response = transport.control(json.writeValueAsString(
                        Map.of("operation", "verifyExcel", "tables", batch, "route", route, "repairMissingPool", start == 0)));
                String range = "第 " + (start + 1) + " 至 " + (start + batch.size()) + " 张工作表";
                if (response.status() != 200)
                    throw new OperationDiagnostic("V3 工作表查询", range + "的查询未成功。",
                            "检查 V3 应用日志中的数据引擎连接和查询错误。",
                            response.status() > 0 ? "HTTP " + response.status() : "无有效响应").asFailure();
                var values = json.readTree(response.body()).path("nonempty");
                if (!values.isArray() || values.size() != batch.size())
                    throw OperationDiagnostic.failure("V3 工作表查询", range, "返回的工作表数量不符合预期。",
                            "检查 V3 应用与调度保护组件版本及引擎查询日志。");
                for (int n = 0; n < batch.size(); n++)
                    if (!values.get(n).isBoolean() || values.get(n).asBoolean() != (sampleSizes.get(batch.get(n)) > 0))
                        throw OperationDiagnostic.failure("V3 工作表查询", range,
                                "第 " + (start + n + 1) + " 张工作表的应用查询结果与引擎表的有无数据状态不一致。",
                                "核对 V3 应用实际使用的数据引擎、连接池和工作表读取权限。");
            }
        }
        return tables.size();
    }

    public Optional<Boolean> backupPluginRegistry(Map<String, Object> record) throws Exception {
        return backups.pluginRegistryPresent(record);
    }

    public List<Map<String, Object>> acceptanceHealth(Map<String, Object> i, Map<String, String> c,
            boolean pluginRegistryExpected, CheckProgress progress, Inspection justRegistered)
            throws Exception {
        List<Map<String, Object>> checks = new ArrayList<>(health(i, c, progress, true, justRegistered));
        if ("待检查".equals(i.get("status"))) return checks;
        Consumer<Map<String, Object>> add = check -> { checks.add(check); progress.result(check); };
        if (ComposeManager.isManagedEnterprise(i)) {
            progress.start("企业版配套服务");
            try {
                compose.verifyEnterprise(i, c, false);
                add.accept(check("enterprise-services", "企业版配套服务", true,
                        "etcd、截图服务、同步执行器和 APISIX 首页均已响应。"));
            } catch (Exception error) {
                add.accept(check("enterprise-services", "企业版配套服务", false, safe(error)));
            }
        }
        boolean databaseReady = checks.stream().anyMatch(row ->
                "database".equals(row.get("code")) && "passed".equals(row.get("status")));
        if (databaseReady) {
            progress.start("数据库自动任务暂停");
            try {
                validateDatabaseAutomation(i, c);
                add.accept(check("database-automation", "数据库自动任务暂停", true, "未发现启用的 MySQL 事件。"));
            } catch (Exception unavailable) {
                var detail = OperationDiagnostic.find(unavailable);
                add.accept(check("database-automation", "数据库自动任务暂停", false, detail != null ? detail.logMessage()
                        : "未能确认 MySQL 事件已停用。请核对事件状态和读取权限。"));
            }
        }
        progress.start("自动任务强制暂停");
        try {
            compose.verifyGuard(i, c);
            add.accept(check("scheduler-standby", "自动任务强制暂停", true, "已从应用进程核验Quartz待机且无正在执行的任务"));
        } catch (Exception unavailable) {
            var detail = OperationDiagnostic.find(unavailable);
            add.accept(check("scheduler-standby", "自动任务强制暂停", false, detail != null ? detail.logMessage()
                    : "未取得应用内的调度暂停状态，请检查应用容器和保护组件启动日志。"));
        }
        // A failed database identity/connection check already blocks acceptance.
        // Still verify the application guard above, but do not query an unconfirmed database.
        if (!databaseReady) return checks;
        progress.start("插件登记与资源文件");
        try (Connection connection = database.connect(i, c);
                Statement statement = connection.createStatement();
                ResultSet registry = statement.executeQuery("SELECT 1 FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='xpack_plugin'")) {
            boolean present = registry.next();
            if (!present && pluginRegistryExpected)
                throw new IllegalStateException("保护范围要求的插件登记表缺失");
            int count = 0;
            if (present) try (Statement query = connection.createStatement();
                    ResultSet plugins = query.executeQuery("SELECT name,jar_name,version FROM xpack_plugin ORDER BY id")) {
                while (plugins.next()) {
                    String label = PluginMigrationService.pluginLabel(plugins.getString(1), plugins.getString(3));
                    String name = plugins.getString(2);
                    if (name == null || !name.endsWith(".jar") || name.contains("/") || name.contains("\\")
                            || name.chars().anyMatch(Character::isISOControl))
                        throw OperationDiagnostic.failure("核验插件", "核对插件登记",
                                label + " 的插件文件名无效。", "请在 DataEase 核对插件登记。");
                    String file = quote(path(text(i, "path", "")) + "/data/plugin/" + name);
                    String issue = host.capture(i, c, "f=" + file + "; if [ ! -f \"$f\" ]; then printf missing; "
                            + "elif [ ! -r \"$f\" ] || [ ! -s \"$f\" ]; then printf unreadable; else printf ok; fi").strip();
                    if (!"ok".equals(issue))
                        throw OperationDiagnostic.failure("核验插件", "核对插件文件",
                                label + ("missing".equals(issue) ? " 已登记但缺少插件文件。" : " 的插件文件为空或不可读。"),
                                "请核对目标版本对应的插件包和读取权限后重新核验。");
                    count++;
                }
            }
            var pluginCheck = new LinkedHashMap<>(check("plugins", "插件登记与资源文件", true,
                    present ? "已核对" + count + "个登记插件文件可读；授权和实际业务使用需管理员核对"
                            : NO_PLUGIN_REGISTRY_DETAIL));
            pluginCheck.put("registryPresent", present);
            add.accept(pluginCheck);
        } catch (Exception e) {
            var reason = OperationDiagnostic.find(e);
            add.accept(check("plugins", "插件登记与资源文件", false, reason == null
                    ? "读取插件登记失败，请核对元数据库中插件登记表和读取权限后重新核验。" : reason.logMessage()));
        }
        progress.start("元数据库结构");
        try (Connection connection = database.connect(i, c);
                Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(10);
            try (ResultSet rs = statement.executeQuery("SELECT 1 FROM core_datasource LIMIT 1")) {
                add.accept(check("metadata-schema", "元数据库结构", true, "已核对数据源元数据表可读。"));
            }
        } catch (Exception unavailable) {
            var detail = OperationDiagnostic.find(unavailable);
            add.accept(check("metadata-schema", "元数据库结构", false, detail != null ? detail.logMessage()
                    : "无法读取数据源元数据表，请检查初始化或迁移日志。"));
        }
        return checks;
    }

    public boolean containerized() {
        return Files.exists(Path.of("/.dockerenv")) || Files.exists(Path.of("/run/.containerenv"));
    }

    public boolean localManagement() {
        return !HostCommands.REMOTE_ONLY && "Linux".equals(System.getProperty("os.name")) && (!containerized() || HostCommands.HOST_AGENT);
    }

    public Map<String, String> localInstallPaths() {
        return Map.of("v2", HostCommands.LOCAL_V2, "v3", HostCommands.LOCAL_V3);
    }

    public Map<String, Object> localHost(String pinned) throws Exception {
        var local = new LinkedHashMap<String, Object>();
        local.put("connection", "local");
        local.put("host", "127.0.0.1");
        host.requireLocalAgent(local);
        if (!pinned.isBlank()) local.put("machineIdentity", pinned);
        local.putAll(inspectHost(local, Map.of()));
        if (HostCommands.HOST_AGENT || "yes".equals(host.capture(local, Map.of(), "command -v docker >/dev/null && printf yes || :"))) {
            local.put("hostIdentity", hostIdentity(local, Map.of()));
            var installed = HostCommands.LOCAL_ROOTS.stream()
                    .filter(dir -> ComposeManager.COMPOSE_FILES.stream()
                            .anyMatch(name -> Files.isRegularFile(Path.of(dir, name)))).toList();
            if (!installed.isEmpty() || hasDataEase(local, Map.of())) local.put("requiresLocalAdoption", true);
            if (installed.size() == 1) local.put("adoptionPath", installed.get(0));
        }
        return local;
    }

    private void requireHostAccess(Map<String, Object> config) {
        if ("local".equals(config.get("connection")) && !localManagement())
            throw OperationDiagnostic.failure("连接宿主机", "宿主机 SSH 连接",
                    containerized() ? "当前容器未启用本机管理，无法直接访问宿主机。" : "仅在 Linux 上运行的运维中心支持直接管理本机。",
                    "请通过 SSH 接入 Linux 服务器。已登记的空服务器可在实例管理中点击「连接宿主机」。");
    }

    public Map<String, Object> inspectHost(Map<String, Object> config, Map<String, String> credentials)
            throws Exception {
        return inspectHost(config, credentials, Map.of());
    }

    public Map<String, Object> inspectHost(Map<String, Object> config, Map<String, String> credentials,
            Map<String, Object> pendingHost) throws Exception {
        // An older standalone container has no host mounts. Keep its pending records compatible.
        boolean pending = "local".equals(config.get("connection")) && !localManagement();
        boolean pairing = !pendingHost.isEmpty();
        String liveKernel = "identity_hash /proc/sys/kernel/random/boot_id || printf -- '-'";
        String expected = text(config, "machineIdentity", "");
        String lookup = expected.isBlank() ? "machine_identity register" : "machine_identity verify " + quote(expected);
        String[] system = host.capture(config, credentials, LINUX_IDENTITY + "uname -s && uname -m\n"
                + (pending ? "hardware_identity" : lookup) + " || printf -- '-'\n"
                + (pairing ? "echo; " + liveKernel : "")).split("\\R");
        if (system.length == 0 || !"Linux".equals(system[0]))
            throw new IllegalArgumentException("已连接到服务器。当前实例管理支持 Linux 服务器。");
        if (system.length != (pairing ? 4 : 3) || !system[2].matches("-|[a-f0-9]{64}"))
            throw OperationDiagnostic.failure("识别服务器环境", "系统与架构", "服务器返回的系统信息不完整或格式异常。",
                    "请确认连接账号可以读取 Linux 系统与架构信息，且登录脚本没有额外输出。");
        String arch = switch (system[1]) {
            case "x86_64", "amd64" -> "x86_64";
            case "aarch64", "arm64" -> "ARM64";
            default -> throw new IllegalArgumentException("目标服务器架构暂不支持。");
        };
        if (pending) {
            var result = new LinkedHashMap<String, Object>();
            result.put("arch", arch);
            result.put("needsHostConnection", true);
            if (!system[2].equals("-")) result.put("machineIdentity", system[2]);
            return result;
        }
        if (!expected.isBlank() && !expected.equals(system[2]))
            throw OperationDiagnostic.failure("核对服务器身份", "已登记的主机标识",
                    "主机标识与登记时不一致或已无法读取，未执行变更。",
                    "请确认连接目标和已保存的主机标识，勿直接更换系统标识。");
        if (system[2].equals("-"))
            throw OperationDiagnostic.failure("识别服务器身份", "Linux 主机标识",
                    "未能读取稳定的主机标识，或已登记的标识不可用。",
                    "请核对原主机标识和 sha256sum。无系统标识时，首次接入需允许在运维目录保存主机标识。");
        if (pairing) {
            // Compare the two live kernels during this handshake only. Never persist a boot ID.
            // Read DMI locally so a non-root SSH account need not have permission to read it.
            String pinned = text(pendingHost, "machineIdentity", "");
            String current = host.capture(pendingHost, Map.of(), LINUX_IDENTITY + liveKernel);
            boolean unchanged = pinned.isBlank() || (Boolean.TRUE.equals(pendingHost.get("needsHostConnection"))
                    ? pinned.equals(host.capture(pendingHost, Map.of(), LINUX_IDENTITY + "hardware_identity || :"))
                    : pinned.equals(system[2]));
            if (!unchanged || !"ssh".equals(config.get("connection")) || !arch.equals(pendingHost.get("arch"))
                    || !current.matches("[a-f0-9]{64}") || !current.equals(system[3]))
                throw OperationDiagnostic.failure("核对宿主机身份", "本机与 SSH 目标",
                        "无法确认 SSH 连接的是登记的这台宿主机，连接设置未更改。",
                        "请填写运维中心所在服务器的内网地址，并确认 SSH 账号可以读取主机标识。");
        }
        return Map.of("arch", arch, "machineIdentity", system[2]);
    }

    public String hostIdentity(Map<String, Object> config, Map<String, String> credentials)
            throws Exception {
        host.requireLocalAgent(config);
        String identity = host.capture(config, credentials,
                "if ! command -v docker >/dev/null 2>&1; then printf 'docker-missing'; "
                        + "elif ! docker info --format '{{.ID}}' 2>/dev/null; then printf 'docker-unavailable'; fi");
        if (identity.equals("docker-missing"))
            throw new IllegalArgumentException("SSH 已连通，但目标环境找不到 docker 命令。请在目标服务器安装 Docker Engine 和 Docker Compose。");
        if (identity.isBlank() || identity.equals("docker-unavailable"))
            throw new IllegalArgumentException("找到了 docker 命令，但无法访问 Docker 服务。请检查服务是否启动，以及当前连接账号的 Docker 权限。");
        return identity;
    }

    public void precheckTarget(
            Map<String, Object> config, Map<String, String> creds, Map<String, Object> pkg,
            Consumer<String> starting, Consumer<Map<String, Object>> result) throws Exception {
        requireHostAccess(config);
        String target = path(text(config, "path", ""));
        if (HostCommands.managedLocal(config)) {
            String expected = installDirectory(config, text(config, "version", "").matches("v?2[.].*"));
            if (!target.equals(expected)) throw new IllegalArgumentException("请使用对应版本的本机安装目录 " + expected + "。");
        }
        if ("ssh".equals(config.get("connection"))) {
            starting.accept("SSH 文件传输");
            try {
                host.verifySftp(config, creds);
                result.accept(check("target-sftp", "SSH 文件传输", true, "SFTP 通道可用。"));
            } catch (Exception error) {
                result.accept(check("target-sftp", "SSH 文件传输", false, safe(error)));
                return;
            }
        }
        starting.accept("Docker 与 Compose");
        host.requireLocalAgent(config);
        var dockerRuntime = new OfflineDockerRuntime(host);
        OfflineDockerRuntime.Plan runtime = dockerRuntime.probe(config, creds, pkg);
        requireSeparateDockerPaths(config, creds, !runtime.bootstrap());
        config.put("hostIdentity", runtime.identity());
        config.put("runtimeBootstrap", runtime.bootstrap());
        try {
            result.accept(check(runtime.bootstrap() ? "runtime-bootstrap" : "runtime", "Docker 与 Compose", true,
                    dockerRuntime.describe(runtime, config, creds)));
            result.accept(
                    check(
                            "target-architecture",
                            "目标服务器架构",
                            runtime.arch().equals(config.get("arch")),
                            runtime.arch().equals(config.get("arch")) ? "实际架构：" + runtime.arch()
                                    : "服务器架构为 " + runtime.arch() + "，所选架构为 " + text(config, "arch", "未指定")
                                            + "。请按实际架构选择离线包。"));
            if (ComposeManager.isVendorEnterprise(config) || VendorInstaller.ordinary(config) || config.containsKey("sameHostSourceProject")) {
                starting.accept("dectl 命令安装位置");
                boolean sameHost = config.containsKey("sameHostSourceProject");
                if (sameHost) checkMigrationDectl(config, creds);
                boolean stale = !sameHost && compose.checkVendorDectlDestination(config, creds);
                result.accept(check("target-dectl", "dectl 命令安装位置", true,
                        sameHost ? "同机迁移完成后，全局 dectl 将指向 V3。"
                                : config.containsKey("peerDirectory") ? "保留现有全局命令，新实例使用安装目录下的 bin/dectl。"
                                : stale ? "发现指向本安装目录的失效链接，确认安装后备份链接记录并复用。" : "可安装主机侧运维命令。"));
            }
            boolean sameHost = config.containsKey("sameHostSourceProject");
            if (sameHost) requireSeparateMigrationDirectories(config, creds);
            starting.accept("已有 DataEase 部署");
            boolean other = !runtime.bootstrap() && hasDataEase(config, creds);
            result.accept(
                    check(
                            "single-host",
                            "已有DataEase部署",
                            !other,
                            other && sameHost ? "除所选 V2 外，还发现其他 DataEase 容器（含已停止的容器）。请核对已有部署，若是目标 V3，可接入后选择迁移到已有 V3。"
                                    : other ? "该服务器已存在 DataEase 容器（含已停止的容器）。请核对原部署并接入，或选择空服务器。"
                                    : sameHost ? "仅发现所选 V2 的 Compose 部署。"
                                    : runtime.mode() == OfflineDockerRuntime.Mode.REPAIR
                                            ? "补回 Docker 命令文件后会核对已有容器，发现 DataEase 实例时停止新安装。"
                                            : Boolean.TRUE.equals(config.get("independentInstall")) ? "已有独立部署，已排除项目、容器、端口与挂载冲突。"
                                    : "未发现已有 DataEase 应用容器。"));
            if (runtime.mode() == OfflineDockerRuntime.Mode.COMPOSE && !VendorInstaller.ordinary(config))
                throw new IllegalArgumentException("同机共存需要已有可用的 Compose，请先修复原 Docker 环境。");
            if (!other && VendorInstaller.ordinary(config)) {
                starting.accept("原厂安装脚本");
                try {
                    new VendorInstaller(host).checkHost(pkg, config, creds, runtime.mode());
                    result.accept(check("vendor-install", "原厂安装脚本", true,
                            "已核对 install.sh 和目标目录。使用原厂配置，首次启动前启用自动任务保护。"));
                } catch (IllegalArgumentException error) {
                    result.accept(check("vendor-install", "原厂安装脚本", false, safe(error)));
                    return;
                }
            }
            starting.accept("独立安装目录");
            String exists =
                    host.capture(
                            config,
                            creds,
                            "if [ -L " + quote(target) + " ]; then printf occupied; elif [ -e "
                                    + quote(target)
                                    + " ]; then if [ -d "
                                    + quote(target)
                                    + " ] && [ -z \"$(ls -A "
                                    + quote(target)
                                    + ")\" ]; then printf empty; else printf occupied; fi; else"
                                    + " printf absent; fi");
            result.accept(
                    check(
                            "target-directory",
                            "独立安装目录",
                            !exists.equals("occupied"),
                            exists.equals("occupied") ? "目标目录已有内容，请接入已有环境或选择空目录" : "安装目录可用于新实例"));
            starting.accept("目录权限与可用空间");
            try {
                String parent = host.capture(config, creds, writableAncestor(target)).strip();
                if (parent.isBlank() || !Path.of(parent).isAbsolute() || !Path.of(target).startsWith(parent))
                    throw new IllegalArgumentException("安装目录或最近的上级目录不可写，或路径中有符号链接。");
                String space = DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter"))
                        ? new OfflineComposeInstaller(host, compose, json, database)
                                .requireInstallSpace(pkg, config, creds, parent, runtime)
                        : UpgradeCapacity.requireInstallSpace(host, config, creds, List.of(),
                                List.of(new UpgradeCapacity.Demand(parent, "非原厂介质安装目录", 9728 * UpgradeCapacity.MIB)));
                result.accept(check("target-disk", "目录权限与可用空间", true, space));
            } catch (IllegalArgumentException e) {
                result.accept(check("target-disk", "目录权限与可用空间", false, e.getMessage()));
            }
            starting.accept("目标端口");
            if ("Linux".equals(host.capture(config, creds, "uname -s"))) {
                List<Integer> requested = new ArrayList<>();
                requested.add(Integer.parseInt(text(config, "port", "8100")));
                if (!ComposeManager.isVendorEnterprise(config) && !Set.of("builtin", "external").contains(text(config, "dbMode", "")))
                    requested.add(Integer.parseInt(text(config, "dbPort", "3306")));
                Set<Integer> ports = new LinkedHashSet<>(requested);
                for (int port : ports) {
                    starting.accept("目标端口 " + port);
                    if (port < 1 || port > 65535) throw new IllegalArgumentException("端口须为1–65535");
                    String listeners = host.capture(config, creds, "ss -H -ltn 'sport = :" + port + "'");
                    result.accept(check("target-port", "目标端口 " + port, listeners.isBlank(),
                            listeners.isBlank() ? "端口可用" : "端口已被使用，请调整目标配置。"));
                }
                if (ports.size() != requested.size())
                    result.accept(check("target-port", "目标端口冲突", false,
                            "所选端口与其他部署端口重复，请调整服务端口。"));
            }
        } catch (Exception e) {
            result.accept(check("target-runtime", "服务器与运行条件", false, safe(e)));
        }
    }

    static String writableAncestor(String target) {
        return "d=" + quote(target) + "; while [ ! -e \"$d\" ] && [ ! -L \"$d\" ] && [ \"$d\" != / ]; "
                + "do d=$(dirname -- \"$d\") || exit 1; done; "
                + "if [ ! -L \"$d\" ] && [ -d \"$d\" ] && [ -w \"$d\" ] && [ -x \"$d\" ] "
                + "&& [ \"$(cd -- \"$d\" && pwd -P)\" = \"$d\" ]; then printf '%s' \"$d\"; fi";
    }

    public static String independentProject(Map<String, Object> config) {
        String seed = text(config, "path", "");
        return "deops-extra-" + UUID.nameUUIDFromBytes(seed.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString().replace("-", "").substring(0, 12);
    }

    static void checkNeighbor(String project, String target, String port, Map<?, ?> info) {
        if (!(info.get("Mounts") instanceof List<?> mounts) || !(info.get("Labels") instanceof Map<?, ?> labels)
                || !info.containsKey("Ports") || info.get("Ports") != null && !(info.get("Ports") instanceof Map<?, ?>))
            throw new IllegalArgumentException("无法确认已有容器的挂载、项目和端口。");
        String owner = text(labels, "com.docker.compose.project", "");
        String root = text(labels, "com.docker.compose.project.working_dir", "");
        if (owner.isBlank() || !root.startsWith("/") || project.equals(owner)
                || text(info, "Name", "").startsWith("/" + project + "-"))
            throw new IllegalArgumentException("发现归属不明的 DataEase 容器或同名项目，请先核对容器。");
        var paths = new ArrayList<String>();
        paths.add(root);
        for (Object mount : mounts) {
            if (!(mount instanceof Map<?, ?> m) || !text(m, "Source", "").startsWith("/"))
                throw new IllegalArgumentException("无法核实已有部署的数据卷。");
            paths.add(text(m, "Source", ""));
        }
        for (String path : paths)
            if (Path.of(path).normalize().startsWith(target) || Path.of(target).startsWith(Path.of(path).normalize()))
                throw new IllegalArgumentException("目标目录与已有部署或其挂载重叠，请选择独立目录。");
        if (info.get("Ports") == null) return; // Docker encodes an empty PortBindings as null.
        for (Object bindings : ((Map<?, ?>) info.get("Ports")).values()) if (bindings instanceof List<?> values)
            for (var item : values) if (item instanceof Map<?, ?> binding && port.equals(binding.get("HostPort")))
                throw new IllegalArgumentException("已有容器配置了端口 " + port + "，即使停用也可能发生冲突。");
    }

    // An unmounted installation can look like an empty directory. Record the target
    // inode when present, otherwise the device on which the new tree would be made.
    public String preparationVolume(Map<String, Object> target, Map<String, String> credentials) throws Exception {
        String root = path(text(target, "path", ""));
        String id = host.capture(target, credentials, "a=$(" + writableAncestor(root) + ") && test -n \"$a\" && "
                + "if [ \"$a\" = " + quote(root) + " ]; then stat -c '%d:%i' -- \"$a\"; "
                + "else stat -c '%d' -- \"$a\"; fi || printf unavailable").strip();
        if (!id.matches("[0-9]+(:[0-9]+)?"))
            throw OperationDiagnostic.failure("核对安装目录", "核对磁盘", "无法读取安装目录所在的磁盘。",
                    "请检查目录挂载和读写权限，确认路径不含符号链接。");
        return id;
    }

    // A preparation crash may leave Docker installed but must not have created a deployment.
    public void verifyUnclaimedTarget(Map<String, Object> target, Map<String, String> credentials,
            Map<String, Object> pkg) throws Exception {
        String root = path(text(target, "path", ""));
        String expected = text(target, "hostIdentity", "");
        var runtime = new OfflineDockerRuntime(host).probe(target, credentials, pkg);
        boolean installedRuntime = Boolean.TRUE.equals(target.get("runtimeBootstrap")) && expected.startsWith("machine:")
                && !text(target, "machineIdentity", "").isBlank() && !runtime.bootstrap();
        if (expected.isBlank() || !runtime.arch().equals(target.get("arch"))
                || !expected.equals(runtime.identity()) && !installedRuntime)
            throw new IllegalStateException("目标主机或 Docker 身份已变化，请先核对原服务器和挂载。");
        if (runtime.mode() == OfflineDockerRuntime.Mode.REPAIR)
            throw OperationDiagnostic.failure("现场核查", "核对 Docker", "目标主机的 Docker 命令不可用。",
                    "请先恢复原 Docker 环境，再核对容器。");
        if (!runtime.bootstrap()) {
            String project = text(target, "composeProject", "");
            if (hasDataEase(new LinkedHashMap<>(target), credentials)
                    || !project.isBlank() && !host.capture(target, credentials,
                            "docker ps -aq --filter " + quote("label=com.docker.compose.project=" + project)).isBlank())
                throw OperationDiagnostic.failure("现场核查", "核对目标容器", "目标仍有部署容器或同名项目。",
                        "请核对容器所属的 Compose 项目和安装目录，确认归属后再处理。");
        }
        new OfflineComposeInstaller(host, compose, json, database).checkDirectory(target, credentials, root, false);
    }

    private boolean hasDataEase(Map<String, Object> config, Map<String, String> creds) throws Exception {
        String containers = host.capture(config, creds,
                "docker ps -a --no-trunc --format '{{.ID}}|{{.Image}}|{{.Label \"com.docker.compose.project\"}}|{{.Label \"com.docker.compose.project.working_dir\"}}|{{.Names}}'");
        boolean independent = Boolean.TRUE.equals(config.get("checkIndependentInstall"));
        String project = independentProject(config);
        var neighbors = new ArrayList<String>();
        boolean foundPeer = false;
        for (String line : containers.lines().toList()) {
            String[] fields = line.split("\\|", -1);
            if (fields.length != 5) throw new IllegalArgumentException("无法核对已有容器的归属。");
            String image = fields[1].substring(fields[1].lastIndexOf('/') + 1).split("[:@]", 2)[0];
            if (independent && (fields[2].equals(project) || fields[4].startsWith(project + "-"))) return true;
            if (!(image.equals("dataease") || image.startsWith("dataease-") && !image.equals("dataease-migration"))) continue;
            if (fields[2].equals(config.get("sameHostSourceProject"))
                    && fields[3].equals(config.get("sameHostSourcePath"))) continue;
            if (!independent || fields[2].isBlank() || fields[3].isBlank()) return true;
            if (fields[2].equals(config.get("peerProject")) && fields[3].equals(config.get("peerDirectory")))
                foundPeer = true;
            neighbors.add(fields[2]);
        }
        if (config.containsKey("peerProject") && !foundPeer)
            throw new IllegalArgumentException("没有找到原实例对应的 Compose 项目和安装目录，请重新验证连接。");
        if (Boolean.TRUE.equals(config.get("independentInstall"))
                && (!project.equals(config.get("composeProject")) || neighbors.isEmpty()))
            throw new IllegalArgumentException("原部署或新项目名已变化，请重新检查安装目标。");
        if (!neighbors.isEmpty()) {
            // Include stopped gateway, DB and sidecar containers belonging to each neighboring deployment.
            for (String line : containers.lines().toList()) {
                String[] fields = line.split("\\|", -1);
                if (!neighbors.contains(fields[2])) continue;
                if (!fields[0].matches("[0-9a-f]{64}")) return true;
                String info = host.capture(config, creds, "docker inspect --format "
                        + quote("{\"Name\":{{json .Name}},\"Labels\":{{json .Config.Labels}},\"Mounts\":{{json .Mounts}},\"Ports\":{{json .HostConfig.PortBindings}}}")
                        + " " + fields[0]);
                checkNeighbor(project, text(config, "path", ""), text(config, "port", ""), json.readValue(info, Map.class));
            }
            if (!host.capture(config, creds, "docker network ls --format '{{.Name}}' --filter name=" + project
                    + " && docker volume ls --format '{{.Name}}' --filter name=" + project).isBlank()) return true;
            config.put("independentInstall", true);
            config.put("composeProject", project);
        }
        return false;
    }

    public boolean supportedDeployment(Map<String, Object> instance) {
        return compose.supportedDeployment(instance);
    }

    public void precheckPlugin(
            Map<String, Object> plugin,
            Map<String, Object> instance,
            Map<String, String> credentials,
            Map<String, String> operationCredentials,
            String prefix)
            throws Exception {
        new PluginInstaller(host, compose, media, json, database)
                .precheck(plugin, instance, credentials, operationCredentials, prefix);
    }

    public Map<String, Object> installPlugin(
            Map<String, Object> plugin,
            Map<String, Object> instance,
            Map<String, String> credentials,
            Map<String, String> operationCredentials,
            String prefix,
            Runnable beforeWrite,
            Consumer<String> log)
            throws Exception {
        return new PluginInstaller(host, compose, media, json, database)
                .install(plugin, instance, credentials, operationCredentials, prefix, beforeWrite, log);
    }

    public void validateRollbackPackage(
            Map<String, Object> packageRecord,
            Map<String, Object> backup,
            Map<String, Object> target)
            throws Exception {
        requireRollbackPackage(media.verifiedPackage(packageRecord), backup, target);
    }

    public String validateUpgradeSpace(Map<String, Object> packageRecord, Map<String, Object> target,
            Map<String, String> credentials) throws Exception {
        var pkg = media.verifiedPackage(packageRecord);
        var footprint = backups.upgradeFootprint(target, credentials);
        String targetSpace;
        if (DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter"))) {
            targetSpace = new OfflineComposeInstaller(host, compose, json, database)
                    .requireUpgradeSpace(pkg, target, credentials, footprint);
        } else {
            Path content = Path.of(text(pkg, "contentRoot", ""));
            long unpacked = 0;
            if (!(pkg.get("files") instanceof Map<?, ?> files) || files.isEmpty())
                throw new IllegalArgumentException("升级介质缺少已校验的文件清单。");
            for (Object file : files.keySet())
                unpacked = Math.addExact(unpacked, Files.size(MediaService.safeChild(content, String.valueOf(file))));
            long distribution = Math.addExact(unpacked, 16 * UpgradeCapacity.MIB);
            var tmp = new UpgradeCapacity.Demand("/tmp", "目标临时目录", Math.multiplyExact(distribution, 2));
            var docker = UpgradeCapacity.dockerDemand(host, target, credentials, Math.multiplyExact(distribution, 3));
            var data = new UpgradeCapacity.Demand(path(text(target, "path", "")), "目标安装目录", distribution);
            var mysql = new UpgradeCapacity.Demand(footprint.databaseDirectory(), "目标 MySQL 数据盘", footprint.database());
            var importPhase = new ArrayList<>(docker);
            importPhase.addAll(List.of(tmp, data));
            var rollback = new ArrayList<>(docker);
            rollback.addAll(List.of(data, mysql, new UpgradeCapacity.Demand("/tmp", "目标临时目录",
                    Math.multiplyExact(footprint.resources(), 2))));
            targetSpace = UpgradeCapacity.requireSpace(host, target, credentials, footprint.repository(), footprint.repositoryBytes(),
                    List.of(new UpgradeCapacity.Demand("/tmp", "目标临时目录", footprint.resources())),
                    importPhase, rollback);
            targetSpace += "；" + UpgradeCapacity.requireLocal(Path.of(System.getProperty("java.io.tmpdir")),
                    "运维中心分发临时目录", distribution);
        }
        return targetSpace + "。";
    }

    private Map<String, Object> verifyReleaseMedia(Map<String, Object> record, String use) throws Exception {
        try {
            return media.verifiedPackage(record);
        } catch (java.io.IOException | IllegalArgumentException | com.dataease.migration.operations.core.OperationsApiException e) {
            throw new IllegalArgumentException(use + "所需的 " + text(record, "version", "") + " · "
                    + text(record, "arch", "") + " 企业版离线包无法使用。请在软件包管理中检查文件并重新校验，缺失时补回该版本的完整包。", e);
        }
    }

    public void validateVendorRelease(Map<String, Object> beforeRecord, Map<String, Object> afterRecord,
            Map<String, Object> target, Map<String, String> credentials, boolean rollback) throws Exception {
        var before = verifyReleaseMedia(beforeRecord, rollback ? "当前版本" : "升级回退");
        var after = verifyReleaseMedia(afterRecord, rollback ? "升级回退" : "升级目标");
        validateVerifiedRelease(before, after, target, credentials, rollback);
    }

    public void validateVendorRollback(Map<String, Object> original, Map<String, Object> upgraded,
            Map<String, Object> backup, Map<String, Object> target, Map<String, String> credentials) throws Exception {
        var rollback = verifyReleaseMedia(original, "升级回退");
        requireRollbackPackage(rollback, backup, target);
        var upgrade = verifyReleaseMedia(upgraded, "原升级任务");
        if (Objects.equals(target.get("version"), rollback.get("version"))) {
            // A previous attempt may have switched Compose but not the database.
            // Check both sets of known images before allowing another restore.
            new OfflineComposeInstaller(host, compose, json, database)
                    .verifyGatewayResume(rollback, upgrade, target, credentials);
        } else validateVerifiedRelease(upgrade, rollback, target, credentials, true);
    }

    private void validateVerifiedRelease(Map<String, Object> before, Map<String, Object> after,
            Map<String, Object> target, Map<String, String> credentials, boolean rollback) throws Exception {
        if (!text(before, "version", "").matches("v[23]\\.\\d+\\.\\d+")
                || !text(after, "version", "").matches("v[23]\\.\\d+\\.\\d+")
                || text(before, "version", "").charAt(1) != text(after, "version", "").charAt(1))
            throw new IllegalArgumentException("企业版离线升级与回退仅支持相同主版本。");
        for (var pkg : List.of(before, after)) {
            if (!DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter")) || !"enterprise".equals(pkg.get("edition"))
                    || !Objects.equals(pkg.get("arch"), target.get("arch")))
                throw new IllegalArgumentException("企业版升级与回退需要架构匹配的两份原厂完整离线包。");
            DataEaseOfflinePackage.requireManagedDeployment(pkg, "restore");
        }
        if (!Objects.equals(before.get("version"), target.get("version")))
            throw new IllegalArgumentException("当前版本与回退离线包不一致。");
        if (Boolean.TRUE.equals(target.get("nativeInstallation"))) {
            verifyNativeLauncher(before, target, credentials);
        } else try {
            validateUninstall(target, credentials);
        } catch (IllegalStateException | IllegalArgumentException error) {
            throw new IllegalArgumentException("无法确认升级回退所需的安装记录、Compose 项目和 dectl 归属。请核对连接和原部署，勿直接替换应用。", error);
        }
        new OfflineComposeInstaller(host, compose, json, database).verifyVendorUpgrade(before, after, target, credentials, rollback);
    }

    static String originalLauncherDigest(Path original, String root) throws Exception {
        if (!java.nio.file.Files.isRegularFile(original, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                || java.nio.file.Files.size(original) > 1024 * 1024)
            throw new IllegalArgumentException("原版离线包缺少可核对的 dectl。");
        String base = Path.of(root).getParent().toString();
        String rendered = java.nio.file.Files.readString(original).replaceAll("(?m)^DE_BASE=.*$",
                java.util.regex.Matcher.quoteReplacement("DE_BASE=" + base));
        return sha256(rendered.getBytes(StandardCharsets.UTF_8));
    }

    private boolean verifyNativeLauncher(Map<String, Object> before, Map<String, Object> instance,
            Map<String, String> credentials) throws Exception {
        var files = new HashSet<>((List<?>) instance.getOrDefault("composeFiles", List.of()));
        files.remove(ComposeManager.RELEASE_OVERRIDE);
        if (!files.equals(Set.of("docker-compose.yml", "docker-compose-apisix.yml", "docker-compose-playwright.yml",
                "docker-compose-task.yml", "docker-compose-mysql.yml")) || !"builtin".equals(instance.get("dbMode")))
            throw new IllegalArgumentException("原厂接管仅支持完整单机企业版和内置 MySQL。");
        String root = path(text(instance, "path", ""));
        String actual = host.nativeLauncher(instance, credentials, "check-native", "");
        if ("managed".equals(actual)) return true;
        if (!actual.equals(originalLauncherDigest(Path.of(text(before, "contentRoot", "")).resolve("dectl"), root)))
            throw new IllegalArgumentException("主机上的 dectl 与当前版本离线包不符，未接管。请核对原包和安装目录。");
        String safe = host.capture(instance, credentials, "cd " + quote(root)
                + " && test ! -L .ops-runtime && test ! -e .ops-compose-release.yml && test ! -L .ops-compose-release.yml"
                + " && test ! -L .ops-runtime/dectl && test ! -L .ops-runtime/native-project"
                + " && { test ! -e .ops-runtime/dectl || { test -f .ops-runtime/dectl && test "
                + "\"$(sha256sum -- .ops-runtime/dectl | cut -d' ' -f1)\" = " + quote(sha256(vendorDectlProgram())) + "; }; }"
                + " && { test ! -e .ops-runtime/native-project || { test -f .ops-runtime/native-project && test "
                + "\"$(cat .ops-runtime/native-project)\" = " + quote(text(instance, "composeProject", ""))
                + "; }; } && printf ready || true");
        if (!"ready".equals(safe)) throw new IllegalArgumentException("发现未确认的版本覆盖或命令文件，已停止接管。");
        return false;
    }

    public void adoptNativeForUpgrade(Map<String, Object> record, Map<String, Object> instance,
            Map<String, String> credentials, Consumer<String> log) throws Exception {
        var before = media.verifiedPackage(record);
        if (verifyNativeLauncher(before, instance, credentials)) return;
        String original = originalLauncherDigest(Path.of(text(before, "contentRoot", "")).resolve("dectl"), text(instance, "path", ""));
        compose.verifyStopped(instance, credentials);
        new OfflineComposeInstaller(host, compose, json, database).prepareNativeLauncher(instance, credentials);
        if (!"managed".equals(host.nativeLauncher(instance, credentials, "adopt-native", original)))
            throw new IllegalStateException("未能切换原厂 dectl，未切换应用版本。");
        log.accept("已保留原厂 dectl。新命令会加载当前版本配置和自动任务保护，未接管卸载。");
    }

    public String validateVendorUpgradePlugins(Map<String, Object> target, Map<String, String> credentials,
            String releaseVersion) throws Exception {
        var plugins = new ArrayList<UpgradePlugin>();
        var incompatible = new ArrayList<String>();
        try (Connection connection = database.connect(target, credentials);
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT name, version, require_version, jar_name FROM xpack_plugin ORDER BY name, id")) {
            statement.setQueryTimeout(10);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String label = PluginMigrationService.pluginLabel(rows.getString(1), rows.getString(2));
                    String issue = PluginInstaller.dataEaseVersionIssue(
                            releaseVersion, Objects.toString(rows.getString(3), "").strip());
                    String jar = Objects.toString(rows.getString(4), "");
                    if (!issue.isEmpty()) incompatible.add(label + "（" + issue + "）");
                    else if (jar.length() > 255 || !jar.endsWith(".jar") || jar.contains("/") || jar.contains("\\")
                            || jar.chars().anyMatch(Character::isISOControl))
                        incompatible.add(label + "（插件文件登记无效）");
                    else plugins.add(new UpgradePlugin(label, jar));
                }
            }
        } catch (SQLException error) {
            String detail = switch (error.getErrorCode()) {
                case 1146 -> "元数据库缺少插件登记表，请核对当前实例的元数据库结构。";
                case 1044, 1045, 1142 -> "MySQL 拒绝读取插件登记，请核对实例保存的数据库账号和读取权限。";
                default -> error instanceof SQLTimeoutException
                        ? "读取插件登记超时，请检查内置 MySQL 状态后重试。"
                        : "无法读取插件登记，请先在实例管理验证数据库连接，再检查插件登记表是否可读。";
            };
            throw new SQLException(detail, error.getSQLState(), error.getErrorCode(), error);
        }
        if (!incompatible.isEmpty())
            throw new IllegalArgumentException("有 " + incompatible.size() + " 个插件无法随升级保留："
                    + summarizeUpgradePlugins(incompatible) + "。请在 DataEase 中核对插件并安装适配目标版本的插件。");
        if (plugins.isEmpty()) return "未发现已登记插件。";
        String directory = path(text(target, "path", "")) + "/data/plugin";
        String jars = plugins.stream().map(UpgradePlugin::jar).distinct().map(HostCommands::quote)
                .collect(java.util.stream.Collectors.joining(" "));
        Set<String> unreadable = new HashSet<>(host.capture(target, credentials, "cd " + quote(directory)
                + " 2>/dev/null || { printf '%s\\n' " + jars + "; exit 0; }; for jar in " + jars + "; do "
                + "if ! test -f \"$jar\" || ! test -r \"$jar\" || ! test -s \"$jar\"; "
                + "then printf '%s\\n' \"$jar\"; fi; done").lines().toList());
        if (!unreadable.isEmpty()) {
            var missing = plugins.stream().filter(plugin -> unreadable.contains(plugin.jar()))
                    .map(UpgradePlugin::label).toList();
            throw new IllegalArgumentException("以下插件文件缺失、为空或不可读："
                    + summarizeUpgradePlugins(missing) + "。请在 DataEase 中修复插件后重试。");
        }
        String labels = summarizeUpgradePlugins(plugins.stream().map(UpgradePlugin::label).toList());
        return "已核对 " + plugins.size() + " 个插件（" + labels
                + "），目标版本满足插件声明，文件可读。升级保留现有插件，请在升级后验证插件功能。";
    }

    private record UpgradePlugin(String label, String jar) {}

    private static String summarizeUpgradePlugins(List<String> labels) {
        int displayed = Math.min(labels.size(), 5);
        return String.join("、", labels.subList(0, displayed)) + (labels.size() > displayed ? "等" : "");
    }

    // A cold-copy rollback can be interrupted with MySQL stopped. Confirm
    // the original server UUID without starting either version of the database.
    public Inspection inspectV2RollbackTarget(Map<String, Object> original, Map<String, String> credentials,
            String upgradedVersion) throws Exception {
        var observed = inspectDeployment(original, credentials);
        var runtime = observed.instance();
        verifyDeploymentIdentity(original, runtime);
        String version = text(runtime, "version", "");
        boolean switched = !version.equals(original.get("version"));
        if (version.isBlank() || switched && !version.equals(upgradedVersion)
                || !ComposeManager.isVendorEnterprise(runtime)
                || !Objects.equals(original.get("dbName"), runtime.get("dbName")))
            throw new IllegalStateException("部署版本或数据库与原 V2 升级任务不一致，未执行回退。");
        var container = compose.databaseContainer(runtime, observed.credentials());
        runtime.put("databaseIdentity", text(original, "databaseIdentity", ""));
        // A stopped MySQL can be between the two directory renames. Only in
        // that window the verified original is the sole available data tree.
        var recovery = new V2PatchUpgrade(host, compose, database)
                .verifyRecovery(runtime, observed.credentials(), switched, container);
        if (recovery != V2PatchUpgrade.Recovery.BETWEEN)
            verifyManagedDatabaseIdentity(runtime, observed.credentials(), container);
        return observed;
    }

    // Saved on the original task. Directory layout alone cannot tell whether the
    // logical restore finished before the application was reopened for writes.
    public enum RollbackPhase { SWITCHING, WRITING, RESTORED, VERIFIED }

    public record UpgradeRecovery(Map<String, Object> instance, boolean backupRestored) {}

    public UpgradeRecovery recoverComponentUpgrade(Map<String, Object> oldMedia, Map<String, Object> newMedia,
            Map<String, Object> backup, Map<String, Object> original, Map<String, String> credentials,
            boolean gatewayRollbackStarted, Runnable markGatewayRollback, RollbackPhase phase,
            Consumer<RollbackPhase> checkpoint, Consumer<String> log) throws Exception {
        var before = media.verifiedPackage(oldMedia);
        var after = media.verifiedPackage(newMedia);
        requireRollbackPackage(before, backup, original);
        boolean gateway = DataEaseOfflinePackage.supportsGatewayUpgrade(before, after);
        if (!gateway && !DataEaseOfflinePackage.supportsV2ComponentUpgrade(before, after))
            throw new IllegalArgumentException("升级与回退介质与原任务不一致。");
        var manifest = backups.verify(backup);
        var installer = new OfflineComposeInstaller(host, compose, json, database);
        boolean originalInPlace = false;
        if (gateway) {
            var live = inspectRecoveryTarget(original, credentials);
            var runtime = live.instance();
            // The Compose override switches atomically, the database and resources do not.
            // Only an error before the first switch can skip restoring the backup.
            boolean oldRelease = Objects.equals(before.get("version"), runtime.get("version"));
            if (oldRelease && !gatewayRollbackStarted && phase == null) {
                installer.verifyVendorUpgrade(before, before, runtime, credentials, false);
                log.accept("尚未切换版本，直接启动升级前的服务。");
                service(runtime, credentials, true, true, log);
                installer.verifyRunningRelease(before, runtime, credentials, log);
                var result = inspect(runtime, credentials);
                validateRestoreTarget(original, result);
                return new UpgradeRecovery(result.instance(), false);
            }
            if (!oldRelease && !Objects.equals(after.get("version"), runtime.get("version")))
                throw new IllegalStateException("当前部署与本次升级的两个版本均不匹配，已停止回退。");
            if (!"整体备份".equals(manifest.get("scope")) || !"pause".equals(manifest.get("consistent"))
                    || !(manifest.get("resourceRoots") instanceof List<?> roots)
                    || !roots.contains(ComposeManager.ETCD_DATA)
                    || (!DataEaseOfflinePackage.v2GatewayRelease(after) && !roots.contains("data/driver"))
                    || !compose.gatewayBackupBinding(runtime, credentials, false).matches(manifest.get("gatewayBinding")))
                throw new IllegalStateException("网关配置与升级前不符，或整体备份缺少必要的恢复文件，已停止回退。");
            if (phase == RollbackPhase.RESTORED || phase == RollbackPhase.VERIFIED) {
                validateRestoreTarget(original, live);
                installer.verifyGatewayResume(before, after, runtime, credentials);
                return finishRestore(before, original, live, installer, true, true, checkpoint, log);
            }
            if (oldRelease) {
                installer.verifyGatewayResume(before, after, runtime, credentials);
                compose.stop(runtime, credentials, log);
                compose.holdForWrite(runtime, credentials, log);
                log.accept("已切回旧版配置，继续从原保护备份还原数据库、网关和资源。");
            } else {
                installer.verifyVendorUpgrade(after, before, runtime, credentials, true);
                compose.stop(runtime, credentials, log);
                compose.holdForWrite(runtime, credentials, log);
                // Persist intent before replacing the override so a retry cannot
                // start the old application against a partially upgraded schema.
                markGatewayRollback.run();
                installer.restoreGatewayRelease(original, runtime, credentials, before, after, log);
            }
        } else {
            if (!"整体备份".equals(manifest.get("scope")) || !"pause".equals(manifest.get("consistent"))
                    || !BackupService.belongsToDeployment(manifest, original))
                throw new IllegalStateException("升级前整体备份与原 V2 部署不一致，未执行回退。");
            var runtime = inspectV2RollbackTarget(original, credentials, text(after, "version", "")).instance();
            var container = compose.databaseContainer(runtime, credentials);
            var patch = new V2PatchUpgrade(host, compose, database);
            var layout = patch.verifyRecovery(runtime, credentials,
                    !Objects.equals(original.get("version"), runtime.get("version")), container);
            installer.verifyV2RollbackImages(before, runtime, credentials, false);
            var oldImage = installer.prepareV2RollbackMysql(before, runtime, credentials, log);
            boolean upgradedContainer = installer.upgradedMysql(after, runtime, container, oldImage);
            log.accept("已核对两版离线包、原 MySQL 身份和镜像、主机架构及升级前整体备份。");
            if (phase == RollbackPhase.RESTORED || phase == RollbackPhase.VERIFIED) {
                if (upgradedContainer || layout.hasOriginal() || container.restartDisabled() && !container.running())
                    throw new IllegalStateException("还原后的 MySQL 容器或目录已变化，请核对原库和自启策略。未重复还原。");
                installer.verifyV2MysqlImage(runtime, credentials, oldImage);
                var live = inspectRecoveryTarget(original, credentials);
                validateRestoreTarget(original, live);
                return finishRestore(before, original, live, installer, false, true, checkpoint, log);
            }
            if (layout == V2PatchUpgrade.Recovery.RESTORED && phase == null
                    || phase != null && layout == V2PatchUpgrade.Recovery.CURRENT
                    || phase == RollbackPhase.WRITING && (layout != V2PatchUpgrade.Recovery.RESTORED
                        || !"已停止".equals(runtime.get("status"))))
                throw new IllegalStateException("无法确认上次回退的写入进度。请核对原库、应用状态和回退记录，未覆盖数据。");
            if (layout.hasOriginal() && phase == null) checkpoint.accept(RollbackPhase.SWITCHING);
            compose.stop(runtime, credentials, log);
            compose.holdForWrite(runtime, credentials, log);
            var recovery = patch.restoreConfiguration(runtime, credentials, container,
                    !Objects.equals(original.get("version"), runtime.get("version")), upgradedContainer);
            var restored = compose.inspect(original, new LinkedHashMap<>(credentials));
            verifyDeploymentIdentity(original, restored);
            if (!Objects.equals(original.get("version"), restored.get("version"))
                    || !Objects.equals(original.get("arch"), restored.get("arch"))
                    || !Objects.equals(original.get("dbName"), restored.get("dbName"))
                    || !ComposeManager.isVendorEnterprise(restored))
                throw new IllegalStateException("旧版部署配置未成功恢复。");
            installer.verifyV2RollbackImages(before, restored, credentials, true);
            originalInPlace = recovery == V2PatchUpgrade.Recovery.CURRENT;
            if (originalInPlace) {
                var current = compose.databaseContainer(restored, credentials);
                if (!Objects.equals(before.get("version"), restored.get("version")) || !container.id().equals(current.id()))
                    throw new IllegalStateException("旧版部署或 MySQL 容器已变化，已保留原库。请核对原版本和部署配置。");
                verifyManagedDatabaseIdentity(runtime, credentials, current);
            }
            patch.restoreDatabase(restored, credentials, recovery, container.id(), upgradedContainer, log);
            installer.recreateV2Mysql(restored, credentials, oldImage, log);
            if (originalInPlace && container.restartDisabled()
                    && container.id().equals(compose.databaseContainer(restored, credentials).id()))
                throw new IllegalStateException("原 MySQL 在回退时被重新启动，未确认自启策略已恢复。请停止人工操作后重试。");
        }
        var observed = inspectRecoveryTarget(original, credentials);
        validateRestoreTarget(original, observed);
        // Rolling back a component upgrade stays on the original deployment.
        if ("rehearsal".equals(original.get("environmentPurpose")) || "演练".equals(original.get("tag")))
            observed.instance().put("restorePurpose", "rehearsal");
        if (gateway && gatewayRollbackStarted && Boolean.FALSE.equals(observed.instance().get("metadataDatabasePresent"))) {
            observed.instance().put("protectionRecovery", true);
            createMissingProtectionDatabase(observed.instance(), observed.credentials(), backup);
        }
        if (originalInPlace) {
            if (!Boolean.TRUE.equals(observed.instance().get("metadataDatabasePresent")))
                throw new IllegalStateException("原 MySQL 中未找到元数据库，未覆盖原库。请核对数据库和保护备份后再恢复。");
            log.accept("原库和旧版配置尚未切换，保留现有数据和资源，跳过整体备份还原。");
        } else {
            checkpoint.accept(RollbackPhase.WRITING);
            backups.restore(backup, observed.instance(), observed.credentials(), log);
            // Never start the application unless a retry can prove the write completed.
            checkpoint.accept(RollbackPhase.RESTORED);
        }
        return finishRestore(before, original, observed, installer, gateway, !originalInPlace, checkpoint, log);
    }

    private UpgradeRecovery finishRestore(Map<String, Object> before, Map<String, Object> original,
            Inspection observed, OfflineComposeInstaller installer, boolean gateway, boolean restored,
            Consumer<RollbackPhase> checkpoint, Consumer<String> log) throws Exception {
        if (Boolean.FALSE.equals(observed.instance().get("metadataDatabasePresent")))
            throw new IllegalStateException("原元数据库缺失，请核查回退现场。未重复还原。");
        if (!gateway) installer.verifyV2RollbackImages(before, observed.instance(), observed.credentials(), true);
        if ("运行中".equals(observed.instance().get("status"))) {
            log.accept("应用已运行，复核部署和自动任务保护，不重复还原。");
            validateDatabaseAutomation(observed.instance(), observed.credentials());
            compose.verifyGuard(observed.instance(), observed.credentials());
            compose.verifyEnterprise(observed.instance(), observed.credentials(), false);
            compose.businessAddress(observed.instance(), observed.credentials());
            compose.verifyProxy(observed.instance(), observed.credentials());
        } else {
            compose.holdForWrite(observed.instance(), observed.credentials(), log);
            validateDatabaseAutomation(observed.instance(), observed.credentials());
            compose.startGuarded(observed.instance(), observed.credentials(), log, false);
        }
        Inspection result = null;
        try {
            result = inspect(observed.instance(), observed.credentials());
            validateRestoreTarget(original, result);
            installer.verifyRunningRelease(before, result.instance(), result.credentials(), log);
            compose.managedBoot(result.instance(), result.credentials(), false, log);
        } catch (Exception failure) {
            if (!uncertainCompletion(failure)) {
                try {
                    var current = result != null ? result.instance()
                            : compose.inspect(observed.instance(), new LinkedHashMap<>(observed.credentials()));
                    verifyDeploymentIdentity(original, current);
                    compose.stopAfterFailedStart(current, observed.credentials(), log, failure);
                } catch (Exception unconfirmed) {
                    failure.addSuppressed(unconfirmed);
                    log.accept("无法确认回退目标身份，未自动停服。请核对应用和自启设置。");
                }
            }
            throw failure;
        }
        if (restored) checkpoint.accept(RollbackPhase.VERIFIED);
        if (!gateway) new V2PatchUpgrade(host, compose, database).removeRecoveredJournal(result.instance(), result.credentials());
        log.accept("已核验旧版 DataEase、内置 MySQL 及自动任务暂停状态。");
        return new UpgradeRecovery(result.instance(), restored);
    }

    public void verifyGatewayRelease(Map<String, Object> pkg, Map<String, Object> instance,
            Map<String, String> credentials, Consumer<String> log) throws Exception {
        new OfflineComposeInstaller(host, compose, json, database).verifyRunningRelease(pkg, instance, credentials, log);
    }

    private void requireRollbackPackage(
            Map<String, Object> pkg, Map<String, Object> backup, Map<String, Object> target) {
        boolean vendor = ComposeManager.isVendorEnterprise(target);
        if (ComposeManager.isManagedEnterprise(target) && !vendor || vendor != "enterprise".equals(pkg.get("edition")))
            throw new IllegalArgumentException("回退离线包的版本类型与目标部署不一致。");
        DataEaseOfflinePackage.requireManagedDeployment(pkg, "restore");
        if (!DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter"))
                || !Objects.equals(pkg.get("version"), backup.get("version"))
                || !Objects.equals(pkg.get("arch"), target.get("arch"))
                || !text(pkg, "version", "")
                        .substring(0, 3)
                        .equals(text(target, "version", "").substring(0, 3)))
            throw new IllegalArgumentException("版本回退需与保护备份精确版本、架构匹配的内置Compose离线包，且只能在同一主版本内执行");
    }

    public void rollbackApplication(
            Map<String, Object> packageRecord,
            Map<String, Object> backup,
            Map<String, Object> target,
            Map<String, String> credentials,
            Consumer<String> log)
            throws Exception {
        Map<String, Object> pkg = media.verifiedPackage(packageRecord);
        requireRollbackPackage(pkg, backup, target);
        new OfflineComposeInstaller(host, compose, json, database)
                .install(pkg, target, credentials, true, log, InstallProgress.NONE);
    }

    public void validateMigration(Map<String, Object> source, Map<String, Object> target)
            throws Exception {
        if (!DataEaseVersionValidator.isSupportedV2Source(text(source, "version", "")))
            throw new IllegalArgumentException("无法确认源版本符合迁移要求。请选择 v2.10.26 及以上的 V2 实例。");
        if (!DataEaseVersionValidator.isV3Target(text(target, "version", "")))
            throw new IllegalArgumentException("目标必须为已安装的精确V3版本");
        if (!text(source, "dbType", "").equals("MySQL")
                || !text(target, "dbType", "").equals("MySQL"))
            throw new IllegalArgumentException("V2迁移只支持MySQL到MySQL");
        if (!supportedDeployment(source) || !supportedDeployment(target))
            throw new IllegalArgumentException("源端与目标均需为可识别的单应用与MySQL Compose部署");
        String a = path(text(source, "path", "")), b = path(text(target, "path", ""));
        boolean sameHost =
                text(source, "host", "").equalsIgnoreCase(text(target, "host", ""))
                        || text(source, "connection", "").equals("local")
                                && text(target, "connection", "").equals("local");
        if (sameHost && (Path.of(a).startsWith(Path.of(b)) || Path.of(b).startsWith(Path.of(a))))
            throw new IllegalArgumentException("同机源目标安装目录不能相同或互相包含");
        String sourceIdentity = text(source, "databaseIdentity", ""),
                targetIdentity = text(target, "databaseIdentity", "");
        boolean sharedDatabase = !sourceIdentity.isBlank() && !targetIdentity.isBlank()
                ? sourceIdentity.equals(targetIdentity)
                : text(source, "dbHost", "").equalsIgnoreCase(text(target, "dbHost", ""))
                        && text(source, "dbPort", "3306").equals(text(target, "dbPort", "3306"))
                        && text(source, "dbName", "").equals(text(target, "dbName", ""));
        if (sharedDatabase)
            throw new IllegalArgumentException("源与目标数据库不能相同");
    }

    public void validateMigrationEndpoints(Map<String, Object> source, Map<String, String> sc,
            Map<String, Object> target, Map<String, String> tc) throws Exception {
        for (var endpoint : List.of(Map.entry(source, sc), Map.entry(target, tc))) {
            String side = endpoint.getKey() == source ? "V2 源端" : "V3 目标端";
            Inspection actual = OperationDiagnostic.at("复核" + side, () ->
                    inspect(endpoint.getKey(), new LinkedHashMap<>(endpoint.getValue())));
            validateMigrationIdentity(endpoint.getKey(), actual, side);
            var draft = endpoint.getKey();
            var observed = actual.instance();
            if (!ComposeManager.matchesRegisteredPort(draft, observed)) {
                String expected = text(draft, "port", ""), current = text(observed, "port", "");
                String reason = !current.isBlank() && !expected.isBlank() && !expected.equals(current)
                        ? "业务端口已从 " + expected + " 变为 " + current + "。"
                        : "的应用端口映射已变化或无法确认。";
                throw OperationDiagnostic.failure("复核" + side, "核对业务端口", side + reason,
                        "请核对 Compose 的宿主机端口和容器端口，恢复原映射后再核查。");
            }
            if (!ComposeManager.isManagedEnterprise(observed)) {
                // Old registrations lack the container port. Pin the observed mapping in
                // the working copies before shutdown, then check it again before writing.
                if (!text(observed, "applicationTargetPort", "").isBlank()) {
                    draft.put("applicationTargetPort", observed.get("applicationTargetPort"));
                    draft.put("businessPorts", observed.get("businessPorts"));
                }
            }
            for (String field : List.of("runtimeDbUrl", "runtimeDbUser", "runtimeDbPassword"))
                if (!Objects.equals(endpoint.getValue().get(field), actual.credentials().get(field)))
                    throw OperationDiagnostic.failure("复核" + side, "比较应用数据库连接",
                            side + "的应用数据库连接与接入记录不一致。", "在实例管理中核对该端连接设置并重新验证。");
        }
    }

    public void validateMigrationIdentity(Map<String, Object> expected, Inspection actual) {
        validateMigrationIdentity(expected, actual, "实例");
    }

    private void validateMigrationIdentity(Map<String, Object> expected, Inspection actual, String side) {
        for (String field : List.of("hostIdentity", "databaseIdentity", "version", "path",
                "composeProject", "applicationService", "databaseService"))
            if (!Objects.equals(expected.get(field), actual.instance().get(field))) {
                String label = switch (field) {
                    case "hostIdentity" -> "主机标识";
                    case "databaseIdentity" -> "数据库标识";
                    case "version" -> "DataEase 版本";
                    case "path" -> "安装目录";
                    case "composeProject" -> "Compose 项目";
                    case "applicationService" -> "应用服务名";
                    default -> "数据库服务名";
                };
                throw OperationDiagnostic.failure("复核" + side, "核对接入记录与当前环境",
                        side + "的" + label + "与接入记录不一致。", "确认连接指向预期环境，再到实例管理中验证并保存连接。");
            }
    }

    /** Stopping the actuator mid-run can leave an unresolvable V2 log in V3. */
    public void checkSourceSyncIdle(Map<String, Object> source, Map<String, String> credentials) throws Exception {
        OperationDiagnostic.at("源 V2 同步执行状态", "核对同步执行记录，避免停服中断写入", () -> {
            try (Connection c = database.connect(source, credentials)) {
                requireIdleSync(c, () -> {
                    if (!ComposeManager.isManagedEnterprise(source)) return "该部署未纳管独立同步执行器";
                    try {
                        return compose.runningMigrationServices(source, credentials).contains("task-actuator")
                                ? "同步执行器容器运行中" : "同步执行器容器未运行";
                    } catch (Exception unavailable) {
                        return "未能核实同步执行器状态";
                    }
                });
                return true;
            }
        });
    }

    static void requireIdleSync(Connection connection, java.util.function.Supplier<String> executor) throws SQLException {
        try (Statement check = connection.createStatement()) {
            check.setQueryTimeout(15);
            try (ResultSet rs = check.executeQuery("SELECT 1 FROM information_schema.tables "
                    + "WHERE table_schema=DATABASE() AND table_name='per_sync_task_log'")) {
                if (!rs.next()) return;
            }
            var fields = new HashSet<String>();
            try (ResultSet schema = check.executeQuery("SELECT * FROM per_sync_task_log WHERE 1=0")) {
                var meta = schema.getMetaData();
                for (int i = 1; i <= meta.getColumnCount(); i++)
                    fields.add(meta.getColumnName(i).toLowerCase(Locale.ROOT));
            }
            String id = List.of("job_id", "task_id", "id").stream().filter(fields::contains).findFirst().orElse("NULL");
            String start = List.of("executor_start_time", "start_time", "create_time").stream()
                    .filter(fields::contains).findFirst().orElse("NULL");
            String activity = List.of("heartbeat_time", "update_time", "executor_end_time").stream()
                    .filter(fields::contains).findFirst().orElse("NULL");
            String task;
            try (ResultSet rs = check.executeQuery("SELECT " + id + "," + start + "," + activity
                    + " FROM per_sync_task_log WHERE status IN ('RUNNING','Running','running') ORDER BY 2 DESC LIMIT 1")) {
                if (!rs.next()) return;
                task = syncRecord(rs.getString(1), rs.getString(2), rs.getString(3));
            }
            String writes = "无法确认写入状态";
            try (ResultSet tx = check.executeQuery("SELECT 1 FROM information_schema.innodb_trx t "
                    + "JOIN information_schema.processlist p ON p.id=t.trx_mysql_thread_id "
                    + "WHERE p.db=DATABASE() AND t.trx_rows_modified>0 LIMIT 1")) {
                writes = tx.next() ? "当前库有未提交的写入" : "当前库未发现未提交写入，外部目标仍需核实";
            } catch (SQLException unavailable) {
                // Limited accounts may not be allowed to read other transactions.
            }
            throw OperationDiagnostic.failure("源 V2 同步执行状态", "检查 V2 同步日志中的运行记录",
                    task + "仍标记为运行中。" + executor.get() + "。" + writes + "。",
                    "请核对 V2 同步执行器和目标库写入。任务执行中请等待结束。若已停止，请在 V2 处理遗留记录后重试。");
        }
    }

    static String syncRecord(String id, String start, String activity) {
        return "V2 同步任务 " + (id != null && id.matches("[a-zA-Z0-9_-]{1,64}") ? id : "（编号未知）")
                + "（开始 " + syncTime(start) + "，最近活动 " + syncTime(activity) + "）";
    }

    private static String syncTime(String value) {
        if (value == null || !value.matches("[1-9][0-9]{9}([0-9]{3})?")) return "无记录";
        var time = java.time.Instant.ofEpochMilli(Long.parseLong(value) * (value.length() == 10 ? 1000 : 1));
        return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX")
                .withZone(java.time.ZoneId.systemDefault()).format(time);
    }

    public void validateMigrationPlugins(Map<String, Object> source, Map<String, String> credentials,
            Map<String, Object> target) throws Exception {
        try (var connection = database.connect(source, credentials)) {
            migration.validateSourcePlugins(connection, text(target, "path", ""));
        }
    }

    public void validateMigrationSchemas(Map<String, Object> source, Map<String, String> sc,
            Map<String, Object> target, Map<String, String> tc) throws Exception {
        migration.validateDependencies(text(target, "path", ""));
        try (var sourceRoute = database.route(source, sc); var targetRoute = database.route(target, tc)) {
            migration.validateSchemas(sourceRoute.databaseInfo(sc), targetRoute.databaseInfo(tc));
        }
        backups.validateMigrationResources(source, sc, target, tc);
        try (Connection a = database.connect(source, sc);
                Connection b = database.connect(target, tc)) {
            String sourceId = databaseIdentity(a), targetId = databaseIdentity(b);
            if (sourceId.equals(targetId))
                throw new IllegalArgumentException("两端实际指向同一MySQL数据库，已阻止覆盖");
            migration.validateSourcePlugins(a, text(target, "path", ""));
            DatabaseArchive.requireNoEnabledEvents(a);
            DatabaseArchive.requireNoEnabledEvents(b);
            DatabaseRebuildPrivileges.require(b);
        }
    }

    public int validateMigrationExcelTables(Map<String, Object> source, Map<String, String> credentials)
            throws Exception {
        return new SharedEngineConfiguration(json, database).validateExcelTables(source, credentials).size();
    }

    public void validateDatabaseAutomation(Map<String, Object> instance, Map<String, String> credentials)
            throws Exception {
        try (Connection connection = database.connect(instance, credentials)) {
            DatabaseArchive.requireNoEnabledEvents(connection);
        }
    }

    /** True only if this start verified the scheduler guard in standby. */
    public boolean service(
            Map<String, Object> i,
            Map<String, String> c,
            boolean start,
            boolean applyGuard,
            Consumer<String> log)
            throws Exception {
        if (!start) {
            compose.stop(i, c, log);
            return false;
        }
        var observed = Boolean.TRUE.equals(i.get("migrationDatabaseStopped"))
                ? verifyStoppedMigrationSource(i, c) : null;
        return startServices(i, c, applyGuard, log, observed, false);
    }

    /** A manual start observes the deployment once under the task lock. */
    public boolean startApplication(Map<String, Object> instance, Map<String, String> credentials,
            boolean applyGuard, Consumer<String> log) throws Exception {
        var observed = inspectForStart(instance, credentials);
        validateMigrationIdentity(instance, observed);
        if ("运行中".equals(observed.instance().get("status"))) return false;
        if (applyGuard) log.accept("按原 Compose 配置启动并核验自动任务保护。");
        startServices(instance, credentials, applyGuard, log, observed, true);
        return true;
    }

    private boolean startServices(Map<String, Object> i, Map<String, String> c, boolean applyGuard,
            Consumer<String> log, Inspection observed, boolean manualStart) throws Exception {
        boolean databaseStarted = false;
        try {
            boolean stopped = observed != null && Boolean.TRUE.equals(observed.instance().get("migrationDatabaseStopped"));
            if (stopped || Boolean.TRUE.equals(i.get("migrationDatabaseStopped"))) {
                if (stopped) {
                    log.accept("启动内置 MySQL，核对数据库身份。");
                    databaseStarted = compose.setMigrationDatabaseRunning(i, c, true);
                }
                awaitMigrationDatabase(i, c);
            }
            if (applyGuard) {
                validateDatabaseAutomation(i, c);
                compose.startGuarded(i, c, log);
                return true;
            }
            return compose.startExisting(i, c, log);
        } catch (Exception failure) {
            if (databaseStarted && !uncertainCompletion(failure)) {
                try {
                    if (manualStart) compose.verifyBeforeDatabaseStart(i, c);
                    else compose.verifyStopped(i, c);
                    compose.setMigrationDatabaseRunning(i, c, false);
                } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
    }

    public BackupService.CreatedBackup protectionBackup(Map<String, Object> i, Map<String, String> c,
            Consumer<String> log) throws Exception {
        return backup(i, c, "整体备份", false, BackupService.Mode.PROTECTION, log);
    }

    public BackupService.CreatedBackup backup(Map<String, Object> i, Map<String, String> c, String scope,
            boolean includeImages, BackupService.Mode mode, Consumer<String> log) throws Exception {
        return backupInspected(i, inspectBackupSource(i, c, scope), scope, includeImages, mode, log);
    }

    /** Reuse only the inspection from this task, before any service state change. */
    public BackupService.CreatedBackup backupInspected(Map<String, Object> i, Inspection found, String scope,
            boolean includeImages, BackupService.Mode mode, Consumer<String> log) throws Exception {
        Map<String, Object> actual = found.instance();
        validateBackupIdentity(i, found, scope);
        requireBackupScope(actual, scope);
        return backups.create(actual, found.credentials(), scope, includeImages, mode, redact(found.credentials(), log));
    }

    public void validateBackupIdentity(Map<String, Object> registered, Inspection observed, String scope) {
        if ("资源备份".equals(scope)) {
            verifyDeploymentIdentity(registered, observed.instance());
            if (!Objects.equals(registered.get("version"), observed.instance().get("version")))
                throw new IllegalArgumentException("资源来源的版本已变化，请先验证并保存连接。");
        } else validateMigrationIdentity(registered, observed, "备份来源");
        if (ComposeManager.isVendorEnterprise(registered) != ComposeManager.isVendorEnterprise(observed.instance())
                || registered.containsKey("composeFiles")
                        && !Objects.equals(registered.get("composeFiles"), observed.instance().get("composeFiles")))
            throw new IllegalArgumentException("部署方式或 Compose 文件清单已变化，请先在实例管理中验证并保存连接。");
    }

    public void checkEnterpriseProtection(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        if (!ComposeManager.isVendorEnterprise(instance)) return;
        OperationDiagnostic.at("核对企业版网关与备份目录", "检查 etcd 容器归属、数据挂载和网关配置", () -> {
            backups.checkEnterpriseProtection(instance, credentials);
            return true;
        });
    }

    public boolean resumeBackupServices(Map<String, Object> instance, Map<String, String> credentials,
            List<String> running, Consumer<String> log) throws Exception {
        var observed = inspectBackupSource(instance, credentials, "资源备份");
        validateBackupIdentity(instance, observed, "资源备份");
        return compose.restoreMigrationServices(instance, credentials, running, log);
    }

    public Inspection inspectBackupSource(Map<String, Object> i, Map<String, String> c, String scope) throws Exception {
        if (!"资源备份".equals(scope)) return inspect(i, c);
        var credentials = new LinkedHashMap<>(c);
        return new Inspection(compose.inspect(i, credentials), credentials);
    }

    public static boolean metadataOnly(Map<String,Object> instance, String scope) {
        return "数据备份".equals(scope) && "MySQL".equals(instance.get("dbType"))
                && !text(instance, "databaseIdentity", "").isBlank() && !backupScopeIssue(instance).isEmpty();
    }

    public void requireBackupScope(Map<String, Object> actual, String scope) {
        if ("资源备份".equals(scope) || metadataOnly(actual, scope)) return;
        String issue = backupScopeIssue(actual);
        if (!issue.isEmpty()) throw new IllegalArgumentException(issue);
    }

    public static String backupScopeIssue(Map<String, Object> actual) {
        Map<?, ?> env = actual.get("environmentConfig") instanceof Map<?, ?> e ? e : Map.of();
        if (!"MySQL".equals(actual.get("dbType")))
            return "当前元数据库不是 MySQL，可先备份资源文件，数据库需使用对应的备份工具。";
        if ("cluster".equals(env.get("deployment")) || "multi-node".equals(env.get("deployment")))
            return "当前为多节点部署，可归档所选节点的资源。整套部署需同时保护其余节点。";
        if (!"single-compose".equals(env.get("deployment")))
            return "尚未确认部署方式。请先验证实例连接，再核对环境组成。";
        if ("external".equals(env.get("engineMode")))
            return "已识别到独立数据引擎或无法证明引擎与元数据库共库。可先备份资源，另行备份该引擎。";
        if (!"shared".equals(env.get("engineMode")))
            return "未能确认数据引擎与元数据库共库。可先备份资源，再通过实例详情核对数据引擎配置。";
        return "";
    }

    public Map<String, Object> validateRestore(
            Map<String, Object> record, Map<String, Object> target, Map<String, String> credentials)
            throws Exception {
        return backups.validateRestore(record, target, credentials);
    }

    public Map<String, Object> reverifyBackup(Map<String, Object> record) throws Exception {
        return backups.reverify(record);
    }

    public Map<String, Object> verifyBackup(Map<String, Object> record) throws Exception {
        return backups.verify(record);
    }

    public Path exportBackup(Map<String, Object> record, char[] password) throws Exception {
        return backups.exportPortable(record, password);
    }

    public Map<String, Object> importBackup(Map<String, Object> record, char[] password) throws Exception {
        return backups.importBackup(record, password);
    }

    public void restore(
            Map<String, Object> backup,
            Map<String, Object> target,
            Map<String, String> c,
            Consumer<String> log, Runnable beforeWrite)
            throws Exception {
        backups.restore(backup, target, c, redact(c, log), beforeWrite);
    }

    public void migrate(
            Map<String, Object> source,
            Map<String, String> sc,
            Map<String, Object> target,
            Map<String, String> tc,
            boolean copyLogs,
            Consumer<String> log,
            Consumer<MigrationService.Phase> progress,
            Runnable targetWriteStarted,
            Consumer<List<Map<String, Object>>> comparison)
            throws Exception {
        Consumer<String> safeLog = redact(sc, redact(tc, log));
        safeLog.accept("正在复核 V2 源实例与 V3 目标实例的连接和部署身份。");
        validateMigrationEndpoints(source, sc, target, tc);
        safeLog.accept("正在检查两端数据库结构，并确认源库和目标库相互独立。");
        validateMigrationSchemas(source, sc, target, tc);
        validateMigration(source, target);
        safeLog.accept("正在确认 V2 应用已停止写入。");
        compose.verifyStopped(source, sc);
        safeLog.accept("正在确认 V3 应用已停止写入。");
        compose.verifyStopped(target, tc);
        var engine = new SharedEngineConfiguration(json, database);
        safeLog.accept("正在记录源端 Excel 引擎表状态，供迁移后比对。");
        var excelTables = engine.snapshotExcelTables(source, sc);
        Map<String, Long> before;
        try (var connection = database.connect(source, sc)) {
            before = MigrationComparison.capture(connection, excelTables);
        }
        safeLog.accept("正在建立两端 JDBC 迁移连接。");
        try (var sourceRoute = database.route(source, sc); var targetRoute = database.route(target, tc)) {
            MigrationRequest request = new MigrationRequest(
                    host.server(source, sc), sourceRoute.databaseInfo(sc),
                    host.server(target, tc), targetRoute.databaseInfo(tc), copyLogs);
            migration.executeWithSchedulingGuard(request, new MigrationJob(safeLog), progress, () -> {
                targetWriteStarted.run();
                safeLog.accept("开始替换目标资源；从此阶段起目标可能已发生写入。");
                for (String relative : List.of("i18n", "font", "exportData", "map", "geo", "appearance",
                        "static-resource", "plugin"))
                    host.run(target, tc,
                            "rm -rf -- " + quote(path(text(target, "path", "")) + "/data/" + relative),
                            line -> {});
            });
        }
        progress.accept(MigrationService.Phase.ENGINE);
        engine.relocate(source, sc, target, tc);
        var migrated = engine.snapshotExcelTables(target, tc);
        try (var connection = database.connect(target, tc)) {
            var rows = MigrationComparison.compare(before, MigrationComparison.capture(connection, migrated));
            comparison.accept(rows);
            long different = rows.stream().filter(row -> "different".equals(row.get("status"))).count();
            long missing = rows.stream().filter(row -> "unknown".equals(row.get("status"))).count();
            safeLog.accept("迁移前后业务数量对比共 " + rows.size() + " 项，差异 " + different
                    + " 项，未核对 " + missing + " 项。请在任务详情核对业务结果。");
        }
        if (!excelTables.equals(migrated))
            throw new IllegalStateException("V3 的本地 Excel / CSV 工作表引用或行数与 V2 不一致。");
        safeLog.accept("已将共库引擎与内置Demo数据源重绑定至目标应用实际数据库连接，业务外部数据源保持原配置");
        if (!excelTables.references().isEmpty())
            safeLog.accept("已核对 " + excelTables.references().size() + " 个本地 Excel / CSV 数据源，"
                    + excelTables.counts().size() + " 张工作表行数与 V2 一致。");
    }

    private static final String READ_OFFLINE_PACKAGE = "读取离线包入库记录";
    private static final String PREPARE_DOCKER = "准备 Docker 与 Compose";
    private static final String DISTRIBUTE_OFFLINE_PACKAGE = "分发并核验离线包";
    private static final String EXECUTE_OFFLINE_DEPLOYMENT = "执行离线部署";

    public static List<String> installStageTitles(boolean offlineCompose, boolean upgrade) {
        return installStageTitles(offlineCompose, upgrade, false);
    }

    public static List<String> installStageTitles(boolean offlineCompose, boolean upgrade, boolean external) {
        var stages = new ArrayList<String>();
        stages.add(READ_OFFLINE_PACKAGE);
        if (offlineCompose) {
            if (!upgrade) stages.add(PREPARE_DOCKER);
            stages.addAll(OfflineComposeInstaller.stageTitles(upgrade, external));
        } else stages.addAll(List.of(DISTRIBUTE_OFFLINE_PACKAGE, EXECUTE_OFFLINE_DEPLOYMENT));
        return stages;
    }

    public static boolean usesVendorInstaller(Map<String, Object> target) {
        return VendorInstaller.ordinary(target);
    }

    public static List<String> vendorInstallStageTitles(boolean external) {
        var stages = new ArrayList<>(List.of(READ_OFFLINE_PACKAGE, VendorInstaller.STAGE, VendorInstaller.RUN));
        stages.addAll(OfflineComposeInstaller.stageTitles(false, external));
        return stages;
    }

    public interface InstallProgress {
        InstallProgress NONE = new InstallProgress() {};

        default void start(String title, int milestone) {}
        default void detail(String result) {}
        default void directoryClaimed() {}
        default void beforeVendorSwitch() {}
        default void databaseCreated(Map<String, Object> target, Map<String, String> credentials) throws Exception {}
        default void complete(String result) {}
    }

    public void install(
            Map<String, Object> packageRecord,
            Map<String, Object> config,
            Map<String, String> creds,
            boolean upgrade,
            Consumer<String> log)
            throws Exception {
        install(packageRecord, config, creds, upgrade, log, InstallProgress.NONE);
    }

    public void install(
            Map<String, Object> packageRecord, Map<String, Object> config, Map<String, String> creds,
            boolean upgrade, Consumer<String> log, InstallProgress progress) throws Exception {
        progress.start(READ_OFFLINE_PACKAGE, 20);
        Map<String, Object> pkg = media.verifiedPackage(packageRecord);
        if ("external".equals(config.get("dbMode"))) {
            if (upgrade || !"install".equals(config.get("operationPurpose"))
                    || !DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter"))
                    || text(config, "databaseIdentity", "").isBlank())
                throw new IllegalArgumentException("外部 MySQL 只支持通过空库检查的全新安装。");
            validateExternalSettings(config, creds);
        }
        if (!"MySQL".equals(config.get("dbType")))
            throw new IllegalArgumentException("当前自动部署仅支持 MySQL。");
        if (!"已校验".equals(pkg.get("status"))
                || !Integer.valueOf(1).equals(pkg.get("operationsProtocol")))
            throw new IllegalArgumentException("此离线包未提供可执行的operationsProtocol=1非交互安装适配入口");
        String purpose =
                upgrade
                        ? "upgrade"
                        : "restore".equals(config.get("operationPurpose")) ? "restore" : "install";
        DataEaseOfflinePackage.requireManagedDeployment(pkg, purpose);
        if (!(pkg.get("purposes") instanceof List<?> purposes) || !purposes.contains(purpose))
            throw new IllegalArgumentException("离线包不允许当前用途");
        if (!Objects.equals(pkg.get("arch"), config.get("arch")))
            throw new IllegalArgumentException("离线包架构不匹配");
        if (!(pkg.get("dbTypes") instanceof List<?> dbTypes)
                || !dbTypes.contains(config.get("dbType")))
            throw new IllegalArgumentException("离线包不支持目标元数据库");
        if (upgrade) {
            String current = text(config, "version", "").replace("v", "");
            String target = text(pkg, "version", "").replace("v", "");
            if (current.charAt(0) != target.charAt(0))
                throw new IllegalArgumentException("跨主版本请使用V2到V3迁移");
            if (compareVersions(target, current) <= 0)
                throw new IllegalArgumentException("升级目标版本必须更高");
        }
        progress.complete("已读取 " + pkg.get("version") + " 的入库校验结果，并核对目标架构与数据库。");
        if (DataEaseOfflinePackage.ADAPTER.equals(pkg.get("adapter"))) {
            if (!upgrade) {
                boolean scripted = VendorInstaller.ordinary(config) && "install".equals(config.get("operationPurpose"));
                progress.start(scripted ? VendorInstaller.STAGE : PREPARE_DOCKER, 30);
                var runtime = new OfflineDockerRuntime(host);
                var planned = runtime.probe(config, creds, pkg);
                if (!planned.identity().equals(config.get("hostIdentity"))
                        || planned.bootstrap() != Boolean.TRUE.equals(config.get("runtimeBootstrap"))
                        || !planned.arch().equals(config.get("arch")))
                    throw new IllegalStateException("目标服务器或 Docker 环境已变化，请重新预检查。");
                requireSeparateDockerPaths(config, creds, !planned.bootstrap());
                if (config.containsKey("sameHostSourceProject"))
                    requireSeparateMigrationDirectories(config, creds);
                if (scripted) {
                    if (planned.mode() == OfflineDockerRuntime.Mode.REPAIR) {
                        runtime.install(pkg, config, creds, planned, log);
                        planned = runtime.probe(config, creds, pkg);
                    }
                    if (!planned.bootstrap() && (hasDataEase(config, creds) || !VendorInstaller.ordinary(config)))
                        throw new IllegalStateException("目标主机的部署发生变化，请重新预检查。");
                    var installer = new OfflineComposeInstaller(host, compose, json, database);
                    installer.checkDirectory(config, creds, path(text(config, "path", "")), true);
                    var vendor = new VendorInstaller(host);
                    progress.directoryClaimed();
                    vendor.claim(config, creds);
                    vendor.run(pkg, config, creds, planned, progress, log);
                    if (hasDataEase(config, creds) || !VendorInstaller.ordinary(config))
                        throw new IllegalStateException("检测到其他 DataEase 部署，未启动新实例。");
                    installer.install(pkg, config, creds, false, log, progress);
                    return;
                }
                String runtimeResult;
                if (planned.mode() == OfflineDockerRuntime.Mode.COMPOSE)
                    throw new IllegalStateException("现有 Compose 不可用，请先修复原 Docker 环境。");
                if (planned.bootstrap()) {
                    runtime.install(pkg, config, creds, planned, log);
                    runtimeResult = planned.mode() == OfflineDockerRuntime.Mode.REPAIR
                            ? "已补回 Docker 与 Compose 命令文件，原 Docker 服务继续运行。"
                            : "已从离线包安装 Docker 与 Compose，Docker 服务已启动。";
                } else {
                    runtimeResult = "已复用目标服务器的 Docker 与 Compose " + planned.composeVersion() + "。";
                    log.accept(runtimeResult);
                }
                config.put("hostIdentity", hostIdentity(config, creds));
                if (hasDataEase(config, creds))
                    throw new IllegalStateException("目标服务器已存在 DataEase 容器，已停止新安装。");
                progress.complete(runtimeResult);
            }
            new OfflineComposeInstaller(host, compose, json, database)
                    .install(pkg, config, creds, upgrade, log, progress);
            return;
        }
        progress.start(DISTRIBUTE_OFFLINE_PACKAGE, 40);
        Path content = Path.of(text(pkg, "contentRoot", ""));
        Path archive = Files.createTempFile("deops-install-", ".tar.gz");
        String remote = "/tmp/deops-install-" + UUID.randomUUID();
        Path configuration = Files.createTempFile("deops-install-config-", ".json");
        try {
            Process tar =
                    new ProcessBuilder(
                                    "tar",
                                    "--no-xattrs",
                                    "-C",
                                    content.toString(),
                                    "-czf",
                                    archive.toString(),
                                    ".")
                            .start();
            if (!tar.waitFor(10, java.util.concurrent.TimeUnit.MINUTES) || tar.exitValue() != 0)
                throw new IllegalStateException("离线包分发归档失败");
            host.run(config, creds, "umask 077; mkdir -p " + quote(remote), line -> {});
            host.upload(config, creds, archive, remote + "/package.tar.gz");
            String localHash = ArchiveSupport.sha256(archive);
            String remoteHash =
                    host.capture(
                                    config,
                                    creds,
                                    "if command -v sha256sum >/dev/null 2>&1; then sha256sum "
                                            + quote(remote + "/package.tar.gz")
                                            + "; else shasum -a 256 "
                                            + quote(remote + "/package.tar.gz")
                                            + "; fi")
                            .split("\\s+")[0];
            if (!localHash.equals(remoteHash)) throw new IllegalStateException("目标服务器介质摘要不一致");
            progress.complete("目标服务器上的离线包摘要与平台一致。");
            progress.start(EXECUTE_OFFLINE_DEPLOYMENT, 65);
            Map<String, Object> operationConfig = new LinkedHashMap<>();
            operationConfig.put("operation", purpose);
            operationConfig.put("instance", config);
            Map<String, String> databaseCredentials = new LinkedHashMap<>();
            for (String key : List.of("dbUser", "dbPassword"))
                if (creds.containsKey(key)) databaseCredentials.put(key, creds.get(key));
            operationConfig.put("credentials", databaseCredentials);
            operationConfig.put("offline", true);
            operationConfig.put("startApplication", false);
            Files.writeString(
                    configuration,
                    json.writeValueAsString(operationConfig),
                    StandardCharsets.UTF_8);
            host.upload(config, creds, configuration, remote + "/operation.json");
            if (!upgrade) progress.directoryClaimed();
            host.run(
                    config,
                    creds,
                    "chmod 600 "
                            + quote(remote + "/operation.json")
                            + " && mkdir "
                            + quote(remote + "/content")
                            + " && tar -C "
                            + quote(remote + "/content")
                            + " -xzf "
                            + quote(remote + "/package.tar.gz"),
                    line -> {});
            Path entry = MediaService.safeChild(content, text(pkg, "entrypoint", ""));
            String relative = content.relativize(entry).toString();
            log.accept("正在执行已校验的离线安装适配入口");
            host.run(
                    config,
                    creds,
                    "cd "
                            + quote(remote + "/content")
                            + " && /bin/sh "
                            + quote(relative)
                            + " --operations-config "
                            + quote(remote + "/operation.json"),
                    redact(creds, log));
            Map<String, Object> expected = new LinkedHashMap<>(config);
            expected.remove("version");
            var detectedCredentials = new LinkedHashMap<>(creds);
            Map<String, Object> installed = compose.inspect(expected, detectedCredentials);
            if (!Objects.equals(installed.get("version"), pkg.get("version")))
                throw new IllegalStateException("实际安装版本与离线包不一致");
            if ("运行中".equals(installed.get("status"))) {
                compose.stop(installed, creds, log);
                throw new IllegalStateException("安装适配入口未遵守禁止启动应用的协议，已停止应用；请修正介质后重试");
            }
            if (!supportedDeployment(installed))
                throw new IllegalStateException("安装后的服务组成不受支持，应用保持停止");
            if (!upgrade) bindAdapterDatabase(installed, detectedCredentials, progress);
            config.putAll(installed);
            log.accept("已验证实际安装版本，应用保持停止，等待启动");
            progress.complete("实际安装版本已核对，应用保持停止，等待启动。");
        } finally {
            Files.deleteIfExists(configuration);
            Files.deleteIfExists(archive);
            try {
                host.run(config, creds, "rm -rf -- " + quote(remote), line -> {});
            } catch (Exception ignored) {
            }
        }
    }

    // Protocol adapters return a stopped application. Confirm the actual MySQL
    // server and its Compose ownership before handing the deployment to restore.
    void bindAdapterDatabase(Map<String, Object> installed, Map<String, String> credentials,
            InstallProgress progress) throws Exception {
        var container = compose.databaseContainer(installed, credentials);
        if (!container.running() || !"running".equals(container.status()))
            throw new IllegalStateException("安装适配入口未正常启动内置 MySQL。请核对数据库容器状态后重试。");
        progress.databaseCreated(installed, credentials);
        try (var connection = database.connect(installed, credentials)) {
            installed.put("databaseIdentity", databaseIdentity(connection));
            verifyManagedDatabaseIdentity(installed, credentials, container);
        }
        if (!container.id().equals(compose.containerId(installed, credentials, text(installed, "databaseService", ""))))
            throw new IllegalStateException("安装期间 MySQL 容器已更换，未启动应用或写入备份。");
    }

    public void rollbackFreshInstall(Map<String, Object> target, Map<String, String> credentials,
            Consumer<String> log) throws Exception {
        new VendorInstaller(host).rollback(target, credentials, log);
    }

    public void startInstallation(Map<String, Object> target, Map<String, String> credentials, Consumer<String> log)
            throws Exception {
        service(target, credentials, true, true, log);
    }

    public void configureInstallBoot(Map<String, Object> target, Map<String, String> credentials, Consumer<String> log)
            throws Exception {
        if (VendorInstaller.ordinary(target) && target.containsKey("installClaim") && !managedLocal(target))
            new VendorInstaller(host).configureBoot(target, credentials, log);
    }

    public Connection lockExternalSchema(Map<String, Object> target, Map<String, String> credentials) throws SQLException {
        if (!ComposeManager.managedExternal(target))
            throw new IllegalStateException("未确认外部 MySQL 部署，未初始化数据库。");
        return ExternalMySql.acquire(database, target, credentials, true);
    }

    public void verifyServicesStopped(Map<String, Object> i, Map<String, String> c) throws Exception {
        compose.verifyStopped(i, c);
    }

    public void holdMigrationServices(Map<String, Object> instance, Map<String, String> credentials,
            Consumer<String> log) throws Exception {
        compose.migrationBoot(instance, credentials, "", log);
    }

    public void transferMigrationBoot(Map<String, Object> source, Map<String, Object> target,
            Map<String, String> credentials) throws Exception {
        if (migrationDectlPair(source, target))
            compose.migrationBoot(source, credentials, text(target, "path", ""), line -> {});
    }

    public boolean migrationBootPending(Map<String, Object> endpoint, Map<String, String> credentials,
            boolean source, boolean databaseOnly) throws Exception {
        return compose.migrationBootPending(endpoint, credentials, source, databaseOnly);
    }

    public void retireStoppedMigrationTarget(Map<String, Object> target, Map<String, String> credentials,
            Consumer<String> log) throws Exception {
        compose.retireMigrationTarget(target, credentials, log);
    }

    public void resumeMigrationBoot(Map<String, Object> source, Map<String, String> credentials,
            boolean databaseOnly, Consumer<String> log) throws Exception {
        compose.resumeMigrationBoot(source, credentials, databaseOnly, log);
    }

    public void holdStoppedServices(Map<String, Object> instance, Map<String, String> credentials,
            Consumer<String> log) throws Exception {
        compose.managedBoot(instance, credentials, true, log);
    }

    public void holdForWrite(Map<String, Object> instance, Map<String, String> credentials,
            Consumer<String> log) throws Exception {
        compose.holdForWrite(instance, credentials, log);
    }

    public void holdBeforeAbort(Map<String, Object> instance, Map<String, String> credentials,
            Consumer<String> log) throws Exception {
        compose.holdBeforeAbort(instance, credentials, log);
    }

    public void verifyWriteHold(Map<String, Object> instance, Map<String, String> credentials, boolean bothStopped) throws Exception {
        compose.verifyWriteHold(instance, credentials, bothStopped);
    }

    public List<String> runningMigrationServices(Map<String, Object> source, Map<String, String> credentials)
            throws Exception {
        return compose.runningMigrationServices(source, credentials);
    }

    public void restoreTargetServices(Map<String, Object> target, Map<String, String> credentials,
            List<String> previouslyRunning, Consumer<String> log) throws Exception {
        var actual = inspect(target, credentials);
        validateRestoreTarget(target, actual);
        compose.restoreMigrationServices(target, actual.credentials(), previouslyRunning, log);
        if (previouslyRunning.contains(target.get("applicationService")))
            verifyRecoveredEntry(target, actual.credentials(), log);
    }

    public void restoreMigrationSource(Map<String, Object> source, Map<String, String> credentials,
            List<String> previouslyRunning, Consumer<String> log) throws Exception {
        if (!hostIdentity(source, credentials).equals(source.get("hostIdentity")))
            throw new IllegalStateException("V2 主机身份已变化，无法恢复源服务。");
        boolean mysqlRunning = compose.migrationDatabaseRunning(source, credentials);
        if (!mysqlRunning) {
            verifyStoppedMigrationSource(source, credentials);
            compose.setMigrationDatabaseRunning(source, credentials, true);
        }
        // A running container may already point to a different database. Never
        // compensate a failed identity check by starting the application on it.
        awaitMigrationDatabase(source, credentials);
        compose.restoreMigrationServices(source, credentials, previouslyRunning, log);
        if (previouslyRunning.contains(source.get("applicationService")))
            verifyRecoveredEntry(source, credentials, log);
    }

    public static final class BusinessEntryUnconfirmed extends IllegalStateException {
        BusinessEntryUnconfirmed(String message) { super(message); }
    }

    // Reconciliation must observe the current state once. Only a service we
    // just started may need a short warm-up before its login endpoint responds.
    public void verifyRecoveredEntry(Map<String, Object> instance, Map<String, String> credentials,
            Consumer<String> startupLog) throws InterruptedException {
        long until = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
        boolean waiting = false;
        while (true) {
            var result = businessEntry(instance, credentials, instance, "核对恢复后的业务入口", false);
            if ("passed".equals(result.get("status"))) {
                if (startupLog != null) startupLog.accept(text(result, "detail", ""));
                return;
            }
            if (startupLog == null || System.nanoTime() >= until)
                throw new BusinessEntryUnconfirmed(text(result, "detail", "无法核对业务入口。"));
            if (!waiting) startupLog.accept("等待原业务端口 " + text(instance, "port", "") + " 的登录接口就绪。");
            waiting = true;
            Thread.sleep(2000);
        }
    }

    // When only the gateway was running before migration, verify its binding
    // without issuing a login request to the intentionally stopped application.
    public void verifyRecoveredGateway(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        compose.businessAddress(instance, credentials);
    }

    public void stopFailedMigrationTarget(Map<String, Object> target, Map<String, String> credentials,
            Consumer<String> log) throws Exception {
        var observed = compose.inspect(target, new LinkedHashMap<>(credentials));
        validateMigrationIdentity(target, new Inspection(observed, credentials));
        if (compose.hasRunningApplicationServices(observed, credentials)) compose.stop(target, credentials, log);
        else log.accept("已核对 V3 应用及配套服务均已停止。");
        compose.retireMigrationTarget(target, credentials, log);
    }

    public Inspection verifyStoppedMigrationSource(Map<String, Object> source, Map<String, String> credentials)
            throws Exception {
        Map<String, String> actualCredentials = new LinkedHashMap<>(credentials);
        var actual = compose.inspect(source, actualCredentials);
        return verifyStoppedMigrationSource(source, actual, actualCredentials, compose.databaseContainer(actual, actualCredentials), false);
    }

    public void stopApplication(Map<String, Object> instance, Map<String, String> credentials, Consumer<String> log)
            throws Exception {
        var actual = inspectForStop(instance, credentials);
        if (compose.hasRunningApplicationServices(actual.instance(), actual.credentials()))
            service(actual.instance(), actual.credentials(), false, false, log);
        else log.accept("应用及配套服务已停止，跳过停服命令。");
        holdStoppedServices(actual.instance(), actual.credentials(), log);
    }

    /** Stopping only application containers must also work during a database outage. */
    public Inspection inspectForStop(Map<String, Object> registered, Map<String, String> credentials) throws Exception {
        var observed = inspectDeployment(registered, credentials);
        verifyDeploymentIdentity(registered, observed.instance());
        if (!Objects.equals(registered.get("version"), observed.instance().get("version"))
                || ComposeManager.isManagedEnterprise(registered) != ComposeManager.isManagedEnterprise(observed.instance())
                || registered.containsKey("composeFiles")
                    && !Objects.equals(registered.get("composeFiles"), observed.instance().get("composeFiles")))
            throw new IllegalArgumentException("版本或 Compose 服务清单已变化，请先验证并保存连接。");
        return observed;
    }

    public Inspection inspectForService(Map<String, Object> instance, Map<String, String> credentials)
            throws Exception {
        return inspectServiceDatabase(instance, inspectDeployment(instance, credentials), false);
    }

    public Inspection inspectForStart(Map<String, Object> instance, Map<String, String> credentials)
            throws Exception {
        if (!ComposeManager.isManagedEnterprise(instance)) return inspectForService(instance, credentials);
        return inspectServiceDatabase(instance, inspectDeployment(instance, credentials), true);
    }

    private Inspection inspectServiceDatabase(Map<String, Object> instance, Inspection deployment, boolean manualStart)
            throws Exception {
        var actualCredentials = deployment.credentials();
        var actual = deployment.instance();
        if (!text(actual, "readOnlyReason", "").isBlank())
            throw new IllegalArgumentException(text(actual, "readOnlyReason", ""));
        boolean managed = canVerifyStoppedDatabase(instance);
        ComposeManager.DatabaseContainer container;
        if (managed) {
            validateMigrationIdentity(instance, deployment);
            container = compose.databaseContainer(actual, actualCredentials);
            if (!container.running())
                return verifyStoppedMigrationSource(instance, actual, actualCredentials, container, manualStart);
            actual.put("migrationDatabaseStopped", false);
        } else container = null;
        var inspected = OperationDiagnostic.at("核对 DataEase 元数据库", databaseCheck(actual),
                () -> inspectDatabase(actual, actualCredentials, container));
        if (managed) validateMigrationIdentity(instance, inspected);
        return inspected;
    }

    public Inspection inspectConnection(Map<String, Object> instance, Map<String, String> credentials)
            throws Exception {
        requireHostAccess(instance);
        var secrets = new LinkedHashMap<>(credentials);
        var deployment = OperationDiagnostic.at("识别 DataEase 部署", () -> compose.inspectDeployment(instance, secrets));
        var actual = deployment.instance();
        compose.verifyProxy(actual, secrets);
        verifyDeploymentIdentity(instance, actual);
        Map<String, Object> expected = instance;
        // Only an explicit connection refresh may acknowledge an out-of-band release
        // change. Service commands and migration keep the registered version pinned.
        if (ComposeManager.isVendorEnterprise(instance) && canVerifyStoppedDatabase(instance)
                && !Objects.equals(instance.get("version"), actual.get("version"))) {
            expected = refreshedRelease(instance, actual);
            validateMigrationIdentity(expected, new Inspection(actual, secrets));
            compose.verifyReleaseContainers(deployment, secrets);
        }
        var inspected = inspectServiceDatabase(expected, new Inspection(actual, secrets), false);
        if (Boolean.TRUE.equals(inspected.instance().get("migrationDatabaseStopped")))
            throw new IllegalStateException("原 MySQL 数据身份已核对。内置 MySQL 已停止，请先启动实例，再验证并保存连接。");
        return inspected;
    }

    private static Map<String, Object> refreshedRelease(Map<String, Object> registered, Map<String, Object> actual) {
        String from = text(registered, "version", ""), to = text(actual, "version", "");
        if (!from.matches("v[23]\\.\\d+\\.\\d+") || !to.matches("v[23]\\.\\d+\\.\\d+")
                || from.charAt(1) != to.charAt(1) || !ComposeManager.isVendorEnterprise(actual)
                || Boolean.TRUE.equals(registered.get("migrationDatabaseStopped"))
                || !Boolean.TRUE.equals(actual.get("supportedDeployment"))
                || !List.of("arch", "dbType", "dbName").stream()
                        .allMatch(key -> Objects.equals(registered.get(key), actual.get(key))))
            throw new IllegalArgumentException("版本或部署环境已变化。仅支持重新识别原部署内同一主版本的更新，请核对安装目录和数据库。");
        var expected = new LinkedHashMap<>(registered);
        expected.put("version", to);
        return expected;
    }

    private static boolean canVerifyStoppedDatabase(Map<String, Object> instance) {
        return Boolean.TRUE.equals(instance.get("migrationDatabaseStopped"))
                || (ComposeManager.isVendorEnterprise(instance) || ComposeManager.communityMigrationSource(instance))
                && !text(instance, "databaseService", "").isBlank()
                && !text(instance, "databaseIdentity", "").isBlank();
    }

    private Inspection verifyStoppedMigrationSource(Map<String, Object> source, Map<String, Object> actual,
            Map<String, String> actualCredentials, ComposeManager.DatabaseContainer container, boolean manualStart)
            throws Exception {
        if (!"已停止".equals(actual.get("status")) || !(ComposeManager.isManagedEnterprise(actual) || ComposeManager.communityMigrationSource(actual)))
            throw new IllegalStateException("内置 MySQL 已停止，但应用或部署状态未通过核对。");
        validateMigrationIdentity(source, new Inspection(actual, actualCredentials));
        if (manualStart) compose.verifyBeforeDatabaseStart(actual, actualCredentials);
        else compose.verifyStopped(actual, actualCredentials);
        verifyManagedDatabaseIdentity(actual, actualCredentials, container);
        actual.put("migrationDatabaseStopped", !container.running());
        return new Inspection(actual, actualCredentials);
    }

    private void awaitMigrationDatabase(Map<String, Object> source, Map<String, String> credentials) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(90);
        while (System.nanoTime() < deadline) {
            try (Connection connection = database.connect(source, credentials)) {
                if (!Objects.equals(source.get("databaseIdentity"), databaseIdentity(connection)))
                    throw new IllegalStateException("内置 MySQL 实际身份已变化。");
                return;
            } catch (SQLException unavailable) {
                Thread.sleep(1500);
            }
        }
        throw new IllegalStateException("内置 MySQL 已启动，但数据库尚未就绪。");
    }

    public void stopMigrationSourceDatabase(Map<String, Object> source, Map<String, String> credentials)
            throws Exception {
        var actual = verifyStoppedMigrationSource(source, credentials);
        if (!Boolean.TRUE.equals(actual.instance().get("migrationDatabaseStopped")))
            validateMigrationIdentity(source, inspect(source, credentials));
        compose.setMigrationDatabaseRunning(source, credentials, false);
        // The final stop now includes MySQL. Persist its policy before the CLI changes hands.
        holdMigrationServices(source, credentials, line -> {});
    }

    public enum DectlChange { CREATED, REPLACED, CURRENT }

    public void takeOverPort(Map<String,Object> source, Map<String,String> sourceCredentials,
            Map<String,Object> target, Map<String,String> credentials, String port) throws Exception {
        if (!migrationDectlPair(source, target) || !port.equals(text(source, "port", "")))
            throw new IllegalStateException("未确认原机端口归属，已停止切换。");
        var before = verifyStoppedMigrationSource(source, sourceCredentials);
        ComposeManager.requireMigrationPort(before.instance());
        if (!port.equals(text(before.instance(), "port", "")))
            throw new IllegalStateException("V2 业务端口已变化，已停止切换。");
        var current = inspect(target, credentials);
        validateMigrationIdentity(target, current);
        ComposeManager.requireMigrationPort(current.instance());
        compose.verifyStopped(current.instance(), current.credentials());
        checkFreeMigrationPort(target, credentials, port);
        changeMigrationPort(target, credentials, text(target, "port", ""), port);
    }

    public void checkStoppedSourcePort(Map<String,Object> source, Map<String,String> credentials) throws Exception {
        var before = verifyStoppedMigrationSource(source, credentials);
        ComposeManager.requireMigrationPort(before.instance());
        if (!text(source, "port", "").equals(text(before.instance(), "port", "")))
            throw new IllegalStateException("V2 业务端口已变化，请核对原部署。");
    }

    public void checkPortReturn(Map<String,Object> source, Map<String,String> sourceCredentials,
            Map<String,Object> target, Map<String,String> credentials, String temporary) throws Exception {
        if (!migrationDectlPair(source, target) || temporary.equals(text(source, "port", "")))
            throw new IllegalStateException("同机迁移的部署或端口已变化。");
        checkStoppedSourcePort(source, sourceCredentials);
        var current = inspect(target, credentials);
        validateMigrationIdentity(target, current);
        ComposeManager.requireMigrationPort(current.instance());
        String actual = text(current.instance(), "port", "");
        if (!actual.equals(text(source, "port", "")) && !actual.equals(temporary))
            throw new IllegalStateException("V3 业务端口与迁移记录不一致，未停止 V3。");
        if (temporary.equals(text(target, "port", ""))) {
            if (!temporary.equals(actual)) throw new IllegalStateException("V3 未使用已核对的临时端口，请重新核查。");
            compose.verifyStopped(current.instance(), current.credentials());
        }
        checkFreeMigrationPort(target, credentials, temporary);
    }

    public void checkFreeMigrationPort(Map<String,Object> instance, Map<String,String> credentials, String port)
            throws Exception {
        if (!port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535)
            throw new IllegalStateException("迁移端口无效。");
        if (!host.capture(instance, credentials, "ss -H -ltn 'sport = :" + port
                + "' && docker ps -q --filter publish=" + port).isBlank())
            throw OperationDiagnostic.failure("核查迁移端口", "检查端口 " + port + " 是否空闲",
                    "端口 " + port + " 仍被占用。",
                    "请检查该主机的监听进程和 Docker 端口映射，确认端口 " + port + " 已释放后重试。");
    }

    public void restoreTemporaryPort(Map<String,Object> source, Map<String,Object> target,
            Map<String,String> credentials, String temporary) throws Exception {
        if (!migrationDectlPair(source, target)) throw new IllegalStateException("同机部署归属已变化。");
        var current = compose.inspect(target, new LinkedHashMap<>(credentials));
        validateMigrationIdentity(target, new Inspection(current, credentials));
        ComposeManager.requireMigrationPort(current);
        compose.verifyStopped(current, credentials);
        String actual = text(current, "port", "");
        if (actual.equals(temporary)) return;
        if (!actual.equals(text(source, "port", ""))) throw new IllegalStateException("V3 端口已被其他操作修改。");
        changeMigrationPort(target, credentials, actual, temporary);
    }

    private void changeMigrationPort(Map<String,Object> target, Map<String,String> credentials,
            String from, String to) throws Exception {
        String root = path(text(target, "path", ""));
        host.run(target, credentials, "cd " + quote(root) + " && test \"$(pwd -P)\" = " + quote(root)
                + " && " + switchPortCommand(ComposeManager.isVendorEnterprise(target), from, to), line -> {});
        var checked = compose.inspect(target, new LinkedHashMap<>(credentials));
        validateMigrationIdentity(target, new Inspection(checked, credentials));
        ComposeManager.requireMigrationPort(checked);
        if (!to.equals(text(checked, "port", ""))) throw new IllegalStateException("V3 端口配置未生效。");
    }

    static String switchPortCommand(boolean enterprise, String from, String to) {
        for (String port : List.of(from, to)) if (!port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535)
            throw new IllegalArgumentException("切换端口无效。");
        String file = enterprise ? ".env" : "docker-compose.yml";
        String oldValue = enterprise ? "DE_APISIX_PORT='" + from + "'" : "\"published\":\"" + from + "\"";
        String newValue = enterprise ? "DE_APISIX_PORT='" + to + "'" : "\"published\":\"" + to + "\"";
        String match = enterprise ? "^" + oldValue + "$" : oldValue;
        return "(set -eu; umask 077; f=" + file
                + "; test -d .ops-install-claim; test ! -L .ops-install-claim; test -f \"$f\"; test ! -L \"$f\"; "
                + "test \"$(grep -o " + quote(match) + " \"$f\" | wc -l)\" -eq 1; "
                + "tmp=$(mktemp .ops-port-XXXXXXXX); trap 'rm -f -- \"$tmp\"' EXIT; "
                + "sed " + quote("s/" + match + "/" + newValue + "/") + " \"$f\" > \"$tmp\"; "
                + "test -s \"$tmp\"; mv -f -- \"$tmp\" \"$f\")";
    }

    // A retry may reuse the V3 deployment created by an earlier same-host migration.
    // Never infer ownership of another installation's CLI from the IP address alone.
    public static boolean migrationDectlPair(Map<String, Object> source, Map<String, Object> target) {
        return (ComposeManager.isVendorEnterprise(target) || ComposeManager.managedCommunity(target)
                && ComposeManager.communityMigrationSource(source))
                && DataEaseVersionValidator.isV3Target(text(target, "version", ""))
                && text(source, "version", "").matches("v?2[.][0-9]+[.][0-9]+")
                && !text(source, "hostIdentity", "").isBlank()
                && source.get("hostIdentity").equals(target.get("hostIdentity"))
                && !text(source, "composeProject", "").isBlank()
                && source.get("composeProject").equals(target.get("sameHostSourceProject"))
                && !text(source, "path", "").isBlank()
                && source.get("path").equals(target.get("sameHostSourcePath"));
    }

    public void checkMigrationDectl(Map<String, Object> target, Map<String, String> credentials) throws Exception {
        migrationDectl(target, credentials, "check");
    }

    public String inspectReturnDectl(Map<String, Object> target, Map<String, String> credentials) throws Exception {
        String owner = migrationDectl(target, credentials, "inspect-return");
        if (!Set.of("source", "missing", "created", "replaced").contains(owner)) throw new DectlUnconfirmed();
        return owner;
    }

    public DectlChange switchMigrationDectl(Map<String, Object> source, Map<String, Object> target,
            Map<String, String> credentials) throws Exception {
        if (!migrationDectlPair(source, target))
            throw new IllegalStateException("同机迁移的源或目标身份已变化，未切换 dectl。");
        return switch (migrationDectl(target, credentials, "promote")) {
            case "created" -> DectlChange.CREATED;
            case "replaced" -> DectlChange.REPLACED;
            case "current" -> DectlChange.CURRENT;
            default -> throw new DectlUnconfirmed();
        };
    }

    public static final class DectlUnconfirmed extends IllegalStateException {
        private DectlUnconfirmed() { this(null); }
        private DectlUnconfirmed(Exception cause) { super("未能确认全局 dectl 的实际指向。", cause); }
    }

    public void undoMigrationDectl(Map<String, Object> target, Map<String, String> credentials,
            DectlChange change) throws Exception {
        if (change == DectlChange.CURRENT) return;
        String result = migrationDectl(target, credentials, change == DectlChange.CREATED ? "remove-new" : "restore");
        if (!"restored".equals(result)) throw new DectlUnconfirmed();
    }

    public void restoreDectlBeforeUninstall(Map<String, Object> source, Map<String, String> sourceCredentials,
            Map<String, Object> target, Map<String, String> targetCredentials, Consumer<String> log) throws Exception {
        if (!migrationDectlPair(source, target))
            throw new IllegalStateException("同机迁移的源或目标身份已变化，请重新核对后卸载。");
        // Verify even a V2 whose MySQL was stopped at acceptance, without starting it.
        validateMigrationIdentity(source, inspectForService(source, sourceCredentials));
        String result = migrationDectl(target, targetCredentials, "restore");
        switch (result) {
            case "restored" -> log.accept("已恢复迁移前的 V2 dectl，保留 V2 原运行状态。");
            case "occupied" -> log.accept("没有可安全恢复的 V2 命令或全局 dectl 已变更，未覆盖现有命令。");
            default -> throw new DectlUnconfirmed();
        }
    }

    private String migrationDectl(Map<String, Object> config, Map<String, String> credentials,
            String action) throws Exception {
        String source = path(text(config, "sameHostSourcePath", ""));
        String target = path(text(config, "path", ""));
        boolean check = "check".equals(action);
        String project = check ? "" : text(config, "composeProject", "");
        if (!check && (!project.matches("deops-v3-[a-f0-9]{12}")
                || !hostIdentity(config, credentials).equals(config.get("hostIdentity"))))
            throw new IllegalStateException("无法确认 V3 所在主机或 Compose 项目，未操作 dectl。");
        String command;
        if (HostCommands.managedLocal(config)) {
            if (!HostCommands.LOCAL_V2.equals(source) || !HostCommands.LOCAL_V3.equals(target))
                throw new IllegalArgumentException("请核对本机 V2 和 V3 的安装目录。");
            command = HostCommands.localDectl(target, check ? "check-migration" : action + "?project=" + project);
        } else {
            try (var script = ExecutionService.class.getResourceAsStream("/operations/migration-dectl.sh")) {
                if (script == null) throw new IllegalStateException("缺少 dectl 切换程序。");
                command = "bash -c " + quote(new String(script.readAllBytes(), StandardCharsets.UTF_8))
                        + " dectl " + quote(action) + " " + quote(source) + " " + quote(target)
                        + " " + quote(project) + " " + quote(sha256(vendorDectlProgram())) + " /usr/local/bin /usr/bin";
            }
        }
        String result;
        try {
            result = host.capture(config, credentials, command).trim();
        } catch (Exception failure) {
            // A lost response can follow a successful rename. Do not retry a write blindly.
            if (check || "inspect-return".equals(action)) throw failure;
            throw new DectlUnconfirmed(failure);
        }
        if ("restore".equals(action) && "occupied".equals(result)) return result;
        return switch (result) {
            case "incompatible" -> throw new IllegalStateException(
                    "目标 V3 的 dectl 不支持当前开机服务。请先更新目标启动脚本。");
            case "occupied" -> throw new IllegalStateException(
                    "已有 dectl 无法确认属于源 V2，未覆盖。请核对主机上的 dectl 文件和软链接。");
            case "denied" -> throw new IllegalStateException(
                    "无法保存原命令或写入全局 dectl，请检查命令目录权限和剩余空间。");
            case "invalid" -> throw new IllegalStateException(
                    "V3 的 dectl 或安装标识校验失败，请核对本次迁移创建的 V3 安装目录。");
            default -> {
                if (check && !"ready".equals(result)) throw new IllegalStateException("无法核对主机上的 dectl，请检查连接。");
                yield result;
            }
        };
    }

    public void validateUninstall(Map<String, Object> i, Map<String, String> c) throws Exception {
        validateUninstall(i, c, sha256(vendorDectlProgram()));
        // Archiving requires flock. Detect an unavailable lock before marking the uninstall as started.
        String lock = host.capture(i, c, "if ! command -v flock >/dev/null; then echo missing; "
                + "elif (exec 9<" + quote(path(text(i, "path", ""))) + " && flock -n 9); then echo ready; "
                + "else echo busy; fi").strip();
        if ("missing".equals(lock))
            throw new IllegalStateException("缺少卸载归档所需的 flock 命令。请安装 util-linux 后重试。尚未移除容器。");
        if (!"ready".equals(lock))
            throw new IllegalStateException("无法锁定安装目录。请检查目录权限，等待其他操作结束后重试。尚未移除容器。");
        if (managedLocal(i)) {
            String result = host.capture(i, c, localFiles(i, "archive-space")).strip();
            String[] size = result.split(" ");
            if (size.length == 3 && "space".equals(size[0]))
                throw OperationDiagnostic.failure("核对卸载目标", "归档空间",
                        "本机归档空间不足。含预留空间至少需要 " + (Long.parseLong(size[1]) + 1023) / 1024
                                + " MiB，可用 " + Long.parseLong(size[2]) / 1024 + " MiB。",
                        "请释放归档盘空间后重试。尚未移除容器。");
            if ("mounted".equals(result))
                throw new IllegalStateException("本机安装目录内有独立挂载，请核对挂载后重试。尚未移除容器。");
            if (!"ready".equals(result)) throw new IllegalStateException("本机安装目录正在使用，未移除容器。");
        }
    }

    public String installedDatabaseContainer(Map<String, Object> i, Map<String, String> c) throws Exception {
        return requireOwnedContainer(i, c, path(text(i, "path", "")), text(i, "composeProject", ""),
                text(i, "databaseService", ""));
    }

    private String validateUninstall(Map<String, Object> i, Map<String, String> c, String expected) throws Exception {
        String root = path(text(i, "path", "")), project = text(i, "composeProject", "");
        boolean community = ComposeManager.managedCommunity(i);
        if (project.isBlank() && Boolean.TRUE.equals(i.get("recoveryRequired")))
            throw new IllegalStateException("上次部署中断，缺少 Compose 项目记录。未删除任何容器或文件。请先核对任务日志和目标目录，确认无运行实例后再清理。");
        if ((!ComposeManager.isVendorEnterprise(i) && !community) || !project.matches("[a-z0-9][a-z0-9_-]*")
                || !hostIdentity(i, c).equals(i.get("hostIdentity")))
            throw new IllegalArgumentException("只能卸载已核对身份的受管单机实例。");
        requireSeparateDockerPaths(i, c, true);
        if (community) {
            String d = quote(root);
            host.run(i, c, "test ! -L " + d + " && cd " + d
                    + " && test \"$(pwd -P)\" = " + d
                    + " && test -d .ops-install-claim && test ! -L .ops-install-claim"
                    + " && test ! -L .env && test ! -L docker-compose.yml"
                    + " && grep -qx 'DE_INSTALL_MODE=community' .env", line -> {});
        } else {
            String script = root + "/bin/dectl";
            String actual = host.capture(i, c, "test ! -L " + quote(root) + " && test -d "
                    + quote(root + "/.ops-install-claim") + " && test ! -L " + quote(root + "/bin")
                    + " && test ! -L " + quote(root + "/.ops-install-claim")
                    + " && test ! -L " + quote(root + "/.ops-runtime")
                    + " && test ! -L " + quote(root + "/.ops-runtime/compose-project")
                    + " && test ! -L " + quote(script)
                    + " && test -x " + quote(script) + " && test \"$(cat "
                    + quote(root + "/.ops-runtime/compose-project") + ")\" = " + quote(project)
                    + " && sha256sum " + quote(script) + " | cut -d' ' -f1");
            boolean legacy = actual.equals("6ab24d9ca447b3f517cd4e268dc6a1d2d2f7834b5c6f70803340a2ca30379d9b")
                    && !(i.get("composeFiles") instanceof List<?> files && files.contains(ComposeManager.INSTANCE_OVERRIDE));
            if (!expected.equals(actual) && !PREVIOUS_DECTL_SHA256.contains(actual) && !legacy)
                throw new IllegalStateException("目标目录或卸载程序已变化，禁止卸载。");
        }
        var cfg = compose.config(i, c);
        if (!project.equals(cfg.get("name")) || community == Boolean.TRUE.equals(cfg.get("_vendorEnterprise"))
                || !(cfg.get("services") instanceof Map<?, ?> services)
                || community && !services.keySet().equals(ComposeManager.managedExternal(i)
                        ? Set.of("dataease") : Set.of("dataease", text(i, "databaseService", "")))
                || ComposeManager.managedExternal(i) && (!Boolean.TRUE.equals(cfg.get("_managedExternalMysql"))
                        || !community && !services.keySet().equals(Set.of("dataease", "etcd", "apisix", "api", "task-actuator"))))
            throw new IllegalStateException("目标 Compose 项目已变化，禁止卸载。");
        String application = text(i, "applicationService", "");
        // Reconnected and original registrations must prove the same exclusive
        // ownership when only the staged database can be removed.
        boolean rebuild = i.containsKey("rebuildMysqlContainer");
        String staged = text(i, rebuild ? "rebuildMysqlContainer" : "stagedMysqlContainer", "");
        if (Boolean.TRUE.equals(i.get("rebuildMysqlOnly"))
                || (rebuild || !staged.isBlank()) && compose.containerId(i, c, application).isBlank()) {
            if (!staged.matches("[a-f0-9]{64}"))
                throw new IllegalStateException("重建中断后未保留原 MySQL 容器标识，无法自动卸载。请保留原备份，核对原部署或选择其他空服务器重建。");
            if (!staged.equals(installedDatabaseContainer(i, c))
                    || !staged.equals(host.capture(i, c, projectContainers(project)).strip()))
                throw new IllegalStateException("内置 MySQL 已变化，或项目还有其他容器，已停止卸载。请核对原部署。");
            // Never switch to a full uninstall between preflight and the lock.
            i.put("rebuildMysqlOnly", true);
            return staged;
        }
        if (!rebuild && !staged.isBlank() && !staged.equals(installedDatabaseContainer(i, c)))
            throw new IllegalStateException("安装中断后内置 MySQL 容器已变化，无法确认归属，禁止卸载。");
        requireOwnedContainer(i, c, root, project, application);
        if (community && !ComposeManager.managedExternal(i)) requireOwnedContainer(i, c, root, project, text(i, "databaseService", ""));
        return "";
    }

    private static String projectContainers(String project) {
        return "docker ps -aq --no-trunc --filter " + quote("label=com.docker.compose.project=" + project);
    }

    private String requireOwnedContainer(Map<String, Object> i, Map<String, String> c,
            String root, String project, String service) throws Exception {
        String app = compose.containerId(i, c, service);
        if (!app.matches("[a-f0-9]{64}") || !(compose.container(i, c, app).get("Config") instanceof Map<?, ?> container)
                || !(container.get("Labels") instanceof Map<?, ?> labels)
                || !root.equals(labels.get("com.docker.compose.project.working_dir"))
                || !project.equals(labels.get("com.docker.compose.project"))
                || !service.equals(labels.get("com.docker.compose.service")))
            throw new IllegalStateException("容器归属无法核对，请检查安装目录、Compose 项目和服务名。");
        return app;
    }

    private static final String ARCHIVE_RECEIPT = "[a-zA-Z0-9]{8}\\.[0-9a-f-]{36}";

    private String archiveCommand(String action, String root, String receipt) throws Exception {
        try (var script = getClass().getResourceAsStream("/operations/uninstall-archive.sh")) {
            if (script == null) throw new IllegalStateException("缺少卸载归档程序。");
            return "bash -c " + quote(new String(script.readAllBytes(), StandardCharsets.UTF_8))
                    + " archive " + action + " host " + quote(root) + " " + quote(receipt);
        }
    }

    public String uninstallIdentity(Map<String,Object> i, Map<String,String> c) throws Exception {
        String proof = host.capture(i, c, archiveCommand("identify", path(text(i, "path", "")),
                text(i, "composeProject", ""))).strip();
        if (!proof.matches("[0-9a-f]{64}")) throw new IllegalStateException("无法记录卸载目录身份。");
        return proof;
    }

    // Only the task can supply the receipt and original root. Recheck the live engine
    // even if this server has since been reused for another DataEase installation.
    public String purgeArchive(Map<String, Object> original, Map<String, Object> server,
            Map<String, String> credentials, String receipt) throws Exception {
        if (!receipt.matches(ARCHIVE_RECEIPT)
                || !Objects.equals(original.get("connection"), server.get("connection"))
                || !hostIdentity(server, credentials).equals(original.get("hostIdentity")))
            throw new IllegalStateException("卸载时的服务器或 Docker 环境已变化，不能清理。");
        String root = path(text(original, "path", ""));
        var connection = new LinkedHashMap<>(server);
        connection.put("path", root);
        String command = managedLocal(connection) ? localFiles(connection, "purge-" + receipt)
                : archiveCommand("purge", root, receipt);
        String result;
        try {
            result = host.capture(connection, credentials, command).strip();
        } catch (CommandFailure failure) {
            if (failure.exitCode() == 41) return "unexpected-files";
            if (failure.exitCode() == 42) return "mounted";
            throw failure;
        }
        if (!Set.of("removed", "absent", "unexpected-files", "mounted").contains(result))
            throw new IllegalStateException("未能确认归档清理结果。");
        return result;
    }

    // Reconciliation must never run Compose from an archived installation or infer removal
    // from a missing folder alone. The caller has already revalidated the original machine.
    public record UninstallCheck(boolean removed, String receipt) {}

    public UninstallCheck verifyUninstalled(Map<String, Object> i, Map<String, String> c, String identity,
            String suffix, boolean resume, java.util.function.Supplier<String> reserve, Consumer<String> log) throws Exception {
        if (!suffix.isBlank() && !suffix.matches("[a-zA-Z0-9]{8}"))
            throw new IllegalArgumentException("归档标识无效，未操作原目录。");
        String project = text(i, "composeProject", "");
        if (!project.matches("[a-z0-9][a-z0-9_-]*") || !hostIdentity(i, c).equals(i.get("hostIdentity")))
            throw OperationDiagnostic.failure("核对卸载目标", "Docker 主机和 Compose 项目",
                    "Docker 服务或 Compose 项目与卸载前不一致。", "请检查当前 Docker 服务是否属于原主机，项目名是否与原部署一致。");
        String root = quote(path(text(i, "path", "")));
        String removed = managedLocal(i)
                ? "contents=$(ls -A -- " + root + ") && test -z \"$contents\""
                : "test -x " + quote(Path.of(path(text(i, "path", ""))).getParent().toString()) + " && test ! -e " + root;
        String result = host.capture(i, c, "test ! -L " + root + " || exit 1; "
                + "remaining=$(docker ps -aq --filter " + quote("label=com.docker.compose.project=" + project)
                + ") || exit 1; if test -n \"$remaining\"; then printf present; "
                + "elif " + removed + "; then printf removed; else printf incomplete; fi");
        if ("present".equals(result)) return new UninstallCheck(false, "");
        host.run(i, c, COMPOSE + " version --short", line -> {});
        if ("removed".equals(result)) {
            if (managedLocal(i) && identity.matches("[0-9a-f]{64}")) {
                String receipt = localArchive(i, c, identity, true);
                host.run(i, c, HostCommands.localDectl(path(text(i, "path", "")), "unlink"), line -> {});
                return new UninstallCheck(true, receipt);
            }
            if (!managedLocal(i) && !suffix.isBlank()) {
                try {
                    String receipt = host.capture(i, c, archiveCommand("recover", path(text(i, "path", "")), suffix)
                            + " " + quote(project) + " " + quote(identity)).strip();
                    if (receipt.matches(ARCHIVE_RECEIPT) && receipt.startsWith(suffix + "."))
                        return new UninstallCheck(true, receipt);
                } catch (InterruptedException interrupted) {
                    throw interrupted;
                } catch (Exception failed) {
                    if (Thread.currentThread().isInterrupted()) throw failed;
                }
                throw OperationDiagnostic.failure("核对卸载结果", "核对本次归档",
                        "原目录已移除，未能核实本次归档。未删除数据。", "请核对原主机上的归档、部署标识和 Compose 文件后重新核查。");
            }
            return new UninstallCheck(true, "");
        }
        if (!"incomplete".equals(result) || !identity.matches("[0-9a-f]{64}"))
            throw OperationDiagnostic.failure("核对卸载结果", "原目录归属",
                    "容器已移除，缺少原目录的归属凭据。", "请在原服务器人工核对并归档旧目录，再核查执行状态。");
        if (!resume) throw OperationDiagnostic.failure("核对卸载结果", "继续归档",
                "容器已移除，原目录还未归档。", "请确认残留进程已结束，再选择继续归档。");
        requireSeparateDockerPaths(i, c, true);
        log.accept("项目容器已移除，正在核对原安装目录和挂载占用。");
        boolean local = managedLocal(i);
        // Only a legacy task with a still-present installation may reserve a new location.
        if (!local && suffix.isBlank()) suffix = reserve.get();
        String value = local ? localArchive(i, c, identity, false) :
                host.capture(i, c, archiveCommand("resume", path(text(i, "path", "")), project)
                        + " " + quote(identity) + " " + quote(suffix)).strip();
        if (!value.matches(ARCHIVE_RECEIPT)) {
            String reason = switch (value) {
                case "changed" -> "安装目录、部署标识或 Compose 文件已变化。";
                case "busy" -> "原卸载进程未结束或项目容器仍存在。";
                case "mounted" -> "安装目录仍被挂载。";
                default -> "未确认原目录已归档。";
            };
            throw OperationDiagnostic.failure("继续卸载归档", "核对目录归属与占用", reason,
                    "请检查原服务器的卸载进程、目录及容器挂载，排除占用后重新核查。");
        }
        log.accept("已继续归档原目录，未重复移除容器或清理镜像。");
        var resultAfterMove = verifyUninstalled(i, c, identity, suffix, false, reserve, log);
        if (!resultAfterMove.removed()) throw new IllegalStateException("归档后检测到同名项目容器，请重新核查。");
        if (!value.equals(resultAfterMove.receipt()))
            throw new IllegalStateException("未能复核本次归档凭据，请重新核查。");
        return new UninstallCheck(true, value);
    }

    private String localArchive(Map<String, Object> i, Map<String, String> c, String identity, boolean lookup)
            throws Exception {
        String project = text(i, "composeProject", "");
        if (!identity.matches("[0-9a-f]{64}") || !project.matches("[a-z0-9][a-z0-9_-]*"))
            throw new IllegalArgumentException("缺少本次卸载的目录凭据。");
        String action = (lookup ? "archive-lookup-" : "archive-run-") + identity + "-" + project;
        String result = host.capture(i, c, localFiles(i, action)).strip();
        if (result.matches(ARCHIVE_RECEIPT)) return result;
        if (lookup && "untracked".equals(result)) return "";
        String step = "本机卸载归档";
        if (result.startsWith("space ") || result.equals("copy-full"))
            throw OperationDiagnostic.failure(step, "归档空间", "归档盘空间不足，原文件已保留。",
                    "请释放归档盘空间或增加配额，再从本任务继续归档。");
        if (result.equals("copy-denied"))
            throw OperationDiagnostic.failure(step, "归档权限", "复制归档时访问被拒绝，原文件已保留。",
                    "请核对安装目录的读取权限和归档盘的写入权限，再继续归档。");
        if (result.equals("copy-failed"))
            throw OperationDiagnostic.failure(step, "复制安装目录", "归档复制未完成，原文件已保留。",
                    "请检查归档盘空间和写入权限，再从本任务继续归档。");
        if (result.equals("changed"))
            throw OperationDiagnostic.failure(step, "核对目录归属", "原安装目录或归档内容与卸载记录不一致，已停止清理。",
                    "请核对部署标识、Compose 文件和目录内的文件变动，确认原归档完整后重试。");
        if (result.equals("mounted"))
            throw OperationDiagnostic.failure(step, "核对挂载", "安装目录或归档目录中存在独立挂载，已停止清理。",
                    "请核对挂载用途，移出独立挂载后重试。");
        throw OperationDiagnostic.failure(step, "核对目录占用", "无法确认归档归属或目录仍在使用，已停止清理。",
                "请核对原安装目录、挂载和残留进程后重试。");
    }

    public String uninstall(Map<String, Object> i, Map<String, String> c, String identity,
            String suffix, Consumer<String> log) throws Exception {
        if (!identity.matches("[0-9a-f]{64}") || !suffix.matches("[a-zA-Z0-9]{8}"))
            throw new IllegalArgumentException("尚未记录本次归档标识，已停止卸载。");
        byte[] program = vendorDectlProgram();
        String expected = sha256(program);
        String mysqlOnly = validateUninstall(i, c, expected);
        String root = path(text(i, "path", "")), project = text(i, "composeProject", "");
        String script = root + "/bin/dectl";
        boolean community = ComposeManager.managedCommunity(i);
        String staged = root + (community ? "/.ops-install-claim/" : "/bin/") + ".dectl-" + UUID.randomUUID();
        Path local = Files.createTempFile("deops-uninstall-", ".sh");
        try {
            Files.write(local, program);
            host.run(i, c, "umask 077; set -C; : > " + quote(staged), line -> {});
            host.upload(i, c, local, staged);
            host.run(i, c, "(pending=" + quote(staged) + "; trap 'rm -f -- \"$pending\"' EXIT; "
                    + "exec 9<" + quote(root) + " || exit 1; flock -n 9 || exit 1; "
                    + (mysqlOnly.isBlank() ? ""
                            : "ids=$(" + projectContainers(project) + ") && test \"$ids\" = " + quote(mysqlOnly) + " || exit 1; ")
                    // A refused uninstall must leave the installed command intact, including legacy versions.
                    + "test -f \"$pending\" && test ! -L \"$pending\" && test \"$(sha256sum \"$pending\" | cut -d' ' -f1)\" = "
                    + quote(expected) + " || exit 1; "
                    + "chmod 700 \"$pending\" || exit 1; "
                    + (community ? "" : "mv -fT -- \"$pending\" " + quote(script) + " || exit 1; trap - EXIT; ")
                    + "printf '%s\\n' " + quote(project) + " | DEOPS_DEFER_ARCHIVE=true " + quote(community ? staged : script) + " uninstall"
                    + (community ? " --community " + quote(project) + " " + quote(mysqlOnly) : "") + ")",
                    line -> {
                        if (line.startsWith("已清理 ")) log.accept(line);
                    });
        } finally {
            Files.deleteIfExists(local);
        }
        log.accept(managedLocal(i) ? "正在归档本机数据，完成后再清理原目录。" : "正在核对卸载结果并归档原目录。");
        var check = verifyUninstalled(i, c, identity, suffix, true, () -> suffix, log);
        if (!check.removed() || check.receipt().isBlank())
            throw new IllegalStateException("无法确认容器已移除并完成归档，请核查卸载结果。");
        log.accept("Docker 与 Compose 仍可用，保留共享镜像和其他部署。");
        return check.receipt();
    }

    private void requireSeparateDockerPaths(
            Map<String, Object> i, Map<String, String> c, boolean dockerAvailable) throws Exception {
        Path install = Path.of(path(text(i, "path", "")));
        // Check the physical ancestor without creating a missing install tree during preflight.
        String command = writableAncestor(install.toString()) + "; printf '\\n'";
        if (dockerAvailable) command += " && docker info --format '{{.DockerRootDir}}'"
                + " && readlink -f -- \"$(command -v docker)\""
                + " && { if command -v docker-compose >/dev/null 2>&1; then readlink -f -- \"$(command -v docker-compose)\"; fi; }";
        var actual = host.capture(i, c, command).lines().toList();
        if (actual.isEmpty() || dockerAvailable && actual.size() < 3
                || actual.stream().anyMatch(item -> !item.startsWith("/")))
            throw new IllegalStateException("无法核对 DataEase 安装目录与 Docker 运行目录。");
        if (!install.startsWith(Path.of(actual.get(0))))
            throw new IllegalArgumentException("无法确认安装路径，请检查上级目录的权限和符号链接。");
        var reserved = new ArrayList<>(List.of("/opt/dataease-operations", "/etc/docker", "/etc/systemd",
                "/usr/local/bin", "/usr/bin", "/usr/local/lib/docker", "/usr/lib/docker",
                "/var/lib/docker", "/var/lib/containerd", "/run/docker", "/run/containerd"));
        reserved.addAll(actual.subList(1, actual.size()));
        if (reserved.stream().map(Path::of).anyMatch(item -> install.startsWith(item) || item.startsWith(install)))
            throw new IllegalArgumentException("DataEase 安装目录与 Docker 运行文件或数据目录重叠，请使用独立目录。");
    }

    private void requireSeparateMigrationDirectories(Map<String, Object> config, Map<String, String> credentials)
            throws Exception {
        Path target = Path.of(path(text(config, "path", "")));
        String sourcePath = path(text(config, "sameHostSourcePath", ""));
        String source = host.capture(config, credentials, "cd " + quote(sourcePath) + " && pwd -P");
        if (host.capture(config, credentials, writableAncestor(target.toString())).isBlank())
            throw new IllegalArgumentException("新 V3 安装路径不可写或存在符号链接。");
        String parent = target.getParent().toString();
        Path realSource = Path.of(path(source));
        Path realTarget = Path.of(path(parent)).resolve(target.getFileName());
        if (realSource.startsWith(realTarget) || realTarget.startsWith(realSource))
            throw new IllegalArgumentException("新 V3 安装目录与 V2 安装目录重叠，请使用独立目录。");
    }

    public void validateExternalSettings(Map<String, Object> target, Map<String, String> credentials) {
        ExternalMySql.validate(target, credentials);
    }

    public void checkExternalInstall(Map<String, Object> target, Map<String, String> credentials) throws Exception {
        try (Connection ignored = ExternalMySql.acquire(database, target, credentials, false)) {
            if (!"local".equals(target.get("connection"))) {
                String endpoint = text(target, "dbHost", "") + "/" + text(target, "dbPort", "");
                String result = host.capture(target, credentials,
                        "timeout 6 bash -c " + quote("exec 3<>/dev/tcp/" + endpoint)
                                + " 2>/dev/null && echo reachable || echo unavailable");
                if (!"reachable".equals(result))
                    throw new IllegalArgumentException("目标服务器无法连接外部 MySQL。请检查路由、端口和安全组。");
            }
        }
    }

    private static String databaseIdentity(Connection c) throws SQLException {
        return MySqlJdbc.databaseIdentity(c);
    }

    private static int compareVersions(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int n = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (n != 0) return n;
        }
        return 0;
    }

    private static Consumer<String> redact(Map<String, String> c, Consumer<String> log) {
        return value -> {
            String line = value;
            for (String key :
                    c.keySet().stream()
                            .filter(
                                    name ->
                                            name.toLowerCase(java.util.Locale.ROOT)
                                                            .matches(
                                                                    ".*(?:password|privatekey|passphrase|secret).*")
                                                    || name.equals("runtimeDbUrl"))
                            .toList()) {
                String secret = c.get(key);
                if (secret != null && !secret.isBlank()) line = line.replace(secret, "[REDACTED]");
            }
            log.accept(line);
        };
    }

    public void initializeAdmin(Map<String, Object> i, Map<String, String> c, String password)
            throws Exception {
        compose.verifyGuard(i, c);
        try (var transport = new ContainerApplicationHttp(host, compose, i, c)) {
            var login = DataEaseLogin.prepare(transport, json, "/de2api");
            initializeAdminAccount(i, c, password);
            login.verifiedSession(password, ComposeManager.isManagedEnterprise(i));
        }
    }

    private void initializeAdminAccount(Map<String, Object> i, Map<String, String> c, String password)
            throws Exception {
        try (Connection connection = database.connect(i, c)) {
            if (ComposeManager.managedExternal(i) && !databaseIdentity(connection).equals(i.get("databaseIdentity")))
                throw new IllegalStateException("外部 MySQL 身份变化，未设置管理员密码。");
            boolean databaseAccounts;
            try (Statement statement = connection.createStatement();
                    ResultSet rows = statement.executeQuery("SELECT 1 FROM information_schema.tables "
                            + "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='per_user' AND TABLE_TYPE='BASE TABLE'")) {
                databaseAccounts = rows.next();
            }
            if (databaseAccounts || ComposeManager.isVendorEnterprise(i)) {
                Map<String, Object> actual = new LinkedHashMap<>(i);
                actual.put("databaseIdentity", databaseIdentity(connection));
                verifyManagedDatabaseIdentity(actual, c);
                try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE per_user SET pwd=?,pwd_update_time=? WHERE id=1 AND BINARY account='admin' "
                                    + "AND enable=1 AND origin=0 AND pwd REGEXP '^[0-9a-f]{32}$'")) {
                    String digest = adminPasswordDigest(password);
                    update.setString(1, digest);
                    update.setLong(2, System.currentTimeMillis());
                    if (update.executeUpdate() != 1)
                        throw new IllegalStateException("无法确认数据库中的本地 admin 账号，未完成初始密码设置。");
                }
            }
        } catch (SQLException unavailable) {
            throw new IllegalStateException("DataEase admin 账号初始化失败，请核对元数据库。", unavailable);
        }
    }

    public String verifySavedAdminLogin(Map<String, Object> expected, Map<String, String> credentials,
            Map<String, String> candidates) throws Exception {
        var secrets = new LinkedHashMap<>(credentials);
        var deployment = adminDeployment(expected, secrets);
        var actual = deployment.instance();
        String reference;
        try (Connection connection = database.connect(actual, secrets)) {
            verifyAdminDatabase(expected, actual, secrets, connection);
            if (ComposeManager.isManagedEnterprise(actual)) {
                reference = matchingAdminReference(candidates, localAdmin(connection).digest());
            } else {
                // Community editions can keep the admin password in application configuration.
                reference = candidates.size() == 1 ? candidates.keySet().iterator().next() : "";
            }
        }
        if (reference.isBlank()) throw OperationsApiException.conflict("密码与当前 DataEase admin 账号不匹配，请核对后重试。");
        try (var transport = new ContainerApplicationHttp(host, actual, secrets,
                deployment.applicationContainer(), deployment.composeConfig())) {
            DataEaseLogin.prepare(transport, json, "/de2api")
                    .verifiedSession(candidates.get(reference), ComposeManager.isManagedEnterprise(actual));
        }
        return reference;
    }

    public void resetInstanceAdmin(Map<String, Object> expected, Map<String, String> credentials,
            Map<String, String> candidates, String generated,
            java.util.function.Function<String, Runnable> stagePassword) throws Exception {
        var secrets = new LinkedHashMap<>(credentials);
        var deployment = adminDeployment(expected, secrets);
        var actual = deployment.instance();
        if (!ComposeManager.isManagedEnterprise(actual))
            throw OperationsApiException.badRequest("此部署使用社区版登录配置，请在 DataEase 中维护管理员密码。");
        try (Connection connection = database.connect(actual, secrets);
                var transport = new ContainerApplicationHttp(host, actual, secrets,
                        deployment.applicationContainer(), deployment.composeConfig())) {
            verifyAdminDatabase(expected, actual, secrets, connection);
            var previous = localAdmin(connection);
            String reference = matchingAdminReference(candidates, previous.digest());
            var login = DataEaseLogin.prepare(transport, json, "/de2api");
            String current = reference.isBlank() ? null : candidates.get(reference);
            // The native API checks the old password, evicts the user cache and invalidates the session.
            String token = current == null ? null : login.verifiedSession(current, true);
            String change = current == null ? null : login.passwordChange(current, generated);
            var next = new AdminAccount(adminPasswordDigest(generated), System.currentTimeMillis());
            Runnable discardReplacement = stagePassword.apply(reference);
            try {
                if (current != null) {
                    var result = transport.modifyPassword(token, change);
                    // Use the actual vendor timestamp for a conditional rollback. Never retry an
                    // ambiguous API write by overwriting the account directly.
                    var stored = localAdmin(connection);
                    if (!stored.digest().equals(next.digest())) {
                        if (previous.equals(stored)) {
                            discardReplacement.run();
                            throw OperationsApiException.conflict("原密码未变。" + login.passwordChangeFailure(result));
                        }
                        throw OperationsApiException.conflict("DataEase 未确认修改管理员密码（HTTP "
                                + result.status() + "）。请核对账号状态后再查看已验证的密码。");
                    }
                    next = stored;
                } else if (!replaceAdminAccount(connection, previous, next)) {
                    discardReplacement.run();
                    throw OperationsApiException.conflict("管理员账号已变化，请重新打开实例后重试。");
                }
            } catch (OperationsApiException rejected) {
                throw rejected;
            } catch (Exception uncertain) {
                if (uncertain instanceof InterruptedException) Thread.currentThread().interrupt();
                throw OperationsApiException.conflict("暂时无法确认密码是否写入。请先尝试查看已验证的密码。");
            }
            try {
                // Adopted and restored instances may have no recoverable old credential.
                if (current == null) invalidateAdminCache(transport);
                login.verifiedSession(generated, true);
            } catch (Exception unverified) {
                if (unverified instanceof InterruptedException) Thread.currentThread().interrupt();
                try {
                    if (replaceAdminAccount(connection, next, previous)) {
                        discardReplacement.run();
                        try {
                            invalidateAdminCache(transport);
                        } catch (Exception unavailable) {
                            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
                        }
                        throw OperationsApiException.conflict("已恢复原密码。" + (unverified instanceof OperationsApiException
                                ? unverified.getMessage() : "新密码校验失败，请检查 DataEase 运行状态。"));
                    }
                } catch (SQLException rollback) {
                    unverified.addSuppressed(rollback);
                }
                throw OperationsApiException.conflict("新密码未通过登录验证，暂时无法确认账号状态。请重新核对实例。");
            }
        }
    }

    private void invalidateAdminCache(ContainerApplicationHttp transport) throws Exception {
        var guard = transport.probeGuard();
        // Older deployments lack this capability. Never send a new command to their scheduler.
        if (guard.status() != 200 || !json.readTree(guard.body()).path("adminCacheInvalidation").asBoolean()) return;
        var result = transport.control(json.writeValueAsString(Map.of("operation", "invalidateAdminCache")));
        if (result.status() != 200 || !json.readTree(result.body()).path("invalidated").asBoolean())
            throw OperationsApiException.conflict("DataEase 管理员缓存刷新失败。");
    }

    private ComposeManager.DeploymentInspection adminDeployment(Map<String, Object> expected,
            Map<String, String> credentials) throws Exception {
        var deployment = compose.inspectDeployment(expected, credentials);
        var actual = deployment.instance();
        if (!"运行中".equals(actual.get("status")) || !"MySQL".equals(actual.get("dbType"))
                || !ComposeManager.managedExternal(actual) && !compose.supportedDeployment(actual))
            throw OperationsApiException.badRequest("请确认 DataEase 和受管 MySQL 已运行，再验证管理员账号。");
        return deployment;
    }

    private void verifyAdminDatabase(Map<String, Object> expected, Map<String, Object> actual,
            Map<String, String> credentials, Connection connection) throws Exception {
        actual.put("databaseIdentity", databaseIdentity(connection));
        verifyManagedDatabaseIdentity(actual, credentials);
        if (ComposeManager.managedExternal(expected) != ComposeManager.managedExternal(actual))
            throw OperationsApiException.conflict("数据库部署方式已变化，请重新验证连接。");
        for (String field : List.of("hostIdentity", "databaseIdentity", "version", "path",
                "composeProject", "applicationService", ComposeManager.managedExternal(expected) ? "dbHost" : "databaseService"))
            if (text(expected, field, "").isBlank() || !Objects.equals(expected.get(field), actual.get(field)))
                throw OperationsApiException.conflict("实例或元数据库身份已变化，请验证并保存连接。");
    }

    private record AdminAccount(String digest, long updatedAt) {}

    private static final String LOCAL_ADMIN = "id=1 AND BINARY account='admin' AND enable=1 AND origin=0";

    private static AdminAccount localAdmin(Connection connection) throws SQLException {
        try (var query = connection.prepareStatement("SELECT pwd,pwd_update_time FROM per_user WHERE " + LOCAL_ADMIN)) {
            query.setQueryTimeout(10);
            try (var rows = query.executeQuery()) {
                if (rows.next()) {
                    String digest = rows.getString(1);
                    long time = rows.getLong(2);
                    if (!rows.wasNull() && digest != null && digest.matches("[0-9a-f]{32}") && !rows.next())
                        return new AdminAccount(digest, time);
                }
            }
        }
        throw OperationsApiException.badRequest("无法确认受支持且已启用的 DataEase 本地 admin 账号。");
    }

    private static boolean replaceAdminAccount(Connection connection, AdminAccount expected, AdminAccount next)
            throws SQLException {
        try (var update = connection.prepareStatement("UPDATE per_user SET pwd=?,pwd_update_time=? WHERE "
                + LOCAL_ADMIN + " AND BINARY pwd=? AND pwd_update_time=?")) {
            update.setQueryTimeout(10);
            update.setString(1, next.digest());
            update.setLong(2, next.updatedAt());
            update.setString(3, expected.digest());
            update.setLong(4, expected.updatedAt());
            return update.executeUpdate() == 1;
        }
    }

    private static String matchingAdminReference(Map<String, String> candidates, String digest) throws Exception {
        for (var entry : candidates.entrySet())
            if (adminPasswordDigest(entry.getValue()).equals(digest)) return entry.getKey();
        return "";
    }

    private static String adminPasswordDigest(String password) throws java.security.NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5")
                .digest(password.getBytes(StandardCharsets.UTF_8)));
    }

    private static Map<String, Object> check(String code, String title, boolean ok, String detail) {
        return Map.of(
                "code",
                code,
                "title",
                title,
                "status",
                ok ? "passed" : "blocked",
                "detail",
                detail);
    }

    private static String safe(Exception e) {
        var diagnostic = OperationDiagnostic.find(e);
        if (diagnostic != null) return diagnostic.logMessage();
        return e instanceof SQLException
                ? "数据库连接或读取失败，请核对地址、账号与权限"
                : e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
