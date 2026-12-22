package com.dataease.migration.operations.exec;

import com.dataease.migration.operations.core.OperationDiagnostic;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Map;

/** Only allowlisted observations leave the probe. Never retain a response body or a Docker log line. */
record GuardProbe(boolean ready, String code, String reason, String advice) {
    private static final String STARTUP_CHECK = "查看 DataEase 启动日志，检查数据库连接和可用内存。";
    private static final String GUARD_CHECK = "核对应用的访问前缀和调度保护组件加载记录，确认使用运维中心生成的启动配置。";
    private static final GuardProbe NO_CONNECTION = new GuardProbe("连接失败", "无法连接容器内的应用端口。", STARTUP_CHECK);

    private GuardProbe(String code, String reason, String advice) {
        this(false, code, reason, advice);
    }

    static GuardProbe read(ContainerApplicationHttp.Response response, ObjectMapper json) {
        int status = response.status();
        if (status == 0) return switch (response.probeFailure()) {
            case "NO_CONNECTION" -> NO_CONNECTION;
            case "CONNECT_WAIT" -> new GuardProbe("连接等待", "容器内应用端口未在 10 秒内建立连接。", STARTUP_CHECK);
            case "RESPONSE_WAIT" -> new GuardProbe("响应等待", "应用未在 15 秒内返回调度保护状态。", STARTUP_CHECK);
            case "INCOMPLETE_RESPONSE" -> new GuardProbe("响应不完整", "容器内应用连接中止或返回的数据不完整。", STARTUP_CHECK);
            default -> new GuardProbe("探测失败", "未收到容器内探测程序的有效结果。",
                    "检查应用容器的 Java 运行环境及临时目录读写权限。");
        };
        String code = "HTTP " + status;
        if (status == 404) return new GuardProbe(code, "应用已响应，但未找到调度保护接口。", GUARD_CHECK);
        if (status == 401 || status == 403 || status / 100 == 3)
            return new GuardProbe(code, "调度保护接口被拒绝访问或重定向。", GUARD_CHECK);
        if (status != 200 && status != 503)
            return new GuardProbe(code, "应用返回异常状态，无法核验自动任务是否暂停。", STARTUP_CHECK);
        JsonNode body;
        try {
            body = json.readTree(response.body());
        } catch (IOException invalid) {
            body = null;
        }
        if (body == null || !body.isObject() || !body.has("guardVersion"))
            return new GuardProbe(code, "应用已响应，但未返回可识别的调度保护状态。", GUARD_CHECK);
        if (!body.path("guardVersion").isIntegralNumber() || body.path("guardVersion").asLong() != 2)
            return new GuardProbe(code, "应用加载的调度保护组件版本与运维中心不匹配。", GUARD_CHECK);
        if (status == 503) return switch (body.path("reason").asText("")) {
            case "应用尚未就绪" -> new GuardProbe(code, "应用进程已响应，Spring Boot 尚未完成启动。", STARTUP_CHECK);
            case "应用尚未就绪或包含不支持的多个调度器" ->
                    new GuardProbe(code, "应用尚未就绪或调度器数量不符合要求。", "检查启动日志和 Quartz 调度器数量。");
            case "未发现调度器" -> new GuardProbe(code, "应用已就绪，但未发现 Quartz 调度器。",
                    "核对 Quartz 是否启用，检查调度器初始化日志。");
            case "存在多个调度器", "存在未受管调度器" -> new GuardProbe(code, "存在额外或未受管的 Quartz 调度器。",
                    "检查应用和插件是否额外创建了调度器，确认仅有一个受管调度器。");
            case "调度保护未生效" -> new GuardProbe(code, "调度器已关闭或缺少保护监听器。", GUARD_CHECK);
            case "任务超过1000项，请先在DataEase缩小任务范围" -> new GuardProbe(code,
                    "自动任务超过当前可核验的 1000 项。", "在源环境核对同步、报告和告警任务数量，整理后再迁移。");
            default -> new GuardProbe(code, "调度保护组件未能读取完整任务清单。",
                    "检查应用日志中的 Quartz 初始化错误，以及调度表和数据库访问权限。");
        };
        if (!body.path("schedulersPaused").isBoolean())
            return new GuardProbe(code, "响应缺少有效的调度暂停状态。", GUARD_CHECK);
        if (body.has("runningJobs") && (!body.path("runningJobs").isIntegralNumber()
                || !body.path("runningJobs").canConvertToInt() || body.path("runningJobs").intValue() < 0))
            return new GuardProbe(code, "响应中的运行任务数无效。", GUARD_CHECK);
        int running = body.path("runningJobs").asInt(0);
        if (running > 0)
            return new GuardProbe(code, "仍有 " + running + " 个自动任务正在执行。", "检查运行中的同步、报告和告警任务，确认任务已结束。");
        if (!body.path("schedulersPaused").booleanValue()
                || body.has("schedulingSuspended") && !body.path("schedulingSuspended").booleanValue())
            return new GuardProbe(code, "Quartz 未处于待机状态，无法确认业务任务已暂停。", GUARD_CHECK);
        String note = switch (body.path("demoPool").asText()) {
            case "registered" -> "已补建内置 Demo 数据源的应用连接池，并复核连接池已登记。";
            case "unavailable" -> "未能确认内置 Demo 连接池。若示例看板提示连接无效，请在 DataEase 数据源中验证 Demo。";
            default -> "";
        };
        return new GuardProbe(true, code, "应用已就绪，自动任务已暂停。", note);
    }

    static GuardProbe stopped(Map<?, ?> state) {
        if (Boolean.TRUE.equals(state.get("OOMKilled")))
            return new GuardProbe("OOMKilled", "Docker 记录到应用容器因内存不足被终止。",
                    "核对主机可用内存、容器内存上限和 JVM 堆配置。");
        return new GuardProbe("容器未运行", "DataEase 应用容器未保持运行。", STARTUP_CHECK);
    }

    static String containerStatus(Map<String, Object> container) {
        if (!(container.get("State") instanceof Map<?, ?> state) || !(state.get("Running") instanceof Boolean))
            return "未获取到容器状态";
        String status = Boolean.TRUE.equals(state.get("Restarting")) ? "重启中"
                : Boolean.TRUE.equals(state.get("Running")) ? "运行中" : "未运行";
        if (!Boolean.TRUE.equals(state.get("Running")) && state.get("ExitCode") instanceof Number exit)
            status += "，退出码 " + exit.intValue();
        if (container.get("RestartCount") instanceof Number count) status += "，重启 " + count.intValue() + " 次";
        if (state.get("Health") instanceof Map<?, ?> health) status += switch (String.valueOf(health.get("Status"))) {
            case "healthy" -> "，健康检查通过";
            case "unhealthy" -> "，健康检查未通过";
            case "starting" -> "，健康检查启动中";
            default -> "";
        };
        return "应用容器" + status;
    }

    String startupProgress(String elapsed, int port, boolean changed) {
        if (equals(NO_CONNECTION)) return elapsed + " · 等待容器内应用端口 " + port + " 就绪";
        return changed ? elapsed + "，容器内端口 " + port + " · " + code + " · " + reason
                : elapsed + " · " + code;
    }

    OperationDiagnostic diagnostic(String observation) {
        return new OperationDiagnostic("应用启动与调度核验", reason, advice, code, true, observation);
    }

    GuardProbe timeout(int port) {
        // A container may be running while its application is unreachable. A responding
        // guard (e.g. HTTP 503) must keep its specific diagnosis instead of a port error.
        String summary = equals(NO_CONNECTION)
                ? "应用启动超时，无法连接容器内的 " + port + " 端口。"
                : "启动检查超时。" + reason;
        return new GuardProbe(code, summary, advice);
    }

    OperationDiagnostic withStartupLogs(HostCommands host, Map<String, Object> instance, Map<String, String> credentials,
            String id, Map<?, ?> state, String observation) throws InterruptedException {
        if (id.isBlank() || "OOMKilled".equals(code)) return diagnostic(observation);
        // Restrict evidence to this container's current run. A failed lookup must not hide the probe result.
        try {
            Instant started = Instant.parse(String.valueOf(state.get("StartedAt")));
            if (started.isBefore(Instant.EPOCH)) return diagnostic(observation);
            var logs = new StartupLogs();
            host.run(instance, credentials, "docker logs --since " + HostCommands.quote(started.toString())
                    + " --tail 200 " + HostCommands.quote(id) + " 2>&1", logs::inspect);
            if (logs.signal != null)
                return new OperationDiagnostic("应用启动与调度核验", "启动日志显示" + logs.signal.reason,
                        logs.signal.advice, code + " · " + logs.signal.code, true, reason + observation);
            return diagnostic(observation + "最近 200 行启动日志未发现明确错误。");
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (DateTimeParseException unknownStart) {
            return diagnostic(observation + " 未获取到容器启动时间。");
        } catch (Exception unavailable) {
            return diagnostic(observation + " 未能读取本次容器日志，请在目标主机核对。");
        }
    }

    private static final class StartupLogs {
        private static final java.util.regex.Pattern OOM = java.util.regex.Pattern.compile(
                "(?<![a-z0-9_$])(?:java\\.lang\\.)?outofmemoryerror(?:\\s*:|\\s*$)");
        private GuardProbe signal;

        void inspect(String line) {
            String value = line.substring(0, Math.min(line.length(), 4096)).toLowerCase(Locale.ROOT);
            // The launcher echoes JVM options, including names such as HeapDumpOnOutOfMemoryError.
            if (value.startsWith("picked up java_tool_options:") || value.startsWith("picked up _java_options:")
                    || value.startsWith("note: picked up jdk_java_options:")) return;
            if (value.contains("unrecognized vm option") && value.contains("usebase64intrinsics"))
                signal = new GuardProbe("JVM 参数", "应用容器的 Java 不支持 -XX:-UseBASE64Intrinsics。",
                        "核对 DataEase 镜像与离线包是否匹配，并检查目标容器的 Java 版本。");
            else if (OOM.matcher(value).find() || value.contains("could not reserve enough space"))
                signal = new GuardProbe("JVM 内存", "JVM 内存不足。",
                        "核对主机剩余内存、容器内存限制和 JVM 堆配置。");
            else if (value.contains("no space left on device"))
                signal = new GuardProbe("磁盘空间", "磁盘空间不足。", "检查应用数据卷和 Docker 所在磁盘的剩余容量及 inode。");
            else if (value.contains("access denied for user"))
                signal = new GuardProbe("MySQL 认证", "数据库拒绝登录。", "核对应用使用的 MySQL 账号、密码与授权来源。");
            else if (value.contains("communications link failure") || value.contains("cannot get jdbc connection"))
                signal = new GuardProbe("JDBC 连接", "数据库连接失败。", "检查 MySQL 容器、应用数据库地址和容器网络连接。");
            else if (value.contains("flywayvalidateexception") || value.contains("flywaymigrateexception")
                    || value.contains("migration checksum mismatch"))
                signal = new GuardProbe("Flyway", "数据库升级脚本校验或执行失败。", "在应用日志中查找 Flyway 报错的脚本版本，核对目标库结构和历史升级记录。");
            else if (value.contains("nosuchmethoderror") || value.contains("noclassdeffounderror")
                    || value.contains("unsupportedclassversionerror"))
                signal = new GuardProbe("Java 类加载", "Java 类或方法加载失败。", "检查应用日志中缺失的类或方法，核对 Java 版本、插件和驱动依赖。");
            else if (value.contains("address already in use"))
                signal = new GuardProbe("端口冲突", "应用监听端口被占用。", "核对容器内的监听端口与重复启动的进程。");
            else if (value.contains("config data location") && value.contains("does not exist"))
                signal = new GuardProbe("配置缺失", "应用配置目录或配置文件不存在。",
                        "核对应用的 Compose 配置挂载、配置文件是否存在及容器内的读取权限。");
            else if (signal == null && (value.contains("application run failed") || value.contains("application failed to start")))
                signal = new GuardProbe("Spring Boot", "Spring Boot 启动失败。", "在该次启动的应用日志中查找 Application run failed 后的 Caused by。");
        }
    }
}
