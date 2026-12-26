package com.dataease.migration.operations.exec;

import static com.dataease.migration.operations.exec.HostCommands.*;

import com.dataease.migration.model.DatabaseConnection;
import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.operations.media.DataEaseOfflinePackage;
import com.dataease.migration.service.CommandFailure;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.io.InputStream;
import java.sql.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.jar.*;

@Component
public class ComposeManager {
    public static final String ENTERPRISE_ADAPTER = "dataease-enterprise-compose-v1";
    public static final String VENDOR_ENTERPRISE_ADAPTER = "dataease-enterprise-vendor-compose-v1";
    static final String ETCD_DATA = "data/etcd_data";
    static final String INSTANCE_OVERRIDE = ".ops-compose-instance.yml";
    static final String RELEASE_OVERRIDE = ".ops-compose-release.yml";
    static final String MANAGED_EDITION = "com.dataease.operations.edition";
    private static final String INSTALL_DIRECTORY_CHECK = "核对填写的安装目录及连接账号的目录访问权限";
    private static final String COMPOSE_FILE_CHECK = "在安装目录查找并读取 Compose 主文件";
    private static final String COMPOSE_CONFIG_CHECK = "用 Compose 解析部署配置，要求支持 config --format json";
    private static final List<String> ENTERPRISE_SUPPORT = List.of("etcd", "api", "task-actuator", "apisix");
    static final List<String> COMPOSE_FILES = List.of("docker-compose.yml", "docker-compose.yaml", "compose.yml", "compose.yaml");
    private final HostCommands host;
    private final ObjectMapper json;

    private int startupTimeout = 240;

    @org.springframework.beans.factory.annotation.Value("${operations.startup-timeout-seconds:240}")
    void configureStartupTimeout(int seconds) {
        if (seconds < 30 || seconds > 3600)
            throw new IllegalArgumentException("OPERATIONS_STARTUP_TIMEOUT_SECONDS 应为 30 至 3600 秒。");
        startupTimeout = seconds;
    }

    public ComposeManager(HostCommands host, ObjectMapper json) {
        this.host = host;
        this.json = json;
    }

    public Map<String, Object> config(Map<String, Object> i, Map<String, String> c)
            throws Exception {
        return config(i, c, installationDirectory(i, c));
    }

    private Map<String, Object> config(Map<String, Object> i, Map<String, String> c, String path)
            throws Exception {
        String file = text(i, "composeFile", "");
        if (file.isBlank())
            file =
                    OperationDiagnostic.at("查找 Compose 文件", COMPOSE_FILE_CHECK, () -> host.capture(
                            i,
                            c,
                            "cd "
                                    + quote(path)
                                    + " && for f in " + String.join(" ", COMPOSE_FILES)
                                    + "; do if [ -f \"$f\" ]; then printf"
                                    + " '%s' \"$f\"; exit 0; fi; done"));
        if (file.isBlank()) throw missingCompose();
        if (!COMPOSE_FILES.contains(file)) throw new IllegalArgumentException("无法识别 Compose 配置文件");
        String main = quote(path + "/" + file);
        String availability = host.capture(i, c, "if [ ! -f " + main + " ]; then printf missing;"
                + " elif [ ! -r " + main + " ]; then printf unreadable; fi");
        if ("missing".equals(availability)) throw missingCompose();
        if ("unreadable".equals(availability))
            throw new InstallationFilesUnavailable("读取 Compose 文件", COMPOSE_FILE_CHECK,
                    "当前连接账号无法读取 Compose 主文件。", "请用同一账号核对该文件的读取权限。");
        List<String> files = new ArrayList<>(List.of(file));
        Map<String, String> environment = new LinkedHashMap<>();
        String dotenv = OperationDiagnostic.at("读取 Compose 环境变量", "读取安装目录中的 .env 文件", () ->
                host.capture(
                        i,
                        c,
                        "if [ -f "
                                + quote(path + "/.env")
                                + " ]; then cat "
                                + quote(path + "/.env")
                                + "; fi"));
        for (String line : dotenv.lines().toList()) {
            int equal = line.indexOf('=');
            if (equal > 0 && !line.stripLeading().startsWith("#"))
                environment.put(
                        line.substring(0, equal).trim(), unquote(line.substring(equal + 1).trim()));
        }
        if (!"true".equalsIgnoreCase(environment.get("DE_EXTERNAL_DB"))
                && !"true".equalsIgnoreCase(environment.get("DE_EXTERNAL_MYSQL"))
                && exists(i, c, path + "/docker-compose-mysql.yml"))
            files.add("docker-compose-mysql.yml");
        if (!"community".equalsIgnoreCase(environment.get("DE_INSTALL_MODE")))
            for (String[] option :
                    List.of(
                            new String[] {"apisix", "DE_EXTERNAL_APISIX"},
                            new String[] {"task", "DE_EXTERNAL_SYNC_TASK"},
                            new String[] {"playwright", "DE_EXTERNAL_PLAYWRIGHT"})) {
                String extra = "docker-compose-" + option[0] + ".yml";
                if (!"true".equalsIgnoreCase(environment.get(option[1]))
                        && exists(i, c, path + "/" + extra)) files.add(extra);
            }
        if ("true".equals(environment.get("DE_OPS_SAME_HOST_TARGET"))
                || "true".equals(environment.get("DE_OPS_DIRECT_ETCD"))) {
            if (!exists(i, c, path + "/" + INSTANCE_OVERRIDE))
                throw new IllegalArgumentException("缺少实例的 Compose 覆盖配置，请恢复安装目录下的 " + INSTANCE_OVERRIDE + "。");
            files.add(INSTANCE_OVERRIDE);
        }
        boolean vendorCommunity = "true".equals(environment.get("DE_OPS_VENDOR_COMMUNITY"))
                && "community".equals(environment.get("DE_INSTALL_MODE"));
        if (exists(i, c, path + "/" + RELEASE_OVERRIDE) && (vendorCommunity
                || "true".equals(environment.get("DE_OPS_VENDOR_COMPOSE"))
                || exists(i, c, path + "/.ops-runtime/native-project")))
            files.add(RELEASE_OVERRIDE);
        String flags = String.join(" ", files.stream().map(name -> "-f " + quote(name)).toList());
        String output = OperationDiagnostic.at("解析 Docker Compose 配置", COMPOSE_CONFIG_CHECK, () ->
                host.capture(
                        i,
                        c,
                        "cd "
                                + quote(path)
                                + " && " + COMPOSE + " "
                                + flags
                                + " config --format json"));
        Map<String, Object> config;
        try {
            config =
                    json.convertValue(
                            runtimeConfig(
                                    json.readValue(
                                            output, new TypeReference<Map<String, Object>>() {})),
                            new TypeReference<>() {});
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw OperationDiagnostic.failure("解析 Docker Compose 配置", COMPOSE_CONFIG_CHECK,
                    "Compose 返回的内容不是有效的 JSON 配置。", "请核对 Compose 版本，以及其输出中是否混入了其他信息。");
        }
        config.put("_composeFile", file);
        if (vendorCommunity) config.put("_vendorCommunity", true);
        config.put("_composeFiles", files);
        if (("true".equals(environment.get("DE_OPS_VENDOR_COMPOSE"))
                || DataEaseOfflinePackage.ADAPTER.equals(i.get("deploymentAdapter")))
                && ("true".equalsIgnoreCase(environment.get("DE_EXTERNAL_DB"))
                || "true".equalsIgnoreCase(environment.get("DE_EXTERNAL_MYSQL"))))
            config.put("_managedExternalMysql", true);
        // Native offline installations do not have the operations center's DE_OPS_* markers.
        // Classify the merged project here so subsequent connection and service checks agree.
        if ("true".equals(environment.get("DE_OPS_VENDOR_COMPOSE"))) {
            config.put("_vendorEnterprise", true);
        } else if (nativeEnterprise(environment, files, config)) {
            config.put("_vendorEnterprise", true);
            config.put("_nativeInstallation", true);
        }
        return config;
    }

    private static boolean nativeEnterprise(Map<String, String> env, List<String> files, Map<String, Object> config) {
        if (!(config.get("services") instanceof Map<?, ?> services) || !(services.get("dataease") instanceof Map<?, ?> app))
            return false;
        if (app.get("labels") instanceof Map<?, ?> labels && "enterprise".equals(labels.get(MANAGED_EDITION)))
            return false;
        boolean declared = "enterprise".equalsIgnoreCase(env.get("DE_INSTALL_MODE"));
        if (!declared && !files.containsAll(List.of("docker-compose-apisix.yml", "docker-compose-playwright.yml",
                "docker-compose-task.yml", "docker-compose-mysql.yml"))) return false;
        var roles = new LinkedHashMap<>(DataEaseOfflinePackage.ENTERPRISE_SERVICES);
        roles.put("dataease", "dataease");
        for (var role : roles.entrySet()) {
            if (!(services.get(role.getKey()) instanceof Map<?, ?> service)
                    || !role.getValue().equals(imageRepository(service))) {
                if (!declared) return false;
                throw OperationDiagnostic.failure("识别企业版服务", "核对合并后的 Compose 服务和镜像",
                        "企业版配置中未找到匹配的 " + role.getKey() + " 服务或镜像。",
                        "请核对企业版配套 Compose 文件和外部服务设置。自动管理支持单机内置服务。");
            }
        }
        long mysql = services.values().stream().filter(value -> value instanceof Map<?, ?> service
                && "mysql".equals(imageRepository(service))).count();
        if (mysql != 1)
            throw OperationDiagnostic.failure("识别企业版服务", "核对单机服务组成和内置 MySQL",
                    "企业版需要 5 个应用及配套服务和 1 个内置 MySQL，当前识别到 " + services.size()
                            + " 个服务，其中 MySQL 有 " + mysql + " 个。",
                    "请核对 docker-compose-mysql.yml 和 .env 中的外部数据库设置。");
        return true;
    }

    private static String imageRepository(Map<?, ?> service) {
        String image = text(service, "image", "");
        return image.substring(image.lastIndexOf('/') + 1).split("[:@]", 2)[0].toLowerCase(Locale.ROOT);
    }

    private boolean exists(Map<String, Object> i, Map<String, String> c, String file)
            throws Exception {
        return "yes"
                .equals(host.capture(i, c, "if [ -f " + quote(file) + " ]; then printf yes; fi"));
    }

    public static final class InstallationFilesUnavailable extends IllegalStateException {
        private final OperationDiagnostic diagnostic;

        InstallationFilesUnavailable(String step, String check, String reason, String advice) {
            super(reason + " " + advice);
            diagnostic = new OperationDiagnostic(step, reason, advice, "", true, check);
        }

        public OperationDiagnostic diagnostic() { return diagnostic; }
    }

    private static InstallationFilesUnavailable missingCompose() {
        return new InstallationFilesUnavailable("查找 Compose 文件", COMPOSE_FILE_CHECK, "安装目录缺少 Compose 文件。",
                "请确认目录内包含 docker-compose.yml、docker-compose.yaml、compose.yml 或 compose.yaml。");
    }

    private String installationDirectory(Map<String, Object> i, Map<String, String> c) throws Exception {
        String directory = quote(path(text(i, "path", "")));
        if (HostCommands.managedLocal(i)) host.capture(i, c, HostCommands.localFiles(i, "deployment"));
        String actual = OperationDiagnostic.at("读取安装目录", INSTALL_DIRECTORY_CHECK, () ->
                host.capture(i, c, "if [ ! -e " + directory + " ]; then printf missing;"
                        + " elif [ ! -d " + directory + " ]; then printf not-directory;"
                        + " elif [ ! -r " + directory + " ] || [ ! -x " + directory
                        + " ]; then printf unreadable; else cd " + directory + " && pwd -P; fi"));
        return switch (actual) {
            case "missing" -> throw new InstallationFilesUnavailable("读取安装目录", INSTALL_DIRECTORY_CHECK,
                    "当前连接账号找不到填写的安装目录。", "请核对目录是否存在、上级目录是否可访问。目录丢失时可用整体备份恢复。");
            case "not-directory" -> throw new InstallationFilesUnavailable("读取安装目录", INSTALL_DIRECTORY_CHECK,
                    "填写的位置存在，但不是目录。", "请填写 DataEase 安装目录。");
            case "unreadable" -> throw new InstallationFilesUnavailable("读取安装目录", INSTALL_DIRECTORY_CHECK,
                    "当前连接账号无法读取或进入安装目录。", "请用同一账号核对目录的读取和访问权限。");
            default -> path(actual);
        };
    }

    public Map<String, Object> inspect(Map<String, Object> draft, Map<String, String> secrets)
            throws Exception {
        return OperationDiagnostic.at("识别 DataEase 部署", () -> inspectDeployment(draft, secrets).instance());
    }

    private static Object parseApplicationYaml(String content, String check) {
        try {
            return new Yaml().load(content);
        } catch (YAMLException invalid) {
            String reason = "应用配置存在 YAML 语法错误。";
            if (invalid instanceof MarkedYAMLException marked && marked.getProblemMark() != null)
                reason = "应用配置第 " + (marked.getProblemMark().getLine() + 1) + " 行附近有 YAML 语法错误。";
            throw OperationDiagnostic.failure("解析 DataEase 应用配置", check, reason,
                    "请核对配置文件的缩进、键值和引号后重试。");
        }
    }

    record DeploymentInspection(Map<String, Object> instance, Map<String, Object> composeConfig,
                                String applicationContainer) {}

    @SuppressWarnings("unchecked")
    DeploymentInspection inspectDeployment(Map<String, Object> draft, Map<String, String> secrets)
            throws Exception {
        Map<String, Object> i = new LinkedHashMap<>(draft);
        i.entrySet()
                .removeIf(
                        e ->
                                e.getValue() == null
                                        || e.getValue() instanceof String value && value.isBlank());
        secrets.entrySet().removeIf(e -> e.getValue() == null || e.getValue().isBlank());
        i.put("readOnlyReason", "");
        i.keySet().removeAll(Set.of("mysqlContainerIp", "databaseRouteVerified", "privateMysql", "entryRequired"));
        i.put("path", path(text(i, "path", "").strip()));
        host.requireLocalAgent(i);
        String path = installationDirectory(i, secrets);
        i.put("path", path);
        i.put("hostIdentity", OperationDiagnostic.at("读取 Docker 状态", "通过 docker info 读取 Docker 守护进程的服务端标识", () ->
                host.capture(i, secrets, "identity=$(docker info --format '{{.ID}}') || exit $?;"
                        + " if [ -z \"$identity\" ] || [ \"$identity\" = '<no value>' ]; then"
                        + " printf '%s\\n' '未返回 Docker 服务端标识' >&2; exit 1; fi; printf '%s' \"$identity\"")));
        if (!"local".equals(i.get("connection"))) {
            i.put("sshUser", secrets.getOrDefault("sshUser", text(i, "sshUser", "root")));
            i.put("sshPort", secrets.getOrDefault("sshPort", text(i, "sshPort", "22")));
            i.put(
                    "sshAuth",
                    secrets.getOrDefault(
                            "sshAuth",
                            text(
                                    i,
                                    "sshAuth",
                                    secrets.getOrDefault("privateKey", "").isBlank()
                                            ? "password"
                                            : "key")));
        } else {
            i.keySet().removeAll(List.of("sshAuth", "sshUser", "sshPort", "hostFingerprint"));
        }
        Map<String, Object> cfg = config(i, secrets, path);
        Map<String, Object> services = (Map<String, Object>) cfg.get("services");
        if (services == null || services.isEmpty())
            throw new IllegalArgumentException("Compose 没有可识别服务");
        String app = null, db = null;
        for (var entry : services.entrySet()) {
            Map<String, Object> service = (Map<String, Object>) entry.getValue();
            String repository = imageRepository(service);
            if (Set.of("mysql", "greatsql", "mariadb").contains(repository)) {
                if (db != null) throw new IllegalArgumentException("识别到多个数据库服务，首版需明确单个MySQL服务边界");
                db = entry.getKey();
            } else if (entry.getKey().equals("dataease")
                    || repository.equals("dataease")
                    || repository.startsWith("dataease-") && !repository.equals("dataease-sync-task")) {
                if (app != null) throw new IllegalArgumentException("识别到多个 DataEase 应用，首版仅支持单应用节点");
                app = entry.getKey();
            }
        }
        if (app == null) throw OperationDiagnostic.failure("识别 DataEase 应用", "从 Compose 服务列表核对 DataEase 应用和镜像",
                "Compose 配置中未找到 DataEase 应用服务。", "请核对安装目录以及该部署使用的 Compose 主文件。");
        Map<String, Object> appCfg = (Map<String, Object>) services.get(app);
        boolean vendorEnterprise = Boolean.TRUE.equals(cfg.get("_vendorEnterprise"));
        boolean external = Boolean.TRUE.equals(cfg.remove("_managedExternalMysql"));
        if (vendorEnterprise && !(external && db == null ? externalTopology(services) : enterpriseTopology(services, db)))
            throw new IllegalArgumentException("原厂企业版 Compose 服务组成已变化。");
        boolean enterprise = vendorEnterprise || managedEnterprise(services, appCfg);
        i.put("nativeInstallation", Boolean.TRUE.equals(cfg.get("_nativeInstallation")));
        if (vendorEnterprise) i.put("deploymentAdapter", VENDOR_ENTERPRISE_ADAPTER);
        else if (enterprise) i.put("deploymentAdapter", ENTERPRISE_ADAPTER);
        else if (isManagedEnterprise(i)) i.remove("deploymentAdapter");
        String image = text(appCfg, "image", "");
        String reference = image.split("@", 2)[0];
        String tag = reference.substring(reference.lastIndexOf(':') + 1);
        boolean pinned = tag.matches("v?[23][.][0-9]+[.][0-9]+") || tag.equals("dev-v2") || tag.equals("dev-v3");
        i.put("version", !pinned ? "未识别" : tag.startsWith("v") || tag.startsWith("dev") ? tag : "v" + tag);
        i.put("applicationService", app);
        i.put("databaseService", db == null ? "" : db);
        i.remove("databaseImage");
        if (db != null)
            i.put("databaseImage", text((Map<?, ?>) services.get(db), "image", ""));
        i.put("composeFile", cfg.get("_composeFile"));
        i.put("composeFiles", cfg.get("_composeFiles"));
        i.put("composeProject", cfg.getOrDefault("name", Path.of(path).getFileName().toString()));
        i.put("serviceCount", services.size());
        var auxiliary = auxiliaryServices(services, app, db, enterprise);
        i.put("auxiliaryServices", auxiliary);
        i.put("managedServiceCount", services.size() - auxiliary.size());
        if (!auxiliary.isEmpty() && !independentServices(services, auxiliary)) {
            i.put("readOnlyReason", "额外服务与受管服务有依赖或共享挂载，请先核对 Compose。");
        }
        i.put("detectedServices", services.keySet().stream().filter(name -> name.matches("[a-zA-Z0-9_.-]{1,80}"))
                .sorted().limit(24).toList());
        i.put("image", image);
        // An SSH adoption can skip empty-host registration. Read an existing
        // identifier during discovery without creating a marker on the host.
        String architecture;
        if (text(i, "machineIdentity", "").isBlank() && "ssh".equals(i.get("connection"))) {
            String[] system = host.capture(i, secrets, HostCommands.LINUX_IDENTITY
                    + "uname -m && (machine_identity read || printf -- '-')").split("\\R");
            architecture = system[0];
            if (system.length == 2 && system[1].matches("[a-f0-9]{64}"))
                i.put("machineIdentity", system[1]);
        } else {
            architecture = host.capture(i, secrets, "uname -m");
        }
        i.put(
                "arch",
                architecture.matches("(?i)(aarch64|arm64)")
                        ? "ARM64"
                        : architecture.matches("(?i)(x86_64|amd64)") ? "x86_64" : "unknown");
        String id = containerId(i, secrets, app);
        boolean running = false;
        String imageId = "";
        if (!id.isBlank()) {
            Map<String, Object> details = container(i, secrets, id);
            if ((!pinned || Boolean.TRUE.equals(i.get("nativeInstallation"))) &&
                    (!(details.get("Config") instanceof Map<?, ?> config)
                            || !(config.get("Labels") instanceof Map<?, ?> labels)
                            || !path.equals(labels.get("com.docker.compose.project.working_dir"))
                            || !i.get("composeProject").equals(labels.get("com.docker.compose.project"))
                            || !app.equals(labels.get("com.docker.compose.service"))))
                throw OperationDiagnostic.failure("核对应用容器", "比较安装目录、Compose 项目与容器标签",
                        "找到的 DataEase 容器与所选目录或 Compose 项目不一致。",
                        "请选择启动当前容器时使用的安装目录，检查是否存在同名 Compose 项目。");
            if (!pinned && text(details, "Image", "").matches("sha256:[a-f0-9]{64}")) {
                imageId = text(details, "Image", "");
                String version = host.capture(i, secrets, "docker image inspect --format "
                        + quote("{{index .Config.Labels \"org.opencontainers.image.version\"}}") + " "
                        + quote(text(details, "Image", "")) + " 2>/dev/null || true").trim();
                if (version.matches("v?[23][.][0-9]+[.][0-9]+"))
                    i.put("version", version.startsWith("v") ? version : "v" + version);
            }
            running =
                    Boolean.TRUE.equals(
                            ((Map<String, Object>) details.get("State")).get("Running"));
        }
        i.put("status", running ? "运行中" : "已停止");
        // The registered port is a preference, not proof that Compose still publishes it.
        // Keep non-standard application mappings separate from the 8100
        // mappings eligible for a same-host port takeover.
        i.remove("applicationTargetPort");
        if (!enterprise)
            i.put("businessPorts", businessPorts(appCfg, "8100"));
        if (enterprise) {
            var entries = businessPorts(services.get("apisix"), "9080");
            String choice = text(i, "port", "");
            boolean proxy = entries.isEmpty() && Boolean.TRUE.equals(i.get("businessProxy"))
                    && choice.matches("[1-9][0-9]{0,4}") && Integer.parseInt(choice) <= 65535;
            i.put("businessProxy", proxy);
            i.put("businessPorts", entries);
            if (entries.size() == 1) i.put("port", entries.get(0));
            else if (!entries.contains(choice) && !proxy) {
                if (!Boolean.TRUE.equals(i.get("_adoption"))) throw new IllegalArgumentException(
                        "无法确定 APISIX 业务入口，请在连接设置中选择映射或填写本机代理端口。");
                i.put("entryRequired", true);
                i.remove("port");
            }
        } else if (appCfg.get("ports") instanceof List<?> ports && !ports.isEmpty()) {
            var mapping = publishedBusinessPort(ports, "8100", false);
            i.put("port", mapping.get("published").toString());
            String internal = text(mapping, "target", "");
            if (internal.matches("[1-9][0-9]{0,4}") && Integer.parseInt(internal) <= 65535)
                i.put("applicationTargetPort", internal);
        } else if (!i.containsKey("port")) {
            throw OperationDiagnostic.failure("识别 DataEase 业务端口", "读取应用的 Compose 端口映射",
                    "应用没有发布业务端口，也未识别到企业版 APISIX 网关。",
                    "社区版请核对应用的 ports 配置。企业版请核对 .env 和 docker-compose-apisix.yml。");
        }
        if ("未识别".equals(i.get("version")) && !imageId.isEmpty()) {
            String cached = text(draft, "version", "");
            if (imageId.equals(draft.get("reportedVersionImage")) && cached.matches("v[23][.][0-9]+[.][0-9]+")) {
                i.put("version", cached);
            } else if (running && !Boolean.TRUE.equals(i.get("entryRequired")) && !Boolean.TRUE.equals(i.get("businessProxy"))) {
                try {
                    var response = host.publishedVersion(i, secrets, businessAddress(i, secrets), Integer.parseInt(text(i, "port", "")));
                    String version = reportedVersion(response);
                    if (!version.isBlank() && imageId.equals(host.capture(i, secrets,
                            "docker image inspect --format '{{.Id}}' -- " + quote(image)).strip())) {
                        i.put("version", version);
                        i.put("reportedVersionImage", imageId);
                    }
                } catch (Exception unavailable) {
                    // Version APIs may require authentication. Do not infer a release from a mutable tag.
                    if (unavailable instanceof InterruptedException) throw unavailable;
                }
            }
        }
        if ("未识别".equals(i.get("version")))
            i.put("readOnlyReason", "无法从镜像和应用核实版本。请确认镜像标签或应用版本后重新验证连接。");
        Map<String, String> env = new LinkedHashMap<>();
        if (appCfg.get("environment") instanceof Map<?, ?> e)
            e.forEach(
                    (k, v) -> {
                        if (v != null) env.put(String.valueOf(k), String.valueOf(v));
                    });
        Map<String, String> settings = new LinkedHashMap<>();
        for (String relative :
                List.of(
                        "conf/application.yml",
                        "config/application.yml",
                        "conf/application.yaml",
                        "config/application.yaml",
                        "dataease.env",
                        ".env",
                        "install.conf")) {
            String check = "读取部署配置中的 " + Path.of(relative).getFileName();
            String file = quote(path + "/" + relative);
            String content = OperationDiagnostic.at("读取 DataEase 部署配置", check,
                    () -> host.capture(i, secrets, "if [ -f " + file + " ]; then cat " + file + "; fi"));
            if (content.isBlank()) continue;
            if (relative.endsWith(".yml") || relative.endsWith(".yaml")) {
                if (parseApplicationYaml(content, check) instanceof Map<?, ?> values) flatten(values, "", settings);
            } else {
                for (String line : content.split("\\r?\\n")) {
                    int equal = line.indexOf('=');
                    if (equal > 0 && !line.stripLeading().startsWith("#"))
                        settings.put(line.substring(0, equal).trim(), unquote(line.substring(equal + 1).trim()));
                }
            }
        }
        Map<String, String> profileVariables = new LinkedHashMap<>(settings);
        profileVariables.putAll(env);
        Set<String> databaseProfiles = new LinkedHashSet<>();
        for (String key :
                List.of(
                        "DE_SPRING_PROFILE",
                        "SPRING_PROFILES_ACTIVE",
                        "SPRING_PROFILES_INCLUDE",
                        "spring.profiles.active",
                        "spring.profiles.include")) {
            String selected = resolve(profileVariables.get(key), profileVariables);
            if (selected != null)
                for (String profile : selected.split(","))
                    if (Set.of("mysql", "pg", "oracle", "dm", "kingbase", "sqlserver", "greatsql")
                            .contains(profile.trim())) databaseProfiles.add(profile.trim());
        }
        if (databaseProfiles.size() > 1)
            throw new IllegalArgumentException("存在多个元数据库profile，请先明确部署配置");
        for (String profile : databaseProfiles) {
            String check = "读取元数据库 profile 对应的应用 YAML 配置";
            String content = OperationDiagnostic.at("读取元数据库配置", check, () -> host.capture(
                            i,
                            secrets,
                            "for f in "
                                    + String.join(
                                            " ",
                                            List.of("conf", "config").stream()
                                                    .flatMap(
                                                            directory ->
                                                                    List.of("yml", "yaml").stream()
                                                                            .map(
                                                                                    extension ->
                                                                                            quote(
                                                                                                    path
                                                                                                            + "/"
                                                                                                            + directory
                                                                                                            + "/application-"
                                                                                                            + profile
                                                                                                            + "."
                                                                                                            + extension)))
                                                    .toList())
                                    + "; do if [ -f \"$f\" ]; then cat \"$f\"; exit 0; fi; done"));
            if (!content.isBlank() && parseApplicationYaml(content, check) instanceof Map<?, ?> values)
                flatten(values, "", settings);
        }
        settings.putAll(env);
        String jdbc =
                first(
                        settings,
                        "SPRING_DATASOURCE_HIKARI_JDBC_URL",
                        "spring.datasource.hikari.jdbc-url",
                        "SPRING_DATASOURCE_URL",
                        "spring.datasource.url");
        jdbc = resolve(jdbc, settings);
        if (vendorEnterprise && (jdbc == null || jdbc.isBlank())) {
            // A failed template expansion can leave empty files even when install.sh reports success.
            String empty = OperationDiagnostic.at("读取应用配置", "核对原厂安装脚本生成的配置文件",
                    () -> host.capture(i, secrets, "cd " + quote(path)
                            + " && for f in conf/application.yml conf/mysql.env; do"
                            + " if [ -f \"$f\" ] && [ ! -s \"$f\" ]; then echo \"$f\"; fi; done"))
                    .lines().filter(Set.of("conf/application.yml", "conf/mysql.env")::contains)
                    .distinct().collect(java.util.stream.Collectors.joining("、"));
            throw OperationDiagnostic.failure("读取应用配置", "识别 DataEase 数据源地址",
                    empty.isBlank() ? "未找到 DataEase 应用的 JDBC 地址。"
                            : empty + " 为空，无法读取数据库连接。",
                    empty.isBlank() ? "请核对应用配置和当前启用的数据库配置文件。"
                            : "请检查安装日志中是否有 envsubst 报错，修复空配置后重新识别。");
        }
        if (jdbc != null) {
            String actualType =
                    (jdbc.startsWith("jdbc:mysql:") || jdbc.startsWith("jdbc:mariadb:"))
                            ? "MySQL"
                            : jdbc.startsWith("jdbc:postgresql:")
                                    ? "PostgreSQL"
                                    : jdbc.startsWith("jdbc:oracle:")
                                            ? "Oracle"
                                            : jdbc.startsWith("jdbc:dm:")
                                                    ? "DM"
                                                    : jdbc.startsWith("jdbc:kingbase8:")
                                                            ? "Kingbase"
                                                            : jdbc.startsWith("jdbc:sqlserver:")
                                                                    ? "SQL Server"
                                                                    : "未知";
            i.put("dbType", actualType);
        }
        if (DatabaseConnection.isMySqlUrl(jdbc)) {
            DatabaseConnection d = DatabaseConnection.fromJdbcUrl(jdbc);
            i.putIfAbsent("dbType", "MySQL");
            i.putIfAbsent("dbHost", d.host());
            i.putIfAbsent("dbPort", d.port());
            if (i.containsKey("dbName") && !String.valueOf(i.get("dbName")).equals(d.database()))
                throw OperationDiagnostic.failure("核对元数据库配置", "比较手动填写的库名与应用配置中的数据源库名",
                        "填写的数据库名称与 DataEase 部署配置不一致。", "请填写 DataEase 当前使用的库名，或由平台从部署配置识别。");
            i.put("dbName", d.database());
        }
        String database =
                first(
                        settings,
                        "DE_DB_DATABASE",
                        "DE_MYSQL_DB",
                        "DE_MYSQL_DATABASE",
                        "MYSQL_DATABASE");
        String dbHost = first(settings, "DE_DB_HOST", "DE_MYSQL_HOST", "MYSQL_HOST");
        if (database != null) i.putIfAbsent("dbName", database);
        if (dbHost != null) i.putIfAbsent("dbHost", dbHost);
        String dbPort = first(settings, "DE_DB_PORT", "DE_MYSQL_PORT", "MYSQL_PORT");
        if (dbPort != null) i.putIfAbsent("dbPort", dbPort);
        String
                username =
                        resolve(
                                first(
                                        settings,
                                        "SPRING_DATASOURCE_HIKARI_USERNAME",
                                        "spring.datasource.hikari.username",
                                        "SPRING_DATASOURCE_USERNAME",
                                        "spring.datasource.username",
                                        "DE_DB_USER",
                                        "DE_MYSQL_USER",
                                        "MYSQL_USER"),
                                settings),
                password =
                        resolve(
                                first(
                                        settings,
                                        "SPRING_DATASOURCE_HIKARI_PASSWORD",
                                        "spring.datasource.hikari.password",
                                        "SPRING_DATASOURCE_PASSWORD",
                                        "spring.datasource.password",
                                        "DE_DB_PASSWORD",
                                        "DE_MYSQL_PASSWORD",
                                        "MYSQL_PASSWORD"),
                                settings);
        if (jdbc != null) secrets.put("runtimeDbUrl", jdbc);
        i.put("databaseRouteVerified", false);
        i.put("privateMysql", false);
        if (username != null) secrets.put("runtimeDbUser", username);
        if (password != null) secrets.put("runtimeDbPassword", password);
        if (username != null && !secrets.containsKey("dbUser")) secrets.put("dbUser", username);
        if (password != null && !secrets.containsKey("dbPassword"))
            secrets.put("dbPassword", password);
        if (external || "external".equals(draft.get("dbMode")) && managedExternal(draft)) {
            if (!external || db != null || !DatabaseConnection.isMySqlUrl(jdbc))
                throw new IllegalStateException("未识别到独立的外部 MySQL 配置，请核对 Compose 和应用数据源。");
            DatabaseConnection route = DatabaseConnection.fromJdbcUrl(jdbc);
            if (!route.host().equalsIgnoreCase(text(i, "dbHost", ""))
                    || !String.valueOf(route.port()).equals(text(i, "dbPort", ""))
                    || !route.database().equals(i.get("dbName"))
                    || !Objects.equals(username, secrets.get("dbUser"))
                    || !Objects.equals(password, secrets.get("dbPassword")))
                throw new IllegalArgumentException("应用的外部 MySQL 连接与安装配置不一致，请核对地址、端口、库名及账号。");
            i.put("dbMode", "external");
            i.put("databaseRouteVerified", true);
        }
        if (db != null) {
            Map<String, Object> dbc = (Map<String, Object>) services.get(db);
            Set<String> aliases = new HashSet<>(Set.of(db));
            if (dbc.get("container_name") instanceof String name) aliases.add(name);
            if (dbc.get("networks") instanceof Map<?, ?> networks)
                for (Object value : networks.values())
                    if (value instanceof Map<?, ?> network
                            && network.get("aliases") instanceof List<?> names)
                        names.forEach(name -> aliases.add(String.valueOf(name)));
            boolean defaultMysqlPort = false;
            if (DatabaseConnection.isMySqlUrl(jdbc)) {
                var runtime = DatabaseConnection.fromJdbcUrl(jdbc);
                boolean known = aliases.stream().anyMatch(runtime.host()::equalsIgnoreCase);
                i.remove("mysqlContainerIp");
                if (!known && runtime.host().matches("(?:[0-9]{1,3}[.]){3}[0-9]{1,3}")) {
                    i.put("mysqlContainerIp", runtime.host());
                    known = privateMysqlAddress(i, secrets).equals(runtime.host());
                }
                i.put("databaseRouteVerified", known);
                defaultMysqlPort = runtime.port() == 3306;
            }
            if (dbc.get("environment") instanceof Map<?, ?> e) {
                if (!secrets.containsKey("dbPassword")) {
                    Object pass = e.get("MYSQL_ROOT_PASSWORD");
                    if (pass != null) {
                        secrets.put("dbUser", "root");
                        secrets.put("dbPassword", String.valueOf(pass));
                    }
                }
                if (!i.containsKey("dbName") && e.get("MYSQL_DATABASE") != null)
                    i.put("dbName", e.get("MYSQL_DATABASE"));
            }
            String discoveredHost = text(i, "dbHost", db);
            boolean published = dbc.get("ports") instanceof List<?> ports && !ports.isEmpty()
                    || Boolean.TRUE.equals(dbc.get("publish_all_ports"));
            boolean privateCommunity = !enterprise && services.size() - auxiliary.size() == 2 && "mysql".equals(imageRepository(dbc))
                    && !published && Boolean.TRUE.equals(i.get("databaseRouteVerified"));
            if (vendorEnterprise || privateCommunity) {
                if (!Boolean.TRUE.equals(i.get("databaseRouteVerified")))
                    throw OperationDiagnostic.failure("核对内置 MySQL", "比较应用数据源与 Compose 数据库服务",
                            "应用的数据源地址与内置 MySQL 的服务名或网络别名不一致。",
                            "请核对应用配置中的 JDBC 主机名和内置 MySQL 的网络别名。");
                if (!defaultMysqlPort)
                    throw OperationDiagnostic.failure("核对内置 MySQL", "检查应用数据源端口",
                            "应用没有使用内置 MySQL 的 3306 端口。", "请核对 JDBC 连接和容器内的 MySQL 监听端口。");
                i.put("mysqlPublication", published ? mysqlPublication(dbc) : "");
                i.put("privateMysql", true);
                i.put("dbMode", "builtin");
                i.put("dbHost", db);
                i.put("dbPort", 3306);
            } else if (discoveredHost.equals(db) || discoveredHost.equals("mysql")) {
                List<?> dbPorts = dbc.get("ports") instanceof List<?> l ? l : List.of();
                if (!dbPorts.isEmpty()
                        && dbPorts.get(0) instanceof Map<?, ?> p
                        && p.get("published") != null) {
                    i.put("dbHost", i.get("host"));
                    i.put("dbPort", p.get("published"));
                } else throw new IllegalArgumentException("MySQL仅容器网络可达，请填写运维平台可直连的数据库地址与端口");
            }
        }
        i.putIfAbsent("dbType", "MySQL");
        i.putIfAbsent("dbPort", "3306");
        i.putIfAbsent("dbHost", i.get("host"));
        i.putIfAbsent("dbUser", secrets.getOrDefault("dbUser", "dataease"));
        if (!i.containsKey("dbName")) throw new IllegalArgumentException("未识别元数据库，请补充数据库名称与连接配置");
        Map<String, Object> environment =
                i.get("environmentConfig") instanceof Map<?, ?> e
                        ? new LinkedHashMap<>((Map<String, Object>) e)
                        : new LinkedHashMap<>();
        // A local Compose project cannot establish that no other nodes exist.
        environment.putIfAbsent("deployment", "single-compose");
        environment.putIfAbsent("engineMode", "unknown");
        environment.putIfAbsent("engineProtection", "unknown");
        i.put("environmentConfig", environment);
        i.remove("_adoption");
        i.put("supportedDeployment", supportedDeployment(i));
        i.remove("password");
        i.remove("dbPassword");
        i.remove("privateKey");
        i.remove("passphrase");
        i.remove("hostKey");
        return new DeploymentInspection(i, cfg, id);
    }

    private static List<String> auxiliaryServices(Map<String,Object> services, String app, String db, boolean enterprise) {
        return services.keySet().stream().filter(key -> !key.equals(app) && !key.equals(db)
                && !(enterprise && ENTERPRISE_SUPPORT.contains(key))).sorted().toList();
    }

    private static boolean independentServices(Map<String,Object> services, List<String> extra) {
        for (var entry : services.entrySet()) {
            if (!(entry.getValue() instanceof Map<?,?> service)) return false;
            boolean outside = extra.contains(entry.getKey());
            if (outside && (service.containsKey("volumes") || Boolean.TRUE.equals(service.get("privileged"))
                    || service.containsKey("network_mode") || service.containsKey("devices"))) return false;
            for (String key : List.of("links", "volumes_from", "extends", "external_links"))
                if (service.containsKey(key)) return false;
            if (service.get("depends_on") instanceof Map<?,?> deps) {
                for (var dep : deps.keySet()) if (extra.contains(dep) != outside) return false;
            } else if (service.containsKey("depends_on")) return false;
        }
        return true;
    }

    public boolean supportedDeployment(Map<String, Object> i) {
        return deploymentIssue(i).isEmpty();
    }

    public static String deploymentIssue(Map<String, Object> i) {
        if ("external".equals(i.get("dbMode"))) return "此操作需要同一 Compose 项目内的内置 MySQL，外部数据库仅支持全新安装。";
        if (!Set.of("ARM64", "x86_64").contains(text(i, "arch", ""))) return "请先在连接设置核实服务器架构，仅支持 ARM64 或 x86_64。";
        if (!"MySQL".equals(i.get("dbType")) || text(i, "databaseService", "").isBlank())
            return "未识别到内置 MySQL 服务，请核对数据库类型和 Compose 配置。";
        int expected = isManagedEnterprise(i) ? 6 : 2;
        if (!text(i, "readOnlyReason", "").isBlank()) return text(i, "readOnlyReason", "");
        String count = text(i, "managedServiceCount", text(i, "serviceCount", ""));
        if (count.isBlank()) return "尚未取得 Compose 服务清单，请在连接设置中重新识别。";
        if (!String.valueOf(expected).equals(count))
            return "当前 Compose 项目有 " + count + " 个服务，" + (expected == 6 ? "企业版" : "社区版")
                    + "单机部署应有 " + expected + " 个。请核对缺少或额外的服务。";
        return "";
    }

    public static boolean isManagedEnterprise(Map<String, Object> i) {
        return ENTERPRISE_ADAPTER.equals(i.get("deploymentAdapter")) || isVendorEnterprise(i);
    }

    public static boolean communityMigrationSource(Map<String, Object> i) {
        return !isManagedEnterprise(i) && deploymentIssue(i).isEmpty() && usesPrivateMysql(i)
                && "dataease".equals(i.get("applicationService")) && "builtin".equals(i.get("dbMode"));
    }

    public static boolean managedCommunity(Map<String, Object> i) {
        return DataEaseOfflinePackage.ADAPTER.equals(i.get("deploymentAdapter"))
                && text(i, "composeProject", "").matches("deops-(?:[a-f0-9]{8}-[a-f0-9]{3}|(?:v3|extra)-[a-f0-9]{12})")
                && "dataease".equals(i.get("applicationService"))
                && (Set.of("mysql", "mysql-de").contains(text(i, "databaseService", "")) || managedExternal(i))
                && !Boolean.TRUE.equals(i.get("nativeInstallation"));
    }

    public static boolean managedExternal(Map<String, Object> i) {
        if (!"external".equals(i.get("dbMode")) || !"MySQL".equals(i.get("dbType"))
                || !text(i, "databaseService", "").isBlank() || !Boolean.TRUE.equals(i.get("databaseRouteVerified"))
                || !"dataease".equals(i.get("applicationService")) || Boolean.TRUE.equals(i.get("nativeInstallation")))
            return false;
        return isVendorEnterprise(i) ? "5".equals(text(i, "serviceCount", ""))
                : DataEaseOfflinePackage.ADAPTER.equals(i.get("deploymentAdapter"))
                && "1".equals(text(i, "serviceCount", ""))
                && text(i, "composeProject", "").matches("deops-[a-f0-9]{8}-[a-f0-9]{3}");
    }

    public static boolean isVendorEnterprise(Map<String, Object> i) {
        return VENDOR_ENTERPRISE_ADAPTER.equals(i.get("deploymentAdapter"));
    }

    public static boolean usesPrivateMysql(Map<String, Object> i) {
        return isVendorEnterprise(i) && !"external".equals(i.get("dbMode")) || Boolean.TRUE.equals(i.get("privateMysql"))
                && Boolean.TRUE.equals(i.get("databaseRouteVerified"))
                && "builtin".equals(i.get("dbMode")) && !text(i, "databaseService", "").isBlank()
                && Objects.equals(i.get("databaseService"), i.get("dbHost"));
    }

    static void verifyEtcdMounts(Map<?, ?> actual, String base) {
        String dest = "/bitnami/etcd", source = base + "/" + ETCD_DATA;
        int count = 0;
        if (actual.get("Mounts") instanceof List<?> mounts) for (var item : mounts) {
            if (!(item instanceof Map<?, ?> m)) throw new IllegalArgumentException("无法核对 etcd 挂载。");
            String to = text(m, "Destination", ""), from = text(m, "Source", "");
            if (dest.equals(to) && source.equals(from) && "bind".equals(m.get("Type")) && Boolean.TRUE.equals(m.get("RW"))) {
                count++;
            } else if (!Boolean.FALSE.equals(m.get("RW")) || !to.startsWith("/") || to.equals("/")
                    || (to + "/").startsWith(dest + "/") || dest.startsWith(to + "/")
                    || (from + "/").startsWith(source + "/") || source.startsWith(from + "/"))
                throw new IllegalArgumentException("etcd 额外挂载可写或与数据目录重叠，请核对挂载。");
        }
        if (count != 1) throw new IllegalArgumentException("请核对 etcd 的 data/etcd_data 读写挂载。");
    }

    GatewayBinding gatewayBackupBinding(Map<String, Object> instance, Map<String, String> credentials, boolean captureState)
            throws Exception {
        if (!isVendorEnterprise(instance) || !supportedDeployment(instance))
            throw new IllegalArgumentException("目标不是受管的原厂单机企业版部署。");
        String base = installationDirectory(instance, credentials);
        String id = containerId(instance, credentials, "etcd");
        if (!id.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("没有找到原厂 etcd 容器，无法核对网关状态。");
        var actual = container(instance, credentials, id);
        if (!(actual.get("Config") instanceof Map<?, ?> config)
                || !(config.get("Labels") instanceof Map<?, ?> labels)
                || !Objects.equals(instance.get("composeProject"), labels.get("com.docker.compose.project"))
                || !base.equals(labels.get("com.docker.compose.project.working_dir"))
                || !"etcd".equals(labels.get("com.docker.compose.service")))
            throw new IllegalArgumentException("etcd 容器与当前实例的 Compose 项目或安装目录不一致，请核对接入目录。");
        String owner = text(config, "User", "").split(":", 2)[0];
        if (!text(actual, "Image", "").matches("sha256:[0-9a-f]{64}") || !owner.matches("[1-9][0-9]{0,8}"))
            throw new IllegalArgumentException("无法确认 etcd 镜像或非 root 运行用户。");
        verifyEtcdMounts(actual, base);
        String state = quote(base + "/" + ETCD_DATA + "/data");
        String permissions = host.capture(instance, credentials, "test -d " + state + " && test ! -L " + state
                + " && stat -c '%u:%a' -- " + state + " || printf unknown");
        if (!permissions.matches(owner + ":7[0-7]{2}"))
            throw new IllegalArgumentException("etcd 运行用户与数据目录属主或读写权限不符，请核对 data/etcd_data/data。");
        if (captureState && HostCommands.managedLocal(instance)) {
            host.capture(instance, credentials, HostCommands.localFiles(instance, "gateway-check"));
            captureState = false; // The agent checked the private etcd files.
        }
        String data = quote(base + "/" + ETCD_DATA);
        String hash = host.capture(instance, credentials, "cd " + quote(base)
                + " && test ! -L " + data + " && test \"$(realpath -- " + data + ")\" = " + data
                + " || { printf invalid-directory; exit 0; }; "
                + (captureState ? "test -f " + data + "/data/member/snap/db && test -s " + data + "/data/member/snap/db && test -r " + data
                        + "/data/member/snap/db || { printf missing-state; exit 0; }; " : "")
                + "files=$(sha256sum -- .env conf/application.yml apisix/apisix_conf/config.yaml 2>/dev/null)"
                + " || { printf missing-config; exit 0; }; printf '%s\\n' \"$files\"; "
                + "for cfg in apisix/apisix_conf/config.yaml .env conf/application.yml; do "
                + "if test -f \"$cfg\" && test ! -L \"$cfg\" "
                + "&& test \"$(stat -c %s \"$cfg\")\" -le 65536; then base64 -w0 -- \"$cfg\"; else break; fi; echo; done");
        if ("invalid-directory".equals(hash))
            throw new IllegalArgumentException("无法访问原厂 etcd 数据目录，请检查目录权限及符号链接。");
        if ("missing-state".equals(hash))
            throw new IllegalArgumentException("etcd 状态文件缺失、为空或不可读，请检查 etcd 是否已完成初始化，以及备份账号的读取权限。");
        if ("missing-config".equals(hash))
            throw new IllegalArgumentException("无法读取企业版配置，请检查 .env、conf/application.yml 和 APISIX 的 config.yaml。");
        return GatewayBinding.read(text(actual, "Image", ""), hash);
    }

    private static boolean managedEnterprise(Map<String, Object> services, Map<String, Object> app) {
        return enterpriseTopology(services, "mysql")
                && app.get("labels") instanceof Map<?, ?> labels && "enterprise".equals(labels.get(MANAGED_EDITION));
    }

    private static boolean enterpriseTopology(Map<String, Object> services, String database) {
        if (services == null || database == null) return false;
        Set<String> expected = new HashSet<>(ENTERPRISE_SUPPORT);
        expected.add("dataease");
        expected.add(database);
        return expected.size() == 6 && services.keySet().containsAll(expected);
    }

    private static boolean externalTopology(Map<String, Object> services) {
        Set<String> expected = new HashSet<>(ENTERPRISE_SUPPORT);
        expected.add("dataease");
        return services != null && expected.equals(services.keySet());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> vendorServices(Map<String, Object> i, Map<String, Object> cfg) {
        var services = (Map<String, Object>) cfg.get("services");
        boolean expected = managedExternal(i)
                ? externalTopology(services) && Boolean.TRUE.equals(cfg.get("_managedExternalMysql"))
                : enterpriseTopology(services, text(i, "databaseService", ""));
        if (!Boolean.TRUE.equals(cfg.get("_vendorEnterprise")) || !expected)
            throw new IllegalArgumentException("原厂企业版 Compose 服务组成已变化。");
        return services;
    }

    void verifyReleaseContainers(DeploymentInspection deployment, Map<String, String> credentials) throws Exception {
        var instance = deployment.instance();
        var services = vendorServices(instance, deployment.composeConfig());
        for (String name : List.of("dataease", "task-actuator", "apisix")) {
            String id = "dataease".equals(name) ? deployment.applicationContainer() : containerId(instance, credentials, name);
            if (!id.matches("[a-f0-9]{64}") || !(services.get(name) instanceof Map<?, ?> service)
                    || !(service.get("image") instanceof String image) || image.isBlank()
                    || !(container(instance, credentials, id).get("Config") instanceof Map<?, ?> config)
                    || !image.equals(config.get("Image")) || !(config.get("Labels") instanceof Map<?, ?> labels)
                    || !instance.get("path").equals(labels.get("com.docker.compose.project.working_dir"))
                    || !instance.get("composeProject").equals(labels.get("com.docker.compose.project"))
                    || !name.equals(labels.get("com.docker.compose.service")))
                throw new IllegalArgumentException("无法确认 " + name + " 容器与新版本的 Compose 配置一致。请核对容器和镜像后重试。");
        }
    }

    void validateVendorDeployment(Map<String, Object> instance, Map<String, String> credentials,
            Map<String, Object> images) throws Exception {
        Map<String, Object> cfg = config(instance, credentials);
        boolean community = DataEaseOfflinePackage.ADAPTER.equals(instance.get("deploymentAdapter"))
                && VendorInstaller.ordinary(instance) && Boolean.TRUE.equals(cfg.get("_vendorCommunity"))
                && text(cfg, "name", "").matches("deops-[0-9a-f]{8}-[0-9a-f]{3}");
        if ((!community && !Boolean.TRUE.equals(cfg.get("_vendorEnterprise")))
                || !(cfg.get("services") instanceof Map<?, ?> services)
                || !services.keySet().equals(images.keySet())
                || !(cfg.get("networks") instanceof Map<?, ?> networks) || networks.size() != 1)
            throw new IllegalArgumentException("原厂安装结果与离线包中的单机 Compose 服务清单不一致。");
        String root = path(text(instance, "path", "")) + "/";
        String db = text(instance, "databaseService", "");
        String project = text(cfg, "name", "");
        boolean independent = instance.containsKey("sameHostSourceProject") || Boolean.TRUE.equals(instance.get("independentInstall"));
        if (independent) {
            if (!project.matches("deops-(?:v3|extra)-[0-9a-f]{12}") || !project.equals(instance.get("composeProject")))
                throw new IllegalArgumentException("独立部署的 Compose 项目与已核对的项目不一致。");
            var network = networks.entrySet().iterator().next();
            if (!(network.getValue() instanceof Map<?,?> definition) || Boolean.TRUE.equals(definition.get("external"))
                    || !(project + "_" + network.getKey()).equals(definition.get("name")))
                throw new IllegalArgumentException("独立部署需要使用本项目专用的容器网络。");
        }
        for (var entry : services.entrySet()) {
            String name = String.valueOf(entry.getKey());
            if (!(entry.getValue() instanceof Map<?, ?> service)
                    || !Objects.equals(service.get("image"), images.get(name))
                    || independent && !(project + "-" + name).equals(service.get("container_name"))
                    || !(service.get("networks") instanceof Map<?, ?> attached)
                    || !networks.keySet().equals(attached.keySet())
                    || List.of("network_mode", "pid", "cap_add", "devices", "links", "external_links",
                            "extra_hosts", "extends", "build", "command", "entrypoint", "volumes_from")
                            .stream().anyMatch(field -> service.get(field) != null)
                    || (!"api".equals(name) && (Boolean.TRUE.equals(service.get("privileged"))
                            || service.containsKey("ipc")))
                    || (!Set.of("dataease", "apisix").contains(name) && service.containsKey("ports"))
                    || Boolean.TRUE.equals(service.get("publish_all_ports")))
                throw new IllegalArgumentException("原厂服务 " + name + " 包含不受支持的镜像、权限或网络配置。");
            if (service.get("volumes") instanceof List<?> volumes)
                for (Object volume : volumes)
                    if (!(volume instanceof Map<?, ?> mount) || !"bind".equals(mount.get("type"))
                            || !(mount.get("source") instanceof String source) || !source.startsWith(root)
                            || !Path.of(source).normalize().toString().equals(source))
                        throw new IllegalArgumentException("原厂服务 " + name + " 的挂载超出安装目录。");
            if (name.equals(db) && !name.equals(service.get("container_name"))) {
                Object definition = attached.values().iterator().next();
                if (!independent || !(definition instanceof Map<?, ?> network)
                        || !(network.get("aliases") instanceof List<?> aliases) || !aliases.contains(db))
                    throw new IllegalArgumentException("原厂内置 MySQL 网络名称与应用配置不一致。");
            }
        }
        verifyNewProject(instance, credentials, project, networks);
    }

    void validateIndependentCommunity(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        var cfg = config(instance, credentials);
        String project = text(cfg, "name", "");
        if (!project.matches("deops-extra-[0-9a-f]{12}") || !project.equals(instance.get("composeProject"))
                || !(cfg.get("services") instanceof Map<?, ?> services)
                || !services.keySet().equals(Set.of("dataease", "mysql"))
                || !(cfg.get("networks") instanceof Map<?, ?> networks) || networks.size() != 1
                || !(networks.get("default") instanceof Map<?, ?> network)
                || Boolean.TRUE.equals(network.get("external")) || !(project + "_default").equals(network.get("name")))
            throw new IllegalArgumentException("同机另装的社区版项目、服务或独立网络与预检查不一致。");
        verifyNewProject(instance, credentials, project, networks);
    }

    private void verifyNewProject(Map<String, Object> instance, Map<String, String> credentials,
            String project, Map<?, ?> networks) throws Exception {
        if (!project.matches("[a-z0-9][a-z0-9_-]*"))
            throw new IllegalArgumentException("无法确认原厂 Compose 项目名称。");
        String active = host.capture(instance, credentials, "docker ps -a --filter "
                + quote("label=com.docker.compose.project=" + project) + " --format '{{.ID}}'");
        if (!active.isBlank())
            throw new IllegalArgumentException("目标机已有同名 Compose 项目，请选择独立安装目录。");
        if (instance.containsKey("installClaim")
                && networks.values().iterator().next() instanceof Map<?, ?> definition
                && !Boolean.TRUE.equals(definition.get("external"))
                && definition.get("name") instanceof String network && network.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*")) {
            String existing = host.capture(instance, credentials, "docker network ls --format '{{.Name}}'");
            if (existing.lines().noneMatch(network::equals)) {
                instance.put("installNetwork", network);
                instance.put("installNewNetwork", true);
            } else if (Boolean.TRUE.equals(instance.get("independentInstall"))) {
                throw new IllegalArgumentException("同机另装的独立网络已被占用，请重新检查部署。");
            }
        }
        instance.put("composeProject", project);
        if (instance.containsKey("installClaim")) instance.put("installProject", project);
    }

    // Older managed deployments may still have a second network attached to MySQL.
    private static String legacyNetwork(Map<String, Object> i) {
        return "deops_" + text(i, "composeProject", "dataease").replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    boolean checkVendorDectlDestination(Map<String, Object> i, Map<String, String> c) throws Exception {
        String root = path(text(i, "path", ""));
        String status = host.capture(i, c, HostCommands.managedLocal(i)
                ? HostCommands.localDectl(root, "destination")
                : dectlDestination(root, "/usr/local/bin/dectl", "/usr/bin/dectl"));
        if (i.containsKey("peerDirectory")) {
            if ("available".equals(status)) return false;
            if ("occupied".equals(status)) {
                String peer = path(text(i, "peerDirectory", ""));
                String project = text(i, "peerProject", "");
                // A native install has a regular /usr/local/bin/dectl and may also
                // have /usr/bin/dectl pointing to it. Inspect it without taking it over.
                if (peer.matches(".+/dataease[23][.]0") && project.matches("[a-z0-9][a-z0-9_-]{0,62}")) {
                    var original = new LinkedHashMap<>(i);
                    original.put("path", peer);
                    original.put("composeProject", project);
                    String result = host.nativeLauncher(original, c, "check-native", "");
                    if ("managed".equals(result) || result.matches("[a-f0-9]{64}")) return false;
                }
                if (HostCommands.managedLocal(i)) {
                    host.run(i, c, HostCommands.localDectl(peer, "verify-link"), line -> {});
                    return false;
                }
                String owner = host.capture(i, c, dectlOwner(peer, "/usr/local/bin/dectl", "/usr/bin/dectl"));
                if ("peer".equals(owner)) return false;
            }
            throw new IllegalArgumentException("无法确认全局 dectl 属于所选实例。请从该命令管理的实例进入「同机另装」，无需切换命令指向。");
        }
        if ("stale".equals(status)) return true;
        if ("unknown".equals(status)) throw new IllegalArgumentException("发现指向其他目录的失效 dectl 链接。请核对归属后手动处理。");
        if ("occupied".equals(status)) throw new IllegalArgumentException("已有 dectl 命令或未知文件，不能覆盖。请确认现有安装。");
        if (!"available".equals(status)) throw new IllegalArgumentException("无法核对或写入 dectl 命令目录。");
        return false;
    }

    static String dectlOwner(String root, String link, String other) {
        // The vendor's /usr/bin/dectl alias survives a V2 -> V3 cutover.
        // Only accept that exact alias, never an unrelated second command.
        return "l=" + quote(link) + "; b=" + quote(other) + "; p=" + quote(root + "/bin/dectl")
                + "; if { { test ! -e \"$b\" && test ! -L \"$b\"; }"
                + " || { test -L \"$b\" && test \"$(readlink -- \"$b\")\" = \"$l\"; }; } && test -L \"$l\""
                + " && test -f \"$p\" && test ! -L \"$p\" && test \"$(readlink -f -- \"$l\")\" = \"$p\";"
                + " then printf peer; fi";
    }

    static String dectlDestination(String root, String link, String other) {
        return "l=" + quote(link) + "; b=" + quote(other)
                + "; if test -e \"$b\" || test -L \"$b\" || test -e \"$l\"; then printf occupied;"
                + " elif test -L \"$l\"; then if test \"$(readlink -- \"$l\")\" = " + quote(root + "/bin/dectl")
                + " && test ! -L " + quote(root + "/bin/dectl") + "; then printf stale; else printf unknown; fi;"
                + " elif test -w \"$(dirname \"$l\")\"; then printf available; fi";
    }

    public String command(Map<String, Object> i) {
        List<?> files =
                i.get("composeFiles") instanceof List<?> f && !f.isEmpty()
                        ? f
                        : List.of(text(i, "composeFile", "docker-compose.yml"));
        return "cd "
                + quote(path(text(i, "path", "")))
                + " && " + COMPOSE + " "
                + String.join(
                        " ", files.stream().map(f -> "-f " + quote(String.valueOf(f))).toList());
    }

    public String containerId(Map<String, Object> i, Map<String, String> c, String service)
            throws Exception {
        return OperationDiagnostic.at("查询 Compose 容器", "用 Compose 查询部署服务已创建的容器", () ->
                host.capture(i, c, command(i) + " ps -a -q " + quote(service))).trim();
    }

    void requireAutomationContainer(Map<String, Object> instance, Map<String, String> credentials,
            String containerId) throws Exception {
        // Pin the command to the exact running container seen when the administrator opened the list.
        // Inspect only ownership labels, never the environment or database configuration.
        String format = "{{.Id}} {{.State.Running}} {{index .Config.Labels \"com.docker.compose.project\"}} "
                + "{{index .Config.Labels \"com.docker.compose.service\"}} "
                + "{{index .Config.Labels \"com.docker.compose.project.working_dir\"}}";
        String hostId = text(instance, "hostIdentity", "");
        String project = text(instance, "composeProject", "");
        String service = text(instance, "applicationService", "");
        String directory = text(instance, "path", "");
        if (hostId.isBlank() || project.isBlank() || service.isBlank() || directory.isBlank()
                || !containerId.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("缺少实例归属信息，请重新验证连接。");
        String output = host.capture(instance, credentials, "docker info --format '{{.ID}}' && docker inspect --format "
                + quote(format) + " " + quote(containerId));
        if (!output.lines().toList().equals(List.of(hostId, String.join(" ", containerId, "true", project, service, directory))))
            throw new IllegalArgumentException("应用容器、部署目录或运行状态已变化，未执行暂停。请刷新实际状态。");
    }

    String reportedVersion(ContainerApplicationHttp.Response response) throws java.io.IOException {
        if (response.status() != 200 || response.body().length > 8192) return "";
        String value = new String(response.body(), StandardCharsets.UTF_8).strip();
        if (value.startsWith("{") || value.startsWith("\"")) {
            JsonNode root = json.readTree(value);
            value = (root.isObject() ? root.path("data") : root).asText("").strip();
        }
        return value.matches("v?[23][.][0-9]+[.][0-9]+") ? "v" + value.replaceFirst("^v", "") : "";
    }

    static String mysqlPublication(Map<?, ?> service) {
        var endpoints = new LinkedHashSet<String>();
        if (service.get("ports") instanceof List<?> ports) for (Object item : ports) {
            if (!(item instanceof Map<?, ?> port)) continue;
            String ip = text(port, "host_ip", ""), number = text(port, "published", "");
            if (ip.isBlank()) ip = "默认地址";
            else if (!ip.matches("[a-fA-F0-9:.]{1,45}")) continue;
            if (number.matches("[0-9]{1,5}")) endpoints.add((ip.contains(":") ? "[" + ip + "]" : ip) + ":" + number);
        }
        return "内置 MySQL 已配置宿主机映射" + (endpoints.isEmpty() ? "" : "（" + String.join("、", endpoints) + "）")
                + "。平台通过容器网络访问，请确认映射的访问范围。";
    }

    static String liveMysqlPublication(Map<?, ?> bindings) {
        var ports = new ArrayList<Map<String, String>>();
        boolean wildcard = false;
        for (var value : bindings.values()) if (value instanceof List<?> addresses)
            for (var address : addresses) if (address instanceof Map<?,?> binding) {
                String ip = text(binding, "HostIp", "");
                String port = text(binding, "HostPort", "");
                if (!port.matches("[0-9]{1,5}")) continue;
                ports.add(Map.of("host_ip", ip, "published", port));
                wildcard |= "0.0.0.0".equals(ip) || "::".equals(ip);
            }
        if (ports.isEmpty()) return "";
        return mysqlPublication(Map.of("ports", ports))
                + (wildcard ? " 已绑定所有地址，请检查防火墙或安全组。" : "");
    }

    static final class AmbiguousNetwork extends IllegalStateException {
        AmbiguousNetwork() { super("内置 MySQL 存在多个网络，无法确定应用使用的地址。请核对两者的共享网络。"); }
    }

    String privateMysqlAddress(Map<String, Object> instance, Map<String, String> credentials)
            throws Exception {
        String service = text(instance, "databaseService", "");
        String id = containerId(instance, credentials, service);
        if (!id.matches("[0-9a-f]{64}"))
            throw OperationDiagnostic.failure("查找内置 MySQL 容器", "按安装目录和 Compose 项目查找数据库服务",
                    id.isBlank() ? "当前 Compose 项目下没有找到内置 MySQL 容器。"
                            : "查询结果无法唯一确定内置 MySQL 容器。",
                    "请核对安装目录和数据库服务。若启动时用 -p 指定项目名，请确认目录中的 COMPOSE_PROJECT_NAME 与原项目名一致。");
        Map<String, Object> actual = container(instance, credentials, id);
        if (!(actual.get("Config") instanceof Map<?, ?> config)
                || !(config.get("Labels") instanceof Map<?, ?> labels)
                || !Objects.equals(instance.get("composeProject"), labels.get("com.docker.compose.project"))
                || !Objects.equals(instance.get("path"), labels.get("com.docker.compose.project.working_dir"))
                || !service.equals(labels.get("com.docker.compose.service")))
            throw OperationDiagnostic.failure("核对内置 MySQL 归属", "核对容器的 Compose 标签",
                    "数据库容器的项目名、工作目录或服务名与当前部署不一致。",
                    "请核对所选安装目录及启动时使用的 Compose 配置，避免连接到另一套数据库。");
        if (!(actual.get("State") instanceof Map<?, ?> state) || !Boolean.TRUE.equals(state.get("Running")))
            throw OperationDiagnostic.failure("核对内置 MySQL 状态", "检查数据库容器是否运行",
                    "已找到内置 MySQL 容器，但未确认它处于运行状态。",
                    "请检查数据库容器日志，确认内置 MySQL 正常启动后重试。");
        if (!(actual.get("HostConfig") instanceof Map<?, ?> hostConfig)
                || "host".equals(hostConfig.get("NetworkMode"))
                || !(actual.get("NetworkSettings") instanceof Map<?, ?> settings)
                || !(settings.get("Networks") instanceof Map<?, ?> networks))
            throw OperationDiagnostic.failure("核对内置 MySQL 网络", "检查容器端口发布和网络模式",
                    "无法确认内置 MySQL 的独立容器网络。",
                    "请核对数据库容器的网络模式和端口发布配置。内置 MySQL 无需对外开放 3306。");
        // Only discovery requests collect host bindings. The JDBC route always uses the container IP.
        if (Boolean.TRUE.equals(instance.get("_inspectBindings"))) {
            String live = settings.get("Ports") instanceof Map<?,?> bindings ? liveMysqlPublication(bindings) : "";
            if (!live.isEmpty()) instance.put("mysqlPublication", live);
        }
        String legacy = legacyNetwork(instance);
        var candidates = new LinkedHashMap<Object, Object>();
        networks.forEach((name, network) -> { if (!legacy.equals(name)) candidates.put(name, network); });
        String expectedAddress = text(instance, "mysqlContainerIp", "");
        if (candidates.size() > 1) {
            String app = text(instance, "applicationService", "");
            String appId = containerId(instance, credentials, app);
            if (!appId.matches("[0-9a-f]{64}")) throw new AmbiguousNetwork();
            var peer = container(instance, credentials, appId);
            if (!(peer.get("Config") instanceof Map<?,?> configApp)
                    || !(configApp.get("Labels") instanceof Map<?,?> appLabels)
                    || !Objects.equals(instance.get("composeProject"), appLabels.get("com.docker.compose.project"))
                    || !Objects.equals(instance.get("path"), appLabels.get("com.docker.compose.project.working_dir"))
                    || !app.equals(appLabels.get("com.docker.compose.service"))
                    || !(peer.get("NetworkSettings") instanceof Map<?,?> appSettings)
                    || !(appSettings.get("Networks") instanceof Map<?,?> peers))
                throw new AmbiguousNetwork();
            candidates.entrySet().removeIf(e -> !(peers.get(e.getKey()) instanceof Map<?,?> other)
                    || !(e.getValue() instanceof Map<?,?> dbNet)
                    || text(dbNet, "NetworkID", "").isBlank()
                    || !dbNet.get("NetworkID").equals(other.get("NetworkID")));
            if (!expectedAddress.isBlank())
                candidates.values().removeIf(v -> !(v instanceof Map<?,?> net) || !expectedAddress.equals(net.get("IPAddress")));
            if (candidates.size() != 1) throw new AmbiguousNetwork();
        }
        if (candidates.size() != 1 || !(candidates.values().iterator().next() instanceof Map<?, ?> network)
                || !(network.get("IPAddress") instanceof String address)
                || !address.matches("(?:[0-9]{1,3}[.]){3}[0-9]{1,3}"))
            throw OperationDiagnostic.failure("核对内置 MySQL 网络", "核对数据库容器地址",
                    "无法确定内置 MySQL 的容器地址。", "请检查应用和数据库的容器网络。");
        if (!expectedAddress.isBlank() && !expectedAddress.equals(address))
            throw new IllegalArgumentException("应用连接的 IP 与当前内置 MySQL 容器地址不一致，请核对 JDBC 地址。");
        return address;
    }

    public Map<String, Object> container(Map<String, Object> i, Map<String, String> c, String id)
            throws Exception {
        List<Map<String, Object>> list =
                json.readValue(
                        OperationDiagnostic.at("读取 Docker 容器状态", "用 docker inspect 核对容器运行状态及服务归属", () ->
                                host.capture(i, c, "docker inspect " + quote(id))),
                        new TypeReference<>() {});
        if (list.size() != 1) throw new IllegalArgumentException("容器归属不唯一");
        return list.get(0);
    }

    public void stop(Map<String, Object> i, Map<String, String> c, Consumer<String> log)
            throws Exception {
        String app = text(i, "applicationService", "");
        if (app.isBlank()) throw new IllegalArgumentException("尚未识别应用服务");
        String services = isManagedEnterprise(i) ? " apisix api task-actuator etcd" : "";
        host.run(i, c, command(i) + " stop " + quote(app) + services, line -> {});
        verifyStopped(i, c);
        log.accept(isManagedEnterprise(i) ? "已停止企业版应用和配套服务，未对 MySQL 执行停服操作"
                : "已停止 DataEase 应用，未停止数据库服务");
    }

    boolean hasRunningApplicationServices(Map<String, Object> i, Map<String, String> c) throws Exception {
        return applicationStates(i, c).containsValue(true);
    }

    // A failed handback can leave an old port binding in a stopped container.
    // Pin the actual containers, separately from the host's global dectl unit.
    void migrationBoot(Map<String, Object> i, Map<String, String> c, String successor, Consumer<String> log)
            throws Exception {
        bootPolicy(i, c, successor.isEmpty() ? "park" : "handoff", successor, log);
    }

    void retireMigrationTarget(Map<String, Object> i, Map<String, String> c, Consumer<String> log) throws Exception {
        bootPolicy(i, c, "retire", "", log);
    }

    void resumeMigrationBoot(Map<String, Object> i, Map<String, String> c, boolean databaseOnly,
            Consumer<String> log) throws Exception {
        bootPolicy(i, c, databaseOnly ? "resume-db" : "resume", "", log);
    }

    // A temporary backup stop must not change the host's startup configuration.
    void managedBoot(Map<String, Object> i, Map<String, String> c, boolean hold, Consumer<String> log)
            throws Exception {
        if (hold && (managedLocal(i) || Boolean.TRUE.equals(i.get("nativeInstallation"))
                || !(isVendorEnterprise(i) || managedCommunity(i)))) return;
        bootPolicy(i, c, hold ? "hold" : "resume", "", log);
    }

    // Unlike an ordinary manual stop, a destructive write also needs to pin
    // the application containers on native and locally managed installations.
    void holdForWrite(Map<String, Object> i, Map<String, String> c, Consumer<String> log) throws Exception {
        bootPolicy(i, c, "write", "", log);
    }

    void holdBeforeAbort(Map<String, Object> i, Map<String, String> c, Consumer<String> log) throws Exception {
        bootPolicy(i, c, "guard-stop", "", log);
    }

    void verifyWriteHold(Map<String, Object> i, Map<String, String> c, boolean bothStopped) throws Exception {
        if (bootPolicy(i, c, bothStopped ? "check-pair" : "check-write", "", ignored -> {}))
            throw OperationDiagnostic.failure("现场核查", "核对目标自启保护", "应用或配套服务仍可能随主机启动。",
                    "请核对该部署的容器重启策略和 dataease.service，暂停自启后再核查。无需停止 MySQL。");
    }

    boolean migrationBootPending(Map<String, Object> i, Map<String, String> c, boolean source,
            boolean databaseOnly) throws Exception {
        String action = !source ? "check-retired" : databaseOnly ? "check-db" : "check-source";
        return bootPolicy(i, c, action, "", ignored -> {});
    }

    private boolean bootPolicy(Map<String, Object> i, Map<String, String> c, String action,
            String successor, Consumer<String> log) throws Exception {
        boolean hold = Set.of("hold", "write", "guard-stop", "rearm", "park", "retire").contains(action);
        String project = text(i, "composeProject", "");
        if (!project.matches("[a-z0-9][a-z0-9_-]*")) throw new IllegalArgumentException("无法核对实例的 Compose 项目。");
        try (var script = ComposeManager.class.getResourceAsStream("/operations/managed-boot.sh")) {
            if (script == null) throw new IllegalStateException("缺少实例开机启动管理程序。");
            byte[] launcher = vendorDectlProgram();
            String command = "bash -c " + quote(new String(script.readAllBytes(), StandardCharsets.UTF_8))
                    + " managed-boot " + action + " " + quote(path(text(i, "path", "")))
                    + " " + quote(project) + " " + quote(sha256(launcher))
                    + " " + quote(text(i, "applicationService", "")) + " " + quote(text(i, "databaseService", ""))
                    + " " + quote(successor.isEmpty() ? "" : path(successor)) + (managedLocal(i) ? " local" : " host")
                    + (isManagedEnterprise(i) ? " enterprise" : " standard")
                    + (hold && managedLocal(i) ? " " + quote(new String(launcher, StandardCharsets.UTF_8))
                            + " " + quote(String.join(" ", HostCommands.PREVIOUS_DECTL_SHA256)) : "");
            String result = host.capture(i, c, command).strip();
            if ("rearm".equals(action) && result.isEmpty()) return false;
            if (action.startsWith("check-")) {
                if ("pending".equals(result)) return true;
                if (result.isEmpty()) return false;
                throw new IllegalStateException("未确认实例的开机启动设置。");
            }
            String name = text(i, "name", "实例");
            if ("unmanaged-enabled".equals(result))
                throw OperationDiagnostic.failure("核对开机启动", "检查主机自启服务",
                        "无法确认 dataease.service 已禁用，主机重启可能拉起已停止的应用。",
                        "请在主机核对 dataease.service 的启动命令和归属，暂停开机自启后重试。");
            if (hold && "held".equals(result)) log.accept(name + " 已暂停开机自启，重启服务器后仍保持停服。");
            else if (!hold && "restored".equals(result)) log.accept(name + " 已恢复停服前的开机启动设置。");
            else if (hold && "containers".equals(result)) log.accept(name + " 已核对容器重启策略。主机自启不由平台管理，请核对主机配置。");
            else if ("hold".equals(action) && "unmanaged".equals(result)) log.accept(name + " 的开机启动由主机管理，请核对自启设置。");
            else if (hold || !result.isEmpty()) throw new IllegalStateException("未确认实例的开机启动设置。");
            return false;
        } catch (CommandFailure failure) {
            throw new OperationDiagnostic("核对开机启动", action.startsWith("check-") ? "未能核对两端的开机启动设置。"
                    : hold ? "未能暂停实例自启，服务器重启后应用可能重新启动。"
                    : "未能恢复停服前的自启设置。", "请检查 dataease.service、dectl 归属及 Docker 重启策略。", "")
                    .asFailure(failure);
        }
    }

    void stopAfterFailedStart(Map<String, Object> i, Map<String, String> c, Consumer<String> log,
            Exception failure) {
        if (uncertainCompletion(failure)) return;
        try {
            stop(i, c, log);
            bootPolicy(i, c, "rearm", "", log);
        } catch (Exception stopFailure) {
            failure.addSuppressed(stopFailure);
            var detail = OperationDiagnostic.find(stopFailure);
            log.accept("未能确认应用停服和自启保护状态。" + (detail == null ? "请核对应用及配套容器状态。" : detail.logMessage()));
        }
    }

    void verifyStopped(Map<String, Object> i, Map<String, String> c) throws Exception {
        verifyStopped(i, c, Set.of());
    }

    // After a Docker restart the gateway and screenshot service can be up before MySQL.
    // Only a manual start may reuse them. Keep application and sync workers stopped.
    void verifyBeforeDatabaseStart(Map<String, Object> i, Map<String, String> c) throws Exception {
        if (isManagedEnterprise(i) && "dataease".equals(i.get("applicationService")))
            verifyStopped(i, c, Set.of("api", "etcd", "apisix"));
        else verifyStopped(i, c);
    }

    private void verifyStopped(Map<String, Object> i, Map<String, String> c, Set<String> allowed) throws Exception {
        var states = applicationStates(i, c);
        var running = states.keySet().stream().filter(states::get).filter(name -> !allowed.contains(name)).toList();
        if (!running.isEmpty())
            throw OperationDiagnostic.failure("核对停服状态", "应用与配套服务",
                    "服务仍在运行：" + String.join("、", running),
                    "请停止上述服务，再重新核查。");
    }

    List<String> runningMigrationServices(Map<String, Object> i, Map<String, String> c) throws Exception {
        if (!supportedDeployment(i)) throw new IllegalStateException("尚未确认迁移实例的独立 Compose 服务。");
        var states = applicationStates(i, c);
        return migrationApplicationServices(i).stream().filter(name -> Boolean.TRUE.equals(states.get(name))).toList();
    }

    private List<String> serviceContainerIds(Map<String, Object> i, Map<String, String> c, List<String> services)
            throws Exception {
        if (services.contains("") || text(i, "composeProject", "").isBlank())
            throw new IllegalArgumentException("尚未识别应用服务与 Compose 项目。");
        String ids = OperationDiagnostic.at("查询 Compose 容器", "核对应用与配套服务的容器清单", () ->
                host.capture(i, c, command(i) + " ps -a -q "
                        + String.join(" ", services.stream().map(HostCommands::quote).toList()))).trim();
        List<String> containers = ids.lines().toList();
        if (containers.size() > services.size() || containers.stream().anyMatch(id -> !id.matches("[a-f0-9]{64}")))
            throw new IllegalStateException("无法确认应用容器清单，请核对 Compose 服务和副本数。");
        return containers;
    }

    /** One Compose lookup and one filtered inspect per observation, never cached across start/stop. */
    private Map<String, Boolean> applicationStates(Map<String, Object> i, Map<String, String> c) throws Exception {
        List<String> services = migrationApplicationServices(i);
        var containers = serviceContainerIds(i, c, services);
        if (containers.isEmpty()) return Map.of();
        String format = "{{.Id}} {{if .State.Paused}}paused{{else if .State.Restarting}}restarting"
                + "{{else}}{{.State.Running}}{{end}} {{index .Config.Labels \"com.docker.compose.project\"}} "
                + "{{index .Config.Labels \"com.docker.compose.service\"}} "
                + "{{index .Config.Labels \"com.docker.compose.project.working_dir\"}}";
        String output = OperationDiagnostic.at("读取 Docker 容器状态", "核对服务运行状态与部署归属", () ->
                host.capture(i, c, "docker inspect --type container --format " + quote(format) + " "
                        + String.join(" ", containers)));
        Set<String> pending = new HashSet<>(containers);
        Map<String, Boolean> states = new LinkedHashMap<>();
        for (String line : output.lines().toList()) {
            String[] fields = line.split(" ", 5);
            if (fields.length == 5 && Set.of("paused", "restarting").contains(fields[1]))
                throw new IllegalStateException("服务 " + fields[3] + ("paused".equals(fields[1]) ? " 已暂停" : " 正在重启")
                        + "，请等待状态稳定后再核查。");
            if (fields.length != 5 || !pending.remove(fields[0]) || !Set.of("true", "false").contains(fields[1])
                    || !fields[2].equals(i.get("composeProject")) || !services.contains(fields[3])
                    || !fields[4].equals(i.get("path")) || states.containsKey(fields[3]))
                throw new IllegalStateException("应用容器归属或副本数与登记不一致，请核对 Compose 项目和安装目录。");
            states.put(fields[3], Boolean.parseBoolean(fields[1]));
        }
        if (!pending.isEmpty()) throw new IllegalStateException("未能读取全部应用容器的状态，请重试。");
        return states;
    }

    boolean restoreMigrationServices(Map<String, Object> i, Map<String, String> c, List<String> previous,
            Consumer<String> log) throws Exception {
        boolean guarded;
        List<String> services = migrationApplicationServices(i);
        if (!services.containsAll(previous)) throw new IllegalStateException("实例服务清单已变化。");
        var states = applicationStates(i, c);
        if (!states.keySet().containsAll(previous))
            throw new IllegalStateException("备份或迁移前运行的服务容器不再完整。");
        if (states.entrySet().stream().anyMatch(entry -> entry.getValue() && !previous.contains(entry.getKey())))
            throw new IllegalStateException("发现原清单外的服务已启动，请核对实例运行状态。");
        if (previous.isEmpty()) {
            // Preserve an intentional application shutdown, including an older manual hold.
            resumeMigrationBoot(i, c, true, log);
            return false;
        }
        var stopped = previous.stream().filter(service -> !states.get(service)).toList();
        boolean fullEnterprise = isManagedEnterprise(i) && previous.containsAll(services);
        try {
            String start = command(i) + " start ";
            if (fullEnterprise) startEnterpriseDependencies(i, c, start, log, states);
            var selected = stopped.stream().filter(name -> !fullEnterprise || name.equals(i.get("applicationService")))
                    .map(HostCommands::quote).toList();
            if (!selected.isEmpty()) host.run(i, c, start + String.join(" ", selected), line -> {});
            if (!runningMigrationServices(i, c).equals(previous))
                throw new IllegalStateException("实例未恢复到停服前的运行状态。");
            String app = text(i, "applicationService", "");
            guarded = previous.contains(app) && hasGuard(container(i, c, containerId(i, c, app)));
            if (guarded)
                awaitGuard(i, c, log, fullEnterprise);
            if (fullEnterprise) awaitEnterprise(i, c, false, log);
            managedBoot(i, c, false, log);
        } catch (Exception failure) {
            stopAfterFailedStart(i, c, log, failure);
            throw failure;
        }
        log.accept("已核验 " + text(i, "name", "实例") + " 恢复到停服前的服务状态。");
        return guarded;
    }

    private List<String> migrationApplicationServices(Map<String, Object> i) {
        List<String> services = new ArrayList<>();
        if (isManagedEnterprise(i)) services.addAll(ENTERPRISE_SUPPORT);
        services.add(text(i, "applicationService", ""));
        return services;
    }

    // An observation belongs to one identity check. Do not retain the full inspect (including Env).
    record DatabaseContainer(String id, boolean running, List<?> mounts, String image, String reference,
            String status, boolean cleanExit, boolean restartDisabled, String startedAt) {}

    boolean migrationDatabaseRunning(Map<String, Object> i, Map<String, String> c) throws Exception {
        return databaseContainer(i, c).running();
    }

    String stoppedMigrationDatabaseIdentityFile(Map<String, Object> i, Map<String, String> c, DatabaseContainer database)
            throws Exception {
        for (Object value : database.mounts()) {
            if (!(value instanceof Map<?, ?> mount) || !"bind".equals(mount.get("Type"))
                    || !"/var/lib/mysql".equals(mount.get("Destination"))) continue;
            String source = path(text(mount, "Source", ""));
            if (!Path.of(source).startsWith(Path.of(path(text(i, "path", "")))))
                throw new IllegalStateException("内置 MySQL 数据挂载与实例安装目录不一致。");
            // A non-root local JVM uses the scoped Docker archive endpoint for a stopped MySQL.
            if (HostCommands.managedLocal(i)) break;
            String file = quote(source + "/auto.cnf");
            String identity = host.capture(i, c, "if [ -f " + file + " ] && [ -r " + file
                    + " ]; then cat " + file + "; fi");
            if (identity.isBlank()) throw new InstallationFilesUnavailable("读取内置 MySQL 标识", "核对原数据目录中的 MySQL 服务标识",
                    "内置 MySQL 的原数据目录缺失或无法读取。", "请恢复该实例的数据后再启动。");
            return identity;
        }
        return host.capture(i, c, "docker cp " + quote(database.id() + ":/var/lib/mysql/auto.cnf") + " - | tar -xO");
    }

    boolean setMigrationDatabaseRunning(Map<String, Object> i, Map<String, String> c, boolean start) throws Exception {
        if (migrationDatabaseRunning(i, c) == start) return false;
        host.run(i, c, command(i) + (start ? " start " : " stop ") + quote(text(i, "databaseService", "")),
                line -> {});
        if (migrationDatabaseRunning(i, c) != start)
            throw new IllegalStateException("无法核对内置 MySQL 的运行状态。");
        return true;
    }

    DatabaseContainer databaseContainer(Map<String, Object> i, Map<String, String> c) throws Exception {
        String service = text(i, "databaseService", "");
        if (!supportedDeployment(i) || service.isBlank())
            throw new IllegalStateException("尚未确认实例的内置 MySQL 服务。");
        String id = containerId(i, c, service);
        if (!id.matches("[a-f0-9]{64}")) throw new IllegalStateException("无法确认内置 MySQL 容器身份。");
        var actual = container(i, c, id);
        if (!id.equals(actual.get("Id")) || !(actual.get("Config") instanceof Map<?, ?> config)
                || !(config.get("Labels") instanceof Map<?, ?> labels)
                || !Objects.equals(i.get("composeProject"), labels.get("com.docker.compose.project"))
                || !Objects.equals(i.get("path"), labels.get("com.docker.compose.project.working_dir"))
                || !service.equals(labels.get("com.docker.compose.service")))
            throw new IllegalStateException("内置 MySQL 容器归属与已接入实例不一致。");
        if (!(actual.get("State") instanceof Map<?, ?> state) || !(state.get("Running") instanceof Boolean running))
            throw new IllegalStateException("无法确认内置 MySQL 容器的运行状态。");
        boolean stable = Boolean.FALSE.equals(state.get("Restarting")) && Boolean.FALSE.equals(state.get("Paused"))
                && Boolean.FALSE.equals(state.get("Dead"));
        String status = stable ? text(state, "Status", "") : "";
        boolean clean = !running && "exited".equals(status) && Boolean.FALSE.equals(state.get("OOMKilled"))
                && state.get("ExitCode") instanceof Number code && code.intValue() == 0;
        boolean restartDisabled = actual.get("HostConfig") instanceof Map<?, ?> settings
                && settings.get("RestartPolicy") instanceof Map<?, ?> policy && "no".equals(policy.get("Name"));
        return new DatabaseContainer(id, running, actual.get("Mounts") instanceof List<?> mounts ? mounts : List.of(),
                text(actual, "Image", ""), text(config, "Image", ""), status, clean, restartDisabled,
                text(state, "StartedAt", ""));
    }

    // The managed-local agent repeats this check at the privileged filesystem boundary.
    void requireExclusiveMysqlMount(Map<String, Object> i, Map<String, String> c, String owner) throws Exception {
        if (managedLocal(i)) return;
        String rows = host.capture(i, c, """
                set -eu
                ids=$(docker ps -aq --no-trunc)
                test -n "$ids"
                docker inspect --type container --format '{{.Id}} {{json .Mounts}}' $ids
                """);
        boolean found = false;
        Path root = Path.of(path(text(i, "path", "")));
        for (String row : rows.lines().toList()) {
            String[] fields = row.split(" ", 2);
            if (fields.length != 2 || !fields[0].matches("[a-f0-9]{64}"))
                throw new IllegalStateException("无法核对容器的 MySQL 目录挂载。");
            if (owner.equals(fields[0])) {
                found = true;
                continue;
            }
            var mounts = json.readTree(fields[1]);
            if (!mounts.isArray() && !mounts.isNull()) throw new IllegalStateException("无法核对容器的 MySQL 目录挂载。");
            for (var mount : mounts) {
                if (!"bind".equals(mount.path("Type").asText())) continue;
                Path source = Path.of(mount.path("Source").asText()).normalize();
                if (!source.isAbsolute()) throw new IllegalStateException("无法核对容器的 MySQL 目录挂载。");
                for (Path data : List.of(root.resolve("data/mysql"), root.resolve(".ops-v2-patch")))
                    if (source.startsWith(data) || data.startsWith(source))
                        throw new IllegalStateException("其他容器仍挂载 MySQL 数据或回退目录，请解除占用后重试。");
            }
        }
        if (!found) throw new IllegalStateException("内置 MySQL 容器已变化，请重新核对。");
    }

    public boolean startExisting(Map<String, Object> i, Map<String, String> c, Consumer<String> log)
            throws Exception {
        String app = text(i, "applicationService", "");
        if (app.isBlank()) throw new IllegalArgumentException("尚未识别应用服务");
        String start = command(i) + " start ";
        boolean enterprise = isManagedEnterprise(i);
        boolean guarded;
        try {
            if (enterprise) startEnterpriseDependencies(i, c, start, log);
            host.run(i, c, start + quote(app), line -> {});
            String id = containerId(i, c, app);
            if (id.isBlank()) throw new IllegalStateException("应用未启动");
            var current = container(i, c, id);
            if (!Boolean.TRUE.equals(((Map<?, ?>) current.get("State")).get("Running")))
                throw new IllegalStateException("应用未启动");
            guarded = hasGuard(current);
            if (guarded) awaitGuard(i, c, log, enterprise);
            if (enterprise) awaitEnterprise(i, c, false, log);
            managedBoot(i, c, false, log);
        } catch (Exception failure) {
            stopAfterFailedStart(i, c, log, failure);
            throw failure;
        }
        log.accept("已启动原有应用容器。");
        return guarded;
    }

    // A managed guard is a file bind. A stopped container picks up the replacement
    // on start, without rebuilding the application or changing vendor Compose.
    void refreshStoppedGuard(Map<String, Object> i, Map<String, String> c, Consumer<String> log) throws Exception {
        String id = containerId(i, c, text(i, "applicationService", ""));
        if (id.isBlank()) return;
        var current = container(i, c, id);
        if (!hasGuard(current)) return;
        String root = path(text(i, "path", ""));
        var mounts = (List<?>) current.get("Mounts");
        if (!(current.get("State") instanceof Map<?, ?> state) || !Boolean.FALSE.equals(state.get("Running"))
                || mounts.stream().noneMatch(item -> item instanceof Map<?, ?> mount
                        && "/opt/apps/deops-isolation-guard.jar".equals(mount.get("Destination"))
                        && "bind".equals(mount.get("Type")) && Boolean.FALSE.equals(mount.get("RW"))
                        && (root + "/.ops-runtime/guard.jar").equals(mount.get("Source"))))
            throw new IllegalStateException("无法确认已停止应用的保护组件挂载，请重新验证连接。");
        var volumes = mounts.stream().filter(Map.class::isInstance).map(Map.class::cast)
                .filter(m -> (root + "/data").equals(m.get("Source")) && "bind".equals(m.get("Type")))
                .map(m -> Map.of("source", root + "/data", "type", "bind", "target", String.valueOf(m.get("Destination")))).toList();
        String jar = quote(root + "/.ops-runtime/guard.jar");
        host.run(i, c, "test ! -L " + jar + " && { test ! -e " + jar + " || test -f " + jar + "; }", line -> {});
        log.accept("更新已安装的自动任务保护组件。");
        installGuard(i, c, new LinkedHashMap<>(), Map.of("volumes", volumes));
    }

    private static boolean hasGuard(Map<String, Object> current) {
        return current.get("Mounts") instanceof List<?> mounts && mounts.stream()
                .anyMatch(value -> value instanceof Map<?, ?> mount
                        && "/opt/apps/deops-isolation-guard.jar".equals(mount.get("Destination")));
    }

    public void startGuarded(Map<String, Object> i, Map<String, String> c, Consumer<String> log) throws Exception {
        startGuarded(i, c, log, true);
    }

    @SuppressWarnings("unchecked")
    void startGuarded(Map<String, Object> i, Map<String, String> c, Consumer<String> log, boolean resumeBoot) throws Exception {
        if (!supportedDeployment(i) && !managedExternal(i))
            throw new IllegalArgumentException(deploymentIssue(i));
        var cfg = config(i, c);
        boolean vendor = isVendorEnterprise(i);
        boolean enterprise = isManagedEnterprise(i);
        var services = vendor ? vendorServices(i, cfg) : (Map<String, Object>) cfg.get("services");
        String app = text(i, "applicationService", "");
        var extra = auxiliaryServices(services, app, text(i, "databaseService", ""), enterprise);
        if (!extra.isEmpty() && (!extra.equals(i.get("auxiliaryServices")) || !independentServices(services, extra)))
            throw new IllegalArgumentException("额外服务的依赖已变化，请重新验证连接。");
        if (!(services.get(app) instanceof Map<?, ?> application)
                || !String.valueOf(services.size()).equals(text(i, "serviceCount", "")))
            throw new IllegalStateException("Compose 服务组成已变化，请重新识别实例。");
        if (enterprise) {
            if (!vendor) {
                if (!managedEnterprise(services, (Map<String, Object>) application))
                    throw new IllegalArgumentException("企业版服务组成已变化，请重新识别实例。");
                for (String name : ENTERPRISE_SUPPORT) requireEnterpriseService(name, (Map<String, Object>) services.get(name));
                requireEnterpriseService(app, (Map<String, Object>) application);
            }
            gatewayBusinessPort(i, services);
        }
        if (!enterprise) {
            var port = publishedBusinessPort(application.get("ports") instanceof List<?> ports ? ports : List.of(), "8100", false);
            if (!text(i, "port", "").equals(text(port, "published", "")))
                throw new IllegalStateException("应用业务端口与已确认的目标端口不一致。");
        }
        if (usesPrivateMysql(i)) privateMysqlAddress(i, c);
        log.accept("配置自动任务保护，核对原有网络和端口映射。");
        Map<String, Object> guard = new LinkedHashMap<>();
        guard.put("environment", Map.of("QUARTZ_ENABLED", "true", "SPRING_QUARTZ_AUTO_STARTUP", "false"));
        installGuard(i, c, guard, application);
        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put(app, guard);
        if (vendor && HostCommands.managedLocal(i))
            overrides.put("api", Map.of("privileged", false, "ipc", "private"));
        writeOverride(i, c, ".ops-compose-guard.yml",
                json.writeValueAsString(literalConfig(Map.of("services", overrides))));
        String command = command(i) + " -f .ops-compose-guard.yml";
        verifyGuardConfig(i, c, command, cfg, services);
        String up = command + " up -d --pull never --no-deps ";
        try {
            if (enterprise) startEnterpriseDependencies(i, c, up, log);
            log.accept("启动 DataEase，等待应用和自动任务保护组件就绪。");
            host.run(i, c, up + quote(app), line -> {});
            String id = containerId(i, c, app);
            var actual = container(i, c, id);
            if (!Boolean.TRUE.equals(mapState(actual).get("Running")))
                throw stoppedApplication(i, c, id, actual);
            if (!hasGuard(actual) || !(actual.get("Config") instanceof Map<?, ?> config)
                    || !(config.get("Env") instanceof List<?> env)
                    || !env.contains("QUARTZ_ENABLED=true") || !env.contains("SPRING_QUARTZ_AUTO_STARTUP=false"))
                throw new IllegalStateException("自动任务保护配置未生效。");
            awaitGuard(i, c, log, enterprise);
            if (enterprise) awaitEnterprise(i, c, false, log);
            var entry = enterprise ? container(i, c, containerId(i, c, "apisix")) : actual;
            requireBusinessPort(i, entry);
            verifyProxy(i, c);
            // Existing dectl wrappers installed by older versions expect this marker.
            if (vendor && !Boolean.TRUE.equals(i.get("nativeInstallation"))) {
                String home = path(text(i, "path", ""));
                host.run(i, c, "if grep -Fq '.ops-runtime/cli-open' " + quote(home + "/bin/dectl")
                        + "; then umask 077; touch -- " + quote(home + "/.ops-runtime/cli-open") + "; fi", line -> {});
            }
            if (resumeBoot) managedBoot(i, c, false, log);
            log.accept("已核对业务端口 " + text(i, "port", "") + "，自动任务保持暂停。");
        } catch (Exception failure) {
            stopAfterFailedStart(i, c, log, failure);
            throw failure;
        }
    }

    String businessAddress(Map<String, Object> instance, Map<String, String> credentials) throws Exception {
        String service = isManagedEnterprise(instance) ? "apisix" : text(instance, "applicationService", "");
        String label = isManagedEnterprise(instance) ? "APISIX 网关" : "DataEase 应用";
        String id = containerId(instance, credentials, service);
        if (id.isBlank()) throw new IllegalStateException("未找到" + label + "容器，请检查 Compose 服务。");
        var entry = container(instance, credentials, id);
        var state = mapState(entry);
        if (!Boolean.TRUE.equals(state.get("Running")) || Boolean.TRUE.equals(state.get("Paused"))
                || Boolean.TRUE.equals(state.get("Restarting"))) {
            String status = Boolean.TRUE.equals(state.get("Paused")) ? "已暂停"
                    : Boolean.TRUE.equals(state.get("Restarting")) ? "正在重启" : "未运行";
            throw new IllegalStateException(label + status + "，端口 " + text(instance, "port", "")
                    + " 不可用。请检查 " + service + " 容器日志并恢复服务。");
        }
        return requireBusinessPort(instance, entry);
    }

    private static String requireBusinessPort(Map<String, Object> instance, Map<?, ?> entry) {
        if (Boolean.TRUE.equals(instance.get("businessProxy"))) return "127.0.0.1";
        String address = entry.get("NetworkSettings") instanceof Map<?, ?> settings
                && settings.get("Ports") instanceof Map<?, ?> ports ? publishedAddress(instance, ports) : null;
        if (address == null)
            throw new IllegalStateException((isManagedEnterprise(instance) ? "APISIX 网关" : "DataEase 应用")
                    + "未发布业务端口 " + text(instance, "port", "") + "。请核对容器端口映射后重新核验。");
        return address;
    }

    private static String publishedAddress(Map<String, Object> instance, Map<?, ?> published) {
        String application = text(instance, "applicationTargetPort", "");
        String target = isManagedEnterprise(instance) ? "9080/tcp"
                : !application.isBlank() ? application + "/tcp" : managedCommunity(instance) ? "8100/tcp" : "";
        for (var entry : published.entrySet()) {
            if (!target.isEmpty() && !target.equals(entry.getKey())) continue;
            if (!(entry.getValue() instanceof List<?> bindings)) continue;
            for (var binding : bindings) {
                if (!(binding instanceof Map<?, ?> port) || !text(instance, "port", "").equals(port.get("HostPort")))
                    continue;
                String ip = text(port, "HostIp", "");
                if (ip.isBlank() || ip.equals("0.0.0.0")) return "127.0.0.1";
                if (ip.equals("::")) return "::1";
                if (ip.matches("[0-9.]+") || (ip.contains(":") && ip.matches("[a-fA-F0-9:.]+"))) return ip;
            }
        }
        return null;
    }

    private void writeOverride(Map<String, Object> i, Map<String, String> c, String name, String yaml)
            throws Exception {
        Path local = Files.createTempFile("deops-compose-", ".yml");
        try {
            Files.writeString(local, yaml, StandardCharsets.UTF_8);
            String remote = path(text(i, "path", "")) + "/" + name;
            host.upload(i, c, local, remote);
            host.run(i, c, "chmod 600 " + quote(remote), line -> {});
        } finally {
            Files.deleteIfExists(local);
        }
    }

    private static List<String> businessPorts(Object service, String target) {
        if (!(service instanceof Map<?,?> config) || !(config.get("ports") instanceof List<?> ports))
            return List.of();
        var choices = new LinkedHashSet<String>();
        for (var item : ports) {
            if (!(item instanceof Map<?,?> port) || !"tcp".equalsIgnoreCase(text(port, "protocol", "tcp"))
                    || !target.equals(text(port, "target", ""))) continue;
            String number = text(port, "published", "");
            if (number.matches("[1-9][0-9]{0,4}") && Integer.parseInt(number) <= 65535) choices.add(number);
            else if ("8100".equals(target)) return List.of(); // An ephemeral mapping cannot be handed back.
        }
        return List.copyOf(choices);
    }

    /** Read-only cross-host recovery uses the same mapping as registration. */
    public static boolean matchesRegisteredPort(Map<String,Object> snapshot, Map<String,Object> observed) {
        String port = text(snapshot, "port", "");
        if (port.isBlank() || !port.equals(text(observed, "port", ""))) return false;
        boolean listed = observed.get("businessPorts") instanceof List<?> ports && ports.contains(port);
        if (isManagedEnterprise(observed))
            return listed || Boolean.TRUE.equals(observed.get("businessProxy"))
                    && Boolean.TRUE.equals(snapshot.get("businessProxy"));
        String actual = text(observed, "applicationTargetPort", "");
        String expected = text(snapshot, "applicationTargetPort", "");
        // Older registrations recorded only standard mappings in businessPorts.
        if (expected.isBlank() && snapshot.get("businessPorts") instanceof List<?> prior) {
            if (prior.contains(port)) expected = "8100";
            else if (listed || "8100".equals(actual)) return false;
        }
        if (actual.isBlank()) return listed && (expected.isBlank() || "8100".equals(expected));
        return (expected.isBlank() || expected.equals(actual)) && (listed || !"8100".equals(actual));
    }

    public static void requireMigrationPort(Map<String, Object> observed) {
        String port = text(observed, "port", "");
        if (port.isBlank() || !List.of(port).equals(observed.get("businessPorts")))
            throw OperationDiagnostic.failure("核对迁移端口", "检查 Compose 业务端口映射",
                    "未找到与登记端口一致的唯一业务映射。",
                    "请检查" + (isManagedEnterprise(observed) ? " APISIX 的 9080" : "应用的 8100") + " 端口映射后重新核查。");
    }

    private static Map<?, ?> publishedBusinessPort(List<?> ports, String target, boolean gateway) {
        var published = new ArrayList<Map<?, ?>>();
        for (var entry : ports) {
            if (!(entry instanceof Map<?, ?> port) || !"tcp".equalsIgnoreCase(text(port, "protocol", "tcp"))) continue;
            String number = text(port, "published", "");
            if (number.matches("[1-9][0-9]{0,4}") && Integer.parseInt(number) <= 65535) published.add(port);
        }
        var matches = published.stream().filter(port -> target.equals(text(port, "target", ""))).toList();
        if (matches.size() == 1) return matches.get(0);
        if (!gateway && published.size() == 1) return published.get(0);
        String service = gateway ? "APISIX 网关" : "DataEase 应用";
        throw OperationDiagnostic.failure("识别 DataEase 业务端口", "核对 " + service + " 的 TCP 端口映射",
                service + (matches.isEmpty() ? "未声明可用的宿主机端口" : "声明了多个宿主机端口") + "，无法确定业务入口。",
                gateway ? "请核对 .env 中的 DE_APISIX_PORT 和 docker-compose-apisix.yml 中映射到 9080 的端口，无需发布应用的 8100 端口。"
                        : "请核对应用服务的 ports 配置，确保可以确定唯一的业务端口。");
    }

    private static void gatewayBusinessPort(Map<String,Object> i, Map<?,?> services) {
        var ports = businessPorts(services.get("apisix"), "9080");
        if (ports.isEmpty() && Boolean.TRUE.equals(i.get("businessProxy"))) return;
        if (!ports.contains(text(i, "port", "")))
            throw new IllegalStateException("APISIX 业务端口与已确认的目标端口不一致。");
    }

    void verifyProxy(Map<String,Object> i, Map<String,String> credentials) throws Exception {
        if (!Boolean.TRUE.equals(i.get("businessProxy"))) return;
        var response = host.publishedLoginKey(i, credentials, "127.0.0.1", Integer.parseInt(text(i, "port", "")));
        if (response.status() != 200)
            throw new IllegalArgumentException("目标主机上的代理端口未返回 DataEase 登录接口，请核对代理转发。");
        DataEaseLogin.parseKey(json, response.body());
    }

    private void verifyGuardConfig(Map<String, Object> i, Map<String, String> c, String command,
            Map<String, Object> cfg, Map<String, Object> original) throws Exception {
        var merged = runtimeConfig(json.readValue(host.capture(i, c, command + " config --format json"), Map.class));
        if (!(merged instanceof Map<?, ?> config) || !(config.get("services") instanceof Map<?, ?> services)
                || !original.keySet().equals(services.keySet())
                || !Objects.equals(cfg.get("networks"), config.get("networks")))
            throw new IllegalStateException("添加自动任务保护后，Compose 网络或服务清单有变化，已取消启动。");
        if (!(services.get(text(i, "applicationService", "")) instanceof Map<?, ?> app)
                || !(app.get("environment") instanceof Map<?, ?> env)
                || !"true".equals(env.get("QUARTZ_ENABLED"))
                || !"false".equals(env.get("SPRING_QUARTZ_AUTO_STARTUP"))
                || !(app.get("volumes") instanceof List<?> mounts)
                || mounts.stream().noneMatch(volume -> volume instanceof Map<?, ?> mount
                        && "/opt/apps/deops-isolation-guard.jar".equals(mount.get("target"))
                        && (path(text(i, "path", "")) + "/.ops-runtime/guard.jar").equals(mount.get("source"))
                        && Boolean.TRUE.equals(mount.get("read_only"))))
            throw new IllegalStateException("未能确认自动任务保护配置，已取消启动。");
        for (var name : original.keySet()) {
            if (!(original.get(name) instanceof Map<?, ?> before) || !(services.get(name) instanceof Map<?, ?> after))
                throw new IllegalStateException("无法核对 Compose 服务配置。");
            for (String key : List.of("ports", "networks", "network_mode", "expose"))
                if (!Objects.equals(before.get(key), after.get(key)))
                    throw new IllegalStateException("服务 " + name + " 的 " + key + " 配置有变化，已取消启动。");
            if (!Objects.equals(javaToolOptions(before), javaToolOptions(after)))
                throw new IllegalStateException("服务 " + name + " 的 JAVA_TOOL_OPTIONS 有变化，已取消启动。");
        }
    }

    private static Object javaToolOptions(Map<?, ?> service) {
        return service.get("environment") instanceof Map<?, ?> env ? env.get("JAVA_TOOL_OPTIONS") : null;
    }

    private void installGuard(Map<String, Object> i, Map<String, String> c,
            Map<String, Object> guard, Map<?, ?> application) throws Exception {
        String directory = path(text(i, "path", "")) + "/.ops-runtime";
        host.run(i, c, "umask 077; test ! -L " + quote(directory) + " && mkdir -p " + quote(directory), line -> {});
        Path temporary = Files.createTempFile("deops-guard-", ".jar");
        try {
            try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(temporary))) {
                output.putNextEntry(new JarEntry("META-INF/spring.factories"));
                output.write(("org.springframework.context.ApplicationContextInitializer="
                        + ApplicationIsolationGuard.class.getName() + "\n").getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
                List<Class<?>> guardClasses = new ArrayList<>(List.of(ApplicationIsolationGuard.class));
                guardClasses.addAll(List.of(ApplicationIsolationGuard.class.getDeclaredClasses()));
                for (Class<?> type : guardClasses) {
                    String name = type.getName().replace('.', '/') + ".class";
                    try (InputStream input = type.getResourceAsStream("/" + name)) {
                        if (input == null) throw new IllegalStateException("自动任务保护组件缺失");
                        output.putNextEntry(new JarEntry(name));
                        input.transferTo(output);
                        output.closeEntry();
                    }
                }
            }
            String staged = directory + "/guard-" + UUID.randomUUID() + ".tmp";
            host.upload(i, c, temporary, staged);
            host.run(i, c, "chmod 644 " + quote(staged) + " && mv -fT "
                    + quote(staged) + " " + quote(directory + "/guard.jar"), line -> {});
        } finally { Files.deleteIfExists(temporary); }
        List<Object> volumes = new ArrayList<>();
        if (application.get("volumes") instanceof List<?> existing) volumes.addAll(existing);
        String home = text(i, "version", "").matches("v?2\\..*")
                ? "/opt/dataease2.0" : "/opt/dataease3.0";
        // Avoid nested file mounts below the data bind: Docker creates empty placeholders there.
        // Such placeholders can enter resource backups and break a later classpath scan.
        boolean driverBound = !isVendorEnterprise(i) && volumes.stream().anyMatch(value -> value instanceof Map<?, ?> mount
                && "bind".equals(mount.get("type"))
                && (home + "/data").equals(mount.get("target"))
                && (path(text(i, "path", "")) + "/data").equals(mount.get("source")));
        if (driverBound) {
            String driver = path(text(i, "path", "")) + "/data/driver";
            String copy = driver + "/deops-isolation-guard-" + UUID.randomUUID() + ".tmp";
            host.run(i, c, "test ! -L " + quote(path(text(i, "path", "")) + "/data")
                    + " && test ! -L " + quote(driver) + " && mkdir -p " + quote(driver)
                    + " && cp " + quote(directory + "/guard.jar") + " " + quote(copy) + " && mv -fT "
                    + quote(copy) + " "
                    + quote(driver + "/deops-isolation-guard.jar"), line -> {});
        }
        guard.put("volumes", List.of(Map.of("type", "bind", "source", directory + "/guard.jar",
                "target", "/opt/apps/deops-isolation-guard.jar", "read_only", true)));
    }

    private static void requireEnterpriseService(String name, Map<String, Object> service) {
        if (Boolean.TRUE.equals(service.get("privileged"))
                || List.of("network_mode", "pid", "ipc", "cap_add", "devices", "links",
                        "external_links", "extra_hosts", "extends", "build")
                        .stream().anyMatch(service::containsKey))
            throw new IllegalArgumentException("企业版服务 " + name + " 的权限或网络配置超出受管范围。");
    }

    private void startEnterpriseDependencies(Map<String, Object> i, Map<String, String> c,
            String start, Consumer<String> log) throws Exception {
        startEnterpriseDependencies(i, c, start, log, Map.of());
    }

    private void startEnterpriseDependencies(Map<String, Object> i, Map<String, String> c,
            String start, Consumer<String> log, Map<String, Boolean> running) throws Exception {
        var dependencies = List.of("etcd", "api", "task-actuator").stream()
                .filter(name -> !Boolean.TRUE.equals(running.get(name))).toList();
        if (!dependencies.isEmpty()) {
            log.accept("启动配套服务：" + String.join("、", dependencies));
            host.run(i, c, start + String.join(" ", dependencies), line -> {});
        }
        log.accept("等待容器间可以访问 etcd。");
        String etcd = containerId(i, c, "etcd");
        String api = containerId(i, c, "api");
        if (etcd.isBlank() || api.isBlank())
            throw new IllegalStateException("找不到 etcd 或截图服务容器，无法检查网关连接。");
        // Bitnami starts a temporary server that can pass both health checks before
        // being shut down. Wait until its entrypoint has exec'd the final etcd.
        var etcdContainer = container(i, c, etcd);
        boolean bitnami = text(etcdContainer, "Path", "").startsWith("/opt/bitnami/");
        String probe = "docker exec " + quote(api)
                + " curl -sS --max-time 4 -o /dev/null -w '%{http_code}' http://apisix-etcd:2379/version";
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(1);
        while (System.nanoTime() < deadline) {
            if ((!bitnami || "etcd".equals(probeService(i, c, "docker exec " + quote(etcd) + " cat /proc/1/comm")))
                    && "200".equals(probeService(i, c, probe)) && etcdReady(i, c, etcd)) {
                if (Boolean.TRUE.equals(running.get("apisix"))) {
                    awaitEnterprise(i, c, true, log);
                    return;
                }
                log.accept("etcd 已就绪，启动 APISIX 网关。");
                var ids = serviceContainerIds(i, c, List.of("apisix"));
                if (!ids.isEmpty() && needsGatewayRecreation(i, ids.get(0), container(i, c, ids.get(0)), etcdContainer)) {
                    log.accept("APISIX 容器已丢失网络连接，按原 Compose 配置重建网关。");
                    String up = start.endsWith(" start ") ? command(i) + " up -d --pull never --no-deps " : start;
                    host.run(i, c, up + "--force-recreate apisix", line -> {});
                } else {
                    host.run(i, c, start + "apisix", line -> {});
                }
                awaitEnterprise(i, c, true, log);
                return;
            }
            Thread.sleep(1000);
        }
        throw new OperationDiagnostic("启动 APISIX 网关", "etcd 在 60 秒内未就绪，网关未启动。",
                "请检查 etcd 日志和容器到 apisix-etcd:2379 的连接。", "").readinessFailure();
    }

    // A failed published-port bind can strip the Docker endpoint. Compose start/up
    // then reuses the disconnected container and APISIX cannot resolve apisix-etcd.
    private static boolean disconnectedGateway(Map<String, Object> gateway) {
        return gateway.get("NetworkSettings") instanceof Map<?, ?> settings
                && settings.get("Networks") instanceof Map<?, ?> networks && networks.isEmpty()
                && gateway.get("HostConfig") instanceof Map<?, ?> hostConfig
                && hostConfig.get("NetworkMode") instanceof String network && !network.isBlank()
                && !Set.of("none", "bridge", "host", "default").contains(network);
    }

    static boolean needsGatewayRecreation(Map<String, Object> instance, String id,
            Map<String, Object> gateway, Map<String, Object> etcd) {
        if (!disconnectedGateway(gateway)) return false;
        if (!id.equals(gateway.get("Id")) || !Boolean.FALSE.equals(mapState(gateway).get("Running"))
                || !(gateway.get("Config") instanceof Map<?, ?> config)
                || !(config.get("Labels") instanceof Map<?, ?> labels)
                || !Objects.equals(instance.get("composeProject"), labels.get("com.docker.compose.project"))
                || !Objects.equals(instance.get("path"), labels.get("com.docker.compose.project.working_dir"))
                || !"apisix".equals(labels.get("com.docker.compose.service"))
                || !(gateway.get("Mounts") instanceof List<?> mounts)
                || mounts.stream().anyMatch(m -> !(m instanceof Map<?, ?> mount) || !"bind".equals(mount.get("Type")))
                || !(etcd.get("NetworkSettings") instanceof Map<?, ?> settings)
                || !(settings.get("Networks") instanceof Map<?, ?> networks)
                || !networks.containsKey(((Map<?, ?>) gateway.get("HostConfig")).get("NetworkMode"))) {
            throw new OperationDiagnostic("启动 APISIX 网关", "网关已脱离容器网络，无法安全重建。",
                    "请检查网关容器归属、挂载和 etcd 所在的 Compose 网络。", "").readinessFailure();
        }
        return true;
    }

    private boolean etcdReady(Map<String, Object> i, Map<String, String> c, String id) throws Exception {
        return "ready".equals(probeService(i, c, "docker exec " + quote(id)
                + " etcdctl endpoint health >/dev/null && printf ready"));
    }

    // A starting service can be probed again. Retrying a denied Docker request
    // would just hide the agent's explanation behind a readiness timeout.
    private String probeService(Map<String, Object> i, Map<String, String> c, String command) throws Exception {
        try {
            return host.capture(i, c, command);
        } catch (CommandFailure failure) {
            if (failure.hostRefused()) throw failure;
            return "";
        }
    }

    private void awaitEnterprise(Map<String, Object> i, Map<String, String> c, boolean dependenciesOnly,
            Consumer<String> log) throws Exception {
        long started = System.nanoTime();
        long deadline = started + java.util.concurrent.TimeUnit.MINUTES.toNanos(2);
        long nextReport = 0;
        int attempts = 0;
        Exception last = null;
        do {
            try {
                attempts++;
                verifyEnterprise(i, c, dependenciesOnly);
                return;
            } catch (IllegalStateException | IllegalArgumentException notReady) {
                if (OperationDiagnostic.completedReadinessProbe(notReady) || uncertainCompletion(notReady)) throw notReady;
                if (notReady instanceof CommandFailure failure && failure.hostRefused()) throw failure;
                last = notReady;
                long seconds = java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started);
                if (seconds >= nextReport) {
                    log.accept("第 " + attempts + " 次核验，已等待 " + seconds + " 秒 · "
                            + (dependenciesOnly ? "等待企业版配套服务就绪" : "等待企业版配套服务和网关首页响应"));
                    nextReport = seconds + 15;
                }
                Thread.sleep(1500);
            }
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException(last.getMessage(), last);
    }

    void verifyEnterprise(Map<String, Object> i, Map<String, String> c, boolean dependenciesOnly) throws Exception {
        if (!isManagedEnterprise(i)) return;
        Map<String, String> ids = new LinkedHashMap<>();
        for (String service : ENTERPRISE_SUPPORT) {
            String id = containerId(i, c, service);
            Map<String, Object> actual = id.isBlank() ? Map.of() : container(i, c, id);
            var state = mapState(actual);
            if ("apisix".equals(service)) {
                if (disconnectedGateway(actual))
                    throw new OperationDiagnostic("核对 APISIX 网关", "网关未连接容器网络，无法访问 etcd。",
                            "请确认网关端口未被占用，再重新启动实例。", "").readinessFailure();
                checkGatewayExit(state);
            }
            if (!Boolean.TRUE.equals(state.get("Running")) || Boolean.TRUE.equals(state.get("Restarting")))
                throw new IllegalStateException(enterpriseLabel(service) + "未运行，请查看容器启动日志。");
            ids.put(service, id);
        }
        if (!etcdReady(i, c, ids.get("etcd")))
            throw new IllegalStateException("企业版 etcd 未通过健康检查。");
        String api = "docker exec " + quote(ids.get("api")) + " curl -sS --max-time 4 -o /dev/null ";
        String result = probeService(i, c, api + "-w '%{http_code}' http://127.0.0.1:3000/health");
        if (!result.equals("200")) throw new IllegalStateException("企业版截图服务未通过健康检查。");
        result = probeService(i, c, api + "-w '%{http_code}' http://sync-task-actuator:9001/");
        if (!result.matches("[234][0-9]{2}")) throw new IllegalStateException("企业版同步执行器尚未响应。");
        result = probeService(i, c, api + "-w '%{http_code}' http://apisix:"
                + (dependenciesOnly ? "9180/apisix/admin/routes" : "9080/"));
        if (dependenciesOnly ? !result.matches("200|401|403") : !result.matches("[23][0-9]{2}"))
            throw new IllegalStateException(dependenciesOnly ? "企业版 APISIX 管理服务尚未就绪。"
                    : "企业版 APISIX 未能转发 DataEase 首页，请检查网关路由。");
    }

    private static String enterpriseLabel(String service) {
        return switch (service) {
            case "api" -> "截图服务（api）";
            case "task-actuator" -> "同步执行器（task-actuator）";
            case "apisix" -> "网关（APISIX）";
            default -> "etcd 服务";
        };
    }

    public void verifyGuard(Map<String, Object> i, Map<String, String> c) throws Exception {
        try (var transport = guardTransport(i, c)) {
            var probe = readGuard(i, c, transport);
            if (!probe.ready()) throw probe.diagnostic("容器内应用端口 " + transport.port()).asFailure();
        }
    }

    private GuardProbe readGuard(Map<String, Object> i, Map<String, String> c, ContainerApplicationHttp transport)
            throws Exception {
        try {
            return GuardProbe.read(transport.probeGuard(), json);
        } catch (CommandFailure failure) {
            throw guardCommandFailure(i, c, transport.containerId(), failure);
        }
    }

    private ContainerApplicationHttp guardTransport(Map<String, Object> i, Map<String, String> c) throws Exception {
        String id = containerId(i, c, text(i, "applicationService", ""));
        if (id.isBlank()) throw OperationDiagnostic.failure("应用启动核验", "查询 Compose 应用服务",
                "没有找到 DataEase 应用容器。", "检查目标环境的 Compose 服务和容器创建记录。");
        // docker exec on an exited container only tells us that the probe itself could not run.
        var actual = container(i, c, id);
        if (!Boolean.TRUE.equals(mapState(actual).get("Running")))
            throw stoppedApplication(i, c, id, actual);
        try {
            return new ContainerApplicationHttp(host, i, c, id, config(i, c));
        } catch (CommandFailure failure) {
            throw guardCommandFailure(i, c, id, failure);
        }
    }

    private static Map<?, ?> mapState(Map<String, Object> container) {
        return container.get("State") instanceof Map<?, ?> state ? state : Map.of();
    }

    private Exception guardCommandFailure(Map<String, Object> i, Map<String, String> c,
            String id, CommandFailure failure) throws InterruptedException {
        if (uncertainCompletion(failure)) return failure;
        try {
            var latest = container(i, c, id);
            if (Boolean.FALSE.equals(mapState(latest).get("Running")) || Boolean.TRUE.equals(mapState(latest).get("Restarting")))
                return stoppedApplication(i, c, id, latest);
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception unavailable) {
            // The original command result is more useful than a failed secondary inspection.
        }
        return failure;
    }

    private IllegalStateException stoppedApplication(Map<String, Object> i, Map<String, String> c,
            String id, Map<String, Object> container) throws InterruptedException {
        Map<?, ?> state = mapState(container);
        return GuardProbe.stopped(state).withStartupLogs(host, i, c, id, state,
                GuardProbe.containerStatus(container) + "。").asFailure();
    }

    private static void checkGatewayExit(Map<?, ?> state) {
        if (Boolean.TRUE.equals(state.get("Restarting"))
                || !Set.of("exited", "dead").contains(text(state, "Status", ""))) return;
        String cause = Boolean.TRUE.equals(state.get("OOMKilled")) ? "内存不足，容器被系统终止"
                : "容器已退出，退出码 " + text(state, "ExitCode", "未知");
        throw new OperationDiagnostic("核对 APISIX 网关", cause + "。",
                "请检查网关容器日志、内存和 etcd 连接。", "").readinessFailure();
    }

    // Check the gateway in the same round trip as the application. A terminal
    // gateway failure must not wait for Spring Boot's startup timeout.
    private Map<String, Object> startupState(Map<String, Object> i, Map<String, String> c,
            String appId, boolean gateway) throws Exception {
        String app = text(i, "applicationService", "");
        var ids = serviceContainerIds(i, c, gateway ? List.of(app, "apisix") : List.of(app));
        if (!ids.contains(appId))
            throw OperationDiagnostic.failure("应用启动核验", "核对 Compose 应用容器",
                    "探测期间应用容器已被替换或移除。", "核对目标主机上的容器重建记录和其他部署操作。");
        if (!gateway) return container(i, c, appId);
        if (ids.size() != 2)
            throw new IllegalStateException("启动期间未找到 APISIX 网关容器，请检查 Compose 服务。");
        String format = "{\"Id\":{{json .Id}},\"RestartCount\":{{.RestartCount}},\"State\":{{json .State}},"
                + "\"Service\":{{json (index .Config.Labels \"com.docker.compose.service\")}}}";
        String output = OperationDiagnostic.at("核对应用和 APISIX 网关", "读取容器运行状态", () ->
                host.capture(i, c, "docker inspect --type container --format " + quote(format) + " " + String.join(" ", ids)));
        Map<String, Object> application = null;
        Map<?, ?> gatewayState = Map.of();
        for (String line : output.lines().toList()) {
            Map<String, Object> row = json.readValue(line, new TypeReference<>() {});
            String id = text(row, "Id", "");
            if (appId.equals(id) && app.equals(row.get("Service"))) application = row;
            else if (ids.contains(id) && !appId.equals(id) && "apisix".equals(row.get("Service"))) gatewayState = mapState(row);
        }
        if (application == null || gatewayState.isEmpty())
            throw new IllegalStateException("应用或网关容器与 Compose 服务不一致，请核对实际部署。");
        checkGatewayExit(gatewayState);
        return application;
    }

    private void awaitGuard(Map<String, Object> i, Map<String, String> c, Consumer<String> log,
            boolean gateway) throws Exception {
        long start = System.nanoTime();
        long lastReport = -15;
        int attempts = 0;
        log.accept("等待应用启动和调度保护生效，最多等待 " + startupTimeout + " 秒。");
        GuardProbe previous = null;
        try (var transport = guardTransport(i, c)) {
            while (true) {
                String id = transport.containerId();
                var actual = startupState(i, c, id, gateway);
                if (!(actual.get("State") instanceof Map<?, ?> state) || !Boolean.TRUE.equals(state.get("Running")))
                    throw stoppedApplication(i, c, id, actual);
                GuardProbe probe = readGuard(i, c, transport);
                long seconds = java.util.concurrent.TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
                String elapsed = "第 " + (++attempts) + " 次核验，已等待 " + seconds + " 秒";
                boolean changed = !probe.equals(previous);
                if (changed || seconds - lastReport >= 15) {
                    log.accept(probe.startupProgress(elapsed, transport.port(), changed));
                    previous = probe;
                    lastReport = seconds;
                }
                if (probe.ready()) {
                    if (!probe.advice().isBlank()) log.accept(probe.advice());
                    return;
                }
                if (seconds >= startupTimeout) {
                    var diagnostic = probe.timeout(transport.port()).withStartupLogs(host, i, c, id, state,
                            "容器内端口 " + transport.port() + "，" + elapsed + "。" + GuardProbe.containerStatus(actual) + "。");
                    throw diagnostic.readinessFailure();
                }
                Thread.sleep(1000);
            }
        }
    }

    private static String first(Map<String, String> m, String... keys) {
        for (String key : keys) {
            String value = m.get(key);
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    /** Compose interpolates values even in JSON; resolved runtime values must stay literal. */
    public static Object literalConfig(Object value) {
        if (value instanceof String text) return text.replace("$", "$$");
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> escaped = new LinkedHashMap<>();
            map.forEach((key, item) -> escaped.put(String.valueOf(key), literalConfig(item)));
            return escaped;
        }
        if (value instanceof List<?> list)
            return list.stream().map(ComposeManager::literalConfig).toList();
        return value;
    }

    /** `compose config` escapes literal dollar signs so its output can be used as Compose input. */
    public static Object runtimeConfig(Object value) {
        if (value instanceof String text) return text.replace("$$", "$");
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> runtime = new LinkedHashMap<>();
            map.forEach((key, item) -> runtime.put(String.valueOf(key), runtimeConfig(item)));
            return runtime;
        }
        if (value instanceof List<?> list)
            return list.stream().map(ComposeManager::runtimeConfig).toList();
        return value;
    }

    private static String unquote(String v) {
        return v.length() > 1
                        && (v.startsWith("\"") && v.endsWith("\"")
                                || v.startsWith("'") && v.endsWith("'"))
                ? v.substring(1, v.length() - 1)
                : v;
    }

    private static String resolve(String value, Map<String, String> env) {
        if (value == null) return null;
        var matcher =
                java.util.regex.Pattern.compile("\\$\\{([^}:]+)(?::([^}]*))?}").matcher(value);
        StringBuffer b = new StringBuffer();
        while (matcher.find()) {
            String replacement = env.getOrDefault(matcher.group(1), matcher.group(2));
            if (replacement == null) return null;
            matcher.appendReplacement(b, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(b);
        return b.toString();
    }

    private static void flatten(Map<?, ?> map, String prefix, Map<String, String> target) {
        for (var e : map.entrySet()) {
            String key = prefix.isEmpty() ? String.valueOf(e.getKey()) : prefix + "." + e.getKey();
            if (e.getValue() instanceof Map<?, ?> m) flatten(m, key, target);
            else if (e.getValue() != null) target.put(key, String.valueOf(e.getValue()));
        }
    }
}
