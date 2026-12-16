package com.dataease.migration.operations.api;

import com.dataease.migration.operations.core.PlatformLogs;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class PlatformLogController {
    private final PlatformLogs logs;

    public PlatformLogController(PlatformLogs logs) {
        this.logs = logs;
    }

    @GetMapping("/api/ops/platform-logs")
    public PlatformLogs.Page list(
            @RequestParam(defaultValue = "") String level,
            @RequestParam(defaultValue = "") String query,
            @RequestParam(defaultValue = "") String before) {
        return logs.list(level, query, before);
    }
}
