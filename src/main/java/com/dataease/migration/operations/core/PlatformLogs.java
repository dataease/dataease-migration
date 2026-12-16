package com.dataease.migration.operations.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Platform events contain operator-facing summaries constructed by the application. */
@Component
public final class PlatformLogs {
    private static final Logger LOG = LoggerFactory.getLogger(PlatformLogs.class);
    private static final Duration RETENTION = Duration.ofDays(14);
    private static final int CAPACITY = 10_000;
    private static final int PAGE_SIZE = 100;
    private static final Set<String> LEVELS = Set.of("INFO", "WARN", "ERROR");
    private final OperationsStore store;

    public PlatformLogs(OperationsStore store) {
        this.store = store;
    }

    public enum Level { INFO, WARN, ERROR }

    public record Entry(long sequence, Instant time, String level, String source, String message, String reference) {}

    public record Page(List<Entry> entries, Long nextBefore) {}

    @EventListener(ApplicationReadyEvent.class)
    public void ready() {
        publish(Level.INFO, "运维服务", "运维中心服务已启动。", "");
    }

    @EventListener(ContextClosedEvent.class)
    public void stopping() {
        publish(Level.INFO, "运维服务", "运维中心服务正在停止。", "");
    }

    /** Pass only fixed summaries or vetted diagnostics, never raw exceptions or command output. */
    public boolean publish(Level level, String source, String message, String reference) {
        LOG.atLevel(org.slf4j.event.Level.valueOf(level.name()))
                .log("{}{} {}", source, reference.isEmpty() ? "" : " [" + reference + "]", message);
        Instant now = Instant.now();
        try {
            store.appendPlatformLog(level, source, message, reference, now, now.minus(RETENTION), CAPACITY);
            return true;
        } catch (SQLException failure) {
            // A logging failure must not replace the operation's actual result.
            LOG.error("Could not persist platform event ({})", failure.getClass().getSimpleName());
            return false;
        }
    }

    public Page list(String level, String query, String before) {
        String filter = level.strip().toUpperCase(Locale.ROOT);
        String keyword = query.strip();
        if ((!filter.isEmpty() && !LEVELS.contains(filter)) || keyword.length() > 128)
            throw OperationsApiException.badRequest("日志级别或搜索内容无效。");
        long cursor = Long.MAX_VALUE;
        if (!before.isEmpty()) {
            try {
                cursor = Long.parseLong(before);
                if (cursor <= 0) throw new NumberFormatException();
            } catch (NumberFormatException invalid) {
                throw OperationsApiException.badRequest("日志分页位置无效，请刷新后重试。");
            }
        }
        try {
            var entries = store.platformLogs(filter, keyword, cursor, Instant.now().minus(RETENTION), PAGE_SIZE + 1);
            Long nextBefore = entries.size() > PAGE_SIZE ? entries.get(PAGE_SIZE - 1).sequence() : null;
            return new Page(List.copyOf(entries.subList(0, Math.min(entries.size(), PAGE_SIZE))), nextBefore);
        } catch (SQLException failure) {
            LOG.error("Could not read platform events ({})", failure.getClass().getSimpleName());
            throw new OperationsApiException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法读取平台运行日志，请稍后重试。");
        }
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 3_600_000)
    public void pruneExpired() {
        try {
            store.prunePlatformLogs(Instant.now().minus(RETENTION));
        } catch (SQLException failure) {
            LOG.error("Could not prune expired platform events ({})", failure.getClass().getSimpleName());
        }
    }
}
