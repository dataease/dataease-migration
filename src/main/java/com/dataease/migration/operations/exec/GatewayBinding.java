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
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;

/** Compatible with the original sha256sum manifest. Never persist configuration contents. */
record GatewayBinding(String exact, String normalized, Set<String> legacy) {
    private static final String CONFIG = "  apisix/apisix_conf/config.yaml";

    static GatewayBinding read(String image, String output) throws Exception {
        String[] lines = output.split("\\R", 4);
        if (lines.length < 3 || !lines[0].matches("[a-f0-9]{64}  \\.env")
                || !lines[1].matches("[a-f0-9]{64}  conf/application\\.yml")
                || !lines[2].matches("[a-f0-9]{64}  apisix/apisix_conf/config\\.yaml"))
            throw new IllegalArgumentException("无法核对企业版网关配置或 etcd 状态目录。");
        String prefix = lines[0] + "\n" + lines[1] + "\n";
        String exact = image + "/" + digest(prefix + lines[2]);
        var strict = new GatewayBinding(exact, exact, Set.of());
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
            return new GatewayBinding(exact, binding(image, prefix, normalized), Set.copyOf(legacy));
        } catch (YAMLException | IllegalArgumentException invalid) {
            // Parser diagnostics can include secrets. Only an exact match is safe here.
            return strict;
        }
    }

    boolean matches(Object saved) {
        return saved instanceof String value && (exact.equals(value) || legacy.contains(value));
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
