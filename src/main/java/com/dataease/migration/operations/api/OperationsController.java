package com.dataease.migration.operations.api;

import com.dataease.migration.operations.app.CenterStatus;
import com.dataease.migration.operations.app.OperationsService;
import com.dataease.migration.operations.app.PrecheckRuns;
import com.dataease.migration.operations.auth.OperationsAuthService;
import com.dataease.migration.operations.core.OperationsApiException;
import com.dataease.migration.operations.media.ArchiveSupport;

import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.ResourceRegionHttpMessageConverter;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

@RestController
@RequestMapping("/api/ops")
public final class OperationsController {
    private final OperationsService operations;
    private final CenterStatus center;
    private final OperationsAuthService authentication;
    private final PrecheckRuns prechecks;
    private final ConcurrentHashMap<String, Download> exports = new ConcurrentHashMap<>();
    private final Semaphore exportSlots = new Semaphore(4);

    private record Download(Path file, String owner, Instant expires) {}

    public OperationsController(
            OperationsService operations, OperationsAuthService authentication, PrecheckRuns prechecks, CenterStatus center) {
        this.operations = operations;
        this.center = center;
        this.authentication = authentication;
        this.prechecks = prechecks;
    }

    @GetMapping("/center/status")
    public CenterStatus.Snapshot centerStatus() {
        return center.snapshot();
    }

    @GetMapping("/packages/storage")
    public Map<String,Object> packageStorage() {
        return operations.packageStorage();
    }

    @PostMapping("/packages/cleanup")
    public Map<String,Object> cleanupPackages(@RequestBody List<Map<String,Object>> selected) throws Exception {
        return operations.cleanupPackages(selected);
    }

    @GetMapping("/state")
    public Map<String, Object> state(
            @RequestParam(value = "compact", defaultValue = "false") boolean compact,
            @RequestParam(value = "history", defaultValue = "") String history,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "query", defaultValue = "") String query,
            @RequestParam(value = "filter", defaultValue = "全部") String filter,
            @RequestParam(value = "focus", defaultValue = "") String focus) {
        return compact ? operations.state(new OperationsService.TaskWindow(history, page, query, filter, focus))
                : operations.state();
    }

    @PostMapping("/instances/probe")
    public Map<String, Object> probe(@RequestBody Map<String, Object> input) throws Exception {
        return operations.probe(input);
    }

    @PostMapping("/instances")
    public ResponseEntity<Map<String, Object>> register(@RequestBody Map<String, Object> input) {
        return ResponseEntity.status(201).body(operations.register(input));
    }

    @DeleteMapping("/instances/{id}")
    public ResponseEntity<Void> removeInstance(@PathVariable String id, @RequestBody Map<String, Object> input) {
        operations.removeInstance(id, input);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/instances/{id}/connection")
    public Map<String, Object> connection(
            @PathVariable String id, @RequestBody Map<String, Object> input) throws Exception {
        return operations.updateConnection(id, input);
    }

    @PutMapping("/instances/{id}/environment")
    public Map<String, Object> environment(
            @PathVariable String id, @RequestBody Map<String, Object> input) {
        return operations.updateEnvironment(id, input);
    }

    @PostMapping("/instances/{id}/service")
    public ResponseEntity<Map<String, Object>> service(
            @PathVariable String id, @RequestBody Map<String, Object> input) throws Exception {
        return ResponseEntity.accepted().body(operations.service(id, input));
    }

    @PostMapping("/instances/{id}/uninstall")
    public ResponseEntity<Map<String, Object>> uninstall(@PathVariable String id,
            @RequestBody Map<String, Object> input, HttpServletRequest request) throws Exception {
        authentication.requirePassword(adminPassword(input), request);
        return ResponseEntity.accepted().body(operations.uninstall(id, input));
    }

    @PostMapping("/tasks/{id}/cleanup-archive")
    public Map<String, Object> cleanupArchive(@PathVariable String id,
            @RequestBody Map<String, Object> input, HttpServletRequest request) throws Exception {
        authentication.requirePassword(adminPassword(input), request);
        return operations.cleanupArchive(id, input);
    }

    @PostMapping("/instances/{id}/initial-admin")
    public ResponseEntity<Map<String, String>> initialAdmin(@PathVariable String id,
            @RequestBody Map<String, Object> input, HttpServletRequest request) throws Exception {
        authentication.requirePassword(adminPassword(input), request);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(operations.initialAdmin(id, input));
    }

    @PostMapping("/instances/{id}/save-admin")
    public ResponseEntity<Map<String, Boolean>> saveAdmin(@PathVariable String id,
            @RequestBody Map<String, Object> input, HttpServletRequest request) {
        authentication.requirePassword(adminPassword(input), request);
        operations.saveDataEaseAdmin(id, input);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(Map.of("saved", true));
    }

    @PostMapping("/instances/{id}/reset-admin")
    public ResponseEntity<Map<String, String>> resetAdmin(@PathVariable String id,
            @RequestBody Map<String, Object> input, HttpServletRequest request) {
        authentication.requirePassword(adminPassword(input), request);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(operations.resetDataEaseAdmin(id, input));
    }

    private static String adminPassword(Map<String, Object> input) {
        return input.get("password") instanceof String password ? password : "";
    }

    @GetMapping("/instances/{id}/automation")
    public Map<String, Object> automation(@PathVariable String id) throws Exception {
        return operations.automation(id);
    }

    @PostMapping("/prechecks")
    public Map<String, Object> precheck(@RequestBody Map<String, Object> input) throws Exception {
        return operations.precheck(input);
    }

    @PostMapping("/precheck-runs")
    public ResponseEntity<Map<String, Object>> startPrecheck(
            @RequestBody Map<String, Object> input, HttpServletRequest request) {
        return ResponseEntity.accepted().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(prechecks.start(sessionOwner(request), input));
    }

    @PostMapping("/task-submissions")
    public ResponseEntity<Map<String, Object>> startTaskSubmission(
            @RequestBody Map<String, Object> input, HttpServletRequest request) {
        return ResponseEntity.accepted().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(prechecks.start(sessionOwner(request), input, true));
    }

    @GetMapping({"/precheck-runs/{id}", "/task-submissions/{id}"})
    public ResponseEntity<Map<String, Object>> precheckProgress(
            @PathVariable String id, HttpServletRequest request) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(prechecks.snapshot(sessionOwner(request), id));
    }

    @PostMapping("/tasks")
    public ResponseEntity<Map<String, Object>> submit(@RequestBody Map<String, Object> input)
            throws Exception {
        return ResponseEntity.accepted().body(operations.submit(input));
    }

    @GetMapping("/tasks/{id}")
    public Map<String, Object> task(@PathVariable String id,
            @RequestParam(value = "logFrom", required = false) Long logFrom) {
        return operations.task(id, logFrom);
    }

    @PostMapping("/tasks/{id}/abort")
    public Map<String, Object> abort(
            @PathVariable String id, @RequestBody Map<String, Object> input) throws Exception {
        return operations.abortAcceptance(id, input);
    }

    @PostMapping("/tasks/{id}/reconcile")
    public Map<String, Object> reconcile(
            @PathVariable String id, @RequestBody Map<String, Object> input) throws Exception {
        return operations.reconcile(id, input);
    }

    @GetMapping("/tasks/{id}/logs")
    public List<String> logs(@PathVariable String id) {
        return operations.logs(id);
    }

    @PostMapping("/tasks/{id}/retry-verification")
    public ResponseEntity<Map<String, Object>> retryVerification(@PathVariable String id) {
        return ResponseEntity.accepted().body(operations.retryVerification(id));
    }

    @PostMapping(value = "/packages", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "kind", defaultValue = "package") String kind,
            @RequestParam(value = "repairPackageId", defaultValue = "") String repairPackageId)
            throws Exception {
        try (var input = file.getInputStream()) {
            return ResponseEntity.status(201)
                    .body(operations.addPackage(input, kind, file.getOriginalFilename(), new char[0], repairPackageId));
        }
    }

    @PostMapping("/packages/{id}/verify")
    public Map<String, Object> verify(@PathVariable String id) throws Exception {
        return operations.verifyPackage(id);
    }

    @PutMapping("/packages/{id}/manifest")
    public Map<String, Object> manifest(
            @PathVariable String id, @RequestBody Map<String, Object> manifest) throws Exception {
        return operations.attachManifest(id, manifest);
    }

    @PutMapping("/packages/{id}/upgrade-compatibility")
    public Map<String, Object> upgradeCompatibility(@PathVariable String id,
            @RequestBody Map<String, Object> declaration) throws Exception {
        return operations.declareUpgradeCompatibility(id, declaration);
    }

    @DeleteMapping("/packages/{id}")
    public ResponseEntity<Void> removePackage(@PathVariable String id) throws Exception {
        operations.removePackage(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/packages/{id}/download")
    public void downloadPackage(@PathVariable String id, HttpServletRequest request, HttpServletResponse response)
            throws Exception {
        operations.downloadPackage(id, (file, fileName) -> {
            long size = Files.size(file);
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                    .filename(fileName, StandardCharsets.UTF_8).build().toString());
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");
            String range = request.getHeader(HttpHeaders.RANGE);
            if (range == null || range.isBlank() || "HEAD".equals(request.getMethod())) {
                response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
                response.setContentLengthLong(size);
                if (!"HEAD".equals(request.getMethod())) Files.copy(file, response.getOutputStream());
            } else {
                // Preserve Spring MVC's partial downloads while writing within the read lease.
                var output = new ServletServerHttpResponse(response);
                try {
                    var regions = HttpRange.toResourceRegions(HttpRange.parseRanges(range), new FileSystemResource(file));
                    response.setStatus(HttpStatus.PARTIAL_CONTENT.value());
                    new ResourceRegionHttpMessageConverter().write(regions, MediaType.APPLICATION_OCTET_STREAM, output);
                } catch (IllegalArgumentException invalid) {
                    response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + size);
                    response.setStatus(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE.value());
                }
            }
            response.flushBuffer();
        });
    }

    @PostMapping(value = "/backups/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> importBackup(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "password", defaultValue = "") String suppliedPassword)
            throws Exception {
        char[] password = suppliedPassword.toCharArray();
        try (var input = file.getInputStream()) {
            return ResponseEntity.status(201)
                    .body(
                            operations.addPackage(
                                    input, "backup", file.getOriginalFilename(), password));
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    @PostMapping("/backups/{id}/export")
    public Map<String, Object> exportBackup(
            @PathVariable String id,
            @RequestBody Map<String, String> input,
            HttpServletRequest request)
            throws Exception {
        cleanupExports();
        if (!exportSlots.tryAcquire())
            throw new OperationsApiException(HttpStatus.TOO_MANY_REQUESTS, "已有多个备份正在导出，请完成下载后重试。");
        String supplied = input.getOrDefault("password", "");
        char[] password = supplied == null ? new char[0] : supplied.toCharArray();
        Path file = null;
        try {
            String owner = sessionOwner(request);
            file = operations.exportBackup(id, password);
            String ticket = UUID.randomUUID().toString();
            Instant expires = Instant.now().plusSeconds(600);
            long size = Files.size(file);
            String digest = ArchiveSupport.sha256(file);
            exports.put(ticket, new Download(file, owner, expires));
            return Map.of(
                    "downloadUrl",
                    "/api/ops/backups/exports/" + ticket,
                    "expiresAt",
                    expires.toString(),
                    "sizeBytes",
                    size,
                    "sha256",
                    digest);
        } catch (Exception failure) {
            try {
                if (file != null) ArchiveSupport.deleteTree(file.getParent());
            } finally {
                exportSlots.release();
            }
            throw failure;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    @GetMapping("/backups/exports/{ticket}")
    public ResponseEntity<Resource> downloadExport(
            @PathVariable String ticket, HttpServletRequest request) throws Exception {
        Download download = exports.get(ticket);
        if (download == null || download.expires().isBefore(Instant.now())) {
            cleanupExports();
            throw new OperationsApiException(HttpStatus.GONE, "下载链接已失效，请重新导出备份。");
        }
        if (!download.owner().equals(sessionOwner(request)))
            throw new OperationsApiException(HttpStatus.FORBIDDEN, "请使用发起导出的管理员会话下载。");
        if (!exports.remove(ticket, download))
            throw new OperationsApiException(HttpStatus.GONE, "该导出包已开始下载，请重新导出后再次下载。");
        Path file = download.file();
        try {
            long size = Files.size(file);
            InputStream stream =
                    new FilterInputStream(Files.newInputStream(file)) {
                        private boolean closed;

                        @Override
                        public synchronized void close() throws IOException {
                            if (closed) return;
                            closed = true;
                            try {
                                super.close();
                            } finally {
                                try {
                                    ArchiveSupport.deleteTree(file.getParent());
                                } finally {
                                    exportSlots.release();
                                }
                            }
                        }
                    };
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header(
                            HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment()
                                    .filename("dataease-backup.debackup", StandardCharsets.UTF_8)
                                    .build()
                                    .toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .contentLength(size)
                    .body(new InputStreamResource(stream));
        } catch (Exception failure) {
            try {
                ArchiveSupport.deleteTree(file.getParent());
            } finally {
                exportSlots.release();
            }
            throw failure;
        }
    }

    private String sessionOwner(HttpServletRequest request) {
        return authentication
                .session(request)
                .orElseThrow(() -> new OperationsApiException(HttpStatus.UNAUTHORIZED, "请先登录管理员账号"))
                .csrfToken();
    }

    @Scheduled(fixedDelay = 60_000)
    public void cleanupExports() throws IOException {
        for (var entry : exports.entrySet())
            if (entry.getValue().expires().isBefore(Instant.now())
                    && exports.remove(entry.getKey(), entry.getValue())) {
                try {
                    ArchiveSupport.deleteTree(entry.getValue().file().getParent());
                } finally {
                    exportSlots.release();
                }
            }
    }

    @PreDestroy
    public void closeExports() throws IOException {
        for (var entry : exports.entrySet())
            if (exports.remove(entry.getKey(), entry.getValue()))
                try {
                    ArchiveSupport.deleteTree(entry.getValue().file().getParent());
                } finally {
                    exportSlots.release();
                }
    }

    @PostMapping("/backups/{id}/verify")
    public Map<String, Object> verifyBackup(@PathVariable String id) throws Exception {
        return operations.verifyBackup(id);
    }

    @PostMapping("/tasks/{id}/release-protection")
    public void releaseProtection(@PathVariable String id, @RequestBody Map<String, Object> input,
            HttpServletRequest request) {
        authentication.requirePassword(adminPassword(input), request);
        operations.releaseProtection(id, input);
    }

    @PostMapping("/backups/cleanup")
    public Map<String, Object> cleanupBackups(@RequestBody Map<String, Object> input, HttpServletRequest request)
            throws Exception {
        authentication.requirePassword(adminPassword(input), request);
        return operations.cleanupBackups(input);
    }

    @GetMapping("/backups/{id}/download")
    public void downloadBackup(@PathVariable String id, HttpServletResponse response) throws Exception {
        operations.downloadBackup(id, file -> {
            response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                    .filename(file.getFileName().toString(), StandardCharsets.UTF_8).build().toString());
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setContentLengthLong(Files.size(file));
            Files.copy(file, response.getOutputStream());
        });
    }

    @PostMapping("/plans")
    public ResponseEntity<Map<String, Object>> createPlan(@RequestBody Map<String, Object> input) {
        return ResponseEntity.status(201).body(operations.savePlan(null, input));
    }

    @PutMapping("/plans/{id}")
    public Map<String, Object> updatePlan(
            @PathVariable String id, @RequestBody Map<String, Object> input) {
        return operations.savePlan(id, input);
    }

    @DeleteMapping("/plans/{id}")
    public ResponseEntity<Void> removePlan(@PathVariable String id) {
        operations.removePlan(id);
        return ResponseEntity.noContent().build();
    }
}
