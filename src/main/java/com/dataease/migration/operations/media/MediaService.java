package com.dataease.migration.operations.media;

import com.dataease.migration.operations.core.OperationsApiException;
import com.dataease.migration.operations.core.OperationsFiles;
import com.dataease.migration.operations.core.OperationsProperties;
import com.dataease.migration.operations.core.OperationsStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;

import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/** A reusable library of uploaded bytes and explicitly verified compatibility manifests. */
@Service
public final class MediaService {
    private static final String FILE_STATE = "packageFileState";
    private static final long MAX_UPLOAD = 20L * 1024 * 1024 * 1024;
    private static final int MAX_MANIFEST = 1024 * 1024;
    private static final String UUID_PATTERN =
            "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
    private static final Set<String> DATABASES =
            Set.of("MySQL", "PostgreSQL", "Oracle", "DM", "Kingbase", "SQL Server", "GreatSQL");
    private final Path root;
    private final Path backups;
    private final ObjectMapper json;
    private final OperationsStore store;

    public MediaService(OperationsProperties properties, ObjectMapper json, OperationsStore store) throws IOException {
        root = properties.dataDirectory().resolve("media");
        backups = properties.dataDirectory().resolve("backups");
        OperationsFiles.createPrivateDirectory(root);
        this.json = json;
        this.store = store;
    }

    public Map<String, Object> upload(InputStream source, String kind, String filename)
            throws Exception {
        var record = stageUpload(source, kind, filename);
        try {
            return inspectStaged(record, MediaProgress.NONE);
        } catch (Exception failure) {
            finishUpload(text(record.get("id")));
            throw failure;
        }
    }

    public void discardDownloadReservation(String id) throws IOException {
        if (!id.matches(UUID_PATTERN)) throw bad("下载入库标识无效");
        if (store.find("packages",id).isPresent() || store.find("plugins",id).isPresent()
                || store.find("backups", id).isPresent() || store.find("retiredBackups", id).isPresent()) return;
        ArchiveSupport.deleteTree(root.resolve(id));
    }

    @PostConstruct
    void resumeCleanup() {
        // OperationsProperties holds the exclusive process lock. A registered file always wins
        // over an upload receipt left between catalogue commit and acknowledgement.
        for (var repair : store.list("mediaRepairs")) finishRepair(repair);
        Set<String> reserved = new HashSet<>();
        for (var task : store.list("downloads")) reserved.add(text(task.get("reservedMediaId")));
        for (var receipt : store.list("stagedUploads")) {
            String id = text(receipt.get("id"));
            if (!reserved.contains(id)) finishUpload(id);
        }
        for (var retired : store.list("retiredMedia")) finishCleanup(text(retired.get("id")));
        for (var retired : store.list("retiredBackups")) finishBackupCleanup(text(retired.get("id")));
    }

    // Resolve only swaps that we prepared. A directory name alone never authorizes deletion.
    private void finishRepair(Map<String,Object> repair) {
        String id = text(repair.get("id")), source = text(repair.get("sourceId"));
        String collection = text(repair.get("collection"));
        if (!id.matches(UUID_PATTERN) || !source.matches(UUID_PATTERN) || source.equals(id)
                || !Set.of("backups","plugins","packages").contains(collection) || Files.isSymbolicLink(root)) return;
        Path destination = root.resolve(id), incoming = root.resolve(source), previous = root.resolve(".replaced-" + id);
        try {
            var record = store.get(collection, id);
            if (Files.isSymbolicLink(destination) || Files.isSymbolicLink(previous)
                    || Files.isSymbolicLink(incoming) || registered(source)) throw new IOException();
            if (source.equals(record.get("mediaRepairId"))) {
                getPath(record);
                ArchiveSupport.deleteTree(previous);
            } else {
                // Roll back an uncommitted swap before normal upload cleanup or download resume.
                if (Files.notExists(incoming, LinkOption.NOFOLLOW_LINKS)
                        && Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS)
                        && (!Boolean.TRUE.equals(repair.get("hadOriginal"))
                            || Files.isDirectory(previous, LinkOption.NOFOLLOW_LINKS)))
                    Files.move(destination, incoming, StandardCopyOption.ATOMIC_MOVE);
                if (Files.exists(previous, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.notExists(destination, LinkOption.NOFOLLOW_LINKS)) throw new IOException();
                    Files.move(previous, destination, StandardCopyOption.ATOMIC_MOVE);
                }
            }
            store.remove("mediaRepairs", id);
        } catch (IOException | RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(MediaService.class).warn("软件包修复 {} 未清理，请检查数据卷权限后重启。", id);
        }
    }

    private boolean registered(String id) {
        return store.find("packages", id).isPresent() || store.find("plugins", id).isPresent()
                || store.find("backups", id).isPresent() || store.find("retiredMedia", id).isPresent()
                || store.find("retiredBackups", id).isPresent();
    }

    public void finishUpload(String id) {
        if (!id.matches(UUID_PATTERN) || Files.isSymbolicLink(root)) return;
        try {
            if (store.find("stagedUploads", id).isEmpty()) return;
            if (!registered(id)) {
                Path directory = root.resolve(id);
                if (Files.isSymbolicLink(directory)) throw new IOException();
                ArchiveSupport.deleteTree(directory);
                if (!Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException();
            }
            store.remove("stagedUploads", id);
        } catch (IOException | RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(MediaService.class).warn("上传临时文件 {} 未清理，重启后重试。", id);
        }
    }

    // Missing files may be removed from the catalogue. Never accept an arbitrary path or symlink.
    public Path backupForCleanup(Map<String, Object> record) throws IOException {
        String id = text(record.get("id"));
        boolean imported = id.matches(UUID_PATTERN);
        if (!"backup".equals(record.get("kind")) || imported != record.containsKey("importedAt"))
            throw bad("备份标识无效。");
        Path path = checkedPath(record, "备份的存放位置与登记不符，请核对备份库。");
        Path directory = imported ? root : backups;
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory) || !Files.isWritable(directory)
                || (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)))
            throw OperationsApiException.conflict("无法安全删除备份，请检查备份库目录和写入权限。");
        if (imported) {
            if (store.find("packages", id).isPresent() || store.find("plugins", id).isPresent()
                    || store.find("retiredMedia", id).isPresent())
                throw OperationsApiException.conflict("此备份与软件包记录冲突，不能删除。");
            if (!Files.notExists(path.getParent(), LinkOption.NOFOLLOW_LINKS)) {
                try (var children = Files.list(path.getParent())) {
                    if (!Files.isWritable(path.getParent()) || children.anyMatch(file -> !file.equals(path)))
                        throw OperationsApiException.conflict("导入备份目录有其他文件或不可写，不能删除。");
                }
            }
        }
        return path;
    }

    private static String cleanupState(Path file) throws Exception {
        if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return backupFileState(file);
        Path parent = file.getParent();
        if (Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) parent = parent.getParent();
        var dir = Files.readAttributes(parent, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!dir.isDirectory() || dir.fileKey() == null) throw new IOException("Unknown backup volume");
        return "absent-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(dir.fileKey().toString().getBytes(StandardCharsets.UTF_8)));
    }

    public String backupCleanupState(Map<String,Object> record) throws Exception {
        return cleanupState(backupForCleanup(record));
    }

    // Rename changes ctime. Match the inode and content metadata across that
    // boundary, then unlink only the private name, never the original path.
    private static String moveIdentity(Path path) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.fileKey() == null) throw new IOException("Unknown backup file");
        return attrs.fileKey() + "/" + attrs.size() + "/" + attrs.lastModifiedTime();
    }

    private boolean removeConfirmedBackup(String id, Path original, Map<String,Object> record) throws Exception {
        String ticket = text(record.get("cleanupTicket"));
        if (ticket.isEmpty()) {
            if (Files.notExists(original, LinkOption.NOFOLLOW_LINKS)) return true;
            String identity = moveIdentity(original);
            if (!cleanupState(original).equals(record.get("cleanupFileState"))) return false;
            ticket = UUID.randomUUID().toString();
            record.put("cleanupTicket", ticket);
            record.put("cleanupIdentity", identity);
            store.put("retiredBackups", id, record);
        }
        if (!ticket.matches(UUID_PATTERN)) return false;
        Path staging = record.containsKey("importedAt") ? root : backups;
        Path pending = staging.resolve(".retiring-" + ticket);
        if (Files.notExists(pending, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.notExists(original, LinkOption.NOFOLLOW_LINKS)) return true;
            if (!cleanupState(original).equals(record.get("cleanupFileState"))) return false;
            Files.move(original, pending, StandardCopyOption.ATOMIC_MOVE);
        }
        if (!moveIdentity(pending).equals(record.get("cleanupIdentity"))) return false;
        Files.delete(pending);
        return Files.notExists(original, LinkOption.NOFOLLOW_LINKS);
    }

    public boolean finishBackupCleanup(String id) {
        var retired = store.find("retiredBackups", id);
        if (retired.isEmpty()) return true;
        try {
            if (store.find("backups", id).isPresent()) throw new IOException("Backup still registered");
            Path path = backupForCleanup(retired.get());
            if (!removeConfirmedBackup(id, path, retired.get())) {
                org.slf4j.LoggerFactory.getLogger(MediaService.class).warn("备份 {} 文件身份发生变化，已保留，请人工核对备份库。", id);
                return false;
            }
            if (retired.get().containsKey("importedAt")) Files.deleteIfExists(path.getParent());
            store.remove("retiredBackups", id);
            return true;
        } catch (Exception failure) {
            org.slf4j.LoggerFactory.getLogger(MediaService.class).warn("备份 {} 文件未清理完毕，服务重启后重试", id);
            return false;
        }
    }

    public boolean finishCleanup(String id) {
        if (store.find("retiredMedia",id).isEmpty()) return true;
        try {
            if (!id.matches(UUID_PATTERN) || Files.isSymbolicLink(root)
                    || store.find("packages", id).isPresent() || store.find("plugins", id).isPresent())
                throw new IOException("Invalid retired package");
            ArchiveSupport.deleteTree(root.resolve(id));
            store.remove("retiredMedia",id);
            return true;
        } catch (IOException | RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(MediaService.class).warn("软件包 {} 文件未清理完毕，服务重启后重试", id);
            return false;
        }
    }

    public void checkRemovalPath(Map<String,Object> record) throws IOException {
        String id = text(record.get("id"));
        if (!id.matches(UUID_PATTERN) || Files.isSymbolicLink(root) || store.find("backups", id).isPresent()
                || store.find("retiredBackups", id).isPresent())
            throw bad("软件包存放位置异常，无法安全移除。");
        Path path = checkedPath(record, "软件包存放位置异常，无法安全移除。");
        if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw bad("软件包文件类型异常，无法安全移除。");
    }

    // A cheap presence check for the catalogue. Full hashes are verified on admission and recheck.
    public Map<String,Object> catalogueEntry(Map<String,Object> record) {
        if ("已校验".equals(record.get("status"))) {
            try {
                Path file = getPath(record);
                if (record.get("sizeBytes") instanceof Number n && Files.size(file) != n.longValue()
                        || !Files.isDirectory(file.resolveSibling("content"), LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(file.resolveSibling("extracted.sha256"), LinkOption.NOFOLLOW_LINKS))
                    throw bad("软件包不完整。");
            } catch (IOException | OperationsApiException failure) {
                var missing = new LinkedHashMap<>(record);
                missing.put("status", "待校验");
                missing.put("validationMessage", "文件缺失或不完整，请重新上传相同的软件包。");
                return missing;
            }
        }
        return packageDisplay(record);
    }

    // Only cache successful digest checks in this process, bound to the inode and change time.
    private final Map<String, String> retainedDigests = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> entry) { return size() > 1024; }
    });

    public String backupFileState(Map<String, Object> record) throws Exception {
        return backupFileState(getPath(record));
    }

    public static String backupFileState(Path file) throws Exception {
        MessageDigest state = MessageDigest.getInstance("SHA-256");
        boolean unix = file.getFileSystem().supportedFileAttributeViews().contains("unix");
        addFileState(state, file.getParent(), file, unix);
        return HexFormat.of().formatHex(state.digest());
    }

    // Bind the selection to the same observation used for the displayed status.
    public String checkListedBackup(Map<String,Object> record, Map<String,Object> view) {
        String state = "";
        try {
            Path file = checkedPath(record, "请核对备份存放位置。");
            state = cleanupState(file);
            if (!"已校验".equals(record.get("status"))) return state;
            if (state.startsWith("absent-") || !Files.isReadable(file)) throw new IOException("Backup unavailable");
            if (record.get("sizeBytes") instanceof Number size && Files.size(file) != size.longValue()) {
                view.put("status", "已损坏");
                view.put("fileIssue", "备份大小与登记不符。请恢复原文件，再重新校验。");
            } else if (text(record.get("verifiedFileState")).isBlank()) {
                view.put("status", "待复核");
                view.put("fileIssue", "旧备份尚未记录文件状态。请在此重新校验一次。");
            } else if (!state.equals(record.get("verifiedFileState"))) {
                view.put("status", "待复核");
                view.put("fileIssue", "备份文件已变化。请重新校验，确认内容完整。");
            }
        } catch (Exception unavailable) {
            view.put("status", "不可访问");
            view.put("fileIssue", "读不到备份文件。请检查备份卷挂载和读取权限，再重新校验。");
        }
        return state;
    }

    public String checkRetainedBackup(Map<String, Object> record) throws Exception {
        String state = backupFileState(record);
        Path file = getPath(record);
        String digest = text(record.get("sha256"));
        boolean cacheable = file.getFileSystem().supportedFileAttributeViews().contains("unix");
        boolean cached = cacheable && digest.equals(retainedDigests.get(state));
        if (!(record.get("sizeBytes") instanceof Number size) || size.longValue() != Files.size(file)
                || (!cached && !digest.equals(ArchiveSupport.sha256(file))) || !state.equals(backupFileState(record)))
            throw bad("备份文件已变化，请重新校验。");
        if (cacheable) retainedDigests.put(state, digest);
        return state;
    }

    public boolean reusable(Map<String,Object> record) throws Exception {
        try {
            if ("package".equals(record.get("kind"))) {
                verifiedPackage(record);
                return true;
            }
            if ("plugin".equals(record.get("kind"))) {
                if (!"已校验".equals(catalogueEntry(record).get("status"))) return false;
                var checked = verifyContents(record);
                return "已校验".equals(checked.get("status"))
                        && Objects.equals(checked.get("manifest"), record.get("manifest"))
                        && Objects.equals(checked.get("installSupported"), record.get("installSupported"));
            }
            return "已校验".equals(record.get("status"))
                    && ArchiveSupport.sha256(getPath(record)).equals(record.get("sha256"));
        } catch (OperationsApiException | IOException invalid) {
            return false;
        }
    }

    // Both trees live on the same filesystem. Keep the original ID for task and deployment references.
    public Map<String,Object> repair(String collection, Map<String,Object> old, Map<String,Object> staged)
            throws Exception {
        String id = text(old.get("id"));
        boolean backup = "backups".equals(collection);
        if (backup) {
            if (!old.containsKey("importedAt") || !Objects.equals(old.get("importSha256"), staged.get("importSha256")))
                throw bad("原备份无法读取，请核对备份库。");
            backupForCleanup(old);
        } else checkRemovalPath(old);
        if (!"已校验".equals(staged.get("status")) && (backup
                || !"待补充清单".equals(staged.get("status")) || !staged.get("status").equals(old.get("status"))))
            throw bad("新文件未通过校验，未替换原记录。请核对介质和清单。");
        Path incoming = getPath(staged).getParent(), destination = root.resolve(id);
        Path previous = root.resolve(".replaced-" + id);
        var result = new LinkedHashMap<>(staged);
        result.put("id", id);
        result.put("artifactPath", destination.resolve("artifact").toString());
        if (old.containsKey("createdAt")) result.put("createdAt", old.get("createdAt"));
        if (backup) {
            result.put("verificationRevision", UUID.randomUUID().toString());
            result.put("importedAt", old.get("importedAt"));
        } else {
            result.put("revision", old.get("revision") instanceof Number r ? r.longValue() + 1 : 1L);
            if (staged.get("contentRoot") instanceof String content) {
                Path path = Path.of(content).normalize();
                if (!path.startsWith(incoming.resolve("content"))) throw bad("解包路径异常。");
                result.put("contentRoot", destination.resolve(incoming.relativize(path)).toString());
            }
        }
        if (!Files.notExists(previous, LinkOption.NOFOLLOW_LINKS) || store.find("mediaRepairs",id).isPresent())
            throw bad("上次修复未清理完毕，请重启运维中心后重试。");
        boolean saved = Files.exists(destination, LinkOption.NOFOLLOW_LINKS);
        String source = text(staged.get("id"));
        result.put("mediaRepairId",source);
        var receipt = store.put("mediaRepairs", id, Map.of("sourceId",source,"collection",collection,"hadOriginal",saved));
        try {
            if (saved) Files.move(destination, previous, StandardCopyOption.ATOMIC_MOVE);
            Files.move(incoming, destination, StandardCopyOption.ATOMIC_MOVE);
            if (backup) result.put("verifiedFileState", backupFileState(result));
            return store.put(collection, id, result);
        } finally {
            finishRepair(receipt);
        }
    }

    public long storageBytes(Map<String,Object> record) throws IOException {
        // Count leftover extracted files even when the archive itself has disappeared.
        checkRemovalPath(record);
        return directoryBytes(root.resolve(text(record.get("id"))));
    }

    public record TemporaryUsage(long transfers, long unclaimed) {}

    public TemporaryUsage temporaryUsage(List<Map<String,Object>> downloads, Set<String> published) throws IOException {
        long transfers = directoryBytes(root.resolveSibling("downloads")), unclaimed = 0;
        Set<String> inProgress = new HashSet<>();
        for (var record : downloads) inProgress.add(text(record.get("reservedMediaId")));
        for (var record : store.list("stagedUploads")) inProgress.add(text(record.get("id")));
        for (var backup : store.list("backups")) published.add(text(backup.get("id")));
        // Older releases did not track unfinished uploads. Account for unknown data without deleting it.
        try (var entries = Files.list(root)) {
            for (Path entry : entries.toList()) {
                String id = entry.getFileName().toString();
                if (published.contains(id)) continue;
                if (inProgress.contains(id)) transfers += directoryBytes(entry);
                else unclaimed += directoryBytes(entry);
            }
        }
        return new TemporaryUsage(transfers, unclaimed);
    }

    private static long directoryBytes(Path directory) throws IOException {
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return 0;
        class Usage extends SimpleFileVisitor<Path> {
            long total;
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile()) total += attrs.size();
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                // Checkpoints may be replaced while a download is in progress.
                if (error instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                throw error;
            }
        }
        var usage = new Usage();
        Files.walkFileTree(directory, usage);
        return usage.total;
    }

    /** A reserved file has no published record. Only the transfer that holds its ID may write it. */
    public Path downloadTarget(String id) throws IOException {
        if (!id.matches(UUID_PATTERN) || store.find("packages",id).isPresent() || store.find("plugins",id).isPresent()
                || store.find("backups", id).isPresent() || store.find("retiredBackups", id).isPresent()
                || store.find("retiredMedia",id).isPresent())
            throw bad("该下载的入库标识已被使用，请重新下载。");
        Path directory = root.resolve(id);
        OperationsFiles.createPrivateDirectory(directory);
        Path file = directory.resolve("artifact");
        if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(file))
            throw bad("下载文件类型异常，请重新下载。");
        return file;
    }

    public Map<String,Object> stagedDownload(String id, String kind, String name, String digest) throws Exception {
        Path file = downloadTarget(id);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) <= 0 || Files.size(file) > MAX_UPLOAD)
            throw bad("下载文件不完整或超过上传上限。");
        // A failed attempt may leave an unpublished extraction. Never trust it on retry.
        try (var children=Files.list(file.getParent())) {
            for (var child : children.toList()) if (!child.equals(file)) ArchiveSupport.deleteTree(child);
        }
        return staged(id, kind, name, file, digest);
    }

    public Map<String, Object> stageUpload(InputStream source, String kind, String filename)
            throws Exception {
        if (!Set.of("package", "plugin", "backup", "install", "upgrade").contains(kind))
            throw bad("不支持的介质类型");
        String id = UUID.randomUUID().toString();
        Path directory = root.resolve(id), file = directory.resolve("artifact");
        if (!Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) throw bad("上传目录冲突，请重试。");
        store.put("stagedUploads", id, Map.of("kind", kind));
        try {
            OperationsFiles.createPrivateDirectory(directory);
            MessageDigest checksum = MessageDigest.getInstance("SHA-256");
            try (InputStream input = source;
                    OutputStream output =
                            Files.newOutputStream(file, StandardOpenOption.CREATE_NEW)) {
                OperationsFiles.restrictFile(file);
                byte[] buffer = new byte[65536];
                int count;
                long size = 0;
                while ((count = input.read(buffer)) != -1) {
                    size += count;
                    if (size > MAX_UPLOAD) throw bad("上传介质超过 20GB 上限");
                    output.write(buffer, 0, count);
                    checksum.update(buffer, 0, count);
                }
                if (size == 0) throw bad("文件为空，请选择已下载完成的文件。");
            }
            return staged(id,kind,filename,file,HexFormat.of().formatHex(checksum.digest()));
        } catch (Exception exception) {
            finishUpload(id);
            throw exception;
        }
    }

    private Map<String,Object> staged(String id, String kind, String name, Path file, String digest) throws IOException {
        Map<String,Object> record=new LinkedHashMap<>();
        record.put("id",id);
        record.put("kind",kind.equals("install") || kind.equals("upgrade") ? "package" : kind);
        record.put("fileName",filename(name));
        record.put("artifactPath",file.toString());
        record.put("sizeBytes",Files.size(file));
        record.put("size",size(Files.size(file)));
        record.put("sha256",digest);
        record.put("uploadedAt",Instant.now().toString());
        record.put("status","待校验");
        return record;
    }

    public Map<String,Object> inspectStaged(Map<String,Object> record, MediaProgress progress) throws Exception {
        if ("backup".equals(record.get("kind"))) return record;
        return inspect(record, getPath(record), text(record.get("sha256")), progress);
    }

    public synchronized Map<String, Object> verify(Map<String, Object> record) throws Exception {
        try {
            return verifyContents(record);
        } catch (Exception failure) {
            store.invalidatePackage(record, "软件包校验失败。请检查文件或重新上传相同的软件包。");
            throw failure;
        }
    }

    private Map<String, Object> verifyContents(Map<String, Object> record) throws Exception {
        Path file = getPath(record);
        String before = record.containsKey(FILE_STATE) ? packageFileState(file) : null;
        String digest = ArchiveSupport.sha256(file);
        if (!(record.get("sha256") instanceof String expected) || !digest.equals(expected))
            throw bad("介质 SHA-256 与入库记录不一致，已阻止使用");
        Map<String, Object> verified = inspect(record, file, digest);
        if ("package".equals(record.get("kind")) && ("已校验".equals(record.get("status")) || before != null)
                && record.get("files") instanceof Map<?, ?> files
                && !files.isEmpty() && !files.equals(verified.get("files")))
            throw bad("解包文件与原校验清单不一致，请重新上传相同的离线包。");
        if (before != null) {
            if (!before.equals(verified.get(FILE_STATE)))
                throw bad("介质在校验期间发生变化，请核对后重新校验。");
            for (String key : List.of("contentRoot", "manifestSource", "adapter", "version", "arch",
                    "edition", "minimumUpgradeSource")) {
                if (!Objects.equals(record.get(key), verified.get(key)))
                    throw bad("介质身份与入库记录不一致，请重新上传离线包。");
            }
            if (!"builtin".equals(record.get("manifestSource"))
                    && !Objects.equals(record.get("manifest"), verified.get("manifest")))
                throw bad("介质清单与入库记录不一致，请重新上传离线包。");
        }
        return verified;
    }

    private Map<String, Object> inspect(Map<String, Object> record, Path file, String digest) throws Exception {
        return inspect(record, file, digest, MediaProgress.NONE);
    }

    private Map<String, Object> inspect(Map<String, Object> record, Path file, String digest, MediaProgress progress) throws Exception {
        Map<String, Object> result = inspectContents(record, file, digest, progress);
        if ("package".equals(result.get("kind")) && "已校验".equals(result.get("status")))
            result.put(FILE_STATE, packageFileState(file));
        return result;
    }

    public boolean needsPackageVerification(Map<String, Object> record) {
        return "package".equals(record.get("kind")) && "已校验".equals(record.get("status"))
                && !record.containsKey(FILE_STATE);
    }

    public Map<String, Object> declareUpgradeCompatibility(Map<String, Object> record, Object requested) throws Exception {
        var result = new LinkedHashMap<>(verifiedPackage(record));
        if (!DataEaseOfflinePackage.ADAPTER.equals(result.get("adapter")))
            throw bad("此介质需要由提供方通过完整执行清单声明升级兼容性。");
        if (DataEaseOfflinePackage.archiveOnly(result)) throw bad("此版本仅支持入库，不能手动声明自动升级能力。");
        if (Boolean.TRUE.equals(result.get("builtinUpgradeCompatibility")))
            throw bad("平台已识别此离线包的升级来源版本。");
        String minimum = version(requested);
        String target = version(result.get("version"));
        if (!minimum.substring(0, 3).equals(target.substring(0, 3)))
            throw bad("最低可升级来源版本须与离线包主版本相同。");
        if (compareVersions(minimum, target) >= 0)
            throw bad("最低可升级来源版本须低于离线包版本。");
        result.put("minimumUpgradeSource", minimum);
        result.put("purposes", List.of("install", "upgrade", "restore"));
        result.put("upgradeCompatibility", Map.of("sha256", result.get("sha256"), "minimumUpgradeSource", minimum));
        if (result.get("manifest") instanceof Map<?, ?> existing) {
            var manifest = new LinkedHashMap<String, Object>();
            existing.forEach((key, value) -> manifest.put(String.valueOf(key), value));
            manifest.put("minimumUpgradeSource", minimum);
            manifest.put("purposes", result.get("purposes"));
            result.put("manifest", manifest);
        }
        result.put("revision", record.get("revision") instanceof Number revision ? revision.longValue() + 1 : 1L);
        return packageDisplay(result);
    }

    static int compareVersions(String first, String second) {
        String[] a = first.substring(1).split("\\.");
        String[] b = second.substring(1).split("\\.");
        for (int i = 0; i < 3; i++) {
            int comparison = Integer.compare(Integer.parseInt(a[i]), Integer.parseInt(b[i]));
            if (comparison != 0) return comparison;
        }
        return 0;
    }

    /** Execution consumes the sealed upload metadata; it never scans image or archive bytes. */
    public Map<String, Object> verifiedPackage(Map<String, Object> record) throws Exception {
        if (!"package".equals(record.get("kind")) || !"已校验".equals(record.get("status")))
            throw bad(text(record.getOrDefault("validationMessage", "离线包尚未通过校验。")));
        if (needsPackageVerification(record))
            throw bad("该离线包需要在软件包库完成一次校验后才能使用。");
        checkPackageFileState(record);
        return packageDisplay(record);
    }

    // Read-only availability probe. Do not invalidate catalogue entries while
    // rendering task details, and never re-read multi-GB archives here.
    public boolean rollbackPackageAvailable(Map<String, Object> record) {
        if (!"package".equals(record.get("kind")) || !"已校验".equals(record.get("status"))
                || needsPackageVerification(record)) return false;
        try {
            return Objects.equals(record.get(FILE_STATE), packageFileState(getPath(record)));
        } catch (Exception unavailable) {
            return false;
        }
    }

    private void checkPackageFileState(Map<String, Object> record) throws Exception {
        try {
            if (!Objects.equals(record.get(FILE_STATE), packageFileState(getPath(record))))
                throw bad("离线包或解包文件的状态已变化，请先在软件包库重新校验。");
        } catch (OperationsApiException failure) {
            store.invalidatePackage(record, failure.getMessage());
            throw failure;
        }
    }

    private static String packageFileState(Path artifact) throws Exception {
        Path directory = artifact.getParent();
        Path content = directory.resolve("content");
        MessageDigest state = MessageDigest.getInstance("SHA-256");
        boolean unix = artifact.getFileSystem().supportedFileAttributeViews().contains("unix");
        try {
            addFileState(state, directory, artifact, unix);
            addFileState(state, directory, directory.resolve("extracted.sha256"), unix);
            Path supplied = directory.resolve("operator-manifest.json");
            if (Files.exists(supplied, LinkOption.NOFOLLOW_LINKS))
                addFileState(state, directory, supplied, unix);
            try (var paths = Files.walk(content)) {
                for (Path path : paths.sorted().toList()) addFileState(state, directory, path, unix);
            }
        } catch (IOException | UncheckedIOException missing) {
            throw bad("离线包或解包文件无法读取，请重新上传相同的离线包。");
        }
        return HexFormat.of().formatHex(state.digest());
    }

    private static void addFileState(MessageDigest state, Path directory, Path path, boolean unix)
            throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isDirectory() && !attrs.isRegularFile())
            throw bad("介质包含不受支持的文件类型，请重新上传。");
        Object changedAt = unix ? Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS) : attrs.creationTime();
        for (Object value : List.of(directory.relativize(path), attrs.isDirectory(), attrs.size(),
                attrs.lastModifiedTime(), String.valueOf(attrs.fileKey()), changedAt)) {
            state.update(value.toString().getBytes(StandardCharsets.UTF_8));
            state.update((byte) 0);
        }
    }

    private Map<String, Object> inspectContents(Map<String, Object> record, Path file, String digest, MediaProgress progress) throws Exception {
        Map<String, Object> result = cleanRecord(record);
        result.put("sha256", digest);
        if ("backup".equals(record.get("kind"))
                || String.valueOf(record.get("id")).startsWith("BK-")) {
            result.put("status", "待校验");
            return result;
        }
        if (!Set.of("package", "plugin").contains(String.valueOf(record.get("kind"))))
            throw bad("介质类型无效");
        if ("plugin".equals(record.get("kind"))) progress.update("校验插件和版本信息",0,0,"");
        var scan = new PackageScan(file.getParent().resolve("content"), progress);
        Path content = extract(file, digest, "plugin".equals(record.get("kind")), scan);
        Path supplied = file.getParent().resolve("operator-manifest.json");
        Path embeddedPlugin = Files.isRegularFile(content.resolve("META-INF/dataease-plugin.json"))
                ? content.resolve("META-INF/dataease-plugin.json") : content.resolve("plugin.json");
        if ("plugin".equals(record.get("kind"))) {
            if (DataEaseOfflinePackage.locate(content).isPresent()
                    || Files.isRegularFile(content.resolve("operations-manifest.json")))
                throw bad("识别到安装或升级包。请在「安装 / 升级包」中上传离线包，或重新选择插件包。");
            if (Files.exists(supplied))
                return plugin(record, content, readManifest(supplied), "operator");
            if (!Files.isRegularFile(embeddedPlugin)) {
                Map<String, Object> nativeInfo = nativePlugin(content);
                if (!nativeInfo.isEmpty())
                    return plugin(record, content, nativeInfo, "jar-descriptor");
                return unavailable(result, "待补充清单", "未找到插件描述。请确认选对了插件包，或向提供方索取兼容清单。");
            }
            return plugin(record, content, readManifest(embeddedPlugin), "embedded");
        }
        if (Files.exists(supplied)) {
            Map<String, Object> manifest = readManifest(supplied);
            return validatePackage(
                    record, locateRoot(content, manifest.get("packageRoot")), manifest, "operator");
        }
        List<Path> manifests;
        try (var paths = Files.walk(content)) {
            manifests =
                    paths.filter(
                                    path ->
                                            Files.isRegularFile(path)
                                                    && path.getFileName()
                                                            .toString()
                                                            .equals("operations-manifest.json"))
                            .limit(2)
                            .toList();
        }
        if (manifests.isEmpty()) {
            Optional<Path> vendor = DataEaseOfflinePackage.locate(content);
            if (vendor.isPresent()) {
                try {
                    return builtinPackage(record, vendor.get(), Map.of(), scan);
                } catch (IllegalArgumentException invalid) {
                    return unavailable(result, "待补充清单", invalid.getMessage());
                }
            }
            if (Files.isRegularFile(embeddedPlugin) || !nativePlugin(content).isEmpty())
                throw bad("识别到 DataEase 插件包。请在「插件包」中上传原始 JAR 或 ZIP，或重新选择离线包。");
            return unavailable(
                    result,
                    "待补充清单",
                    "无法识别安装包。请选择原厂离线包，或向提供方索取执行清单。");
        }
        if (manifests.size() != 1)
            return unavailable(result, "校验失败", "离线包存在多个 operations-manifest.json，无法确定唯一执行入口。");
        Map<String, Object> manifest = readManifest(manifests.get(0));
        try {
            return validatePackage(record, manifests.get(0).getParent(), manifest, "embedded");
        } catch (OperationsApiException exception) {
            return unavailable(result, "校验失败", exception.getMessage());
        }
    }

    /** An administrator can attach an explicit adapter manifest to an original vendor archive. */
    public synchronized Map<String, Object> attachManifest(
            Map<String, Object> record, Map<String, Object> manifest) throws Exception {
        if (!Set.of("package", "plugin").contains(String.valueOf(record.get("kind"))))
            throw bad("备份清单必须从实际备份归档解析，不能手工替换");
        if (manifest == null || json.writeValueAsBytes(manifest).length > MAX_MANIFEST)
            throw bad("介质清单为空或超过 1MB 上限");
        if (record.containsKey(FILE_STATE)) checkPackageFileState(record);
        Path file = getPath(record);
        String digest = ArchiveSupport.sha256(file);
        if (!digest.equals(record.get("sha256"))) throw bad("介质内容已改变，不能补充执行清单");
        Path content = extract(file, digest, "plugin".equals(record.get("kind")));
        Map<String, Object> candidate = new LinkedHashMap<>(record);
        candidate.remove("upgradeCompatibility");
        Map<String, Object> result;
        if ("plugin".equals(record.get("kind")))
            result = plugin(record, content, manifest, "operator");
        else
            result =
                    validatePackage(
                            candidate,
                            locateRoot(content, manifest.get("packageRoot")),
                            manifest,
                            "operator");
        @SuppressWarnings("unchecked")
        Map<String, Object> normalized = (Map<String, Object>) result.get("manifest");
        if (normalized == null || !"已校验".equals(result.get("status")))
            throw bad(String.valueOf(result.getOrDefault("validationMessage", "介质清单无效")));
        OperationsFiles.writePrivate(
                file.getParent().resolve("operator-manifest.json"),
                json.writeValueAsBytes(normalized));
        if ("package".equals(result.get("kind"))) result.put(FILE_STATE, packageFileState(file));
        result.put(
                "revision",
                record.get("revision") instanceof Number number ? number.longValue() + 1 : 1L);
        return result;
    }

    private Map<String, Object> validatePackage(
            Map<String, Object> record, Path packageRoot, Map<String, Object> raw, String source)
            throws Exception {
        if (DataEaseOfflinePackage.ADAPTER.equals(raw.get("adapter")))
            return builtinPackage(record, packageRoot, raw);
        var missing = List.of("version", "arch", "dbTypes", "purposes", "offlineComplete",
                        "operationsProtocol", "files", "entrypoint").stream()
                .filter(key -> raw.get(key) == null || raw.get(key) instanceof String value && value.isBlank())
                .toList();
        if (!missing.isEmpty())
            throw bad("离线包清单缺少 " + String.join("、", missing) + "。请向软件包提供方索取完整清单。");
        String version = version(raw.get("version")), arch = text(raw.get("arch"));
        if (!Set.of("x86_64", "ARM64").contains(arch)) throw bad("请将清单中的 arch 设为 x86_64 或 ARM64。");
        List<String> dbTypes = strings(raw.get("dbTypes"), "数据库支持");
        if (dbTypes.stream().anyMatch(type -> !DATABASES.contains(type))
                || version.startsWith("v2.") && !dbTypes.equals(List.of("MySQL")))
            throw bad(version.startsWith("v2.") ? "V2 的 dbTypes 只能包含 MySQL。" : "dbTypes 中包含不支持的数据库类型。");
        List<String> purposes = strings(raw.get("purposes"), "允许用途");
        if (purposes.stream()
                .anyMatch(purpose -> !Set.of("install", "upgrade", "restore").contains(purpose)))
            throw bad("允许用途只能为 install、upgrade、restore");
        if (!Boolean.TRUE.equals(raw.get("offlineComplete"))) throw bad("清单未确认离线包完整，请联系软件包提供方核对 offlineComplete。");
        if (!(raw.get("operationsProtocol") instanceof Number protocol)
                || protocol.doubleValue() != 1.0)
            throw bad("该包不支持自动执行，请向提供方索取支持 operationsProtocol=1 的离线包。");
        if (raw.containsKey("deployment") && !"single-compose".equals(raw.get("deployment")))
            throw bad("仅支持单机 Docker Compose 部署。");
        if (!(raw.get("files") instanceof Map<?, ?> files)
                || files.isEmpty()
                || files.size() > 200_000) throw bad("清单必须提供全部介质文件的 SHA-256");
        Map<String, String> hashes = new TreeMap<>();
        for (var entry : files.entrySet()) {
            String relative = relative(String.valueOf(entry.getKey()));
            String hash = text(entry.getValue());
            if (!hash.matches("[a-fA-F0-9]{64}")) throw bad("文件 SHA-256 格式无效");
            if (hashes.put(relative, hash.toLowerCase(Locale.ROOT)) != null)
                throw bad("清单存在重复文件路径");
            Path item = safeChild(packageRoot, relative);
            if (!Files.isRegularFile(item, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(item)
                    || !ArchiveSupport.sha256(item).equalsIgnoreCase(hash))
                throw bad("介质文件缺失或 SHA-256 不匹配");
        }
        try (var paths = Files.walk(packageRoot)) {
            for (Path item : paths.toList()) {
                if (Files.isSymbolicLink(item)
                        || !(Files.isDirectory(item, LinkOption.NOFOLLOW_LINKS)
                                || Files.isRegularFile(item, LinkOption.NOFOLLOW_LINKS)))
                    throw bad("介质内容含链接或不支持的文件类型");
                if (Files.isDirectory(item, LinkOption.NOFOLLOW_LINKS)) continue;
                String relative = packageRoot.relativize(item).toString().replace('\\', '/');
                if (!relative.equals("operations-manifest.json") && !hashes.containsKey(relative))
                    throw bad("清单未覆盖离线包中的全部文件，不能执行未校验的脚本或依赖");
            }
        }
        String entrypoint = relative(text(raw.get("entrypoint")));
        if (!hashes.containsKey(entrypoint)
                || !Files.isRegularFile(safeChild(packageRoot, entrypoint)))
            throw bad("平台执行入口不在文件摘要清单中");
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("version", version);
        manifest.put("arch", arch);
        manifest.put("dbTypes", dbTypes);
        manifest.put("purposes", purposes);
        manifest.put("offlineComplete", true);
        manifest.put("operationsProtocol", 1);
        manifest.put("deployment", "single-compose");
        manifest.put("entrypoint", entrypoint);
        manifest.put("files", hashes);
        Path content = getPath(record).getParent().resolve("content");
        manifest.put("packageRoot", content.relativize(packageRoot).toString().replace('\\', '/'));
        if (raw.containsKey("name")) manifest.put("name", boundedName(raw.get("name")));
        String minimum = null;
        for (String key :
                List.of(
                        "minimumUpgradeSource",
                        "minUpgradeVersion",
                        "minimumSourceVersion",
                        "minSourceVersion",
                        "minimumUpgradeVersion"))
            if (raw.containsKey(key)) {
                String candidate = version(raw.get(key));
                if (!candidate.substring(0, 3).equals(version.substring(0, 3)))
                    throw bad("普通升级最低来源版本必须与目标主版本一致");
                if (minimum != null && !minimum.equals(candidate)) throw bad("清单中的最低升级来源版本声明不一致");
                minimum = candidate;
            }
        if (purposes.contains("upgrade") && minimum == null)
            throw bad("升级介质必须声明 minimumUpgradeSource 最低来源版本");
        if (minimum != null) {
            manifest.put("minimumUpgradeSource", minimum);
            manifest.put("minSourceVersion", minimum);
        }
        Map<String, Object> result = cleanRecord(record);
        result.putAll(manifest); // Only the explicit non-secret whitelist above is promoted.
        result.put("manifest", manifest);
        result.put("manifestSource", source);
        result.put("contentRoot", packageRoot.toString());
        result.put("status", "已校验");
        result.put("installSupported", true);
        result.put("publisherVerified", false);
        result.put("validationBasis", "sha256-and-explicit-adapter-manifest");
        result.put("validationMessage", "已核对全部文件摘要、兼容声明和平台执行协议；执行前仍需检查目标环境。");
        return result;
    }

    public Map<String, Object> packageDisplay(Map<String, Object> record) {
        if (needsPackageVerification(record)) {
            var pending = new LinkedHashMap<>(record);
            pending.put("status", "待校验");
            pending.put("validationMessage", "旧版入库的离线包需要补做一次校验。");
            record = pending;
        }
        if (!DataEaseOfflinePackage.ADAPTER.equals(record.get("adapter")))
            return record;
        try {
            Map<String, Object> result = new LinkedHashMap<>(record);
            if (!record.containsKey("edition") || "enterprise".equals(record.get("edition"))
                    && !record.containsKey("defaultServicePort")) {
                Path content = getPath(record).getParent().resolve("content");
                Path packageRoot = Path.of(text(record.get("contentRoot"))).normalize();
                if (!packageRoot.startsWith(content)) return record;
                result.putAll(DataEaseOfflinePackage.deploymentMetadata(packageRoot, text(record.get("version"))));
            }
            if ("enterprise".equals(result.get("edition"))) {
                String gateway = DataEaseOfflinePackage.gatewayVersion(result);
                if (!gateway.isEmpty()) result.put("gatewayVersion", gateway);
                String gatewayFrom = DataEaseOfflinePackage.gatewayUpgradeFrom(result);
                if (!gatewayFrom.isEmpty()) result.put("gatewayUpgradeFrom", gatewayFrom);
                String knownMinimum = DataEaseOfflinePackage.knownUpgradeMinimum(result);
                String declaredMinimum = text(result.get("minimumUpgradeSource"));
                if (!knownMinimum.isEmpty() && (declaredMinimum.isEmpty()
                        || compareVersions(version(declaredMinimum), knownMinimum) <= 0)) {
                    result.put("minimumUpgradeSource", knownMinimum);
                    result.put("builtinUpgradeCompatibility", true);
                }
                if (DataEaseOfflinePackage.supportsV2ComponentUpgrade("v2.10.26", result))
                    result.put("componentUpgradeFrom", "v2.10.26");
            }
            if ("builtin".equals(result.get("manifestSource")))
                result.put("purposes", DataEaseOfflinePackage.managedPurposes(result));
            if (DataEaseOfflinePackage.archiveOnly(result)) result.put("installSupported", false);
            return result;
        } catch (Exception unavailable) {
            return record;
        }
    }

    private Map<String, Object> builtinPackage(
            Map<String, Object> record, Path root, Map<String, Object> supplied) throws Exception {
        return builtinPackage(record, root, supplied, null);
    }
    private Map<String, Object> builtinPackage(Map<String,Object> record, Path root, Map<String,Object> supplied,
            PackageScan scan) throws Exception {
        Map<String, Object> manifest = DataEaseOfflinePackage.inspect(root, json, scan);
        Map<?, ?> declaration = record.get("upgradeCompatibility") instanceof Map<?, ?> value ? value : Map.of();
        Object recordedMinimum = Objects.equals(record.get("sha256"), declaration.get("sha256"))
                ? declaration.get("minimumUpgradeSource") : null;
        if (supplied.containsKey("minimumUpgradeSource") || recordedMinimum != null) {
            String minimum = version(recordedMinimum == null ? supplied.get("minimumUpgradeSource") : recordedMinimum);
            if (!minimum.substring(0, 3)
                    .equals(String.valueOf(manifest.get("version")).substring(0, 3)))
                throw bad("升级最低来源版本必须与离线包主版本一致");
            manifest.put("minimumUpgradeSource", minimum);
            manifest.put("purposes", DataEaseOfflinePackage.managedPurposes(manifest));
        }
        Path content = getPath(record).getParent().resolve("content");
        manifest.put("packageRoot", content.relativize(root).toString().replace('\\', '/'));
        Map<String, Object> result = cleanRecord(record);
        result.putAll(manifest);
        result.put("manifest", manifest);
        result.put("contentRoot", root.toString());
        result.put("manifestSource", "builtin");
        result.put("status", "已校验");
        result.put("installSupported", !DataEaseOfflinePackage.archiveOnly(result));
        result.put("publisherVerified", false);
        result.put("validationBasis", "docker-save-metadata-and-all-file-sha256");
        result.put("validationMessage", "已核对离线包的版本、镜像、部署配置及文件摘要。");
        return result;
    }

    private Map<String, Object> plugin(
            Map<String, Object> record, Path content, Map<String, Object> raw, String source)
            throws Exception {
        Map<String, Object> result = cleanRecord(record);
        Map<String, Object> nativeInfo = nativePlugin(content);
        raw = new LinkedHashMap<>(raw);
        if (!nativeInfo.isEmpty()) {
            for (String key : List.of("version", "module", "flag", "requireVersion", "major")) {
                if (raw.containsKey(key) && !Objects.equals(raw.get(key), nativeInfo.get(key)))
                    return unavailable(result, "校验失败", "补充清单与JAR内的插件身份或兼容声明不一致");
                raw.put(key, nativeInfo.get(key));
            }
        }
        String pluginVersion = text(raw.get("version")), major = text(raw.get("major"));
        if (!pluginVersion.matches("[A-Za-z0-9][A-Za-z0-9.+_-]{0,63}")) {
            String reason = pluginVersion.isBlank() ? "缺少 version"
                    : pluginVersion.matches("[vV]?[0-9.,]{1,32}") ? "version 格式错误（" + pluginVersion + "）"
                    : "version 格式错误";
            return unavailable(result, "校验失败", "插件包的 " + reason + "。请联系提供方修正插件描述后重新下载。");
        }
        if (!Set.of("V2", "V3").contains(major))
            return unavailable(result, "校验失败", "插件包未声明适用的 DataEase 大版本。请核对 requireVersion 或兼容清单中的 major。");
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("version", pluginVersion);
        manifest.put("major", major);
        for (String key : List.of("name", "pluginId", "module", "requireVersion", "flag"))
            if (raw.containsKey(key)) manifest.put(key, boundedName(raw.get(key)));
        if (raw.containsKey("minVersion"))
            manifest.put("minVersion", version(raw.get("minVersion")));
        result.putAll(manifest);
        result.put("manifest", manifest);
        result.put("manifestSource", source);
        result.put("status", "已校验");
        boolean installable =
                !nativeInfo.isEmpty()
                        && Set.of("ds", "df", "view", "sync-source", "sync-sink")
                                .contains(manifest.get("flag"));
        result.put("installSupported", installable);
        result.put("publisherVerified", false);
        result.put(
                "validationMessage",
                installable
                        ? "已校验插件信息和兼容版本。安装需要目标 DataEase 的 admin 密码和有效授权。"
                        : "已校验兼容声明；缺少受支持的原生插件描述，暂不能通过应用接口安装。");
        return result;
    }

    private Map<String, Object> nativePlugin(Path content) throws Exception {
        Path directory = content.resolve("plugin");
        if (!Files.isDirectory(directory)) return Map.of();
        List<Path> descriptors;
        try (var files = Files.list(directory)) {
            descriptors =
                    files.filter(p -> p.getFileName().toString().matches("extensions.*\\.json"))
                            .toList();
        }
        if (descriptors.isEmpty()) return Map.of();
        if (descriptors.size() != 1) throw bad("JAR含多个原生插件描述，无法确定安装身份");
        Map<String, Object> descriptor = readManifest(descriptors.get(0));
        String module = text(descriptor.get("moduleName")),
                minimum = text(descriptor.get("requireVersion"));
        if (!module.matches("[A-Za-z][A-Za-z0-9_-]{0,127}")
                || !minimum.matches("v?[23]\\.\\d+\\.\\d+")) throw bad("插件模块标识或最低DataEase版本无效");
        if (!Files.isRegularFile(directory.resolve(module + ".svg"))) throw bad("原生插件缺少模块图标");
        boolean classes;
        try (var files = Files.walk(content)) {
            classes = files.anyMatch(p -> p.toString().endsWith(".class"));
        }
        if (!classes) throw bad("插件JAR不包含实现类");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("module", module);
        result.put("name", descriptor.getOrDefault("name", module));
        result.put("version", descriptor.get("version"));
        result.put("flag", descriptor.get("flag"));
        result.put("requireVersion", minimum);
        result.put("major", minimum.replaceFirst("^[vV]", "").startsWith("2.") ? "V2" : "V3");
        return result;
    }

    private Path extract(Path file, String digest, boolean plugin) throws Exception {
        return extract(file,digest,plugin,null);
    }

    private Path extract(Path file, String digest, boolean plugin, PackageScan scan) throws Exception {
        Path content = file.getParent().resolve("content"),
                marker = file.getParent().resolve("extracted.sha256");
        // Execution may be consuming this tree after verify returns. Never delete a published tree.
        if (Files.isDirectory(content, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(content)
                && Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(marker)
                && Files.readString(marker).equals(digest)) return content;
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) throw bad("介质解包缓存状态异常，请重新上传介质");
        Path staging = file.getParent().resolve("unpack-" + UUID.randomUUID());
        OperationsFiles.createPrivateDirectory(staging);
        try {
            if (scan==null || plugin) ArchiveSupport.extract(file, staging);
            else scan.extract(file, staging);
            // An unmarked tree can only be left by interrupted first-time extraction.
            ArchiveSupport.deleteTree(content);
            Files.move(staging, content, StandardCopyOption.ATOMIC_MOVE);
            OperationsFiles.writePrivate(
                    marker, digest.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return content;
        } catch (Exception exception) {
            ArchiveSupport.deleteTree(staging);
            if (exception instanceof ArchiveSupport.RejectedEntry rejected)
                throw bad(rejected.getMessage() + "请更换软件包。");
            if (exception instanceof FileSystemException)
                throw bad("运维中心无法读写解压文件，请检查磁盘空间和目录权限。");
            throw bad(plugin ? "无法解压插件包。请重新下载完整的 JAR 或 ZIP 文件。"
                    : "无法解压离线包。请核对 SHA-256 或重新下载完整的安装包。");
        }
    }

    private Map<String, Object> readManifest(Path path) throws Exception {
        if (Files.isSymbolicLink(path) || Files.size(path) > MAX_MANIFEST)
            throw bad("介质清单路径无效或超过 1MB 上限");
        try {
            Map<String, Object> manifest =
                    json.readValue(
                            Files.readAllBytes(path),
                            new TypeReference<LinkedHashMap<String, Object>>() {});
            if (manifest == null) throw bad("介质清单不能为 null");
            return manifest;
        } catch (IOException exception) {
            throw bad("介质清单不是有效 JSON 对象");
        }
    }

    private Path locateRoot(Path content, Object declared) throws IOException {
        if (declared != null && !text(declared).isBlank() && !text(declared).equals("."))
            return safeChild(content, text(declared));
        try (var children = Files.list(content)) {
            List<Path> top = children.toList();
            return top.size() == 1 && Files.isDirectory(top.get(0), LinkOption.NOFOLLOW_LINKS)
                    ? top.get(0)
                    : content;
        }
    }

    /**
     * Only exact, server-generated artifact locations can be opened; vault keys are outside both
     * namespaces.
     */
    private Path checkedPath(Map<String, Object> record, String mismatch) {
        String id = text(record.get("id"));
        Path expected;
        if (id.matches(UUID_PATTERN)) expected = root.resolve(id).resolve("artifact");
        else if (id.startsWith("BK-") && id.substring(3).matches(UUID_PATTERN))
            expected = backups.resolve(id.substring(3) + ".debackup");
        else throw bad("介质记录标识无效");
        Path declared;
        try {
            declared = Path.of(text(record.get("artifactPath"))).toAbsolutePath().normalize();
        } catch (InvalidPathException exception) {
            throw bad("介质记录路径无效");
        }
        if (!expected.equals(declared) || Files.isSymbolicLink(expected) || Files.isSymbolicLink(expected.getParent()))
            throw bad(mismatch);
        return expected;
    }

    public Path getPath(Map<String, Object> record) throws IOException {
        boolean backup = text(record.get("id")).startsWith("BK-") || "backup".equals(record.get("kind"));
        String type = backup ? "备份" : "plugin".equals(record.get("kind")) ? "插件包" : "离线包";
        String version = text(record.get("version"));
        String label = type + (version.matches("v?[23]\\.\\d+\\.\\d+") ? " " + version + " " : "");
        String action = backup ? "请在备份详情重新校验。" : "请在软件包管理中重新校验或上传。";
        Path expected = checkedPath(record, label + "的存放位置与登记不符。" + action);
        if (Files.notExists(expected, LinkOption.NOFOLLOW_LINKS)) {
            String recovery = backup ? "请检查数据卷挂载，恢复备份文件后再校验。"
                    : "请检查数据卷挂载，文件丢失时重新上传相同的" + type + "。";
            throw bad("运维中心找不到" + label.stripTrailing() + "。" + recovery);
        }
        if (!Files.isRegularFile(expected, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(expected))
            throw bad(label + "无法读取。请检查运维中心数据卷的挂载和权限。");
        return expected;
    }

    public synchronized void delete(Map<String, Object> record) throws Exception {
        Path file = getPath(record);
        if (file.startsWith(root)) ArchiveSupport.deleteTree(file.getParent());
        else Files.delete(file);
    }

    public static Path safeChild(Path root, String relative) {
        String canonical = relative(relative);
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path path = normalizedRoot.resolve(canonical).normalize();
        if (!path.startsWith(normalizedRoot) || path.equals(normalizedRoot)) throw bad("介质清单路径不合法");
        for (Path ancestor = path;
                ancestor != null && ancestor.startsWith(normalizedRoot);
                ancestor = ancestor.getParent()) {
            if (Files.isSymbolicLink(ancestor)) throw bad("介质清单路径不能经过符号链接");
            if (ancestor.equals(normalizedRoot)) break;
        }
        return path;
    }

    public static String packageFileDigest(Map<String, Object> record, String relative) {
        if (record.get("files") instanceof Map<?, ?> files
                && files.get(relative) instanceof String digest && digest.matches("[a-f0-9]{64}")) return digest;
        throw bad("离线包缺少分发文件的校验记录，请在软件包库重新校验。");
    }

    private static String relative(String value) {
        if (value == null
                || value.isBlank()
                || value.chars().anyMatch(character -> character < 32)
                || value.contains("\\")
                || value.startsWith("/")
                || value.matches("^[A-Za-z]:.*")) throw bad("介质清单路径不合法");
        Path path;
        try {
            path = Path.of(value);
        } catch (InvalidPathException exception) {
            throw bad("介质清单路径无效");
        }
        for (Path part : path) if (part.toString().equals("..")) throw bad("介质清单不能引用上级目录");
        String result = path.normalize().toString().replace('\\', '/');
        if (result.isBlank() || result.equals(".")) throw bad("介质清单必须引用具体文件或目录");
        return result;
    }

    private static String version(Object value) {
        String version = text(value);
        if (!version.matches("v?[23]\\.\\d{1,8}\\.\\d{1,8}"))
            throw bad("清单须声明精确的 V2 / V3 版本，例如 v3.0.0");
        return version.startsWith("v") ? version : "v" + version;
    }

    private static List<String> strings(Object value, String label) {
        if (!(value instanceof List<?> values)
                || values.isEmpty()
                || values.size() > 32
                || values.stream().anyMatch(item -> !(item instanceof String)))
            throw bad(label + "清单无效");
        List<String> result = values.stream().map(String::valueOf).distinct().toList();
        if (result.size() != values.size()) throw bad(label + "清单存在重复值");
        return result;
    }

    private static String boundedName(Object value) {
        String name = text(value);
        if (name.isBlank()
                || name.length() > 200
                || name.chars().anyMatch(character -> character < 32)) throw bad("清单名称无效");
        return name;
    }

    public static String downloadName(Map<String, Object> record) {
        String name = filename(text(record.get("fileName")));
        if (name.equals(".") || name.equals("..") || name.equals("archive") || name.equals("artifact"))
            return "plugin".equals(record.get("kind")) ? "DataEase-plugin.jar" : "DataEase-package";
        return name;
    }

    private static String filename(String value) {
        if (value == null || value.isBlank()) return "archive";
        String name = value.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (name.isBlank()
                || name.length() > 255
                || name.chars().anyMatch(character -> character < 32)) throw bad("上传文件名无效");
        return name;
    }

    private static String text(Object value) {
        return value instanceof String text ? text.trim() : "";
    }

    private static String size(long size) {
        return size >= 1024L * 1024 * 1024
                ? String.format(Locale.ROOT, "%.2f GB", size / (1024d * 1024 * 1024))
                : size >= 1024L * 1024
                        ? String.format(Locale.ROOT, "%.2f MB", size / (1024d * 1024))
                        : size + " B";
    }

    private static OperationsApiException bad(String message) {
        return OperationsApiException.badRequest(message);
    }

    private static Map<String, Object> cleanRecord(Map<String, Object> record) {
        Map<String, Object> copy = new LinkedHashMap<>(record);
        for (String key :
                List.of(
                        "contentRoot",
                        "entrypoint",
                        "adapter",
                        "edition",
                        "images",
                        "manifest",
                        "manifestSource",
                        FILE_STATE,
                        "installSupported",
                        "validationMessage")) copy.remove(key);
        return copy;
    }

    private static Map<String, Object> unavailable(
            Map<String, Object> record, String status, String message) {
        record.put("status", status);
        record.put("installSupported", false);
        record.put("validationMessage", message);
        return record;
    }
}
