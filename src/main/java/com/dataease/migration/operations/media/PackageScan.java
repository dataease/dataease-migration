package com.dataease.migration.operations.media;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** One extraction only. A later manual verification must re-read the published files. */
final class PackageScan {
    // Bound both CPU use and the number of retained Docker indexes across concurrent imports.
    private static final int WORKERS = Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() - 1));
    private static final Semaphore SLOTS = new Semaphore(12);
    private static final ThreadPoolExecutor READERS = new ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(12), task -> {
                Thread thread = new Thread(task, "package-image-check");
                thread.setDaemon(true);
                return thread;
            });
    static { READERS.allowCoreThreadTimeOut(true); }

    private final Path content;
    private final MediaProgress progress;
    private final Map<Path,String> hashes = new HashMap<>();
    private final Map<Path,CompletableFuture<ArchiveSupport.TarIndex>> indexes = new HashMap<>();
    private final AtomicInteger done = new AtomicInteger();
    private int reserved;

    PackageScan(Path content, MediaProgress progress) {
        this.content = content.toAbsolutePath().normalize();
        this.progress = progress;
    }

    InputStream open(Path file) throws IOException {
        long size = Files.size(file);
        progress.update("解压并校验文件",0,size,"bytes");
        return new FilterInputStream(Files.newInputStream(file)) {
            long bytes;
            @Override public int read(byte[] buf, int offset, int count) throws IOException {
                int n = super.read(buf,offset,count);
                if (n > 0) {
                    int images = done.get();
                    progress.update(images == 0 ? "解压并校验文件" : "解压 · 已核对 " + images + " 个镜像",
                            bytes += n, size, "bytes");
                }
                return n;
            }
        };
    }

    OutputStream create(Path root, Path file) throws Exception {
        Path path = root.relativize(file);
        var digest = MessageDigest.getInstance("SHA-256");
        var output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW);
        // Mirror the exact bytes being saved into a bounded pipe, not a second read of a multi-GB file.
        OutputStream mirror;
        try { mirror = startImage(path); }
        catch (Exception failure) {
            output.close();
            throw failure;
        }
        return new DigestOutputStream(output, digest) {
            private OutputStream reader = mirror;
            @Override public void write(byte[] bytes, int offset, int count) throws IOException {
                super.write(bytes, offset, count);
                if (reader == null) return;
                try {
                    reader.write(bytes, offset, count);
                    reader.flush();
                } catch (InterruptedIOException interrupted) {
                    throw interrupted;
                } catch (IOException closed) {
                    // An invalid or unrelated archive may be rejected before EOF. If needed, the
                    // authoritative vendor check below will inspect the full file on disk.
                    reader.close();
                    reader = null;
                    indexes.remove(path);
                }
            }
            @Override public void close() throws IOException {
                try { super.close(); }
                finally { if (reader != null) reader.close(); }
                hashes.put(path, HexFormat.of().formatHex(digest.digest()));
            }
        };
    }

    private OutputStream startImage(Path path) throws IOException {
        String name = path.getFileName().toString();
        if (path.getParent() == null || !path.getParent().endsWith("images") || name.startsWith(".")
                || !(name.endsWith(".tar.gz") || name.endsWith(".tar"))
                || reserved >= 6 || !SLOTS.tryAcquire()) return null;
        reserved++;
        var input = new PipedInputStream(1024 * 1024);
        var pipe = new PipedOutputStream(input);
        indexes.put(path, CompletableFuture.supplyAsync(() -> {
            try (input) {
                var index = ArchiveSupport.imageIndex(input);
                done.incrementAndGet();
                return index;
            } catch (Exception invalid) {
                throw new CompletionException(invalid);
            }
        }, READERS));
        return pipe;
    }

    void extract(Path file, Path staging) throws Exception {
        try {
            ArchiveSupport.extract(file, staging, false, this);
            int expected = indexes.size();
            var all = CompletableFuture.allOf(indexes.values().toArray(CompletableFuture[]::new));
            while (!all.isDone()) {
                progress.update("核对镜像", done.get(), expected, "images");
                try { all.get(1,TimeUnit.SECONDS); }
                catch (TimeoutException waiting) { /* publish the current count again */ }
                catch (ExecutionException failed) { break; } // surface the error for the matching vendor archive
            }
            progress.update("核对版本和部署配置",0,0,"");
        } finally {
            // Let all consumers finish before releasing their capacity, even after an extraction failure.
            for (var index : indexes.values()) index.handle((value,error) -> null).join();
            SLOTS.release(reserved);
        }
    }

    ArchiveSupport.TarIndex index(Path archive, int total) throws Exception {
        var result = indexes.remove(content.relativize(archive.toAbsolutePath().normalize()));
        if (result == null) {
            progress.update("核对镜像", done.get(), total, "images");
            var checked = ArchiveSupport.imageIndex(archive);
            progress.update("核对镜像", done.incrementAndGet(), total, "images");
            return checked;
        }
        try { return result.get(); }
        catch (ExecutionException failed) {
            if (failed.getCause() instanceof Exception reason) throw reason;
            throw failed;
        }
    }

    String hash(Path file) throws Exception {
        var result = hashes.get(content.relativize(file.toAbsolutePath().normalize()));
        return result == null ? ArchiveSupport.sha256(file) : result;
    }
}
