package com.dataease.migration.operations.core;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Component
public final class PlatformLogs {
    private static final Logger EVENTS = LoggerFactory.getLogger(PlatformConsole.EVENTS);
    private static final Logger TASKS = LoggerFactory.getLogger("com.dataease.migration.Task");
    private static final Duration RETENTION = Duration.ofDays(14);
    private static final int PAGE_SIZE = 100;
    private static final int BATCH_SIZE = 512;
    private final OperationsStore store;
    private final ch.qos.logback.classic.Logger application =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("com.dataease.migration");
    private final java.util.concurrent.ScheduledExecutorService writer =
            Executors.newSingleThreadScheduledExecutor(job -> {
                var t = new Thread(job, "platform-log-writer");
                t.setDaemon(true);
                return t;
            });

    public PlatformLogs(OperationsStore store) {
        this.store = store;
    }

    public enum Level { TRACE, DEBUG, INFO, WARN, ERROR }

    public record Entry(long sequence, Instant time, String level, String source, String message, String reference) {}

    public record Page(List<Entry> entries, Long nextBefore, boolean moreAfter, String outputLevel) {}

    @PostConstruct
    void startWriter() {
        writer.scheduleWithFixedDelay(this::flush, 0, 250, TimeUnit.MILLISECONDS);
    }

    private void flush() {
        PlatformConsole.flushPartial(false);
        if (PlatformConsole.pending.isEmpty() && PlatformConsole.dropped.get() == 0) return;
        synchronized (store) {
            drainBatch();
        }
    }

    private void drainBatch() {
        var batch = new ArrayList<Entry>();
        int count = PlatformConsole.pending.drainTo(batch, BATCH_SIZE);
        long lost = PlatformConsole.dropped.getAndSet(0);
        if (lost > 0)
            batch.add(new Entry(0, Instant.now(), "WARN", "日志服务",
                    "有 " + lost + " 条控制台日志未能入库，请检查进程输出和磁盘空间。", ""));
        if (batch.isEmpty()) return;
        try {
            store.appendPlatformLogs(batch, true, 20_000);
        } catch (SQLException | RuntimeException failure) {
            PlatformConsole.dropped.addAndGet(lost + count);
            if (lost == 0) EVENTS.error("Cannot persist console logs ({})", failure.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void stopWriter() {
        writer.shutdown();
        PlatformConsole.flushPartial(true);
        synchronized (store) {
            // Do not let other threads still logging during shutdown prevent process exit.
            int pending = PlatformConsole.pending.size();
            do {
                drainBatch();
                pending -= BATCH_SIZE;
            } while (pending > 0);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void ready() {
        publish(Level.INFO, "运维服务", "运维中心服务已启动。", "");
    }

    @EventListener(ContextClosedEvent.class)
    public void stopping() {
        publish(Level.INFO, "运维服务", "运维中心服务正在停止。", "");
    }

    /** Curated events must be searchable immediately when a diagnostic link is returned. */
    public boolean publish(Level level, String source, String message, String reference) {
        // Drain earlier console output before writing an immediately searchable event.
        flush();
        var entry = new Entry(0, Instant.now(), level.name(), LogText.clean(source),
                LogText.clean(message), LogText.reference(reference));
        EVENTS.atLevel(org.slf4j.event.Level.valueOf(level.name())).log("{}{} {}", entry.source(),
                entry.reference().isEmpty() ? "" : " [" + entry.reference() + "]", entry.message());
        try {
            store.appendPlatformLogs(List.of(entry), false, 10_000);
            return true;
        } catch (SQLException | RuntimeException failure) {
            EVENTS.error("Could not persist platform event ({})", failure.getClass().getSimpleName());
            return false;
        }
    }

    public boolean publishFailure(String source, String message, String reference, Throwable cause) {
        return publish(Level.ERROR, source, message
                + PlatformConsole.frames(new ch.qos.logback.classic.spi.ThrowableProxy(cause)), reference);
    }

    public static void taskLine(String taskId, String message) {
        if (!TASKS.isInfoEnabled() && !message.startsWith("── 失败")) return;
        var line = message.startsWith("── 失败") ? TASKS.atError() : TASKS.atInfo();
        line.addKeyValue("reference", taskId).log("[{}] {}", taskId, LogText.clean(message));
    }

    public String outputLevel() {
        return application.getEffectiveLevel().toString();
    }

    // Scope verbosity to our package. Framework TRACE can log request payloads and JDBC parameters.
    public synchronized String setOutputLevel(String level) {
        String value = validateLevel(level);
        String previous = outputLevel();
        if (!previous.equals(value)) {
            application.setLevel(ch.qos.logback.classic.Level.toLevel(value));
            publish(Level.INFO, "日志服务", "管理员调整平台输出级别，" + previous + " → " + value + "。", "");
        }
        return outputLevel();
    }

    private String validateLevel(String level) {
        try {
            return Level.valueOf(level == null ? "" : level.strip().toUpperCase(Locale.ROOT)).name();
        } catch (IllegalArgumentException invalid) {
            throw OperationsApiException.badRequest("请选择 TRACE、DEBUG、INFO、WARN 或 ERROR。");
        }
    }

    public Page list(String level, String query, String before, String after) {
        String filter = level.isBlank() ? "" : validateLevel(level);
        String keyword = query.strip();
        if (keyword.length() > 128) throw OperationsApiException.badRequest("搜索内容最多 128 个字符。");
        boolean forward = !after.isEmpty();
        long cursor = Long.MAX_VALUE;
        if (!before.isEmpty() || forward) {
            try {
                cursor = Long.parseLong(forward ? after : before);
                if (forward ? !before.isEmpty() || cursor < 0 : cursor <= 0) throw new NumberFormatException();
            } catch (NumberFormatException invalid) {
                throw OperationsApiException.badRequest("日志分页位置无效，请刷新后重试。");
            }
        }
        try {
            var entries = store.platformLogs(filter, keyword, cursor, forward, Instant.now().minus(RETENTION), PAGE_SIZE + 1);
            boolean more = entries.size() > PAGE_SIZE;
            Long nextBefore = !forward && more ? entries.get(PAGE_SIZE - 1).sequence() : null;
            return new Page(List.copyOf(entries.subList(0, Math.min(entries.size(), PAGE_SIZE))),
                    nextBefore, forward && more, outputLevel());
        } catch (SQLException failure) {
            EVENTS.error("Could not read platform events ({})", failure.getClass().getSimpleName());
            throw new OperationsApiException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法读取平台运行日志，请稍后重试。");
        }
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 0)
    public void pruneExpired() {
        try {
            store.prunePlatformLogs(Instant.now().minus(RETENTION));
        } catch (SQLException failure) {
            EVENTS.error("Could not prune expired platform events ({})", failure.getClass().getSimpleName());
        }
    }
}
