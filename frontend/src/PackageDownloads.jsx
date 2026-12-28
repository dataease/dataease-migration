import React, { useEffect, useRef, useState } from "react";
import { Button, Field, Select, Facts, Modal, Notice, ErrorNotice } from "./components";
import { Badge } from "./ui";
import { ListFooter, TableRegion } from "./ModuleLayout";
import { api, post } from "./api";
import "./package-downloads.css";

const labels = { queued: "排队中", checking: "检查下载源", downloading: "下载中", pausing: "暂停中", paused: "已暂停", cancelling: "取消中", cancelled: "已取消", waiting_verification: "等待校验", verifying: "校验入库", completed: "已入库", failed: "失败" };
export const downloadFilters = ["全部", ...Object.values(labels)];
export const isDownloadActive = (item) => ["queued", "checking", "downloading", "pausing", "cancelling", "waiting_verification", "verifying"].includes(item.state);
const kindName = (kind) => kind === "plugin" ? "插件包" : "离线包";
export const bytes = (value) => {
  if (!Number.isFinite(Number(value)) || Number(value) < 0) return "未知大小";
  let n = Number(value), unit = 0;
  while (n >= 1024 && unit < 4) { n /= 1024; unit++; }
  return `${unit ? n.toFixed(1) : Math.round(n)} ${["B", "KB", "MB", "GB", "TB"][unit]}`;
};
const speed = (item) => item.state === "downloading" ? `${bytes(item.speedBytesPerSecond || 0)}/s` : "—";
const remaining = (item) => {
  if (item.state !== "downloading" || item.totalBytes <= 0 || item.speedBytesPerSecond <= 0) return "—";
  const s = Math.max(0, Math.ceil((item.totalBytes - item.receivedBytes) / item.speedBytesPerSecond));
  return s >= 3600 ? `约 ${Math.ceil(s / 3600)} 小时` : s >= 60 ? `约 ${Math.ceil(s / 60)} 分钟` : `约 ${s} 秒`;
};
const elapsed = (ms) => {
  const seconds = Math.floor(ms / 1000);
  if (!seconds) return "不足 1 秒";
  return seconds < 60 ? `${seconds} 秒` : `${Math.floor(seconds / 60)} 分 ${seconds % 60} 秒`;
};
function queueHint(item, items) {
  if (!["queued", "waiting_verification"].includes(item.state)) return "";
  const ahead = items.filter((other) => other.state === item.state &&
    (item.state === "queued" || other.kind === item.kind) &&
    (other.queuedAt || other.createdAt) < (item.queuedAt || item.createdAt)).length;
  return ahead ? `前方还有 ${ahead} 个排队任务` : "排在第 1 位";
}
function Progress({ item }) {
  const verifying = item.state === "verifying";
  const { done = 0, total = 0, unit } = verifying ? (item.verificationProgress || {}) :
    { done: item.receivedBytes, total: item.totalBytes, unit: "bytes" };
  const percent = total > 0 ? Math.min(100, Math.floor(done * 100 / total)) : null;
  const amount = unit === "images" ? `${done} / ${total} 个镜像` : `${bytes(done)} / ${bytes(total)}`;
  const title = verifying ? item.verificationStage || "准备校验" : "下载";
  return <div className="pd-progress">
    {verifying && <div className="pd-stage">{title}</div>}
    {unit && <div className="pd-progress-label"><span>{amount}</span><span>{percent === null ? "" : `${percent}%`}</span></div>}
    {percent !== null && <div className="pd-progress-track" role="progressbar" aria-label={title + "进度"} aria-valuemin={0} aria-valuemax={100} aria-valuenow={percent}><span style={{ width: `${percent}%` }} /></div>}
  </div>;
}
export function DownloadRows({ items, onOpen, query, filter }) {
  const rows = items.filter((item) => (!query || [item.fileName, item.sourceLabel, item.sourceHost, item.id].some((v) => String(v || "").toLowerCase().includes(query.toLowerCase()))) && (filter === "全部" || labels[item.state] === filter));
  return <>
    <TableRegion label="下载任务"><table className="pd-table"><thead><tr><th>下载文件 / 来源</th><th>类型</th><th>当前进度</th><th>状态</th><th>速度 / 时间</th><th>操作</th></tr></thead><tbody>
      {rows.map((item) => <tr key={item.id}>
        <td><strong>{item.fileName || (item.sourceLabel !== item.sourceHost ? item.sourceLabel : "未识别文件")}</strong><small>{item.sourceHost}</small></td>
        <td>{kindName(item.kind)}</td>
        <td>{queueHint(item, items) || (["downloading", "verifying"].includes(item.state) ? <Progress item={item} />
          : item.state === "completed" ? (item.reused ? "已复用库中软件包" : bytes(item.receivedBytes))
          : item.state === "failed" && item.verificationStage ? item.verificationStage
          : item.receivedBytes > 0 ? <Progress item={item} /> : "—")}</td>
        <td><Badge tone={item.state === "completed" ? "green" : item.state === "failed" ? "red" : isDownloadActive(item) ? "blue" : "gray"}>{isDownloadActive(item) && <span className="task-spinner" aria-hidden="true" />}{labels[item.state]}</Badge>
          {item.state === "downloading" && item.usedThreads > 0 && <small>{item.usedThreads} 线程</small>}
        </td>
        <td>{item.verificationElapsedMs != null ? `校验 ${elapsed(item.verificationElapsedMs)}` : speed(item)}{item.state === "downloading" && <small>{remaining(item)}</small>}</td>
        <td><button className="link" onClick={() => onOpen(item)}>查看详情</button></td>
      </tr>)}
    </tbody></table>{!rows.length && <div className="pd-empty">暂无下载任务</div>}</TableRegion>
    <ListFooter count={rows.length}>超出 200 条自动清理旧记录，保留软件包</ListFooter>
  </>;
}
export function DownloadSettingsDialog({ onClose, onSaved }) {
  const [settings, setSettings] = useState(null), [error, setError] = useState(null), [saving, setSaving] = useState(false);
  useEffect(() => {
    let active = true;
    api("/downloads/settings").then((data) => { if (active) setSettings(data); })
      .catch((failure) => { if (active) setError(failure); });
    return () => { active = false; };
  }, []);
  const save = async () => {
    setSaving(true); setError(null);
    try {
      await post("/downloads/settings", { downloads: settings.downloads, verifications: settings.verifications });
      onSaved();
    } catch (failure) { setError(failure); setSaving(false); }
  };
  return <Modal title="下载设置" helpTopic="packages" wide={false} className="pd-settings" onClose={onClose} busy={saving} busyLabel="正在保存"
    actions={<><Button disabled={saving} onClick={onClose}>取消</Button>
      <Button primary disabled={saving || !settings} onClick={save}>保存</Button></>}>
    {!settings && !error && <span role="status">正在读取设置…</span>}
    {settings && <>
      {[["downloads", "同时下载的文件数", 8], ["verifications", "同时校验的离线包数", 4]].map(([key, label, max]) =>
        <Field key={key} label={label}>
          <Select aria-label={label} value={String(settings[key])}
            onChange={(e) => setSettings({ ...settings, [key]: Number(e.target.value) })}>
            {Array.from({ length: max }, (_, i) => <option key={i} value={String(i + 1)}>{i + 1} 个</option>)}
          </Select>
        </Field>)}
      <button type="button" className="link pd-defaults" onClick={() => setSettings({ ...settings,
        downloads: settings.defaultDownloads, verifications: settings.defaultVerifications })}>恢复默认值</button>
      <Notice>下载与校验分别排队，插件包单独逐个校验。服务重启后自动继续被中断的任务，手动暂停的任务保持暂停。</Notice>
    </>}
    <ErrorNotice error={error} />
  </Modal>;
}
export function OnlinePackageDialog({ defaultKind, onClose, onCreated, onUpload }) {
  const [source, setSource] = useState(defaultKind === "plugin" ? "market" : "url"), [kind, setKind] = useState(defaultKind),
    [url, setUrl] = useState(""), [fileName, setFileName] = useState(""), [sha256, setSha] = useState(""), [threads, setThreads] = useState("4"),
    [catalogue, setCatalogue] = useState(null), [loading, setLoading] = useState(false), [search, setSearch] = useState(""),
    [appId, setAppId] = useState(""), [versionId, setVersionId] = useState(""), [error, setError] = useState(""), [submitting, setSubmitting] = useState(false);
  const generation = useRef(0);
  const load = async () => {
    const seq = ++generation.current; setLoading(true); setError("");
    try { const list = await api("/marketplace/plugins"); if (seq === generation.current) setCatalogue(list); }
    catch (failure) { if (seq === generation.current) setError(failure); }
    finally { if (seq === generation.current) setLoading(false); }
  };
  useEffect(() => {
    if (source === "market" && catalogue === null) load();
    // Switching tabs invalidates the pending refresh, including its finally block.
    else setLoading(false);
    return () => { generation.current++; };
  }, [source]);
  const selected = catalogue?.find((item) => item.id === appId), version = selected?.versions.find((item) => item.id === versionId);
  const note = version ? version.notes : selected?.notes;
  const notes = typeof note === "string" ? note.trim() : "";
  const submit = async () => {
    setSubmitting(true); setError("");
    try { await onCreated(await post("/downloads", source === "market" ? { source, appId, versionId, threads: Number(threads) } : { source, kind, url, fileName, sha256, threads: Number(threads) })); }
    catch (failure) { setError(failure); }
    finally { setSubmitting(false); }
  };
  return <Modal title="在线获取软件包" helpTopic="packages" busy={submitting} onClose={onClose} actions={<><Button disabled={submitting} onClick={onClose}>取消</Button><Button primary disabled={submitting || (source === "market" ? !version : !url.trim())} onClick={submit}>{submitting ? "创建中…" : "加入下载任务"}</Button></>}>
    <div className="tabs pd-source-tabs">{[["url", "下载地址"], ["market", "应用市场插件"]].map(([value, label]) => <button key={value} className={source === value ? "selected" : ""} onClick={() => { setSource(value); setError(""); }}>{label}</button>)}</div>
    <ErrorNotice error={error} action={error?.activeDownloadId
      ? <button type="button" className="link" onClick={() => onCreated({ id: error.activeDownloadId })}>查看已有任务</button>
      : error?.diagnostic?.code === "DOWNLOAD_ORIGIN" && onUpload &&
      <button type="button" className="link" onClick={() => onUpload(source === "market" ? "plugin" : kind)}>
        改为本地上传
      </button>} />
    {source === "url" ? <>
      <Field label="软件包类型"><Select aria-label="软件包类型" value={kind} onChange={(e) => { setKind(e.target.value); setError(''); }}><option value="package">安装 / 升级包</option><option value="plugin">插件包</option></Select></Field>
      <Field label="下载地址" hint="请输入运维中心服务器可直接下载的 HTTP 或 HTTPS 链接。需登录的网页请改用临时授权直链。" type="url" value={url} autoComplete="off" spellCheck={false} onChange={(e) => { setUrl(e.target.value); setError(''); }} placeholder={kind === "plugin" ? "https://…/plugin.jar" : "https://…/dataease-offline.tar.gz"} />
      <Field label="文件名（可选）" hint={`默认从下载源识别。链接未提供文件名时，请填写含后缀的文件名（${kind === "plugin" ? ".jar" : ".tar.gz、.tgz、.tar 或 .zip"}）。`} value={fileName} onChange={(e) => setFileName(e.target.value)} autoComplete="off" />
      <details className="pd-options"><summary>校验与下载设置</summary>
        <Field label="SHA-256（可选）" hint="填写提供方给出的摘要，下载后将额外核对文件完整性。" value={sha256} maxLength={64} onChange={(e) => setSha(e.target.value)} autoComplete="off" />
        <Field label="下载线程"><Select aria-label="下载线程" value={threads} onChange={(e) => setThreads(e.target.value)}>{[1, 2, 4, 8].map((n) => <option key={n} value={String(n)}>{n} 线程</option>)}</Select></Field>
      </details>
      <Notice>服务器支持时使用多线程和断点续传，否则单线程下载。下载完成后校验、去重入库，不自动安装。</Notice>
    </> : <>
      <div className="pd-market-toolbar"><Field label="搜索插件" value={search} onChange={(e) => { setSearch(e.target.value); setAppId(""); setVersionId(""); }} placeholder="搜索名称或说明" /><Button disabled={loading} onClick={load}>{loading && <span className="task-spinner" aria-hidden="true" />}{loading ? "读取中…" : "刷新市场"}</Button></div>
      <Field label="选择插件"><Select aria-label="选择插件" value={appId} onChange={(e) => { const id = e.target.value; setAppId(id); setVersionId(catalogue?.find((v) => v.id === id)?.versions[0]?.id || ""); }}>
        <option value="">{loading ? "正在读取应用市场" : "请选择插件"}</option>
        {(catalogue || []).filter((item) => `${item.name} ${item.description}`.toLowerCase().includes(search.toLowerCase())).map((item) => <option key={item.id} value={item.id}>{item.name}</option>)}
      </Select></Field>
      <Field label="市场标注版本"><Select aria-label="市场标注版本" value={versionId} onChange={(e) => setVersionId(e.target.value)} disabled={!selected}><option value="">请选择版本</option>{selected?.versions.map((v) => <option key={v.id} value={v.id}>{v.name}</option>)}</Select></Field>
      {notes && notes.toLowerCase() !== "null" && <p className="pd-market-notes">{notes}</p>}
      <Notice>市场标注可能与包内版本不同。下载后将按插件包内的声明核对兼容性。企业插件仍需有效授权。</Notice>
    </>}
  </Modal>;
}
export function DownloadDetailDialog({ item, items, media, onClose, onRefresh, onMedia, onOpen }) {
  const [waiting, setWaiting] = useState(false), [error, setError] = useState(""), [updating, setUpdating] = useState(false), [url, setUrl] = useState(""), [confirm, setConfirm] = useState("");
  const action = async (name) => {
    setWaiting(true); setError("");
    try {
      if (name === "remove") { await api(`/downloads/${item.id}`, { method: "DELETE" }); await onRefresh(); onClose(); }
      else { await post(`/downloads/${item.id}/actions`, { action: name, ...(updating && url.trim() ? { url } : {}) }); setUpdating(false); setUrl(""); setConfirm(""); await onRefresh(); }
    } catch (failure) { setError(failure); }
    finally { setWaiting(false); }
  };
  const related = error?.activeDownloadId || (!error && items.find(other => other.id === item.duplicateOf)?.id);
  const relatedLink = related && <button type="button" className="link" onClick={() => onOpen(related)}>查看已有任务</button>;
  const awaitingVerification = item.state === "waiting_verification";
  const stoppable = awaitingVerification || ["queued", "checking", "downloading"].includes(item.state), resumable = ["paused", "failed"].includes(item.state);
  const active = isDownloadActive(item);
  const confirmation = {
    cancel: stoppable && [awaitingVerification ? "取消入库并删除已下载的临时文件？" : "取消下载并删除临时文件？", "确认取消"],
    restart: !active && item.state !== "completed" && ["重新下载将清除当前断点，从头获取文件。", "确认重新下载"],
    remove: !active && ["移除下载记录及断点文件？已入库的软件包会保留。", "确认移除"],
  }[confirm];
  return <Modal title="下载任务详情" helpTopic="packages" busy={waiting} onClose={onClose} actions={confirmation ? <><Button disabled={waiting} onClick={() => setConfirm("")}>返回</Button><Button primary disabled={waiting} onClick={() => action(confirm)}>{confirmation[1]}</Button></> : <>
    <Button disabled={waiting} onClick={onClose}>关闭</Button>
    {stoppable && <><Button disabled={waiting} onClick={() => action("pause")}>{awaitingVerification ? "暂停入库" : "暂停下载"}</Button><Button disabled={waiting} onClick={() => setConfirm("cancel")}>{awaitingVerification ? "取消入库" : "取消下载"}</Button></>}
    {resumable && <><Button disabled={waiting} onClick={() => setUpdating(!updating)}>更新下载地址</Button>{!item.restartRequired && !(updating && item.downloadComplete) && <Button primary disabled={waiting || (updating && !url.trim())} onClick={() => action("resume")}>{item.downloadComplete ? (item.state === "paused" ? "继续校验入库" : "重试校验入库") : "继续下载"}</Button>}</>}
    {!active && item.state !== "completed" && <Button disabled={waiting || (updating && !url.trim())} onClick={() => setConfirm("restart")}>重新下载</Button>}
    {!active && <Button disabled={waiting} onClick={() => setConfirm("remove")}>移除记录</Button>}
    {item.state === "completed" && media && <Button primary onClick={() => onMedia(media.id)}>查看软件包</Button>}
  </>}>
    {confirmation && <Notice tone="amber">{confirmation[0]}</Notice>}
    {item.state === "completed" && !media && <Notice>该软件包已从库中移除，下载记录仍保留。</Notice>}
    <Facts rows={[["文件", item.fileName || "尚未识别"], ["类型", kindName(item.kind)], ["来源", item.sourceHost],
      ...(item.marketVersion ? [["市场标注版本", item.marketVersion]] : []),
      ...(!active ? [["状态", labels[item.state]]] : []),
      ...(item.state === "failed" && item.verificationStage ? [["失败环节", item.verificationStage]] : []),
      ...(!active && item.verificationElapsedMs != null ? [["校验耗时", elapsed(item.verificationElapsedMs)]] : [])]} />
    {active && (
      <div className="wf-check-progress" role="status">
        <strong><span className="task-spinner" aria-hidden="true" />{labels[item.state]}</strong>
        {queueHint(item, items)}
        {item.state === "verifying" && item.verificationElapsedMs != null && <span>已用时 {elapsed(item.verificationElapsedMs)}</span>}
      </div>
    )}
    {(["downloading", "verifying"].includes(item.state) || (!active && !item.downloadComplete && item.receivedBytes > 0)) && <Progress item={item} />}
    {item.state === "downloading" && <Facts rows={[
      ["当前速度", speed(item)], ["预计剩余", remaining(item)],
      ["下载线程", item.usedThreads ? `${item.usedThreads} / 请求 ${item.threads}` : "—"],
    ]} />}
    {(item.sha256 || item.expectedSha256) && <Facts rows={[
      [item.sha256 ? "SHA-256" : "预期 SHA-256", item.sha256 || item.expectedSha256],
    ]} />}
    {item.transferNote && !item.downloadComplete && <Notice>{item.transferNote}</Notice>}
    {item.state === "completed" && (media
      ? <Notice>{item.reused ? "文件相同，已复用库中软件包。" : "已完成下载并入库。"}当前状态为{media.status}。</Notice>
      : <Notice tone="amber">该软件包已从库中移除。需要再次使用时，请在软件包管理中重新获取。</Notice>)}
    {item.error && !error && <Notice tone={item.duplicateOf ? "amber" : "red"}>{item.error}{relatedLink}</Notice>}
    {item.cleanupPending && <Notice tone="amber">临时文件未完全清理，可移除下载记录后重试清理。</Notice>}
    <ErrorNotice error={error} action={relatedLink} />
    {updating && <Field label="新的下载地址" type="url" autoFocus autoComplete="off" value={url} onChange={(e) => setUrl(e.target.value)} hint={item.downloadComplete ? "文件已下载完整，更换地址后需重新下载。" : "继续时会重新核对文件身份；源文件变化后须重新下载。"} />}
  </Modal>;
}
