package com.dataease.migration.operations.exec;

import static com.dataease.migration.operations.exec.HostCommands.*;

import com.dataease.migration.operations.core.OperationsFiles;
import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.operations.media.*;
import com.dataease.migration.service.MySqlJdbc;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.SecureRandom;
import java.sql.Connection;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/** Owns the deployment rather than invoking the vendor's interactive/root installer. */
final class OfflineComposeInstaller {
    private static final String PREPARE_IMAGES = "准备并核验离线镜像";
    private static final String WRITE_CONFIG = "写入部署配置和资源";
    private static final String BASE64_OPTION = "-XX:-UseBASE64Intrinsics";
    private static final String VENDOR_TOOL_OPTIONS = "${JAVA_TOOL_OPTIONS:-} " + BASE64_OPTION;

    private static final Map<String, String> V3_SYNC_ENV = Map.of(
            "DE_SYNC_AUTH_ENABLED", "${DE_SYNC_AUTH_ENABLED:-false}",
            "DE_SYNC_AUTH_SECRET", "${DE_SYNC_AUTH_SECRET:-}",
            "JAVA_TOOL_OPTIONS", VENDOR_TOOL_OPTIONS);
    private static final String REPORT_MOUNT = "/data/report-artifacts:/opt/dataease3.0/data/report-artifacts";

    static List<String> stageTitles(boolean upgrade, boolean external) {
        return List.of(PREPARE_IMAGES, WRITE_CONFIG, verifyEnvironmentStage(upgrade, external));
    }

    private static String verifyEnvironmentStage(boolean upgrade, boolean external) {
        return upgrade ? "核对升级环境" : external ? "核对外部 MySQL 配置" : "启动并核对内置 MySQL";
    }

    private final HostCommands host;
    private final ComposeManager compose;
    private final ObjectMapper json;
    private final DatabaseArchive database;

    OfflineComposeInstaller(HostCommands host, ComposeManager compose, ObjectMapper json, DatabaseArchive database) {
        this.host = host;
        this.compose = compose;
        this.json = json; this.database = database;
    }

    void verifyVendorUpgrade(Map<String, Object> current, Map<String, Object> next,
            Map<String, Object> instance, Map<String, String> credentials, boolean rollback) throws Exception {
        var before = vendorImages(current, instance);
        var after = vendorImages(next, instance);
        String app = text(instance, "applicationService", "");
        String mysql = text(instance, "databaseService", "");
        boolean patch = !rollback && DataEaseOfflinePackage.supportsV2ComponentUpgrade(current, next);
        if (!rollback && !patch && DataEaseOfflinePackage.supportsV2ComponentUpgrade(text(current, "version", ""), next))
            throw new IllegalArgumentException("原包 MySQL 镜像或部署模板与回退清单不符，无法保证恢复旧数据库。");
        boolean gateway = rollback ? DataEaseOfflinePackage.supportsGatewayUpgrade(next, current)
                : DataEaseOfflinePackage.supportsGatewayUpgrade(current, next);
        boolean v2Gateway = gateway && DataEaseOfflinePackage.v2GatewayRelease(rollback ? current : next);
        if (!before.keySet().equals(after.keySet()))
            throw new IllegalArgumentException("两份离线包的配套服务不同，无法原地升级。");
        var changes = new ArrayList<String>();
        for (var entry : before.entrySet()) {
            String service = entry.getKey();
            var image = entry.getValue();
            var replacement = after.get(service);
            if (!Set.of(app, "task-actuator").contains(service) && !(patch && service.equals(mysql))
                    && !(gateway && service.equals("apisix")) && !(v2Gateway && service.equals("api"))
                    && (!Objects.equals(image.get("reference"), replacement.get("reference"))
                        || !Objects.equals(image.get("id"), replacement.get("id")))) {
                String name = service.equals(mysql) ? "内置 MySQL" : service.equals("api") ? "截图服务" : service;
                changes.add(name + "（" + image.get("reference") + " → " + replacement.get("reference")
                        + (Objects.equals(image.get("reference"), replacement.get("reference")) ? "，镜像 ID 不同" : "") + "）");
            }
        }
        if (!changes.isEmpty())
            throw new IllegalArgumentException("以下组件变更未验证升级与回退，请使用原厂流程：" + String.join("、", changes));
        if (!patch) verifyDeploymentInputs(deploymentInputs(current, gateway, v2Gateway), deploymentInputs(next, gateway, v2Gateway));
        verifyVendorRuntime(current, next, instance, credentials, rollback, gateway);
        if (gateway && !rollback) {
            if (v2Gateway) verifyPortReset(instance, credentials);
            else verifyGatewayDriver(current, instance, credentials);
        }
        if (patch) new V2PatchUpgrade(host, compose, database).verifySource(instance, credentials);
    }

    // Test the installed Compose renderer before stopping any service. Old versions do
    // not understand !reset and would otherwise leave the application port exposed.
    private void verifyPortReset(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        String overlay = "services:\n  dataease:\n    ports: !reset []";
        String rendered = host.capture(instance, credentials, "printf '%s\\n' " + quote(overlay) + " | ("
                + compose.command(instance) + " -f - config --format json 2>/dev/null) || true");
        if (rendered.isBlank() || !json.readTree(rendered).path("services").path("dataease").path("ports").isEmpty())
            throw new IllegalArgumentException("当前 Compose 无法取消 8100 映射，请更新 Docker Compose 后再升级。");
    }

    private static void verifyDeploymentInputs(Map<String, Object> before, Map<String, Object> after) {
        var files = new TreeSet<>(before.keySet());
        files.addAll(after.keySet());
        for (String file : files) {
            if (before.containsKey(file) && after.containsKey(file) && Objects.equals(before.get(file), after.get(file))) continue;
            String item = switch (file) {
                case "gatewayOnly" -> "网关端口映射";
                case "install.conf" -> "install.conf 默认参数";
                default -> VENDOR_COMPOSE_FILES.contains(file) ? file
                        : file.startsWith("dataease/apisix/") ? "APISIX 网关文件"
                        : file.contains("drivers/") ? "JDBC 驱动" : "部署模板";
            };
            throw new IllegalArgumentException("两个离线包的" + item + "不同，无法保留原配置。请使用原厂离线升级流程。");
        }
    }

    // During a rollback the override may already point back to the old release
    // while its stopped containers still use the other release's images.
    void verifyGatewayResume(Map<String, Object> original, Map<String, Object> upgraded,
            Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        if (!DataEaseOfflinePackage.supportsGatewayUpgrade(original, upgraded)
                || !Objects.equals(original.get("version"), instance.get("version"))
                || !Objects.equals(original.get("arch"), instance.get("arch"))
                || !Objects.equals(original.get("arch"), upgraded.get("arch")))
            throw new IllegalArgumentException("回退版本或架构与原网关升级任务不一致。");
        verifyVendorRuntime(original, upgraded, instance, credentials, true, true);
    }

    private void verifyVendorRuntime(Map<String, Object> current, Map<String, Object> other,
            Map<String, Object> instance, Map<String, String> credentials, boolean rollback, boolean gateway) throws Exception {
        var before = vendorImages(current, instance);
        var after = vendorImages(other, instance);
        String app = text(instance, "applicationService", "");
        var live = compose.config(instance, credentials);
        if (!Boolean.TRUE.equals(live.get("_vendorEnterprise")) || !Objects.equals(live.get("name"), instance.get("composeProject")))
            throw new IllegalArgumentException("无法确认受管企业版 Compose 项目。");
        String architecture = text(instance, "arch", "");
        if (!(live.get("services") instanceof Map<?, ?> services) || !before.keySet().equals(services.keySet()))
            throw new IllegalArgumentException("实际 Compose 服务组成与当前版本离线包不一致。");
        var currentImages = inspectImages(instance, credentials, before.values());
        for (var entry : before.entrySet()) {
            String service = entry.getKey();
            var image = entry.getValue();
            if (!(services.get(service) instanceof Map<?, ?> definition)
                    || !Objects.equals(definition.get("image"), image.get("reference"))
                    || !imageMatches(currentImages, image, architecture))
                throw new IllegalArgumentException("实际 " + service + " 镜像与当前版本离线包不一致，无法保证回退。");
            String container = compose.containerId(instance, credentials, service);
            Object activeImage = container.isBlank() ? null : compose.container(instance, credentials, container).get("Image");
            boolean unchangedContainer = rollback && (Set.of(app, "task-actuator").contains(service)
                    || gateway && (service.equals("apisix") || service.equals("api") &&
                            (DataEaseOfflinePackage.v2GatewayRelease(current) || DataEaseOfflinePackage.v2GatewayRelease(other))))
                    && (container.isBlank() || imageIdentityMatches(after.get(service), activeImage));
            if (!imageIdentityMatches(image, activeImage) && !unchangedContainer)
                throw new IllegalArgumentException("实际 " + service + " 容器与当前版本离线包不一致，无法保证回退。");
        }
        managedReleaseLayout(instance, credentials, live);
    }

    private Map<String, Object> deploymentInputs(Map<String, Object> pkg, boolean gateway, boolean v2Gateway) throws Exception {
        // Compare everything except the exact settings reproduced by the release override.
        boolean modern = gateway && !v2Gateway && !DataEaseOfflinePackage.gatewayUpgradeFrom(pkg).isEmpty();
        boolean updatedV2 = v2Gateway && DataEaseOfflinePackage.v2GatewayRelease(pkg);
        Path root = Path.of(text(pkg, "contentRoot", ""));
        var result = new TreeMap<String, Object>();
        if (v2Gateway && updatedV2 != DataEaseOfflinePackage.gatewayOnly(root))
            throw new IllegalArgumentException("离线包的企业版端口设置与原厂升级规则不符。");
        if (gateway && !v2Gateway) result.put("gatewayOnly", DataEaseOfflinePackage.gatewayOnly(root));
        var yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        for (String file : VENDOR_COMPOSE_FILES) {
            Object data = yaml.load(Files.readString(MediaService.safeChild(root, "dataease/" + file)));
            var structure = json.convertValue(data, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            String name = switch (file) {
                case "docker-compose.yml" -> "dataease";
                case "docker-compose-task.yml" -> "task-actuator";
                case "docker-compose-apisix.yml" -> gateway ? "apisix" : null;
                case "docker-compose-playwright.yml" -> v2Gateway ? "api" : null;
                default -> null;
            };
            if (name != null) {
                if (!(structure.get("services") instanceof Map<?, ?> services) || !(services.get(name) instanceof Map<?, ?> service))
                    throw new IllegalArgumentException("无法核对离线包的 " + name + " 配置。");
                service.remove("image");
                if (updatedV2 && Set.of("dataease", "task-actuator").contains(name)
                        && (!(service.get("environment") instanceof Map<?, ?> env) || !env.remove("TZ", "Asia/Shanghai")))
                    throw new IllegalArgumentException("V2.10.29 的 " + name + " 时区设置与原厂配置不符。");
                if (modern && !name.equals("apisix") && !V3_SYNC_ENV.equals(service.remove("environment")))
                    throw new IllegalArgumentException("离线包的 " + name + " 启动参数与原厂配置不符。");
                if (modern && name.equals("dataease") && (!(service.get("volumes") instanceof List<?> mounts)
                        || !mounts.remove("${DE_BASE}/dataease3.0" + REPORT_MOUNT)))
                    throw new IllegalArgumentException("离线包的报告目录挂载与原厂配置不符。");
            }
            result.put(file, structure);
        }
        String driver = modern ? "mariadb-java-client-3.3.7.jar" : "mariadb-java-client-3.3.6.jar";
        if (pkg.get("files") instanceof Map<?, ?> files) files.forEach((name, digest) -> {
            String file = String.valueOf(name);
            if (gateway && !v2Gateway && (file.equals("drivers/" + driver) || file.equals("dataease/drivers/" + driver))) return;
            if (file.startsWith("dataease/templates/") && !file.equals("dataease/templates/version")
                    || file.startsWith("dataease/apisix/") || file.startsWith("dataease/bin/mysql/")
                    || file.startsWith("drivers/") || file.startsWith("dataease/drivers/"))
                result.put(file, digest);
        });
        var defaults = DataEaseOfflinePackage.vendorEnvironment(root.resolve("install.conf"));
        for (String key : List.of("DE_VERSION", "DE_TAG", "DE_IMAGE_TAG")) defaults.remove(key);
        if (modern && !defaults.remove("DE_SYNC_AUTH_ENABLED", "false"))
            throw new IllegalArgumentException("目标包的同步认证默认值与原厂配置不符。");
        result.put("install.conf", defaults);
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> vendorImages(Map<String, Object> pkg, Map<String, Object> instance) {
        var images = (Map<String, Map<String, Object>>) pkg.get("images");
        var result = new LinkedHashMap<>((Map<String, Map<String, Object>>) pkg.get("enterpriseImages"));
        result.put(text(instance, "applicationService", ""), images.get("application"));
        result.put(text(instance, "databaseService", ""), images.get("database"));
        return result;
    }

    @SuppressWarnings("unchecked")
    String requireInstallSpace(Map<String, Object> pkg, Map<String, Object> instance, Map<String, String> credentials,
            String directory, OfflineDockerRuntime.Plan runtime) throws Exception {
        boolean bootstrap = runtime.bootstrap();
        boolean scripted = VendorInstaller.ordinary(instance);
        Path content = Path.of(text(pkg, "contentRoot", ""));
        boolean external = "external".equals(instance.get("dbMode"));
        var images = (Map<String, Map<String, Object>>) pkg.get("images");
        var required = new ArrayList<>(List.of(images.get("application")));
        if (!external) required.add(images.get("database"));
        if (pkg.get("enterpriseImages") instanceof Map<?, ?> extra)
            required.addAll(((Map<String, Map<String, Object>>) extra).values());
        var archives = new LinkedHashMap<String, Object>();
        Map<String, String> local = bootstrap ? Map.of() : inspectImages(instance, credentials, required);
        for (var image : required) {
            if (imageMatches(local, image, text(pkg, "arch", ""))) continue;
            if ((instance.containsKey("sameHostSourceProject") || Boolean.TRUE.equals(instance.get("independentInstall"))) && local.containsKey(image.get("reference")))
                throw new IllegalArgumentException("同机目标存在同名但摘要不同的镜像。请先核对 V2 和 V3 离线包，不能覆盖源端镜像。");
            archives.putIfAbsent(text(image, "archive", ""), image.get("dockerLoadBytes"));
        }
        var sizes = imageSpace(content, archives);
        var docker = new ArrayList<UpgradeCapacity.Demand>();
        if (bootstrap) {
            String root = host.capture(instance, credentials, "if test -d /var/lib/docker; then echo /var/lib/docker; else echo /var/lib; fi");
            docker.add(new UpgradeCapacity.Demand(path(root.strip()), "新 Docker 镜像盘", sizes.load()));
            docker.add(new UpgradeCapacity.Demand(scripted && runtime.mode() == OfflineDockerRuntime.Mode.INSTALL ? "/usr/bin" : "/opt", "离线运行时", 512 * UpgradeCapacity.MIB));
        } else docker.addAll(UpgradeCapacity.dockerDemand(host, instance, credentials, sizes.load()));
        if (runtime.mode() == OfflineDockerRuntime.Mode.COMPOSE)
            docker.add(new UpgradeCapacity.Demand("/usr/bin", "离线 Compose", 128 * UpgradeCapacity.MIB));
        var importing = new ArrayList<>(docker);
        long staging = scripted ? 2 * VendorInstaller.stagingBytes(pkg, runtime.mode()) : 0;
        importing.add(new UpgradeCapacity.Demand("/tmp", "安装文件与镜像中转", Math.max(staging, Math.max(sizes.transfer(),
                (bootstrap ? 512 : 64) * UpgradeCapacity.MIB))));
        var deploying = new ArrayList<>(docker);
        // Plan for a fresh MySQL data directory, application configuration and initial logs.
        deploying.add(new UpgradeCapacity.Demand(directory, external ? "安装目录与应用日志" : "安装目录与数据库初始化",
                (external ? 1 : 2) * 1024 * UpgradeCapacity.MIB));
        return UpgradeCapacity.requireInstallSpace(host, instance, credentials, importing, deploying)
                + "。需导入 " + archives.size() + " 个镜像文件，含每个分区 512 MiB 余量。";
    }

    private record ImageSpace(long transfer, long load) {}

    private static ImageSpace imageSpace(Path content, Map<String, Object> archives) throws Exception {
        long transfer = 0, load = 0;
        for (var archive : archives.entrySet()) {
            long bytes = Files.size(MediaService.safeChild(content, archive.getKey()));
            transfer = Math.max(transfer, bytes);
            load = Math.addExact(load, UpgradeCapacity.dockerLoadEstimate(archive.getValue(), bytes));
        }
        return new ImageSpace(transfer, load);
    }

    @SuppressWarnings("unchecked")
    String requireUpgradeSpace(Map<String, Object> pkg, Map<String, Object> instance,
            Map<String, String> credentials, BackupService.UpgradeFootprint backup) throws Exception {
        Path content = Path.of(text(pkg, "contentRoot", ""));
        var images = (Map<String, Map<String, Object>>) pkg.get("images");
        var required = new ArrayList<>(List.of(images.get("application")));
        if (ComposeManager.isVendorEnterprise(instance)) {
            var extra = (Map<String, Map<String, Object>>) pkg.get("enterpriseImages");
            required.add(extra.get("task-actuator"));
            if (text(pkg, "version", "").startsWith("v3.") || DataEaseOfflinePackage.v2GatewayRelease(pkg))
                required.add(extra.get("apisix"));
            if (DataEaseOfflinePackage.v2GatewayRelease(pkg)) required.add(extra.get("api"));
        }
        boolean patch = ComposeManager.isVendorEnterprise(instance)
                && DataEaseOfflinePackage.supportsV2ComponentUpgrade(text(instance, "version", ""), pkg);
        if (patch) required.add(images.get("database"));
        String architecture = text(instance, "arch", "");
        var archives = new LinkedHashMap<String, Object>();
        var local = inspectImages(instance, credentials, required);
        for (var image : required) {
            if (imageMatches(local, image, architecture)) continue;
            if (ComposeManager.isVendorEnterprise(instance) && local.containsKey(image.get("reference")))
                throw new IllegalArgumentException("服务器已有同名但摘要不同的升级镜像，请先核对镜像来源。");
            String archive = text(image, "archive", "");
            archives.putIfAbsent(archive, image.get("dockerLoadBytes"));
        }
        var sizes = imageSpace(content, archives);
        long load = sizes.load(), transfer = sizes.transfer();
        String data = path(text(instance, "path", ""));
        long resources = backup.resources();
        var docker = UpgradeCapacity.dockerDemand(host, instance, credentials, load);
        var transferTmp = new UpgradeCapacity.Demand("/tmp", "目标临时目录", transfer);
        var resourceTmp = new UpgradeCapacity.Demand("/tmp", "目标临时目录", Math.multiplyExact(resources, 2));
        var deployment = new UpgradeCapacity.Demand(data, "目标安装目录", resources);
        var mysql = new UpgradeCapacity.Demand(backup.databaseDirectory(), "目标 MySQL 数据盘", backup.database());
        var importPhase = new ArrayList<>(docker);
        importPhase.add(transferTmp);
        var rollback = new ArrayList<>(docker);
        rollback.addAll(List.of(resourceTmp, deployment, mysql));
        if (patch) {
            long bytes = Long.parseLong(host.capture(instance, credentials,
                    HostCommands.managedLocal(instance) ? HostCommands.localFiles(instance, "mysql-check")
                            : "du -sb -- " + quote(backup.databaseDirectory())).split("\\s+")[0]);
            rollback.add(new UpgradeCapacity.Demand(backup.databaseDirectory(), "旧 MySQL 冷副本", bytes));
        }
        return UpgradeCapacity.requireSpace(host, instance, credentials, backup.repository(), backup.repositoryBytes(),
                List.of(new UpgradeCapacity.Demand("/tmp", "目标临时目录", resources)),
                importPhase, rollback);
    }

    void checkDirectory(Map<String, Object> config, Map<String, String> credentials, String target,
            boolean claim) throws Exception {
        if (host.capture(config, credentials, ExecutionService.writableAncestor(target)).isBlank())
            throw new IllegalArgumentException("安装目录不可写或含符号链接。");
        String result = host.capture(config, credentials, "umask 077; d=" + quote(target)
                + "; if [ -L \"$d\" ]; then echo occupied; elif [ -e \"$d\" ] && "
                + "{ [ ! -d \"$d\" ] || ! entries=$(ls -A -- \"$d\") || [ -n \"$entries\" ]; }; then echo occupied; "
                + (claim ? "elif ! mkdir -p -- \"$d\" || [ -L \"$d\" ] || [ \"$(cd -- \"$d\" && pwd -P)\" != \"$d\" ] || ! mkdir -- \"$d/.ops-install-claim\"; then echo denied; " : "")
                + "else echo ready; fi");
        if (!"ready".equals(result.strip()))
            throw OperationDiagnostic.failure("核对安装目录", "独立安装目录",
                    "occupied".equals(result.strip()) ? "目标安装目录非空、不可读取或为符号链接，未覆盖已有文件。"
                            : "无法独占目标安装目录，目录已被占用或当前连接无写入权限。",
                    "请核对目标服务器的安装目录和权限，选择独立空目录后重新预检查。");
    }

    @SuppressWarnings("unchecked")
    void install(
            Map<String, Object> pkg,
            Map<String, Object> config,
            Map<String, String> credentials,
            boolean upgrade,
            Consumer<String> log,
            ExecutionService.InstallProgress progress)
            throws Exception {
        progress.start(PREPARE_IMAGES, 45);
        Path content = Path.of(text(pkg, "contentRoot", ""));
        String target = path(text(config, "path", ""));
        String version = text(pkg, "version", ""),
                generation = version.startsWith("v2.") ? "2.0" : "3.0";
        Map<String, Object> images = (Map<String, Object>) pkg.get("images");
        Map<String, Object> appImage = (Map<String, Object>) images.get("application");
        Map<String, Object> dbImage = (Map<String, Object>) images.get("database");
        Map<String, Map<String, Object>> enterprise = pkg.get("enterpriseImages") instanceof Map<?, ?> entries
                ? (Map<String, Map<String, Object>>) entries : Map.of();
        boolean vendorRelease = upgrade && ComposeManager.isVendorEnterprise(config);
        boolean patch = vendorRelease
                && DataEaseOfflinePackage.supportsV2ComponentUpgrade(text(config, "version", ""), pkg);
        boolean external = "external".equals(config.get("dbMode"));
        boolean gatewayChange = false;
        ReleaseLayout layout = ReleaseLayout.APPLICATIONS;
        if (external) {
            if (upgrade)
                throw new IllegalArgumentException("外部 MySQL 仅支持全新安装。");
            ExternalMySql.validate(config, credentials);
        } else if (!upgrade) {
            if (!credentials.getOrDefault("dbUser", text(config, "dbUser", "")).equals("root"))
                throw new IllegalArgumentException("内置 MySQL 安装请使用 root 管理账号");
            if (credentials.getOrDefault("dbPassword", "").length() < 8)
                throw new IllegalArgumentException("新建 MySQL 管理密码至少8个字符");
            String database = text(config, "dbName", "");
            if (!database.matches("[A-Za-z][A-Za-z0-9_]{0,63}"))
                throw new IllegalArgumentException("新数据库名称仅支持字母、数字与下划线");
        } else {
            var existing = OperationDiagnostic.at("识别 DataEase 部署",
                    () -> compose.inspectDeployment(config, new LinkedHashMap<>(credentials)));
            if (!"已停止".equals(existing.instance().get("status")))
                throw new IllegalArgumentException("升级前须确认应用停止");
            if (vendorRelease)
                layout = managedReleaseLayout(existing.instance(), credentials, existing.composeConfig());
            if (vendorRelease && (generation.equals("3.0") || DataEaseOfflinePackage.v2GatewayRelease(pkg) || layout.v2Gateway())) {
                if (!(existing.composeConfig().get("services") instanceof Map<?, ?> services)
                        || !(services.get("apisix") instanceof Map<?, ?> gateway))
                    throw new IllegalStateException("无法确认已安装的 APISIX 网关。");
                gatewayChange = !Objects.equals(gateway.get("image"), enterprise.get("apisix").get("reference"));
                if (gatewayChange) {
                    if (generation.equals("2.0")) layout = layout.switchV2Gateway(DataEaseOfflinePackage.v2GatewayRelease(pkg));
                    else layout = DataEaseOfflinePackage.gatewayUpgradeFrom(pkg).isEmpty()
                            ? ReleaseLayout.GATEWAY : ReleaseLayout.GATEWAY_UPGRADE;
                }
            }
        }
        boolean scripted = !upgrade && VendorInstaller.ordinary(config) && "install".equals(config.get("operationPurpose"));
        if (!upgrade && !scripted) checkDirectory(config, credentials, target, false);
        String remote = "/tmp/deops-offline-" + UUID.randomUUID();
        host.run(config, credentials, "umask 077; mkdir " + quote(remote), line -> {});
        try {
            Map<String, List<String>> archives = new LinkedHashMap<>();
            Map<String, Map<String, Object>> requiredImages = new LinkedHashMap<>();
            requiredImages.put("DataEase", appImage);
            if (vendorRelease) {
                requiredImages.put("同步执行器", enterprise.get("task-actuator"));
                if (generation.equals("3.0") || gatewayChange || layout.v2Gateway())
                    requiredImages.put("APISIX", enterprise.get("apisix"));
                if (generation.equals("2.0") && (gatewayChange || layout.v2Gateway()))
                    requiredImages.put("截图服务", enterprise.get("api"));
            } else if (!upgrade) {
                if (!external) requiredImages.put("MySQL", dbImage);
                enterprise.forEach((service, image) -> requiredImages.put(switch (service) {
                    case "api" -> "截图服务";
                    case "task-actuator" -> "同步执行器";
                    case "apisix" -> "APISIX";
                    case "etcd" -> "etcd";
                    default -> throw new IllegalArgumentException("离线包中存在未识别的配套服务");
                }, image));
            }
            if (patch) requiredImages.put("MySQL", dbImage);
            String arch = text(pkg, "arch", "");
            var local = inspectImages(config, credentials, requiredImages.values());
            var reused = new ArrayList<String>();
            for (var entry : requiredImages.entrySet()) {
                var image = entry.getValue();
                if (imageMatches(local, image, arch)) reused.add(entry.getKey());
                else {
                    if ((vendorRelease || config.containsKey("sameHostSourceProject") || Boolean.TRUE.equals(config.get("independentInstall"))) && local.containsKey(image.get("reference")))
                        throw new IllegalStateException("目标服务器上的同名镜像与离线包不一致，已停止加载。");
                    archives.computeIfAbsent(text(image, "archive", ""), key -> new ArrayList<>()).add(entry.getKey());
                }
            }
            if (!reused.isEmpty())
                log.accept("镜像 ID 和架构一致，已复用本机的 " + String.join("、", reused) + " 镜像。");
            int imported = 0;
            for (String archive : archives.keySet()) {
                long started = System.nanoTime();
                String position = String.join("、", archives.get(archive)) + " 镜像 "
                        + (imported + 1) + " / " + archives.size();
                importImageArchive(config, credentials, pkg, archive, remote, position, log, progress);
                imported++;
                log.accept(position + " 导入完成，传输和导入耗时 "
                        + Duration.ofNanos(System.nanoTime() - started).toSeconds() + " 秒。");
            }
            // A docker load can replace tags other than the requested one. Re-read the whole set after any import.
            if (imported > 0) local = inspectImages(config, credentials, requiredImages.values());
            int verified = 0;
            for (var entry : requiredImages.entrySet()) {
                if (!imageMatches(local, entry.getValue(), arch))
                    throw new IllegalStateException(entry.getKey() + " 镜像 ID 或实际架构不匹配，已阻止部署");
                verified++;
                progress.detail(entry.getKey() + " 镜像 ID 和架构匹配，已核验 " + verified + " / " + requiredImages.size() + "。");
            }
            log.accept("已核对全部 " + verified + " 个镜像的 ID 和实际 CPU 架构。");
            progress.complete("已核对 " + requiredImages.size() + " 个镜像的 ID 和架构，导入 "
                    + imported + " 个离线镜像归档。");
            progress.start(WRITE_CONFIG, 60);
            if (vendorRelease) {
                compose.verifyStopped(config, credentials);
                if (patch) {
                    progress.beforeVendorSwitch();
                    progress.detail("保存旧版配置和 MySQL 数据目录，准备原厂补丁配置。");
                    applyV2Patch(config, credentials, pkg, dbImage, log);
                } else {
                    String release = target + "/" + ComposeManager.RELEASE_OVERRIDE;
                    String staged = release + "-" + UUID.randomUUID();
                    var updated = vendorReleaseConfig(pkg, config, layout);
                    if (gatewayChange) {
                        String report = quote(target + "/data/report-artifacts");
                        host.run(config, credentials, "test ! -L " + quote(target + "/data") + " && test ! -L "
                                + report + " && mkdir -p -- " + report, line -> {});
                        log.accept("切换到离线包中的 APISIX " + DataEaseOfflinePackage.gatewayVersion(pkg)
                                + "，保留网关配置、端口和 etcd 路由。");
                    }
                    try {
                        upload(config, credentials, releaseBytes(updated, layout), staged);
                        progress.beforeVendorSwitch();
                        host.run(config, credentials, "test ! -L " + quote(release) + " && mv -fT -- "
                                + quote(staged) + " " + quote(release), line -> {});
                    } catch (Exception failure) {
                        discardStagedFile(config, credentials, staged, failure);
                        throw failure;
                    }
                    updateVendorDectl(config, credentials, target);
                }
            } else if (upgrade) {
                Map<String, Object> cfg = compose.config(config, credentials);
                Map<String, Object> services = (Map<String, Object>) cfg.get("services");
                Map<String, Object> app =
                        (Map<String, Object>) services.get(config.get("applicationService"));
                String service = text(config, "applicationService", "");
                app.put("image", appImage.get("reference"));
                app.put("pull_policy", "never");
                if (Boolean.TRUE.equals(cfg.get("_vendorCommunity"))) {
                    // Keep the vendor's main and MySQL files separate when upgrading.
                    Map<String, Object> release = Map.of("services", Map.of(service,
                            Map.of("image", appImage.get("reference"), "pull_policy", "never")));
                    upload(config, credentials, communityCompose(content, release, service),
                            target + "/" + ComposeManager.RELEASE_OVERRIDE);
                    updateVendorDectl(config, credentials, target);
                } else {
                    cfg.keySet().removeIf(key -> key.startsWith("_"));
                    upload(config, credentials, communityCompose(content, cfg, service),
                            target + "/" + config.get("composeFile"));
                }
            } else if (scripted) {
                boolean directEtcd = !enterprise.isEmpty() && Boolean.TRUE.equals(enterprise.get("etcd").get("directEtcd"));
                finishVendorInstall(pkg, config, credentials, content, target, generation, !enterprise.isEmpty(), directEtcd);
                log.accept("已读取原厂安装结果，正在核对镜像、服务和挂载。");
            } else {
                checkDirectory(config, credentials, target, true);
                progress.directoryClaimed();
                String parent = Path.of(target).getParent().toString();
                String canonicalParent =
                        host.capture(config, credentials, "cd " + quote(parent) + " && pwd -P");
                target = canonicalParent + "/" + Path.of(target).getFileName();
                config.put("path", target);
                if ("install".equals(config.get("operationPurpose")) && Boolean.TRUE.equals(config.get("independentInstall"))) {
                    new VendorInstaller(host).claim(config, credentials);
                    config.put("installWritesStarted", true);
                }
                if (enterprise.isEmpty())
                    createDeployment(config, credentials, content, target, generation, appImage, dbImage);
                else {
                    boolean directEtcd = Boolean.TRUE.equals(enterprise.get("etcd").get("directEtcd"));
                    createVendorDeployment(config, credentials, content, target, generation, directEtcd);
                    if (directEtcd) log.accept("已核对 etcd 容器内监听地址和持久化目录，未发布宿主机端口。");
                }
                log.accept("已生成应用与数据库部署配置，尚未启动应用");
                copyResources(config, credentials, content, target, remote);
                log.accept("已复制离线包内置字体、地图与静态资源");
            }
            if (!vendorRelease || gatewayChange && generation.equals("3.0")) {
                copyDrivers(config, credentials, pkg, content, target, generation);
                log.accept("已核对并更新元数据库驱动");
            }
            config.put("deploymentAdapter", enterprise.isEmpty()
                    ? DataEaseOfflinePackage.ADAPTER : ComposeManager.VENDOR_ENTERPRISE_ADAPTER);
            config.put("version", version);
            config.put("applicationService", "dataease");
            progress.complete(patch ? "已升级并核验内置 MySQL，原数据目录已保留。"
                    : gatewayChange && generation.equals("2.0") ? "已切换 APISIX、截图服务、应用和同步执行器。"
                    : gatewayChange ? "已更新 APISIX、应用、同步执行器和 JDBC 驱动，保留原端口和网关配置。"
                    : vendorRelease ? "已更新应用和同步执行器的独立版本配置。"
                    : upgrade ? "应用镜像配置和数据库驱动已更新。"
                    : "部署配置、内置资源和数据库驱动已准备完成。");
            progress.start(verifyEnvironmentStage(upgrade, external), 75);
            if (!upgrade) {
                String dbService = external ? "" : enterprise.isEmpty() && !scripted ? "mysql" : text(config, "databaseService", "");
                config.put("databaseService", dbService);
                config.put("composeFile", "docker-compose.yml");
                if (scripted || !enterprise.isEmpty()) {
                    Map<String, Object> expectedImages = new LinkedHashMap<>();
                    expectedImages.put("dataease", appImage.get("reference"));
                    if (!external) expectedImages.put(dbService, dbImage.get("reference"));
                    enterprise.forEach((name, image) -> expectedImages.put(name, image.get("reference")));
                    compose.validateVendorDeployment(config, credentials, expectedImages);
                    installVendorDectl(config, credentials, target);
                } else if (config.containsKey("installClaim") || config.containsKey("sameHostSourceProject")) {
                    if (config.containsKey("installClaim")) compose.validateIndependentCommunity(config, credentials);
                    installVendorDectl(config, credentials, target);
                }
            }
            boolean bindDeployment = !upgrade && Set.of("restore", "install").contains(text(config, "operationPurpose", ""));
            if (!upgrade && !external) {
                String dbService = text(config, "databaseService", "");
                host.run(
                        config,
                        credentials,
                        compose.command(config) + " up -d --pull never --no-deps " + quote(dbService),
                        line -> {});
                // A failed first boot must remain removable without trusting a recycled container name.
                progress.databaseCreated(config, credentials);
                if (!enterprise.isEmpty()) awaitDatabase(config, credentials, bindDeployment, log);
            }
            Map<String, Object> expected = new LinkedHashMap<>(config);
            expected.remove("version");
            Map<String, Object> installed =
                    compose.inspect(expected, new LinkedHashMap<>(credentials));
            if (!upgrade && !external && enterprise.isEmpty()) {
                // Resolve the private route from the generated Compose and the actual JDBC settings.
                if (!ComposeManager.usesPrivateMysql(installed))
                    throw new IllegalStateException("无法确认内置 MySQL 的容器连接，已停止安装。请核对应用数据源与 MySQL 服务。");
                awaitDatabase(installed, credentials, bindDeployment, log);
            }
            if (!version.equals(installed.get("version"))
                    || !(external ? ComposeManager.managedExternal(installed) : compose.supportedDeployment(installed))
                    || !"已停止".equals(installed.get("status")))
                throw new IllegalStateException("安装实际版本、停止状态或服务组成未通过核查");
            config.putAll(installed);
            log.accept(external ? "已配置外部 MySQL，不安装本地数据库。" : "单机部署配置已核对，内置 MySQL 已就绪。");
            progress.complete(external ? "已核对应用连接的 MySQL 地址、端口和库名。"
                    : upgrade ? "已核对实际版本和服务组成，应用保持停止。"
                    : "已连接内置 MySQL，并核对部署版本和服务组成。");
        } finally {
            try {
                host.run(config, credentials, "rm -rf -- " + quote(remote), line -> {});
            } catch (Exception ignored) {
                /* Task records retain uncertain outcomes. */
            }
        }
    }

    // Community deployments generate their own Compose file. Keep interpolation for the known
    // vendor option only, after escaping ordinary values such as database passwords.
    private byte[] communityCompose(Path content, Map<String, Object> deployment, String service) throws Exception {
        ObjectNode rendered = json.valueToTree(ComposeManager.literalConfig(deployment));
        var yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        Object source = yaml.load(Files.readString(MediaService.safeChild(content, "dataease/docker-compose.yml")));
        String options = json.valueToTree(source).at("/services/dataease/environment/JAVA_TOOL_OPTIONS").asText("").strip();
        if (VENDOR_TOOL_OPTIONS.equals(options) || BASE64_OPTION.equals(options)) {
            var env = rendered.path("services").path(service).withObjectProperty("environment");
            String current = env.path("JAVA_TOOL_OPTIONS").asText("").strip();
            if (current.isEmpty()) env.put("JAVA_TOOL_OPTIONS", options);
            else if (!Arrays.asList(current.split("\\s+")).contains(BASE64_OPTION))
                env.put("JAVA_TOOL_OPTIONS", current + " " + BASE64_OPTION);
        }
        return json.writeValueAsBytes(rendered);
    }

    private void createDeployment(
            Map<String, Object> config,
            Map<String, String> c,
            Path content,
            String target,
            String generation,
            Map<String, Object> appImage,
            Map<String, Object> dbImage)
            throws Exception {
        int port = port(config, "port", 8100);
        List<String> resources =
                List.of(
                        "static-resource",
                        "geo",
                        "map",
                        "appearance",
                        "exportData",
                        "plugin",
                        "font",
                        "driver",
                        "i18n",
                        "report",
                        "report-artifacts");
        boolean external = "external".equals(config.get("dbMode"));
        List<String> directories = new ArrayList<>(List.of("conf", "logs", "cache"));
        if (!external) directories.add("data/mysql");
        resources.forEach(name -> directories.add("data/" + name));
        host.run(
                config,
                c,
                "umask 077; mkdir -p "
                        + String.join(
                                " ",
                                directories.stream().map(d -> quote(target + "/" + d)).toList()),
                line -> {});
        List<String> volumes =
                new ArrayList<>(
                        List.of(
                                target + "/conf:/opt/apps/config",
                                target + "/conf:/opt/dataease" + generation + "/conf",
                                target + "/logs:/opt/dataease" + generation + "/logs",
                                target + "/cache:/opt/dataease" + generation + "/cache"));
        resources.forEach(
                name ->
                        volumes.add(
                                target
                                        + "/data/"
                                        + name
                                        + ":/opt/dataease"
                                        + generation
                                        + "/data/"
                                        + name));
        Map<String, String> environment = new LinkedHashMap<>();
        for (String prefix : List.of("DE_DB_", "DE_MYSQL_")) {
            environment.put(prefix + "HOST", external ? text(config, "dbHost", "") : "mysql");
            environment.put(prefix + "PORT", external ? text(config, "dbPort", "") : "3306");
            environment.put(prefix + "USER", external ? c.get("dbUser") : "root");
            environment.put(prefix + "PASSWORD", c.get("dbPassword"));
            environment.put(
                    prefix + "PARAMS",
                    "useUnicode=true&characterEncoding=UTF-8&useSSL=false&allowPublicKeyRetrieval=true");
        }
        environment.put("DE_DB_DATABASE", text(config, "dbName", ""));
        environment.put("DE_MYSQL_DB", text(config, "dbName", ""));
        environment.put("DE_SPRING_PROFILE", generation.equals("3.0") ? "mysql" : "");
        environment.put("DE_CONTEXT_PATH", "");
        environment.put("DE_LOGIN_TIMEOUT", "960");
        environment.put("DE_EXPORT_VIEWS_LIMIT", "100000");
        environment.put("DE_EXPORT_DATASET_LIMIT", "100000");
        environment.put("DE_ORIGIN_LIST", "http://localhost:" + port);
        environment.put("DE_SERVERS", "dataease");
        environment.put("DE_PLAYWRIGHT_SERVER", "http://127.0.0.1:3000/screenshot");
        environment.put("QUARTZ_ENABLED", "true");
        environment.put("SPRING_QUARTZ_AUTO_STARTUP", "false");
        environment.put("SPRING_CONFIG_ADDITIONAL_LOCATION", "file:/opt/apps/config/");
        environment.put("DATAEASE_PATH_SUBSTITULE", "/opt/dataease" + generation + "/conf/substitule.json");
        Map<String, Object> application = new LinkedHashMap<>();
        application.put("image", appImage.get("reference"));
        application.put("pull_policy", "never");
        application.put("ports", List.of(Map.of("target", 8100, "published", String.valueOf(port))));
        application.put("volumes", volumes);
        application.put("environment", environment);
        Map<String, Object> database = new LinkedHashMap<>();
        database.put("image", dbImage.get("reference"));
        database.put("pull_policy", "never");
        database.put(
                "environment",
                Map.of(
                        "MYSQL_ROOT_PASSWORD",
                        c.get("dbPassword"),
                        "MYSQL_ROOT_HOST",
                        "%",
                        "MYSQL_DATABASE",
                        config.get("dbName")));
        database.put("volumes", List.of(target + "/data/mysql:/var/lib/mysql"));
        database.put(
                "command",
                List.of(
                        "--character-set-server=utf8mb4",
                        "--collation-server=utf8mb4_0900_ai_ci",
                        "--max-allowed-packet=67108864"));
        String project = text(config, "composeProject", "deops-" + UUID.randomUUID().toString().substring(0, 12));
        Map<String, Object> deployment = new LinkedHashMap<>();
        deployment.put("name", project);
        Map<String, Object> services = new LinkedHashMap<>();
        services.put("dataease", application);
        if (!external) services.put("mysql", database);
        deployment.put("services", services);
        String appTemplate = Files.readString(content.resolve("dataease/templates/application.yml"));
        upload(
                config,
                c,
                communityCompose(content, deployment, "dataease"),
                target + "/docker-compose.yml");
        upload(
                config,
                c,
                ("DE_INSTALL_MODE=community\nDE_EXTERNAL_DB=" + external + "\n")
                        .getBytes(StandardCharsets.UTF_8),
                target + "/.env");
        upload(
                config,
                c,
                appTemplate.getBytes(StandardCharsets.UTF_8),
                target + "/conf/application.yml");
        if (c.containsKey("initialAdminPassword"))
            upload(config, c, json.writeValueAsBytes(Map.of("pwd", c.get("initialAdminPassword"),
                    "tokenSecret", deploymentSecret())), target + "/conf/substitule.json");
        if (generation.equals("3.0"))
            upload(
                    config,
                    c,
                    Files.readAllBytes(
                            content.resolve("dataease/templates/jpa/application-mysql.yml")),
                    target + "/conf/application-mysql.yml");
        config.put("composeProject", project);
    }

    private static final List<String> VENDOR_COMPOSE_FILES = List.of("docker-compose.yml",
            "docker-compose-mysql.yml", "docker-compose-apisix.yml", "docker-compose-task.yml",
            "docker-compose-playwright.yml");

    private void installVendorDectl(Map<String, Object> config, Map<String, String> credentials,
            String target) throws Exception {
        // A second project always owns its directory command only, even if
        // the neighbouring deployment was discovered without a registered peer.
        boolean privateLauncher = config.containsKey("sameHostSourceProject")
                || Boolean.TRUE.equals(config.get("independentInstall")) || config.containsKey("peerDirectory");
        boolean stale = (!privateLauncher || config.containsKey("peerDirectory"))
                && compose.checkVendorDectlDestination(config, credentials);
        String launcher = target + "/bin/dectl";
        String bin = quote(target + "/bin"), runtime = quote(target + "/.ops-runtime");
        host.run(config, credentials, "umask 077; test ! -L " + bin + " && test ! -L " + runtime
                + " && mkdir -p -- " + bin + " " + runtime, line -> {});
        if (stale) uploadText(config, credentials, target, ".ops-runtime/dectl-link.bak", launcher + "\n");
        if (config.containsKey("installClaim") && !privateLauncher && !stale)
            config.put("installDectl", true);
        updateVendorDectl(config, credentials, target);
        uploadText(config, credentials, target, ".ops-runtime/compose-project", text(config, "composeProject", "") + "\n");
        host.run(config, credentials, "chmod 700 " + quote(launcher)
                + (privateLauncher ? "" : HostCommands.managedLocal(config)
                        ? " && " + HostCommands.localDectl(target, stale ? "verify-link" : "link")
                        : stale ? " && test \"$(readlink -- /usr/local/bin/dectl)\" = " + quote(launcher)
                        : " && ln -s -- " + quote(launcher) + " /usr/local/bin/dectl"), line -> {});
    }

    void prepareNativeLauncher(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        String root = path(text(instance, "path", ""));
        String dir = root + "/.ops-runtime";
        host.run(instance, credentials, "umask 077; test ! -L " + quote(dir) + " && mkdir -p -- " + quote(dir), line -> {});
        uploadText(instance, credentials, root, ".ops-runtime/native-project", text(instance, "composeProject", "") + "\n");
        updateVendorDectl(instance, credentials, root);
    }

    private void updateVendorDectl(Map<String, Object> config, Map<String, String> credentials, String target) throws Exception {
        String launcher = target + (Boolean.TRUE.equals(config.get("nativeInstallation")) ? "/.ops-runtime/dectl" : "/bin/dectl");
        String staged = launcher + "-" + UUID.randomUUID();
        try (var resource = OfflineComposeInstaller.class.getResourceAsStream("/operations/vendor-dectl.sh")) {
            if (resource == null) throw new IllegalStateException("离线部署的 dectl 命令缺失。");
            upload(config, credentials, resource.readAllBytes(), staged);
        }
        host.run(config, credentials, "chmod 700 " + quote(staged) + " && mv -fT -- "
                + quote(staged) + " " + quote(launcher), line -> {});
    }

    // Keep the script's generated Compose files intact on standard paths. Apply only
    // explicit user settings, managed credentials and the minimal runtime metadata.
    private void finishVendorInstall(Map<String, Object> pkg, Map<String, Object> config, Map<String, String> c,
            Path content, String target, String generation, boolean enterprise, boolean directEtcd) throws Exception {
        boolean external = "external".equals(config.get("dbMode"));
        boolean v2 = generation.equals("2.0");
        Path vendor = content.resolve("dataease");
        var env = VendorInstaller.variables(pkg, config, c);
        var files = VENDOR_COMPOSE_FILES.stream()
                .filter(file -> enterprise || file.equals("docker-compose.yml") || file.equals("docker-compose-mysql.yml"))
                .filter(file -> !external || !file.equals("docker-compose-mysql.yml")).toList();
        config.put("composeFiles", files);
        String prefix = v2 ? "DE_MYSQL_" : "DE_DB_";
        StringBuilder extra = new StringBuilder();
        if (enterprise) {
            extra.append("DE_OPS_VENDOR_COMPOSE=true\n");
            String key = deploymentSecret();
            env.put("DE_APISIX_KEY", key);
            extra.append("DE_APISIX_KEY=").append(key).append('\n');
            String asset = DataEaseOfflinePackage.APISIX_CONFIG;
            uploadText(config, c, target, asset, Files.readString(vendor.resolve(asset)).replace("DE_APISIX_KEY", key));
            var assets = DataEaseOfflinePackage.gatewayAssets(vendor).stream()
                    .map(file -> quote(target + "/" + file)).toList();
            host.run(config, c, "chmod 644 " + String.join(" ", assets), line -> {});
        } else {
            env.put("DE_APISIX_KEY", "DE_APISIX_KEY");
            extra.append("DE_OPS_VENDOR_COMMUNITY=true\nCOMPOSE_PROJECT_NAME=deops-")
                    .append(UUID.randomUUID().toString(), 0, 12).append('\n');
        }
        if (!Path.of(target).getFileName().toString().equals("dataease" + generation)) {
            extra.append("DE_OPS_INSTALL_DIR=").append(target).append('\n');
            for (String file : files) {
                String yaml = host.capture(config, c, "cat -- " + quote(target + "/" + file));
                uploadText(config, c, target, file, yaml.replace("${DE_BASE}/dataease" + generation, "${DE_OPS_INSTALL_DIR}") + "\n");
            }
        }
        if (external) {
            for (String field : List.of(prefix + "USER", prefix + "PASSWORD")) {
                extra.append(field).append("='").append(dotenvValue(env.get(field))).append("'\n");
                env.put(field, json.writeValueAsString(env.get(field)));
            }
        } else {
            var defaults = DataEaseOfflinePackage.vendorEnvironment(content.resolve("install.conf"));
            String name = prefix + (v2 ? "DB" : "DATABASE");
            if (!Objects.equals(env.get(name), defaults.get(name)))
                writeBuiltinMysqlFiles(config, c, vendor, target, env, env.get(name), defaults.get(name));
            else host.run(config, c, "cd " + quote(target) + " && chmod 755 bin/mysql && chmod 644 bin/mysql/init.sql conf/my.cnf",
                    line -> {});
        }
        if (external) {
            uploadText(config, c, target, "conf/application.yml",
                    renderVendorTemplate(vendor.resolve("templates/application.yml"), env));
            if (!v2)
                uploadText(config, c, target, "conf/application-mysql.yml",
                        renderVendorTemplate(vendor.resolve("templates/jpa/application-mysql.yml"), env));
        } else if (enterprise) {
            // Patch only the vendor's literal gateway placeholder in its rendered file.
            String rendered = host.capture(config, c, "cat -- " + quote(target + "/conf/application.yml"));
            if (rendered.contains("DE_APISIX_KEY"))
                uploadText(config, c, target, "conf/application.yml",
                        rendered.replace("DE_APISIX_KEY", env.get("DE_APISIX_KEY")) + "\n");
        }
        if (!enterprise && c.containsKey("initialAdminPassword"))
            upload(config, c, json.writeValueAsBytes(Map.of("pwd", c.get("initialAdminPassword"),
                    "tokenSecret", deploymentSecret())), target + "/conf/substitule.json");
        // Preserve the synchronization secret and any additional variables generated by this release.
        uploadText(config, c, target, ".ops-install-claim/managed.env", extra.toString());
        host.run(config, c, "cd " + quote(target) + " && umask 077 && grep -Ev '^("
                + (external ? prefix + "(USER|PASSWORD)|" : "")
                + "DE_APISIX_KEY|DE_OPS_.*|COMPOSE_PROJECT_NAME)=' .env >.ops-install-claim/install.env"
                + " && cat .ops-install-claim/managed.env >>.ops-install-claim/install.env"
                + " && mv -f .ops-install-claim/install.env .env && rm .ops-install-claim/managed.env", line -> {});
        if (directEtcd) {
            createInstanceOverride(config, c, target, files, false, true);
            host.run(config, c, "echo DE_OPS_DIRECT_ETCD=true >>" + quote(target + "/.env"), line -> {});
        }
    }

    private void createVendorDeployment(Map<String, Object> config, Map<String, String> c,
            Path content, String target, String generation, boolean directEtcd) throws Exception {
        Path vendor = content.resolve("dataease");
        boolean v2 = generation.equals("2.0");
        String dbPrefix = v2 ? "DE_MYSQL_" : "DE_DB_";
        String dbNameKey = dbPrefix + (v2 ? "DB" : "DATABASE");
        boolean external = "external".equals(config.get("dbMode"));
        Map<String, String> env = DataEaseOfflinePackage.vendorEnvironment(content.resolve("install.conf"));
        String database = text(config, "dbName", "");
        String dbService = env.get(dbPrefix + "HOST"), defaultDb = env.get(dbNameKey);
        if (!"enterprise".equals(env.get("DE_INSTALL_MODE")) || dbService == null
                || !dbService.matches("[a-z][a-z0-9_-]+") || !"3306".equals(env.get(dbPrefix + "PORT"))
                || !"root".equals(env.get(dbPrefix + "USER"))
                || !"false".equals(env.get(v2 ? "DE_EXTERNAL_MYSQL" : "DE_EXTERNAL_DB"))
                || List.of("DE_EXTERNAL_APISIX", "DE_EXTERNAL_PLAYWRIGHT", "DE_EXTERNAL_SYNC_TASK")
                        .stream().anyMatch(key -> !"false".equals(env.get(key))))
            throw new IllegalArgumentException("企业版离线包的内置服务配置不受支持。");

        String standardDirectory = "dataease" + generation;
        Path targetDirectory = Path.of(target);
        boolean standardName = targetDirectory.getFileName().toString().equals(standardDirectory);
        env.put("DE_BASE", targetDirectory.getParent().toString());
        if (!standardName) env.put("DE_OPS_INSTALL_DIR", target);
        env.put(dbNameKey, database);
        if (external) {
            env.put(v2 ? "DE_EXTERNAL_MYSQL" : "DE_EXTERNAL_DB", "true");
            env.put(dbPrefix + "HOST", text(config, "dbHost", ""));
            env.put(dbPrefix + "PORT", text(config, "dbPort", ""));
            env.put(dbPrefix + "USER", c.get("dbUser"));
            if (!v2) {
                env.put("DE_DB_TYPE", "mysql");
                env.put("DE_SPRING_PROFILE", "mysql");
            }
        }
        env.put(dbPrefix + "PASSWORD", c.get("dbPassword"));
        env.put("DE_APISIX_PORT", String.valueOf(port(config, "port", 9080)));
        env.put("DE_APISIX_KEY", deploymentSecret());
        if (v2 && "true".equals(env.get("DE_SYNC_AUTH_ENABLED"))) {
            env.put("DE_SYNC_AUTH_SECRET", deploymentSecret());
            env.put("DE_SYNC_AUTH_VERSION", "1");
        }
        env.put("DE_OPS_VENDOR_COMPOSE", "true");

        // dectl lives in bin even when the external database needs no bin/mysql scripts.
        List<String> directories = new ArrayList<>(List.of("bin", "conf", "logs", "cache", "data/etcd_data",
                "data/static-resource", "data/geo", "data/map", "data/appearance", "data/exportData",
                "data/plugin", "data/font", "data/driver", "data/i18n", "data/report",
                "data/report-artifacts", "apisix/apisix_conf", "apisix/plugins", "apisix/logs"));
        var gatewayAssets = DataEaseOfflinePackage.gatewayAssets(vendor);
        if (gatewayAssets.contains(DataEaseOfflinePackage.APISIX_LOG_HOOK)) directories.add("apisix/hooks");
        if (!external) directories.addAll(List.of("data/mysql", "bin/mysql"));
        host.run(config, c, "umask 077; mkdir -p "
                + String.join(" ", directories.stream().map(d -> quote(target + "/" + d)).toList())
                + " && chmod 777 " + quote(target + "/data/etcd_data") + " " + quote(target + "/apisix/logs"),
                line -> {});
        List<String> files = VENDOR_COMPOSE_FILES.stream()
                .filter(file -> !external || !file.equals("docker-compose-mysql.yml")).toList();
        for (String file : files) {
            String yaml = Files.readString(vendor.resolve(file));
            // The native installer renders this service-key placeholder in its running directory.
            if (file.equals("docker-compose.yml") || file.equals("docker-compose-mysql.yml")) {
                if (!yaml.contains("DE_MYSQL_HOST:"))
                    throw new IllegalArgumentException("企业版离线包缺少原厂 MySQL 服务名占位符。");
                if (external) {
                    yaml = yaml.replaceFirst("(?m)^    depends_on: *\\R      DE_MYSQL_HOST: *\\R        condition: service_healthy *\\R", "");
                    if (yaml.contains("DE_MYSQL_HOST:"))
                        throw new IllegalArgumentException("离线包的 MySQL 服务依赖不符合原厂模板，无法切换外部库。");
                } else yaml = yaml.replace("DE_MYSQL_HOST:", dbService + ":");
            }
            // Recent V2 and V3 installers remove the host mapping, not the APISIX upstream.
            if (file.equals("docker-compose.yml") && DataEaseOfflinePackage.gatewayOnly(content)) {
                String published = java.util.regex.Pattern.quote("${DE_PORT}:8100");
                String rendered = yaml.replaceFirst("(?m)^    ports:[ \t]*\r?\n      - " + published + "[ \t]*\r?\n", "");
                if (java.util.regex.Pattern.compile("(?m)^    ports:").matcher(rendered).find())
                    throw new IllegalArgumentException("企业版应用端口映射与原厂模板不符，未启动服务。");
                yaml = rendered;
            }
            if (!standardName)
                yaml = yaml.replace("${DE_BASE}/" + standardDirectory, "${DE_OPS_INSTALL_DIR}");
            uploadText(config, c, target, file, yaml);
        }
        String dotenv = env.entrySet().stream().map(entry -> entry.getKey() + "='" + dotenvValue(entry.getValue()) + "'")
                .collect(java.util.stream.Collectors.joining("\n", "", "\n"));
        uploadText(config, c, target, ".env", dotenv);
        // External credentials may contain YAML metacharacters. Render them as string scalars.
        Map<String, String> settings = new LinkedHashMap<>(env);
        if (external) {
            for (String key : List.of(dbPrefix + "USER", dbPrefix + "PASSWORD"))
                settings.put(key, json.writeValueAsString(env.get(key)));
        }
        uploadText(config, c, target, "conf/application.yml",
                renderVendorTemplate(vendor.resolve("templates/application.yml"), settings));
        if (!v2)
            uploadText(config, c, target, "conf/application-mysql.yml",
                    renderVendorTemplate(vendor.resolve("templates/jpa/application-mysql.yml"), settings));
        if (!external) writeBuiltinMysqlFiles(config, c, vendor, target, env, database, defaultDb);
        for (String asset : gatewayAssets) {
            String contentText = Files.readString(vendor.resolve(asset));
            if (asset.equals(DataEaseOfflinePackage.APISIX_CONFIG))
                contentText = contentText.replace("DE_APISIX_KEY", env.get("DE_APISIX_KEY"));
            uploadText(config, c, target, asset, contentText);
            host.run(config, c, "chmod 644 " + quote(target + "/" + asset), line -> {});
        }
        config.put("composeFiles", files);
        config.put("databaseService", external ? "" : dbService);
        if (!external) {
            config.put("dbHost", dbService);
            config.put("dbPort", 3306);
        }
        boolean sameHost = config.containsKey("sameHostSourceProject");
        sameHost |= Boolean.TRUE.equals(config.get("independentInstall"));
        if (sameHost || directEtcd) {
            createInstanceOverride(config, c, target, files, sameHost, directEtcd);
            if (directEtcd) env.put("DE_OPS_DIRECT_ETCD", "true");
            if (sameHost) {
                env.put("DE_OPS_SAME_HOST_TARGET", "true");
                env.put("COMPOSE_PROJECT_NAME", text(config, "composeProject", ""));
            }
            String updated = env.entrySet().stream()
                    .map(entry -> entry.getKey() + "='" + dotenvValue(entry.getValue()) + "'")
                    .collect(java.util.stream.Collectors.joining("\n", "", "\n"));
            uploadText(config, c, target, ".env", updated);
        }
    }

    private void writeBuiltinMysqlFiles(Map<String, Object> config, Map<String, String> c, Path vendor, String target,
            Map<String, String> env, String database, String defaultDb) throws Exception {
        uploadText(config, c, target, "conf/mysql.env", renderVendorTemplate(vendor.resolve("templates/mysql.env"), env));
        uploadText(config, c, target, "conf/my.cnf", Files.readString(vendor.resolve("templates/my.cnf")));
        String init = Files.readString(vendor.resolve("bin/mysql/init.sql"));
        if (!database.equals(defaultDb)) {
            if (defaultDb == null || !init.contains("`" + defaultDb + "`"))
                throw new IllegalArgumentException("无法应用所选数据库名称。");
            init = init.replace("`" + defaultDb + "`", "`" + database + "`");
        }
        uploadText(config, c, target, "bin/mysql/init.sql", init);
        // The image drops privileges before reading these vendor files. Keep credential files private.
        host.run(config, c, "chmod 755 " + quote(target + "/bin/mysql")
                + " && chmod 644 " + quote(target + "/bin/mysql/init.sql") + " "
                + quote(target + "/conf/my.cnf"), line -> {});
    }

    private void createInstanceOverride(Map<String, Object> config, Map<String, String> credentials, String target,
            List<String> vendorFiles, boolean sameHost, boolean directEtcd) throws Exception {
        var services = (Map<?, ?>) compose.config(config, credentials).get("services");
        Map<String, Object> override = new LinkedHashMap<>();
        Map<String, Map<String, Object>> definitions = new LinkedHashMap<>();
        if (sameHost) {
            String project = text(config, "composeProject", "");
            addSameHostAliases(services, project, definitions);
            override.put("name", project);
        }
        if (directEtcd) {
            var etcd = new LinkedHashMap<>(definitions.getOrDefault("etcd", Map.of()));
            etcd.putAll(directEtcdSettings(services, target));
            definitions.put("etcd", etcd);
        }
        override.put("services", definitions);
        uploadText(config, credentials, target, ComposeManager.INSTANCE_OVERRIDE, json.writeValueAsString(override));
        var files = new ArrayList<>(vendorFiles);
        files.add(ComposeManager.INSTANCE_OVERRIDE);
        config.put("composeFiles", files);
    }

    // Without the vendor entrypoint, etcd defaults to localhost and an ephemeral
    // directory. Keep the original bind and the same non-root backup/restore UID.
    static Map<String, Object> directEtcdSettings(Map<?, ?> services, String target) {
        if (!(services.get("etcd") instanceof Map<?, ?> etcd)
                || !(etcd.get("environment") instanceof Map<?, ?> env)
                || !"http://apisix-etcd:2379".equals(env.get("ETCD_ADVERTISE_CLIENT_URLS"))
                || env.containsKey("ETCD_CONFIG_FILE") || etcd.containsKey("ports") || etcd.containsKey("network_mode")
                || !(etcd.get("volumes") instanceof List<?> mounts) || mounts.size() != 1
                || !(mounts.get(0) instanceof Map<?, ?> mount) || !"bind".equals(mount.get("type"))
                || !"/bitnami/etcd".equals(mount.get("target")) || Boolean.TRUE.equals(mount.get("read_only"))
                || !(target + "/" + ComposeManager.ETCD_DATA).equals(mount.get("source")))
            throw new IllegalArgumentException("etcd 的内部地址或数据挂载与原厂单机部署不一致，请检查网关配置。");
        Map<String, String> defaults = Map.of("ETCD_LISTEN_CLIENT_URLS", "http://0.0.0.0:2379",
                "ETCD_DATA_DIR", "/bitnami/etcd/data");
        for (var value : defaults.entrySet())
            if (env.containsKey(value.getKey()) && !value.getValue().equals(env.get(value.getKey())))
                throw new IllegalArgumentException("etcd 已指定其他 " + value.getKey() + "，无法核实网关访问和数据持久化。");
        if (etcd.containsKey("user") && !Set.of("1001", "1001:0").contains(String.valueOf(etcd.get("user"))))
            throw new IllegalArgumentException("etcd 运行用户与备份目录权限不匹配。");
        return Map.of("environment", defaults, "user", text(etcd, "user", "1001:0"));
    }

    private static void addSameHostAliases(Map<?, ?> services, String project,
            Map<String, Map<String, Object>> definitions) {
        if (!project.matches("deops-(v3|extra)-[a-f0-9]{12}"))
            throw new IllegalArgumentException("无法确认独立的 Compose 项目。");
        for (var entry : services.entrySet()) {
            String service = String.valueOf(entry.getKey());
            if (!service.matches("[a-z0-9_-]+") || !(entry.getValue() instanceof Map<?, ?> definition)
                    || !(definition.get("networks") instanceof Map<?, ?> networks) || networks.size() != 1)
                throw new IllegalArgumentException("离线包的网络配置不支持在同机创建独立部署。");
            String alias = text(definition, "container_name", service);
            if (!alias.matches("[a-zA-Z0-9_.-]+")) throw new IllegalArgumentException("容器网络别名无效。");
            definitions.put(service, Map.of("container_name", project + "-" + service,
                    "networks", Map.of(String.valueOf(networks.keySet().iterator().next()), Map.of("aliases", List.of(alias)))));
        }
    }

    private static String dotenvValue(String value) {
        return value.replace("'", "\\'");
    }

    private static String renderVendorTemplate(Path template, Map<String, String> env) throws Exception {
        // Substitute the vendor's bare APISIX key in the same pass. Never re-expand a supplied password.
        var variable = java.util.regex.Pattern.compile("\\$\\{(DE_[A-Z0-9_]+)\\}|\\bDE_APISIX_KEY\\b")
                .matcher(Files.readString(template));
        return variable.replaceAll(match -> {
            String key = match.group(1) == null ? "DE_APISIX_KEY" : match.group(1);
            String value = env.get(key);
            if (value == null) throw new IllegalArgumentException("离线包缺少原厂参数 " + key);
            return java.util.regex.Matcher.quoteReplacement(value);
        });
    }

    private void uploadText(Map<String, Object> config, Map<String, String> c, String target,
            String file, String value) throws Exception {
        upload(config, c, value.getBytes(StandardCharsets.UTF_8), target + "/" + file);
    }

    private static String deploymentSecret() {
        byte[] value = new byte[32];
        new SecureRandom().nextBytes(value);
        return Base64.getEncoder().encodeToString(value);
    }

    // One atomic release file switches the application and its matching gateway together.
    // Never modify the vendor YAML, route data, credentials or published ports.
    private enum ReleaseLayout {
        APPLICATIONS, V2_PATCH, GATEWAY, GATEWAY_UPGRADE, V2_GATEWAY, V2_PATCH_GATEWAY;

        boolean v2Gateway() { return this == V2_GATEWAY || this == V2_PATCH_GATEWAY; }
        boolean v2Patch() { return this == V2_PATCH || this == V2_PATCH_GATEWAY; }
        ReleaseLayout switchV2Gateway(boolean upgrade) {
            if (upgrade) return v2Patch() ? V2_PATCH_GATEWAY : V2_GATEWAY;
            return v2Patch() ? V2_PATCH : APPLICATIONS;
        }
    }

    // Only this literal tag is emitted. Do not allow arbitrary YAML tags in an existing release file.
    private static final String PORT_RESET = "\"ports\": !reset []";
    private byte[] releaseBytes(Map<String, Object> release, ReleaseLayout layout) throws Exception {
        String encoded = json.writeValueAsString(release);
        if (layout.v2Gateway()) {
            String reset = encoded.replace("\"ports\":[]", PORT_RESET);
            if (reset.equals(encoded)) throw new IllegalStateException("未生成企业版端口覆盖配置。");
            encoded = reset;
        }
        return encoded.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private ReleaseLayout managedReleaseLayout(Map<String, Object> instance, Map<String, String> credentials,
            Map<String, Object> live) throws Exception {
        if (!(live.get("_composeFiles") instanceof List<?> files) || !files.contains(ComposeManager.RELEASE_OVERRIDE))
            return ReleaseLayout.APPLICATIONS;
        var release = releaseFile(instance, credentials);
        var refs = new HashMap<String, String>();
        if (live.get("services") instanceof Map<?, ?> services)
            services.forEach((name, value) -> {
                if (value instanceof Map<?, ?> service && service.get("image") instanceof String image)
                    refs.put(name.toString(), image);
            });
        boolean v2 = text(instance, "version", "").startsWith("v2.");
        for (String name : List.of("dataease", "task-actuator", v2 ? text(instance, "databaseService", "") : "apisix")) {
            if (refs.getOrDefault(name, "").isBlank())
                throw new IllegalArgumentException("无法核对" + (name.isBlank() ? "数据库" : " " + name)
                        + " 服务的镜像，请检查 Compose 配置。");
        }
        // A stock installation already carries its own settings. On a later
        // application-only update reproduce exactly the existing platform overlay.
        if (release.equals(releaseConfig(instance, refs, ReleaseLayout.APPLICATIONS)))
            return ReleaseLayout.APPLICATIONS;
        if (v2) {
            for (var layout : List.of(ReleaseLayout.V2_PATCH, ReleaseLayout.V2_GATEWAY, ReleaseLayout.V2_PATCH_GATEWAY))
                if (release.equals(releaseConfig(instance, refs, layout))) return layout;
        } else {
            if (release.equals(releaseConfig(instance, refs, ReleaseLayout.GATEWAY))) return ReleaseLayout.GATEWAY;
            if (release.equals(releaseConfig(instance, refs, ReleaseLayout.GATEWAY_UPGRADE))) return ReleaseLayout.GATEWAY_UPGRADE;
        }
        throw new IllegalArgumentException("版本覆盖文件含自定义配置。请核对应用和网关配置，平台不会覆盖。");
    }

    private Map<String, Object> vendorReleaseConfig(Map<String, Object> pkg, Map<String, Object> instance,
            ReleaseLayout layout) {
        var refs = new HashMap<String, String>();
        vendorImages(pkg, instance).forEach((name, image) -> refs.put(name, text(image, "reference", "")));
        return releaseConfig(instance, refs, layout);
    }

    private static Map<String, Object> releaseConfig(Map<String, Object> instance, Map<String, String> refs,
            ReleaseLayout layout) {
        var services = new LinkedHashMap<String, Object>();
        for (String name : List.of("dataease", "task-actuator")) {
            var definition = new LinkedHashMap<String, Object>();
            definition.put("image", refs.get(name));
            if (layout == ReleaseLayout.GATEWAY_UPGRADE) {
                definition.put("environment", V3_SYNC_ENV);
                if ("dataease".equals(name))
                    definition.put("volumes", List.of(path(text(instance, "path", "")) + REPORT_MOUNT));
            } else if (layout.v2Patch()) {
                definition.put("environment", Map.of("DE_SYNC_AUTH_ENABLED", "${DE_SYNC_AUTH_ENABLED:-false}",
                        "DE_SYNC_AUTH_SECRET", "${DE_SYNC_AUTH_SECRET:-}"));
                if ("dataease".equals(name)) {
                    String base = path(text(instance, "path", ""));
                    definition.put("volumes", List.of(base + "/data/report:/opt/dataease2.0/data/report",
                            base + "/data/report-artifacts:/opt/dataease2.0/data/report-artifacts"));
                }
            }
            if (layout.v2Gateway()) {
                var env = new LinkedHashMap<String, Object>();
                if (definition.get("environment") instanceof Map<?, ?> values)
                    values.forEach((k, v) -> env.put(k.toString(), v));
                env.put("TZ", "Asia/Shanghai");
                definition.put("environment", env);
                if (name.equals("dataease")) definition.put("ports", List.of());
            }
            services.put(name, definition);
        }
        if (layout.v2Patch()) {
            String db = text(instance, "databaseService", "");
            services.put(db, Map.of("image", refs.get(db)));
        }
        if (layout.v2Gateway()) services.put("api", Map.of("image", refs.get("api")));
        if (layout == ReleaseLayout.GATEWAY || layout == ReleaseLayout.GATEWAY_UPGRADE || layout.v2Gateway())
            services.put("apisix", Map.of("image", refs.get("apisix")));
        return Map.of("services", services);
    }

    private Map<?, ?> releaseFile(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        String release = quote(path(text(instance, "path", "")) + "/" + ComposeManager.RELEASE_OVERRIDE);
        String contents = host.capture(instance, credentials, "test ! -L " + release + " && cat -- " + release);
        try {
            Map<?, ?> parsed = json.readerFor(Map.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .readValue(contents.replace(PORT_RESET, "\"ports\":[]"));
            if (parsed != null && parsed.get("services") instanceof Map<?, ?> services
                    && services.get("dataease") instanceof Map<?, ?> app
                    && app.containsKey("ports") == contents.contains(PORT_RESET)) return parsed;
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
            // A hand-edited override may contain credentials. Never echo its content.
        }
        throw new IllegalArgumentException("无法识别版本覆盖文件。请核对原部署，平台不会覆盖此文件。");
    }

    void restoreGatewayRelease(Map<String, Object> original, Map<String, Object> runtime,
            Map<String, String> credentials, Map<String, Object> before, Map<String, Object> after,
            Consumer<String> log) throws Exception {
        var currentRelease = releaseFile(runtime, credentials);
        var layout = ReleaseLayout.GATEWAY_UPGRADE;
        if (DataEaseOfflinePackage.v2GatewayRelease(after))
            layout = currentRelease.get("services") instanceof Map<?, ?> services && services.containsKey(runtime.get("databaseService"))
                    ? ReleaseLayout.V2_PATCH_GATEWAY : ReleaseLayout.V2_GATEWAY;
        if (!currentRelease.equals(vendorReleaseConfig(after, runtime, layout)))
            throw new IllegalStateException("升级后的版本配置已被修改，不能自动覆盖。");
        compose.verifyStopped(runtime, credentials);
        boolean stock = original.get("composeFiles") instanceof List<?> files && !files.contains(ComposeManager.RELEASE_OVERRIDE);
        var originals = vendorImages(before, runtime);
        var local = inspectImages(runtime, credentials, originals.values());
        boolean ready = originals.values().stream().allMatch(image -> imageMatches(local, image, text(before, "arch", "")));
        // Docker may have pruned the old images. Import and check them before
        // removing the new override or touching the database.
        if (!stock || !ready) {
            if (!ready) log.accept("旧版镜像缺失或不匹配，正在使用回退包核对并补齐镜像。");
            install(before, runtime, credentials, true, log, ExecutionService.InstallProgress.NONE);
        }
        if (stock) {
            String release = quote(path(text(runtime, "path", "")) + "/" + ComposeManager.RELEASE_OVERRIDE);
            host.run(runtime, credentials, "test ! -L " + release + " && rm -- " + release, line -> {});
        }
        log.accept("已恢复升级前的应用、同步执行器和 APISIX " + DataEaseOfflinePackage.gatewayVersion(before) + " 配置。");
    }

    private void verifyGatewayDriver(Map<String, Object> pkg, Map<String, Object> instance,
            Map<String, String> credentials) throws Exception {
        if (!(pkg.get("files") instanceof Map<?, ?> files))
            throw new IllegalArgumentException("离线包缺少 JDBC 驱动校验记录。");
        String driver = files.keySet().stream().map(String::valueOf)
                .filter(name -> name.matches("(?:dataease/)?drivers/mariadb-java-client-[0-9.]+[.]jar"))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("离线包缺少 MariaDB JDBC 驱动。"));
        String dir = path(text(instance, "path", "")) + "/data/driver";
        String file = dir + "/" + Path.of(driver).getFileName();
        String found = host.capture(instance, credentials, "if test -f " + quote(file) + " && test ! -L " + quote(file)
                + " && test ! -L " + quote(dir) + "; then find " + quote(dir)
                + " -maxdepth 1 -name 'mariadb-java-client-*.jar' -print; fi").trim();
        if (!file.equals(found)) throw new IllegalArgumentException("实例的 MariaDB JDBC 驱动缺失、重复或与当前离线包不符。");
        verifyCopy(instance, credentials, MediaService.packageFileDigest(pkg, driver), file);
    }

    // The old application containers may have been removed or still be from the upgrade.
    // Validate the images Compose would start, without relying on those containers.
    void verifyV2RollbackImages(Map<String, Object> pkg, Map<String, Object> instance,
            Map<String, String> credentials, boolean restoredConfig) throws Exception {
        var images = vendorImages(pkg, instance);
        Map<?, ?> services = null;
        if (restoredConfig) {
            var config = compose.config(instance, credentials);
            if (!Boolean.TRUE.equals(config.get("_vendorEnterprise"))
                    || !Objects.equals(config.get("name"), instance.get("composeProject"))
                    || !(config.get("services") instanceof Map<?, ?> definitions)
                    || !images.keySet().equals(definitions.keySet()))
                throw new IllegalStateException("原 V2 的 Compose 项目或服务已变化，已停止回退。");
            services = definitions;
        } else {
            // prepareV2RollbackMysql separately supports reloading a missing MySQL archive.
            images.remove(instance.get("databaseService"));
        }
        var local = inspectImages(instance, credentials, images.values());
        for (var entry : images.entrySet()) {
            String service = entry.getKey();
            var image = entry.getValue();
            if (services != null && (!(services.get(service) instanceof Map<?, ?> definition)
                    || !Objects.equals(definition.get("image"), image.get("reference"))))
                throw new IllegalStateException("原 V2 的 " + service + " 镜像配置与离线包不符，请核对 Compose 后继续回退。");
            if (!imageMatches(local, image, text(instance, "arch", "")))
                throw new IllegalStateException("原 V2 的 " + service + " 镜像缺失或与离线包不符。请从升级前离线包恢复该镜像后继续回退。");
        }
    }

    void verifyRunningRelease(Map<String, Object> pkg, Map<String, Object> instance,
            Map<String, String> credentials, Consumer<String> log) throws Exception {
        var images = vendorImages(pkg, instance);
        boolean v2 = text(pkg, "version", "").startsWith("v2.");
        for (String service : images.keySet()) {
            String id = compose.containerId(instance, credentials, service);
            if (id.isBlank()) throw new IllegalStateException("未找到 " + service + " 容器。");
            var details = compose.container(instance, credentials, id);
            if (!(details.get("State") instanceof Map<?, ?> state) || !Boolean.TRUE.equals(state.get("Running"))
                    || !imageIdentityMatches(images.get(service), details.get("Image")))
                throw new IllegalStateException(service + " 未运行或实际镜像与离线包不符。");
            if (service.equals(instance.get("applicationService")) && DataEaseOfflinePackage.v2GatewayRelease(pkg)
                    && details.get("NetworkSettings") instanceof Map<?, ?> network
                    && network.get("Ports") instanceof Map<?, ?> ports && ports.get("8100/tcp") != null)
                throw new IllegalStateException("应用端口 8100 仍在直接映射，请核对 Compose 版本和端口覆盖配置。");
        }
        if (!v2) verifyGatewayDriver(pkg, instance, credentials);
        log.accept("已核对应用、MySQL、APISIX、etcd、截图服务和同步执行器的运行镜像。");
    }

    private void copyDrivers(
            Map<String, Object> i,
            Map<String, String> c,
            Map<String, Object> pkg,
            Path content,
            String target,
            String generation)
            throws Exception {
        List<Path> drivers = new ArrayList<>();
        for (String dir : List.of("drivers", "dataease/drivers"))
            if (Files.isDirectory(content.resolve(dir)))
                try (var files = Files.list(content.resolve(dir))) {
                    drivers.addAll(
                            files.filter(
                                            p ->
                                                    p.getFileName()
                                                            .toString()
                                                            .matches(
                                                                    "mariadb-java-client-[A-Za-z0-9._-]+\\.jar"))
                                    .toList());
                }
        if (!generation.equals("3.0")) return;
        if (drivers.size() != 1) throw new IllegalArgumentException("V3离线包必须包含唯一的MariaDB JDBC驱动");
        String name = drivers.get(0).getFileName().toString();
        String directory = quote(target + "/data/driver");
        host.run(i, c, "test ! -L " + quote(target + "/data") + " && test ! -L " + directory
                + " && mkdir -p -- " + directory, line -> {});
        Path source = drivers.get(0);
        if (VendorInstaller.ordinary(i)) {
            String file = quote(target + "/data/driver/" + name);
            if ("present".equals(host.capture(i, c, "if test -f " + file + "; then printf present; fi"))) {
                verifyCopy(i, c, MediaService.packageFileDigest(pkg, content.relativize(source).toString()),
                        target + "/data/driver/" + name);
                return;
            }
        }
        String stage = target + "/data/driver/.ops-driver-" + UUID.randomUUID();
        try {
            host.upload(i, c, source, stage);
            String relative = content.relativize(source).toString().replace('\\', '/');
            verifyCopy(i, c, MediaService.packageFileDigest(pkg, relative), stage);
            host.run(i, c, "mv -fT -- " + quote(stage) + " " + quote(target + "/data/driver/" + name)
                    + " && find " + directory + " -maxdepth 1 -type f -name 'mariadb-java-client-*.jar'"
                    + " ! -name " + quote(name) + " -delete", line -> {});
        } catch (Exception failure) {
            discardStagedFile(i, c, stage, failure);
            throw failure;
        }
    }

    private void discardStagedFile(Map<String, Object> instance, Map<String, String> credentials,
            String file, Exception failure) {
        if (HostCommands.uncertainCompletion(failure)) return;
        try {
            host.run(instance, credentials, "rm -f -- " + quote(file), line -> {});
        } catch (Exception cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    private void copyResources(
            Map<String, Object> i,
            Map<String, String> c,
            Path content,
            String target,
            String remote)
            throws Exception {
        Path resources = content.resolve("dataease/data");
        if (!Files.isDirectory(resources)) return;
        List<String> selected =
                List.of("static-resource", "geo", "map", "appearance", "exportData", "font", "i18n")
                        .stream()
                        .filter(name -> Files.isDirectory(resources.resolve(name)))
                        .toList();
        if (selected.isEmpty()) return;
        Path tar = Files.createTempFile("deops-offline-resources-", ".tar.gz");
        try {
            List<String> args =
                    new ArrayList<>(
                            List.of(
                                    "tar",
                                    "--no-xattrs",
                                    "--exclude=._*",
                                    "--exclude=__MACOSX",
                                    "-C",
                                    resources.toString(),
                                    "-czf",
                                    tar.toString()));
            args.addAll(selected);
            ProcessBuilder builder =
                    new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().put("COPYFILE_DISABLE", "1");
            Process process = builder.start();
            try {
                if (!process.waitFor(10, java.util.concurrent.TimeUnit.MINUTES)
                        || process.exitValue() != 0) throw new IllegalStateException("离线资源归档失败");
            } finally {
                process.destroyForcibly();
            }
            String staged = remote + "/resources.tar.gz";
            host.upload(i, c, tar, staged);
            verifyCopy(i, c, ArchiveSupport.sha256(tar), staged);
            host.run(
                    i,
                    c,
                    "COPYFILE_DISABLE=1 tar -C "
                            + quote(target + "/data")
                            + " -xzf "
                            + quote(staged),
                    line -> {});
        } finally {
            Files.deleteIfExists(tar);
        }
    }

    private void importImageArchive(Map<String, Object> config, Map<String, String> credentials, Map<String, Object> pkg,
            String archive, String remote, String position, Consumer<String> log, ExecutionService.InstallProgress progress)
            throws Exception {
        Path source = MediaService.safeChild(Path.of(text(pkg, "contentRoot", "")), archive);
        String digest = MediaService.packageFileDigest(pkg, archive);
        String staged = remote + "/" + UUID.randomUUID() + ".image";
        long size = Files.size(source);
        log.accept("开始传输 " + position + "（" + (size / 1048576) + " MiB）。");
        progress.detail("正在复制 " + position + "。");
        host.upload(config, credentials, source, staged, transferred -> progress.detail(
                "正在传输 " + position + "，已传 " + (transferred / 1048576)
                        + " / " + (size / 1048576) + " MiB。"));
        progress.detail("正在校验 " + position + " 的文件摘要。");
        verifyCopy(config, credentials, digest, staged);
        log.accept(position + " 摘要校验通过，正在导入 Docker。");
        progress.detail("正在将 " + position + " 导入目标 Docker。");
        host.run(config, credentials, "docker image load --input " + quote(staged), line -> {});
        host.run(config, credentials, "rm -- " + quote(staged), line -> {});
    }

    /** One remote command per phase. Docker errors must not be mistaken for missing images. */
    private Map<String, String> inspectImages(Map<String, Object> instance, Map<String, String> credentials,
            Collection<Map<String, Object>> images) throws Exception {
        var refs = images.stream().map(image -> text(image, "reference", "")).distinct().toList();
        if (refs.isEmpty() || refs.contains("")) throw new IllegalArgumentException("离线包缺少镜像名称。");
        String command = "for ref in " + String.join(" ", refs.stream().map(HostCommands::quote).toList()) + """
                 ; do
                    if info=$(docker image inspect --format '{{.Id}} {{.Architecture}} {{.Os}}' -- "$ref" 2>&1); then
                        printf '%s\\n' "$info"
                    else
                        case "$info" in
                            *"No such image:"*|*"No such object:"*) echo missing ;;
                            *) echo failed ;;
                        esac
                    fi
                done
                """;
        var lines = host.capture(instance, credentials, command).lines().toList();
        if (lines.size() != refs.size()) throw new IllegalStateException("Docker 返回的镜像清单不完整，请检查 Docker 服务。");
        Map<String, String> local = new HashMap<>();
        for (int n = 0; n < refs.size(); n++) {
            String info = lines.get(n);
            if ("missing".equals(info)) continue;
            if (!info.matches("sha256:[0-9a-f]{64} [^ ]+ [^ ]+"))
                throw new IllegalStateException("无法查询镜像 " + refs.get(n) + "，请检查 Docker 服务和账号权限。");
            local.put(refs.get(n), info);
        }
        return local;
    }

    private boolean imageMatches(Map<String, String> local, Map<String, Object> image, String arch) {
        String actual = local.get(image.get("reference"));
        if (actual == null) return false;
        String[] parts = actual.split(" ");
        return imageIdentityMatches(image, parts[0])
                && (arch.equals("ARM64") ? "arm64" : "amd64").equals(parts[1])
                && parts[2].equals("linux");
    }

    private boolean imageIdentityMatches(Map<String, Object> image, Object identity) {
        if (image == null || !(identity instanceof String id) || id.isBlank()) return false;
        return image.get("identities") instanceof List<?> list ? list.contains(identity)
                : Objects.equals(image.get("id"), identity);
    }

    private void verifyCopy(Map<String, Object> i, Map<String, String> c, String expected, String remote)
            throws Exception {
        String digest =
                host.capture(
                                i,
                                c,
                                "if command -v sha256sum >/dev/null 2>&1; then sha256sum "
                                        + quote(remote)
                                        + "; else shasum -a 256 "
                                        + quote(remote)
                                        + "; fi")
                        .split("\\s+")[0];
        if (!expected.equals(digest))
            throw new IllegalStateException("分发文件摘要不一致");
    }

    private void upload(Map<String, Object> i, Map<String, String> c, byte[] bytes, String remote)
            throws Exception {
        Path directory = Files.createTempDirectory("deops-config-");
        Path temp = directory.resolve("payload.private");
        try {
            OperationsFiles.writePrivate(temp, bytes);
            host.upload(i, c, temp, remote);
            host.run(i, c, "chmod 600 " + quote(remote), line -> {});
        } finally {
            Files.deleteIfExists(temp);
            Files.deleteIfExists(directory);
        }
    }

    private void applyV2Patch(Map<String, Object> i, Map<String, String> c,
            Map<String, Object> pkg, Map<String, Object> mysql,
            Consumer<String> log) throws Exception {
        var patch = new V2PatchUpgrade(host, compose, database);
        patch.stage(i, c, log);
        upload(i, c, json.writeValueAsBytes(vendorReleaseConfig(pkg, i, ReleaseLayout.V2_PATCH)),
                V2PatchUpgrade.recoveryPath(i) + "/release.next");
        patch.activate(i, c, log);
        var actual = compose.inspect(i, new LinkedHashMap<>(c));
        log.accept("正在启动新版内置 MySQL，并核对实际数据库版本和身份。");
        recreateV2Mysql(actual, c, requireV2MysqlImage(actual, c, mysql), log);
        i.putAll(actual);
    }

    record MysqlImage(String reference, String id) {}

    MysqlImage prepareV2RollbackMysql(Map<String, Object> pkg, Map<String, Object> i, Map<String, String> c,
            Consumer<String> log) throws Exception {
        if (!Objects.equals(pkg.get("arch"), i.get("arch")))
            throw new IllegalStateException("回退包与当前主机架构不一致，未切换原库。");
        var images = vendorImages(pkg, i);
        var mysql = images.get(i.get("databaseService"));
        String archive = text(mysql, "archive", "");
        // An archive may carry several service tags. Do not overwrite a conflicting local tag.
        var bundled = images.values().stream().filter(image -> archive.equals(image.get("archive"))).toList();
        var local = inspectImages(i, c, bundled);
        if (!local.containsKey(mysql.get("reference"))) {
            for (var image : bundled)
                if (local.containsKey(image.get("reference")) && !imageMatches(local, image, text(i, "arch", "")))
                    throw new IllegalStateException("原 MySQL 归档中的同名镜像与本机不一致，未覆盖镜像或切换原库。");
            log.accept("旧版 MySQL 镜像缺失，正在从已核验的原版离线包补齐。");
            String remote = "/tmp/deops-offline-" + UUID.randomUUID();
            host.run(i, c, "umask 077; mkdir " + quote(remote), line -> {});
            try {
                importImageArchive(i, c, pkg, archive, remote, "旧版 MySQL 镜像", log, ExecutionService.InstallProgress.NONE);
            } finally {
                host.run(i, c, "rm -rf -- " + quote(remote), line -> {});
            }
        }
        return requireV2MysqlImage(i, c, mysql);
    }

    private MysqlImage requireV2MysqlImage(Map<String, Object> i, Map<String, String> c, Map<String, Object> image)
            throws Exception {
        var local = inspectImages(i, c, List.of(image));
        if (!imageMatches(local, image, text(i, "arch", "")))
            throw new IllegalStateException("内置 MySQL 镜像 ID 或架构与离线包不一致，请核对同名镜像后重试。");
        String reference = text(image, "reference", "");
        return new MysqlImage(reference, local.get(reference).split(" ")[0]);
    }

    boolean upgradedMysql(Map<String, Object> after, Map<String, Object> i, ComposeManager.DatabaseContainer container,
            MysqlImage original) {
        if (original.id().equals(container.image()) && original.reference().equals(container.reference())) return false;
        var upgraded = vendorImages(after, i).get(i.get("databaseService"));
        if (Objects.equals(upgraded.get("reference"), container.reference()) && imageIdentityMatches(upgraded, container.image()))
            return true;
        throw new IllegalStateException("当前 MySQL 容器镜像与升级前后两个版本均不一致，未执行回退。");
    }

    void verifyV2MysqlImage(Map<String, Object> i, Map<String, String> c, MysqlImage image) throws Exception {
        if (!image.reference().equals(i.get("databaseImage")))
            throw new IllegalStateException("当前 Compose 中的 MySQL 镜像名称与离线包不一致。");
        requireV2MysqlImage(i, c, Map.of("reference", image.reference(), "id", image.id()));
    }

    void recreateV2Mysql(Map<String, Object> i, Map<String, String> c, MysqlImage image,
            Consumer<String> log) throws Exception {
        verifyV2MysqlImage(i, c, image);
        var current = compose.databaseContainer(i, c);
        V2PatchUpgrade.requireMysql(i, current);
        if (!current.running()) {
            // A mutable tag may change after inspection. Create without executing any image code,
            // verify the immutable image and mount, then start only that exact container ID.
            host.run(i, c, compose.command(i) + " up --no-start --pull never --no-build --no-deps --force-recreate "
                    + quote(text(i, "databaseService", "")), line -> {});
            current = compose.databaseContainer(i, c);
            requireMysqlContainer(i, current, image);
            if (!"created".equals(current.status()))
                throw new IllegalStateException("内置 MySQL 并非新建的停止容器，未执行启动。");
            host.run(i, c, "docker start " + quote(current.id()), line -> {});
        } else requireMysqlContainer(i, current, image);
        awaitDatabase(i, c, false, log);
        var running = compose.databaseContainer(i, c);
        requireMysqlContainer(i, running, image);
        if (!current.id().equals(running.id()) || !running.running())
            throw new IllegalStateException("内置 MySQL 容器已被替换或未正常运行。");
    }

    private static void requireMysqlContainer(Map<String, Object> i, ComposeManager.DatabaseContainer container,
            MysqlImage image) {
        V2PatchUpgrade.requireMysql(i, container);
        if (!image.id().equals(container.image()) || !image.reference().equals(container.reference()))
            throw new IllegalStateException("内置 MySQL 容器镜像与已核验的离线包不一致。");
    }

    private void awaitDatabase(Map<String, Object> i, Map<String, String> c, boolean bindDeployment, Consumer<String> log)
            throws Exception {
        long started = System.nanoTime();
        long until = started + Duration.ofMinutes(3).toNanos();
        long nextProbe = started + Duration.ofSeconds(10).toNanos();
        int attempts = 0;
        String waitingForUserSwitch = "";
        while (true) {
            attempts++;
            try (Connection connection = database.connect(i, c)) {
                if (bindDeployment) i.put("databaseIdentity", MySqlJdbc.databaseIdentity(connection));
                log.accept("内置 MySQL 连接成功，耗时 " + Duration.ofNanos(System.nanoTime() - started).toSeconds() + " 秒。");
                return;
            } catch (java.sql.SQLException unavailable) {
                var diagnostic = OperationDiagnostic.find(unavailable);
                if (diagnostic != null && "SSH 端口转发".equals(diagnostic.step()))
                    throw diagnostic.asFailure(unavailable);
                if (System.nanoTime() >= nextProbe) {
                    String blocked = mysqlStartup(i, c);
                    if (!blocked.isBlank() && blocked.equals(waitingForUserSwitch))
                        throw new IllegalStateException("内置 MySQL 容器的 gosu 持续卡在切换用户，数据库进程尚未启动。"
                                + "请在目标机检查内核日志是否有 AppArmor 拒绝 gosu 发送信号的记录。"
                                + "如有，请使用与系统兼容的 Docker 和 runc，保留 AppArmor 防护。");
                    waitingForUserSwitch = blocked;
                    log.accept("内置 MySQL 第 " + attempts + " 次连接尚未成功，已等待 "
                            + Duration.ofNanos(System.nanoTime() - started).toSeconds() + " 秒。"
                            + (blocked.isBlank() ? "正在重试连接。" : "容器仍在切换运行用户。"));
                    nextProbe = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                }
                if (System.nanoTime() >= until)
                    throw new IllegalStateException(ComposeManager.isVendorEnterprise(i)
                            ? "local".equals(i.get("connection")) ? "本机内置 MySQL 未就绪，请核对容器状态和容器网络。"
                            : "内置 MySQL 未就绪或 SSH 转发未连通，请核对容器状态与 SSH 转发权限。"
                            : "新MySQL未在限定时间内就绪，应用保持停止");
                Thread.sleep(1000);
            }
        }
    }

    private String mysqlStartup(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        String id = compose.containerId(instance, credentials, text(instance, "databaseService", ""));
        if (!id.matches("[0-9a-f]{64}")) return "";
        var details = compose.container(instance, credentials, id);
        if (!(details.get("State") instanceof Map<?, ?> state)) return "";
        if (Boolean.TRUE.equals(state.get("OOMKilled")))
            throw new IllegalStateException("内置 MySQL 容器因内存不足被终止。请检查目标机可用内存和容器内存限制。");
        if ("exited".equals(state.get("Status")) || "dead".equals(state.get("Status")))
            throw new IllegalStateException("内置 MySQL 容器已退出，退出码 " + state.get("ExitCode")
                    + "。请在目标机查看该容器的启动日志，核对数据目录权限和磁盘空间。");
        if (!Boolean.TRUE.equals(state.get("Running"))) return "";
        String process = host.capture(instance, credentials,
                "docker exec " + id + " cat /proc/1/comm 2>/dev/null || true");
        return "gosu".equals(process.strip()) ? id + "/" + state.get("StartedAt") : "";
    }

    static int port(Map<String, Object> i, String key, int fallback) {
        int value = Integer.parseInt(text(i, key, String.valueOf(fallback)));
        if (value < 1 || value > 65535) throw new IllegalArgumentException("端口须为1–65535");
        return value;
    }
}
