package com.dataease.migration.operations.app;

import com.dataease.migration.operations.core.OperationDiagnostic;
import com.dataease.migration.operations.core.OperationsApiException;
import com.dataease.migration.operations.core.PlatformLogs;
import jakarta.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

@Component
public final class PrecheckRuns {
    private static final Duration RETENTION = Duration.ofMinutes(10);
    private final OperationsService operations;
    private final PlatformLogs logs;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final ExecutorService worker = new ThreadPoolExecutor(
            2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8),
            runnable -> {
                Thread thread = new Thread(runnable, "operations-precheck");
                thread.setDaemon(true);
                return thread;
            });

    public PrecheckRuns(OperationsService operations, PlatformLogs logs) {
        this.operations = operations;
        this.logs = logs;
    }

    public synchronized Map<String, Object> start(String owner, Map<String, Object> command) {
        return start(owner, command, false);
    }

    public synchronized Map<String, Object> start(String owner, Map<String, Object> command, boolean submit) {
        cleanExpired();
        if (runs.size() >= 128) throw busy();
        Run run = new Run(owner);
        runs.put(run.id, run);
        try {
            worker.execute(() -> execute(run, command, submit));
        } catch (RejectedExecutionException rejected) {
            runs.remove(run.id);
            throw busy();
        }
        return operations.publicRecord(run.snapshot());
    }

    public Map<String, Object> snapshot(String owner, String id) {
        Run run = runs.get(id);
        if (run == null || !run.owner.equals(owner) || run.expired(Instant.now()))
            throw OperationsApiException.notFound("预检查记录已失效，请重新检查。");
        return operations.publicRecord(run.snapshot());
    }

    private void execute(Run run, Map<String, Object> command, boolean submit) {
        try {
            Map<String, Object> result = submit
                    ? operations.checkAndSubmit(command, run::event)
                    : operations.precheck(command, run::event);
            run.finish(submit ? "submission" : "precheck", result);
        } catch (OperationsApiException failure) {
            if (failure.diagnostic() != null)
                logs.publish(PlatformLogs.Level.WARN, "预检查", failure.diagnostic().retainedMessage(), run.id);
            run.fail(failure.getMessage(), failure.diagnostic());
        } catch (Exception failure) {
            var diagnostic = OperationDiagnostic.find(failure);
            if (diagnostic == null) diagnostic = new OperationDiagnostic(run.failedStep(),
                    "服务端未能完成检查。", "请在运维中心服务日志中按诊断编号查找对应记录。", "");
            logs.publish(PlatformLogs.Level.ERROR, "预检查", diagnostic.retainedMessage(), run.id);
            run.fail(diagnostic.summary(), diagnostic);
        }
    }

    @Scheduled(fixedDelay = 60_000)
    public void cleanExpired() {
        Instant now = Instant.now();
        runs.values().removeIf(run -> run.expired(now));
    }

    @PreDestroy
    public void close() {
        worker.shutdownNow();
    }

    private static OperationsApiException busy() {
        return new OperationsApiException(HttpStatus.TOO_MANY_REQUESTS, "预检查任务较多，请稍后重试。");
    }

    private static final class Run {
        private final String id = UUID.randomUUID().toString();
        private final String owner;
        private final List<Map<?, ?>> checks = new ArrayList<>();
        private String state = "queued", current = "", error = "";
        private String resultKey;
        private Map<String, Object> result;
        private OperationDiagnostic diagnostic;
        private Instant expires;

        private Run(String owner) {
            this.owner = owner;
        }

        private synchronized void event(Map<String, Object> event) {
            if ("submitting".equals(event.get("type"))) {
                state = "submitting";
                current = "";
                return;
            }
            state = "running";
            if ("running".equals(event.get("type"))) current = (String) event.get("title");
            else if (event.get("check") instanceof Map<?, ?> check) {
                checks.add(check);
                current = "";
            }
        }

        private synchronized void finish(String key, Map<String, Object> result) {
            resultKey = key;
            this.result = result;
            state = "completed";
            current = "";
            expires = Instant.now().plus(RETENTION);
        }

        private synchronized String failedStep() {
            return current.isBlank() ? "处理预检查" : current;
        }

        private synchronized void fail(String message, OperationDiagnostic diagnostic) {
            state = "failed";
            current = "";
            error = message;
            this.diagnostic = diagnostic;
            expires = Instant.now().plus(RETENTION);
        }

        private synchronized boolean expired(Instant now) {
            return expires != null && !now.isBefore(expires);
        }

        private synchronized Map<String, Object> snapshot() {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("id", id);
            snapshot.put("state", state);
            snapshot.put("current", current);
            snapshot.put("checks", List.copyOf(checks));
            if (result != null) snapshot.put(resultKey, result);
            if (!error.isBlank()) snapshot.put("error", error);
            if (diagnostic != null) snapshot.put("diagnostic", diagnostic.view(id));
            return snapshot;
        }
    }
}
