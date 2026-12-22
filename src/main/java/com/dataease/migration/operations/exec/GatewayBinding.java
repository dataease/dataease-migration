package com.dataease.migration.operations.exec;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.comments.CommentType;
import org.yaml.snakeyaml.events.CommentEvent;
import org.yaml.snakeyaml.events.ScalarEvent;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;

/** Compatible with the original sha256sum manifest. Never persist configuration contents. */
record GatewayBinding(String exact, String normalized, Set<String> legacy, Map<String, String> files) {
    private static final Set<String> DIAGNOSTIC_KEYS = Set.of(
            "DE_PORT", "DE_APISIX_PORT", "DE_BASE", "DE_INSTALL_MODE", "DE_EXTERNAL_DB", "DE_EXTERNAL_MYSQL", "DE_VERSION");
    private static final String CONFIG = "  apisix/apisix_conf/config.yaml";

    static GatewayBinding read(String image, String output) throws Exception {
        String[] lines = output.split("\\R", 6);
        if (lines.length < 3 || !lines[0].matches("[a-f0-9]{64}  \\.env")
                || !lines[1].matches("[a-f0-9]{64}  conf/application\\.yml")
                || !lines[2].matches("[a-f0-9]{64}  apisix/apisix_conf/config\\.yaml"))
            throw new IllegalArgumentException("无法核对企业版网关配置或 etcd 状态目录。");
        String prefix = lines[0] + "\n" + lines[1] + "\n";
        String exact = image + "/" + digest(prefix + lines[2]);
        var strict = new GatewayBinding(exact, exact, Set.of(), Map.of());
        if (lines.length == 3) return strict;
        try {
            String content = new String(Base64.getDecoder().decode(lines[3]), StandardCharsets.UTF_8);
            if (!(digest(content) + CONFIG).equals(lines[2])) return strict;
            var candidates = new HashSet<String>();
            String normalized = withoutComments(content, candidates);
            if (normalized == null) return strict;
            // Legacy manifests include the vendor's original inline comments and
            // sometimes no final newline. Only accept byte-for-byte reconstructions.
            candidates.add(normalized);
            var legacy = new HashSet<String>();
            for (String value : candidates) {
                legacy.add(binding(image, prefix, value));
                legacy.add(binding(image, prefix, value + "\n"));
            }
            var files = new LinkedHashMap<String, String>();
            if (lines.length == 6) {
                String env = checkedContent(lines[4], lines[0]);
                String application = checkedContent(lines[5], lines[1]);
                if (env != null && application != null) {
                    String plain = plainEnvironment(env);
                    String app = withoutComments(application, new HashSet<>());
                    files.put(".env", digest(plain == null ? env : plain));
                    files.put("application.yml", digest(app == null ? application : app));
                    files.put("config.yaml", digest(normalized));
                    if (plain != null) for (String entry : plain.split("\n")) {
                        int at = entry.indexOf('=');
                        if (at > 0 && DIAGNOSTIC_KEYS.contains(entry.substring(0, at)))
                            files.put(".env/" + entry.substring(0, at), digest(entry));
                    }
                    prefix = files.get(".env") + "  .env\n" + files.get("application.yml") + "  conf/application.yml\n";
                }
            }
            return new GatewayBinding(exact, binding(image, prefix, normalized), Set.copyOf(legacy), Map.copyOf(files));
        } catch (YAMLException | IllegalArgumentException invalid) {
            // Parser diagnostics can include secrets. Only an exact match is safe here.
            return strict;
        }
    }

    private static String checkedContent(String encoded, String line) throws Exception {
        String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        return line.startsWith(digest(decoded) + "  ") ? decoded : null;
    }

    // Preserve quoted values byte-for-byte, including spaces and #. Ambiguous or
    // multiline assignments require an exact file match.
    private static String plainEnvironment(String env) {
        var plain = new StringBuilder();
        for (String line : env.split("\n", -1)) {
            if (line.isBlank() || line.stripLeading().startsWith("#")) continue;
            int equals = line.indexOf('=');
            if (equals < 1 || !line.substring(0, equals).matches("[A-Za-z_][A-Za-z_0-9]*")) return null;
            String value = line.substring(equals + 1);
            if (value.startsWith("'") || value.startsWith("\"")) {
                char quote = value.charAt(0);
                int end = 1;
                for (; end < value.length(); end++) {
                    if (value.charAt(end) == '\\') end++;
                    else if (value.charAt(end) == quote) break;
                }
                if (end >= value.length() || !value.substring(end + 1).matches("[ \\t]*(#.*)?")) return null;
                plain.append(line, 0, equals + end + 2);
            } else {
                if (value.indexOf('\\') >= 0 || value.indexOf('\'') >= 0 || value.indexOf('"') >= 0
                        || value.indexOf((char) 96) >= 0) return null;
                plain.append(line.replaceFirst("[ \\t]+#.*$", ""));
            }
            plain.append('\n');
        }
        return plain.toString();
    }

    String differences(Object saved) {
        if (!(saved instanceof Map<?, ?> old) || old.isEmpty() || files.isEmpty())
            return "请比对 .env、application.yml 和 APISIX config.yaml";
        var keys = new java.util.TreeSet<>(files.keySet());
        for (String key : DIAGNOSTIC_KEYS)
            if (old.containsKey(".env/" + key)) keys.add(".env/" + key);
        keys.removeIf(k -> java.util.Objects.equals(files.get(k), old.get(k)));
        return keys.isEmpty() ? "请核对网关配置" : "差异项为 " + String.join("、", keys);
    }

    boolean matches(Object saved) {
        return saved instanceof String value && (exact.equals(value) || normalized.equals(value) || legacy.contains(value));
    }

    private static String binding(String image, String prefix, String content) throws Exception {
        return image + "/" + digest(prefix + digest(content) + CONFIG);
    }

    private static String withoutComments(String yaml, Set<String> candidates) {
        if (yaml.indexOf('\r') >= 0 || yaml.startsWith("\uFEFF")) return null;
        var options = new LoaderOptions();
        options.setProcessComments(true);
        String[] lines = yaml.split("\n", -1);
        String[] original = lines.clone();
        for (var event : new Yaml(options).parse(new StringReader(yaml))) {
            var mark = event.getStartMark();
            // Never trim block scalars or multiline strings.
            if (event instanceof ScalarEvent && mark.getLine() != event.getEndMark().getLine()) return null;
            if (!(event instanceof CommentEvent comment)
                    || comment.getCommentType() == CommentType.BLANK_LINE) continue;
            String line = lines[mark.getLine()];
            int start = line.offsetByCodePoints(0, mark.getColumn());
            if (!line.startsWith("#", start)) return null;
            String value = line.substring(0, start).replaceFirst("[ \t]+$", "");
            lines[mark.getLine()] = value.isEmpty() ? null : value;
            if (candidates.size() < 12) {
                original[mark.getLine()] = lines[mark.getLine()];
                candidates.add(join(original));
                original[mark.getLine()] = line;
            }
        }
        return join(lines);
    }

    private static String join(String[] lines) {
        String plain = String.join("\n", Arrays.stream(lines).filter(java.util.Objects::nonNull).toList());
        return plain.endsWith("\n") ? plain.substring(0, plain.length() - 1) : plain;
    }

    private static String digest(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
