package com.dataease.migration.operations.exec;

import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.service.MySqlJdbc;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;

import static com.dataease.migration.operations.exec.HostCommands.path;
import static com.dataease.migration.operations.exec.HostCommands.quote;
import static com.dataease.migration.operations.exec.HostCommands.text;

/** Protects the old MySQL data dictionary while applying the V2 maintenance release. */
final class V2PatchUpgrade {
    private static final String RECOVERY = ".ops-v2-patch";
    private static final String DATA = "data/mysql";
    private static final String CHECK_STAGED_CONFIG = """
            for part in env application release; do
                file=".ops-v2-patch/$part.next"
                if [ -L "$file" ] || [ ! -f "$file" ] || [ ! -s "$file" ] || [ "$(stat -c %h -- "$file")" != 1 ]; then
                    printf '%s' "$part"
                    exit 0
                fi
            done
            """;
    private final HostCommands host;
    private final ComposeManager compose;
    private final DatabaseArchive database;

    V2PatchUpgrade(HostCommands host, ComposeManager compose, DatabaseArchive database) {
        this.host = host;
        this.compose = compose;
        this.database = database;
    }

    static String recoveryPath(Map<String, Object> i) {
        return path(text(i, "path", "")) + "/" + RECOVERY;
    }

    private String workingDirectory(Map<String, Object> i) {
        return "set -eu; cd " + quote(path(text(i, "path", ""))) + "\n";
    }

    void verifySource(Map<String, Object> i, Map<String, String> c) throws Exception {
        requireMysql(i, compose.databaseContainer(i, c));
        String status = host.capture(i, c, workingDirectory(i) + """
                test ! -e .ops-v2-patch && test ! -L .ops-v2-patch || { printf pending; exit; }
                for f in .env conf/application.yml; do test -f "$f" && test ! -L "$f"; done
                test -d data/mysql && test "$(realpath -- data/mysql)" = "$PWD/data/mysql"
                test "$(stat -c %d -- .)" = "$(stat -c %d -- data/mysql)"
                if grep -Eq '^DE_SYNC_AUTH_(ENABLED|SECRET|VERSION)=' .env; then
                    printf custom; exit
                fi
                if grep -Eq '^    auth:[[:space:]]*$' conf/application.yml; then
                    printf custom; exit
                fi
                printf ready
                """);
        if ("pending".equals(status))
            throw new IllegalArgumentException("此实例已有一份 V2 升级回退记录，请先处理原升级任务。");
        if (!"ready".equals(status))
            throw new IllegalArgumentException("原 V2 使用了自定义同步鉴权配置，需按原厂指导核对后升级。");
        checkMysqlDataLinks(i, c);
    }

    private void checkMysqlDataLinks(Map<String, Object> i, Map<String, String> c) throws Exception {
        if (HostCommands.managedLocal(i)) {
            host.capture(i, c, HostCommands.localFiles(i, "mysql-check"));
            return;
        }
        // The stock MySQL image keeps this runtime socket link even after a clean shutdown.
        String unsafe = host.capture(i, c, workingDirectory(i) + """
                find data/mysql -type l ! \\( -path data/mysql/mysql.sock -lname /var/run/mysqld/mysqld.sock \\) -print -quit
                """);
        if (!unsafe.isBlank())
            throw new IllegalArgumentException("MySQL 数据目录存在原厂套接字之外的符号链接，无法安全复制。");
    }

    void stage(Map<String, Object> i, Map<String, String> c, Consumer<String> log) throws Exception {
        compose.verifyStopped(i, c);
        verifySource(i, c);
        host.run(i, c, workingDirectory(i) + """
                umask 077
                mkdir .ops-v2-patch
                stat -c '%d:%i' -- data/mysql > .ops-v2-patch/mysql-source
                cp -a -- .env .ops-v2-patch/env.before
                cp -a -- conf/application.yml .ops-v2-patch/application.before
                if test -e .ops-compose-release.yml || test -L .ops-compose-release.yml; then
                    test -f .ops-compose-release.yml && test ! -L .ops-compose-release.yml
                    cp -a -- .ops-compose-release.yml .ops-v2-patch/release.before
                fi
                cp -a -- .env .ops-v2-patch/env.next
                printf '\\nDE_SYNC_AUTH_ENABLED=false\\n' >> .ops-v2-patch/env.next
                awk '
                    /^task:[[:space:]]*$/ { within=1; print; next }
                    /^[^[:space:]#]/ { within=0 }
                    within && /^  executor:[[:space:]]*$/ {
                        print; print "    auth:"; print "      secret: ${DE_SYNC_AUTH_SECRET:}"; added++; next
                    }
                    { print }
                    END { if (added != 1) exit 1 }
                ' conf/application.yml > .ops-v2-patch/application.next
                test ! -L data/report && test ! -L data/report-artifacts
                mkdir -p data/report data/report-artifacts
                touch .ops-v2-patch/config-saved
                """, line -> {});
        log.accept("已保存原部署配置，升级后同步鉴权沿用离线包默认值。");
    }

    void activate(Map<String, Object> i, Map<String, String> c, Consumer<String> log) throws Exception {
        var source = compose.databaseContainer(i, c);
        requireMysql(i, source);
        if (!source.running()) throw new IllegalStateException("升级前内置 MySQL 未运行，无法确认原库停写。");
        try (var connection = database.connect(i, c); var statement = connection.createStatement()) {
            if (!MySqlJdbc.databaseIdentity(connection).equals(i.get("databaseIdentity")))
                throw new IllegalStateException("升级前的内置 MySQL 身份已变化，未执行停库。");
            statement.setQueryTimeout(15);
            statement.execute("SET GLOBAL innodb_fast_shutdown=0");
        }
        var stopped = stopMysql(i, c, source, false);
        if (!stopped.cleanExit() || source.startedAt().isBlank() || !source.startedAt().equals(stopped.startedAt()))
            throw new IllegalStateException("原 MySQL 停库期间曾重启或未正常退出，未复制数据目录。");
        // Bind the clean shutdown to this exact directory across both renames.
        host.run(i, c, workingDirectory(i) + """
                umask 077
                set -C
                test -f .ops-v2-patch/config-saved && test ! -L .ops-v2-patch || exit 1
                test "$(cat .ops-v2-patch/mysql-source)" = "$(stat -c '%d:%i' -- data/mysql)"
                stat -c '%d:%i' -- data/mysql > .ops-v2-patch/mysql-clean-stop
                """, line -> {});
        log.accept("内置 MySQL 已正常停止，正在保留升级前的数据目录并复制升级副本。");
        checkMysqlDataLinks(i, c);
        try {
            if (HostCommands.managedLocal(i)) host.capture(i, c, HostCommands.localFiles(i, "mysql-copy-" + stopped.id()
                    + "-" + HostCommands.sha256(stopped.startedAt().getBytes(StandardCharsets.UTF_8))));
            else host.run(i, c, workingDirectory(i) + """
                    test -f .ops-v2-patch/config-saved
                    test -s .ops-v2-patch/release.next
                    test ! -e .ops-v2-patch/mysql-next && test ! -L .ops-v2-patch/mysql-next || exit 1
                    cp -aT --reflink=auto -- data/mysql .ops-v2-patch/mysql-next
                    """, line -> {});
        } catch (IllegalStateException failure) {
            if (HostCommands.uncertainCompletion(failure)) throw failure;
            String invalid = host.capture(i, c, workingDirectory(i) + CHECK_STAGED_CONFIG);
            if (!invalid.isBlank()) throw invalidStagedConfig(invalid);
            throw new IllegalStateException("复制旧 MySQL 数据目录失败，请核对目标磁盘余量、目录权限和回退文件。", failure);
        }
        log.accept("旧 MySQL 数据目录已复制，正在切换部署配置。");
        if (!HostCommands.managedLocal(i)) {
            var current = requireStopped(i, c, source.id(), false);
            if (!current.restartDisabled() || !current.cleanExit() || !stopped.startedAt().equals(current.startedAt()))
                throw new IllegalStateException("复制期间原 MySQL 的停库状态或重启策略已变化，未切换数据目录。");
        }
        String switchData = HostCommands.managedLocal(i) ? "" : ORIGINAL_DIRECTORY + """
                original_directory data/mysql || exit 1
                test ! -e .ops-v2-patch/mysql-original && test ! -L .ops-v2-patch/mysql-original || exit 1
                mv -T -- data/mysql .ops-v2-patch/mysql-original
                original_directory .ops-v2-patch/mysql-original || exit 1
                mv -T -- .ops-v2-patch/mysql-next data/mysql
                """;
        // The MySQL copy may take minutes. Recheck every staged configuration
        // before moving the original directory or replacing any live file.
        String result = host.capture(i, c, workingDirectory(i) + CHECK_STAGED_CONFIG + switchData + """
                mv -fT -- .ops-v2-patch/env.next .env
                mv -fT -- .ops-v2-patch/application.next conf/application.yml
                mv -fT -- .ops-v2-patch/release.next .ops-compose-release.yml
                printf switched
                """);
        if (!"switched".equals(result)) throw invalidStagedConfig(result);
    }

    private static IllegalStateException invalidStagedConfig(String result) {
        String file = switch (result) {
            case "env" -> "环境变量";
            case "application" -> "应用";
            case "release" -> "镜像版本";
            default -> throw new IllegalStateException("未能确认 V2 部署配置已切换，请核对升级任务日志。");
        };
        return OperationDiagnostic.failure("切换 V2 部署配置", "核对升级暂存文件",
                "升级所需的" + file + "配置文件缺失或无效。",
                "请检查安装目录的写入权限和磁盘空间，避免在升级期间清理临时文件。");
    }

    // auto.cnf is identical in a cold copy. Both witnesses must still identify
    // the directory that was checked before shutdown and again after clean exit.
    private static final String ORIGINAL_DIRECTORY = """
            original_directory() {
                test -d "$1" && test ! -L "$1" && test ! -L data && test ! -L .ops-v2-patch || return 1
                identity=$(stat -c '%d:%i' -- "$1") || return 1
                for witness in .ops-v2-patch/mysql-source .ops-v2-patch/mysql-clean-stop; do
                    test -f "$witness" && test ! -L "$witness" && test "$(stat -c %h -- "$witness")" = 1 &&
                        test "$(cat "$witness")" = "$identity" || return 1
                done
            }
            """;

    enum Recovery {
        SAVED, BETWEEN, RESTORED, CURRENT;

        boolean hasOriginal() { return this == SAVED || this == BETWEEN; }
    }

    Recovery verifyRecovery(Map<String, Object> i, Map<String, String> c, boolean switched,
            ComposeManager.DatabaseContainer container) throws Exception {
        requireMysql(i, container);
        // Older local helpers moved data before restoring the configuration.
        // Recognize that window only with the saved config and both data trees.
        String state = host.capture(i, c, workingDirectory(i) + ORIGINAL_DIRECTORY + """
                for entry in .ops-v2-patch .ops-v2-patch/config-saved .ops-v2-patch/mysql-original \\
                        .ops-v2-patch/mysql-upgraded data data/mysql; do
                    test ! -L "$entry" || exit 1
                done
                if test -f .ops-v2-patch/config-saved &&
                        { test -d .ops-v2-patch/mysql-original || test -d .ops-v2-patch/mysql-upgraded; } &&
                        test ! -e .ops-v2-patch/mysql-source && test ! -L .ops-v2-patch/mysql-source &&
                        test ! -e .ops-v2-patch/mysql-clean-stop && test ! -L .ops-v2-patch/mysql-clean-stop; then
                    printf missing-evidence
                    exit 0
                fi
                if test -d .ops-v2-patch/mysql-original; then
                    test -f .ops-v2-patch/config-saved || exit 1
                    original_directory .ops-v2-patch/mysql-original || { printf changed; exit 0; }
                    if test -d data/mysql; then
                        test ! -e .ops-v2-patch/mysql-upgraded || exit 1
                        printf saved
                    elif test ! -e data/mysql && test ! -L data/mysql; then
                        printf between
                    fi
                elif test -d .ops-v2-patch/mysql-upgraded && test ! -L .ops-v2-patch/mysql-upgraded \\
                        && test -f .ops-v2-patch/config-saved && test -d data/mysql; then
                    original_directory data/mysql || { printf changed; exit 0; }
                    printf restored
                else
                    printf current
                fi
                """);
        if ("missing-evidence".equals(state))
            throw OperationDiagnostic.failure("核对原 MySQL 目录", "核对停库记录",
                    "缺少原 MySQL 目录标识和正常停库记录，旧版任务可能未保存。未切换目录。",
                    "请保留原机和两版离线包，校验升级前整体备份后，在另一台空服务器重建原版 V2。不要手工补写记录。");
        if ("changed".equals(state))
            throw OperationDiagnostic.failure("核对原 MySQL 目录", "核对停库记录",
                    "原 MySQL 数据目录已变化或缺少停库记录，未切换目录。", "请核对原目录和停库记录，勿手工补写。");
        if ("restored".equals(state) || "saved".equals(state) || "between".equals(state) && !container.running()) {
            compose.requireExclusiveMysqlMount(i, c, container.id());
            String uuid = host.capture(i, c, HostCommands.managedLocal(i)
                    ? HostCommands.localFiles(i, "mysql-recovery-id") : workingDirectory(i) + """
                    file=.ops-v2-patch/mysql-original/auto.cnf
                    if test ! -d .ops-v2-patch/mysql-original; then file=data/mysql/auto.cnf; fi
                    test -f "$file" && test ! -L "$file" && test "$(stat -c %s -- "$file")" -le 4096 || exit 1
                    sed -nE 's/^server-uuid[[:space:]]*=[[:space:]]*([a-fA-F0-9-]{36})[[:space:]]*$/\\1/p' "$file"
                    """).strip();
            if (!uuid.matches("[a-fA-F0-9-]{36}") || !text(i, "databaseIdentity", "").startsWith(uuid + "/"))
                throw new IllegalStateException("保存的旧 MySQL 数据目录不属于原实例，已停止回退。");
            if (!"restored".equals(state)) return "between".equals(state) ? Recovery.BETWEEN : Recovery.SAVED;
        }
        if ("restored".equals(state) && !container.running()) return Recovery.RESTORED;
        if (switched || !("current".equals(state) || "restored".equals(state)))
            throw new IllegalStateException("找不到原 MySQL 数据目录或状态不符。请核对升级回退文件。");
        if ("current".equals(state)) verifyCurrentSource(i, c);
        return "restored".equals(state) ? Recovery.RESTORED : Recovery.CURRENT;
    }

    // A cold copy has the same server UUID as the source. Verify the original
    // inode too, and never replace files if an operator changed the deployment.
    private void verifyCurrentSource(Map<String, Object> i, Map<String, String> c) throws Exception {
        String result = host.capture(i, c, workingDirectory(i) + """
                patch=.ops-v2-patch
                test -d data/mysql && test ! -e "$patch/mysql-original" && test ! -e "$patch/mysql-upgraded" || exit 0
                unchanged() {
                    test -f "$1" && test ! -L "$1" && test -f "$2" && test ! -L "$2" &&
                        a=$(sha256sum < "$1") && b=$(sha256sum < "$2") && test "$a" = "$b"
                }
                confirmed=no
                for marker in "$patch/mysql-source" "$patch/mysql-clean-stop"; do
                    test ! -L "$marker" || exit 0
                    if test -e "$marker"; then
                        test -f "$marker" && test "$(cat "$marker")" = "$(stat -c '%d:%i' -- data/mysql)" || exit 0
                        confirmed=yes
                    fi
                done
                if test -e "$patch/config-saved"; then
                    test -f "$patch/config-saved" && test "$confirmed" = yes || exit 0
                    unchanged "$patch/env.before" .env && unchanged "$patch/application.before" conf/application.yml || exit 0
                    if test -e "$patch/release.before" || test -e .ops-compose-release.yml; then
                        unchanged "$patch/release.before" .ops-compose-release.yml || exit 0
                    fi
                elif test -e "$patch/mysql-next" || test -e "$patch/mysql-clean-stop"; then
                    exit 0
                fi
                printf original
                """);
        if (!"original".equals(result))
            throw new IllegalStateException("无法确认原 MySQL 数据目录或旧版配置，已保留现场。请核对目录、停库记录与人工修改后重试。");
    }

    Recovery restoreConfiguration(Map<String, Object> i, Map<String, String> c,
            ComposeManager.DatabaseContainer container, boolean switched, boolean upgradedContainer) throws Exception {
        compose.verifyStopped(i, c);
        var recovery = verifyRecovery(i, c, switched, container);
        if (recovery == Recovery.CURRENT && !upgradedContainer) {
            if (container.running()) {
                try (var connection = database.connect(i, c)) {
                    if (!MySqlJdbc.databaseIdentity(connection).equals(i.get("databaseIdentity")))
                        throw new IllegalStateException("当前 MySQL 身份与原库不符，已保留现场。请核对原实例连接和数据目录。");
                }
                // An operator may have started the held source while the copy
                // was in progress. Recreate it with its original Compose policy.
                if (container.restartDisabled()) stopMysql(i, c, container, false);
            } else requireStopped(i, c, container.id(), false);
            return recovery;
        }
        if (recovery.hasOriginal()) stopMysql(i, c, container, upgradedContainer);
        else if (upgradedContainer) {
            if (recovery != Recovery.RESTORED)
                throw new IllegalStateException("找不到已保留的原 MySQL 数据目录，不能使用升级后的容器回退。");
            holdStopped(i, c, container.id(), true);
        } else if (!container.running()) requireStopped(i, c, container.id(), false);
        // Restore Compose first for both local and SSH deployments. A restart
        // after either data rename can then resume without the newer config.
        String source = recovery.hasOriginal() ? ".ops-v2-patch/mysql-original" : "data/mysql";
        host.run(i, c, workingDirectory(i) + ORIGINAL_DIRECTORY + "original_directory " + source + " || exit 1\n" + """
                if test -f .ops-v2-patch/config-saved; then
                    cp -a -- .ops-v2-patch/env.before .ops-v2-patch/env.restore
                    cp -a -- .ops-v2-patch/application.before .ops-v2-patch/application.restore
                    mv -fT -- .ops-v2-patch/env.restore .env
                    mv -fT -- .ops-v2-patch/application.restore conf/application.yml
                    if test -f .ops-v2-patch/release.before; then
                        cp -a -- .ops-v2-patch/release.before .ops-v2-patch/release.restore
                        mv -fT -- .ops-v2-patch/release.restore .ops-compose-release.yml
                    else
                        rm -f -- .ops-compose-release.yml
                    fi
                fi
                """, line -> {});
        return recovery;
    }

    void restoreDatabase(Map<String, Object> i, Map<String, String> c, Recovery recovery, String containerId,
            boolean upgradedContainer, Consumer<String> log) throws Exception {
        if (!recovery.hasOriginal()) return;
        var stopped = requireStopped(i, c, containerId, upgradedContainer);
        if (!stopped.restartDisabled() || recovery != verifyRecovery(i, c, false, stopped))
            throw new IllegalStateException("MySQL 回退目录已变化，请重新核对。");
        if (HostCommands.managedLocal(i)) {
            host.capture(i, c, HostCommands.localFiles(i, "mysql-restore-" + containerId));
        } else {
            host.run(i, c, workingDirectory(i) + ORIGINAL_DIRECTORY + """
                    original_directory .ops-v2-patch/mysql-original || exit 1
                    test ! -L data/mysql && test ! -L .ops-v2-patch/mysql-upgraded || exit 1
                    if test -d data/mysql; then
                        test ! -e .ops-v2-patch/mysql-upgraded || exit 1
                        mv -T -- data/mysql .ops-v2-patch/mysql-upgraded
                    elif test -d .ops-v2-patch/mysql-next; then
                        # Upgrade stopped between renames. Preserve a distinct resumed-rollback layout.
                        test ! -L .ops-v2-patch/mysql-next && test ! -e .ops-v2-patch/mysql-upgraded || exit 1
                        mv -T -- .ops-v2-patch/mysql-next .ops-v2-patch/mysql-upgraded
                    fi
                    original_directory .ops-v2-patch/mysql-original || exit 1
                    mv -T -- .ops-v2-patch/mysql-original data/mysql
                    original_directory data/mysql || exit 1
                    """, line -> {});
        }
        log.accept("已切回原 MySQL 数据目录及原厂部署配置。");
    }

    void removeRecoveredJournal(Map<String, Object> i, Map<String, String> c) throws Exception {
        if (HostCommands.managedLocal(i)) host.capture(i, c, HostCommands.localFiles(i, "mysql-clean"));
        else compose.requireExclusiveMysqlMount(i, c, compose.databaseContainer(i, c).id());
        host.run(i, c, workingDirectory(i) + ORIGINAL_DIRECTORY + """
                test ! -L .ops-v2-patch && test ! -e .ops-v2-patch/mysql-original || exit 1
                if test -e .ops-v2-patch/mysql-upgraded || test -e .ops-v2-patch/mysql-clean-stop; then
                    original_directory data/mysql || exit 1
                fi
                rm -rf -- .ops-v2-patch
                """, line -> {});
    }

    static void requireMysql(Map<String, Object> i, ComposeManager.DatabaseContainer container) {
        if (container.running() ? !"running".equals(container.status())
                : !("exited".equals(container.status()) || "created".equals(container.status())))
            throw new IllegalStateException("内置 MySQL 正在重启、暂停或状态不确定，请等待容器稳定后重试。");
        String data = path(text(i, "path", "")) + "/" + DATA;
        int matches = 0;
        for (var item : container.mounts()) {
            if (!(item instanceof Map<?, ?> mount)) throw new IllegalStateException("无法核对 MySQL 挂载。");
            String source = text(mount, "Source", ""), dest = text(mount, "Destination", "");
            if ("/var/lib/mysql".equals(dest) && "bind".equals(mount.get("Type"))
                    && data.equals(source) && Boolean.TRUE.equals(mount.get("RW"))) matches++;
            else if ("/var/lib/mysql".equals(dest) || dest.startsWith("/var/lib/mysql/")
                    || source.equals(data) || source.startsWith(data + "/") || source.startsWith(recoveryPath(i) + "/"))
                throw new IllegalStateException("当前 MySQL 存在异常数据挂载，未切换目录。");
        }
        if (matches != 1) throw new IllegalStateException("MySQL 数据卷与原厂单机部署不一致，未切换目录。");
    }

    private ComposeManager.DatabaseContainer stopMysql(Map<String, Object> i, Map<String, String> c,
            ComposeManager.DatabaseContainer container, boolean copy) throws Exception {
        if (container.running()) host.run(i, c, "docker stop -t 180 " + quote(container.id()), line -> {});
        return holdStopped(i, c, container.id(), copy);
    }

    private ComposeManager.DatabaseContainer requireStopped(Map<String, Object> i, Map<String, String> c,
            String id, boolean copy) throws Exception {
        var actual = compose.databaseContainer(i, c);
        requireMysql(i, actual);
        if (!id.equals(actual.id()) || actual.running())
            throw new IllegalStateException("内置 MySQL 仍在运行或已被替换，未切换数据目录。");
        if (!actual.cleanExit() && !"created".equals(actual.status())) {
            if (!copy) throw new IllegalStateException("原 MySQL 未正常退出，已保留原数据目录。");
            String confirmed = host.capture(i, c, workingDirectory(i) + """
                    marker=.ops-v2-patch/mysql-clean-stop
                    original=.ops-v2-patch/mysql-original
                    if ! test -d "$original" && test -d .ops-v2-patch/mysql-upgraded; then original=data/mysql; fi
                    if test -f "$marker" && test ! -L "$marker" && test -d "$original" \\
                            && test "$(cat "$marker")" = "$(stat -c '%d:%i' -- "$original")"; then printf clean; fi
                    """);
            if (!"clean".equals(confirmed))
                throw new IllegalStateException("升级副本异常退出，无法确认原 MySQL 已正常停写并完成冷备，已保留数据目录。");
        }
        compose.requireExclusiveMysqlMount(i, c, id);
        return actual;
    }

    private ComposeManager.DatabaseContainer holdStopped(Map<String, Object> i, Map<String, String> c,
            String id, boolean copy) throws Exception {
        var actual = requireStopped(i, c, id, copy);
        // Hold both the source during the cold copy and the upgraded container
        // during rollback. Recreating from Compose restores the intended policy.
        if (!actual.restartDisabled()) {
            if (HostCommands.managedLocal(i))
                host.capture(i, c, HostCommands.localFiles(i, "mysql-hold-" + id));
            else host.run(i, c, "docker update --restart=no " + quote(id), line -> {});
            var held = requireStopped(i, c, id, copy);
            if (!held.restartDisabled() || !actual.startedAt().equals(held.startedAt())
                    || !actual.image().equals(held.image()) || !actual.status().equals(held.status()))
                throw new IllegalStateException("未能确认内置 MySQL 已停用自动重启，未切换数据目录。");
            return held;
        }
        return actual;
    }
}
