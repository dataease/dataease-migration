package com.dataease.migration.operations.exec;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Standalone JRE-only helper. Executed inside the managed application container. */
public final class ContainerHttpBridge {
    // A JVM started by docker exec can also write diagnostics to stdout.
    static final String RESPONSE_PREFIX = "DEOPS-HTTP/1:";

    private ContainerHttpBridge() {}

    public static void main(String[] args) {
        ScheduledExecutorService deadline = Executors.newSingleThreadScheduledExecutor();
        boolean probing = false;
        try {
            Properties p = new Properties();
            byte[] sealed = Files.readAllBytes(Path.of(args[0])),
                    key = Base64.getDecoder().decode(args[1]);
            if (sealed.length < 28 || sealed.length > 128 * 1024 || key.length != 32)
                throw new IOException();
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    javax.crypto.Cipher.DECRYPT_MODE,
                    new javax.crypto.spec.SecretKeySpec(key, "AES"),
                    new javax.crypto.spec.GCMParameterSpec(128, Arrays.copyOf(sealed, 12)));
            byte[] plaintext = cipher.doFinal(sealed, 12, sealed.length - 12);
            Arrays.fill(key, (byte) 0);
            try (Reader input = new StringReader(new String(plaintext, StandardCharsets.UTF_8))) {
                p.load(input);
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
            int port = Integer.parseInt(p.getProperty("port"));
            String path = p.getProperty("path"), token = p.getProperty("token", "");
            // The host account's permissions do not describe the container mount.
            if (path.endsWith("/plugin/query") && p.containsKey("pluginGeneration")) {
                Path plugins = Path.of("2".equals(p.getProperty("pluginGeneration"))
                        ? "/opt/dataease2.0/data/plugin" : "/opt/dataease3.0/data/plugin");
                if (!Files.isDirectory(plugins) || !Files.isWritable(plugins) || !Files.isExecutable(plugins)) {
                    System.out.println(RESPONSE_PREFIX + "0:PLUGIN_READ_ONLY");
                    return;
                }
            }
            if (port < 1
                    || port > 65535
                    || !path.matches("/[A-Za-z0-9_/-]*")
                    || token.chars().anyMatch(Character::isISOControl)) throw new IOException();
            probing = "/__deops_guard".equals(path) && "true".equals(p.getProperty("probe"))
                    && !p.containsKey("control") && !p.containsKey("jsonPost") && !p.containsKey("upload");
            int requestSeconds = probing ? 15 : 180;
            HttpRequest.Builder request =
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                            .timeout(Duration.ofSeconds(requestSeconds))
                            .header("Accept", "application/json");
            if (!token.isBlank()) request.header("X-DE-TOKEN", token);
            if (p.getProperty("control") != null) {
                if (!"/__deops_guard".equals(path)) throw new IOException();
                String capability = Files.readString(Path.of("/tmp/.deops-guard-token")).trim();
                if (!capability.matches("[A-Za-z0-9_-]{43}")) throw new IOException();
                request.header("X-DEOPS-Guard", capability)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(p.getProperty("control"), StandardCharsets.UTF_8));
            } else if (p.getProperty("jsonPost") != null) {
                String body = p.getProperty("jsonPost");
                if (!path.matches("(?:/[A-Za-z0-9_-]+)*/de2api/login/localLogin")
                        && !("/de2api/user/modifyPwd".equals(path) && !token.isBlank())
                        && !(path.matches("(?:/[A-Za-z0-9_-]+)*/de2api/license/validate")
                                && "{}".equals(body) && !token.isBlank())) throw new IOException();
                request.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            } else if (p.getProperty("upload") != null) {
                String boundary = "deops-" + UUID.randomUUID(),
                        filename = p.getProperty("filename");
                if (!filename.matches("[A-Za-z0-9._-]+\\.jar")) throw new IOException();
                byte[] prefix =
                        ("--"
                                        + boundary
                                        + "\r\n"
                                        + "Content-Disposition: form-data; name=\"file\";"
                                        + " filename=\""
                                        + filename
                                        + "\"\r\nContent-Type: application/java-archive\r\n\r\n")
                                .getBytes(StandardCharsets.UTF_8);
                request.header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(
                                HttpRequest.BodyPublishers.concat(
                                        HttpRequest.BodyPublishers.ofByteArray(prefix),
                                        HttpRequest.BodyPublishers.ofFile(
                                                Path.of(p.getProperty("upload"))),
                                        HttpRequest.BodyPublishers.ofByteArray(
                                                ("\r\n--" + boundary + "--\r\n")
                                                        .getBytes(StandardCharsets.UTF_8))));
            } else request.GET();
            HttpResponse<InputStream> response =
                    HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .connectTimeout(Duration.ofSeconds(10))
                            .build()
                            .send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            byte[] bytes;
            try (InputStream input = response.body()) {
                deadline.schedule(
                        () -> {
                            try {
                                input.close();
                            } catch (IOException ignored) {
                            }
                        },
                        requestSeconds,
                        TimeUnit.SECONDS);
                bytes = input.readNBytes(2 * 1024 * 1024 + 1);
            }
            if (bytes.length > 2 * 1024 * 1024) throw new IOException();
            System.out.println(RESPONSE_PREFIX + response.statusCode() + ":" + Base64.getEncoder().encodeToString(bytes));
        } catch (Exception unavailable) {
            // Never echo request properties, tokens, server bodies or a credential-bearing cause.
            String reason = !probing ? "unavailable"
                    : unavailable instanceof HttpConnectTimeoutException ? "CONNECT_WAIT"
                    : unavailable instanceof HttpTimeoutException ? "RESPONSE_WAIT"
                    : unavailable instanceof java.net.ConnectException ? "NO_CONNECTION"
                    : unavailable instanceof IOException ? "INCOMPLETE_RESPONSE" : "BRIDGE_ERROR";
            System.out.println(RESPONSE_PREFIX + "0:" + reason);
        } finally {
            deadline.shutdownNow();
        }
    }
}
