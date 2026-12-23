package com.dataease.migration.operations.exec;

import static com.dataease.migration.operations.exec.HostCommands.*;

import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.operations.media.ArchiveSupport;
import com.dataease.migration.operations.media.DataEaseOfflinePackage;
import com.dataease.migration.operations.media.MediaService;
import com.dataease.migration.service.CommandFailure;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** First installation only. All package scripts run from a private, disposable working copy. */
final class VendorInstaller {
    static final String STAGE = "准备原厂安装脚本和配置";
    static final String RUN = "执行原厂安装脚本";
    private static final String SYNC = "dataease/bin/sync-auth.sh";
    private static final String UNIT = "docker/service/docker.service";
    private static final Properties SCRIPTS = scripts();
    private static final List<String> NOTICES = List.of("LICENSE", "COPYING", "THIRD-PARTY-NOTICES");
    private final HostCommands host;

    VendorInstaller(HostCommands host) {
        this.host = host;
    }

    private static Properties scripts() {
        var allowed = new Properties();
        try (var input = VendorInstaller.class.getResourceAsStream("/operations/installer-scripts.properties")) {
            allowed.load(Objects.requireNonNull(input));
            return allowed;
        } catch (IOException e) {
            throw new IllegalStateException("无法读取原厂脚本校验清单。", e);
        }
    }

    static boolean ordinary(Map<String, Object> target) {
        return Boolean.TRUE.equals(target.get("checkVendorInstall"))
                && !target.containsKey("sameHostSourceProject")
                && !Boolean.TRUE.equals(target.get("independentInstall"))
                && !target.containsKey("peerProject") && !Boolean.TRUE.equals(target.get("freshRestoreTarget"));
    }

    private static String standard(Map<String, Object> pkg) {
        return text(pkg, "version", "").startsWith("v2.") ? "dataease2.0" : "dataease3.0";
    }

    static void checkMedia(Map<String, Object> pkg, OfflineDockerRuntime.Mode mode) throws Exception {
        var root = Path.of(text(pkg, "contentRoot", ""));
        String key = standard(pkg).equals("dataease2.0") ? "2." : "3.";
        if (!(pkg.get("files") instanceof Map<?, ?> files) || !files.containsKey("install.sh"))
            throw new IllegalArgumentException("缺少原厂 install.sh，请选择完整的 DataEase 离线安装包。");
        String digest = MediaService.packageFileDigest(pkg, "install.sh");
        String sync = SCRIPTS.getProperty(key + digest);
        if (sync == null || !digest.equals(ArchiveSupport.sha256(MediaService.safeChild(root, "install.sh"))))
            throw new IllegalArgumentException("此包的 install.sh 与已核验的原厂脚本不匹配。请换用完整原厂包，或手工安装后接入。");
        if (!"-".equals(sync) && (!files.containsKey(SYNC) || !sync.equals(MediaService.packageFileDigest(pkg, SYNC))
                || !sync.equals(ArchiveSupport.sha256(MediaService.safeChild(root, SYNC)))))
            throw new IllegalArgumentException("同步鉴权脚本缺失或与原厂版本不符，请更换完整离线包。");
        if (Files.readString(root.resolve("install.sh")).contains("for notice in LICENSE COPYING THIRD-PARTY-NOTICES")
                && !files.keySet().containsAll(NOTICES))
            throw new IllegalArgumentException("此版本缺少随包分发的许可文件，请使用完整离线包。");
        if (!files.containsKey("install.conf") || !Set.of("enterprise", "community").contains(text(pkg, "edition", "")))
            throw new IllegalArgumentException("原厂安装配置缺失或无法确认安装版本。");
        if ((mode == OfflineDockerRuntime.Mode.INSTALL || mode == OfflineDockerRuntime.Mode.COMPOSE)
                && !hasDockerFiles(files, mode))
            throw new IllegalArgumentException("离线包缺少 Docker 或 Compose 运行文件，请选择完整的原厂离线包。");
        if (mode == OfflineDockerRuntime.Mode.INSTALL) {
            if (!files.containsKey(UNIT) || !Boolean.TRUE.equals(pkg.get("bundledDocker")))
                throw new IllegalArgumentException("缺少离线 Docker 服务配置或运行文件，请使用包含 Docker 的完整离线包。");
            validateUnit(MediaService.safeChild(root, UNIT));
        }
    }

    private static boolean hasDockerFiles(Map<?, ?> files, OfflineDockerRuntime.Mode mode) {
        return (mode == OfflineDockerRuntime.Mode.INSTALL ? DataEaseOfflinePackage.DOCKER_BINARIES : List.of("docker-compose"))
                .stream().allMatch(name -> files.containsKey("docker/bin/" + name));
    }

    // The installer copies this file directly into systemd. Do not accept shell commands,
    // extra hooks, alternate binaries, remote sockets or environment/credential directives.
    static void validateUnit(Path unit) throws IOException {
        int starts = 0;
        if (Files.size(unit) > 65536) throw new IllegalArgumentException("Docker 服务文件过大。");
        for (String line : Files.readAllLines(unit)) {
            String item = line.strip();
            if (item.isEmpty() || item.startsWith("#") || item.matches("\\[(Unit|Service|Install)\\]")) continue;
            if (item.matches("ExecStart=\\s*/usr/bin/dockerd(\\s+-H\\s+unix:///var/run/docker.sock)?")) {
                starts++;
                continue;
            }
            if (item.matches("ExecReload=/bin/kill -s HUP \\$MAINPID")) continue;
            if (!item.endsWith("\\") && item.matches("(Description|Documentation|After|Wants|Requires|BindsTo|Before|"
                    + "StartLimitInterval(Sec)?|StartLimitBurst|Type|Restart|RestartSec|TimeoutStartSec|"
                    + "TimeoutSec|LimitNOFILE|LimitNPROC|LimitCORE|TasksMax|Delegate|KillMode|OOMScoreAdjust|"
                    + "WantedBy|MountFlags|Slice|SuccessExitStatus|SendSIGKILL)=.*")) continue;
            throw new IllegalArgumentException("包内 docker.service 包含未核验的启动参数，请核对原厂 Docker 服务文件。");
        }
        if (starts != 1) throw new IllegalArgumentException("无法核对包内 Docker 服务的启动命令。");
    }

    static String defaultTarget(Map<String, Object> pkg, String target) {
        return Path.of(target).resolveSibling(standard(pkg)).toString();
    }

    static String settings(Map<String, Object> pkg, Map<String, Object> target, Map<String, String> credentials)
            throws Exception {
        var env = variables(pkg, target, credentials);
        if ("external".equals(target.get("dbMode"))) {
            // Old scripts export all variables to an unquoted .env and interpolate raw YAML.
            // Supply the real external credentials only as escaped scalars after handoff.
            String prefix = standard(pkg).equals("dataease2.0") ? "DE_MYSQL_" : "DE_DB_";
            env.put(prefix + "USER", "pending");
            env.put(prefix + "PASSWORD", "pending");
        }
        StringBuilder out = new StringBuilder();
        for (var entry : env.entrySet()) {
            String value = entry.getValue();
            if (!entry.getKey().matches("DE_[A-Z_0-9]+") || value == null || value.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("安装配置包含不支持的变量或控制字符。");
            out.append(entry.getKey()).append('=').append(quote(value)).append('\n');
        }
        return out.toString();
    }

    static Map<String, String> variables(Map<String, Object> pkg, Map<String, Object> target, Map<String, String> credentials)
            throws Exception {
        String root = path(text(target, "path", ""));
        if (!root.matches("/[a-zA-Z0-9_./-]+"))
            throw new IllegalArgumentException("原厂脚本不支持该目录，请使用字母、数字、点、下划线或短横线。");
        boolean v2 = standard(pkg).equals("dataease2.0");
        boolean ee = "enterprise".equals(pkg.get("edition"));
        boolean external = "external".equals(target.get("dbMode"));
        var env = DataEaseOfflinePackage.vendorEnvironment(
                MediaService.safeChild(Path.of(text(pkg, "contentRoot", "")), "install.conf"));
        if (!text(pkg, "edition", "").equals(env.get("DE_INSTALL_MODE")))
            throw new IllegalArgumentException("安装配置与已识别的版本不符。");
        String prefix = v2 ? "DE_MYSQL_" : "DE_DB_";
        String name = prefix + (v2 ? "DB" : "DATABASE");
        String db = text(target, "dbName", "");
        if (external) ExternalMySql.validate(target, credentials);
        else if (!db.matches("[A-Za-z][A-Za-z0-9_]{0,63}") || !"root".equals(credentials.get("dbUser"))
                || credentials.getOrDefault("dbPassword", "").length() < 8)
            throw new IllegalArgumentException("无法核对新实例的内置 MySQL 配置。");
        String dbHost = env.getOrDefault(prefix + "HOST", "");
        if (!dbHost.matches("[a-z][a-z0-9_-]+") || !"3306".equals(env.get(prefix + "PORT"))
                || !"false".equals(env.get(v2 ? "DE_EXTERNAL_MYSQL" : "DE_EXTERNAL_DB"))
                || ee && List.of("DE_EXTERNAL_APISIX", "DE_EXTERNAL_PLAYWRIGHT", "DE_EXTERNAL_SYNC_TASK")
                        .stream().anyMatch(k -> !"false".equals(env.get(k))))
            throw new IllegalArgumentException("原厂包未使用受支持的单机 MySQL 部署配置。");
        env.keySet().removeIf(k -> k.startsWith("DE_OPS_") || k.startsWith("DE_SYNC_AUTH_SECRET")
                || k.equals("DE_SYNC_AUTH_VERSION"));
        env.put("DE_BASE", Path.of(root).getParent().toString());
        env.remove("DE_ADMIN_PWD");
        if (credentials.containsKey("initialAdminPassword") && Files.readString(MediaService.safeChild(
                Path.of(text(pkg, "contentRoot", "")), "dataease/docker-compose.yml")).contains("${DE_ADMIN_PWD"))
            env.put("DE_ADMIN_PWD", credentials.get("initialAdminPassword"));
        env.put(ee ? "DE_APISIX_PORT" : "DE_PORT", String.valueOf(OfflineComposeInstaller.port(target, "port", ee ? 9080 : 8100)));
        env.put(name, db);
        env.put(prefix + "USER", credentials.get("dbUser"));
        env.put(prefix + "PASSWORD", credentials.get("dbPassword"));
        if (external) {
            env.put(v2 ? "DE_EXTERNAL_MYSQL" : "DE_EXTERNAL_DB", "true");
            env.put(prefix + "HOST", text(target, "dbHost", ""));
            env.put(prefix + "PORT", text(target, "dbPort", ""));
        }
        if (!v2) {
            env.put("DE_DB_TYPE", "mysql");
            env.put("DE_SPRING_PROFILE", "mysql");
        }
        target.put("databaseService", external ? "" : dbHost);
        if (!external) {
            target.put("dbHost", dbHost);
            target.put("dbPort", 3306);
        }
        return env;
    }

    private static boolean selected(String name, OfflineDockerRuntime.Mode mode) {
        if (name.equals("install.sh") || NOTICES.contains(name) || name.matches("dataease/docker-compose(?:-[a-z0-9-]+)?[.]yml")
                || name.startsWith("dataease/templates/") || name.startsWith("dataease/apisix/")
                || name.startsWith("dataease/bin/")
                || name.matches("dataease/data/(?:static-resource|geo|map|appearance|exportData|font|i18n)/.+")
                || name.matches("(?:dataease/)?drivers/mariadb-java-client-[A-Za-z0-9._-]+[.]jar")) return true;
        if (mode == OfflineDockerRuntime.Mode.COMPOSE) return name.equals("docker/bin/docker-compose");
        return mode == OfflineDockerRuntime.Mode.INSTALL && (name.equals(UNIT)
                || name.startsWith("docker/bin/") && DataEaseOfflinePackage.DOCKER_BINARIES.contains(name.substring(11)));
    }

    private static List<String> files(Map<String, Object> pkg, OfflineDockerRuntime.Mode mode) {
        return ((Map<?, ?>) pkg.get("files")).keySet().stream().map(Object::toString)
                .filter(name -> selected(name, mode)).sorted().toList();
    }

    static long stagingBytes(Map<String, Object> pkg, OfflineDockerRuntime.Mode mode) throws Exception {
        var root = Path.of(text(pkg, "contentRoot", ""));
        long bytes = 0;
        for (String name : files(pkg, mode)) bytes += Files.size(MediaService.safeChild(root, name)) + 1024;
        return bytes;
    }

    static void pack(Path root, List<String> names, Path archive) throws Exception {
        var builder = new ProcessBuilder("tar", "--no-xattrs", "-C", root.toString(), "-czf", archive.toString(),
                "--no-recursion", "--null", "-T", "-").redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("COPYFILE_DISABLE", "1");
        Process process = builder.start();
        try {
            try (var out = process.getOutputStream()) {
                for (String name : names) {
                    Path file = MediaService.safeChild(root, name);
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || name.contains("\\")
                            || name.chars().anyMatch(Character::isISOControl))
                        throw new IllegalArgumentException("原厂安装文件包含不支持的路径或链接。");
                    out.write(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    out.write(0);
                }
            }
            if (!process.waitFor(10, TimeUnit.MINUTES) || process.exitValue() != 0)
                throw new IllegalStateException("准备原厂安装文件失败，请核对软件包和可用空间。");
        } finally {
            process.destroyForcibly();
        }
    }

    void checkHost(Map<String, Object> pkg, Map<String, Object> target, Map<String, String> credentials,
            OfflineDockerRuntime.Mode mode) throws Exception {
        checkMedia(pkg, mode);
        settings(pkg, new LinkedHashMap<>(target), credentials);
        String dir = defaultTarget(pkg, path(text(target, "path", "")));
        String result = host.capture(target, credentials, """
                for tool in bash awk sed tar sha256sum grep; do
                    command -v "$tool" >/dev/null || { printf 'missing:%%s' "$tool"; exit; }
                done
                if test "$(id -u)" != "$(id -ru)"; then printf privileged; exit; fi
                if test -e /usr/bin/dectl || test -L /usr/bin/dectl || test -e %s || test -L %s; then
                    printf existing
                fi
                """.formatted(quote(dir + "/.env"), quote(dir + "/.env")));
        if (result.startsWith("missing:"))
            throw new IllegalArgumentException("目标机缺少原厂安装命令 " + result.substring(8) + "。");
        if (result.equals("privileged"))
            throw new IllegalArgumentException("安装账号的实际用户和有效用户不一致，无法安全加载安装保护。");
        if (!result.isBlank())
            throw new IllegalArgumentException("原厂脚本会把现有 dectl 或 .env 识别为升级，请核对已有部署。");
        if (mode == OfflineDockerRuntime.Mode.INSTALL || mode == OfflineDockerRuntime.Mode.COMPOSE) {
            if (!"ready".equals(host.capture(target, credentials,
                    "if command -v flock >/dev/null && test -d /run/lock && test -w /run/lock && test -w /usr/bin; then printf ready; fi")))
                throw new IllegalArgumentException("原厂离线安装需要 flock，并且安装账号必须能写入 /usr/bin 和 /run/lock。");
            var names = mode == OfflineDockerRuntime.Mode.INSTALL ? DataEaseOfflinePackage.DOCKER_BINARIES
                    : List.of("docker-compose");
            String conflict = host.capture(target, credentials, "for bin in " + String.join(" ", names)
                    + "; do if test -e /usr/bin/\"$bin\" || test -L /usr/bin/\"$bin\"; then printf '%s' \"$bin\"; break; fi; done");
            if (!conflict.isBlank())
                throw new IllegalArgumentException("原厂脚本将覆盖已有 " + conflict + "，请先核对目标机的 Docker 组件。");
        }
    }

    void run(Map<String, Object> pkg, Map<String, Object> target, Map<String, String> credentials,
            OfflineDockerRuntime.Plan plan, ExecutionService.InstallProgress progress, Consumer<String> log)
            throws Exception {
        String install = path(text(target, "path", ""));
        checkHost(pkg, target, credentials, plan.mode());
        String work = "/tmp/deops-installer-" + UUID.randomUUID();
        var root = Path.of(text(pkg, "contentRoot", ""));
        var names = files(pkg, plan.mode());
        Path local = Files.createTempDirectory("deops-installer-");
        try {
            Path archive = local.resolve("payload.tar.gz");
            progress.detail("正在准备脚本、运行模板和驱动。");
            pack(root, names, archive);
            Path guard = local.resolve("guard.sh");
            try (var input = VendorInstaller.class.getResourceAsStream("/operations/install-guard.sh")) {
                Files.copy(Objects.requireNonNull(input), guard);
            }
            var conf = local.resolve("install.conf");
            Files.writeString(conf, settings(pkg, target, credentials));
            var manifest = new StringBuilder();
            for (String name : names)
                manifest.append(MediaService.packageFileDigest(pkg, name)).append("  ").append(name).append('\n');
            for (Path path : List.of(guard, conf))
                manifest.append(ArchiveSupport.sha256(path)).append("  ").append(path.getFileName()).append('\n');
            Path sums = Files.writeString(local.resolve("checksums"), manifest);
            host.run(target, credentials, "umask 077; mkdir -- " + quote(work), line -> {});
            try {
                host.upload(target, credentials, archive, work + "/payload.tar.gz",
                        sent -> progress.detail("安装文件已传输 " + sent / 1048576 + " MiB。"));
                for (Path path : List.of(guard, conf, sums))
                    host.upload(target, credentials, path, work + "/" + path.getFileName());
                String checks = "cd " + quote(work) + " && umask 077 && chmod 600 install.conf && "
                        + "test \"$(sha256sum payload.tar.gz | cut -d' ' -f1)\" = " + quote(ArchiveSupport.sha256(archive))
                        + " && test \"$(sha256sum checksums | cut -d' ' -f1)\" = " + quote(ArchiveSupport.sha256(sums))
                        + " && tar -xzf payload.tar.gz && rm -- payload.tar.gz"
                        + " && if [ -d docker/bin ]; then chmod 755 docker/bin/*; fi"
                        + " && if [ -d dataease/drivers ] && [ ! -d drivers ]; then cp -R dataease/drivers drivers; fi";
                host.run(target, credentials, checks, line -> {});
                progress.complete("原厂安装文件已传输并核对归档摘要。");
                progress.start(RUN, 36);
                execute(pkg, target, credentials, plan, work, install, progress, log);
            } finally {
                host.run(target, credentials, "rm -rf -- " + quote(work), line -> {});
            }
        } finally {
            try (var paths = Files.list(local)) {
                for (Path file : paths.toList()) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(local);
        }
    }

    // A failed fresh install can own only the empty directory claimed by this task.
    // The claim is not persisted as a reusable authorization for future operations.
    void claim(Map<String, Object> target, Map<String, String> credentials) throws Exception {
        String root = path(text(target, "path", ""));
        String token = UUID.randomUUID().toString();
        host.run(target, credentials, "cd " + quote(root)
                + " && test \"$(pwd -P)\" = " + quote(root)
                + " && test ! -L .ops-install-claim && mkdir -m 700 -- .ops-install-claim/" + token, line -> {});
        target.put("installClaim", token);
    }

    private String bootCommand(Map<String, Object> target, String action) throws Exception {
        String root = path(text(target, "path", ""));
        String marker = ".ops-install-claim/" + UUID.fromString(text(target, "installClaim", ""));
        return "cd " + quote(root) + " && test \"$(pwd -P)\" = " + quote(root)
                + " && test ! -L .ops-install-claim && test -d " + marker + " && test ! -L " + marker
                + " && test ! -L bin && test ! -L bin/dectl && test -x bin/dectl"
                + " && test \"$(sha256sum -- bin/dectl | cut -d' ' -f1)\" = " + quote(sha256(vendorDectlProgram()))
                + " && ./bin/dectl " + quote(action);
    }

    void configureBoot(Map<String, Object> target, Map<String, String> credentials, Consumer<String> log) throws Exception {
        log.accept("检查原厂 DataEase 开机启动服务。");
        try {
            String command = bootCommand(target, "--enable-boot");
            target.put("installBootService", true);
            String result = host.capture(target, credentials, command).strip();
            if (Set.of("existing", "no-systemd", "unknown-template").contains(result))
                target.remove("installBootService");
            log.accept(switch (result) {
                case "enabled" -> "已启用并核验 dataease.service。重启主机时将启动已核验的容器。";
                case "existing" -> "已保留已有的 dataease.service，请核对其开机启动配置。";
                case "no-systemd" -> "当前账号或 Docker 运行方式不支持 systemd，未配置 DataEase 开机启动。";
                case "unknown-template" -> "离线包缺少已核验的服务模板，未配置 DataEase 开机启动。";
                default -> throw new IllegalStateException("未确认 DataEase 开机启动状态，请检查 dataease.service。");
            });
        } catch (CommandFailure failure) {
            // A drop-in is visible only while the base unit is loaded. The
            // pre-start guard rejects it before the service can log anything.
            String override = host.capture(target, credentials, """
                    if test -n "$(systemctl show dataease.service -p DropInPaths --value 2>/dev/null)"; then
                        printf override
                    fi
                    """);
            if ("override".equals(override))
                throw new OperationDiagnostic("配置开机启动", "dataease.service 存在额外配置，未启用开机启动。",
                        "请在目标机执行 systemd-analyze cat-config systemd/system/dataease.service，核对并处理冲突配置后重试。", "")
                        .asFailure(failure);
            throw new OperationDiagnostic("配置开机启动", "未能启用 DataEase 开机启动服务。",
                    "请在目标机执行 journalctl -u dataease.service -n 30 --no-pager 查看原因。", "").asFailure(failure);
        }
    }

    void rollback(Map<String, Object> target, Map<String, String> credentials, Consumer<String> log) throws Exception {
        String root = path(text(target, "path", ""));
        String token = UUID.fromString(text(target, "installClaim", "")).toString();
        String owned = "cd " + quote(root) + " && test \"$(pwd -P)\" = " + quote(root)
                + " && test ! -L .ops-install-claim && test -d .ops-install-claim/" + token
                + " && test ! -L .ops-install-claim/" + token;
        if (!Boolean.TRUE.equals(target.get("installWritesStarted")) && !target.containsKey("installProject"))
            owned += " && test \"$(ls -A -- .)\" = .ops-install-claim";
        host.run(target, credentials, owned, line -> {});
        String project = text(target, "installProject", "");
        if (!project.isBlank()) {
            if (!project.matches("[a-z0-9][a-z0-9_-]*") || !project.equals(target.get("composeProject")))
                throw new IllegalStateException("安装项目已变化，已保留现场。");
            // No compose down: a changed file must never widen the recovery boundary.
            String list = "docker ps -aq --no-trunc --filter " + quote("label=com.docker.compose.project=" + project);
            String verify = "test \"$(docker info --format '{{.ID}}')\" = " + quote(text(target, "hostIdentity", ""));
            if (Boolean.TRUE.equals(target.get("installBootService"))) {
                host.run(target, credentials, verify + " && " + bootCommand(target, "--remove-boot"), line -> {});
            }
            String cleanup = """
                    set -eu
                    ids=$(%s)
                    for id in $ids; do
                        case "$id" in *[!0-9a-f]*) exit 1;; esac
                        test "${#id}" -eq 64
                        labels=$(docker inspect --format '{{index .Config.Labels "com.docker.compose.project"}}|{{index .Config.Labels "com.docker.compose.project.working_dir"}}|{{index .Config.Labels "com.docker.compose.service"}}' "$id")
                        test "${labels%%|*}" = %s
                        case "${labels##*|}" in dataease|etcd|apisix|api|task-actuator|%s) ;; *) exit 1;; esac
                    done
                    for id in $ids; do docker rm -f "$id" >/dev/null; done
                    left=$(%s)
                    test -z "$left"
                    """.formatted(list, quote(project + "|" + root), quote(text(target, "databaseService", "")), list);
            host.run(target, credentials, owned + " && " + verify + " && (\n" + cleanup + "\n)", line -> {});
            if (Boolean.TRUE.equals(target.get("installNewNetwork"))) {
                String network = text(target, "installNetwork", "");
                if (!network.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*"))
                    throw new IllegalStateException("无法确认新建网络归属，已保留现场。");
                host.run(target, credentials, owned + " && " + verify + " && (\n" + """
                        set -eu
                        networks=$(docker network ls -q --no-trunc --filter %s)
                        for id in $networks; do
                            info=$(docker network inspect --format '{{.Name}}|{{index .Labels "com.docker.compose.project"}}|{{len .Containers}}' "$id")
                            if test "$info" = %s; then docker network rm "$id" >/dev/null; fi
                        done
                        """.formatted(quote("label=com.docker.compose.project=" + project), quote(network + "|" + project + "|0"))
                        + "\n)", line -> {});
            }
            log.accept("已核对本次安装的项目和目录，并移除属于本次安装的容器。");
        }
        boolean local = managedLocal(target);
        boolean unlink = Boolean.TRUE.equals(target.get("installDectl"));
        if (local) {
            host.run(target, credentials, owned + " && " + localFiles(target, "archive"), line -> {});
            if (unlink) host.run(target, credentials, localDectl(root, "unlink"), line -> {});
        } else {
            String parent = Path.of(root).getParent().toString();
            String archive = " && cd " + quote(parent)
                    + " && archive=$(mktemp -d .dataease-install-failed-XXXXXXXX) && mv -T -- "
                    + quote(root) + " \"$archive/installation\"";
            if (unlink) archive += " && if test -L /usr/local/bin/dectl && test \"$(readlink -- /usr/local/bin/dectl)\" = "
                    + quote(root + "/bin/dectl") + "; then rm -- /usr/local/bin/dectl; fi";
            host.run(target, credentials, owned + archive, line -> {});
        }
        log.accept("本次安装目录已归档，未卸载主机上的 Docker 或 Compose。");
    }

    private void execute(Map<String, Object> pkg, Map<String, Object> target, Map<String, String> credentials,
            OfflineDockerRuntime.Plan plan, String work, String install, ExecutionService.InstallProgress progress,
            Consumer<String> log) throws Exception {
        String runtime = plan.mode().name().toLowerCase(Locale.ROOT);
        var docker = new OfflineDockerRuntime(host);
        var actual = docker.probe(target, credentials, pkg);
        if (!plan.equals(actual))
            throw new IllegalStateException("传输期间 Docker 环境已变化，未执行安装脚本。");
        String lock = "";
        if (plan.mode() == OfflineDockerRuntime.Mode.INSTALL || plan.mode() == OfflineDockerRuntime.Mode.COMPOSE) {
            lock = "exec 9>/run/lock/dataease-operations-docker.lock && flock -n 9 && "
                    + "for f in docker/bin/*; do test ! -e /usr/bin/\"${f##*/}\" && test ! -L /usr/bin/\"${f##*/}\" || exit 1; done && ";
            if (plan.mode() == OfflineDockerRuntime.Mode.INSTALL)
                lock += "test ! -e /etc/systemd/system/docker.service && test ! -L /etc/systemd/system/docker.service && ";
        }
        String marker = install + "/.ops-install-claim/" + UUID.fromString(text(target, "installClaim", ""));
        String command = "cd " + quote(work) + " && " + lock
                + "test -d " + quote(marker) + " && test ! -L " + quote(marker)
                + " && test ! -L " + quote(install + "/.ops-install-claim")
                + " && test \"$(cd " + quote(install) + " && pwd -P)\" = " + quote(install) + " && "
                + "test -s guard.sh && sha256sum -c checksums >/dev/null && "
                + "env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin HOME=\"$HOME\" "
                + "BASH_ENV=" + quote(work + "/guard.sh") + " ops_runtime=" + quote(runtime)
                + " ops_target=" + quote(install) + " ops_default=" + quote(defaultTarget(pkg, install))
                + " bash -c 'declare -F prepare_managed_install >/dev/null || exit 1; set -T; source ./install.sh' "
                + "./install.sh </dev/null 3>&1 >install.output 2>&1";
        var events = new ArrayList<String>();
        try {
            host.run(target, credentials, command, line -> {
                if (!line.startsWith("deops-install:")) return;
                String event = line.substring("deops-install:".length());
                events.add(event);
                if ("configure".equals(event)) target.put("installWritesStarted", true);
                String detail = switch (event) {
                    case "configure" -> "原厂脚本正在生成运行目录和应用配置。";
                    case "configuration-ready" -> "已生成 Compose 配置，应用尚未启动。";
                    case "reuse" -> "复用已有 Docker 和 Compose，不重启 Docker。";
                    case "runtime" -> "正在按原厂脚本安装离线 Docker 和 Compose。";
                    case "compose" -> "保留运行中的 Docker，正在安装包内 Compose。";
                    default -> "";
                };
                if (!detail.isBlank()) {
                    progress.detail(detail);
                    log.accept(detail);
                }
            });
        } catch (CommandFailure failure) {
            // The vendor's stdout and stderr are private. Use only verified phase
            // markers and service state to explain a confirmed nonzero exit.
            if (failure.hostRefused() || events.isEmpty()) throw failure;
            String event = events.get(events.size() - 1);
            if ("runtime".equals(event)) {
                var detail = docker.serviceFailure(target, credentials);
                if (detail != null) throw detail.asFailure(failure);
            }
            var detail = switch (event) {
                case "conflict" -> new OperationDiagnostic(RUN, "检测到已有安装或安装目录已变化。",
                        "请核对目标目录和已有的 dectl。", "");
                case "offline" -> new OperationDiagnostic(RUN, "离线组件不完整。",
                        "请更换完整离线包。", "");
                case "copy" -> new OperationDiagnostic("复制原厂文件", "文件写入失败。",
                        "请检查磁盘空间和写入权限。", "");
                case "runtime" -> new OperationDiagnostic("Docker 安装", "原厂脚本未完成运行环境安装。",
                        "请在目标机检查 docker info 和 docker-compose version。", "");
                case "compose" -> new OperationDiagnostic("Compose 安装", "原厂脚本未完成 Compose 安装。",
                        "请在目标机检查 docker-compose version 和安装目录权限。", "");
                case "configure", "configuration" -> new OperationDiagnostic("生成原厂安装配置", "应用配置未生成。",
                        "请核对安装目录权限、数据库模板和驱动。", "");
                default -> throw failure;
            };
            throw detail.asFailure(failure);
        }
        if (!events.contains("configure") || !events.contains("configuration-ready")
                || !events.contains(plan.mode() == OfflineDockerRuntime.Mode.INSTALL ? "runtime" : runtime)
                || !events.contains("handoff"))
            throw new IllegalStateException("未收到原厂安装脚本的受控启动交接结果，已阻止启动。");
        var installed = docker.probe(target, credentials, Map.of());
        if (installed.mode() != OfflineDockerRuntime.Mode.REUSE || !plan.arch().equals(installed.arch())
                || !plan.bootstrap() && !plan.identity().equals(installed.identity()))
            throw new IllegalStateException("安装后 Docker 服务、架构或 Compose 核验失败。");
        target.put("hostIdentity", installed.identity());
        progress.complete("已核对原厂输出，Docker 和 Compose " + installed.composeVersion() + " 可用。");
    }
}
