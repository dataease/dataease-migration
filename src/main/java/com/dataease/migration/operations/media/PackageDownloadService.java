package com.dataease.migration.operations.media;

import com.dataease.migration.operations.app.OperationsService;
import com.dataease.migration.operations.core.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;

/** Bounded background transfers. Only fsynced, hashed checkpoints are eligible for resumption. */
@Service
public final class PackageDownloadService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(PackageDownloadService.class);
    private static final long LIMIT = 20L * 1024 * 1024 * 1024, CHECKPOINT = 4L * 1024 * 1024;
    private static final int MAX_DOWNLOADS = 8, MAX_VERIFICATIONS = 4;
    private static final int MAX_WAITING = 32, HISTORY_LIMIT = 200;
    private static final Set<String> STOPPABLE = Set.of("queued","checking","downloading","waiting_verification");
    private static final Set<String> ACTIVE = Set.of("queued","checking","downloading","pausing","cancelling","waiting_verification","verifying");
    private final OperationsStore store;
    private final CredentialVault vault;
    private final OperationsService operations;
    private final OperationsProperties properties;
    private final DownloadHttp http;
    private final PluginMarketplace market;
    private final ObjectMapper json;
    private final Path root;
    private final Map<String, Transfer> live = new ConcurrentHashMap<>();
    // Bound waiting work, not the sum of three independent worker pools. A verifier must
    // always have room for every transfer already accepted, including after a resize/restart.
    private static final int TRANSFER_CAPACITY = MAX_WAITING + MAX_DOWNLOADS;
    private final ThreadPoolExecutor downloads = pool(4, TRANSFER_CAPACITY);
    private final ThreadPoolExecutor verifications = pool(2, MAX_WAITING + TRANSFER_CAPACITY + MAX_VERIFICATIONS);
    private final ThreadPoolExecutor plugins = pool(1, MAX_WAITING + TRANSFER_CAPACITY + 1);
    @Value("${operations.download.concurrency:4}") private int defaultDownloads = 4;
    @Value("${operations.download.verification-concurrency:2}") private int defaultVerifications = 2;
    private volatile boolean closing;

    public PackageDownloadService(OperationsStore store, CredentialVault vault, OperationsService operations,
            OperationsProperties properties, DownloadHttp http, PluginMarketplace market, ObjectMapper json) {
        this.store=store; this.vault=vault; this.operations=operations; this.properties=properties;
        this.http=http; this.market=market; this.json=json;
        root=properties.dataDirectory().resolve("downloads"); OperationsFiles.createPrivateDirectory(root);
    }
    private static ThreadPoolExecutor pool(int size, int capacity) {
        return new ThreadPoolExecutor(size, size, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity));
    }
    private static void resize(ThreadPoolExecutor pool, int size) {
        // Increasing the core starts queued work. Shrinking retires excess workers after their current task.
        if (size > pool.getMaximumPoolSize()) pool.setMaximumPoolSize(size);
        pool.setCorePoolSize(size);
        pool.setMaximumPoolSize(size);
    }
    private static int limit(Object value, int max, String label) {
        if (!(value instanceof Integer n) || n < 1 || n > max)
            throw bad(label + "请填写 1 至 " + max + " 的整数。");
        return n;
    }
    public synchronized Map<String, Object> settings() {
        return Map.of("downloads", downloads.getCorePoolSize(), "verifications", verifications.getCorePoolSize(),
                "defaultDownloads", defaultDownloads, "defaultVerifications", defaultVerifications);
    }
    public synchronized Map<String, Object> configure(Map<String, Object> input) {
        if (closing) throw conflict("服务正在停止，请稍后重试。");
        int fetch = limit(input.get("downloads"), MAX_DOWNLOADS, "同时下载数");
        int verify = limit(input.get("verifications"), MAX_VERIFICATIONS, "离线包同时校验数");
        if (fetch == defaultDownloads && verify == defaultVerifications) {
            if (store.find("settings", "downloadLimits").isPresent()) store.remove("settings", "downloadLimits");
        } else store.put("settings", "downloadLimits", Map.of("downloads", fetch, "verifications", verify));
        resize(downloads, fetch);
        resize(verifications, verify);
        LOG.info("下载设置已更新，同时下载 {} 个，离线包同时校验 {} 个", fetch, verify);
        return settings();
    }
    @PostConstruct public synchronized void recover() {
        limit(defaultDownloads, MAX_DOWNLOADS, "OPERATIONS_DOWNLOAD_CONCURRENCY ");
        limit(defaultVerifications, MAX_VERIFICATIONS, "OPERATIONS_VERIFY_CONCURRENCY ");
        var saved = store.find("settings", "downloadLimits").orElse(Map.of());
        resize(downloads, limit(saved.getOrDefault("downloads", defaultDownloads), MAX_DOWNLOADS, "同时下载数"));
        resize(verifications, limit(saved.getOrDefault("verifications", defaultVerifications), MAX_VERIFICATIONS, "离线包同时校验数"));
        var records = store.list("downloads");
        records.sort(Comparator.comparing(r -> str(r,"queuedAt")));
        // Older versions could persist several transfers for one URL. Keep the
        // first queued transfer and all other checkpoints, including finished files.
        var resumed = new HashMap<URI,String>();
        for (var record : records) {
            String id = str(record,"id"), state = str(record,"state");
            if (!ACTIVE.contains(state)) continue;
            try {
                if (live.containsKey(id)) {
                    resumed.put(savedUrl(record), id);
                    continue;
                }
                if ("verifying".equals(state) && !str(record,"mediaId").isBlank()) {
                    // The admission receipt was committed before cleanup. Never download it again.
                    completeImport(new Transfer(id), record);
                } else if ("pausing".equals(state) || "cancelling".equals(state)) {
                    Transfer stopped = new Transfer(id);
                    stopped.stop.set("pausing".equals(state) ? "pause" : "cancel");
                    finishStopped(stopped);
                } else {
                    URI url = savedUrl(record);
                    String first = resumed.get(url);
                    if (first != null) {
                        change(id, Map.of("state","paused", "status","已暂停", "speedBytesPerSecond",0,
                                "duplicateOf",first, "error","重启时已有同地址任务，本任务已暂停，断点已保留。"));
                        continue;
                    }
                    // Use the regular resume path: validate the remote identity, local
                    // checkpoints and digest, or finish an interrupted admission without HTTP.
                    enqueue(record);
                    resumed.put(url, id);
                    LOG.info("[{}] 服务重启，已恢复{}", id, Boolean.TRUE.equals(record.get("downloadComplete")) ? "校验入库" : "下载");
                }
            } catch (RuntimeException failure) {
                change(id,Map.of("state","failed","status","失败","speedBytesPerSecond",0,
                        "error","服务重启后未能恢复任务，请检查本地断点和下载地址后重试。"));
            }
        }
        trimHistory(records, HISTORY_LIMIT);
    }
    public static final class DuplicateDownload extends RuntimeException {
        private final String downloadId;

        private DuplicateDownload(String message, Map<String,Object> record) {
            super(message);
            this.downloadId = str(record, "id");
        }

        public String downloadId() { return downloadId; }
    }

    // Compare the same normalized URI as the HTTP client, including the query.
    // Do not repeat DNS lookups, log signed URLs or persist them outside the vault.
    private URI savedUrl(Map<String,Object> record) {
        String url = vault.get(str(record, "credentialRef")).get("url");
        if (url == null || url.isBlank()) throw conflict("下载地址已失效，请更新地址。");
        try { return URI.create(url).normalize(); }
        catch (IllegalArgumentException invalid) { throw conflict("下载地址无效，请更新地址。"); }
    }

    private Map<String,Object> activeDownload(List<Map<String,Object>> records, URI uri) {
        for (var record : records)
            if (ACTIVE.contains(str(record,"state")) && uri.equals(savedUrl(record))) return record;
        return null;
    }

    public Map<String,Object> create(Map<String,Object> input) throws Exception {
        String kind=str(input,"kind"), url=str(input,"url").strip(), label="", marketVersion="", marketAppId="";
        if ("market".equals(str(input,"source"))) {
            marketAppId=str(input,"appId");
            var selected=market.resolve(marketAppId,str(input,"versionId"));
            url=selected.get("url"); label=selected.get("name"); kind="plugin";
            marketVersion=selected.get("marketVersion");
        }
        if (!Set.of("package","plugin").contains(kind)) throw bad("请选择安装/升级包或插件包");
        URI uri=validateUrl(url);
        String name=str(input,"fileName").strip();
        if (!name.isEmpty()) name=fileName(name,kind);
        String expected=str(input,"sha256").strip().toLowerCase(Locale.ROOT);
        if (!expected.isBlank() && !expected.matches("[a-f0-9]{64}")) throw bad("SHA-256须为64位十六进制摘要");
        int threads=threads(input.get("threads"));
        synchronized (this) {
        if (closing) throw conflict("服务正在停止，请稍后重试");
        var records=store.list("downloads");
        var existing = activeDownload(records, uri);
        if (existing != null) {
            if (!marketAppId.equals(str(existing,"marketAppId")) || !marketVersion.equals(str(existing,"marketVersion"))
                    || !kind.equals(str(existing,"kind")) || !expected.equals(str(existing,"expectedSha256"))
                    || !name.isBlank() && !name.equals(str(existing,"fileName")) || threads != number(existing,"threads"))
                throw new DuplicateDownload("该地址已有任务，下载设置不同。请先处理原任务。", existing);
            return publicView(existing);
        }
        requireCapacity(kind, false);
        String ref=vault.put(Map.of("url",url));
        Map<String,Object> record=new LinkedHashMap<>(); String id=UUID.randomUUID().toString();
        record.putAll(Map.of("id",id,"kind",kind,"fileName",name,"sourceHost",uri.getHost(),"sourceLabel",label.isEmpty()?uri.getHost():label,
                "credentialRef",ref,"threads",threads,"reservedMediaId",UUID.randomUUID().toString(),"expectedSha256",expected));
        if (!marketAppId.isEmpty()) record.put("marketAppId", marketAppId);
        if (!marketVersion.isBlank()) record.put("marketVersion", marketVersion);
        record.put("createdAt",now()); record.put("receivedBytes",0L); record.put("totalBytes",-1L);
        record.put("usedThreads",0); record.put("resumable",false); record.put("downloadComplete",false);
        try { enqueue(record); }
        catch (Exception failure) { store.remove("downloads",id); vault.delete(ref); throw failure; }
        trimHistory(records, HISTORY_LIMIT - 1);
        return publicView(store.get("downloads",id));
        }
    }
    public synchronized Map<String,Object> action(String id, Map<String,Object> input) throws Exception {
        if (closing) throw conflict("服务正在停止，请稍后重试");
        Map<String,Object> record=store.get("downloads",id); String action=str(input,"action"), state=str(record,"state");
        if (action.equals("pause") || action.equals("cancel")) {
            Transfer t=live.get(id);
            if (t==null) {
                if (!action.equals("cancel") || !Set.of("paused","failed").contains(state)) throw conflict("此下载当前不能暂停或取消");
                discardReservation(record); clearParts(id); record.put("state","cancelled"); record.put("status","已取消"); record.put("receivedBytes",0); record.put("downloadComplete",false); save(record);
            } else {
                synchronized (t) {
                    if (!STOPPABLE.contains(str(store.get("downloads",id),"state")))
                        throw conflict("下载正在结束或校验入库，请等待状态更新后处理");
                    t.stop.set(action); change(id,Map.of("state",action.equals("pause")?"pausing":"cancelling","status",action.equals("pause")?"暂停中":"取消中"));
                    t.requests.forEach(HttpGet::cancel);
                    if (downloads.remove(t.download) || verifications.remove(t.verify) || plugins.remove(t.verify)) {
                        try { finishStopped(t); }
                        finally { live.remove(id,t); }
                    }
                }
            }
        } else if (action.equals("resume") || action.equals("restart")) {
            if (closing || live.containsKey(id) || ACTIVE.contains(state)) throw conflict("上一轮下载尚未结束，请等待状态更新");
            if (state.equals("completed")) throw conflict("下载已经完成，如需重新获取请新建下载任务。");
            if (action.equals("resume") && !Set.of("paused","failed").contains(state)) throw conflict("此记录不需要继续下载");
            if (action.equals("resume") && Boolean.TRUE.equals(record.get("restartRequired"))) throw conflict("原文件或断点已变化，请重新下载");
            boolean complete = action.equals("resume") && Boolean.TRUE.equals(record.get("downloadComplete"));
            String url=str(input,"url").strip();
            if (!url.isBlank() && complete) throw conflict("文件已下载完整，换地址请使用重新下载");
            URI uri = url.isBlank() ? savedUrl(record) : validateUrl(url);
            var existing = activeDownload(store.list("downloads"), uri);
            if (existing != null)
                throw new DuplicateDownload("该地址已有任务，本次操作未执行，原断点已保留。", existing);
            requireCapacity(str(record,"kind"), complete);
            if (input.containsKey("threads")) record.put("threads",threads(input.get("threads")));
            if (!url.isBlank()) {
                String old=str(record,"credentialRef");
                record.put("credentialRef",vault.put(Map.of("url",url))); record.put("sourceHost",uri.getHost());
                record.put("sourceLabel", uri.getHost());
                record.remove("marketVersion");
                record.remove("marketAppId");
                save(record); vault.delete(old);
            }
            if (action.equals("restart")) {
                discardReservation(record); clearParts(id); record.put("downloadComplete",false); record.put("receivedBytes",0L); record.remove("sourceIdentity");
                record.remove("restartRequired"); record.remove("sha256"); record.remove("verifiedSha256");
                record.remove("mediaId"); record.remove("mediaName"); record.remove("mediaStatus");
                record.remove("cleanupPending");
                record.remove("transferNote");
                record.put("totalBytes",-1L); record.put("usedThreads",0); record.put("resumable",false);
                record.put("reservedMediaId",UUID.randomUUID().toString());
            }
            enqueue(record);
        } else throw bad("下载操作无效");
        return publicView(store.get("downloads",id));
    }
    public synchronized void remove(String id) throws Exception {
        var r=store.get("downloads",id);
        if (STOPPABLE.contains(str(r,"state"))) throw conflict("请先取消下载，再移除记录。");
        if (live.containsKey(id) || ACTIVE.contains(str(r,"state"))) throw conflict("任务正在收尾，请稍后再移除记录。");
        discardReservation(r); ArchiveSupport.deleteTree(directory(id)); vault.delete(str(r,"credentialRef")); store.remove("downloads",id);
    }
    // This is a soft retention target. Never evict a resumable job or its published media.
    private void trimHistory(List<Map<String,Object>> records, int keep) {
        int excess = records.size() - keep;
        if (excess <= 0) return;
        records.sort(Comparator.comparing(r -> str(r,"updatedAt")));
        for (var record : records) {
            String id = str(record,"id");
            if (live.containsKey(id) || !Set.of("completed","cancelled").contains(str(record,"state"))
                    || Boolean.TRUE.equals(record.get("cleanupPending")) || !str(record,"error").isEmpty()) continue;
            try {
                ArchiveSupport.deleteTree(directory(id));
                if (!str(record,"credentialRef").isBlank()) vault.delete(str(record,"credentialRef"));
                store.remove("downloads",id);
                if (--excess == 0) break;
            } catch (Exception failure) {
                LOG.warn("[{}] 下载历史清理未完成，下次重试",id);
            }
        }
    }
    private void requireCapacity(String kind, boolean complete) {
        if (!complete && downloads.getQueue().size() >= MAX_WAITING)
            throw conflict("等待下载的文件已达 " + MAX_WAITING + " 个，请稍后重试。");
        boolean plugin = "plugin".equals(kind);
        if ((plugin ? plugins : verifications).getQueue().size() >= MAX_WAITING)
            throw conflict("等待校验的" + (plugin ? "插件包" : "离线包") + "已达 " + MAX_WAITING + " 个，请稍后重试。");
    }
    private void enqueue(Map<String,Object> r) {
        String id=str(r,"id"); Transfer t=new Transfer(id);
        if (live.putIfAbsent(id,t)!=null) throw conflict("该下载仍在执行");
        boolean complete=Boolean.TRUE.equals(r.get("downloadComplete"));
        try {
            r.keySet().removeAll(List.of("verificationStage","verificationProgress","verificationStartedAt",
                    "verificationElapsedMs","endedAt","reused","duplicateOf"));
            r.put("queuedAt", now());
            r.put("state",complete ? "waiting_verification" : "queued");
            r.put("status",complete ? "等待校验" : "排队中");
            r.put("error",""); r.put("restartRequired",false); r.put("speedBytesPerSecond",0);
            save(r);
            if (complete) verifier(r).execute(t.verify);
            else downloads.execute(t.download);
        } catch (RuntimeException failure) {
            live.remove(id,t);
            if (!(failure instanceof RejectedExecutionException)) throw failure;
            change(id,Map.of("state","paused","status","已暂停","error","下载队列暂不可用，请稍后继续"));
            throw conflict("下载队列暂不可用，请稍后重试");
        }
    }
    private ThreadPoolExecutor verifier(Map<String,Object> record) {
        return "plugin".equals(record.get("kind")) ? plugins : verifications;
    }
    private void run(Transfer t, boolean verify) {
        String id=t.id;
        boolean handedOff=false;
        try {
            checkStop(t);
            var r=store.get("downloads",id);
            if (verify) {
                transition(t,"verifying","校验入库");
                t.started = System.nanoTime();
                change(id,Map.of("verificationStartedAt",now()));
                verifyAndImport(t,r);
            } else {
                OperationsFiles.createPrivateDirectory(directory(id));
                transition(t,"checking","检查下载源");
                String url=vault.get(str(r,"credentialRef")).get("url");
                Metadata meta=inspect(url,str(r,"kind"),str(r,"fileName"),!str(r,"expectedSha256").isBlank(),t);
                String previous=str(r,"sourceIdentity");
                boolean partial=number(r,"receivedBytes")>0 || Files.exists(directory(id).resolve("checkpoint.json"));
                if (partial && Boolean.TRUE.equals(r.get("resumable")) && !previous.equals(meta.identity()))
                    throw new Failure("下载源文件已变化，已阻止拼接新旧内容。请重新下载。",true);
                if (!meta.resumable() || !Boolean.TRUE.equals(r.get("resumable")) || !partial) clearParts(id);
                int count=partial && meta.resumable() && Boolean.TRUE.equals(r.get("resumable"))
                        ? (int)number(r,"usedThreads") : meta.resumable() && meta.total()>=2*CHECKPOINT
                                ? (int)Math.min(number(r,"threads"),Math.max(1,meta.total()/CHECKPOINT)) : 1;
                change(id,Map.of("fileName",meta.fileName(),"totalBytes",meta.total(),"usedThreads",count,
                        "resumable",meta.resumable(),"sourceIdentity",meta.identity(),"transferNote",
                        meta.resumable()?"支持断点续传":"下载源不支持可核验的续传，使用单线程；中断后将从头下载"));
                load(t,store.get("downloads",id),meta.resumable());
                long remaining=meta.total()<0?CHECKPOINT:Math.max(0,meta.total()-t.received());
                if (Files.getFileStore(root).getUsableSpace()<remaining*2+256L*1024*1024) throw new Failure("下载盘剩余空间不足，请清理空间后继续",false);
                transition(t,"downloading","下载中");
                transfer(t,meta,count);
                checkStop(t);
                if (meta.total()>=0 && t.received()!=meta.total()) throw new Failure("下载字节数与源文件大小不一致，请重新下载",true);
                if (t.received()==0) throw new Failure("下载文件为空，请核对下载地址",true);
                // Publish the completed file and transfer ownership under the same lock as pause/cancel.
                synchronized (t) {
                    checkStop(t);
                    change(id,Map.of("totalBytes",t.received(),"receivedBytes",t.received(),"downloadComplete",true,
                            "state","waiting_verification","status","等待校验","speedBytesPerSecond",0,"queuedAt",now()));
                    verifier(r).execute(t.verify);
                    handedOff=true;
                }
            }
        } catch (Exception failure) {
            String stop=t.stop.get();
            if (!stop.isEmpty()) finishStopped(t);
            else {
                String state=str(store.get("downloads",id),"state");
                String message=failure instanceof Failure own ? own.getMessage()
                        : failure instanceof OperationsApiException ? failure.getMessage()
                        : state.equals("verifying") ? "文件已下载，但软件包校验或入库未完成。请核对类型与文件完整性后重试入库。"
                        : failure instanceof DownloadHttp.Rejected ? failure.getMessage()
                        : "连接中断或下载源暂不可用，断点已保留；请稍后继续，链接过期时可更新地址。";
                var fields=new LinkedHashMap<String,Object>(Map.of("state","failed","status","失败","error",message,
                        "receivedBytes",actualReceived(t),"speedBytesPerSecond",0,"restartRequired",failure instanceof Failure own && own.restart));
                if (verify && t.started != 0) fields.put("verificationElapsedMs", (System.nanoTime()-t.started)/1_000_000L);
                finish(t,fields);
            }
        } finally {
            t.requests.forEach(HttpGet::cancel);
            if (!handedOff) live.remove(id,t);
        }
    }
    private void verifyAndImport(Transfer t, Map<String,Object> r) throws Exception {
        String kind=str(r,"kind"), reserved=str(r,"reservedMediaId");
        var selection = str(r,"marketAppId").isBlank() && str(r,"marketVersion").isBlank() ? null
                : new PluginMarketplace.Selection(str(r,"marketAppId"), str(r,"sourceLabel"), str(r,"marketVersion"));
        String sha=str(r,"verifiedSha256");
        String collection="plugin".equals(kind)?"plugins":"packages";
        var published=store.find(collection,reserved);
        // A repaired file was moved under the original catalogue ID before the receipt was written.
        if (published.isEmpty() && !sha.isBlank() && t.positions==null)
            published=store.list(collection).stream().filter(item -> reserved.equals(item.get("mediaRepairId"))).findFirst();
        if (published.isEmpty()) {
            if (t.positions==null) load(t,r,true);
            sha=verifyRanges(t, number(r,"totalBytes"));
        } else if (sha.isBlank()) {
            // Older releases did not persist a digest between admission and the completion receipt.
            sha=str(published.get(),"sha256");
        }
        if (!str(r,"expectedSha256").isEmpty() && !str(r,"expectedSha256").equals(sha))
            throw new Failure("文件 SHA-256 与提供的摘要不一致，请核对后重新下载。",true);
        if (published.isEmpty()) change(t.id,Map.of("verifiedSha256",sha));
        t.report("核对已有软件包",0,0,"");
        Map<String,Object> imported;
        try {
            String admittedId=published.map(item -> str(item,"id")).orElse(reserved);
            imported=operations.addDownloadedPackage(kind,str(r,"fileName"),admittedId,sha,selection,t::report);
        } catch (OperationsApiException failure) {
            throw new Failure(failure.getMessage(),selection!=null);
        }
        boolean reused=!reserved.equals(imported.get("id"));
        // Persist the receipt while still verifying. A reused package may no longer have
        // a staging file after cleanup, so recovery must not depend on that file.
        change(t.id,Map.ofEntries(Map.entry("verificationStage","清理临时文件"),Map.entry("sha256",sha),
                Map.entry("mediaId",imported.get("id")),Map.entry("mediaStatus",imported.get("status")),
                Map.entry("mediaName",Objects.toString(imported.get("name"),str(imported,"fileName"))),Map.entry("endedAt",now()),
                Map.entry("verificationElapsedMs",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-t.started)),
                Map.entry("reused",reused),Map.entry("error","")));
        completeImport(t,store.get("downloads",t.id));
    }
    private void completeImport(Transfer t, Map<String,Object> record) {
        boolean pending=false;
        try {
            if (Boolean.TRUE.equals(record.get("reused"))) discardReservation(record);
            ArchiveSupport.deleteTree(directory(t.id));
        } catch (IOException cleanup) { pending=true; }
        finish(t,Map.of("state","completed","status","已入库","cleanupPending",pending));
    }

    // Actions and removal use the same lock. Once a terminal state is visible,
    // neither a stale progress update nor the old transfer can block the next action.
    private synchronized void finish(Transfer t, Map<String,?> fields) {
        synchronized(t) {
            try { change(t.id,fields); }
            finally { live.remove(t.id,t); }
        }
    }

    // Each range was written at its final offset. Recheck the committed ranges and hash the
    // entire file in the same sequential read, including after a restart or a queued pause.
    private String verifyRanges(Transfer t,long size) throws Exception {
        if (Files.size(t.file)!=size || t.received()!=size) throw new Failure("下载文件大小已变化，请重新下载。",true);
        t.report("校验文件完整性",0,size,"bytes");
        try (var input=FileChannel.open(t.file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            if (t.positions.length()==1) return HexFormat.of().formatHex(readRange(t,input,0,null).digest());
            // One ordered consumer computes the whole-file SHA while the reader checks the ranges.
            // Swap two buffers only after the previous consumer has finished with its buffer.
            var hash = MessageDigest.getInstance("SHA-256");
            var worker = Executors.newSingleThreadExecutor();
            try {
                for(int n=0;n<t.positions.length();n++) readRange(t,input,n,bytes -> worker.submit(() -> hash.update(bytes)));
                return HexFormat.of().formatHex(hash.digest());
            } finally {
                worker.shutdown();
            }
        }
    }
    private MessageDigest readRange(Transfer t, FileChannel input, int part,
            java.util.function.Function<ByteBuffer, Future<?>> submit) throws Exception {
        var hash=MessageDigest.getInstance("SHA-256");
        var bytes=ByteBuffer.allocate(submit == null ? 128*1024 : 512*1024);
        var spare=submit == null ? null : ByteBuffer.allocate(bytes.capacity());
        Future<?> pending=null;
        long remaining=t.positions.get(part);
        while(remaining>0) {
            checkStop(t);
            bytes.clear().limit((int)Math.min(remaining,bytes.capacity()));
            int read=input.read(bytes);
            if (read<=0) throw new Failure("本地断点文件不完整，请重新下载。",true);
            byte[] data=bytes.array();
            if(submit!=null) {
                if(pending!=null) pending.get();
                pending=submit.apply(bytes.flip());
                var next=spare;
                spare=bytes;
                bytes=next;
            }
            hash.update(data,0,read);
            if(t.started!=0) t.report("校验文件完整性",input.position(),t.received(),"bytes");
            remaining-=read;
        }
        if(pending!=null) pending.get();
        var checkpoint=t.checkpoints.get(String.valueOf(part));
        if(checkpoint==null || number(checkpoint,"bytes")!=t.positions.get(part)
                || !HexFormat.of().formatHex(((MessageDigest)hash.clone()).digest()).equals(str(checkpoint,"sha256")))
            throw new Failure("本地分片与断点摘要不一致，请重新下载。",true);
        return hash;
    }
    private void finishStopped(Transfer t) {
        if (t.stop.get().equals("cancel")) {
            String cleanupError="";
            try { discardReservation(store.get("downloads",t.id)); clearParts(t.id); }
            catch(IOException cleanup) { cleanupError="下载已停止，临时文件未完全清理，可移除记录重试。"; }
            finish(t,Map.of("state","cancelled","status","已取消","receivedBytes",0L,"downloadComplete",false,"speedBytesPerSecond",0,"error",cleanupError));
        } else if ("shutdown".equals(t.stop.get())) {
            boolean complete=Boolean.TRUE.equals(store.get("downloads",t.id).get("downloadComplete"));
            change(t.id,Map.of("state",complete ? "waiting_verification" : "queued",
                    "status",complete ? "等待校验" : "排队中","receivedBytes",actualReceived(t),"speedBytesPerSecond",0));
        } else finish(t,Map.of("state","paused","status","已暂停","receivedBytes",actualReceived(t),"speedBytesPerSecond",0));
    }
    private Metadata inspect(String url,String kind,String supplied,boolean hashBound,Transfer t) throws Exception {
        try (var response=http.open(url,"bytes=0-0",null,t.requests)) {
            int code=response.status(); if (code!=200 && code!=206) throw status(code);
            requireIdentityEncoding(response);
            String type=response.header("Content-Type").toLowerCase(Locale.ROOT);
            if (type.contains("text/html") || type.contains("application/json")) throw new Failure("此地址返回网页或接口内容，请提供软件包文件的直接下载地址",true);
            long total;
            if (code==206) {
                long[] range=range(response.header("Content-Range"));
                if (range[0]!=0 || range[1]!=0) throw new Failure("下载源返回了不正确的分段范围",true);
                total=range[2]; if (response.body().readNBytes(2).length!=1) throw new Failure("下载源分段长度不正确",true);
            } else total=length(response.header("Content-Length"));
            if (total==0 || total>LIMIT) throw new Failure("文件为空或超过20GB上限",true);
            String validator=response.header("ETag");
            boolean resumable=code==206 && total>0 && validator.matches("\"[^\"\\r\\n]{1,512}\"");
            String resource=hashBound?"sha256-bound":resource(response.uri());
            String identity=resumable?hash((resource+":"+validator+":"+total).getBytes(java.nio.charset.StandardCharsets.UTF_8)):"";
            String name=supplied;
            if (name.isBlank()) {
                Matcher utf=Pattern.compile("(?i)filename\\*=UTF-8''([^;]+)").matcher(response.header("Content-Disposition"));
                Matcher basic=Pattern.compile("(?i)filename=\\\"?([^;\\\"]+)").matcher(response.header("Content-Disposition"));
                if (utf.find()) name=URLDecoder.decode(utf.group(1).trim(),java.nio.charset.StandardCharsets.UTF_8);
                else if (basic.find()) name=basic.group(1).trim();
                else name=URLDecoder.decode(response.uri().getPath().substring(response.uri().getPath().lastIndexOf('/')+1),java.nio.charset.StandardCharsets.UTF_8);
            }
            return new Metadata(url,total,resumable,validator,fileName(name,kind),identity,resource,hashBound);
        }
    }
    private void transfer(Transfer t, Metadata meta,int count) throws Exception {
        ExecutorService pool=Executors.newFixedThreadPool(count); List<Future<?>> futures=new ArrayList<>();
        AtomicReference<Exception> error=new AtomicReference<>();
        try {
            for (int i=0;i<count;i++) { final int part=i; futures.add(pool.submit(()->{
                try { fetchPart(t,meta,part,count); }
                catch(Exception e) { if(error.compareAndSet(null,e)) { t.aborted.set(true); t.requests.forEach(HttpGet::cancel); } }
            })); }
            for (Future<?> future:futures) future.get();
            if (error.get()!=null) throw error.get();
        } finally {
            t.requests.forEach(HttpGet::cancel); pool.shutdown();
            while(!pool.awaitTermination(1,TimeUnit.SECONDS)) { t.requests.forEach(HttpGet::cancel); }
            updateProgress(t);
        }
    }
    private void fetchPart(Transfer t,Metadata meta,int part,int count) throws Exception {
        long begin=meta.total()<0?0:meta.total()*part/count, end=meta.total()<0?-1:meta.total()*(part+1)/count-1;
        long done=t.positions.get(part), wanted=end<0?Long.MAX_VALUE:end-begin+1;
        if (done==wanted) return; checkStop(t);
        String requestRange=meta.resumable()?"bytes="+(begin+done)+"-"+end:null;
        try (FileChannel file=FileChannel.open(t.file,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
                var response=http.open(meta.url(),requestRange,meta.resumable()?meta.validator():null,t.requests)) {
            if (response.status()==416) throw new Failure("服务器已无法继续原断点，请重新下载",true);
            if (response.status()!=200 && response.status()!=206) throw status(response.status());
            requireIdentityEncoding(response);
            file.position(begin+done);
            if (meta.resumable()) {
                if (response.status()==401 || response.status()==403) throw status(response.status());
                if(response.status()!=206) throw new Failure("下载源未按断点返回分段内容，已阻止拼接。请重新下载。",true);
                long[] actual=range(response.header("Content-Range"));
                if(actual[0]!=begin+done || actual[1]!=end || actual[2]!=meta.total()) throw new Failure("下载源文件大小或分段范围已变化，请重新下载",true);
                if(!response.header("ETag").equals(meta.validator()) || !meta.hashBound() && !resource(response.uri()).equals(meta.resource()))
                    throw new Failure("下载源文件身份已变化，请重新下载",true);
            } else if(response.status()!=200) throw status(response.status());
            MessageDigest sha=MessageDigest.getInstance("SHA-256");
            if(done>0) sha=t.prefixes[part];
            long saved=done;
            InputStream input=response.body();
            try {
                byte[] buffer=new byte[65536];int n;
                while((n=input.read(buffer))!=-1) {
                    checkStop(t); if(t.storedBytes.get()+n>LIMIT || done+n>wanted) throw new Failure("下载源返回了超出声明范围的内容",true);
                    ByteBuffer b=ByteBuffer.wrap(buffer,0,n);while(b.hasRemaining()) file.write(b);
                    sha.update(buffer,0,n);done+=n;t.storedBytes.addAndGet(n);t.positions.set(part,done);
                    if(done-saved>=CHECKPOINT) { file.force(true);t.checkpoint(part,done,HexFormat.of().formatHex(((MessageDigest)sha.clone()).digest()));saved=done; }
                }
                if(end>=0 && done!=wanted) throw new IOException("incomplete");
            } finally { file.force(true);t.checkpoint(part,done,HexFormat.of().formatHex(sha.digest())); }
        }
    }
    private void load(Transfer t,Map<String,Object> record,boolean resume) throws Exception {
        int count=Math.max(1,(int)number(record,"usedThreads"));t.positions=new AtomicLongArray(count);
        Map<String,Map<String,Object>> checkpoints;
        try {
            checkpoints=Files.exists(directory(t.id).resolve("checkpoint.json"))
                    ? json.readValue(Files.readAllBytes(directory(t.id).resolve("checkpoint.json")),new TypeReference<>(){}):new LinkedHashMap<>();
        } catch(IOException invalid) { throw new Failure("本地断点记录损坏，请重新下载",true); }
        t.file=operations.downloadTarget(str(record,"reservedMediaId"));
        t.prefixes=new MessageDigest[count];
        long total=number(record,"totalBytes");
        boolean complete=Boolean.TRUE.equals(record.get("downloadComplete"));
        try (var file=FileChannel.open(t.file,StandardOpenOption.CREATE,StandardOpenOption.READ,
                StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            OperationsFiles.restrictFile(t.file);
            if (!resume || checkpoints.isEmpty()) file.truncate(0);
            for(int n=0;n<count;n++) {
                var check=checkpoints.get(String.valueOf(n));
                long done=resume && check!=null?number(check,"bytes"):0;
                long begin=total<0?0:total*n/count, limit=total<0?LIMIT:total*(n+1)/count-begin;
                if(done<0 || done>limit || complete && done!=limit)
                    throw new Failure("本地断点与文件范围不一致，请重新下载。",true);
                t.positions.set(n,done);t.storedBytes.addAndGet(done);
                if(check!=null && resume) t.checkpoints.put(String.valueOf(n),check);
                if(done==0) continue;
                // Import legacy part-N checkpoints once. Only remove a part after a durable copy.
                Path legacy=part(t.id,n);
                if(Files.exists(legacy,LinkOption.NOFOLLOW_LINKS)) {
                    if(!Files.isRegularFile(legacy,LinkOption.NOFOLLOW_LINKS) || Files.size(legacy)<done)
                        throw new Failure("本地断点文件缺失，请重新下载。",true);
                    try(var in=FileChannel.open(legacy,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
                        file.position(begin);
                        for(long pos=0;pos<done;) {
                            checkStop(t);
                            long len=in.transferTo(pos,done-pos,file);
                            if(len<=0) throw new Failure("旧版分片读取失败，请重新下载。",true);
                            pos+=len;
                        }
                    }
                    file.force(true);
                    Files.delete(legacy);
                }
                if (!complete) t.prefixes[n]=readRange(t,file.position(begin),n,null);
            }
        }
        updateProgress(t);
    }
    @Scheduled(fixedDelay=1000) public void progress() {
        for(Transfer t:live.values()) if(store.find("downloads",t.id).map(r->str(r,"state").equals("downloading")).orElse(false)) updateProgress(t);
    }
    private void updateProgress(Transfer t) {
        synchronized(t) {
        if(live.get(t.id)!=t || t.positions==null || !store.find("downloads",t.id).map(r->Set.of("checking","downloading").contains(str(r,"state"))).orElse(false))return;
        long now=System.nanoTime(),received=t.received(),elapsed=now-t.lastTime;
        long speed=elapsed>0?(long)((received-t.lastReceived)*1_000_000_000d/elapsed):0;
        t.lastTime=now;t.lastReceived=received;
        change(t.id,Map.of("receivedBytes",received,"speedBytesPerSecond",Math.max(0,speed)));
        }
    }
    @PreDestroy public void close() {
        synchronized (this) {
            closing=true;
            for(Transfer t:live.values()) synchronized(t) {
                if (STOPPABLE.contains(str(store.get("downloads",t.id),"state"))) {
                    t.stop.compareAndSet("","shutdown");
                    t.requests.forEach(HttpGet::cancel);
                }
            }
            downloads.shutdown();
            verifications.shutdown();
            plugins.shutdown();
        }
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        try {
            if (!downloads.awaitTermination(30,TimeUnit.SECONDS)
                    || !verifications.awaitTermination(deadline-System.nanoTime(),TimeUnit.NANOSECONDS)
                    || !plugins.awaitTermination(deadline-System.nanoTime(),TimeUnit.NANOSECONDS))
                properties.retainLockUntilProcessExit();
        } catch(InterruptedException e) {
            properties.retainLockUntilProcessExit();
            Thread.currentThread().interrupt();
        }
    }
    private Path directory(String id) { if(!id.matches("[a-f0-9-]{36}")) throw bad("下载标识无效");return root.resolve(id); }
    private Path part(String id,int index) { return directory(id).resolve("part-"+index); }
    private void clearParts(String id) throws IOException { ArchiveSupport.deleteTree(directory(id)); OperationsFiles.createPrivateDirectory(directory(id)); }
    private void discardReservation(Map<String,Object> record) throws IOException { operations.discardDownloadedPackage(str(record,"kind"),str(record,"reservedMediaId")); }
    private void change(String id,Map<String,?> fields) {
        synchronized(store){var r=store.get("downloads",id);r.putAll(fields);save(r);}
        if ("failed".equals(fields.get("state")))
            LOG.error("[{}] 软件下载失败，{}", id, LogText.clean(str(fields, "error")));
        else if (fields.containsKey("status")) LOG.info("[{}] 软件下载 · {}", id, fields.get("status"));
    }
    private void save(Map<String,Object> r) { r.put("updatedAt",now());store.put("downloads",str(r,"id"),r); }
    private void transition(Transfer t,String state,String status) throws IOException { synchronized(t){checkStop(t);change(t.id,Map.of("state",state,"status",status));} }
    private long actualReceived(Transfer t) { return t.positions==null?number(store.get("downloads",t.id),"receivedBytes"):t.received(); }
    private static void checkStop(Transfer t) throws IOException { if(!t.stop.get().isEmpty() || t.aborted.get())throw new IOException("stopped"); }
    private static String str(Map<String,?> value,String key) { return Objects.toString(value.get(key),""); }
    private static long number(Map<String,?> value,String key) { return value.get(key) instanceof Number n?n.longValue():0; }
    private static int threads(Object value) { int n=value instanceof Number v?v.intValue():4;if(!Set.of(1,2,4,8).contains(n))throw bad("下载线程数仅支持1、2、4或8");return n; }
    private static long length(String value) { try {return Long.parseLong(value);}catch(Exception ignored){return -1;} }
    private static void requireIdentityEncoding(DownloadHttp.Response response) throws Failure {
        String value=response.header("Content-Encoding");
        if(!value.isBlank() && !value.equalsIgnoreCase("identity")) throw new Failure("下载源未提供原始文件字节，请换用文件直链",true);
    }
    private URI validateUrl(String value) {
        try {
            return http.validate(value);
        } catch (DownloadHttp.OriginDenied denied) {
            var diagnostic = new OperationDiagnostic("核对下载来源", denied.getMessage(),
                    "请改用本地上传，或核对可信仓库地址。", "DOWNLOAD_ORIGIN", true,
                    "仅对可信仓库，在部署配置 OPERATIONS_DOWNLOAD_PRIVATE_ORIGINS 中核对协议、主机和端口。");
            throw new OperationsApiException(HttpStatus.BAD_REQUEST, denied.getMessage(), diagnostic);
        } catch (IllegalArgumentException e) {
            throw bad(e.getMessage());
        }
    }
    private static String resource(URI uri) {
        String query=Objects.toString(uri.getRawQuery(),"");
        // Known signed URL credentials may rotate while the object key and version remain fixed.
        if ("https".equals(uri.getScheme()) && "release-assets.githubusercontent.com".equals(uri.getHost())
                && uri.getRawPath().startsWith("/github-production-release-asset/")
                && Arrays.stream(query.split("&")).anyMatch(part -> part.startsWith("sig="))) {
            Set<String> signingFields = Set.of("jwt", "sig", "se", "ske", "skoid", "sks", "skt",
                    "sktid", "skv", "sp", "spr", "sr", "sv", "rscd", "rsct",
                    "response-content-disposition", "response-content-type");
            query = Arrays.stream(query.split("&"))
                    .filter(part -> !signingFields.contains(part.split("=", 2)[0]))
                    .collect(java.util.stream.Collectors.joining("&"));
            return uri.getScheme()+"://"+uri.getRawAuthority()+uri.getRawPath()+"?"+query;
        }
        Set<String> auth=Set.of("x-amz-algorithm","x-amz-credential","x-amz-date","x-amz-expires","x-amz-signedheaders","x-amz-signature","x-amz-security-token","ossaccesskeyid","expires","signature","security-token");
        boolean signed=query.toLowerCase(Locale.ROOT).contains("x-amz-signature=") || query.toLowerCase(Locale.ROOT).contains("ossaccesskeyid=") && query.toLowerCase(Locale.ROOT).contains("signature=");
        if(signed) query=Arrays.stream(query.split("&")).filter(part->!auth.contains(part.split("=",2)[0].toLowerCase(Locale.ROOT))).collect(java.util.stream.Collectors.joining("&"));
        return uri.getScheme()+"://"+uri.getRawAuthority()+uri.getRawPath()+"?"+query;
    }
    private static long[] range(String value) throws Failure { Matcher m=Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)").matcher(value);if(!m.matches())throw new Failure("下载源分段响应无效",true);try{long a=Long.parseLong(m.group(1)),b=Long.parseLong(m.group(2)),n=Long.parseLong(m.group(3));if(a>b||b>=n||n>LIMIT)throw new Exception();return new long[]{a,b,n};}catch(Exception invalid){throw new Failure("下载源文件大小或分段范围无效",true);} }
    private static String fileName(String name,String kind) {
        if(name.isBlank() || name.length()>240 || name.contains("/") || name.contains("\\") || name.chars().anyMatch(Character::isISOControl)) throw bad("无法确定文件名，请填写明确的软件包文件名");
        String lower=name.toLowerCase(Locale.ROOT);
        if (kind.equals("plugin") && !lower.endsWith(".jar"))
            throw bad("在线下载插件需要 .jar 文件。若是 ZIP 插件包，请改用「上传插件包」。");
        if (!kind.equals("plugin") && !lower.matches(".*\\.(zip|tar|tar\\.gz|tgz)$"))
            throw bad(lower.endsWith(".jar") ? "JAR 文件请将软件包类型改为「插件包」。"
                    : "安装或升级包仅支持 .zip、.tar、.tar.gz 或 .tgz 文件。");
        return name;
    }
    private static Failure status(int code) { return new Failure("下载源返回HTTP "+code+(code==401||code==403?"，链接可能需要授权或已过期，请更新下载地址后继续":"，请检查链接或稍后重试"),false); }
    private static String hash(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static String now() { return Instant.now().toString(); }
    private static OperationsApiException bad(String s) { return OperationsApiException.badRequest(s); }
    private static OperationsApiException conflict(String s) { return OperationsApiException.conflict(s); }
    public static Map<String,Object> publicView(Map<String,Object> record) {
        var out=new LinkedHashMap<>(record);
        out.keySet().removeAll(List.of("credentialRef","reservedMediaId","sourceIdentity","verifiedSha256"));
        if ("verifying".equals(record.get("state")) && record.get("verificationStartedAt") instanceof String start) {
            long elapsed=System.currentTimeMillis()-Instant.parse(start).toEpochMilli();
            out.put("verificationElapsedMs", Math.max(number(record,"verificationElapsedMs"),elapsed));
        }
        return out;
    }
    private record Metadata(String url,long total,boolean resumable,String validator,String fileName,String identity,String resource,boolean hashBound) { }
    private static final class Failure extends Exception { final boolean restart;Failure(String message,boolean restart){super(message);this.restart=restart;} }
    private final class Transfer {
        final String id;final AtomicReference<String> stop=new AtomicReference<>("");final AtomicBoolean aborted=new AtomicBoolean();final Set<HttpGet> requests=ConcurrentHashMap.newKeySet();
        final Runnable download=()->run(this,false);
        final Runnable verify=()->run(this,true);
        final AtomicLong storedBytes=new AtomicLong();AtomicLongArray positions;long lastTime=System.nanoTime(),lastReceived;
        final Map<String,Map<String,Object>> checkpoints=new LinkedHashMap<>();
        Transfer(String id){this.id=id;}
        long received(){return storedBytes.get();}
        Path file;
        MessageDigest[] prefixes;
        long started, lastUpdate;
        String stage = "";
        synchronized void report(String name, long done, long total, String unit) {
            long at=System.nanoTime();
            if (name.equals(stage) && at-lastUpdate < 750_000_000L && (total == 0 || done!=total)) return;
            stage=name;
            lastUpdate=at;
            change(id,Map.of("verificationStage",name, "verificationElapsedMs",(at-started)/1_000_000L,
                    "verificationProgress",Map.of("done",done,"total",total,"unit",unit)));
        }
        synchronized void checkpoint(int index,long bytes,String sha) throws IOException {
            checkpoints.put(String.valueOf(index),Map.of("bytes",bytes,"sha256",sha));
            OperationsFiles.writePrivate(directory(id).resolve("checkpoint.json"),json.writeValueAsBytes(checkpoints));
        }
    }
}
