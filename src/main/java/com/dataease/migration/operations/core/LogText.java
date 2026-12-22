package com.dataease.migration.operations.core;

import java.util.regex.Pattern;

/** Defense in depth at the persistence boundary. Never pass request bodies or commands to the logger. */
public final class LogText {
    static final int LIMIT = 8192;
    private static final Pattern CONTROLS = Pattern.compile("\\x1B\\[[0-9;]*[A-Za-z]|[\\p{Cc}&&[^\\t\\n]]");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(?<!/)(?:password|passwd|passphrase|pwd|secret|token|authorization|cookie|credential(?:ref)?|"
            + "private[-_ ]?key|api[-_ ]?key|access[-_ ]?key|setup[-_ ]?code|sessionid|"
            + "密码|口令|密钥|初始化码)(?![a-z0-9_])[\"']?(?:\\s*+[:=：]|\\s++\\S)"
            + "|\\b(?:bearer|basic)\\s+\\S+|\\b(?:jdbc|r2dbc):|\\b(?:mysql_pwd|sshpass)\\b"
            + "|-----\\s*(?:BEGIN|END) |(?:^|\\s)(?:[A-Za-z0-9+/=_-]{48,})(?:\\s|$)"
            + "|\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.|\\b(?:gh[pousr]_|github_pat_|AKIA)[a-zA-Z0-9_]+");
    private static final Pattern URL = Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]{1,24}://[^\\s<>\"']+");
    private static final Pattern PATH = Pattern.compile(
            "(?<![a-zA-Z0-9_])(?:[a-zA-Z]:[\\\\/]|/|~[/\\\\]|\\.\\.?[/\\\\])(?=[\\p{L}0-9_.\\-])[^\\s\"'<>，。；、)\\]]+");
    private static final Pattern ROUTE = Pattern.compile("/api/(?:ops/)?[a-zA-Z0-9_/{.}-]{1,160}");
    private static final Pattern REFERENCE = Pattern.compile("(?:[a-zA-Z]{1,18}-)?[a-fA-F0-9-]{32,44}");
    private LogText() {}

    static String reference(String value) {
        return value != null && REFERENCE.matcher(value).matches() ? value : "";
    }

    public static String clean(String text) {
        if (text == null || text.isEmpty()) return "";
        boolean cut = text.length() > LIMIT;
        String value = CONTROLS.matcher(text.substring(0, Math.min(text.length(), LIMIT))).replaceAll("");
        StringBuilder result = new StringBuilder();
        boolean key = false;
        for (String line : value.split("\n")) {
            if (line.contains("-----BEGIN ")) key = true;
            String safe;
            if (key || SECRET.matcher(line).find()) {
                safe = "[已隐藏敏感内容]";
            } else {
                safe = URL.matcher(line).replaceAll("[地址已隐藏]");
                safe = PATH.matcher(safe).replaceAll(match ->
                        ROUTE.matcher(match.group()).matches() ? match.group() : "[路径已隐藏]");
            }
            if (line.contains("-----END ")) key = false;
            if (!result.isEmpty()) result.append('\n');
            result.append(safe);
            if (result.length() > LIMIT) break;
        }
        if (result.length() > LIMIT) {
            result.setLength(LIMIT);
            cut = true;
        }
        if (cut) result.append("…[已截断]");
        return result.toString().stripTrailing();
    }
}
