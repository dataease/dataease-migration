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
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(PrecheckRuns.class);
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

    public Map<String, Object> start(String owner, Map<String, Object> command) {
        return start(owner, command, false);
    }

    public Map<String, Object> start(String owner, Map<String, Object> command, boolean submit) {
        Run run = new Run(owner);
        synchronized (this) {
            cleanExpired();
            if (runs.size() >= 128) throw busy();
            runs.put(run.id, run);
        }
        try {
            // Pausing checks only the local selection and locks. Remote work runs in the
            // task, without waiting for unrelated connection checks in this pool.
            if (OperationsService.pauseAllAutomation(command)) execute(run, command, submit);
            else worker.execute(() -> execute(run, command, submit));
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
        LOG.info("[{}] 开始预检查", run.id);
        try {
            Map<String, Object> result = submit
                    ? operations.checkAndSubmit(command, run::event)
                    : operations.precheck(command, run::event);
            String outcome = Boolean.TRUE.equals(result.get("passed")) ? "通过" : "未通过";
            String reference = result.get("logReference") instanceof String ref ? "，诊断编号 " + ref : "";
            LOG.info("[{}] 预检查{}，共 {} 项{}", run.id, outcome, run.checks.size(), reference);
            run.finish(submit ? "submission" : "precheck", result);
        } catch (OperationsApiException failure) {
            if (failure.diagnostic() != null)
                logs.publish(PlatformLogs.Level.WARN, "预检查", failure.diagnostic().retainedMessage(), run.id);
            else LOG.warn("[{}] 预检查未完成，HTTP {}", run.id, failure.status().value());
            run.fail(failure.getMessage(), failure.diagnostic());
        } catch (Exception failure) {
            var diagnostic = OperationDiagnostic.find(failure);
            if (diagnostic == null) diagnostic = OperationDiagnostic.unexpected(run.failedStep());
            logs.publishFailure("预检查", diagnostic.retainedMessage(), run.id, failure);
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
                if (LOG.isDebugEnabled()) {
                    String status = switch (Objects.toString(check.get("status"), "")) {
                        case "passed" -> "通过";
                        case "blocked" -> "阻断";
                        case "warning" -> "需关注";
                        default -> "未确认";
                    };
                    LOG.debug("[{}] {} · {}", id, Objects.toString(check.get("title"), current), status);
                }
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
