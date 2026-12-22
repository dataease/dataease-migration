package com.dataease.migration.operations.core;

import com.dataease.migration.service.CommandFailure;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.SftpException;

import java.net.*;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.*;
import java.util.concurrent.TimeoutException;

/** Operator-facing details derived from known failures, excluding raw commands and service output. */
public record OperationDiagnostic(String step, String reason, String advice, String code, boolean retainDetails, String check) {
    private static final String VIEW_LOG = "请在平台运行日志中按诊断编号查看异常类型和调用堆栈。";

    public static OperationDiagnostic unexpected(String step) {
        return new OperationDiagnostic(step, "服务端未能完成本次请求。", VIEW_LOG, "");
    }

    public OperationDiagnostic(String step, String reason, String advice, String code) {
        this(step, reason, advice, code, true, "");
    }

    @FunctionalInterface
    public interface Checked<T> { T run() throws Exception; }

    public static <T> T at(String step, Checked<T> action) throws Exception {
        return at(step, "", action);
    }

    public static <T> T at(String step, String check, Checked<T> action) throws Exception {
        try {
            return action.run();
        } catch (Exception failure) {
            if (failure instanceof StepFailure) throw failure;
            var detail = find(failure);
            if (detail == null || detail.step().startsWith("SSH")) throw failure;
            throw new StepFailure(new OperationDiagnostic(step, detail.reason(), detail.advice(), detail.code(),
                    detail.retainDetails(), detail.check().isBlank() ? check : detail.check()), failure);
        }
    }

    public static IllegalStateException failure(String step, String check, String reason, String advice) {
        return new StepFailure(new OperationDiagnostic(step, reason, advice, "", true, check), null);
    }

    /** The read-only startup polling loop ended locally after the last probe returned. */
    public IllegalStateException readinessFailure() {
        return new ReadinessFailure(this);
    }

    public static boolean completedReadinessProbe(Throwable error) {
        return error instanceof ReadinessFailure;
    }

    public IllegalStateException asFailure() {
        return asFailure(null);
    }

    public IllegalStateException asFailure(Throwable cause) {
        return new StepFailure(this, cause);
    }

    /** Preserve JDBC rollback and the original cause, without publishing SQL or row values. */
    public SQLException asSqlFailure(SQLException cause) {
        return new SQLException(summary(), cause == null ? null : cause.getSQLState(),
                cause == null ? 0 : cause.getErrorCode(), asFailure(cause));
    }

    public String summary() {
        return step + "失败。" + reason;
    }

    public String logMessage() {
        return summary() + (code.isBlank() ? "" : "（" + code + "）") + (advice.isBlank() ? "" : " " + advice);
    }

    public String retainedMessage() {
        if (VIEW_LOG.equals(advice)) return summary();
        String message = retainDetails ? logMessage() : step + "失败。请在操作界面核对配置和错误详情。";
        return check.isBlank() ? message : message + " 检查项 · " + check;
    }

    public Map<String, String> view(String reference) {
        return Map.of("step", step, "reason", reason, "advice", advice, "code", code,
                "reference", reference, "check", check);
    }

    public static OperationDiagnostic find(Throwable error) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        OperationDiagnostic fallback = null;
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof StepFailure failure) return failure.diagnostic;
            if (cause instanceof OperationsApiException failure && failure.diagnostic() != null) return failure.diagnostic();
            if (cause instanceof CommandFailure failure)
                return new OperationDiagnostic(failure.kind(), failure.reason(), failure.advice(), "退出码 " + failure.exitCode());
            if (cause instanceof JSchException failure) return ssh(failure);
            if (cause instanceof SftpException failure) {
                var diagnostic = switch (failure.id) {
                    case 2 -> "远端文件或目录不存在。";
                    case 3 -> "当前 SSH 账号对远端文件或目录没有传输权限。";
                    case 6, 7 -> "文件传输过程中 SSH 连接中断。";
                    default -> "SSH 文件传输请求未完成。";
                };
                return new OperationDiagnostic("SSH 文件传输", diagnostic, "请核对目标连接、文件状态和账号权限。", "SFTP 错误码 " + failure.id);
            }
            if (cause instanceof SQLException failure) {
                if (failure.getCause() instanceof StepFailure detail) return detail.diagnostic;
                if (failure instanceof org.sqlite.SQLiteException sqlite) return sqlite(sqlite);
                var diagnostic = mysql(failure);
                if (diagnostic != null) return diagnostic;
                if (Objects.toString(failure.getMessage(), "").startsWith("无法确认本机内置 MySQL 的容器归属"))
                    fallback = new OperationDiagnostic("通过本机访问内置 MySQL", "未能确定本机内置 MySQL 的容器地址。",
                            "请核对所选目录下的 Compose 项目名、MySQL 容器运行状态和容器网络。", "");
                if (Objects.toString(failure.getMessage(), "").startsWith("无法通过 SSH 访问受管的内置 MySQL")) {
                    fallback = new OperationDiagnostic("通过 SSH 访问内置 MySQL", "无法建立到内置 MySQL 的连接。",
                            "请核对内置 MySQL 容器状态与 SSH 转发权限。", "");
                }
            }
            if (cause instanceof InterruptedException)
                return new OperationDiagnostic("任务执行", "运维中心的执行线程被中断。", "请核对任务最后执行的步骤和目标服务状态。", "");
            if (cause instanceof SocketTimeoutException || cause instanceof TimeoutException)
                return new OperationDiagnostic("等待操作响应", "等待响应超时。", "请核对目标服务是否可访问，以及当前操作是否仍在执行。", "超时");
            if (cause instanceof UnknownHostException || cause instanceof NoRouteToHostException || cause instanceof ConnectException)
                return new OperationDiagnostic("网络连接", "无法连接目标地址或端口。", "请核对地址、端口和网络访问权限。", "");
            if (cause instanceof SocketException)
                return new OperationDiagnostic("网络连接", "连接中断，未收到完整的执行结果。",
                        "核对该阶段涉及的服务状态、网络连接和远端执行记录。", "");
            if (cause instanceof AccessDeniedException)
                return new OperationDiagnostic("访问文件", "服务账号没有访问所需文件的权限。", "请核对文件所属账号及读写权限。", "");
            if (cause instanceof NoSuchFileException)
                return new OperationDiagnostic("读取文件", "操作所需文件已缺失。", "请核对相关配置或文件是否完整。", "");
        }
        return fallback;
    }

    public static OperationDiagnostic sshPortTimeout(String host, int port, int timeoutMillis) {
        String address = host.matches("[A-Za-z0-9_.:\\[\\]-]{1,253}") ? host : "目标服务器";
        if (address.contains(":") && !address.startsWith("[")) address = "[" + address + "]";
        String wait = timeoutMillis % 1000 == 0 ? timeoutMillis / 1000 + " 秒" : timeoutMillis + " 毫秒";
        return new OperationDiagnostic("SSH 连接",
                "运维中心连接 " + address + ":" + port + " 超时（" + wait + "），尚未进行 SSH 认证。",
                "请先确认服务器已开机，同一 VPC 优先使用内网 IP。再检查安全组和防火墙是否放行 SSH 端口。", "TCP 连接超时");
    }

    private static OperationDiagnostic ssh(JSchException error) {
        String message = Objects.toString(error.getMessage(), "").toLowerCase(Locale.ROOT);
        if (message.contains("hostkey") || message.contains("reject host key"))
            return new OperationDiagnostic("SSH 主机身份校验", "SSH 主机指纹未受信任或与已记录值不一致。",
                    "请从服务器可信渠道核对指纹和连接地址。", "");
        if (message.contains("privatekey") || message.contains("private key"))
            return new OperationDiagnostic("SSH 私钥读取", "无法读取 SSH 私钥。", "请选择私钥文件，勿选 .pub 公钥。加密私钥还需核对口令。", "");
        if (message.contains("auth fail") || message.contains("auth cancel") || message.contains("userauth"))
            return new OperationDiagnostic("SSH 认证", "目标服务器未接受所提供的 SSH 认证。",
                    "请核对 SSH 用户、密码或私钥，以及服务器允许的认证方式。", "");
        if (error.getCause() instanceof UnknownHostException || message.contains("unknownhost"))
            return new OperationDiagnostic("SSH 主机解析", "无法解析目标 SSH 主机。", "请核对填写的 IP 或主机名。", "");
        if (message.contains("portforwarding") || message.contains("port forwarding"))
            return new OperationDiagnostic("SSH 端口转发", "无法建立访问实例服务所需的 SSH 转发。", "请核对 SSH 账号的 TCP 转发权限。", "");
        if (error.getCause() instanceof NoRouteToHostException)
            return new OperationDiagnostic("SSH 连接", "运维中心无法到达目标服务器。", "请核对目标地址和两台服务器之间的网络路由。", "");
        if (message.contains("refused"))
            return new OperationDiagnostic("SSH 连接", "目标 SSH 端口拒绝连接。", "请核对端口，确认 SSH 服务已启动且允许连接。", "");
        if (message.contains("socket is not established") && error.getCause() instanceof SocketTimeoutException)
            return new OperationDiagnostic("SSH 连接", "运维中心连接目标 SSH 端口超时，尚未进行 SSH 认证。",
                    "请先确认服务器已开机、地址和 SSH 端口正确，再检查安全组和防火墙。", "TCP 连接超时");
        if (message.contains("timeout") || message.contains("timed out") || error.getCause() instanceof SocketTimeoutException)
            return new OperationDiagnostic("SSH 连接", "等待 SSH 服务响应超时。", "请核对 SSH 服务状态和服务器负载。", "超时");
        if (error.getCause() instanceof ConnectException)
            return new OperationDiagnostic("SSH 连接", "运维中心无法连接目标 SSH 端口。", "请核对端口和安全组的访问来源。", "");
        if (message.contains("algorithm negotiation fail"))
            return new OperationDiagnostic("SSH 握手", "未能协商双方支持的 SSH 算法。", "请核对服务器 SSH 的密钥及算法配置。", "");
        return new OperationDiagnostic("SSH 连接", "未能建立 SSH 会话。", "请核对目标地址、端口、主机指纹和认证信息。", "");
    }

    private static OperationDiagnostic sqlite(org.sqlite.SQLiteException failure) {
        String code = failure.getResultCode().name();
        String message = Objects.toString(failure.getMessage(), "");
        String reason = switch (failure.getErrorCode() & 255) {
            case 5, 6 -> "数据库正被占用，请检查是否有其他进程在写入同一数据卷。";
            case 8 -> "数据库只读，请检查数据卷挂载方式和写入权限。";
            case 10, 14 -> "无法读写数据库，请检查数据卷及文件权限。";
            case 11, 26 -> "数据库文件格式异常，请保留数据卷并检查数据库完整性。";
            case 13 -> "存储空间不足，请检查数据卷可用空间。";
            default -> message.contains("no such table:") || message.contains("no such column:")
                    ? "缺少所需的表或字段，请核对数据卷和运维中心版本。"
                    : "请检查数据卷状态和数据库错误码。";
        };
        return new OperationDiagnostic("访问运维中心 SQLite 数据库", reason, "", code);
    }

    private static OperationDiagnostic mysql(SQLException error) {
        if (error.getClass().getName().startsWith("org.sqlite.")) return null;
        int number = error.getErrorCode();
        String state = Objects.toString(error.getSQLState(), "");
        String code = number != 0 ? "MySQL 错误码 " + number : "";
        if (state.matches("[A-Z0-9]{5}")) code += (code.isBlank() ? "" : " · ") + "SQLState " + state;
        if (error instanceof SQLTimeoutException)
            return new OperationDiagnostic("读取 MySQL", "等待数据库响应超时。", "请核对数据库负载、连接和当前执行状态。", code);
        return switch (number) {
            case 1045 -> new OperationDiagnostic("MySQL 登录", "MySQL 拒绝了登录。", "请核对数据库用户名、密码及该账号允许的来源主机。", code);
            case 1044, 1142, 1143, 1227 -> new OperationDiagnostic("MySQL 权限校验", "当前数据库账号缺少执行所需的权限。", "请核对该账号在目标库上的授权。", code);
            case 1049 -> new OperationDiagnostic("选择 MySQL 数据库", "填写的数据库在目标 MySQL 服务中不存在。", "请核对数据库名称与连接指向的 MySQL 实例。", code);
            case 1054, 1146 -> new OperationDiagnostic("读取 MySQL 表结构", number == 1146 ? "所需的表不存在。" : "找不到所需的字段。",
                    "请核对 DataEase 元数据库的版本、表结构和升级记录。", code);
            case 1050, 1060, 1061 -> new OperationDiagnostic("变更 MySQL 表结构", "要创建的表、字段或索引已存在。",
                    "核对目标库是否已执行过相关升级脚本，检查表结构和升级记录。", code);
            case 1062 -> new OperationDiagnostic("写入 MySQL 数据", "写入的数据与已有主键或唯一索引冲突。",
                    "核对失败表的主键、唯一索引和字符排序规则，检查是否有重复数据。", code);
            case 1064 -> new OperationDiagnostic("执行 MySQL 语句", "MySQL 无法解析当前语句。",
                    "核对两端 MySQL 版本、SQL 模式和失败阶段涉及的表结构或升级脚本。", code);
            case 1265, 1366, 1406 -> new OperationDiagnostic("写入 MySQL 数据", "字段值无法转换为目标类型或超过长度限制。",
                    "对比两端字段类型、长度、字符集和 SQL 模式。", code);
            case 1451, 1452 -> new OperationDiagnostic("写入 MySQL 数据", "关联记录不满足外键约束。",
                    "检查关联表的主外键、引用记录和写入顺序。", code);
            case 1040, 1203 -> new OperationDiagnostic("MySQL 连接", "数据库连接数已达上限。", "请核对连接配额和数据库负载。", code);
            case 1129, 1130 -> new OperationDiagnostic("MySQL 连接", "MySQL 拒绝了来自当前主机的连接。", "请核对来源主机的访问授权及服务器状态。", code);
            case 1205, 1213 -> new OperationDiagnostic("MySQL 操作", "操作遇到锁等待超时或死锁。", "请核对数据库中是否有其他事务占用相关数据。", code);
            case 2002, 2003, 2006, 2013 -> mysqlNetwork(error, code);
            default -> state.startsWith("08") ? mysqlNetwork(error, code) : number == 0 ? null
                    : new OperationDiagnostic("执行 MySQL 操作", "数据库返回错误，当前操作未完成。",
                            "请按错误码和失败时间核对 MySQL 服务日志。", code);
        };
    }

    private static OperationDiagnostic mysqlNetwork(SQLException error, String code) {
        String reason = "无法建立或维持与 MySQL 的连接。";
        String advice = "请按检查项核对 MySQL 运行状态、监听端口和访问路径。";
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = error.getCause(); cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof UnknownHostException)
                return new OperationDiagnostic("MySQL 连接", "无法解析 MySQL 主机名。",
                        "请核对填写的数据库主机名和连接发起端的 DNS。", code);
            if (cause instanceof NoRouteToHostException)
                return new OperationDiagnostic("MySQL 连接", "连接发起端无法路由到 MySQL。",
                        "请按检查项核对数据库所在网段、路由和防火墙。", code);
            if (cause instanceof SocketTimeoutException)
                return new OperationDiagnostic("MySQL 连接", "等待 MySQL 响应超时。", advice, code);
            if (cause instanceof ConnectException && Objects.toString(cause.getMessage(), "")
                    .toLowerCase(Locale.ROOT).contains("refused"))
                return new OperationDiagnostic("MySQL 连接", "MySQL 目标端口拒绝了 TCP 连接。", advice, code);
        }
        return new OperationDiagnostic("MySQL 连接", reason, advice, code);
    }

    private static final class ReadinessFailure extends StepFailure {
        private ReadinessFailure(OperationDiagnostic diagnostic) {
            super(diagnostic, null);
        }
    }

    private static class StepFailure extends IllegalStateException {
        private final OperationDiagnostic diagnostic;

        private StepFailure(OperationDiagnostic diagnostic, Throwable cause) {
            super(diagnostic.logMessage(), cause);
            this.diagnostic = diagnostic;
        }
    }
}
