package com.dataease.migration.operations.media;

import java.io.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/** Bounded ZIP/TAR.GZ support. Links and special files are never materialised. */
public final class ArchiveSupport {
    private static final long MAX_BYTES = 50L * 1024 * 1024 * 1024;
    private static final int MAX_ENTRIES = 200_000;
    private static final int BUFFER = 128 * 1024;

    private ArchiveSupport() {}

    /** Only fixed messages here may be shown. Never forward parser text or entry names. */
    static final class RejectedEntry extends IOException {
        private RejectedEntry(String reason) { super(reason); }
    }

    public static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    public record TarIndex(Map<String, byte[]> metadata, Set<String> files, Long dockerLoadBytes) {}

    /** Indexes Docker-save entries and measures compressed layers without writing them to disk. */
    public static TarIndex imageIndex(Path archive) throws Exception {
        return imageIndex(Files.newInputStream(archive));
    }

    static TarIndex imageIndex(InputStream stream) throws Exception {
        try (BufferedInputStream source = new BufferedInputStream(stream, BUFFER)) {
            source.mark(2);
            boolean gzip = source.read() == 0x1f && source.read() == 0x8b;
            source.reset();
            try (InputStream input = gzip ? new GZIPInputStream(source, BUFFER) {
                // Docker layers can be several GiB. Inflate past them in blocks while still checking the CRC.
                private final byte[] discard = new byte[BUFFER];
                @Override public long skip(long count) throws IOException {
                    return count <= 0 ? 0 : Math.max(0, read(discard, 0, (int)Math.min(discard.length, count)));
                }
            } : source) {
                Map<String, byte[]> metadata = new HashMap<>();
                Set<String> files = new HashSet<>();
                Map<String, String> global = new HashMap<>(), next = Map.of();
                String longName = null;
                long total = 0, retained = 0, expandedLayers = 0;
                boolean measurable = true;
                int entries = 0;
                byte[] header = new byte[512];
                while (true) {
                    if (input.readNBytes(header, 0, 512) != 512) throw new EOFException("镜像归档不完整");
                    if (zero(header)) {
                        byte[] end = input.readNBytes(512);
                        if (end.length != 512 || !zero(end)) throw new EOFException("镜像结束标记不完整");
                        int trailing = 0, value;
                        while ((value = input.read()) != -1)
                            if (value != 0 || ++trailing > 1024 * 1024)
                                throw new IOException("镜像尾部异常");
                        if (gzip && source.read() != -1) throw new IOException("镜像压缩包尾部异常");
                        return new TarIndex(Map.copyOf(metadata), Set.copyOf(files),
                                measurable ? 2 * total + expandedLayers : null);
                    }
                    verifyTarChecksum(header);
                    if (++entries > MAX_ENTRIES) throw new IOException("镜像条目数量过多");
                    long length = number(header, 124, 12);
                    if (length < 0 || length > MAX_BYTES) throw new IOException("镜像条目过大");
                    char type = (char) header[156];
                    String name = text(header, 0, 100), prefix = text(header, 345, 155);
                    if (!prefix.isEmpty()) name = prefix + "/" + name;
                    if (type == 'x' || type == 'g' || type == 'L') {
                        if (length > 1024 * 1024) throw new IOException("镜像扩展头过大");
                        byte[] bytes = input.readNBytes((int) length);
                        if (bytes.length != length) throw new EOFException("镜像扩展头不完整");
                        if (type == 'L') longName = utf8(bytes).replace("\0", "").stripTrailing();
                        else if (type == 'g') global.putAll(pax(bytes));
                        else next = pax(bytes);
                        skip(input, padding(length));
                        total += 512 + length + padding(length);
                        if (total > MAX_BYTES) throw new IOException("镜像体积超过上限");
                        continue;
                    }
                    Map<String, String> extended = new HashMap<>(global);
                    extended.putAll(next);
                    name = extended.getOrDefault("path", longName == null ? name : longName);
                    if (extended.containsKey("size")) length = Long.parseLong(extended.get("size"));
                    if (length < 0 || length > MAX_BYTES) throw new IOException("镜像条目过大");
                    next = Map.of();
                    longName = null;
                    while (name.startsWith("./")) name = name.substring(2);
                    if (type == '5') {
                        if (length != 0) throw new IOException("镜像目录条目无效");
                    } else if (type == 0 || type == '0') {
                        if (name.isBlank()
                                || name.startsWith("/")
                                || name.contains("\\")
                                || Arrays.asList(name.split("/")).contains("..")
                                || !files.add(name)) throw new IOException("镜像含非法或重复路径");
                        boolean small =
                                length <= 1024 * 1024
                                        && (name.endsWith(".json")
                                                || name.matches("blobs/sha256/[a-f0-9]{64}"));
                        if (small) {
                            retained += length;
                            if (retained > 16 * 1024 * 1024) throw new IOException("镜像元数据过大");
                            byte[] bytes = input.readNBytes((int) length);
                            if (bytes.length != length) throw new EOFException("镜像元数据不完整");
                            metadata.put(name, bytes);
                            if (name.startsWith("blobs/sha256/")) {
                                long expanded = expandedLayer(new ByteArrayInputStream(bytes), bytes.length, MAX_BYTES - expandedLayers);
                                measurable &= expanded >= 0;
                                expandedLayers += Math.max(0, expanded);
                            }
                        } else if (name.matches("blobs/sha256/[a-f0-9]{64}")) {
                            long expanded = expandedLayer(input, length, MAX_BYTES - expandedLayers);
                            measurable &= expanded >= 0;
                            expandedLayers += Math.max(0, expanded);
                        } else skip(input, length);
                    } else throw new IOException("镜像归档含不支持的链接或特殊条目");
                    skip(input, padding(length));
                    total += 512 + length + padding(length);
                    if (total > MAX_BYTES) throw new IOException("镜像体积超过上限");
                }
            }
        }
    }

    private static long expandedLayer(InputStream input, long length, long limit) throws IOException {
        // Do not let a nested decompressor read into the next tar entry.
        var entry = new FilterInputStream(input) {
            long remaining = length;
            @Override public int read() throws IOException {
                if (remaining == 0) return -1;
                int value = in.read();
                if (value < 0) throw new EOFException("镜像层不完整");
                remaining--;
                return value;
            }
            @Override public int read(byte[] bytes, int offset, int count) throws IOException {
                if (count == 0) return 0;
                if (remaining == 0) return -1;
                int read = in.read(bytes, offset, (int) Math.min(remaining, count));
                if (read < 0) throw new EOFException("镜像层不完整");
                remaining -= read;
                return read;
            }
            @Override public long skip(long count) throws IOException {
                long skipped = in.skip(Math.min(count, remaining));
                remaining -= skipped;
                return skipped;
            }
            @Override public int available() throws IOException {
                return (int) Math.min(remaining, in.available());
            }
            @Override public void close() {}
        };
        try (var blob = new BufferedInputStream(entry)) {
            blob.mark(4);
            byte[] prefix = blob.readNBytes(4);
            blob.reset();
            if (prefix.length >= 2 && prefix[0] == 0x1f && prefix[1] == (byte) 0x8b) {
                long expanded = 0;
                try (var gzip = new GZIPInputStream(blob, BUFFER)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (int read; (read = gzip.read(buffer)) != -1; ) {
                        expanded += read;
                        if (expanded > limit) throw new IOException("镜像层解压总量超过 50 GiB");
                    }
                }
                skip(entry, entry.remaining);
                return expanded;
            }
            skip(blob, length);
            boolean zstd = Arrays.equals(prefix, new byte[]{0x28, (byte) 0xb5, 0x2f, (byte) 0xfd});
            return zstd ? -1 : 0;
        }
    }

    public static void extract(Path archive, Path directory) throws Exception {
        extract(archive, directory, false, null);
    }

    public static void extractResources(Path archive, Path directory) throws Exception {
        extract(archive, directory, true, null);
    }

    /** Merge into a mounted deployment without chmod/chown on installer-owned directories. */
    public static void mergeResources(Path archive, Path directory, Set<String> allowed) throws Exception {
        Path root = directory.toAbsolutePath().normalize();
        Files.createDirectories(root);
        if (!root.toRealPath().equals(root)) throw new IOException("目标资源路径含符号链接");
        Path staging = Files.createTempDirectory(root, ".ops-resources-");
        try {
            extractResources(archive, staging);
            try (var entries = Files.list(staging)) {
                if (entries.anyMatch(p -> !allowed.contains(p.getFileName().toString()) || !Files.isDirectory(p)))
                    throw new IOException("迁移归档包含目标范围外的资源");
            }
            try (var files = Files.walk(staging)) {
                for (Path source : files.skip(1).toList()) {
                    Path target = destination(root, staging.relativize(source).toString());
                    if (Files.isDirectory(source)) Files.createDirectories(target);
                    else Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } finally {
            deleteTree(staging);
        }
    }

    static void extract(Path archive, Path directory, boolean backupResources, PackageScan scan) throws Exception {
        Path root = directory.toAbsolutePath().normalize();
        Files.createDirectories(root);
        if (Files.isSymbolicLink(root)) throw new IOException("解包目录不能是符号链接");
        try (BufferedInputStream input = new BufferedInputStream(
                scan == null ? Files.newInputStream(archive) : scan.open(archive), BUFFER)) {
            input.mark(4);
            int first = input.read(), second = input.read();
            input.reset();
            if (first == 'P' && second == 'K') unzip(input, root, zipEntries(archive), scan);
            else if (first == 0x1f && second == 0x8b) {
                try (GZIPInputStream gzip = new GZIPInputStream(input, BUFFER)) {
                    untar(gzip, root, backupResources, scan);
                }
            } else throw new IOException("仅支持完整的 ZIP / JAR 或 TAR.GZ 归档");
        }
    }

    /** Checks central-directory structure in addition to ZipInputStream's per-entry CRC checks. */
    private static Set<String> zipEntries(Path archive) throws IOException {
        Set<String> names = new HashSet<>();
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (names.size() >= MAX_ENTRIES) throw new RejectedEntry("包内条目超过 20 万个。");
                if (!names.add(entry.getName())) throw new RejectedEntry("包内存在重复路径。");
                if (entry.getSize() > MAX_BYTES) throw new RejectedEntry("包内单个文件超过 50 GiB 上限。");
            }
        }
        if (names.isEmpty()) throw new RejectedEntry("压缩包内没有文件。");
        return names;
    }

    private static Path destination(Path root, String name) throws IOException {
        if (name == null
                || name.isBlank()
                || name.chars().anyMatch(value -> value < 32)
                || name.contains("\\")
                || name.startsWith("/")
                || name.matches("^[A-Za-z]:.*")) throw new RejectedEntry("包内包含不安全的路径。");
        Path relative;
        try {
            relative = Path.of(name);
        } catch (InvalidPathException exception) {
            throw new RejectedEntry("包内存在无效路径。");
        }
        for (Path part : relative)
            if (part.toString().equals("..")) throw new RejectedEntry("包内路径超出解压目录。");
        Path result = root.resolve(relative).normalize();
        if (!result.startsWith(root) || result.equals(root)) throw new RejectedEntry("包内路径超出解压目录。");
        for (Path ancestor = result.getParent();
                ancestor != null && ancestor.startsWith(root);
                ancestor = ancestor.getParent()) {
            if (Files.isSymbolicLink(ancestor)) throw new RejectedEntry("解压路径包含符号链接。");
            if (ancestor.equals(root)) break;
        }
        if (Files.isSymbolicLink(result)) throw new RejectedEntry("解压路径包含符号链接。");
        return result;
    }

    private static void unzip(InputStream source, Path root, Set<String> declared, PackageScan scan)
            throws Exception {
        long total = 0;
        Set<Path> seen = new HashSet<>();
        Set<String> actual = new HashSet<>();
        try (ZipInputStream input = new ZipInputStream(source)) {
            ZipEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                if (actual.size() >= MAX_ENTRIES
                        || !actual.add(entry.getName())
                        || !declared.contains(entry.getName()))
                    throw new IOException("ZIP 索引与文件条目不一致");
                if (entry.getName().equals("./")) {
                    if (input.read() != -1) throw new IOException("ZIP 目录不能包含文件内容");
                    input.closeEntry();
                    continue;
                }
                Path target = destination(root, entry.getName());
                if (!seen.add(target)) throw new RejectedEntry("包内存在重复路径。");
                if (entry.isDirectory()) {
                    if (input.read() != -1) throw new IOException("ZIP 目录不能包含文件内容");
                    Files.createDirectories(target);
                    input.closeEntry();
                    continue;
                }
                Files.createDirectories(target.getParent());
                try (var output = scan == null ? Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)
                        : scan.create(root, target)) {
                    byte[] buffer = new byte[65536];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        total += count;
                        if (total > MAX_BYTES) throw new RejectedEntry("解压后超过 50 GiB 上限。");
                        output.write(buffer, 0, count);
                    }
                }
                input.closeEntry();
            }
        }
        if (!actual.equals(declared)) throw new IOException("ZIP 文件不完整");
    }

    private static void untar(InputStream input, Path root, boolean backupResources, PackageScan scan) throws Exception {
        byte[] header = new byte[512];
        long total = 0;
        int count = 0;
        String longName = null;
        Map<String, String> global = new HashMap<>(), next = Map.of();
        Set<Path> seen = new HashSet<>();
        while (true) {
            if (input.readNBytes(header, 0, 512) != 512) throw new EOFException("TAR 归档缺少完整的结束标记");
            if (zero(header)) {
                byte[] ending = input.readNBytes(512);
                if (ending.length != 512 || !zero(ending)) throw new EOFException("TAR 归档结束标记不完整");
                // Reading to EOF verifies the gzip trailer and rejects hidden appended payloads.
                int trailing = 0, value;
                while ((value = input.read()) != -1)
                    if (value != 0 || ++trailing > 1024 * 1024) throw new IOException("TAR 归档尾部异常");
                return;
            }
            verifyTarChecksum(header);
            total += 512;
            if (total > MAX_BYTES) throw new RejectedEntry("解压后超过 50 GiB 上限。");
            if (++count > MAX_ENTRIES) throw new RejectedEntry("包内条目超过 20 万个。");
            long length = number(header, 124, 12);
            if (length < 0 || length > MAX_BYTES) throw new RejectedEntry("包内单个文件超过 50 GiB 上限。");
            char type = (char) header[156];
            String name = text(header, 0, 100), prefix = text(header, 345, 155);
            if (!prefix.isEmpty()) name = prefix + "/" + name;
            if (type == 'x' || type == 'g' || type == 'L') {
                if (length > 1024 * 1024) throw new IOException("归档扩展头过大");
                total += length + padding(length);
                if (total > MAX_BYTES) throw new RejectedEntry("解压后超过 50 GiB 上限。");
                byte[] metadata = input.readNBytes((int) length);
                if (metadata.length != length) throw new EOFException("归档扩展头不完整");
                skip(input, padding(length));
                if (type == 'L') longName = utf8(metadata).replace("\0", "").stripTrailing();
                else if (type == 'g') global.putAll(pax(metadata));
                else next = pax(metadata);
                continue;
            }
            Map<String, String> extended = new HashMap<>(global);
            extended.putAll(next);
            name = extended.getOrDefault("path", longName == null ? name : longName);
            boolean sparse = extended.keySet().stream().anyMatch(key -> key.startsWith("GNU.sparse."));
            long logicalSize = 0;
            if (sparse) {
                if (!backupResources || (type != '0' && type != 0)
                        || !"1".equals(next.get("GNU.sparse.major")) || !"0".equals(next.get("GNU.sparse.minor"))
                        || !next.containsKey("GNU.sparse.name"))
                    throw new RejectedEntry("包内存在不支持的稀疏文件。");
                // PAX 1.0 stores a synthetic GNUSparseFile.* path in the normal header.
                name = next.get("GNU.sparse.name");
                logicalSize = sparseNumber(next.get("GNU.sparse.realsize"));
            }
            if (extended.containsKey("size")) {
                try {
                    length = Long.parseLong(extended.get("size"));
                } catch (NumberFormatException exception) {
                    throw new IOException("PAX 条目大小无效");
                }
                if (length < 0 || length > MAX_BYTES) throw new IOException("PAX 条目大小超过上限");
            }
            next = Map.of();
            longName = null;
            if ((name.equals(".") || name.equals("./")) && type == '5') {
                skip(input, length + padding(length));
                continue;
            }
            Path target = destination(root, name);
            if (!seen.add(target)) throw new RejectedEntry("包内存在重复路径。");
            if (type == '5') {
                if (length != 0) throw new IOException("TAR 目录条目大小无效");
                Files.createDirectories(target);
            } else if (type == '0' || type == 0) {
                total += Math.max(logicalSize, length) + padding(length);
                if (total > MAX_BYTES) throw new RejectedEntry("解压后超过 50 GiB 上限。");
                Files.createDirectories(target.getParent());
                if (sparse) extractSparse(input, target, length, logicalSize);
                else {
                    try (var output = scan == null ? Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)
                            : scan.create(root, target)) {
                        copy(input, output, length);
                    }
                }
                if ((number(header, 100, 8) & 0111) != 0
                        && !target.toFile().setExecutable(true, true))
                    throw new IOException("无法设置离线入口执行权限");
            } else throw new RejectedEntry("包内包含链接或特殊文件，无法安全解压。");
            skip(input, padding(length));
        }
    }

    private static long sparseNumber(String value) throws IOException {
        if (value == null || !value.matches("[0-9]{1,11}"))
            throw new IOException("稀疏文件索引无效");
        long number = Long.parseLong(value);
        if (number > MAX_BYTES) throw new IOException("稀疏文件大小超过上限");
        return number;
    }

    // bsdtar can emit sparse PAX 1.0 for etcd snapshots without an explicit sparse option.
    // The first blocks hold newline-delimited offsets and lengths, padded to 512 bytes.
    private static void extractSparse(InputStream input, Path target, long packed, long size) throws IOException {
        var line = new StringBuilder();
        long[] entries = null;
        int index = 0;
        for (int blocks = 0; entries == null || index < entries.length; blocks++) {
            if (blocks >= 2048 || packed < 512) throw new IOException("稀疏文件索引过大或不完整");
            byte[] block = input.readNBytes(512);
            if (block.length != 512) throw new EOFException("稀疏文件索引不完整");
            packed -= 512;
            for (byte b : block) {
                if (entries != null && index == entries.length) {
                    if (b != 0) throw new IOException("稀疏文件索引填充无效");
                } else if (b == '\n') {
                    long value = sparseNumber(line.toString());
                    line.setLength(0);
                    if (entries == null) {
                        if (value > MAX_ENTRIES) throw new IOException("稀疏文件分段过多");
                        entries = new long[2 * (int) value];
                    } else entries[index++] = value;
                } else if (b >= '0' && b <= '9' && line.length() < 11) line.append((char) b);
                else throw new IOException("稀疏文件索引无效");
            }
        }
        try (var channel = Files.newByteChannel(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            var output = Channels.newOutputStream(channel);
            var buffer = new byte[65536];
            long end = 0;
            for (int i = 0; i < entries.length; i += 2) {
                long offset = entries[i], length = entries[i + 1];
                if (offset < end || offset + length > size || length > packed)
                    throw new IOException("稀疏文件分段重叠或超出范围");
                channel.position(offset);
                copy(input, output, length, buffer);
                packed -= length;
                end = offset + length;
            }
            if (packed != 0) throw new IOException("稀疏文件数据长度与索引不一致");
            if (channel.size() < size) {
                channel.position(size - 1);
                output.write(0);
            }
        }
    }

    private static void verifyTarChecksum(byte[] header) throws IOException {
        long expected = number(header, 148, 8), actual = 0;
        for (int index = 0; index < header.length; index++)
            actual += index >= 148 && index < 156 ? 32 : Byte.toUnsignedInt(header[index]);
        if (actual != expected) throw new IOException("TAR 文件头校验失败");
    }

    private static Map<String, String> pax(byte[] metadata) throws IOException {
        Map<String, String> result = new HashMap<>();
        int cursor = 0;
        while (cursor < metadata.length) {
            int space = cursor;
            while (space < metadata.length && metadata[space] != ' ') space++;
            if (space == metadata.length) throw new IOException("PAX 扩展头无效");
            int length;
            try {
                length =
                        Integer.parseInt(
                                new String(
                                        metadata,
                                        cursor,
                                        space - cursor,
                                        StandardCharsets.US_ASCII));
            } catch (NumberFormatException exception) {
                throw new IOException("PAX 长度无效");
            }
            if (length <= space - cursor + 2
                    || length > metadata.length - cursor
                    || metadata[cursor + length - 1] != '\n') throw new IOException("PAX 记录不完整");
            String field = utf8(Arrays.copyOfRange(metadata, space + 1, cursor + length - 1));
            int equal = field.indexOf('=');
            if (equal <= 0) throw new IOException("PAX 记录无效");
            result.put(field.substring(0, equal), field.substring(equal + 1));
            cursor += length;
        }
        return result;
    }

    private static long number(byte[] bytes, int start, int length) throws IOException {
        if ((bytes[start] & 0x80) != 0) {
            byte[] encoded = Arrays.copyOfRange(bytes, start, start + length);
            encoded[0] &= 0x7f;
            BigInteger number = new BigInteger(1, encoded);
            if (number.bitLength() > 63) throw new IOException("TAR 数值超出范围");
            return number.longValue();
        }
        String value = text(bytes, start, length).trim();
        if (value.isEmpty()) return 0;
        try {
            return Long.parseLong(value, 8);
        } catch (NumberFormatException exception) {
            throw new IOException("无效 TAR 数值头");
        }
    }

    private static String text(byte[] bytes, int start, int length) throws IOException {
        int end = start;
        while (end < start + length && bytes[end] != 0) end++;
        return utf8(Arrays.copyOfRange(bytes, start, end));
    }

    private static String utf8(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }

    private static boolean zero(byte[] bytes) {
        for (byte value : bytes) if (value != 0) return false;
        return true;
    }

    private static long padding(long length) {
        return (512 - length % 512) % 512;
    }

    private static void copy(InputStream input, OutputStream output, long length)
            throws IOException {
        copy(input, output, length, new byte[65536]);
    }

    private static void copy(InputStream input, OutputStream output, long length, byte[] buffer)
            throws IOException {
        while (length > 0) {
            int count = input.read(buffer, 0, (int) Math.min(length, buffer.length));
            if (count < 0) throw new EOFException("归档不完整");
            output.write(buffer, 0, count);
            length -= count;
        }
    }

    private static void skip(InputStream input, long length) throws IOException {
        while (length > 0) {
            long count = input.skip(length);
            if (count == 0) {
                if (input.read() < 0) throw new EOFException("归档不完整");
                count = 1;
            }
            length -= count;
        }
    }

    public static void zip(Path directory, Path destination) throws Exception {
        Path root = directory.toAbsolutePath().normalize(),
                outputPath = destination.toAbsolutePath().normalize();
        if (outputPath.startsWith(root)) throw new IOException("备份输出不能位于待归档目录内");
        try (ZipOutputStream output =
                        new ZipOutputStream(
                                Files.newOutputStream(outputPath, StandardOpenOption.CREATE_NEW));
                var files = Files.walk(root)) {
            for (Path file : files.toList()) {
                if (Files.isSymbolicLink(file)) throw new IOException("不归档符号链接");
                if (!Files.isRegularFile(file)) continue;
                output.putNextEntry(
                        new ZipEntry(root.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, output);
                output.closeEntry();
            }
        }
    }

    public static void deleteTree(Path directory) throws IOException {
        if (directory == null || !Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(directory)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList())
                Files.deleteIfExists(path);
        }
    }
}
