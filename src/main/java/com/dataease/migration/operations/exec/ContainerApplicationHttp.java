package com.dataease.migration.operations.exec;

import static com.dataease.migration.operations.exec.HostCommands.*;

import com.dataease.migration.operations.core.OperationsFiles;

import java.io.*;
import java.net.SocketException;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;

/** An ephemeral, private HTTP channel over the saved local/SSH Docker management connection. */
final class ContainerApplicationHttp implements AutoCloseable {
    record Response(int status, byte[] body, String probeFailure) {
        Response(int status, byte[] body) { this(status, body, ""); }
    }

    private final HostCommands host;
    private final Map<String, Object> instance;
    private final Map<String, String> credentials;
    private final String container, remote;
    private final int port;
    private final Path local;

    ContainerApplicationHttp(
            HostCommands host, ComposeManager compose, Map<String, Object> i, Map<String, String> c)
            throws Exception {
        this(host, i, c, requireContainer(compose.containerId(i, c, text(i, "applicationService", ""))),
                compose.config(i, c));
    }

    private static String requireContainer(String container) {
        if (container.isBlank()) throw new IllegalArgumentException("目标应用容器尚未启动");
        return container;
    }

    ContainerApplicationHttp(HostCommands host, Map<String, Object> i, Map<String, String> c,
            String container, Map<String, Object> cfg) throws Exception {
        this(host, i, c, container, applicationPort(i, cfg));
    }

    @SuppressWarnings("unchecked")
    private static int applicationPort(Map<String, Object> i, Map<String, Object> cfg) {
        Map<String, Object> services = (Map<String, Object>) cfg.get("services");
        Map<String, Object> app = (Map<String, Object>) services.get(i.get("applicationService"));
        List<?> ports = app.get("ports") instanceof List<?> list ? list : List.of();
        if (!ports.isEmpty() && ports.get(0) instanceof Map<?, ?> p)
            return Integer.parseInt(String.valueOf(p.get("target")));
        if (app.get("expose") instanceof List<?> exposed && exposed.size() == 1
                && String.valueOf(exposed.get(0)).matches("[0-9]{1,5}(/tcp)?"))
            return Integer.parseInt(String.valueOf(exposed.get(0)).split("/")[0]);
        if (ComposeManager.isVendorEnterprise(i)) return 8100;
        throw new IllegalArgumentException("未识别应用容器端口");
    }

    ContainerApplicationHttp(HostCommands host, Map<String, Object> i, Map<String, String> c,
            String container, int port) throws Exception {
        this.host = host;
        instance = i;
        credentials = c;
        this.container = requireContainer(container);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("应用容器端口无效");
        this.port = port;
        remote = "/tmp/deops-http-" + UUID.randomUUID();
        local = Files.createTempDirectory("deops-http-");
        OperationsFiles.createPrivateDirectory(local);
        try {
            Path helper = local.resolve("bridge.jar");
            String name = ContainerHttpBridge.class.getName().replace('.', '/') + ".class";
            try (InputStream input = ContainerHttpBridge.class.getResourceAsStream("/" + name);
                    JarOutputStream output = new JarOutputStream(Files.newOutputStream(helper))) {
                if (input == null) throw new IllegalStateException("容器接口访问组件缺失");
                output.putNextEntry(new JarEntry(name));
                input.transferTo(output);
                output.closeEntry();
            }
            host.run(i, c, "umask 077; mkdir " + quote(remote), line -> {});
            host.upload(i, c, helper, remote + "/bridge.jar");
            host.run(
                    i,
                    c,
                    "docker exec --user 0 "
                            + quote(container)
                            + " sh -c "
                            + quote("umask 077; mkdir " + quote(remote))
                            + " && docker cp "
                            + quote(remote + "/bridge.jar")
                            + " "
                            + quote(container + ":" + remote + "/bridge.jar"),
                    line -> {});
        } catch (Exception failure) {
            close();
            throw failure;
        }
    }

    Response request(String path, String token, Path upload, String filename) throws Exception {
        return request(path, token, upload, filename, null, null);
    }

    @FunctionalInterface
    interface BeforeSend { void run() throws Exception; }

    Response upload(String path, String token, Path upload, String filename, BeforeSend beforeSend) throws Exception {
        return request(path, token, upload, filename, null, null, false, beforeSend);
    }

    int port() { return port; }
    String applicationVersion() { return text(instance, "version", ""); }
    String containerId() { return container; }

    Response probeGuard() throws Exception {
        return request(ApplicationIsolationGuard.ENDPOINT, "", null, null, null, null, true, null);
    }

    Response control(String body) throws Exception {
        return request(ApplicationIsolationGuard.ENDPOINT, "", null, null, body, null);
    }

    Response login(String prefix, String body) throws Exception {
        return request(prefix + "/login/localLogin", "", null, null, null, body);
    }

    Response modifyPassword(String token, String body) throws Exception {
        return request("/de2api/user/modifyPwd", token, null, null, null, body);
    }

    Response validateLicense(String prefix, String token) throws Exception {
        return request(prefix + "/license/validate", token, null, null, null, "{}");
    }

    private Response request(String path, String token, Path upload, String filename, String body, String jsonPost)
            throws Exception {
        return request(path, token, upload, filename, body, jsonPost, false, null);
    }

    private Response request(String path, String token, Path upload, String filename, String body, String jsonPost, boolean probe, BeforeSend beforeSend)
            throws Exception {
        Properties properties = new Properties();
        if (probe) properties.setProperty("probe", "true");
        properties.setProperty("port", String.valueOf(port));
        properties.setProperty("path", path);
        if (path.endsWith("/plugin/query") && ComposeManager.isVendorEnterprise(instance))
            properties.setProperty("pluginGeneration", text(instance, "version", "").startsWith("v2.") ? "2" : "3");
        properties.setProperty("token", token);
        if (body != null) properties.setProperty("control", body);
        if (jsonPost != null) properties.setProperty("jsonPost", jsonPost);
        if (upload != null) {
            host.upload(instance, credentials, upload, remote + "/upload.jar");
            host.run(
                    instance,
                    credentials,
                    "docker cp "
                            + quote(remote + "/upload.jar")
                            + " "
                            + quote(container + ":" + remote + "/upload.jar"),
                    line -> {});
            properties.setProperty("upload", remote + "/upload.jar");
            properties.setProperty("filename", filename);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (Writer writer =
                new OutputStreamWriter(bytes, java.nio.charset.StandardCharsets.UTF_8)) {
            properties.store(writer, null);
        }
        byte[] key = new byte[32], iv = new byte[12];
        new java.security.SecureRandom().nextBytes(key);
        new java.security.SecureRandom().nextBytes(iv);
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(key, "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, iv));
        byte[] encrypted = cipher.doFinal(bytes.toByteArray());
        ByteArrayOutputStream sealed = new ByteArrayOutputStream();
        sealed.write(iv);
        sealed.write(encrypted);
        Path request = local.resolve("request.sealed");
        OperationsFiles.writePrivate(request, sealed.toByteArray());
        String oneTimeKey = Base64.getEncoder().encodeToString(key);
        Arrays.fill(key, (byte) 0);
        try {
            host.upload(instance, credentials, request, remote + "/request.sealed");
            host.run(
                    instance,
                    credentials,
                    "chmod 600 "
                            + quote(remote + "/request.sealed")
                            + " && docker cp "
                            + quote(remote + "/request.sealed")
                            + " "
                            + quote(container + ":" + remote + "/request.sealed"),
                    line -> {});
            if (beforeSend != null) beforeSend.run();
            String result =
                    host.capture(
                            instance,
                            credentials,
                            "docker exec --user 0 "
                                    + quote(container)
                                    + " java -cp "
                                    + quote(remote + "/bridge.jar")
                                    + " "
                                    + quote(ContainerHttpBridge.class.getName())
                                    + " "
                                    + quote(remote + "/request.sealed")
                                    + " "
                                    + quote(oneTimeKey));
            return parseResponse(result, probe);
        } finally {
            Files.deleteIfExists(request);
        }
    }

    static Response parseResponse(String output, boolean probe) throws SocketException {
        // JAVA_TOOL_OPTIONS may enable startup output. Only accept a single framed response.
        String prefix = ContainerHttpBridge.RESPONSE_PREFIX;
        var frames = output.lines().filter(line -> line.startsWith(prefix)).limit(2).toList();
        String[] fields = frames.size() == 1 ? frames.get(0).substring(prefix.length()).split(":", 2) : new String[0];
        if (fields.length == 2 && fields[0].equals("0") && fields[1].equals("PLUGIN_READ_ONLY"))
            throw new IllegalArgumentException("DataEase 容器无法写入 data/plugin。请检查目录权限和挂载是否只读。");
        if (fields.length != 2 || !fields[0].matches("[1-5][0-9]{2}")) {
            if (!probe) throw new SocketException("容器内应用接口连接未确认，请检查应用启动状态和接口路径");
            String reason = fields.length == 2 && fields[0].equals("0") && fields[1].matches("[A-Z_]{1,32}")
                    ? fields[1] : "BRIDGE_ERROR";
            return new Response(0, new byte[0], reason);
        }
        try {
            return new Response(Integer.parseInt(fields[0]), Base64.getDecoder().decode(fields[1]));
        } catch (IllegalArgumentException invalid) {
            if (probe) return new Response(0, new byte[0], "INCOMPLETE_RESPONSE");
            throw new SocketException("容器内应用接口响应不完整");
        }
    }

    @Override
    public void close() {
        try {
            host.run(
                    instance,
                    credentials,
                    "docker exec --user 0 " + quote(container) + " rm -rf -- " + quote(remote),
                    line -> {});
        } catch (Exception ignored) {
        }
        try {
            host.run(instance, credentials, "rm -rf -- " + quote(remote), line -> {});
        } catch (Exception ignored) {
        }
        try {
            com.dataease.migration.operations.media.ArchiveSupport.deleteTree(local);
        } catch (Exception ignored) {
        }
    }
}
