package com.dataease.migration.operations.exec;

import static com.dataease.migration.operations.exec.HostCommands.*;

import com.dataease.migration.operations.media.*;
import com.fasterxml.jackson.databind.*;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Uses the application's permission/license checks and verifies its persisted registration. */
final class PluginInstaller {
    private final HostCommands host;
    private final MediaService media;
    private final ObjectMapper json;
    private final DatabaseArchive database;
    private final ComposeManager compose;

    PluginInstaller(
            HostCommands host, ComposeManager compose, MediaService media, ObjectMapper json, DatabaseArchive database) {
        this.host = host;
        this.compose = compose;
        this.media = media;
        this.json = json; this.database = database;
    }

    void precheck(
            Map<String, Object> plugin,
            Map<String, Object> i,
            Map<String, String> c,
            Map<String, String> operationCredentials,
            String prefix)
            throws Exception {
        Map<String, Object> verified = compatible(plugin, i);
        prefix(prefix);
        requireFirstInstall(i, c, verified);
        checkPluginStorage(i, c, media.getPath(plugin));
        try (var transport = new ContainerApplicationHttp(host, compose, i, c)) {
            String session = session(transport, prefix, operationCredentials);
            requireLicense(transport, prefix, session);
            JsonNode rows =
                    query(transport, prefix, session);
            if (!rows.isArray()) throw new IllegalArgumentException("目标插件查询接口返回格式不受支持");
        }
    }

    Map<String, Object> install(
            Map<String, Object> plugin,
            Map<String, Object> i,
            Map<String, String> c,
            Map<String, String> operationCredentials,
            String prefix,
            Runnable beforeWrite,
            Consumer<String> log)
            throws Exception {
        Map<String, Object> verified = compatible(plugin, i);
        Path jar = media.getPath(plugin);
        String module = text(verified, "module", ""), version = text(verified, "version", "");
        String filename = requireFirstInstall(i, c, verified);
        String file = path(text(i, "path", "")) + "/data/plugin/" + filename;
        var submitted = new AtomicBoolean();
        try (var transport = new ContainerApplicationHttp(host, compose, i, c)) {
            long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
            String session;
            while (true) {
                try {
                    session = session(transport, prefix, operationCredentials);
                    requireLicense(transport, prefix, session);
                    if (!query(transport, prefix, session).isArray())
                        throw new IllegalArgumentException("目标插件查询接口返回格式不受支持");
                    break;
                } catch (SocketException | ApiUnavailable unavailable) {
                    if (System.nanoTime() >= deadline) throw unavailable;
                    Thread.sleep(1000);
                }
            }
            // Staging in the private bridge directory does not change DataEase.
            // Recheck the real destination immediately before invoking the API.
            var response = transport.upload(prefix(prefix) + "/plugin/install", session, jar, filename, () -> {
                checkPluginStorage(i, c, jar);
                requireFirstInstall(i, c, verified);
                beforeWrite.run();
                submitted.set(true);
            });
            checkResponse(response, true);
            JsonNode rows =
                    query(transport, prefix, session);
            Map<String, Object> record = registered(i, c, module);
            if (record == null
                    || !version.equals(record.get("version"))
                    || !Objects.equals(verified.get("flag"), record.get("flag"))
                    || !filename.equals(record.get("jarName")))
                throw new IllegalStateException("接口已响应，但插件数据库登记与上传包身份不一致；请使用保护备份处理");
            boolean listed = false;
            if (rows.isArray())
                for (JsonNode row : rows)
                    if (row.path("id").asText().equals(String.valueOf(record.get("id")))
                            && row.path("version").asText().equals(version)) listed = true;
            if (!listed) throw new IllegalStateException("插件未出现在目标应用查询结果中，不能确认安装成功");
            String digest =
                    host.capture(
                                    i,
                                    c,
                                    "if command -v sha256sum >/dev/null 2>&1; then sha256sum "
                                            + quote(file)
                                            + "; else shasum -a 256 "
                                            + quote(file)
                                            + "; fi")
                            .split("\\s+")[0];
            if (!digest.equals(verified.get("sha256")))
                throw new IllegalStateException("安装后的插件文件摘要不一致");
        } catch (IOException failure) {
            if (!submitted.get()) throw failure;
            SocketException unknown = new SocketException("DataEase插件接口连接中断，安装结果尚未确认");
            unknown.initCause(failure);
            throw unknown;
        }
        log.accept("已通过DataEase安装接口登记，并核对应用查询、数据库身份及插件文件SHA-256");
        return Map.of(
                "module",
                module,
                "version",
                version,
                "sha256",
                verified.get("sha256"),
                "registrationVerified",
                true);
    }

    private String requireFirstInstall(Map<String, Object> instance, Map<String, String> credentials,
            Map<String, Object> plugin) throws Exception {
        String module = text(plugin, "module", "");
        if (registered(instance, credentials, module) != null)
            throw new IllegalArgumentException("该插件已安装。请在目标 DataEase 的插件管理中更新。");
        String filename = module + "-" + text(plugin, "version", "").replaceAll("[^A-Za-z0-9._-]", "_") + ".jar";
        String data = path(text(instance, "path", "")) + "/data";
        String result = host.capture(instance, credentials, "dir=" + quote(data) + "; file=" + quote(data + "/plugin/" + filename)
                + "; if [ ! -x \"$dir\" ] || [ -L \"$dir/plugin\" ]"
                + " || { [ -e \"$dir/plugin\" ] && { [ ! -d \"$dir/plugin\" ] || [ ! -x \"$dir/plugin\" ]; }; };"
                + " then printf unknown; elif [ -e \"$file\" ] || [ -L \"$file\" ]; then printf exists; else printf absent; fi").strip();
        if ("exists".equals(result))
            throw new IllegalArgumentException("目标插件目录已有同名文件。请先在目标 DataEase 核对插件状态。");
        if (!"absent".equals(result))
            throw new IllegalArgumentException("无法确认目标插件文件是否存在。请检查 data/plugin 目录及运维账号的访问权限。");
        return filename;
    }

    private void checkPluginStorage(Map<String, Object> instance, Map<String, String> credentials, Path jar)
            throws Exception {
        long bytes = Files.size(jar);
        if (bytes > 500L * 1024 * 1024)
            throw new IllegalArgumentException("插件超过 DataEase 接口的 500 MiB 限制。");
        String data = path(text(instance, "path", "")) + "/data";
        String free = host.capture(instance, credentials,
                "dir=" + quote(data) + "; if [ -L \"$dir/plugin\" ]; then printf link; exit 0; fi; "
                        + "if [ -d \"$dir/plugin\" ]; then dir=\"$dir/plugin\"; fi; "
                        + "if command -v lsattr >/dev/null && lsattr -d -- \"$dir\" 2>/dev/null | awk 'NR==1 && $1 ~ /i/ {found=1} END {exit !found}'; "
                        + "then printf immutable; exit 0; fi; "
                        + "df -Pk -- \"$dir\" | awk 'NR == 2 {print $4}'").trim();
        if ("link".equals(free)) throw new IllegalArgumentException("data/plugin 是符号链接，请核对插件目录挂载。");
        if ("immutable".equals(free))
            throw new IllegalArgumentException("插件目录 data/plugin 已设为不可修改。请核对目录的只读属性后重试。");
        if (!free.matches("[0-9]{1,18}")) throw new IllegalArgumentException("无法读取目标插件目录可用空间，请检查目录和磁盘挂载。");
        long requiredKiB = (bytes + 1023) / 1024;
        if (Long.parseLong(free) < requiredKiB)
            throw new IllegalArgumentException("目标插件目录空间不足。插件至少需要 " + requiredKiB
                    + " KiB，当前可用 " + free + " KiB。请清理空间或调整目录配额后重试。");
    }

    private String session(ContainerApplicationHttp transport, String prefix,
            Map<String, String> credentials) throws Exception {
        String password = credentials.getOrDefault("dataeaseAdminPassword", "");
        if (password.isBlank() || password.length() > 256)
            throw new IllegalArgumentException("请输入目标 DataEase 的 admin 密码。");
        return DataEaseLogin.prepare(transport, json, prefix(prefix)).authenticate(password);
    }

    private Map<String, Object> compatible(Map<String, Object> plugin, Map<String, Object> i)
            throws Exception {
        Map<String, Object> verified = media.verify(plugin);
        if (!Boolean.TRUE.equals(verified.get("installSupported")))
            throw new IllegalArgumentException("插件缺少受支持的原生描述");
        String issue = dataEaseVersionIssue(text(i, "version", ""), text(verified, "requireVersion", ""));
        if (!issue.isEmpty()) throw new IllegalArgumentException(issue);
        return verified;
    }

    static String dataEaseVersionIssue(String targetVersion, String minimumVersion) {
        String target = targetVersion.replaceFirst("^[vV]", "");
        String minimum = minimumVersion.replaceFirst("^[vV]", "");
        String versionPattern = "[23]\\.\\d{1,8}\\.\\d{1,8}";
        if (!target.matches(versionPattern)) return "无法识别目标 DataEase 版本";
        if (!minimum.matches(versionPattern)) return "缺少可识别的最低 DataEase 版本声明";
        if (target.charAt(0) != minimum.charAt(0)) return "声明适用于 DataEase V" + minimum.charAt(0);
        String[] actual = target.split("\\."), required = minimum.split("\\.");
        for (int n = 1; n < 3; n++) {
            int comparison = Integer.compare(Integer.parseInt(actual[n]), Integer.parseInt(required[n]));
            if (comparison < 0) return "要求 DataEase v" + minimum + " 或更新版本";
            if (comparison > 0) break;
        }
        return "";
    }

    private JsonNode query(ContainerApplicationHttp transport, String prefix, String token) throws Exception {
        return checkResponse(transport.request(prefix(prefix) + "/plugin/query", token, null, null), false);
    }

    private JsonNode checkResponse(ContainerApplicationHttp.Response response, boolean installing) throws Exception {
        if (!installing && Set.of(502, 503).contains(response.status()))
            throw new ApiUnavailable();
        if (response.status() < 200 || response.status() >= 300) {
            String advice = switch (response.status()) {
                case 401, 403 -> "请核对管理员登录状态、插件管理权限和企业授权。";
                case 404 -> "请核对 API 前缀和目标版本的插件接口。";
                case 413 -> "请求超过上传大小限制，请检查插件包大小及网关限制。";
                case 502, 503, 504 -> "请检查 DataEase 服务及网关是否就绪。";
                default -> !installing ? "请检查目标应用日志中的插件查询错误。"
                        : "请检查插件包兼容性、目标插件目录的空间和写入权限，并核对 DataEase 应用日志。";
            };
            throw new IllegalArgumentException((!installing ? "DataEase 插件查询" : "DataEase 插件安装")
                    + "失败（HTTP " + response.status() + "）。" + advice);
        }
        if (response.body().length == 0 && installing) return json.nullNode();
        JsonNode result;
        try {
            result = json.readTree(response.body());
        } catch (Exception invalid) {
            throw new IllegalArgumentException("DataEase插件接口返回格式不受支持，请核对API前缀");
        }
        if (result == null) throw new IllegalArgumentException("DataEase插件接口返回空内容");
        if (result.isObject() && result.has("code")) {
            if (!result.path("code").isIntegralNumber() || result.path("code").intValue() != 0)
                throw new IllegalArgumentException(!installing ? "DataEase 插件查询失败，请核对授权及目标应用日志。"
                        : "DataEase 未确认插件安装成功，请核对插件兼容性、目录写入权限和应用日志。");
            return result.path("data");
        }
        return result;
    }

    private void requireLicense(ContainerApplicationHttp transport, String prefix,
            String token) throws Exception {
        var response = transport.validateLicense(prefix(prefix), token);
        if (Set.of(502, 503).contains(response.status())) throw new ApiUnavailable();
        if (response.status() == 401 || response.status() == 403)
            throw new IllegalArgumentException("DataEase 已登录，但授权接口拒绝访问。请核对 admin 权限和登录会话。");
        if (response.status() != 200)
            throw new IllegalArgumentException("无法读取 DataEase 企业授权状态，请核对 API 前缀及实例运行状态。");
        String status = DataEaseLogin.licenseStatus(json, response);
        if (status.isBlank()) throw new IllegalArgumentException("DataEase 授权检查未返回有效状态。请检查授权接口和 admin 权限。");
        if (!"valid".equals(status))
            throw new IllegalArgumentException("目标 DataEase 缺少有效企业授权。请在 DataEase 更新授权后重试。");
    }

    private Map<String, Object> registered(
            Map<String, Object> i, Map<String, String> c, String module) throws Exception {
        try (Connection connection = database.connect(i, c);
                PreparedStatement statement =
                        connection.prepareStatement(
                                "SELECT id,version,flag,jar_name FROM xpack_plugin WHERE"
                                        + " module_name=?")) {
            statement.setString(1, module);
            statement.setQueryTimeout(10);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return null;
                Map<String, Object> record =
                        Map.of(
                                "id",
                                result.getString(1),
                                "version",
                                result.getString(2),
                                "flag",
                                result.getString(3),
                                "jarName",
                                result.getString(4));
                if (result.next()) throw new IllegalArgumentException("目标存在重复插件登记，须先在DataEase处理");
                return record;
            }
        }
    }

    private static String prefix(String value) {
        if (value == null || !value.matches("(?:/[A-Za-z0-9_-]+)*/de2api"))
            throw new IllegalArgumentException("API前缀须为 /de2api 或带部署上下文的对应路径");
        return value;
    }

    private static final class ApiUnavailable extends IOException {
        ApiUnavailable() {
            super("DataEase应用接口尚未就绪");
        }
    }
}
