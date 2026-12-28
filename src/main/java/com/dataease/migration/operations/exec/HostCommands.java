package com.dataease.migration.operations.exec;

import com.dataease.migration.model.ServerInfo;
import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.service.CommandFailure;
import com.dataease.migration.service.MigrationService;
import com.dataease.migration.service.SshCommandExecutor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

@Component
public class HostCommands {
    private static final String STANDARD_PATH =
            "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/snap/bin";
    private static final int OUTPUT_LIMIT = 16 * 1024 * 1024;
    // Keep the original file hash for hosts already registered with a systemd machine ID.
    // Only digests leave the server. A missing identifier must never hash as an empty file.
    static final String LINUX_IDENTITY = """
            identity_hash() {
                [ -f "$1" ] && [ -r "$1" ] || return 1
                valid_id=$(tr -d '-' < "$1" 2>/dev/null) || return 1
                case "$valid_id" in
                    *[!0-9a-fA-F]*|00000000000000000000000000000000|FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF|ffffffffffffffffffffffffffffffff) return 1 ;;
                esac
                [ "${#valid_id}" = 32 ] || return 1
                digest=$(sha256sum "$1" 2>/dev/null) || return 1
                printf '%s' "${digest%% *}"
            }
            hardware_identity() {
                if [ "${OPERATIONS_LOCAL_HOST:-}" = true ]; then
                    [ -n "${DEOPS_HARDWARE_DIGEST:-}" ] && printf '%s' "$DEOPS_HARDWARE_DIGEST"
                    return
                fi
                identity_hash /sys/class/dmi/id/product_uuid
            }
            machine_identity() {
                # Never replace a previously assigned host ID during a check.
                if [ "${OPERATIONS_LOCAL_HOST:-}" = true ]; then
                    if [ -n "${2:-}" ] && [ "$2" = "${DEOPS_HARDWARE_DIGEST:-}" ]; then hardware_identity; return; fi
                    method=GET
                    [ "${1:-}" != register ] || method=POST
                    found=$(curl --noproxy '*' -fsS --max-time 5 --unix-socket /run/dataease-host/docker.sock \
                        -X "$method" http://localhost/deops/identity) || return 1
                    [ -z "${2:-}" ] || [ "$found" = "$2" ] || return 1
                    printf '%s' "$found"
                    return
                fi
                if [ -n "${2:-}" ]; then
                    for source in /etc/machine-id /var/lib/dbus/machine-id /sys/class/dmi/id/product_uuid /opt/dataease-operations/host-id; do
                        case "$source" in
                            /opt/*) [ ! -L /opt/dataease-operations ] && [ ! -L "$source" ] || continue ;;
                        esac
                        found=$(identity_hash "$source") && [ "$found" = "$2" ] && printf '%s' "$found" && return
                    done
                    return 1
                fi
                marker=/opt/dataease-operations/host-id
                if [ -e "$marker" ] || [ -L "$marker" ]; then
                    [ ! -L /opt/dataease-operations ] && [ ! -L "$marker" ] && identity_hash "$marker"
                    return
                fi
                identity_hash /etc/machine-id && return
                identity_hash /var/lib/dbus/machine-id && return
                hardware_identity && return
                [ "${1:-}" = register ] || return 1
                command -v sha256sum >/dev/null && [ -r /proc/sys/kernel/random/uuid ] || return 1
                (
                    umask 077
                    base=/opt/dataease-operations
                    [ ! -L "$base" ] && mkdir -p "$base" 2>/dev/null || exit 1
                    tmp=$(mktemp "$base/.host-id.XXXXXXXX") || exit 1
                    trap 'rm -f -- "$tmp"' EXIT
                    cat /proc/sys/kernel/random/uuid > "$tmp" || exit 1
                    ln "$tmp" "$marker" 2>/dev/null || [ -f "$marker" ] || exit 1
                    [ ! -L "$marker" ] && identity_hash "$marker"
                )
            }
            """;

    static final boolean HOST_AGENT = "true".equals(System.getenv("OPERATIONS_LOCAL_HOST"));
    // An explicit opt-out also protects previously registered local instances
    // when a Compose deployment reuses its data volume in remote-only mode.
    public static final boolean REMOTE_ONLY = "false".equals(System.getenv("OPERATIONS_LOCAL_HOST"));
    private static final String AGENT_CURL = "curl --noproxy '*' --fail-with-body -sS --unix-socket /run/dataease-host/docker.sock ";
    static final String HOST_CONTROL = AGENT_CURL + "--max-time 5 ";
    static final String LOCAL_V2 = installationRoot("OPERATIONS_LOCAL_V2_DIR", "/opt/dataease2.0");
    static final String LOCAL_V3 = installationRoot("OPERATIONS_LOCAL_V3_DIR", "/opt/dataease3.0");
    static final List<String> LOCAL_ROOTS = List.of(LOCAL_V2, LOCAL_V3);

    static {
        if (Path.of(LOCAL_V2).startsWith(LOCAL_V3) || Path.of(LOCAL_V3).startsWith(LOCAL_V2))
            throw new IllegalArgumentException("本机 V2 和 V3 安装目录必须独立，不能相同或嵌套。");
    }

    private static String installationRoot(String key, String fallback) {
        String value = HOST_AGENT ? System.getenv(key) : null;
        if (value == null || value.isEmpty()) return fallback;
        String dir = path(value);
        if (Path.of(dir).getNameCount() < 2 || dir.contains(":") || !dir.equals(value.replaceFirst("/+$", "")))
            throw new IllegalArgumentException("请核对 " + key + " 中的 DataEase 安装目录。");
        return dir;
    }

    public static String installDirectory(Map<String, Object> config, boolean v2) {
        if (managedLocal(config)) return v2 ? LOCAL_V2 : LOCAL_V3;
        return v2 ? "/opt/dataease2.0" : "/opt/dataease3.0";
    }

    public static boolean managedLocal(Map<String, Object> config) {
        return HOST_AGENT && "local".equals(config.get("connection"));
    }

    private static void requireLocalMount(Map<String, Object> instance) {
        if (managedLocal(instance) && !text(instance, "path", "").isBlank()
                && !LOCAL_ROOTS.contains(text(instance, "path", "")))
            throw OperationDiagnostic.failure("读取安装目录", "核对本机 Compose 挂载",
                    "这个目录未挂载到运维中心，请从下拉列表选择已挂载的目录。",
                    "在运维中心原部署目录的 .env 中将 OPERATIONS_LOCAL_V2_DIR 或 OPERATIONS_LOCAL_V3_DIR 设为实际安装目录。等运维任务结束，在该目录执行 docker compose up -d migration，保留原启动参数，再刷新页面。");
    }

    void requireLocalAgent(Map<String, Object> instance) throws Exception {
        if (!managedLocal(instance)) return;
        requireLocalMount(instance);
        try {
            if ("ready".equals(capture(instance, Map.of(), HOST_CONTROL + "http://localhost/deops/ready"))) return;
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (Exception unavailable) {
            // The proxy may be stopped or its socket missing. Never fall back to the container's Docker context.
        }
        String container = System.getenv("DEOPS_SETUP_CONTAINER");
        String logs = container != null && container.matches("[0-9a-f]{12}")
                ? "在运维中心服务器执行 docker logs --tail 100 " + container
                : "在运维中心原部署目录执行 docker compose logs --tail 100 migration（保留原项目名和配置参数）";
        throw OperationDiagnostic.failure("连接本机执行组件", "运维中心本机管理",
                "本机执行组件未就绪，无法访问宿主机 Docker。",
                logs + "，检查 Docker 服务和本机挂载。");
    }

    String nativeLauncher(Map<String, Object> instance, Map<String, String> credentials, String action, String original) throws Exception {
        String root = path(text(instance, "path", "")), project = text(instance, "composeProject", "");
        if (!project.matches("[a-z0-9][a-z0-9_-]{0,62}") || !root.matches(".+/dataease[23][.]0"))
            throw new IllegalArgumentException("无法核对 dectl 对应的项目名和原厂安装目录。");
        String command;
        if (HostCommands.managedLocal(instance))
            command = HostCommands.localDectl(root, action + "?project=" + project + "&original=" + original);
        else try (var script = HostCommands.class.getResourceAsStream("/operations/migration-dectl.sh")) {
            if (script == null) throw new IllegalStateException("缺少 dectl 接管程序。");
            command = "bash -c " + quote(new String(script.readAllBytes(), StandardCharsets.UTF_8))
                    + " dectl " + quote(action) + " " + quote(root) + " " + quote(root)
                    + " " + quote(project) + " " + quote(sha256(vendorDectlProgram())) + " /usr/local/bin /usr/bin " + quote(original);
        }
        return capture(instance, credentials, command).strip();
    }

    static final Set<String> PREVIOUS_DECTL_SHA256 = Set.of(
            "e0fa8a48f8f6785a43f69852d90d3e7915c5dac270896467b7d0ca5e8ebc9026",
            "708a6452aee6e132428fe4c743200885c2902d21097d20100ae24b7bb7c6a7d7",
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

    static byte[] vendorDectlProgram() throws java.io.IOException {
        try (var resource = HostCommands.class.getResourceAsStream("/operations/vendor-dectl.sh")) {
            if (resource == null) throw new IllegalStateException("缺少受管 dectl 程序。");
            return resource.readAllBytes();
        }
    }

    static String sha256(byte[] content) throws java.security.NoSuchAlgorithmException {
        return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
    }

    static String localDectl(String root, String action) {
        return localOperation(root, "dectl", action);
    }

    static String localFiles(Map<String, Object> i, String action) {
        if (!managedLocal(i)) throw new IllegalArgumentException("仅限本机管理。");
        return localOperation(path(text(i, "path", "")), "files", action);
    }

    private static String localOperation(String root, String group, String action) {
        if (!LOCAL_ROOTS.contains(root)) throw new IllegalArgumentException("请使用本机已挂载的安装目录。");
        // Keep the response on stdout for successful calls. On failure send the
        // agent's marker to stderr where capture() classifies command errors.
        String control = "files".equals(group) ? AGENT_CURL + "--max-time 3600 " : HOST_CONTROL;
        return "(result=$(" + control + "-X POST "
                + quote("http://localhost/deops/" + group + "/" + (root.equals(LOCAL_V2) ? "v2" : "v3") + "/" + action)
                + ") && printf '%s' \"$result\" || { rc=$?; printf '%s\\n' \"$result\" >&2; exit \"$rc\"; })";
    }
    public static final String COMPOSE =
            "sh -c 'if docker compose version >/dev/null 2>&1; then exec docker compose \"$@\"; "
                    + "elif docker-compose version >/dev/null 2>&1; then exec docker-compose \"$@\"; "
                    + "else echo \"服务器未安装可运行的 Docker Compose\" >&2; exit 127; fi' compose";
    private final SshCommandExecutor ssh;
    private final long timeout;

    public HostCommands(
            SshCommandExecutor ssh,
            @Value("${migration.ssh.command-timeout-millis:3600000}") long timeout) {
        this.ssh = ssh;
        this.timeout = timeout;
    }

    public ServerInfo server(Map<String, Object> instance, Map<String, String> credentials) {
        String auth =
                credentials.getOrDefault(
                        "sshAuth",
                        text(
                                instance,
                                "sshAuth",
                                credentials.getOrDefault("privateKey", "").isBlank()
                                        ? "password"
                                        : "key"));
        String mode = text(instance, "connection", "ssh");
        if (REMOTE_ONLY && !"ssh".equals(mode))
            throw OperationDiagnostic.failure("连接服务器", "运维中心部署方式", "当前仅支持通过 SSH 管理服务器。",
                    "请使用 SSH 连接，或切回默认的本机管理配置以管理本机。");
        requireLocalMount(instance);
        String portValue = credentials.getOrDefault("sshPort", text(instance, "sshPort", "22"));
        int port = "local".equals(mode) || portValue.isBlank() ? 22 : Integer.parseInt(portValue);
        return new ServerInfo(
                text(instance, "host", "127.0.0.1"),
                credentials.getOrDefault("sshUser", text(instance, "sshUser", "root")),
                auth.equals("key") ? null : credentials.get("sshPassword"),
                port,
                text(instance, "path", ""),
                auth.equals("key") ? credentials.get("privateKey") : null,
                credentials.get("passphrase"),
                credentials.get("hostKey"),
                mode);
    }

    SshCommandExecutor.CommandScope commandScope() {
        return ssh.commandScope();
    }

    public String capture(Map<String, Object> i, Map<String, String> c, String command)
            throws Exception {
        ServerInfo server = server(i, c);
        if (!MigrationService.isLocalServer(server))
            return ssh.capture(server, remoteCommand(command), OUTPUT_LIMIT);
        StringBuilder b = new StringBuilder();
        runLocal(
                command,
                line -> {
                    if (line.length() >= OUTPUT_LIMIT - b.length()) throw new IllegalStateException("命令输出过大");
                    b.append(line).append('\n');
                }, false);
        return b.toString().stripTrailing();
    }

    public void run(
            Map<String, Object> i, Map<String, String> c, String command, Consumer<String> log)
            throws Exception {
        ServerInfo server = server(i, c);
        if (!MigrationService.isLocalServer(server)) {
            ssh.run(server, remoteCommand(command), log);
            return;
        }
        runLocal(command, log, true);
    }

    private static String remoteCommand(String command) {
        return "export PATH=\"${PATH:+$PATH:}" + STANDARD_PATH + "\"\n" + command;
    }

    private void runLocal(String command, Consumer<String> log, boolean streamOutput) throws Exception {
        // BusyBox ash checks mode bits directly for test -r/-w and ignores named ACLs.
        Process process =
                new ProcessBuilder(HOST_AGENT ? "/bin/bash" : "/bin/sh", "-c", command).redirectErrorStream(streamOutput).start();
        ExecutorService reader =
                Executors.newFixedThreadPool(
                        streamOutput ? 1 : 2,
                        r -> {
                            Thread t = new Thread(r, "ops-process-reader");
                            t.setDaemon(true);
                            return t;
                        });
        try {
            var diagnostics = new CommandFailure.Output();
            Future<?> stdout = reader.submit(() -> CommandFailure.readLines(process.getInputStream(), line -> {
                if (streamOutput) diagnostics.inspect(line);
                log.accept(line);
            }));
            Future<?> stderr = streamOutput ? null : reader.submit(() ->
                    CommandFailure.readLines(process.getErrorStream(), diagnostics::inspect));
            if (!process.waitFor(timeout, TimeUnit.MILLISECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                throw new IllegalStateException("本机命令执行超时，已终止进程");
            }
            stdout.get(5, TimeUnit.SECONDS);
            if (stderr != null) stderr.get(5, TimeUnit.SECONDS);
            if (process.exitValue() != 0)
                throw diagnostics.failure(false, process.exitValue());
        } finally {
            process.destroyForcibly();
            reader.shutdownNow();
        }
    }

    void verifySftp(Map<String, Object> i, Map<String, String> c) throws Exception {
        var server = server(i, c);
        if (!MigrationService.isLocalServer(server)) ssh.verifySftp(server);
    }

    public void upload(Map<String, Object> i, Map<String, String> c, Path local, String remote)
            throws Exception {
        if (MigrationService.isLocalServer(server(i, c)))
            Files.copy(local, Path.of(remote), StandardCopyOption.REPLACE_EXISTING);
        else ssh.upload(server(i, c), local, remote);
    }

    public void upload(Map<String, Object> i, Map<String, String> c, Path local, String remote,
            LongConsumer progress) throws Exception {
        var server = server(i, c);
        if (MigrationService.isLocalServer(server))
            Files.copy(local, Path.of(remote), StandardCopyOption.REPLACE_EXISTING);
        else ssh.upload(server, local, remote, progress);
    }

    public void download(Map<String, Object> i, Map<String, String> c, String remote, Path local)
            throws Exception {
        if (MigrationService.isLocalServer(server(i, c)))
            Files.copy(Path.of(remote), local, StandardCopyOption.REPLACE_EXISTING);
        else ssh.download(server(i, c), remote, local);
    }

    // The address comes from Docker's verified published binding, never from a user-supplied URL.
    ContainerApplicationHttp.Response publishedLoginKey(Map<String, Object> instance,
            Map<String, String> credentials, String address, int port) throws Exception {
        return publishedGet(instance, credentials, address, port, "/de2api/dekey");
    }

    ContainerApplicationHttp.Response publishedVersion(Map<String, Object> instance,
            Map<String, String> credentials, String address, int port) throws Exception {
        return publishedGet(instance, credentials, address, port, "/de2api/license/version");
    }

    private ContainerApplicationHttp.Response publishedGet(Map<String, Object> instance,
            Map<String, String> credentials, String address, int port, String endpoint) throws Exception {
        ServerInfo server = server(instance, credentials);
        try (var route = MigrationService.isLocalServer(server) ? null : ssh.forward(server, address, port)) {
            var uri = new java.net.URI("http", null, route == null ? address : "127.0.0.1",
                    route == null ? port : route.port(), endpoint, null, null);
            var request = (java.net.HttpURLConnection) uri.toURL().openConnection(java.net.Proxy.NO_PROXY);
            request.setInstanceFollowRedirects(false);
            request.setUseCaches(false);
            request.setConnectTimeout(3000);
            request.setReadTimeout(5000);
            request.setRequestProperty("Connection", "close");
            try {
                int status = request.getResponseCode();
                if (status != 200) return new ContainerApplicationHttp.Response(status, new byte[0]);
                try (var in = request.getInputStream()) {
                    return new ContainerApplicationHttp.Response(status, in.readNBytes(8193));
                }
            } catch (java.io.IOException failure) {
                if (route != null && route.administrativelyProhibited())
                    throw forwardingDenied("业务端口", port).asFailure(failure);
                throw failure;
            } finally {
                request.disconnect();
            }
        }
    }

    static OperationDiagnostic forwardingDenied(String service, int port) {
        return new OperationDiagnostic("SSH 端口转发", "服务器拒绝转发到" + service + " " + port + "。",
                "请核对 SSH 账号的 AllowTcpForwarding 和 PermitOpen 设置。", "");
    }

    SshCommandExecutor.LocalForward forwardDatabase(Map<String, Object> instance,
            Map<String, String> credentials, String destination) throws Exception {
        ServerInfo server = server(instance, credentials);
        if (MigrationService.isLocalServer(server))
            throw new IllegalArgumentException("无法为本机连接建立 SSH 隧道。请核对实例的连接方式和内置 MySQL 容器网络。");
        return ssh.forward(server, destination, 3306);
    }

    public static boolean uncertainCompletion(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Throwable> chain = new ArrayList<>();
        Deque<Throwable> pending = new ArrayDeque<>();
        if (failure != null) pending.add(failure);
        while (!pending.isEmpty()) {
            Throwable cause = pending.removeFirst();
            if (!seen.add(cause)) continue;
            chain.add(cause);
            if (cause.getCause() != null) pending.add(cause.getCause());
            Collections.addAll(pending, cause.getSuppressed());
        }
        boolean sshFailure =
                chain.stream()
                        .anyMatch(
                                cause -> cause.getClass().getName().startsWith("com.jcraft.jsch."));
        for (Throwable cause : chain) {
            // A readiness deadline is local. Still examine any suppressed cleanup failures.
            if (OperationDiagnostic.completedReadinessProbe(cause)) continue;
            if (cause instanceof com.jcraft.jsch.SftpException sftp
                    && (sftp.id == com.jcraft.jsch.ChannelSftp.SSH_FX_NO_CONNECTION
                            || sftp.id == com.jcraft.jsch.ChannelSftp.SSH_FX_CONNECTION_LOST))
                return true;
            if (cause instanceof TimeoutException
                    || cause instanceof InterruptedException
                    || cause instanceof java.io.InterruptedIOException
                    || cause instanceof java.net.SocketException
                    || cause instanceof java.nio.channels.AsynchronousCloseException
                    || cause instanceof CancellationException
                    || sshFailure && cause instanceof java.io.EOFException) return true;
            if (cause instanceof java.sql.SQLException sql
                    && sql.getSQLState() != null
                    && sql.getSQLState().startsWith("08")) return true;
            String type = cause.getClass().getName().toLowerCase(Locale.ROOT);
            if (type.contains("communications") || type.contains("timeout")) return true;
            String message =
                    cause.getMessage() == null ? "" : cause.getMessage().toLowerCase(Locale.ROOT);
            if (message.contains("超时")
                    || message.contains("timed out")
                    || message.contains("timeout")
                    || message.contains("interrupted")
                    || message.contains("connection reset")
                    || message.contains("connection is closed")
                    || message.contains("connection lost")
                    || message.contains("connection is lost")
                    || message.contains("broken pipe")
                    || message.contains("session is down")
                    || message.contains("session is closed")
                    || message.contains("session is not connected")
                    || message.contains("socket is closed")
                    || message.contains("ssh") && (message.contains("断开") || message.contains("中断"))
                    || message.contains("网络中断")
                    || message.contains("连接中断")) return true;
        }
        return false;
    }

    public static String text(Map<?, ?> map, String key, String fallback) {
        Object v = map.get(key);
        return v == null ? fallback : String.valueOf(v);
    }

    public static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    public static String path(String value) {
        if (value == null
                || !value.startsWith("/")
                || value.equals("/")
                || value.contains("\\")
                || value.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("安装目录须为非根目录的绝对路径");
        Path p = Path.of(value);
        if (p.getNameCount() == 0) throw new IllegalArgumentException("安装目录不能是根目录。");
        if (!p.normalize().equals(p)) throw new IllegalArgumentException("安装目录不能含相对路径段");
        return p.toString();
    }
}
