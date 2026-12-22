package com.dataease.migration.operations.exec;

import com.dataease.migration.operations.core.OperationsApiException;
import com.dataease.migration.service.DataEaseVersionValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** One target, one public key and one wire protocol for the entire admin operation. */
final class DataEaseLogin {
    private static final Pattern RELEASE = Pattern.compile("[vV]?([23])\\.(\\d+)\\.\\d+");
    private static final String SEPARATOR = Base64.getUrlEncoder()
            .encodeToString("-pk_separator-".getBytes(StandardCharsets.US_ASCII));
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final OAEPParameterSpec OAEP = new OAEPParameterSpec(
            "SHA-256", "MGF1", MGF1ParameterSpec.SHA256,
            new PSource.PSpecified("dataease:transport:v2".getBytes(StandardCharsets.US_ASCII)));

    enum Protocol {
        LEGACY("RSA-PKCS1"), TRANSPORT_V2("RSA-OAEP + AES-GCM");

        final String label;

        Protocol(String label) { this.label = label; }

        // /dekey returns the same bare public key on 3.3 and 3.4. Never try a second
        // login to detect the protocol: that could consume another password attempt.
        static Protocol forVersion(String version) {
            if (DataEaseVersionValidator.DEV_V3.equals(version)) return TRANSPORT_V2;
            if ("dev-v2".equals(version)) return LEGACY;
            var release = RELEASE.matcher(version == null ? "" : version);
            if (release.matches()) {
                try {
                    return release.group(1).equals("3") && Integer.parseInt(release.group(2)) >= 4
                            ? TRANSPORT_V2 : LEGACY;
                } catch (NumberFormatException invalid) {
                    // Reject malformed image tags rather than guessing the protocol.
                }
            }
            throw OperationsApiException.conflict("无法确定 DataEase 登录协议。请在连接设置中重新识别实例版本。");
        }
    }

    private final ContainerApplicationHttp transport;
    private final ObjectMapper json;
    private final String prefix;
    private final RSAPublicKey key;
    private final Protocol protocol;

    private DataEaseLogin(ContainerApplicationHttp transport, ObjectMapper json, String prefix,
            RSAPublicKey key, Protocol protocol) {
        this.transport = transport;
        this.json = json;
        this.prefix = prefix;
        this.key = key;
        this.protocol = protocol;
    }

    static DataEaseLogin prepare(ContainerApplicationHttp transport, ObjectMapper json, String prefix)
            throws Exception {
        Protocol protocol = Protocol.forVersion(transport.applicationVersion());
        var response = transport.request(prefix + "/dekey", "", null, null);
        if (response.status() != 200)
            throw OperationsApiException.conflict("读取 DataEase 登录公钥失败（HTTP " + response.status()
                    + "）。请检查应用状态和 API 前缀。");
        return new DataEaseLogin(transport, json, prefix, parseKey(json, response.body()), protocol);
    }

    String keyCheckSummary() {
        return "公钥有效，按实例版本使用 " + protocol.label + "。此项不验证账号密码。";
    }

    static RSAPublicKey parseKey(ObjectMapper json, byte[] response) {
        try {
            if (response.length == 0 || response.length > 8192) throw new IllegalArgumentException();
            String value = new String(response, StandardCharsets.UTF_8).trim();
            if (value.startsWith("{") || value.startsWith("\"")) {
                JsonNode body = json.readTree(value);
                if (body.isObject() && success(body)) body = body.path("data");
                if (!body.isTextual()) throw new IllegalArgumentException();
                value = body.textValue().trim();
            }
            int boundary = value.lastIndexOf(SEPARATOR);
            if (boundary > 0) value = unwrapLegacyKey(value, boundary);
            var spec = new X509EncodedKeySpec(Base64.getDecoder().decode(value));
            var key = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
            if (key.getModulus().bitLength() < 1024) throw new IllegalArgumentException();
            return key;
        } catch (GeneralSecurityException | IOException | IllegalArgumentException invalid) {
            throw OperationsApiException.conflict("DataEase 登录公钥无效。请检查 /dekey 接口和网关路由。");
        }
    }

    // Native V2 and V3 through 3.2 return a wrapped key. This is read-only compatibility.
    private static String unwrapLegacyKey(String envelope, int boundary) throws GeneralSecurityException {
        byte[] aesKey = envelope.substring(boundary + SEPARATOR.length()).getBytes(StandardCharsets.UTF_8);
        try {
            Cipher aes = Cipher.getInstance("AES/CBC/PKCS5Padding");
            aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
                    new IvParameterSpec(Arrays.copyOf(MessageDigest.getInstance("SHA-256").digest(aesKey), 16)));
            return new String(aes.doFinal(Base64.getDecoder().decode(envelope.substring(0, boundary))),
                    StandardCharsets.UTF_8).replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", "").replaceAll("\\s+", "");
        } finally {
            Arrays.fill(aesKey, (byte) 0);
        }
    }

    String authenticate(String password) throws Exception {
        var response = transport.login(prefix, json.writeValueAsString(Map.of(
                "name", encrypt("admin"), "pwd", encrypt(password))));
        JsonNode body = responseBody(json, response);
        if (response.status() == 200 && success(body)) {
            var token = body.path("data").path("token");
            if (token.isTextual() && !token.textValue().isBlank()) return token.textValue();
            throw OperationsApiException.conflict("DataEase 登录未返回会话令牌。请检查本地登录和二次验证设置。");
        }
        throw OperationsApiException.conflict(rejection(response, body, false));
    }

    String verifiedSession(String password, boolean enterprise) throws Exception {
        String token = authenticate(password);
        if (enterprise) {
            // A token alone does not prove the cached account can access protected APIs.
            // An unlicensed instance can also return a legitimate status (e.g. no_record).
            var response = transport.validateLicense(prefix, token);
            if (licenseStatus(json, response).isBlank())
                throw OperationsApiException.conflict("DataEase 已登录，但业务接口核验失败（HTTP "
                        + response.status() + "）。请检查实例运行状态和登录会话。");
        }
        return token;
    }

    static String licenseStatus(ObjectMapper json, ContainerApplicationHttp.Response response) {
        if (response.status() != 200) return "";
        JsonNode body = responseBody(json, response);
        if (body.has("code")) {
            if (!success(body)) return "";
            body = body.path("data");
        }
        JsonNode status = body.path("status");
        return status.isTextual() ? status.textValue() : "";
    }

    String passwordChange(String current, String replacement) throws IOException {
        return json.writeValueAsString(Map.of("pwd", encrypt(current), "newPwd", encrypt(replacement)));
    }

    private String encrypt(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        try {
            // Match the DataEase client limit, including historical deployment keys.
            if (bytes.length > (key.getModulus().bitLength() + 7) / 8 - 11)
                throw OperationsApiException.conflict("密码超出 DataEase 登录接口支持的字节数。请核对目标实例的 admin 密码。");
            if (protocol == Protocol.TRANSPORT_V2) return encryptV2(bytes);
            Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            rsa.init(Cipher.ENCRYPT_MODE, key);
            return Base64.getEncoder().encodeToString(rsa.doFinal(bytes));
        } catch (GeneralSecurityException failure) {
            throw OperationsApiException.conflict("无法加密 DataEase 登录字段。请核对实例版本和登录公钥。");
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    // DataEase transport revision v2, unrelated to the DataEase product major version.
    private String encryptV2(byte[] bytes) throws GeneralSecurityException {
        byte[] secret = new byte[32], iv = new byte[12];
        try {
            RANDOM.nextBytes(secret);
            RANDOM.nextBytes(iv);
            Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
            rsa.init(Cipher.ENCRYPT_MODE, key, OAEP);
            byte[] wrapped = rsa.doFinal(secret);
            Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(secret, "AES"), new GCMParameterSpec(128, iv));
            byte[] encrypted = aes.doFinal(bytes);
            byte[] frame = ByteBuffer.allocate(wrapped.length + iv.length + encrypted.length)
                    .put(wrapped).put(iv).put(encrypted).array();
            return "v2." + Base64.getEncoder().encodeToString(frame);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private static boolean success(JsonNode body) {
        String code = body.path("code").asText();
        return "0".equals(code) || "200".equals(code);
    }

    private static JsonNode responseBody(ObjectMapper json, ContainerApplicationHttp.Response response) {
        try {
            JsonNode body = json.readTree(response.body());
            if (body != null && body.isObject()) return body;
        } catch (IOException invalid) {
            // Never propagate vendor response bodies or parser diagnostics containing credentials.
        }
        return json.createObjectNode();
    }

    String passwordChangeFailure(ContainerApplicationHttp.Response response) {
        var body = responseBody(json, response);
        if (response.status() == 200 && success(body))
            return "DataEase 返回成功，但账号记录未更新。请检查应用日志。";
        return rejection(response, body, true);
    }

    private String rejection(ContainerApplicationHttp.Response response, JsonNode body, boolean change) {
        String action = change ? "修改密码" : "登录";
        String code = body.path("code").asText("");
        String key = body.path("messageKey").asText("");
        String message = body.path("msg").asText(body.path("message").asText("")).toLowerCase(Locale.ROOT);
        if ("20003".equals(code) || message.contains("已禁用") || message.contains("account is disabled"))
            return "DataEase 的 admin 账号已禁用。请先确认目标实例的账号状态。";
        if (message.contains("锁定") || message.contains("locked") || response.status() == 429)
            return "DataEase 暂时限制了登录。请检查 admin 账号锁定状态，稍后重试。";
        if ("20002".equals(code) || "i18n_login_name_pwd_err".equals(key) || "i18n_user_old_pwd_error".equals(key)
                || message.contains("用户名或密码错误") || message.contains("账号或密码错误")
                || message.contains("账号不存在或密码错误") || message.contains("username or password is incorrect")
                || message.contains("原始密码错误") || message.contains("original password is incorrect"))
            return "目标 DataEase 的 admin 账号或密码错误。请核对该实例的登录信息。";
        if (change && ("i18n_user_new_pwd_error".equals(key) || message.contains("密码格式")
                || message.contains("password format")))
            return "新密码不符合目标 DataEase 的密码策略，请核对安全设置。";
        if ("10001".equals(code) || "i18n_error_invalid_parameter".equals(key)
                || message.contains("请求参数无效") || message.contains("check the request parameters"))
            return "DataEase 拒绝了" + action + "参数。按 " + transport.applicationVersion() + " 使用 "
                    + protocol.label + "，请核对实际版本和登录协议。";
        if (response.status() == 404)
            return "未找到 DataEase " + action + "接口（HTTP 404）。请核对 API 前缀和应用版本。";
        if (response.status() >= 500)
            return "DataEase " + action + "服务异常（HTTP " + response.status() + "）。请检查应用状态和网关日志。";
        String detail = "HTTP " + response.status() + (code.matches("-?[0-9]{1,9}") ? "，业务码 " + code : "");
        return "DataEase " + action + "未通过（" + detail + "）。请检查目标应用的本地登录设置和日志。";
    }
}
