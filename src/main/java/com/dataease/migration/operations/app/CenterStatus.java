package com.dataease.migration.operations.app;

import com.dataease.migration.operations.core.OperationsProperties;
import com.dataease.migration.operations.core.OperationsStore;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/** Controller resources only. These checks never open a connection to a managed instance. */
@Service
public final class CenterStatus {
    private final OperationsProperties properties;
    private final OperationsStore store;
    private final ApplicationAvailability availability;

    public CenterStatus(OperationsProperties properties, OperationsStore store, ApplicationAvailability availability) {
        this.properties = properties;
        this.store = store;
        this.availability = availability;
    }

    public record Disk(long totalBytes, long availableBytes, String warning) {}
    public record Memory(String label, long usedBytes, long totalBytes) {}
    public record Snapshot(Instant measuredAt, String status, long uptimeMs, Disk disk, Memory memory,
                           Long recentErrors, List<String> warnings) {}

    static Disk disk(Path directory) {
        try {
            var volume = Files.getFileStore(directory);
            long total = volume.getTotalSpace(), available = volume.getUsableSpace();
            String warning = "";
            if (volume.isReadOnly() || !Files.isWritable(directory)) warning = "数据盘不可写";
            else if (total <= 0) warning = "无法读取数据盘容量";
            else if (available < 2L * 1024 * 1024 * 1024) warning = "数据盘可用不足 2 GB";
            else if (available < total / 10) warning = "数据盘可用不足 10%";
            return new Disk(total,available,warning);
        } catch (IOException | SecurityException unavailable) {
            return new Disk(-1,-1,"无法读取数据盘容量");
        }
    }

    private static Memory memory() {
        // Prefer the container's working set when the cgroup has a finite limit.
        // On bare hosts and unlimited containers, report the JVM's own heap explicitly.
        for (String prefix : List.of("/sys/fs/cgroup/memory.", "/sys/fs/cgroup/memory/memory.")) {
            boolean v1 = prefix.endsWith("/memory/memory.");
            try {
                long limit = Long.parseLong(Files.readString(Path.of(prefix + (v1 ? "limit_in_bytes" : "max"))).trim());
                if (limit <= 0 || limit >= Long.MAX_VALUE / 2) continue;
                long used = Long.parseLong(Files.readString(Path.of(prefix + (v1 ? "usage_in_bytes" : "current"))).trim());
                String field = v1 ? "total_inactive_file " : "inactive_file ";
                for (String line : Files.readAllLines(Path.of(prefix + "stat")))
                    if (line.startsWith(field)) used -= Long.parseLong(line.substring(field.length()).trim());
                return new Memory("容器内存",Math.max(0, used),limit);
            } catch (IOException | NumberFormatException | SecurityException unavailable) {
                // A missing or unlimited cgroup is normal for the standalone JAR.
            }
        }
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        return new Memory("JVM 堆内存",heap.getUsed(),heap.getMax());
    }

    public Snapshot snapshot() {
        Instant now = Instant.now();
        var disk = disk(properties.dataDirectory());
        var memory = memory();
        var warnings = new ArrayList<String>();
        boolean ready = availability.getLivenessState() == LivenessState.CORRECT
                && availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;
        if (!ready) warnings.add("运维服务未就绪");
        if (!disk.warning().isEmpty()) warnings.add(disk.warning());
        if (memory.totalBytes() > 0 && memory.usedBytes() >= memory.totalBytes() * .90)
            warnings.add(memory.label() + "已用 ≥ 90%");
        Long errors = null;
        try {
            errors = store.errorCountSince(now.minus(1, ChronoUnit.HOURS));
        } catch (SQLException failure) {
            warnings.add("无法读取运维数据库");
        }
        String status = !ready || errors == null ? "异常" : warnings.isEmpty() ? "运行中" : "需关注";
        return new Snapshot(now,status,ManagementFactory.getRuntimeMXBean().getUptime(),disk,memory,errors,warnings);
    }
}
