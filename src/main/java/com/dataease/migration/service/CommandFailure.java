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
    private static final Pattern BIND_PORT = Pattern.compile(
            "(?:bind (?:for |host port (?:for )?)|listen (?:tcp|udp)[46]? )(?:[0-9.]+|\\[[0-9a-f:.]+])?:(\\d{1,5})(?!\\d)");
    private static final Pattern SHELL_NOT_FOUND = Pattern.compile("(?:^|/)(?:sh|bash):.*: not found");
    private static final Pattern AGENT_MARKER = Pattern.compile("\\[DEOPS_HOST:([A-Z_]{1,24}):([A-Z_]{1,24})\\]");
    private static final String HOST_AGENT = "本机执行组件";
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
    public boolean hostRefused() { return HOST_AGENT.equals(kind); }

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
        private String agentAction;
        private AgentProblem agentProblem;
        private String yamlLine;
        private int busyPort;
        private boolean hasOutput;

        public void inspect(String line) {
            // Only retain known categories and numeric locations, never raw output or addresses.
            String sample = line.substring(0, Math.min(line.length(), 4096));
            if (agentProblem == null && sample.contains("[DEOPS_HOST:")) {
                var marker = AGENT_MARKER.matcher(sample);
                if (marker.find()) {
                    agentAction = actionName(marker.group(1));
                    agentProblem = AgentProblem.fromCode(marker.group(2));
                }
            }
            String value = sample.toLowerCase(Locale.ROOT);
            if (value.isBlank()) return;
            hasOutput = true;
            Problem found = classify(value);
            if (found == null || problem != null && found.priority < problem.priority) return;
            if (found == Problem.COMPOSE_SYNTAX && yamlLine == null) {
                var match = YAML_LINE.matcher(value);
                if (match.find()) yamlLine = match.group(1);
            }
            if (found == Problem.PORT_BUSY && busyPort == 0) {
                var match = BIND_PORT.matcher(value);
                if (match.find()) {
                    int port = Integer.parseInt(match.group(1));
                    if (port > 0 && port <= 65535) busyPort = port;
                }
            }
            if (problem == null || found.priority > problem.priority) problem = found;
        }

        public CommandFailure failure(boolean remote, int exitCode) {
            if (!remote && agentProblem != null)
                return new CommandFailure(HOST_AGENT, exitCode, "无法" + agentAction + "。" + agentProblem.reason, agentProblem.advice);
            Problem diagnosed = problem;
            if (diagnosed == null) diagnosed = switch (exitCode) {
                case 126 -> Problem.PERMISSION;
                case 127 -> Problem.COMMAND_MISSING;
                default -> Problem.UNKNOWN;
            };
            String reason = diagnosed == Problem.COMPOSE_SYNTAX && yamlLine != null
                    ? "Compose 配置第 " + yamlLine + " 行附近有语法错误。" : diagnosed.reason;
            if (diagnosed == Problem.PORT_BUSY && busyPort != 0)
                return new CommandFailure(remote ? "远程命令" : "本机命令", exitCode,
                        "目标服务器的 " + busyPort + " 端口已被占用。", "请改用空闲端口，或释放该端口后重试。");
            if (diagnosed == Problem.UNKNOWN && !hasOutput)
                reason = "命令退出时没有返回错误输出。";
            if (diagnosed == Problem.DISK_FULL && remote)
                return new CommandFailure("远程命令", exitCode, "目标服务器写入空间不足或已达到配额。",
                        "请检查目标服务器的工作目录、数据卷和 Docker 存储所在分区的可用容量、inode 与配额。");
            return new CommandFailure(remote ? "远程命令" : "本机命令", exitCode, reason, diagnosed.advice);
        }
    }

    // Translate only fixed codes. Docker and Compose may wrap the same refusal
    // in different messages that also contain private paths and command output.
    private static String actionName(String action) {
        return switch (action) {
            case "CREATE" -> "创建容器";
            case "JSON" -> "读取容器信息";
            case "LOGS" -> "读取容器日志";
            case "STATS" -> "读取容器资源用量";
            case "START" -> "启动容器";
            case "STOP", "KILL" -> "停止容器";
            case "RESTART" -> "重启容器";
            case "RENAME" -> "重命名容器";
            case "WAIT" -> "等待容器退出";
            case "CONTAINER" -> "操作容器";
            case "ARCHIVE" -> "传输容器文件";
            case "EXEC" -> "在容器内执行命令";
            case "NETWORK" -> "配置容器网络";
            case "IMAGE" -> "操作镜像";
            case "FILES" -> "处理本机部署文件";
            case "DECTL" -> "更新本机 dectl";
            default -> "执行本机 Docker 操作";
        };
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

    private enum AgentProblem {
        ROOT("容器的 Compose 工作目录不在本机纳管范围内。",
                "请核对实际安装目录与运维中心挂载的 V2、V3 目录，更新挂载后重新启动 Compose 服务。"),
        CONFIG("容器引用的 Compose 文件不在安装目录内或经过符号链接。", "请核对启动该容器时使用的 Compose 文件及覆盖文件。"),
        LABEL("容器的 Compose 项目或服务标签缺失或格式无效。", "请核对是否由原安装目录下的 Compose 配置启动。"),
        ONE_OFF("该容器是 Compose 临时任务。", "请使用正式部署的服务容器。"),
        PROJECT_RECORD("安装目录中的项目记录无法读取或格式无效。", "请核对原部署文件的完整性与读取权限。"),
        PROJECT("容器所属的 Compose 项目与安装目录中的部署记录不一致。",
                "请核对启动容器时使用的项目名和所选安装目录，确认没有混用 V2、V3 的部署文件。"),
        IMAGE("无法将该镜像识别为受支持的 DataEase 组件。", "请核对 Compose 中的镜像名称及离线包版本。"),
        INSPECT("Docker 未返回目标容器信息，无法确认归属。", "请核对容器是否已被删除或重建，刷新实例状态后再试。"),
        PRIVILEGED("服务要求以特权模式启动。", "请检查服务的 privileged 设置，以及运维中心生成的 Compose 覆盖配置是否生效。"),
        PRIVILEGE("服务要求使用受限的宿主机权限。", "请核对网络、进程隔离、设备和附加权限设置。"),
        MOUNT("挂载或文件路径超出安装目录、包含符号链接或使用了不支持的挂载方式。",
                "请核对 Compose 挂载源，使用该实例目录下的实际文件或子目录。"),
        NETWORK("无法确认网络属于当前部署。", "请核对网络的驱动类型、项目标签和隔离配置。"),
        NETWORK_PROJECT("容器与网络属于不同的 Compose 项目。", "请核对网络配置，确保 V2 与 V3 分别使用自己的网络。"),
        NETWORK_BUSY("网络仍有容器连接，无法移除。", "请核对剩余容器的归属，确认没有其他服务在使用该网络。"),
        IMAGE_DELETE("镜像不满足单独清理条件。", "请核对镜像标签和使用情况，保留共享镜像。"),
        EXEC("该服务不支持本次容器内命令。", "请核对服务角色和版本，确认容器来自当前实例的 Compose 部署。"),
        ARCHIVE("文件不在该服务允许传输的范围内。", "请核对目标容器的服务角色与版本。"),
        SCRIPT("未找到可验证的 dectl 脚本或脚本校验不一致。", "请核对安装文件是否完整，确认 dectl 未被替换。"),
        OCCUPIED("宿主机已有同名命令，未覆盖。", "请先核对现有 dectl 所属版本和实际指向。"),
        LINK("未能确认 dectl 的归属或更新结果。", "请检查现有命令指向和宿主机命令目录的写入权限。"),
        FILE_OWNER("服务归属、数据挂载或运行状态与本次操作不符。", "请在实例管理核对部署目录、容器状态和数据卷挂载。"),
        FILES("本机文件检查或读写失败。", "检查部署目录的权限、磁盘空间和符号链接，并查看 docker compose logs migration 中的操作名称。"),
        ENGINE("本机执行组件无法访问 Docker 服务。", "请检查 Docker 服务和运维中心的套接字挂载。"),
        REQUEST("本机执行组件不支持该请求。", "在运维中心部署目录执行 docker compose logs migration 查看具体原因。");

        final String reason;
        final String advice;

        AgentProblem(String reason, String advice) {
            this.reason = reason;
            this.advice = advice;
        }

        static AgentProblem fromCode(String code) {
            try { return valueOf(code); }
            catch (IllegalArgumentException unknown) { return REQUEST; }
        }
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
