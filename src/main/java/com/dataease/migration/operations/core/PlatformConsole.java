package com.dataease.migration.operations.core;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import ch.qos.logback.core.ConsoleAppender;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/** Mirror the console before Spring creates the store. Logging threads never wait on SQLite. */
public final class PlatformConsole extends ConsoleAppender<ILoggingEvent> {
    static final String EVENTS = "com.dataease.migration.operations.PlatformEvents";
    static final ArrayBlockingQueue<PlatformLogs.Entry> pending = new ArrayBlockingQueue<>(2048);
    static final AtomicLong dropped = new AtomicLong();
    private static final ThreadLocal<Boolean> rendering = new ThreadLocal<>();
    private static Lines stdout, stderr;

    public static void install() {
        if (stdout != null) return;
        stdout = new Lines(System.out, "stdout", "INFO");
        stderr = new Lines(System.err, "stderr", "ERROR");
        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        if ("true".equals(System.getenv("DEOPS_SUPERVISOR_PIPE"))) {
            Thread reader = new Thread(PlatformConsole::readSupervisor, "local-executor-log");
            reader.setDaemon(true);
            reader.start();
        }
    }

    static void flushPartial(boolean closing) {
        if (stdout != null) stdout.finish(closing);
        if (stderr != null) stderr.finish(closing);
    }

    private static void readSupervisor() {
        try (var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null; ) {
                String level = line.contains("failed") ? "ERROR" : line.contains("refused")
                        || line.contains("[DEOPS_HOST:") ? "WARN" : "INFO";
                enqueue(Instant.now(), level, "本机执行器", line, "");
            }
        } catch (IOException ignored) {
            enqueue(Instant.now(), "WARN", "本机执行器", "本机执行器日志通道已断开。", "");
        }
    }

    @Override
    protected void append(ILoggingEvent event) {
        // Keep Boot's original console output. Do not capture it a second time as stdout.
        rendering.set(true);
        try {
            super.append(event);
        } finally {
            rendering.remove();
        }
        if (EVENTS.equals(event.getLoggerName())) return; // synchronously persisted by publish()
        String reference = "";
        if (event.getKeyValuePairs() != null)
            for (var pair : event.getKeyValuePairs())
                if ("reference".equals(pair.key)) reference = LogText.reference(String.valueOf(pair.value));
        String message = "[" + event.getThreadName() + "] " + event.getFormattedMessage();
        if (event.getThrowableProxy() != null) message += frames(event.getThrowableProxy());
        enqueue(event.getInstant(), event.getLevel().toString(), event.getLoggerName(), message, reference);
    }

    // Exception messages from drivers can contain full connection strings or command arguments.
    // Retain the exception type, chain and location without copying those arguments.
    static String frames(IThrowableProxy cause) {
        var out = new StringBuilder();
        for (int n = 0; cause != null && n < 8 && out.length() < LogText.LIMIT; n++, cause = cause.getCause()) {
            out.append(n == 0 ? "\n" : "\nCaused by: ").append(cause.getClassName());
            if (cause instanceof ch.qos.logback.classic.spi.ThrowableProxy proxy
                    && proxy.getThrowable() instanceof java.sql.SQLException sql) {
                out.append(" (错误码 ").append(sql.getErrorCode());
                if (sql.getSQLState() != null && sql.getSQLState().matches("[0-9A-Z]{5}"))
                    out.append(", SQLState ").append(sql.getSQLState());
                out.append(')');
            }
            StackTraceElementProxy[] frames = cause.getStackTraceElementProxyArray();
            if (frames == null) continue;
            for (int i = 0; i < Math.min(frames.length, 16); i++)
                out.append("\n    ").append(frames[i].getSTEAsString());
            if (frames.length > 16) out.append("\n    … ").append(frames.length - 16).append(" more");
        }
        return out.toString();
    }

    private static void enqueue(Instant time, String level, String source, String message, String reference) {
        if (message.isBlank()) return;
        if (!pending.offer(new PlatformLogs.Entry(0, time, level, LogText.clean(source), LogText.clean(message), reference)))
            dropped.incrementAndGet();
    }

    private static final class Lines extends OutputStream {
        private final PrintStream original;
        private final String source;
        private final String level;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private boolean inKey;
        private long lastWrite;

        Lines(PrintStream original, String source, String level) {
            this.original = original;
            this.source = source;
            this.level = level;
        }

        @Override public void write(int b) {
            original.write(b);
            if (rendering.get() == null) synchronized (this) {
                lastWrite = System.nanoTime();
                add(b);
            }
        }

        @Override public void write(byte[] bytes, int off, int len) {
            original.write(bytes, off, len);
            if (rendering.get() == null) synchronized (this) {
                lastWrite = System.nanoTime();
                for (int i = off; i < off + len; i++) add(bytes[i]);
            }
        }

        synchronized void finish(boolean closing) {
            if (buffer.size() > 0 && (closing || System.nanoTime() - lastWrite > 1_000_000_000L))
                add('\n');
        }

        private void add(int b) {
            if (b != '\n') {
                if (buffer.size() < LogText.LIMIT * 3) buffer.write(b);
                return;
            }
            String line = buffer.toString(StandardCharsets.UTF_8);
            buffer.reset();
            if (!inKey) enqueue(Instant.now(), level, source, line, "");
            if (line.contains("-----BEGIN ")) inKey = true;
            if (line.contains("-----END ")) inKey = false;
        }

        @Override public void flush() { original.flush(); }
    }
}
