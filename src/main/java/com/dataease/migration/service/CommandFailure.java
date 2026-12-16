package com.dataease.migration.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Classifies command errors without retaining or publishing command output. */
public final class CommandFailure extends IllegalStateException {
    private static final Pattern YAML_LINE = Pattern.compile("\\bline (\\d{1,6})\\b");
    private static final Pattern SHELL_NOT_FOUND = Pattern.compile("(?:^|/)(?:sh|bash):.*: not found");
    private final String kind;
    private final int exitCode;
    private final String reason;
    private final String advice;

    private CommandFailure(String kind, int exitCode, String reason, String advice) {
        super(kind + "失败，退出码 " + exitCode + "。" + reason);
        this.kind = kind;
        this.exitCode = exitCode;
        this.reason = reason;
        this.advice = advice;
    }

    public String kind() { return kind; }
    public int exitCode() { return exitCode; }
    public String reason() { return reason; }
    public String advice() { return advice; }

    public static void readLines(InputStream input, Consumer<String> lines) {
        try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) lines.accept(line);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    public static final class Output {
        private Problem problem;
        private String yamlLine;
        private boolean hasOutput;

        public void inspect(String line) {
            // Keep only a known category and, for YAML, the numeric line number.
            String value = line.substring(0, Math.min(line.length(), 4096)).toLowerCase(Locale.ROOT);
            if (value.isBlank()) return;
            hasOutput = true;
            Problem found = classify(value);
            if (found == null || problem != null && found.priority < problem.priority) return;
            if (found == Problem.COMPOSE_SYNTAX && yamlLine == null) {
                var match = YAML_LINE.matcher(value);
                if (match.find()) yamlLine = match.group(1);
            }
            if (problem == null || found.priority > problem.priority) problem = found;
        }

        public CommandFailure failure(boolean remote, int exitCode) {
            Problem diagnosed = problem;
            if (diagnosed == null) diagnosed = switch (exitCode) {
                case 126 -> Problem.PERMISSION;
                case 127 -> Problem.COMMAND_MISSING;
                default -> Problem.UNKNOWN;
            };
            String reason = diagnosed == Problem.COMPOSE_SYNTAX && yamlLine != null
                    ? "Compose 配置第 " + yamlLine + " 行附近有语法错误。" : diagnosed.reason;
            if (diagnosed == Problem.UNKNOWN && !hasOutput)
                reason = "命令退出时没有返回错误输出。";
            if (diagnosed == Problem.DISK_FULL && remote)
                return new CommandFailure("远程命令", exitCode, "目标服务器写入空间不足或已达到配额。",
                        "请检查目标服务器的工作目录、数据卷和 Docker 存储所在分区的可用容量、inode 与配额。");
            return new CommandFailure(remote ? "远程命令" : "本机命令", exitCode, reason, diagnosed.advice);
        }
    }

    private static Problem classify(String value) {
        if (value.contains("未找到任何可迁移的 dataease 2.0 数据目录")) return Problem.NO_SOURCE_RESOURCES;
        boolean dockerEndpoint = value.contains("docker daemon") || value.contains("docker api")
                || value.contains("docker.sock") || value.contains("daemon socket");
        if (dockerEndpoint && value.contains("permission denied"))
            return Problem.DOCKER_PERMISSION;
        if (value.contains("cannot connect to the docker daemon") || value.contains("is the docker daemon running")
                || value.contains("failed to connect to the docker api")
                || dockerEndpoint && (value.contains("connection refused") || value.contains("no such file or directory")))
            return Problem.DOCKER_UNAVAILABLE;
        if (value.contains("unable to resolve docker endpoint")
                || value.startsWith("context \"") && value.contains("context not found"))
            return Problem.DOCKER_CONTEXT;
        if (value.contains("minimum supported api version") || value.contains("maximum supported api version"))
            return Problem.DOCKER_API_VERSION;
        if (value.strip().equals("未返回 docker 服务端标识")) return Problem.DOCKER_EMPTY_ID;
        if (value.contains("服务器未安装可运行的 docker compose") || value.contains("'compose' is not a docker command"))
            return Problem.COMPOSE_MISSING;
        if (value.startsWith("yaml:") || value.contains(": yaml:") || value.contains("did not find expected key"))
            return Problem.COMPOSE_SYNTAX;
        if (value.contains("invalid interpolation") || value.contains("required variable")
                || value.contains("missing a value") && value.contains("variable")) return Problem.COMPOSE_VARIABLE;
        if (value.contains("invalid compose project") || value.contains("additional property")
                || value.contains("depends on undefined") || value.contains("unsupported config option"))
            return Problem.COMPOSE_INVALID;
        if (value.contains("unknown flag:") || value.contains("unknown option")) return Problem.COMMAND_OPTION;
        if (value.contains("no such container") || value.contains("container") && value.contains("is not running"))
            return Problem.CONTAINER_UNAVAILABLE;
        if (value.contains("address already in use") || value.contains("port is already allocated")) return Problem.PORT_BUSY;
        if (value.contains("no space left on device") || value.contains("disk quota exceeded")
                || value.contains("设备上没有空间") || value.contains("超出磁盘配额")) return Problem.DISK_FULL;
        if (value.contains("read-only file system")) return Problem.READ_ONLY;
        if (value.contains("permission denied") || value.contains("operation not permitted")) return Problem.PERMISSION;
        if (value.contains("no such file or directory") || value.contains("no configuration file provided")) return Problem.FILE_MISSING;
        if (value.contains("command not found") || value.endsWith(": not found") && SHELL_NOT_FOUND.matcher(value).find())
            return Problem.COMMAND_MISSING;
        return null;
    }

    private enum Problem {
        NO_SOURCE_RESOURCES(4, "V2 资源目录中没有可归档的资源。", "请核对 V2 安装目录及资源卷挂载，确认连接账号可以读取资源。"),
        DOCKER_PERMISSION(5, "连接账号没有访问 Docker 服务的权限。", "请用同一账号检查 Docker 权限及 Docker context。"),
        DOCKER_UNAVAILABLE(4, "当前连接无法访问 Docker 守护进程。", "请在目标服务器用同一账号执行 docker info，核对 Docker 服务状态和当前 Docker context。"),
        DOCKER_CONTEXT(4, "当前 Docker context 无法解析或找不到指定的连接环境。", "请用同一账号执行 docker context show，核对 DOCKER_HOST 和当前连接配置。"),
        DOCKER_API_VERSION(4, "Docker 客户端与守护进程的 API 版本不兼容。", "请用同一账号执行 docker version，核对 Client 和 Server 的版本。"),
        DOCKER_EMPTY_ID(2, "Docker 命令已执行，但未返回服务端标识。", "请用同一账号执行 docker info，确认 Server 部分可读，并核对当前 Docker context。"),
        COMPOSE_MISSING(3, "服务器上找不到可运行的 Docker Compose。", "请检查该连接账号能否运行 docker compose version。"),
        COMPOSE_SYNTAX(3, "Compose 配置存在 YAML 语法错误。", "请核对部署的 Compose YAML 格式后重试。"),
        COMPOSE_VARIABLE(3, "Compose 配置缺少所需变量，或变量格式无效。", "请核对部署使用的环境变量和 .env 配置。"),
        COMPOSE_INVALID(2, "Compose 服务配置无效或引用了未定义的服务。", "请核对主配置、配套配置文件及 Compose 版本。"),
        COMMAND_OPTION(2, "当前工具不支持执行所用的命令选项。", "请核对目标工具的版本。识别 Compose 配置需要支持 JSON 输出的 Compose。"),
        CONTAINER_UNAVAILABLE(3, "目标容器不存在或尚未运行。", "请核对部署的容器及运行状态后重试。"),
        PORT_BUSY(3, "需要使用的端口已被占用。", "请核对目标端口及正在使用该端口的服务。"),
        DISK_FULL(3, "写入磁盘时空间不足或已达到配额。", "请检查操作所在磁盘的可用空间及配额。"),
        READ_ONLY(3, "操作涉及只读文件系统。", "请核对目标挂载的读写权限。"),
        PERMISSION(1, "当前连接账号缺少执行命令或访问文件的权限。", "请核对连接账号对相关目录、文件和服务的权限。"),
        FILE_MISSING(1, "执行所需的文件或目录不存在。", "请核对安装目录及对应部署文件是否完整。"),
        COMMAND_MISSING(1, "目标环境缺少执行所需的命令。", "请核对该步骤使用的工具是否已安装，且当前账号能够找到它。"),
        UNKNOWN(0, "命令返回了错误输出，系统未能识别具体原因。", "请用原连接账号复核失败环节，并在服务器查看命令提示。");

        private final int priority;
        private final String reason;
        private final String advice;

        Problem(int priority, String reason, String advice) {
            this.priority = priority;
            this.reason = reason;
            this.advice = advice;
        }
    }
}
