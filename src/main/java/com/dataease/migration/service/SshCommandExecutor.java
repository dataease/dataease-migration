package com.dataease.migration.service;

import com.dataease.migration.model.ServerInfo;
import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.operations.core.OperationsFiles;
import com.dataease.migration.operations.core.OperationsProperties;
import com.jcraft.jsch.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

@Component
public class SshCommandExecutor {
    private static final ThreadLocal<Boolean> CONNECTION_PROBE = new ThreadLocal<>();
    private final ThreadLocal<Map<ServerInfo, Session>> transports = new ThreadLocal<>();
    private final int connectTimeoutMillis;
    private final Path pinnedHosts;
    private int commandTimeoutMillis = 3600000;
    @Value("${migration.ssh.probe-tcp-timeout-millis:5000}")
    private int probeTcpTimeoutMillis = 5000;

    public SshCommandExecutor(
            @Value("${migration.ssh.connect-timeout-millis:30000}") int timeout,
            OperationsProperties properties) {
        connectTimeoutMillis = timeout;
        pinnedHosts = properties.dataDirectory().resolve("ssh-hosts");
    }

    @Value("${migration.ssh.command-timeout-millis:3600000}")
    public void commandTimeout(int timeout) {
        commandTimeoutMillis = Math.max(1000, timeout);
    }

    /** Scope the shorter TCP deadline to synchronous instance registration and connection edits. */
    public static <T> T withConnectionProbe(Callable<T> action) throws Exception {
        if (Boolean.TRUE.equals(CONNECTION_PROBE.get())) return action.call();
        CONNECTION_PROBE.set(true);
        try {
            return action.call();
        } finally {
            CONNECTION_PROBE.remove();
        }
    }

    // Use the actual session socket. A separate port check would open a second SSH connection.
    private static final class ProbeSocketFactory implements SocketFactory {
        private final int timeout;
        private boolean timedOut;

        ProbeSocketFactory(int timeout) {
            this.timeout = timeout;
        }

        @Override public Socket createSocket(String host, int port) throws IOException {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(host, port), timeout);
                return socket;
            } catch (IOException | RuntimeException failure) {
                timedOut = failure instanceof SocketTimeoutException;
                try { socket.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        @Override public InputStream getInputStream(Socket socket) throws IOException {
            return socket.getInputStream();
        }

        @Override public OutputStream getOutputStream(Socket socket) throws IOException {
            return socket.getOutputStream();
        }
    }

    public void execute(ServerInfo server, String command, MigrationJob job) throws Exception {
        run(server, command, job::log);
    }

    public interface CommandScope extends AutoCloseable {
        @Override void close();
    }

    /** One synchronous check or task. Never share sessions across requests, worker threads
     * or credentials. Nested helpers borrow the outer scope, including during recovery. */
    public CommandScope commandScope() {
        if (transports.get() != null) return () -> {};
        Map<ServerInfo, Session> sessions = new HashMap<>();
        transports.set(sessions);
        return () -> {
            transports.remove();
            sessions.values().forEach(Session::disconnect);
            sessions.clear();
        };
    }

    private Session openTransport(ServerInfo server) throws Exception {
        var sessions = transports.get();
        if (sessions == null) return connect(server);
        // Install directories can differ on the two sides of a same-host migration.
        // A transport is bound to authentication and host trust, not to a working directory.
        ServerInfo endpoint = new ServerInfo(server.host(), server.username(), server.password(),
                server.port(), "", server.privateKey(), server.passphrase(), server.hostKey(), server.connectionMode());
        Session existing = sessions.get(endpoint);
        if (existing != null && existing.isConnected()) return existing;
        // Only the next, distinct operation can open a new connection. Never replay a command.
        Session session = connect(server);
        // A shared-database check can visit many unrelated hosts. Bound retained sessions.
        if (existing != null || sessions.size() < 4) sessions.put(endpoint, session);
        return session;
    }

    private void releaseTransport(Session connection) {
        var sessions = transports.get();
        if (sessions == null || !sessions.containsValue(connection)) connection.disconnect();
    }

    public String capture(ServerInfo server, String command) throws Exception {
        return capture(server, command, 8 * 1024 * 1024);
    }

    public String capture(ServerInfo server, String command, int limit) throws Exception {
        StringBuilder result = new StringBuilder();
        run(
                server,
                command,
                line -> {
                    if (line.length() >= limit - result.length())
                        throw new IllegalStateException("远程输出超过读取上限");
                    result.append(line).append('\n');
                });
        return result.toString().stripTrailing();
    }

    public void run(ServerInfo server, String command, Consumer<String> log) throws Exception {
        Session session = openTransport(server);
        ChannelExec channel = null;
        ExecutorService reader =
                Executors.newFixedThreadPool(
                        2,
                        r -> {
                            Thread t = new Thread(r, "ops-ssh-reader");
                            t.setDaemon(true);
                            return t;
                        });
        try {
            channel = (ChannelExec) session.openChannel("exec");
            channel.setCommand(command);
            InputStream output = channel.getInputStream();
            InputStream errors = channel.getExtInputStream();
            channel.connect(connectTimeoutMillis);
            var diagnostics = new CommandFailure.Output();
            Future<?> stdout = reader.submit(() -> CommandFailure.readLines(output, log));
            Future<?> stderr = reader.submit(() -> CommandFailure.readLines(errors, diagnostics::inspect));
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(commandTimeoutMillis);
            int delayMillis = 10;
            while (!channel.isClosed()) {
                if (System.nanoTime() > deadline)
                    throw new IllegalStateException("SSH 命令执行超时，已断开执行通道");
                if (stdout.isDone()) stdout.get();
                if (stderr.isDone()) stderr.get();
                Thread.sleep(delayMillis);
                delayMillis = Math.min(80, delayMillis * 2);
            }
            int exitStatus = channel.getExitStatus();
            if (exitStatus < 0)
                throw new java.net.SocketException("SSH 连接中断，未取得远端命令退出状态；不能确认远端进程已结束");
            stdout.get(
                    Math.max(1000, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())),
                    TimeUnit.MILLISECONDS);
            stderr.get(
                    Math.max(1000, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())),
                    TimeUnit.MILLISECONDS);
            if (exitStatus != 0) throw diagnostics.failure(true, exitStatus);
        } finally {
            if (channel != null) channel.disconnect();
            releaseTransport(session);
            reader.shutdownNow();
        }
    }

    public String readRemoteFile(ServerInfo server, String path) throws Exception {
        return capture(server, "cat " + ShellEscaper.quote(path));
    }

    public static final class LocalForward implements AutoCloseable {
        private final int port;
        private final Session session;
        private final String destination;
        private final int destinationPort;
        private final boolean shared;
        private boolean closed;

        private LocalForward(int port, Session session, boolean shared, String destination, int destinationPort) {
            this.port = port;
            this.session = session;
            this.shared = shared;
            this.destination = destination;
            this.destinationPort = destinationPort;
        }

        public int port() { return port; }

        // The local listener hides the SSH channel-open error behind a socket reset.
        // Only after a failed request, probe the same route on the existing session.
        public synchronized boolean administrativelyProhibited() {
            if (closed || !session.isConnected() || Thread.currentThread().isInterrupted()) return false;
            ChannelDirectTCPIP probe = null;
            try {
                probe = (ChannelDirectTCPIP) session.openChannel("direct-tcpip");
                probe.setHost(destination);
                probe.setPort(destinationPort);
                probe.connect(2000);
                return false;
            } catch (JSchException unavailable) {
                // JSch puts the SSH_OPEN_ADMINISTRATIVELY_PROHIBITED reason in exitStatus.
                return probe != null && probe.getExitStatus() == 1;
            } finally {
                if (probe != null) probe.disconnect();
            }
        }

        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            if (!shared) {
                session.disconnect();
                return;
            }
            try {
                session.delPortForwardingL("127.0.0.1", port);
            } catch (JSchException failure) {
                // A local database listener must never outlive its route.
                session.disconnect();
            }
        }
    }

    public LocalForward forward(ServerInfo server, String destination, int port) throws Exception {
        Session session = openTransport(server);
        try {
            int local = session.setPortForwardingL("127.0.0.1", 0, destination, port);
            var sessions = transports.get();
            return new LocalForward(local, session, sessions != null && sessions.containsValue(session), destination, port);
        } catch (Exception failure) {
            releaseTransport(session);
            throw failure;
        }
    }

    public void upload(ServerInfo server, Path local, String remote) throws Exception {
        transfer(server, c -> c.put(local.toString(), remote));
    }

    public void upload(ServerInfo server, Path local, String remote, LongConsumer progress) throws Exception {
        transfer(server, c -> c.put(local.toString(), remote, new SftpProgressMonitor() {
            private long transferred;
            private long lastUpdate = System.nanoTime();

            @Override public void init(int operation, String source, String destination, long size) {}
            @Override public boolean count(long bytes) {
                transferred += bytes;
                long now = System.nanoTime();
                if (now - lastUpdate >= TimeUnit.SECONDS.toNanos(2)) {
                    lastUpdate = now;
                    progress.accept(transferred);
                }
                return !Thread.currentThread().isInterrupted();
            }
            @Override public void end() {}
        }));
    }

    public void download(ServerInfo server, String remote, Path local) throws Exception {
        transfer(server, c -> c.get(remote, local.toString()));
    }

    private Session connect(ServerInfo server) throws Exception {
        JSch jsch = new JSch();
        if (server.privateKey() != null && !server.privateKey().isBlank())
            jsch.addIdentity(
                    "operations",
                    server.privateKey().getBytes(StandardCharsets.UTF_8),
                    null,
                    server.passphrase() == null
                            ? null
                            : server.passphrase().getBytes(StandardCharsets.UTF_8));
        boolean explicitPin = server.hostKey() != null && !server.hostKey().isBlank();
        boolean keyAuth = server.privateKey() != null && !server.privateKey().isBlank();
        Path known = Path.of(System.getProperty("user.home"), ".ssh", "known_hosts");
        if (Files.isRegularFile(known)) jsch.setKnownHosts(known.toString());
        HostKeyRepository knownHosts = jsch.getHostKeyRepository();
        Path pinFile = pinFile(pinnedHosts, server.host(), server.port());
        String savedPin = storedPin(pinFile);
        String pin = explicitPin ? server.hostKey().trim() : savedPin;
        if (!pin.isEmpty() || keyAuth) {
            jsch.setHostKeyRepository(
                    new HostKeyRepository() {
                        public int check(String host, byte[] key) {
                            if (pin.isEmpty()) return knownHosts.check(host, key) == CHANGED ? CHANGED : OK;
                            return fingerprint(key).equals(pin) ? OK : CHANGED;
                        }

                        public void add(HostKey key, UserInfo ui) {}

                        public void remove(String h, String t) {}

                        public void remove(String h, String t, byte[] k) {}

                        public String getKnownHostsRepositoryID() {
                            return "operations-pinned-host-key";
                        }

                        public HostKey[] getHostKey() {
                            return new HostKey[0];
                        }

                        public HostKey[] getHostKey(String h, String t) {
                            return new HostKey[0];
                        }
                    });
        } else if (!Files.isRegularFile(known))
            throw new IllegalArgumentException("首次使用密码连接时，请填写 SSH 主机指纹或配置 known_hosts。");
        Session session = jsch.getSession(server.username(), server.host(), server.port());
        if (server.password() != null) session.setPassword(server.password());
        session.setConfig("StrictHostKeyChecking", "yes");
        session.setConfig("PreferredAuthentications", "publickey,password,keyboard-interactive");
        session.setTimeout(commandTimeoutMillis);
        session.setServerAliveInterval(15000);
        session.setServerAliveCountMax(3);
        ProbeSocketFactory probe = null;
        if (Boolean.TRUE.equals(CONNECTION_PROBE.get()) && probeTcpTimeoutMillis > 0) {
            probe = new ProbeSocketFactory(connectTimeoutMillis > 0
                    ? Math.min(probeTcpTimeoutMillis, connectTimeoutMillis) : probeTcpTimeoutMillis);
            session.setSocketFactory(probe);
        }
        try {
            session.connect(connectTimeoutMillis);
            if (keyAuth && !explicitPin)
                pinAfterAuthentication(pinFile, fingerprint(Base64.getDecoder().decode(session.getHostKey().getKey())));
            return session;
        } catch (Exception e) {
            session.disconnect();
            if (probe != null && probe.timedOut)
                throw OperationDiagnostic.sshPortTimeout(server.host(), server.port(), probe.timeout).asFailure(e);
            if (e instanceof JSchException && e.getMessage() != null
                    && (e.getMessage().contains("HostKey has been changed") || e.getMessage().contains("reject HostKey")))
                throw new IllegalStateException("SSH 主机指纹与已记录值不一致，请核对服务器身份和指纹。", e);
            throw new IllegalStateException("SSH 连接失败，请核对主机密钥、地址及认证配置", e);
        }
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static String fingerprint(byte[] key) {
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(sha256(key));
    }

    private static Path pinFile(Path directory, String host, int port) {
        String endpoint = host.toLowerCase(Locale.ROOT) + ":" + port;
        return directory.resolve(HexFormat.of().formatHex(sha256(endpoint.getBytes(StandardCharsets.UTF_8))));
    }

    public static String pinnedFingerprint(OperationsProperties properties, String host, int port) throws IOException {
        return storedPin(pinFile(properties.dataDirectory().resolve("ssh-hosts"), host, port));
    }

    private static String storedPin(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return "";
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("SSH 指纹记录文件无效");
        return Files.readString(file).strip();
    }

    private synchronized void pinAfterAuthentication(Path file, String observed) throws IOException {
        String existing = storedPin(file);
        if (existing.equals(observed)) return;
        if (!existing.isEmpty()) throw new IOException("SSH 主机指纹已变化");
        OperationsFiles.writePrivate(file, observed.getBytes(StandardCharsets.UTF_8));
    }

    public void verifySftp(ServerInfo server) throws Exception {
        // Opening the subsystem performs the SFTP handshake without writing any files.
        transfer(server, channel -> {});
    }

    private void transfer(ServerInfo server, SftpOperation operation) throws Exception {
        Session s = openTransport(server);
        ChannelSftp c = null;
        try {
            try {
                c = (ChannelSftp) s.openChannel("sftp");
                c.connect(connectTimeoutMillis);
            } catch (JSchException error) {
                throw new OperationDiagnostic("SSH 文件传输", "SSH 已连接，但无法打开 SFTP 通道。",
                        "请检查服务器是否启用 SFTP，以及当前账号是否有文件传输权限。", "").asFailure(error);
            }
            operation.apply(c);
        } finally {
            if (c != null) c.disconnect();
            releaseTransport(s);
        }
    }

    @FunctionalInterface
    private interface SftpOperation {
        void apply(ChannelSftp channel) throws Exception;
    }
}
