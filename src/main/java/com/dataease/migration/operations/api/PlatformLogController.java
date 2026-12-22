package com.dataease.migration.operations.api;

import com.dataease.migration.operations.core.PlatformLogs;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/ops/platform-logs")
public final class PlatformLogController {
    private final PlatformLogs logs;

    public PlatformLogController(PlatformLogs logs) {
        this.logs = logs;
    }

    @GetMapping
    public PlatformLogs.Page list(
            @RequestParam(defaultValue = "") String level,
            @RequestParam(defaultValue = "") String query,
            @RequestParam(defaultValue = "") String before,
            @RequestParam(defaultValue = "") String after) {
        return logs.list(level, query, before, after);
    }

    @PutMapping("/level")
    public Map<String, String> setLevel(@RequestBody Map<String, String> request) {
        return Map.of("outputLevel", logs.setOutputLevel(request.get("level")));
    }
}
